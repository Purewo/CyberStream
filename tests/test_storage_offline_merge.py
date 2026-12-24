import sqlite3
from contextlib import nullcontext
from unittest.mock import Mock

import pytest
import requests
from sqlalchemy import inspect

from backend.app import create_app
from backend.app.extensions import db
from backend.app.models import AuditLog, CloudOfflineTask, StorageSource, User
from backend.app.services import magnet_offline


DOWNLOAD = "/api/v1/storage/offline-download"
MAGNET = "magnet:?xt=urn:btih:" + "1" * 40
DIRECT_URL = "https://download.example.test/movie?test_signature=unique"
TOKEN_HEADER = {"Authorization": "Bearer test-shared-token"}


def owner_url(source_id):
    return f"/api/v1/storage/sources/{source_id}/offline-owner"


@pytest.fixture
def offline_app(tmp_path, monkeypatch):
    def reject_http(*args, **kwargs):
        pytest.fail("Unexpected outbound request")

    monkeypatch.setattr(requests.sessions.Session, "request", reject_http)
    return create_app({
        "TESTING": True,
        "SQLALCHEMY_DATABASE_URI": f"sqlite:///{(tmp_path / 'offline.sqlite').as_posix()}",
        "USER_MANAGEMENT_ENABLED": True,
        "SESSION_SECRET": "test-session",
        "SECRET_KEY": "test-session",
        "AUTH_ENABLED": True,
        "API_TOKEN": "test-shared-token",
        "BOOTSTRAP_ADMIN_USERNAME": "",
        "SESSION_COOKIE_SECURE": False,
    })


@pytest.fixture
def accounts(offline_app):
    with offline_app.app_context():
        for username, role in (("owner", User.ROLE_USER), ("other", User.ROLE_USER), ("admin", User.ROLE_ADMIN)):
            db.session.add(User(username=username, role=role, password_hash="unused"))
        db.session.add(StorageSource(name="legacy", type="alist", config={}))
        db.session.commit()
        records = {u.username: (u.id, u.session_version) for u in User.query.all()}
        ids = {"legacy": StorageSource.query.one().id}
        own_source = StorageSource(name="owned", type="alist", config={}, owner_user_id=records["owner"][0])
        db.session.add(own_source)
        db.session.commit()
        ids["owned"] = own_source.id
    clients = {}
    for username, (user_id, version) in records.items():
        client = offline_app.test_client()
        with client.session_transaction() as session:
            session.update(user_id=user_id, session_version=version)
        clients[username] = client
        ids[username] = user_id
    return clients, ids


def test_existing_sqlite_storage_source_survives_two_startups(tmp_path):
    db_path = tmp_path / "legacy.sqlite"
    with sqlite3.connect(db_path) as connection:
        connection.executescript("""
            CREATE TABLE storage_sources (
                id INTEGER PRIMARY KEY, name VARCHAR(50) NOT NULL,
                type VARCHAR(20) NOT NULL, config JSON NOT NULL, created_at DATETIME
            );
            INSERT INTO storage_sources (id, name, type, config)
            VALUES (42, 'existing source', 'local', '{"root": "/existing"}');
        """)
    connection.close()

    settings = {"TESTING": True, "SQLALCHEMY_DATABASE_URI": f"sqlite:///{db_path.as_posix()}",
                "USER_MANAGEMENT_ENABLED": False}
    for _ in range(2):
        app = create_app(settings)
        with app.app_context():
            source = db.session.get(StorageSource, 42)
            assert (source.name, source.config, source.owner_user_id) == ("existing source", {"root": "/existing"}, None)
            assert CloudOfflineTask.query.count() == 0
            schema = inspect(db.engine)
            assert "ix_storage_sources_owner_user_id" in {index["name"] for index in schema.get_indexes("storage_sources")}
            assert any(fk["constrained_columns"] == ["owner_user_id"] and fk["referred_table"] == "users"
                       for fk in schema.get_foreign_keys("storage_sources"))
            db.session.remove()
            db.engine.dispose()


def test_only_account_owner_reaches_upstream(offline_app, accounts, monkeypatch):
    clients, ids = accounts
    resolve = Mock(return_value={"url": DIRECT_URL, "task_id": "upstream-task", "status": "completed"})
    monkeypatch.setattr(magnet_offline, "resolve_magnet", resolve)
    payload = {"source_id": ids["owned"], "magnet": MAGNET}
    anon = offline_app.test_client()

    for headers in ({}, TOKEN_HEADER):
        assert anon.post(DOWNLOAD, json=payload, headers=headers).status_code == 401
        assert anon.put(owner_url(ids["legacy"]), json={"user_id": ids["owner"]}, headers=headers).status_code == 401
    with offline_app.test_client() as ticket_client:
        assert ticket_client.post(f"{DOWNLOAD}?ticket=placeholder", json=payload).status_code == 401

    for account in ("admin", "other"):
        denied = clients[account].post(DOWNLOAD, json=payload)
        assert denied.status_code == 404
        assert denied.cache_control.no_store
    assert clients["owner"].post(DOWNLOAD, json={**payload, "source_id": ids["legacy"]}).status_code == 404
    assert clients["owner"].post(DOWNLOAD, json={**payload, "user_id": ids["other"]}).status_code == 400
    resolve.assert_not_called()

    ok = clients["owner"].post(DOWNLOAD, json=payload)
    assert ok.status_code == 200
    assert ok.cache_control.no_store
    data = ok.get_json()["data"]
    assert data["url"] == DIRECT_URL and data["user_id"] == ids["owner"]
    assert resolve.call_args.kwargs["user_id"] == ids["owner"]
    with offline_app.app_context():
        task = db.session.get(CloudOfflineTask, data["request_id"])
        assert (task.user_id, task.source_id, task.status, task.upstream_task_id) == (
            ids["owner"], ids["owned"], "completed", "upstream-task",
        )
        audit = AuditLog.query.filter_by(action="storage.offline_download").one()
        assert audit.details == {"source_id": ids["owned"], "reason": None}
        assert DIRECT_URL not in str(vars(task))
        assert MAGNET not in str(vars(task))


def test_admin_binds_legacy_source_and_cannot_transfer_a_running_source(offline_app, accounts):
    clients, ids = accounts
    url = owner_url(ids["legacy"])
    assert clients["owner"].put(url, json={"user_id": ids["owner"]}).status_code == 403
    bound = clients["admin"].put(url, json={"user_id": ids["owner"]})
    assert bound.status_code == 200
    assert bound.get_json()["data"]["owner_user_id"] == ids["owner"]
    with offline_app.app_context():
        db.session.add(CloudOfflineTask(user_id=ids["owner"], source_id=ids["legacy"]))
        db.session.commit()
    assert clients["admin"].put(url, json={"user_id": ids["other"]}).status_code == 409
    with offline_app.app_context():
        assert db.session.get(StorageSource, ids["legacy"]).owner_user_id == ids["owner"]


def test_session_revoked_before_response_withholds_direct_url(offline_app, accounts, monkeypatch):
    clients, ids = accounts

    def revoke_then_resolve(source, magnet, path, *, check_access, user_id):
        check_access()
        user = db.session.get(User, user_id)
        user.session_version += 1
        db.session.commit()
        return {"task_id": "upstream-task", "submission_state": "submitted",
                "url": DIRECT_URL, "headers": {"Cookie": "test-private"}}

    monkeypatch.setattr(magnet_offline, "resolve_magnet", revoke_then_resolve)
    response = clients["owner"].post(DOWNLOAD, json={"source_id": ids["owned"], "magnet": MAGNET})
    assert response.status_code == 401 and response.cache_control.no_store
    data = response.get_json()["data"]
    assert data["reason"] == "session_revoked" and data["may_continue"] is True
    assert "url" not in data and "headers" not in data
    with offline_app.app_context():
        task = db.session.get(CloudOfflineTask, data["request_id"])
        assert task.status == "failed" and task.upstream_task_id == "upstream-task"


def test_offline_requires_account_mode_even_with_token(offline_app):
    offline_app.config["USER_MANAGEMENT_ENABLED"] = False
    client = offline_app.test_client()
    assert client.post(DOWNLOAD, json={}, headers=TOKEN_HEADER).status_code == 503
    assert client.put(owner_url(1), json={}, headers=TOKEN_HEADER).status_code == 503


def test_cors_caches_vary_for_allowed_and_rejected_origins(offline_app):
    client = offline_app.test_client()
    for origin in ("http://localhost:5173", "http://tauri.localhost"):
        response = client.get("/api/v1/health", headers={"Origin": origin})
        assert response.headers["Access-Control-Allow-Origin"] == origin
        assert response.headers["Access-Control-Allow-Credentials"] == "true"
        assert "Origin" in response.vary
    rejected = client.get("/api/v1/health", headers={"Origin": "http://localhost.example.test"})
    assert "Access-Control-Allow-Origin" not in rejected.headers and "Origin" in rejected.vary


def test_native_download_submits_once_and_collects_links(offline_app, accounts, monkeypatch):
    clients, ids = accounts
    with offline_app.app_context():
        source = db.session.get(StorageSource, ids["owned"])
        source.config = {"base_url": "https://192.0.2.1", "root": "/own", "token": "test-mount-token"}
        db.session.commit()

    submitted = []

    def upstream(session, method, url, **options):
        path = url.removeprefix("https://192.0.2.1")
        assert not options["allow_redirects"]
        assert options["headers"]["Authorization"] == "test-mount-token"
        body = options["json"]
        if path == "/api/admin/storage/list":
            data = {"total": 1, "content": [{"mount_path": "/own", "driver": "115 Cloud", "status": "work"}]}
        elif path == "/api/fs/mkdir":
            assert body["path"].startswith(f"/own/accepted/CyberStreamOffline/{ids['owner']}/")
            data = None
        elif path == "/api/fs/add_offline_download":
            assert body["tool"] == "115 Cloud" and body["urls"] == [MAGNET]
            submitted.append(body["path"])
            data = {"tasks": [{"id": "offline-1"}]}
        elif path == "/api/task/offline_download/info":
            assert options["params"] == {"tid": "offline-1"}
            data = {"id": "offline-1", "state": 2}
        elif path == "/api/fs/list":
            assert body["path"] == submitted[0]
            data = {"total": 1, "content": [{"name": "clip.mp4", "size": 123}]}
        else:
            assert path == "/api/fs/link" and body["path"] == f"{submitted[0]}/clip.mp4"
            data = {"url": DIRECT_URL, "header": {"Cookie": ["download=test-cookie"]}}
        response = Mock()
        response.status_code = 200
        response.json.return_value = {"code": 200, "data": data}
        return nullcontext(response)

    monkeypatch.setattr(requests.sessions.Session, "request", upstream)
    response = clients["owner"].post(DOWNLOAD, json={"source_id": ids["owned"], "magnet": MAGNET, "path": "accepted"})
    assert response.status_code == 200 and response.cache_control.no_store
    data = response.get_json()["data"]
    assert len(submitted) == 1
    assert data["files"][0]["path"] == submitted[0].removeprefix("/own/") + "/clip.mp4"
    assert data["headers"] == {"Cookie": "download=test-cookie"}
    with offline_app.app_context():
        task = db.session.get(CloudOfflineTask, data["request_id"])
        assert task.upstream_task_id == "offline-1" and task.path == data["path"]
        assert "test-cookie" not in str(vars(task))


def test_offline_submit_timeout_reports_uncertain_cloud_state_without_retry(offline_app, accounts, monkeypatch):
    clients, ids = accounts
    with offline_app.app_context():
        source = db.session.get(StorageSource, ids["owned"])
        source.config = {"base_url": "https://192.0.2.1", "root": "/own", "token": "test-mount-token"}
        db.session.commit()

    offline_app.config["MAGNET_OFFLINE_TIMEOUT_SECONDS"] = 60
    elapsed = 0.0
    resolve = magnet_offline.resolve_magnet

    def resolve_with_clock(*args, **kwargs):
        return resolve(*args, clock=lambda: elapsed, **kwargs)

    calls = []

    def upstream(session, method, url, **options):
        nonlocal elapsed
        path = url.removeprefix("https://192.0.2.1")
        calls.append(path)
        if path == "/api/fs/add_offline_download":
            elapsed = 60.0
            raise requests.Timeout("test-upstream-timeout")
        data = None
        if path == "/api/admin/storage/list":
            data = {"total": 1, "content": [{"mount_path": "/own", "driver": "115 Open", "status": "work"}]}
        else:
            assert path == "/api/fs/mkdir"
        response = Mock(status_code=200)
        response.json.return_value = {"code": 200, "data": data}
        return nullcontext(response)

    monkeypatch.setattr(magnet_offline, "resolve_magnet", resolve_with_clock)
    monkeypatch.setattr(requests.sessions.Session, "request", upstream)
    response = clients["owner"].post(DOWNLOAD, json={"source_id": ids["owned"], "magnet": MAGNET})
    assert response.status_code == 504 and response.cache_control.no_store, (response.get_json(), calls)
    data = response.get_json()["data"]
    assert data["reason"] == "timeout"
    assert data["submission_state"] == "unknown" and data["may_continue"] is True
    assert "url" not in data and data["task_id"] is None
    assert calls == ["/api/admin/storage/list", "/api/fs/mkdir", "/api/fs/add_offline_download"]
    with offline_app.app_context():
        task = db.session.get(CloudOfflineTask, data["request_id"])
        assert task.status == "failed" and task.reason == "timeout"
        assert task.path == data["path"]


def test_served_openapi_documents_offline_session_only_operations(offline_app):
    response = offline_app.test_client().get("/api/v1/openapi.json")
    assert response.status_code == 200
    contract = response.get_json()
    offline = contract["paths"][DOWNLOAD]["post"]
    owner = contract["paths"]["/api/v1/storage/sources/{id}/offline-owner"]["put"]
    assert offline["security"] == owner["security"] == [{"cookieAuth": []}]
    assert set(offline["responses"]) == {"200", "400", "401", "403", "404", "409", "429", "500", "502", "503", "504"}
    assert set(owner["responses"]) == {"200", "400", "401", "403", "404", "409", "503"}
