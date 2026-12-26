from types import SimpleNamespace

import pytest
from flask import current_app, g

from backend.app import create_app
from backend.app.api import libraries_routes, system_routes
from backend.app.db.database import scanner_adapter
from backend.app.extensions import db
from backend.app.models import Library, LibrarySource, MediaResource, Movie, StorageSource, User
from backend.app.services.scanner import scanner_engine


class Drive:
    config = {}

    def __init__(self):
        self.paths = []

    def list_items(self, path):
        self.paths.append(path)
        return [
            dict(path="films/Arrival.2016.mkv", name="Arrival.2016.mkv", size=2000000000, isdir=False),
            dict(path="films/../outside", name="outside", isdir=True),
            dict(path="other/Private.mkv", name="Private.mkv", size=2000000000, isdir=False),
        ]


@pytest.fixture
def setup_scan(monkeypatch, tmp_path):
    app = create_app(dict(TESTING=True, SQLALCHEMY_DATABASE_URI=f"sqlite:///{tmp_path.as_posix()}/scan.db"))
    app.config["USER_MANAGEMENT_ENABLED"] = True
    owners = {}
    if not hasattr(Library, "owner_user_id"):
        # Only on the pre-migration base. Use the mapped column once integrated.
        monkeypatch.setattr(Library, "owner_user_id", property(lambda lib: owners.get(lib.slug)), raising=False)
    drive = Drive()
    monkeypatch.setattr(libraries_routes.provider_factory, "get_provider", lambda source: drive)
    queue = []

    class Job:
        def __init__(self, target, args):
            self.run = lambda: target(*args)

        def start(self):
            queue.append(self.run)

    monkeypatch.setattr(libraries_routes, "threading", SimpleNamespace(Thread=Job))
    with app.app_context():
        db.drop_all()
        db.create_all()
        for i in (1, 2, 3):
            db.session.add(User(id=i, username=f"user{i}", password_hash="test"))
            if i == 3:
                continue
            owners[str(i)] = i
            lib = Library(id=i, name=f"Library{i}", slug=str(i))
            if not isinstance(Library.owner_user_id, property):
                lib.owner_user_id = i
            db.session.add(lib)
            db.session.add(StorageSource(
                id=i, name=f"drive{i}", type="115cloud", config={"auth_state": "ready"}, owner_user_id=i,
            ))
            db.session.flush()
            db.session.add(LibrarySource(id=i, library_id=i, source_id=i, root_path="films",
                                         scrape_enabled=False, content_type="movie"))
        db.session.commit()

        def request_as(uid, view, *args):
            with app.test_request_context("/", method="POST", json={"refresh": False, "root_path": "/"}):
                g.current_user = db.session.get(User, uid)
                g.auth_role = g.current_user.role
                return app.make_response(view(*args))

        try:
            yield request_as, queue, drive
        finally:
            if scanner_engine.is_scanning:
                scanner_engine.finish_scan()
            db.session.remove()
            db.drop_all()


def test_same_path_two_accounts_and_private_status(setup_scan):
    call, queue, drive = setup_scan
    for uid in (1, 2, 1):
        assert call(uid, libraries_routes.trigger_library_scan, uid).status_code == 202
        queue.pop()()
        db.session.expire_all()
        assert not scanner_engine.is_scanning
        own = call(uid, system_routes.get_scan_status).json["data"]
        assert own["total_files"] == 1
        for other in {1, 2, 3} - {uid}:
            status = call(other, system_routes.get_scan_status).json["data"]
            assert not status["current_source"] and not status["started_at"]
            assert status["total_files"] == 0
    assert drive.paths == ["films"] * 3
    assert sorted((r.source_id, r.path) for r in MediaResource.query.all()) == [
        (1, "films/Arrival.2016.mkv"), (2, "films/Arrival.2016.mkv")]
    assert Movie.query.count() == 2


def test_revoked_queued_scan(setup_scan):
    call, queue, drive = setup_scan
    for uid in (2, 3):
        assert call(uid, libraries_routes.trigger_library_scan, 1).status_code == 403
        assert call(uid, system_routes.trigger_scan).status_code == 403
    for model, key, value in [
        (LibrarySource, "root_path", "other"), (LibrarySource, "is_enabled", False),
        (User, "session_version", 2), (User, "is_enabled", False),
        (StorageSource, "owner_user_id", 2), (StorageSource, "config", {"changed": True}),
    ]:
        assert call(1, libraries_routes.trigger_library_scan, 1).status_code == 202
        row = db.session.get(model, 1)
        old = getattr(row, key)
        setattr(row, key, value)
        db.session.commit()
        queue.pop()()
        assert not scanner_engine.is_scanning
        assert not drive.paths
        setattr(row, key, old)
        db.session.commit()
    for model, key, value in [
        (StorageSource, "type", "local"), (StorageSource, "owner_user_id", None),
        (LibrarySource, "root_path", "../other"), (LibrarySource, "root_path", "films/%2e%2e"),
    ]:
        setattr(db.session.get(model, 1), key, value)
        db.session.flush()
        assert call(1, libraries_routes.trigger_library_scan, 1).status_code == 403
        db.session.rollback()
    assert not queue and not MediaResource.query.count()


def test_same_tmdb_does_not_replace_or_rewrite(setup_scan):
    for sid in (1, 2):
        for copy in ("a", "b"):
            scanner_adapter.insert_personal_resource(
                {"tmdb_id": "tv/123", "title": f"Title {sid}", "year": 2020},
                {"path": f"films/{copy}.mkv", "season": 1, "episode": 1, "tech_specs": {}}, sid, sid)
    assert Movie.query.one().title == "Title 1"
    assert MediaResource.query.count() == 4

def test_revoke_during_enumeration(setup_scan):
    call, queue, drive = setup_scan
    app = current_app._get_current_object()
    original = drive.list_items

    def revoke(path):
        items = original(path)
        with app.app_context():
            db.session.get(StorageSource, 1).owner_user_id = 2
            db.session.commit()
        return items + [dict(name="nested", path="films/nested", isdir=True)]

    drive.list_items = revoke
    assert call(1, libraries_routes.trigger_library_scan, 1).status_code == 202
    queue.pop()()
    assert drive.paths == ["films"]
    assert not MediaResource.query.count()
    assert not Movie.query.count()
    assert not call(1, system_routes.get_scan_status).json["data"]["started_at"]


def test_same_movie_real_scraper_with_fake_transport(setup_scan, monkeypatch):
    from backend.app.services.metadata_scraper import metadata_scraper
    from backend.app.services.tmdb import scraper

    call, queue, drive = setup_scan
    monkeypatch.setattr(metadata_scraper.providers["tmdb"], "tmdb_cache", {})
    titles = ["Arrival", "Contact"]

    def listing(path):
        return [dict(path=f"films/{title}.2016.mkv", name=f"{title}.2016.mkv",
                     size=2000000000, isdir=False) for title in titles]

    def transport(url, params=None, **kwargs):
        # Two search aliases resolve to one synthetic public record.
        if "/search/" in url:
            return {"results": [dict(id=900001, title=params["query"], media_type="movie",
                                     release_date="2016-11-01", popularity=100)]}
        return dict(id=900001, title="Arrival", original_title="Arrival", overview="Synthetic",
                    release_date="2016-11-01", poster_path="/poster.jpg", backdrop_path="/bg.jpg",
                    genres=[dict(name="Drama")], vote_average=8.1)

    monkeypatch.setattr(scraper, "_get", transport)
    drive.list_items = listing
    for uid in (1, 2):
        db.session.get(LibrarySource, uid).scrape_enabled = True
        db.session.commit()
        assert call(uid, libraries_routes.trigger_library_scan, uid).status_code == 202
        queue.pop()()
        db.session.expire_all()
    assert Movie.query.one().tmdb_id == "movie/900001"
    for sid in (1, 2):
        assert MediaResource.query.filter_by(source_id=sid).count() == 2
