import secrets
from unittest.mock import Mock

import pytest
import requests

from backend.app import create_app
from backend.app.api import storage_routes
from backend.app.extensions import db
from backend.app.models import StorageSource, User
from backend.app.providers.base import StorageProviderError
from backend.app.providers.managed_alist import QuarkTVProvider
from backend.app.storage.authorization import AUTH_SESSION_KEY, try_source_write_lock


SOURCES = "/api/v1/storage/sources"
QR = "/api/v1/storage/managed/quarktv/qr"
OAUTH = "/api/v1/storage/managed/baidunetdisk/oauth"


@pytest.fixture
def storage_setup(tmp_path, monkeypatch):
    monkeypatch.setattr(requests.Session, "request", Mock(side_effect=AssertionError("Unexpected network call")))
    database = tmp_path / "storage.sqlite"
    settings = {
        "TESTING": True,
        "SQLALCHEMY_DATABASE_URI": f"sqlite:///{database.as_posix()}",
        "USER_MANAGEMENT_ENABLED": True,
        "SESSION_SECRET": "storage-test-secret",
        "SESSION_COOKIE_SECURE": False,
        "BOOTSTRAP_ADMIN_USERNAME": "",
        "MANAGED_OPENLIST_ENABLED": True,
        "MANAGED_OPENLIST_BASE_URL": "http://127.0.0.1:5245",
        "MANAGED_OPENLIST_TOKEN": "runtime-test-token",
    }
    app = create_app(settings)
    with app.app_context():
        accounts = {}
        for name, role in (("a", User.ROLE_USER), ("b", User.ROLE_USER), ("admin", User.ROLE_ADMIN)):
            user = User(username=name, role=role, password_hash="test-hash")
            db.session.add(user)
            db.session.flush()
            accounts[name] = (user.id, user.session_version)
        db.session.add_all([
            StorageSource(name="legacy", type="quarktv", config={"auth_state": "ready"}),
            StorageSource(name="local", type="local", owner_user_id=accounts["a"][0], config={"root_path": "/"}),
        ])
        db.session.commit()

    def client(name, worker=None):
        result = (worker or app).test_client()
        user_id, version = accounts[name]
        with result.session_transaction() as session:
            session.update(user_id=user_id, session_version=version)
        return result

    return app, settings, database, client


@pytest.fixture
def fake_drive(monkeypatch):
    drive = Mock()
    monkeypatch.setattr(storage_routes, "ManagedOpenListClient", lambda: drive)
    drive.create_quark_uc_tv_storage.return_value = {
        "storage_id": 501, "mount_path": "/cyberstream/quarktv/a", "qr_code_data_url": "data:image/png;base64,AA==",
    }
    drive.poll_quark_uc_tv_storage.return_value = {
        "authenticated": True, "storage_id": 501, "mount_path": "/cyberstream/quarktv/a",
    }

    def start_oauth(redirect_uri, **kwargs):
        state = secrets.token_hex(16)
        return {
            "authorization_url": "https://openapi.baidu.com/oauth/2.0/authorize?state=" + state,
            "oauth_state": state, "oauth_callback_mode": "redirect",
            "oauth_redirect_uri": redirect_uri,
        }

    drive.start_baidunetdisk_oauth.side_effect = start_oauth
    drive.complete_baidunetdisk_oauth.return_value = {
        "authenticated": True, "storage_id": 502, "mount_path": "/cyberstream/baidunetdisk/a",
    }
    return drive


def test_sources_and_qr_are_owned_and_consumed_once(storage_setup, fake_drive, monkeypatch):
    app, settings, database, client = storage_setup
    a, b, admin = (client(name) for name in ("a", "b", "admin"))
    assert a.get(SOURCES).get_json()["data"] == []
    assert b.get(SOURCES).get_json()["data"] == []
    assert len(admin.get(SOURCES).get_json()["data"]) == 2
    capabilities = a.get("/api/v1/storage/capabilities").get_json()["data"]["supported_types"]
    assert "quarktv" in capabilities
    assert "local" not in capabilities and "openlist" not in capabilities
    assert a.post(SOURCES, json={"type": "local"}).status_code == 403
    assert a.post("/api/v1/storage/preview", json={"type": "openlist"}).status_code == 403
    assert a.post(QR + "/start", json={"root_folder_id": "invalid/value"}).status_code == 400
    fake_drive.create_quark_uc_tv_storage.assert_not_called()

    created = a.post(QR + "/start", json={"name": "Personal drive"}).get_json()["data"]["source"]
    source_id = created["id"]
    url = f"{SOURCES}/{source_id}"
    assert AUTH_SESSION_KEY not in created["config"]
    assert "openlist_storage_id" not in created["config"]
    for suffix in ("", "/health", "/browse"):
        assert b.get(url + suffix).status_code == 404
    assert b.post(url + "/refresh", json={}).status_code == 404
    assert b.patch(url, json={"name": "no"}).status_code == 404
    assert b.delete(url).status_code == 404
    for action in ("poll", "restart"):
        assert b.post(f"{QR}/{action}", json={"id": source_id}).status_code == 404
    fake_drive.poll_quark_uc_tv_storage.assert_not_called()

    worker = create_app(settings)
    worker_a = client("a", worker)
    lock_directory = database.with_name(f".{database.name}.storage-locks")
    with try_source_write_lock(lock_directory, source_id) as acquired:
        assert acquired
        assert worker_a.post(QR + "/poll", json={"id": source_id}).status_code == 409
    ready = worker_a.post(QR + "/poll", json={"source_id": source_id})
    assert ready.get_json()["data"]["authenticated"] is True
    assert a.post(QR + "/poll", json={"id": source_id}).get_json()["data"]["authenticated"] is True
    fake_drive.poll_quark_uc_tv_storage.assert_called_once_with(501, "quarktv")
    with app.app_context():
        assert AUTH_SESSION_KEY not in db.session.get(StorageSource, source_id).config

    assert a.patch(url, json={"config": {"mount_path": "/other"}}).status_code == 403
    current = a.get(url).get_json()["data"]
    assert a.patch(url, json={"name": "Renamed", "type": current["type"], "config": current["config"]}).status_code == 200
    provider = Mock()
    listed = [{"name": "Library", "path": "Library", "isdir": True, "size": 0}]
    provider.list_items.return_value = listed
    provider.refresh_directory.return_value = listed
    provider_factory = Mock(return_value=provider)
    monkeypatch.setattr(storage_routes.provider_factory, "get_provider", provider_factory)
    assert a.get(url + "/browse", query_string={"path": "%2e%2e/other"}).status_code == 400
    assert a.post(url + "/refresh", json={"path": "https://other.invalid/"}).status_code == 400
    provider_factory.assert_not_called()
    assert a.get(url + "/browse").get_json()["data"]["items"][0]["path"] == "Library"
    assert a.post(url + "/refresh", json={"path": "/Library"}).get_json()["data"]["refreshed"] is True
    assert a.delete(url).status_code == 200
    fake_drive.delete_storage.assert_called_once_with(501)


def test_baidu_callback_is_bound_expires_and_consumes_state(storage_setup, fake_drive):
    app, settings, _, client = storage_setup
    a, b = client("a"), client("b")
    callback = OAUTH + "/callback"
    anonymous_worker = create_app(settings).test_client()

    def start(api_path):
        source = a.post(api_path, json={}).get_json()["data"]["source"]
        with app.app_context():
            return source["id"], db.session.get(StorageSource, source["id"]).config["oauth_state"]

    source_id, state = start(OAUTH + "/start")
    assert a.post(OAUTH + "/complete", json={"id": source_id, "code": "code"}).status_code == 400
    assert b.get(callback, query_string={"state": state, "code": "code"}).status_code == 404
    assert anonymous_worker.get(callback, query_string={"state": state, "code": "code"}).status_code == 200
    assert anonymous_worker.get(callback, query_string={"state": state, "code": "code"}).status_code == 404
    fake_drive.complete_baidunetdisk_oauth.assert_called_once()

    source_id, state = start(OAUTH + "/start")
    with app.app_context():
        source = db.session.get(StorageSource, source_id)
        config = dict(source.config)
        config[AUTH_SESSION_KEY] = dict(config[AUTH_SESSION_KEY], expires_at=0)
        source.config = config
        db.session.commit()
    assert anonymous_worker.get(callback, query_string={"state": state, "code": "code"}).status_code == 404
    assert a.post(OAUTH + "/poll", json={"id": source_id}).get_json()["data"]["pending_reason"] == "authorization_expired"
    fake_drive.complete_baidunetdisk_oauth.assert_called_once()

    source_id, state = start(OAUTH + "/start")
    with app.app_context():
        new_owner = User.query.filter_by(username="a").one()
        new_owner.session_version += 1
        db.session.commit()
    assert anonymous_worker.get(callback, query_string={"state": state, "code": "code"}).status_code == 404
    fake_drive.complete_baidunetdisk_oauth.assert_called_once()


def test_managed_download_redirect_only_uses_provider_and_mount(storage_setup):
    app, _, _, _ = storage_setup
    with app.app_context():
        provider = QuarkTVProvider({"mount_path": "/cyberstream/quarktv/a", "auth_state": "ready"})
    allowed = "https://download.quark.cn/video?expires=123"
    runtime = "http://127.0.0.1:5245/d/cyberstream/quarktv/a/movie"
    assert provider._validate_download_url(allowed) == allowed
    assert provider._validate_download_url(runtime, allow_mount=True) == runtime
    for url in ("http://127.0.0.1:5245/d/cyberstream/quarktv/b/movie", "https://other.invalid/movie"):
        with pytest.raises(StorageProviderError):
            provider._validate_download_url(url, allow_mount=True)
    response = Mock(status_code=302, headers={"Location": "https://other.invalid/movie"})
    provider._fetch_raw_url = Mock(return_value=allowed)
    provider._open_stream_response = Mock(return_value=response)
    with pytest.raises(StorageProviderError):
        provider.read_text("metadata.nfo")
    provider._open_stream_response.assert_called_once_with(allowed)
    response.close.assert_called_once()

def test_three_accounts_can_scan_and_play_their_own_cloud_media(
    storage_setup, fake_drive, monkeypatch, tmp_path
):
    from types import SimpleNamespace

    from backend.app.api import libraries_routes, library_routes
    from backend.app.models import LibrarySource, MediaResource, Movie, UserLibraryRule
    from backend.app.services.metadata_scraper import metadata_scraper
    from backend.app.services.scanner import scanner_engine
    from backend.app.services.tmdb import scraper
    from backend.app.services.users import set_user_password

    app, _, _, _ = storage_setup
    with app.app_context():
        for account in User.query:
            set_user_password(account, "test-password-123")
        db.session.commit()

    def login(name):
        result = app.test_client()
        response = result.post("/api/v1/auth/login", json={"username": name, "password": "test-password-123"})
        assert response.status_code == 200
        return result

    a, b, admin = (login(name) for name in ("a", "b", "admin"))
    anonymous = app.test_client()
    libraries = "/api/v1/libraries"
    scan = "/api/v1/scan"
    providers = {}
    jobs = []

    class Job:
        def __init__(self, target, args):
            self.target = target
            self.args = args

        def start(self):
            jobs.append(self)

        def run(self):
            self.target(*self.args)

    monkeypatch.setattr(libraries_routes, "threading", SimpleNamespace(Thread=Job))
    monkeypatch.setattr(storage_routes.provider_factory, "get_provider", lambda source: providers[source.id])
    monkeypatch.setattr(metadata_scraper.providers["tmdb"], "tmdb_cache", {})

    def metadata(url, params=None, **kwargs):
        if "/search/" in url:
            record = dict(id=900001, title=params["query"], media_type="movie",
                          release_date="2016-11-01", popularity=100)
            return {"results": [record]}
        return dict(id=900001, title="Arrival", original_title="Arrival", overview="Synthetic",
                    release_date="2016-11-01", poster_path="/poster.jpg", backdrop_path="/bg.jpg",
                    genres=[dict(name="Drama")], vote_average=8.1)

    monkeypatch.setattr(scraper, "_get", metadata)
    poster_file = tmp_path / "poster.jpg"
    poster_file.write_bytes(b"test poster")
    poster = SimpleNamespace(path=poster_file, mimetype="image/jpeg", cache_status="hit", source="test")
    monkeypatch.setattr(library_routes, "resolve_movie_image_asset", lambda *args, **kwargs: poster)

    def provision(account, mount_number, data, forbidden_source=None):
        mount = dict(storage_id=mount_number, mount_path=f"/cyberstream/quarktv/test-{mount_number}")
        fake_drive.create_quark_uc_tv_storage.return_value = {
            **mount, "qr_code_data_url": "data:image/png;base64,AA==",
        }
        fake_drive.poll_quark_uc_tv_storage.return_value = {**mount, "authenticated": True}
        authorized = account.post(QR + "/start", json={"name": "Cloud"})
        assert authorized.status_code == 200
        source = authorized.get_json()["data"]["source"]["id"]
        assert account.post(QR + "/poll", json={"id": source}).get_json()["data"]["authenticated"]

        folder = dict(path="films", name="films", isdir=True, size=0)
        video = dict(path="films/Arrival.2016.mkv", name="Arrival.2016.mkv", isdir=False, size=2000000000)
        provider = Mock(config={})
        provider.list_items.side_effect = lambda path: [video] if path == "films" else [folder]
        provider.get_stream_data.side_effect = lambda path, range_header: (
            iter([data]), 206, len(data), f"bytes 0-{len(data) - 1}/{len(data)}"
        )
        providers[source] = provider
        assert account.get(f"{SOURCES}/{source}/browse").get_json()["data"]["items"] == [dict(path="films", name="films", type="dir", size=0)]
        created = account.post(libraries, json={"name": "Movies", "slug": "movies"})
        assert created.status_code == 201
        library = f"{libraries}/{created.get_json()['data']['id']}"
        if forbidden_source is not None:
            assert account.post(f"{library}/sources", json={"source_id": forbidden_source, "root_path": "films"}).status_code == 403
        result = account.post(f"{library}/sources", json={
            "source_id": source, "root_path": "films", "scrape_enabled": True, "content_type": "movie",
        })
        assert result.status_code == 201, result.get_json()
        assert account.post(f"{library}/scan", json={"refresh": False}).status_code == 202
        return source, library

    def ticket(account):
        return account.post("/api/v1/auth/playback-ticket").get_json()["data"]["ticket"]

    for account in (a, b):
        assert account.get(libraries).get_json()["data"] == []
        assert account.get(SOURCES).get_json()["data"] == []
        assert account.get("/api/v1/admin/users").status_code == 403
        assert account.post(scan).status_code == 403
    assert admin.get("/api/v1/admin/users").status_code == 200
    legacy = admin.post(libraries, json={"name": "Legacy", "slug": "legacy"})
    assert legacy.status_code == 201
    legacy_id = legacy.get_json()["data"]["id"]
    legacy_bindings = f"{libraries}/{legacy_id}/sources"

    try:
        source_a, library_a = provision(a, 501, b"A stream")
        assert b.post(f"{library_a}/scan").status_code == 403
        jobs.pop(0).run()
        assert a.get(scan).get_json()["data"]["processed_files"] == 1
        assert b.get(scan).get_json()["data"]["status"] == "idle"
        with app.app_context():
            movie = Movie.query.one()
            assert movie.tmdb_id == "movie/900001"
            movie_url = f"/api/v1/movies/{movie.id}"
            resource_a = MediaResource.query.filter_by(source_id=source_a).one().id
            b_id = User.query.filter_by(username="b").one().id
            db.session.add_all([
                LibrarySource(library_id=legacy_id, source_id=source_a, root_path="films"),
                UserLibraryRule(user_id=b_id, library_id=legacy_id, mode=UserLibraryRule.MODE_ALLOW),
            ])
            db.session.commit()
        assert admin.post(legacy_bindings, json={"source_id": source_a, "root_path": "films"}).status_code == 403
        assert admin.post(f"{SOURCES}/{source_a}/scan").status_code == 403
        image_url = f"{movie_url}/images/poster"
        assert b.get(image_url).status_code == 403
        assert admin.get(image_url).status_code == 200

        shares = f"{library_a}/shares"
        assert a.post(shares, json={"user_id": b_id}).status_code == 201
        ticket_b = ticket(b)
        picture = anonymous.get(image_url, query_string={"ticket": ticket_b})
        assert picture.status_code == 200
        assert picture.headers["Cache-Control"] == "private, no-store"
        assert a.delete(f"{shares}/{b_id}").status_code == 200
        assert admin.get(image_url, query_string={"ticket": ticket_b}).status_code == 403
        assert admin.get(image_url, query_string={"ticket": "invalid"}).status_code == 401

        source_b, _ = provision(b, 502, b"B stream", forbidden_source=source_a)
        jobs.pop(0).run()
        with app.app_context():
            assert Movie.query.count() == 1
            resource_b = MediaResource.query.filter_by(source_id=source_b).one().id

        for account, own, other, payload in (
            (a, resource_a, resource_b, b"A stream"),
            (b, resource_b, resource_a, b"B stream"),
        ):
            resources = account.get(f"{movie_url}/resources")
            assert resources.status_code == 200
            assert own in resources.get_data(as_text=True)
            assert other not in resources.get_data(as_text=True)
            assert account.get(f"/api/v1/resources/{other}/stream").status_code == 403
            stream_path = f"/api/v1/resources/{own}/stream"
            stream = anonymous.get(stream_path, query_string={"ticket": ticket(account)},
                                   headers={"Range": f"bytes=0-{len(payload) - 1}"})
            assert stream.status_code == 206
            assert stream.data == payload
            assert stream.headers["Cache-Control"] == "private, no-store"
        assert len(admin.get(SOURCES).get_json()["data"]) == 4
    finally:
        if scanner_engine.is_scanning:
            scanner_engine.finish_scan()
