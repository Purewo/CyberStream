import base64
import hashlib
import json
import re
import sqlite3
from concurrent.futures import ThreadPoolExecutor
from io import BytesIO
from threading import Barrier

import pytest
from sqlalchemy import inspect

from backend.app import create_app
from backend.app.extensions import db
from backend.app.models import AuditLog, Library, LibrarySource, McpAccess, McpSession, MediaResource
from backend.app.models import Movie, StorageSource, User, UserLibraryRule
from backend.app.services.mcp_service import PROTOCOL_VERSIONS
from backend.app.services.mcp_tools import SCOPE_TOOLS, TOOLS
from backend.config import DEFAULT_CORS_ORIGINS

MCP = "/api/v1/mcp"
CONFIG = "/api/v1/admin/mcp/config"
USERS = "/api/v1/admin/mcp/users"
ADMIN_TOKEN = "example-admin-api-token"
ORIGIN = "https://frontend.example.test"
COPY = f"{MCP}/me/token/copy"
COPY_HEADERS = {"Origin": ORIGIN, "X-Cyber-MCP-Copy": "1"}
SCOPES = f"{MCP}/me/token/scopes"
SCOPE_HEADERS = {"Origin": ORIGIN, "X-Cyber-MCP-Scopes": "1"}


def make_app(**overrides):
    return create_app({
        "TESTING": True,
        "SQLALCHEMY_DATABASE_URI": "sqlite:///:memory:",
        "USER_MANAGEMENT_ENABLED": True,
        "SESSION_SECRET": "mcp-test-secret",
        "SECRET_KEY": "mcp-test-secret",
        "BOOTSTRAP_ADMIN_USERNAME": "",
        "API_TOKEN": ADMIN_TOKEN,
        "AUTH_ENABLED": True,
        "MCP_ENABLED": False,
        "CORS_ORIGINS": [ORIGIN],
        **overrides,
    })


@pytest.fixture(autouse=True)
def isolated_token_key(tmp_path, monkeypatch):
    monkeypatch.setattr("backend.config.MCP_TOKEN_DEFAULT_KEY_FILE", str(tmp_path / "private" / "key"))
    monkeypatch.setattr("backend.config.MCP_TOKEN_KEY_FILE", None)


@pytest.fixture
def app():
    return make_app()


def session_client(app, username, role=User.ROLE_USER):
    with app.app_context():
        user = User(username=username, role=role, password_hash="example-private-hash")
        db.session.add(user)
        db.session.commit()
        user_id = user.id
    client = app.test_client()
    with client.session_transaction() as session:
        session.update(user_id=user_id, session_version=1)
    return client, user_id


def bearer(token):
    return {"Authorization": f"Bearer {token}"}


def rpc(client, method, params=None, headers=None, *, id=1):
    payload = {"jsonrpc": "2.0", "method": method}
    if id is not None:
        payload["id"] = id
    if params is not None:
        payload["params"] = params
    return client.post(MCP, json=payload, headers={"Accept": "application/json, text/event-stream", **(headers or {})})


def open_session(client, token, version=PROTOCOL_VERSIONS[0]):
    headers = bearer(token)
    response = rpc(client, "initialize", {
        "protocolVersion": version, "capabilities": {}, "clientInfo": {"name": "test", "version": "1"},
    }, headers)
    assert response.status_code == 200
    assert response.json["result"]["serverInfo"]["name"] == "CyberStream"
    headers["Mcp-Session-Id"] = response.headers["Mcp-Session-Id"]
    headers["MCP-Protocol-Version"] = response.json["result"]["protocolVersion"]
    assert rpc(client, "notifications/initialized", headers=headers, id=None).status_code == 202
    return headers


def issue(client, *, allow_vault=False, scopes=None):
    if scopes is None:
        assert client.patch(f"{MCP}/me", json={"enabled": True}).status_code == 200
    payload = {"allow_vault": allow_vault} if scopes is None else {"scopes": scopes}
    response = client.post(f"{MCP}/me/token", json=payload)
    assert response.status_code == 201
    assert response.headers["Cache-Control"] == "no-store"
    return response.json["data"]["bearer_token"]


def call(client, headers, name, arguments=None):
    response = rpc(client, "tools/call", {"name": name, "arguments": arguments or {}}, headers)
    assert response.status_code == 200
    result = response.json["result"]
    assert json.loads(result["content"][0]["text"]) == result["structuredContent"]
    assert isinstance(result["isError"], bool)
    return result


def tool_names(client, headers):
    return {entry["name"] for entry in rpc(client, "tools/list", headers=headers).json["result"]["tools"]}


def test_scope_management_requires_owner_session_and_valid_requests():
    app = make_app(MCP_ENABLED=True)
    owner, _ = session_client(app, "scope-owner")
    other, _ = session_client(app, "scope-other", User.ROLE_ADMIN)
    anonymous = app.test_client()
    token = issue(owner, scopes=["catalog_read"])
    state = owner.get(SCOPES).json["data"]
    assert state["personal_status"]["token_scope_edit_supported"]
    assert other.get(SCOPES).json["code"] == 40481
    payload = {"scopes": ["resource_path_migrate"], "revision": state["revision"]}
    assert other.patch(SCOPES, json=payload, headers=SCOPE_HEADERS).json["code"] == 40481
    for method in ("GET", "PATCH"):
        for client, credential, code in (
            (anonymous, {}, 40100),
            (owner, bearer(token), 40180),
            (owner, bearer(ADMIN_TOKEN), 40100),
        ):
            response = client.open(SCOPES, method=method, json=payload, headers={**SCOPE_HEADERS, **credential})
            assert response.status_code == 401 and response.json["code"] == code

    for headers in ({}, {"Origin": ORIGIN}, {**SCOPE_HEADERS, "Origin": "https://untrusted.example.test"}):
        assert owner.patch(SCOPES, json=payload, headers=headers).json["code"] == 40385
    assert owner.patch(SCOPES + "?user_id=2", json=payload, headers=SCOPE_HEADERS).json["code"] == 40080
    for scopes in (["new_unknown_scope"], ["catalog_read", "catalog_read"], [["catalog_read"]]):
        assert owner.patch(SCOPES, json={**payload, "scopes": scopes}, headers=SCOPE_HEADERS).json["code"] == 40080
    assert owner.patch(SCOPES, json={**payload, "scopes": ["library_manage"]}, headers=SCOPE_HEADERS).json["code"] == 40310
    assert owner.get(SCOPES).json["data"]["revision"] == state["revision"]


def test_edit_legacy_scope_preserves_identity_and_requires_vault_unlock():
    app = make_app(MCP_ENABLED=True)
    owner, user_id = session_client(app, "legacy-owner")
    token = issue(owner)
    with app.app_context():
        access = db.session.get(McpAccess, f"user:{user_id}")
        access.token_ciphertext = None
        db.session.commit()

    before = owner.get(SCOPES).json["data"]
    assert before["personal_status"]["token"]["legacy"]
    requested = before["scopes"] + ["private_favorites"]
    payload = {"scopes": requested, "revision": before["revision"]}
    assert owner.patch(SCOPES, json=payload, headers=SCOPE_HEADERS).json["code"] == 40341
    assert owner.post("/api/v1/user/vault/password", json={"new_pin": "135790"}).status_code == 200
    assert owner.post("/api/v1/user/vault/lock").status_code == 200
    assert owner.patch(SCOPES, json=payload, headers=SCOPE_HEADERS).json["code"] == 40342
    assert owner.post("/api/v1/user/vault/unlock", json={"pin": "135790"}).status_code == 200
    response = owner.patch(SCOPES, json=payload, headers=SCOPE_HEADERS)
    assert response.status_code == 200, response.json
    after = response.json["data"]
    assert set(requested) == set(after["scopes"])
    assert after["personal_status"]["token"]["vault_access_granted"]
    assert not after["personal_status"]["token"]["legacy"]
    assert not after["personal_status"]["token"]["can_copy"]

    transport = app.test_client()
    headers = open_session(transport, token)
    assert not call(transport, headers, "favorites_list")["isError"]
    response = owner.patch(SCOPES, json={"scopes": before["scopes"], "revision": after["revision"]}, headers=SCOPE_HEADERS)
    assert response.status_code == 200
    assert "favorites_list" not in tool_names(transport, headers)
    assert call(transport, headers, "favorites_list")["structuredContent"]["code"] == 40310


def test_scope_updates_observe_role_policy_and_session_changes():
    app = make_app(MCP_ENABLED=True)
    owner, user_id = session_client(app, "scope-manager", User.ROLE_ADMIN)
    admin = app.test_client()
    issue(owner, scopes=["library_manage"])
    revision = owner.get(SCOPES).json["data"]["revision"]
    payload = {"scopes": ["resource_path_migrate"], "revision": revision}
    for field, code in (("allow_user_self_service", 40381), ("enabled", 40380)):
        assert admin.patch(CONFIG, json={field: False}, headers=bearer(ADMIN_TOKEN)).status_code == 200
        assert owner.get(SCOPES).json["code"] == code
        assert owner.patch(SCOPES, json=payload, headers=SCOPE_HEADERS).json["code"] == code
        assert admin.patch(CONFIG, json={field: True}, headers=bearer(ADMIN_TOKEN)).status_code == 200
    with app.app_context():
        db.session.get(User, user_id).role = User.ROLE_USER
        db.session.commit()
    assert owner.patch(SCOPES, json=payload, headers=SCOPE_HEADERS).json["code"] == 40983
    fresh = owner.get(SCOPES).json["data"]
    assert "library_manage" not in fresh["available_scopes"]
    assert owner.patch(SCOPES, json={**payload, "revision": fresh["revision"]}, headers=SCOPE_HEADERS).status_code == 200
    with app.app_context():
        assert set(db.session.get(McpAccess, f"user:{user_id}").token_scopes) == {"library_manage", "resource_path_migrate"}
        db.session.get(User, user_id).session_version += 1
        db.session.commit()
    assert owner.get(SCOPES).status_code == 401
    assert owner.patch(SCOPES, json=payload, headers=SCOPE_HEADERS).status_code == 401


def test_concurrent_scope_updates_only_save_one_revision(tmp_path):
    app = make_app(MCP_ENABLED=True, SQLALCHEMY_DATABASE_URI=f"sqlite:///{(tmp_path / 'scope-race.db').as_posix()}")
    owner, user_id = session_client(app, "concurrent-owner")
    issue(owner, scopes=["catalog_read"])
    revision = owner.get(SCOPES).json["data"]["revision"]
    start = Barrier(2, timeout=10)

    def update(scopes):
        client = app.test_client()
        with client.session_transaction() as cookie:
            cookie.update(user_id=user_id, session_version=1)
        start.wait()
        response = client.patch(SCOPES, json={"scopes": scopes, "revision": revision}, headers=SCOPE_HEADERS)
        return response.status_code, response.json

    with ThreadPoolExecutor(max_workers=2) as workers:
        results = sorted(workers.map(update, [["history_sync"], ["resource_path_migrate"]]))
    assert [status for status, _ in results] == [200, 409]
    assert results[1][1]["code"] == 40983
    assert owner.get(SCOPES).json["data"] == results[0][1]["data"]


def test_token_copy_survives_restart_and_leaves_session_intact(tmp_path):
    from werkzeug.security import generate_password_hash

    database = tmp_path / "isolated.sqlite"
    config = {"SQLALCHEMY_DATABASE_URI": f"sqlite:///{database.as_posix()}", "MCP_ENABLED": True}
    app = make_app(**config)
    owner, user_id = session_client(app, "copy-owner")
    with app.app_context():
        db.session.get(User, user_id).password_hash = generate_password_hash("example-test-password")
        db.session.commit()
    token = issue(owner, scopes=["catalog_read"])
    headers = open_session(app.test_client(), token)
    state = owner.get(f"{MCP}/me").json["data"]
    assert state["token_copy_supported"] and state["token"]["can_copy"]
    assert token not in json.dumps(state)
    for _ in range(2):
        response = owner.post(COPY, json={}, headers=COPY_HEADERS)
        assert response.status_code == 200
        assert response.cache_control.no_store and response.cache_control.private
        assert response.json["data"]["bearer_token"] == token
        assert response.json["data"]["client_config"]["mcpServers"]["cyberstream"]["headers"]["Authorization"] == f"Bearer {token}"
    assert owner.get(f"{MCP}/me").json["data"] == state
    with app.app_context():
        entry = db.session.get(McpAccess, f"user:{user_id}")
        assert entry.token_ciphertext and token.encode() not in entry.token_ciphertext
        assert all(token not in json.dumps(log.to_dict()) for log in AuditLog.query.all())
        db.engine.dispose()
    assert token.encode() not in database.read_bytes()

    restarted = make_app(**config)
    fresh = restarted.test_client()
    assert fresh.post("/api/v1/auth/login", json={"username": "copy-owner", "password": "example-test-password"}).status_code == 200
    response = fresh.post(COPY, json={}, headers=COPY_HEADERS)
    assert response.json["data"]["bearer_token"] == token
    assert rpc(fresh, "ping", headers=headers).status_code == 200


def test_token_copy_rejects_cross_origin_and_non_owner_requests():
    app = make_app(MCP_ENABLED=True, MCP_ALLOWED_ORIGINS=["https://mcp-client.example.test"])
    admin, _ = session_client(app, "manager", User.ROLE_ADMIN)
    owner, owner_id = session_client(app, "copy-owner")
    other, _ = session_client(app, "other")
    token = issue(owner, scopes=["catalog_read"])
    second = issue(other, scopes=["catalog_read"])
    assert other.post(COPY, json={}, headers=COPY_HEADERS).json["data"]["bearer_token"] == second
    for client in (other, admin):
        assert client.post(COPY, json={"user_id": owner_id}, headers=COPY_HEADERS).status_code == 400
    assert admin.post(COPY, json={}, headers=COPY_HEADERS).status_code == 404
    assert all(not entry["token"]["can_copy"] for entry in admin.get(USERS).json["data"]["items"] if entry["token"])
    for credential in (ADMIN_TOKEN, token):
        for client in (owner, app.test_client()):
            assert client.post(COPY, json={}, headers={**COPY_HEADERS, **bearer(credential)}).status_code == 401
    for attempted_headers in (
        {"Origin": ORIGIN}, {"X-Cyber-MCP-Copy": "1"},
        {**COPY_HEADERS, "Origin": "null"},
        {**COPY_HEADERS, "Origin": "https://frontend.example.test.invalid"},
        {**COPY_HEADERS, "Origin": "https://mcp-client.example.test"},
    ):
        rejected = owner.post(COPY, json={}, headers=attempted_headers)
        assert rejected.status_code == 403 and rejected.cache_control.no_store
    assert owner.get(COPY, headers=COPY_HEADERS).status_code in {403, 405}
    assert owner.post(f"{COPY}?user_id={owner_id}", json={}, headers=COPY_HEADERS).status_code == 400
    same_origin = {"Origin": "http://localhost", "X-Cyber-MCP-Copy": "1"}
    assert owner.post(COPY, json={}, headers=same_origin).json["data"]["bearer_token"] == token
    assert admin.patch(CONFIG, json={"allow_user_self_service": False}).status_code == 200
    assert owner.post(COPY, json={}, headers=COPY_HEADERS).json["code"] == 40381
    assert not owner.get(f"{MCP}/me").json["data"]["token"]["can_copy"]


def test_token_copy_legacy_rotation_disable_and_revoke(tmp_path):
    database = tmp_path / "legacy-copy.sqlite"
    options = {"MCP_ENABLED": True, "SQLALCHEMY_DATABASE_URI": f"sqlite:///{database.as_posix()}"}
    old_app = make_app(**options)
    old_owner, user_id = session_client(old_app, "owner")
    first = issue(old_owner, scopes=["history_sync"])
    old_headers = open_session(old_app.test_client(), first)
    with old_app.app_context():
        db.engine.dispose()
    with sqlite3.connect(database) as connection:
        connection.execute("ALTER TABLE mcp_access DROP COLUMN token_ciphertext")
        connection.execute("ALTER TABLE mcp_access DROP COLUMN token_scope_revision")
    app = make_app(**options)
    owner = app.test_client()
    with owner.session_transaction() as session:
        session.update(user_id=user_id, session_version=1)
    assert owner.post(COPY, json={}, headers=COPY_HEADERS).json["code"] == 40982
    assert not owner.get(f"{MCP}/me").json["data"]["token"]["can_copy"]
    assert rpc(owner, "ping", headers=old_headers).status_code == 200
    old_state = owner.get(SCOPES).json["data"]
    assert owner.patch(SCOPES, json={
        "revision": old_state["revision"],
        "scopes": ["history_sync", "resource_path_migrate"],
    }, headers=SCOPE_HEADERS).status_code == 200
    assert "resources_path_migrate" in tool_names(owner, old_headers)
    current = issue(owner, scopes=["history_sync"])
    assert rpc(owner, "ping", headers=old_headers).status_code == 401
    assert owner.post(COPY, json={}, headers=COPY_HEADERS).json["data"]["bearer_token"] == current
    assert owner.patch(f"{MCP}/me", json={"enabled": False}).status_code == 200
    assert owner.post(COPY, json={}, headers=COPY_HEADERS).json["code"] == 40981
    assert owner.patch(f"{MCP}/me", json={"enabled": True}).status_code == 200
    assert owner.post(COPY, json={}, headers=COPY_HEADERS).json["data"]["bearer_token"] == current
    assert owner.delete(f"{MCP}/me/token").status_code == 200
    assert owner.post(COPY, json={}, headers=COPY_HEADERS).status_code == 404
    with app.app_context():
        assert db.session.get(McpAccess, f"user:{user_id}").token_ciphertext is None


def test_token_copy_binds_ciphertext_and_storage_failure_preserves_key(tmp_path):
    app = make_app(MCP_ENABLED=True)
    owner, owner_id = session_client(app, "owner")
    other, other_id = session_client(app, "other")
    first = issue(owner, scopes=["catalog_read"])
    headers = open_session(app.test_client(), first)
    issue(other, scopes=["history_sync"])
    with app.app_context():
        original = db.session.get(McpAccess, f"user:{owner_id}").token_ciphertext
        db.session.get(McpAccess, f"user:{other_id}").token_ciphertext = original
        db.session.commit()
    assert other.post(COPY, json={}, headers=COPY_HEADERS).json["code"] == 40982

    app.config["MCP_TOKEN_KEY_FILE"] = str(tmp_path / "absent-key")
    assert not owner.get(f"{MCP}/me").json["data"]["token"]["can_copy"]
    assert owner.post(COPY, json={}, headers=COPY_HEADERS).json["code"] == 40982
    response = owner.post(f"{MCP}/me/token", json={"scopes": ["history_sync"]})
    assert (response.status_code, response.json["code"]) == (503, 50380)
    assert rpc(owner, "ping", headers=headers).status_code == 200
    app.config["MCP_TOKEN_KEY_FILE"] = None
    assert owner.post(COPY, json={}, headers=COPY_HEADERS).json["data"]["bearer_token"] == first
    issue(owner, scopes=["history_sync"])
    with app.app_context():
        db.session.get(McpAccess, f"user:{owner_id}").token_ciphertext = original
        db.session.commit()
    assert owner.post(COPY, json={}, headers=COPY_HEADERS).json["code"] == 40982


def test_scoped_issue_validation_rotation_and_revocation():
    app = make_app(MCP_ENABLED=True)
    viewer, user_id = session_client(app, "viewer")
    transport = app.test_client()
    state = viewer.get(f"{MCP}/me").json["data"]
    assert state["scope_version"] == 1
    assert state["available_scopes"] == [
        "catalog_read", "history_sync", "subtitle_access", "private_favorites", "resource_cleanup",
        "resource_path_migrate",
    ]
    for scopes in (None, "catalog_read", ["unknown"], ["catalog_read", "catalog_read"], [True]):
        assert viewer.post(f"{MCP}/me/token", json={"scopes": scopes}).json["code"] == 40080
    for scope in ("library_manage", "user_manage"):
        response = viewer.post(f"{MCP}/me/token", json={"scopes": [scope]})
        assert (response.status_code, response.json["code"]) == (403, 40310)
    assert viewer.post(f"{MCP}/me/token", json={"scopes": ["private_favorites"]}).json["code"] == 40341
    assert viewer.get(f"{MCP}/me").json["data"] == state
    with app.app_context():
        assert db.session.get(McpAccess, f"user:{user_id}") is None

    first = issue(viewer, scopes=["catalog_read"])
    headers = open_session(transport, first)
    state = viewer.get(f"{MCP}/me").json["data"]
    assert state["enabled"] and state["effective_enabled"]
    assert state["token"]["scopes"] == ["catalog_read"]
    assert state["token"]["legacy"] is False
    assert first not in json.dumps(state)
    assert tool_names(transport, headers) == set(SCOPE_TOOLS["catalog_read"])
    assert call(transport, headers, "history_list")["structuredContent"]["code"] == 40310
    assert viewer.post(f"{MCP}/me/token", json={"allow_vault": True}).status_code == 403
    assert rpc(transport, "ping", headers=headers).status_code == 200

    legacy_rotation = viewer.post(f"{MCP}/me/token").json["data"]
    assert legacy_rotation["token"]["scopes"] == ["catalog_read"]
    assert rpc(transport, "ping", headers=headers).status_code == 401
    second = issue(viewer, scopes=[])
    headers = open_session(transport, second)
    assert tool_names(transport, headers) == set()
    assert viewer.patch(f"{MCP}/me", json={"enabled": False}).status_code == 200
    assert rpc(transport, "ping", headers=headers).status_code == 401
    assert viewer.patch(f"{MCP}/me", json={"enabled": True}).status_code == 200
    assert rpc(transport, "ping", headers=headers).status_code == 404
    headers = open_session(transport, second)
    assert viewer.delete(f"{MCP}/me/token").json["data"]["token"] is None
    assert rpc(transport, "ping", headers=headers).status_code == 401
    with app.app_context():
        assert McpSession.query.count() == 0
        assert db.session.get(McpAccess, f"user:{user_id}").token_scopes is None


def test_admin_scopes_are_independent_and_follow_live_role():
    app = make_app(MCP_ENABLED=True)
    admin, admin_id = session_client(app, "manager", User.ROLE_ADMIN)
    _, user_id = session_client(app, "viewer")
    transport = app.test_client()
    with app.app_context():
        library = Library(name="Example", slug="example")
        db.session.add(library)
        db.session.commit()
        library_id = library.id
    library_key = open_session(transport, issue(admin, scopes=["library_manage"]))
    assert tool_names(transport, library_key) == set(SCOPE_TOOLS["library_manage"])
    assert not call(transport, library_key, "system_scan_status")["isError"]
    assert call(transport, library_key, "users_list")["structuredContent"]["code"] == 40310
    assert call(transport, library_key, "jobs_list")["structuredContent"]["code"] == 40310

    users_key = open_session(transport, issue(admin, scopes=["user_manage"]))
    assert rpc(transport, "ping", headers=library_key).status_code == 401
    assert tool_names(transport, users_key) == set(SCOPE_TOOLS["user_manage"])
    assert not call(transport, users_key, "users_list")["isError"]
    assert call(transport, users_key, "system_scan_status")["structuredContent"]["code"] == 40310
    assert call(transport, users_key, "history_list", {"target_user_id": user_id})["isError"]
    rules = {"body": {"rules": [{"library_id": library_id, "mode": "deny"}]}}
    assert call(transport, users_key, "user_library_rules_update", {"user_id": admin_id, **rules})["isError"]
    assert not call(transport, users_key, "user_library_rules_update", {"user_id": user_id, **rules})["isError"]
    with app.app_context():
        assert UserLibraryRule.query.one().user_id == user_id
        db.session.get(User, admin_id).role = User.ROLE_USER
        db.session.commit()
    assert tool_names(transport, users_key) == set()
    assert call(transport, users_key, "users_list")["structuredContent"]["code"] == 40310
    assert admin.get(f"{MCP}/me").json["data"]["token"]["scopes"] == []


def test_library_manage_key_edits_album_movies():
    app = make_app(MCP_ENABLED=True)
    admin, _ = session_client(app, "manager", User.ROLE_ADMIN)
    viewer, _ = session_client(app, "viewer")
    transport = app.test_client()
    with app.app_context():
        library = Library(name="Example", slug="example")
        movies = [
            Movie(title=f"demo {i}", tmdb_id=f"movie/{i}", scraper_source="TMDB", cover=f"/{i}.jpg") for i in range(3)
        ]
        db.session.add_all([library, *movies])
        db.session.commit()
        library_id, ids = library.id, [movie.id for movie in movies]
    manager = open_session(transport, issue(admin, scopes=["catalog_read", "library_manage"]))
    reader = open_session(transport, issue(viewer, scopes=["catalog_read"]))
    names = {"library_memberships", "library_memberships_set", "library_memberships_remove"}
    assert names <= tool_names(transport, manager)
    assert not names & tool_names(transport, reader)
    assert not {"library_create", "library_delete", "library_source_add"} & tool_names(transport, manager)

    def album():
        result = call(transport, manager, "library_movies", {"library_id": library_id})
        return {item["id"] for item in result["structuredContent"]["data"]["items"]}

    def edit(headers, name, body):
        return call(transport, headers, name, {"library_id": library_id, "body": body})

    first = {"mode": "include", "movie_ids": ids[:1]}
    assert edit(reader, "library_memberships_set", first)["structuredContent"]["code"] == 40310
    result = edit(manager, "library_memberships_set", first)
    assert not result["isError"], result
    rest = {"mode": "include", "movie_ids": ids[1:]}
    assert not edit(manager, "library_memberships_set", rest)["isError"]
    assert album() == set(ids)  # Adding more movies keeps the existing ones.
    assert not edit(manager, "library_memberships_remove", {"movie_ids": ids[:1]})["isError"]
    assert album() == set(ids[1:])


def test_management_policy_and_token_lifecycle(app):
    viewer, user_id = session_client(app, "viewer")
    admin, _ = session_client(app, "owner", User.ROLE_ADMIN)
    assert viewer.get(CONFIG).status_code == 403
    assert viewer.get(USERS).status_code == 403
    assert viewer.delete(f"{USERS}/{user_id}/token").status_code == 403
    assert app.test_client().get(f"{MCP}/me", headers=bearer(ADMIN_TOKEN)).status_code == 401
    assert viewer.get(f"{MCP}/me").json["data"]["global_enabled"] is False
    assert viewer.patch(f"{MCP}/me", json={"enabled": True}).json["code"] == 40380
    assert admin.patch(CONFIG, json={"enabled": "true"}).status_code == 400
    assert admin.patch(CONFIG, json={"enabled": True}).status_code == 200
    assert viewer.post(f"{MCP}/me/token").status_code == 409

    first = issue(viewer)
    admin_token = issue(admin)
    assert admin_token != first
    assert viewer.get(f"{MCP}/me").json["data"]["token"]["masked"] != first
    with app.app_context():
        stored = db.session.get(McpAccess, f"user:{user_id}")
        assert stored.token_hash == hashlib.sha256(first.encode()).hexdigest()
        assert stored.token_last_used_at is None
    for path in ("/api/v1/movies", "/api/v1/auth/me", "/api/v1/health", f"{MCP}/me", CONFIG):
        assert viewer.get(path, headers=bearer(first)).status_code == 401
    assert viewer.get("/api/v1/health", headers={"X-Cyber-API-Token": first}).status_code == 401
    headers = open_session(app.test_client(), first)
    assert viewer.get(f"{MCP}/me").json["data"]["token"]["last_used_at"] is not None
    assert first not in admin.get(USERS).get_data(as_text=True)

    assert admin.patch(CONFIG, json={"allow_user_self_service": False}).status_code == 200
    assert rpc(viewer, "ping", headers=headers).status_code == 401
    assert viewer.post(f"{MCP}/me/token").json["code"] == 40381
    assert admin.post(f"{MCP}/me/token").json["code"] == 40381
    assert open_session(app.test_client(), ADMIN_TOKEN)
    assert admin.patch(CONFIG, json={"allow_user_self_service": True}).status_code == 200

    rotated = viewer.post(f"{MCP}/me/token").json["data"]
    second = rotated["bearer_token"]
    assert second != first
    assert rotated["client_config"]["mcpServers"]["cyberstream"]["headers"]["Authorization"] == f"Bearer {second}"
    assert rpc(viewer, "ping", headers=headers).status_code == 401
    new_headers = open_session(app.test_client(), second)

    assert admin.patch(CONFIG, json={"enabled": False}).status_code == 200
    assert rpc(viewer, "ping", headers=new_headers).status_code == 403
    assert admin.patch(CONFIG, json={"enabled": True}).status_code == 200
    with app.app_context():
        user = db.session.get(User, user_id)
        user.is_enabled = False
        db.session.commit()
    assert rpc(viewer, "ping", headers=new_headers).status_code == 401
    assert viewer.get(f"{MCP}/me").status_code == 401
    assert admin.delete(f"{USERS}/{user_id}/token").json["data"]["token"] is None
    assert admin.delete(f"{MCP}/me/token").json["data"]["token"] is None
    with app.app_context():
        logs = AuditLog.query.all()
        assert {log.action for log in logs} >= {
            "mcp.config.update", "mcp.personal.update", "mcp.token.issue", "mcp.token.rotate",
            "mcp.admin.token.revoke", "mcp.token.revoke",
        }
        for log in logs:
            encoded = json.dumps(log.to_dict())
            assert all(token not in encoded for token in (first, second, admin_token))


def test_transport_and_origin():
    app = make_app(MCP_ENABLED=True, MCP_MAX_REQUEST_BYTES=1024)
    client = app.test_client()
    headers = open_session(client, ADMIN_TOKEN, version="2099-01-01")
    assert headers["MCP-Protocol-Version"] == PROTOCOL_VERSIONS[0]
    assert rpc(client, "ping", headers=headers).json == {"jsonrpc": "2.0", "id": 1, "result": {}}
    assert rpc(client, "resources/list", headers=headers).json["result"] == {"resources": []}
    assert rpc(client, "prompts/list", headers=headers).json["result"] == {"prompts": []}
    assert rpc(client, "custom/method", headers=headers).json["error"]["code"] == -32601
    assert rpc(client, "tools/call", {"name": "missing"}, headers).json["error"]["code"] == -32602
    assert rpc(client, "tools/list", headers=bearer(ADMIN_TOKEN)).status_code == 400
    assert rpc(client, "ping", headers={**headers, "MCP-Protocol-Version": "2025-03-26"}).status_code == 400
    assert rpc(client, "ping", headers={**headers, "Origin": "https://untrusted.example.test"}).status_code == 403
    allowed = rpc(client, "ping", headers={**headers, "Origin": ORIGIN})
    assert allowed.headers["Access-Control-Allow-Origin"] == ORIGIN
    assert "Mcp-Session-Id" in allowed.headers["Access-Control-Expose-Headers"]
    assert client.get(MCP, headers=headers).status_code == 405
    assert client.post(MCP, data=b"{" * 1025, content_type="application/json", headers=headers).status_code == 413
    assert client.post(MCP, data=b"}", content_type="application/json", headers=headers).json["error"]["code"] == -32700
    assert client.post(MCP, json=[], headers=headers).json["error"]["code"] == -32600
    assert client.post(MCP, json={"jsonrpc": "2.0", "id": 20, "result": {}}, headers=headers).status_code == 202
    assert rpc(client, "tools/call", {"name": "system_scan"}, headers, id=None).status_code == 400
    assert client.delete(MCP, headers=headers).status_code == 204
    assert rpc(client, "ping", headers=headers).status_code == 404
    with app.app_context():
        assert McpSession.query.count() == 0


@pytest.mark.parametrize("method,path", [("PATCH", CONFIG), ("PATCH", f"{MCP}/me"), ("POST", MCP)])
@pytest.mark.parametrize(("origin", "status"), [
    ("http://localhost", 401),
    ("http://localhost:5173", 401),
    ("http://127.0.0.1", 401),
    ("http://127.0.0.1:5173", 401),
    ("http://tauri.localhost", 401),
    ("https://backend.example.test:40160", 401),
    (None, 401),
    ("", 403),
    ("null", 403),
    ("https://untrusted.example.test", 403),
    ("http://127.0.0.1.evil.example", 403),
    ("http://localhost.evil.example", 403),
])
def test_default_cors_origins(method, path, origin, status):
    client = make_app(
        PROPAGATE_EXCEPTIONS=False,
        CORS_ORIGINS=DEFAULT_CORS_ORIGINS,
        MCP_ALLOWED_ORIGINS=[],
        BACKEND_PUBLIC_BASE_URL="https://backend.example.test:40160/api",
        MCP_ENABLED=True,
    ).test_client()
    response = client.open(
        path, method=method, base_url="https://proxy.example.test",
        json={"enabled": True}, headers={} if origin is None else {"Origin": origin},
    )
    assert response.status_code == status
    if path == MCP:
        assert response.json["error"]["code"] == (-32001 if status == 401 else -32003)
        if origin and status == 401:
            assert response.headers["Access-Control-Allow-Origin"] == origin
    else:
        assert response.json["code"] == (40100 if status == 401 else 40385)


def test_management_allows_request_host_with_default_cors_origins():
    client = make_app(
        CORS_ORIGINS=DEFAULT_CORS_ORIGINS, MCP_ALLOWED_ORIGINS=[], BACKEND_PUBLIC_BASE_URL="",
    ).test_client()
    origin = "https://backend.example.test:40160"
    response = client.patch(CONFIG, base_url=origin, json={"enabled": True}, headers={"Origin": origin})
    assert response.status_code == 401
    assert response.json["code"] == 40100


@pytest.mark.parametrize(("origin", "status"), [
    ("https://mcp.example.test", 401),
    ("https://mcp.example.test.evil.example", 403),
    ("https://wildcard.example.test", 403),
    ("https://*.example.test", 403),
])
def test_mcp_origin_patterns_require_full_match_and_ignore_wildcard_strings(origin, status):
    client = make_app(
        MCP_ENABLED=True,
        MCP_ALLOWED_ORIGINS=[re.compile(r"https://mcp\.example\.test"), "https://*.example.test"],
    ).test_client()
    assert rpc(client, "initialize", headers={"Origin": origin}).status_code == status


def test_shared_admin_token_respects_existing_auth_opt_out():
    client = make_app(MCP_ENABLED=True, AUTH_ENABLED=False).test_client()
    assert rpc(client, "initialize", {"protocolVersion": PROTOCOL_VERSIONS[0]}, bearer(ADMIN_TOKEN)).status_code == 401


def test_visibility_and_personal_tools_follow_rest():
    app = make_app(MCP_ENABLED=True)
    viewer, user_id = session_client(app, "viewer")
    other, other_id = session_client(app, "other")
    with app.app_context():
        source = StorageSource(name="source", type="local", config={"root_path": "."})
        db.session.add(source)
        db.session.flush()
        catalog = []
        for label in ("allowed", "blocked"):
            movie = Movie(tmdb_id=f"movie/{label}", title=label, scraper_source="TMDB", cover=f"/{label}.jpg")
            library = Library(name=label, slug=label)
            db.session.add_all([movie, library])
            db.session.flush()
            resource = MediaResource(movie_id=movie.id, source_id=source.id, path=f"{label}/film.mkv")
            db.session.add_all([resource, LibrarySource(library_id=library.id, source_id=source.id, root_path=label)])
            db.session.flush()
            catalog.append((movie.id, library.id, resource.id))
        for uid in (user_id, other_id):
            db.session.add(UserLibraryRule(user_id=uid, library_id=catalog[0][1], mode="allow"))
        db.session.commit()

    assert viewer.post("/api/v1/user/vault/password", json={"new_pin": "135790"}).status_code == 200
    assert other.post("/api/v1/user/vault/password", json={"new_pin": "246801"}).status_code == 200
    basic_headers = open_session(app.test_client(), issue(viewer))
    assert call(viewer, basic_headers, "favorites_list")["structuredContent"]["code"] == 40310
    scopes = ["catalog_read", "history_sync", "subtitle_access", "private_favorites"]
    viewer_headers = open_session(app.test_client(), issue(viewer, scopes=scopes))
    other_headers = open_session(app.test_client(), issue(other, scopes=scopes))
    assert rpc(viewer, "ping", headers={**viewer_headers, "Authorization": other_headers["Authorization"]}).status_code == 404
    listed = rpc(viewer, "tools/list", headers=viewer_headers).json["result"]["tools"]
    names = {tool["name"] for tool in listed}
    assert {"movie_resources", "subtitles_online_preview", "history_list"} <= names
    assert not ({"users_list", "library_scan", "subtitles_upload", "subtitle_delete", "storage_offline_download"} & names)
    assert call(viewer, viewer_headers, "users_list")["isError"] is True

    visible, denied = catalog
    for name, field, value, rest_path in (
        ("movie_detail", "movie_id", denied[0], f"/movies/{denied[0]}"),
        ("movie_resources", "movie_id", denied[0], f"/movies/{denied[0]}/resources"),
        ("library_detail", "library_id", denied[1], f"/libraries/{denied[1]}"),
        ("playback_info", "resource_id", denied[2], f"/resources/{denied[2]}/external-playback"),
    ):
        result = call(viewer, viewer_headers, name, {field: value})
        assert result["isError"] is True
        assert result["structuredContent"]["code"] == viewer.get(f"/api/v1{rest_path}").json["code"]
    filtered = call(viewer, viewer_headers, "movies_search", {"query": {"page": 1, "page_size": 4}})
    assert filtered["structuredContent"]["data"] == viewer.get("/api/v1/movies?page=1&page_size=4").json["data"]
    assert {item["id"] for item in filtered["structuredContent"]["data"]["items"]} == {visible[0]}
    assert call(viewer, viewer_headers, "favorite_add", {"movie_id": visible[0]})["isError"] is False
    assert call(viewer, viewer_headers, "favorite_get", {"movie_id": visible[0]})["structuredContent"]["data"]["is_favorite"]
    assert not call(other, other_headers, "favorite_get", {"movie_id": visible[0]})["structuredContent"]["data"]["is_favorite"]
    assert viewer.post("/api/v1/user/vault/password", json={"current_pin": "135790", "new_pin": "384651"}).status_code == 200
    assert call(viewer, viewer_headers, "favorites_list")["structuredContent"]["code"] == 40342
    admin_headers = open_session(app.test_client(), ADMIN_TOKEN)
    assert call(viewer, admin_headers, "history_list")["isError"] is True
    target = {"target_user_id": user_id}
    assert call(viewer, viewer_headers, "history_clear", target)["isError"]
    assert call(viewer, admin_headers, "favorites_list", target)["structuredContent"]["code"] == 40342
    assert not call(viewer, admin_headers, "history_list", target)["isError"]
    admin, admin_id = session_client(app, "manager", User.ROLE_ADMIN)
    manager = open_session(app.test_client(), issue(admin, scopes=["catalog_read", "history_sync", "user_manage"]))
    progress = {"body": {"resource_id": visible[2], "position_sec": 30, "total_duration": 300}}
    assert not call(viewer, manager, "history_report", progress)["isError"]
    assert not call(viewer, admin_headers, "history_report", {**target, **progress})["isError"]
    from backend.app.models import History
    with app.app_context():
        assert {row.user_id for row in History.query.all()} == {admin_id, user_id}
    assert not call(viewer, manager, "history_clear", target)["isError"]
    with app.app_context():
        assert History.query.one().user_id == admin_id
        assert AuditLog.query.filter_by(action="mcp.user.access", actor_user_id=admin_id).one().target_id == str(user_id)
    assert call(viewer, manager, "favorites_list", target)["structuredContent"]["code"] == 40310

    assert not call(viewer, viewer_headers, "history_report", progress)["isError"]
    subtitle_change = {"resource_id": visible[2], "body": {"zhSize": 70}}
    assert not call(viewer, viewer_headers, "subtitle_settings_update", subtitle_change)["isError"]
    resources = {"movie_id": visible[0]}
    full_item = call(viewer, viewer_headers, "movie_resources", resources)["structuredContent"]["data"]["items"][0]
    assert full_item["user_data"]["position_sec"] == 30
    assert full_item["playback"]["subtitles"]["settings"]["zhSize"] == 70
    browse_only = open_session(app.test_client(), issue(viewer, scopes=["catalog_read"]))
    limited_item = call(viewer, browse_only, "movie_resources", resources)["structuredContent"]["data"]["items"][0]
    assert limited_item["user_data"] is None
    assert "settings" not in limited_item["playback"]["subtitles"]
    assert call(viewer, browse_only, "subtitle_settings", {"resource_id": visible[2]})["structuredContent"]["code"] == 40310

    with app.app_context():
        db.session.add(UserLibraryRule(user_id=admin_id, library_id=visible[1], mode="allow"))
        db.session.commit()
    assert call(viewer, manager, "movie_detail", {"movie_id": denied[0]})["structuredContent"]["code"] == 40320
    subtitle_manager = open_session(app.test_client(), issue(admin, scopes=["subtitle_access", "user_manage"]))
    scoped_subtitles = call(viewer, subtitle_manager, "subtitle_settings", {"resource_id": visible[2], **target})
    assert scoped_subtitles["structuredContent"]["data"]["settings"]["zhSize"] == 70
    own_subtitles = call(viewer, subtitle_manager, "subtitle_settings", {"resource_id": visible[2]})
    assert own_subtitles["structuredContent"]["data"]["customized"] is False
    assert call(viewer, admin_headers, "history_clear", {"target_user_id": True})["isError"]
    assert call(viewer, admin_headers, "history_clear", {"target_user_id": 999999})["isError"]
    assert app.test_client().get("/api/v1/admin/users", headers={
        "Cyberstream-Mcp-Principal": "admin", "Mcp-Session-Id": admin_headers["Mcp-Session-Id"],
    }).status_code == 401


def test_local_mode_restricts_management_and_reserves_bearer(tmp_path):
    database = tmp_path / "legacy.sqlite"
    with sqlite3.connect(database) as conn:
        conn.execute("CREATE TABLE legacy_marker (value TEXT)")
        conn.execute("INSERT INTO legacy_marker VALUES ('keep')")
    config = {
        "SQLALCHEMY_DATABASE_URI": f"sqlite:///{database.as_posix()}",
        "USER_MANAGEMENT_ENABLED": False,
        "API_TOKEN": "",
        "AUTH_ENABLED": False,
    }
    app = make_app(**config)
    client = app.test_client()
    assert client.get(CONFIG, base_url="http://other.example.test").status_code == 401
    assert client.get(CONFIG, environ_overrides={"REMOTE_ADDR": "198.51.100.10"}).status_code == 401
    assert client.patch(CONFIG, json={"enabled": True}, headers={"Origin": "https://evil.example.test"}).status_code == 403
    assert client.get(CONFIG).json["data"]["enabled"] is False
    assert client.patch(CONFIG, json={"enabled": True}).status_code == 200
    token = issue(client)
    assert client.get(f"{MCP}/me").json["data"]["mode"] == "local"
    assert client.get(f"{MCP}/me").json["data"]["token_copy_supported"] is False
    assert client.get(f"{MCP}/me").json["data"]["token_scope_edit_supported"] is False
    assert client.get(SCOPES).status_code == 401
    assert client.post(COPY, json={}, headers=COPY_HEADERS).status_code == 401
    assert client.get("/api/v1/movies", headers=bearer(token)).status_code == 401
    assert client.get(USERS).json["data"]["items"][0]["user_id"] is None
    with sqlite3.connect(database) as conn:
        conn.execute("ALTER TABLE mcp_access DROP COLUMN token_scopes")
    restarted = make_app(**config, MCP_ENABLED=False)
    rest_client = restarted.test_client()
    assert rest_client.get(CONFIG).json["data"]["enabled"] is True
    token_state = rest_client.get(f"{MCP}/me").json["data"]["token"]
    assert token_state["legacy"] is True
    assert token_state["scopes"] == ["catalog_read", "history_sync", "subtitle_access"]
    headers = open_session(rest_client, token)
    assert call(rest_client, headers, "history_list")["isError"] is False
    assert rest_client.delete(f"{MCP}/me/token").status_code == 200
    assert rpc(rest_client, "ping", headers=headers).status_code == 401
    with restarted.app_context():
        assert {"mcp_config", "mcp_access", "mcp_sessions"} <= set(inspect(db.engine).get_table_names())
    with sqlite3.connect(database) as conn:
        assert conn.execute("SELECT value FROM legacy_marker").fetchall() == [("keep",)]


@pytest.mark.parametrize("encoded", [False, True])
def test_subtitle_upload_and_preview_call_existing_route(tmp_path, monkeypatch, encoded):
    from backend.app.api import player_routes

    app = make_app(MCP_ENABLED=True)
    with app.app_context():
        source = StorageSource(name="local", type="local", config={"root_path": str(tmp_path)})
        movie = Movie(tmdb_id="movie/fixture", title="Fixture")
        db.session.add_all([source, movie])
        db.session.flush()
        resource = MediaResource(movie_id=movie.id, source_id=source.id, path="film.mkv", filename="film.mkv")
        db.session.add(resource)
        db.session.flush()
        resource_id = resource.id
        db.session.commit()

    text = "1\n00:00:00,000 --> 00:00:02,000\n字幕\n"
    client = app.test_client()
    headers = open_session(client, ADMIN_TOKEN)
    body = {"filename": "test.srt", "set_default": True}
    if encoded:
        body["content_base64"] = base64.b64encode(text.encode()).decode()
    else:
        body["content"] = text
    captured = []

    def upload(resource, storage, *, set_default):
        captured.append((resource.id, storage.filename, storage.read(), set_default))
        return {"saved": True}

    monkeypatch.setattr(player_routes, "upload_resource_subtitle", upload)
    result = call(client, headers, "subtitles_upload", {"resource_id": resource_id, "body": body})
    assert result["isError"] is False
    assert captured == [(resource_id, "test.srt", text.encode(), "true")]
    rest = client.post(f"/api/v1/resources/{resource_id}/subtitles/upload", data={
        "file": (BytesIO(text.encode()), "test.srt"), "set_default": "true",
    }, headers=bearer(ADMIN_TOKEN))
    assert result["structuredContent"]["data"] == rest.json["data"]
    assert call(client, headers, "subtitles_upload", {
        "resource_id": resource_id, "body": {**body, "filename": "../test.srt"},
    })["isError"] is True

    monkeypatch.setattr(player_routes, "download_online_subtitle", lambda *args, **kwargs: {
        "filename": "中文.srt", "mime_type": "text/plain", "meta": {}, "content": text.encode(),
    })
    preview = call(client, headers, "subtitles_online_preview", {
        "resource_id": resource_id, "body": {"candidate_id": "example"},
    })["structuredContent"]["data"]
    assert preview == {"filename": "中文.srt", "content": text, "truncated": False}


def test_catalog_routes_and_redaction(monkeypatch):
    from backend.app.utils.response import api_response

    app = make_app(
        MCP_ENABLED=True, TMDB_TOKEN="tmdb-test-private-token",
        MANAGED_ALIST_BASE_URL="http://managed.internal.test:5244",
        MANAGED_ALIST_TOKEN="managed-test-private-token",
    )
    with app.test_request_context():
        adapter = app.url_map.bind("localhost")
        sample = {
            "movie_id": "00000000-0000-4000-8000-000000000001", "resource_id": "00000000-0000-4000-8000-000000000001",
            "library_id": 1, "source_id": 1, "binding_id": 1, "user_id": 1,
            "season": 0, "job_id": "one", "subtitle_id": "one", "kind": "poster",
        }
        for tool in TOOLS.values():
            endpoint, _ = adapter.match("/api/v1" + tool.path.format(**sample), method=tool.method)
            assert not endpoint.startswith("mcp.")
    monkeypatch.setitem(app.view_functions, "storage.get_source_health", lambda id: api_response(data={
        "password_hash": "a-user-hash",
        "token": "managed-test-private-token",
        "message": (
            "tmdb-test-private-token http://MANAGED.internal.test:5244/api "
            "MANAGED.internal.test:5244 http://127.0.0.1:5004/api/v1/health"
        ),
        "nested": {"headers": {"Authorization": "Bearer credential"}, "echo": "scrypt:32768:8:1$salt$digest"},
    }))
    client = app.test_client()
    headers = open_session(client, ADMIN_TOKEN)
    result = call(client, headers, "storage_health", {"source_id": 1})
    serialized = json.dumps(result)
    for value in ("a-user-hash", "managed-test-private-token", "tmdb-test-private-token", "managed.internal.test",
                  "MANAGED.internal.test", "Bearer credential", "32768:8:1"):
        assert value not in serialized
    assert "http://127.0.0.1:5004/api/v1/health" in serialized
    assert {entry["name"] for entry in rpc(client, "tools/list", headers=headers).json["result"]["tools"]} == {
        name for name, tool in TOOLS.items() if tool.access != "scoped_admin"
    }


def test_offline_tool_requires_source_owner(monkeypatch):
    from backend.app.services import magnet_offline

    app = make_app(MCP_ENABLED=True)
    viewer, user_id = session_client(app, "viewer")
    _, other_id = session_client(app, "other")
    with app.app_context():
        source = StorageSource(name="private", type="local", config={"root_path": "."}, owner_user_id=user_id)
        db.session.add(source)
        db.session.commit()
        source_id = source.id
    submitted = []

    def resolve(source, magnet, path, *, check_access, user_id):
        check_access()
        submitted.append((source.id, user_id))
        return {"source_id": source.id, "provider": "test", "submission_state": "submitted"}

    monkeypatch.setattr(magnet_offline, "resolve_magnet", resolve)
    transport = app.test_client()
    headers = open_session(transport, issue(viewer))
    args = {"body": {"source_id": source_id, "magnet": "magnet:?xt=urn:btih:" + "1" * 40, "path": "incoming"}}
    assert call(transport, headers, "storage_offline_download", args)["structuredContent"]["code"] == 40310
    admin_headers = open_session(transport, ADMIN_TOKEN)
    denied = call(transport, admin_headers, "storage_offline_download", {**args, "target_user_id": other_id})
    assert denied["isError"] is True
    assert denied["structuredContent"]["code"] == 40402
    assert not submitted
    allowed = call(transport, admin_headers, "storage_offline_download", {**args, "target_user_id": user_id})
    assert allowed["isError"] is False
    assert submitted == [(source_id, user_id)]


def test_resources_delete_only_selected_indexes(tmp_path):
    from uuid import uuid4
    from backend.app.models import History, ResourceSubtitle, UserSubtitleSetting

    app = make_app(MCP_ENABLED=True)
    admin, aid = session_client(app, "manager", User.ROLE_ADMIN)
    viewer, _ = session_client(app, "viewer")
    transport = app.test_client()
    headers = open_session(transport, issue(admin, scopes=["library_manage"]))
    reader = open_session(transport, issue(viewer, scopes=["catalog_read"]))
    name = "resources_delete"
    assert name in tool_names(transport, headers)
    assert name not in tool_names(transport, reader)
    video = tmp_path / "old.mp4"
    subtitle = tmp_path / "old.srt"
    video.write_bytes(b"video")
    subtitle.write_bytes(b"subtitle")
    with app.app_context():
        movie = Movie(title="demo", tmdb_id="demo", scraper_source="TMDB")
        db.session.add(movie)
        db.session.flush()
        mid = movie.id
        old = MediaResource(movie_id=mid, path=str(video))
        new = MediaResource(movie_id=mid, path="new.mp4")
        db.session.add_all([old, new])
        db.session.flush()
        a, b = old.id, new.id
        db.session.add_all([History(resource_id=a, progress=33, user_id=aid),
                            UserSubtitleSetting(resource_id=a, user_id=aid),
                            ResourceSubtitle(resource_id=a, candidate_id="test", filename="old.srt",
                                             storage_path=str(subtitle), format="srt", mime_type="text/plain")])
        db.session.commit()
    assert call(transport, reader, name, {"resource_id": a})["isError"]
    assert call(transport, headers, name, {"resource_id": a, "delete_files": True})["isError"]
    assert call(transport, headers, name, {"resource_ids": [a] * 101})["isError"]
    from sqlalchemy import text
    with app.app_context():
        db.session.execute(text("""
            CREATE TRIGGER fail_one BEFORE DELETE ON media_resources
            WHEN OLD.path = 'new.mp4' BEGIN SELECT RAISE(ABORT, 'test failure'); END
        """))
        db.session.commit()
    ids = [b, a, a, "bad", str(uuid4())]
    data = call(transport, headers, name, {"resource_ids": ids})["structuredContent"]["data"]
    assert data["mode"] == "global" and data["hidden"] == 0
    assert [x["status"] for x in data["results"]] == [
        "database_error", "deleted", "duplicate", "invalid_id", "not_found",
    ]
    assert data["deleted"] == 1 and data["failed"] == 4
    with app.app_context():
        db.session.execute(text("DROP TRIGGER fail_one"))
        db.session.commit()
        assert MediaResource.query.one().id == b
        assert History.query.one().resource_id is None and History.query.one().progress == 33
        assert ResourceSubtitle.query.count() == UserSubtitleSetting.query.count() == 0
    assert call(transport, headers, name, {"resource_id": b})["structuredContent"]["data"]["deleted"] == 1
    with app.app_context():
        assert Movie.query.one().id == mid and MediaResource.query.count() == 0
    assert video.read_bytes() == b"video" and subtitle.read_bytes() == b"subtitle"


def test_personal_resource_cleanup_filters_only_its_owner_after_reopen(tmp_path):
    from uuid import uuid4
    from backend.app.models import History, ResourceSubtitle, UserHiddenResource

    database = tmp_path / "personal.sqlite"
    config = {"MCP_ENABLED": True, "SQLALCHEMY_DATABASE_URI": f"sqlite:///{database.as_posix()}"}
    app = make_app(**config)
    with app.app_context():
        db.engine.dispose()
    with sqlite3.connect(database) as connection:
        connection.execute("DROP TABLE user_hidden_resources")
    app = make_app(**config)
    owner, owner_id = session_client(app, "owner")
    other, other_id = session_client(app, "other")
    reader, _ = session_client(app, "legacy")
    video = tmp_path / "visible"
    video.mkdir()
    (video / "needle.mp4").write_bytes(b"sample video")
    subtitle = tmp_path / "sample.srt"
    subtitle.write_bytes(b"sample subtitle")
    with app.app_context():
        source = StorageSource(name="local", type="local", config={"root_path": str(tmp_path)}, owner_user_id=owner_id)
        library = Library(name="Allowed", slug="allowed")
        series = Movie(title="Example series", tmdb_id="tv/99", scraper_source="TMDB", cover="/fiction.jpg")
        blocked = Movie(title="Other series", tmdb_id="tv/100", scraper_source="TMDB", cover="/other.jpg")
        db.session.add_all([source, library, series, blocked])
        db.session.flush()
        mid, sid = series.id, source.id
        old, kept, secret = [
            MediaResource(movie_id=movie_id, source_id=sid, path=path, filename=path.split("/")[-1], season=season, episode=1)
            for movie_id, path, season in (
                (mid, "visible/needle.mp4", 1), (mid, "visible/other.mp4", 2),
                (blocked.id, "restricted/third.mp4", 1),
            )
        ]
        db.session.add_all([old, kept, secret, LibrarySource(library_id=library.id, source_id=sid, root_path="visible")])
        for uid in (owner_id, other_id):
            db.session.add(UserLibraryRule(user_id=uid, library_id=library.id, mode="allow"))
        db.session.flush()
        a, b, c = old.id, kept.id, secret.id
        db.session.add_all([
            History(resource_id=a, progress=33, user_id=owner_id),
            ResourceSubtitle(resource_id=a, candidate_id="test", filename="sample.srt",
                             storage_path=str(subtitle), format="srt", mime_type="text/plain"),
        ])
        db.session.commit()
    transport = app.test_client()
    token = issue(owner, scopes=["resource_cleanup", "catalog_read", "history_sync"])
    headers = open_session(transport, token)
    legacy = open_session(transport, issue(reader))
    assert "resources_delete" not in tool_names(transport, legacy)
    assert "resources_delete" in tool_names(transport, headers)
    name = "resources_delete"
    assert call(transport, legacy, name, {"resource_id": a})["structuredContent"]["code"] == 40310
    assert call(transport, headers, name, {"resource_id": a, "target_user_id": other_id})["isError"]
    assert call(transport, headers, name, {"resource_ids": [a] * 101})["isError"]
    assert owner.post("/api/v1/resources/delete-index", json={"resource_id": a}).status_code == 403
    path = f"/api/v1/movies/{mid}"
    assert owner.get(path + "/resources").json["data"]["summary"]["total_items"] == 2
    assert owner.get(f"/api/v1/resources/{a}/external-playback").status_code == 200
    data = call(transport, headers, name, {"resource_id": a})["structuredContent"]["data"]
    assert (data["mode"], data["deleted"], data["hidden"], data["results"][0]["status"]) == ("personal", 0, 1, "hidden")

    def assert_personal_view(client, peer):
        response = client.get(path + "/resources")
        assert response.cache_control.private and response.cache_control.no_store
        data = response.json["data"]
        assert [row["id"] for row in data["items"]] == [b]
        assert data["summary"]["total_items"] == data["summary"]["playback_source_count"] == 1
        assert a not in json.dumps(client.get(path).json["data"])
        assert [card["season"] for card in client.get(path).json["data"]["season_cards"]] == [2]
        assert [season["season"] for season in client.get(path + "/seasons").json["data"]["items"]] == [2]
        assert client.get(f"/api/v1/resources/{a}/external-playback").status_code == 403
        assert peer.get(path + "/resources").json["data"]["summary"]["total_items"] == 2
        assert peer.get(f"/api/v1/resources/{a}/external-playback").status_code == 200
        assert not client.get("/api/v1/movies?keyword=needle").json["data"]["items"]
        assert peer.get("/api/v1/movies?keyword=needle").json["data"]["items"]

    assert_personal_view(owner, other)
    app = make_app(**config)
    owner, other = app.test_client(), app.test_client()
    for client, uid in ((owner, owner_id), (other, other_id)):
        with client.session_transaction() as session:
            session.update(user_id=uid, session_version=1)
    assert_personal_view(owner, other)
    transport = app.test_client()
    grouped = call(transport, headers, "movie_resources", {"movie_id": mid})["structuredContent"]["data"]
    assert [row["id"] for row in grouped["items"]] == [b]
    assert call(transport, headers, "playback_info", {"resource_id": a})["isError"]
    args = {"resource_ids": [b, c, str(uuid4()), a, b, "bad"]}
    mixed = call(transport, headers, name, args)["structuredContent"]["data"]
    assert [row["status"] for row in mixed["results"]] == [
        "hidden", "not_found", "not_found", "not_found", "duplicate", "invalid_id",
    ]
    with app.app_context():
        assert History.query.one().resource_id == a and ResourceSubtitle.query.one().resource_id == a
        assert MediaResource.query.count() == 3
        assert {(row.user_id, row.resource_id) for row in UserHiddenResource.query.all()} == {(owner_id, a), (owner_id, b)}
        assert AuditLog.query.filter_by(action="mcp.resource.index.hide", actor_user_id=owner_id).count() == 2
        new = MediaResource(movie_id=mid, source_id=sid, path="visible/new.mp4", season=3, episode=1)
        db.session.add(new)
        db.session.commit()
        new_id = new.id
    assert [row["id"] for row in owner.get(path + "/resources").json["data"]["items"]] == [new_id]
    assert other.get(path + "/resources").json["data"]["summary"]["total_items"] == 3
    assert (video / "needle.mp4").read_bytes() == b"sample video" and subtitle.read_bytes() == b"sample subtitle"
    admin, _ = session_client(app, "manager", User.ROLE_ADMIN)
    personal = open_session(transport, issue(admin, scopes=["resource_cleanup", "catalog_read"]))
    result = call(transport, personal, name, {"resource_id": new_id})["structuredContent"]["data"]
    assert result["mode"] == "personal" and result["hidden"] == 1
    assert admin.get(path + "/resources").json["data"]["summary"]["total_items"] == 2
    assert other.get(path + "/resources").json["data"]["summary"]["total_items"] == 3
    manager = open_session(transport, issue(admin, scopes=["resource_cleanup", "library_manage"]))
    result = call(transport, manager, name, {"resource_id": new_id})["structuredContent"]["data"]
    assert result["mode"] == "global" and result["deleted"] == 1
    assert other.get(path + "/resources").json["data"]["summary"]["total_items"] == 2


def test_signed_episode_metadata():
    from backend.app.services.episode_diagnostics import build_season_episode_diagnostics
    app = make_app(MCP_ENABLED=True)
    admin, _ = session_client(app, "manager", User.ROLE_ADMIN)
    client = app.test_client()
    headers = open_session(client, issue(admin, scopes=["library_manage"]))
    with app.app_context():
        movie = Movie(title="demo", tmdb_id="demo", scraper_source="TMDB")
        db.session.add(movie)
        db.session.flush()
        mid = movie.id
        rows = [MediaResource(movie_id=mid, path=f"{i}.mp4", season=2, episode=i) for i in range(1, 6)]
        db.session.add_all(rows)
        db.session.commit()
        ids = [row.id for row in rows]

    def edit(**body):
        return call(client, headers, "resource_metadata_edit", {"resource_id": ids[2], "body": body})

    assert not edit(episode=-2, title="前瞻篇")["isError"]
    batch = call(client, headers, "resources_metadata_edit", {
        "movie_id": mid, "body": {"items": [{"id": ids[3], "episode": 0}, {"id": ids[4], "episode": -1}]}})
    assert not batch["isError"], batch
    for invalid in (True, 1.5, "bad", -2147483649):
        assert edit(episode=invalid)["isError"]
    assert edit(season=-1)["isError"]
    with app.app_context():
        rows = db.session.query(MediaResource).order_by(MediaResource.episode).all()
        assert [r.episode for r in rows] == [-2, -1, 0, 1, 2]
        assert rows[0].get_display_title() == "前瞻篇"
        assert not build_season_episode_diagnostics(rows, 2)["issue_codes"]
