from concurrent.futures import ThreadPoolExecutor
from threading import Barrier
from types import SimpleNamespace

import pytest
from sqlalchemy import event, select
from sqlalchemy.exc import IntegrityError

from backend.app.extensions import db
from backend.app.models import (
    History, Library, LibraryMovieMembership, LibraryShare, LibrarySource, McpAccess, MediaResource, Movie,
    ResourceSubtitle, ResourceSubtitleSetting, StorageSource, User, UserFavorite,
)
from backend.app.services import resource_path_migration
from tests.test_mcp_service import (
    ADMIN_TOKEN, SCOPES, SCOPE_HEADERS, bearer, call, issue, make_app, open_session, rpc, session_client, tool_names,
)


SINGLE = "/api/v1/resources/path-migrate"
BATCH = "/api/v1/resources/path-prefix-migrate"
ADMIN = bearer(ADMIN_TOKEN)


@pytest.fixture
def app(tmp_path, monkeypatch):
    monkeypatch.setattr("backend.config.MCP_TOKEN_DEFAULT_KEY_FILE", str(tmp_path / "private" / "key"))
    monkeypatch.setattr("backend.config.MCP_TOKEN_KEY_FILE", None)
    return make_app(MCP_ENABLED=True, SQLALCHEMY_DATABASE_URI=f"sqlite:///{(tmp_path / 'migration.db').as_posix()}")


def add_resource(source, path):
    movie = Movie(title=path, scraper_source="MANUAL", catalog_visibility_status="published")
    db.session.add(movie)
    db.session.flush()
    resource = MediaResource(movie_id=movie.id, source_id=source.id, path=path, filename=path.rsplit("/", 1)[-1],
                             size=42, season=1, episode=2, label="original", tech_specs={"test": "retained"})
    db.session.add(resource)
    db.session.flush()
    return resource


def add_local(root, name):
    root.mkdir()
    source = StorageSource(name=name, type="local", config={"root_path": str(root)})
    db.session.add(source)
    db.session.flush()
    return source


def snapshot(model):
    return db.session.execute(select(model.__table__)).mappings().all()


def test_same_key_scope_change_reaches_existing_mcp_session_on_another_app(app, tmp_path):
    owner, owner_id = session_client(app, "owner", User.ROLE_ADMIN)
    base_scopes = ["catalog_read", "library_manage"]
    token = issue(owner, scopes=base_scopes)
    with app.app_context():
        root = tmp_path / "storage"
        source = add_local(root, "source")
        resource = add_resource(source, "Old/film.mkv")
        (root / "New").mkdir()
        (root / "New" / "film.mkv").write_bytes(b"isolated media")
        access = db.session.get(McpAccess, f"user:{owner_id}")
        access.token_scopes = base_scopes + ["future_scope"]
        db.session.commit()
        source_id, resource_id = source.id, resource.id
        identity = (access.token_hash, access.token_ciphertext, access.token_created_at)

    second_app = make_app(MCP_ENABLED=True, SQLALCHEMY_DATABASE_URI=app.config["SQLALCHEMY_DATABASE_URI"])
    transport = second_app.test_client()
    headers = open_session(transport, token)
    bodies = {
        "resources_path_migrate": {"resource_id": resource_id, "new_path": "New/film.mkv", "dry_run": True},
        "resources_path_prefix_migrate": {"old_storage_source_id": source_id, "old_prefix": "Old", "new_prefix": "New"},
    }
    names = set(bodies)
    albums = {"library_memberships", "library_memberships_set", "library_memberships_remove"}

    def check_transport(granted):
        visible = tool_names(transport, headers)
        assert albums <= visible
        assert visible & names == (names if granted else set())
        for tool, body in bodies.items():
            result = call(transport, headers, tool, {"body": body})
            assert result["isError"] is not granted, result
            if granted:
                data = result["structuredContent"]["data"]
                assert data["dry_run"] is True
                if tool == "resources_path_prefix_migrate":
                    assert data["migratable"] == 1
            else:
                assert result["structuredContent"]["code"] == 40310

    check_transport(False)
    initial = owner.get(SCOPES).json["data"]
    assert set(initial["scopes"]) == set(base_scopes)
    grant = {"scopes": base_scopes + ["resource_path_migrate"], "revision": initial["revision"]}
    response = owner.patch(SCOPES, json=grant, headers=SCOPE_HEADERS)
    assert response.status_code == 200, response.json
    assert response.cache_control.no_store
    assert token not in response.get_data(as_text=True)
    updated = response.json["data"]
    assert updated["revision"] != initial["revision"]
    check_transport(True)

    response = owner.patch(SCOPES, json={**grant, "scopes": base_scopes}, headers=SCOPE_HEADERS)
    assert response.status_code == 409 and response.json["code"] == 40983
    response = owner.patch(SCOPES, json={"scopes": base_scopes, "revision": updated["revision"]}, headers=SCOPE_HEADERS)
    assert response.status_code == 200
    assert response.json["data"]["revision"] != initial["revision"]
    check_transport(False)
    with app.app_context():
        access = db.session.get(McpAccess, f"user:{owner_id}")
        assert access.token_scopes == base_scopes + ["future_scope"]
        assert identity == (access.token_hash, access.token_ciphertext, access.token_created_at)
        assert db.session.get(MediaResource, resource_id).path == "Old/film.mkv"


def test_single_preview_and_mcp_apply_preserve_associations_and_playback(app, tmp_path, monkeypatch):
    old_root, new_root = tmp_path / "old", tmp_path / "new"
    subtitle_invalidations = []
    monkeypatch.setattr(resource_path_migration, "invalidate_subtitle_discovery_for_locations",
                        subtitle_invalidations.append)
    client, viewer = session_client(app, "viewer")
    with app.app_context():
        old, new = add_local(old_root, "old"), add_local(new_root, "new")
        (old_root / "old.mkv").write_bytes(b"old bytes")
        (new_root / "new.mkv").write_bytes(b"new bytes")
        library = Library(name="Shared", slug="shared")
        db.session.add(library)
        db.session.flush()
        for source in (old, new):
            db.session.add(LibrarySource(library_id=library.id, source_id=source.id))
        resource = add_resource(old, "old.mkv")
        db.session.add_all([
            LibraryMovieMembership(library_id=library.id, movie_id=resource.movie_id, mode="include"),
            History(user_id=viewer, resource_id=resource.id, file_path="old.mkv", progress=17, duration=42),
            UserFavorite(user_id=viewer, scope_key=f"user:{viewer}", movie_id=resource.movie_id),
            ResourceSubtitle(resource_id=resource.id, candidate_id="candidate", filename="original.srt",
                             storage_path="cache/original.srt", format="srt", mime_type="text/plain", is_default=True),
            ResourceSubtitleSetting(resource_id=resource.id),
        ])
        db.session.commit()
        models = [Movie, LibraryMovieMembership, ResourceSubtitle, ResourceSubtitleSetting, History, UserFavorite]
        original = [snapshot(model) for model in models]
        row = dict(snapshot(MediaResource)[0])
        resource_id, old_id, new_id = resource.id, old.id, new.id

    stream = f"/api/v1/resources/{resource_id}/stream"
    transport = app.test_client()
    range_headers = {**ADMIN, "Range": "bytes=0-2"}
    assert transport.get(stream, headers=range_headers).data == b"old"
    body = {"resource_id": resource_id, "new_path": "new.mkv", "storage_source_id": new_id}
    writes = []
    def record_write(conn, cursor, statement, parameters, context, executemany):
        if statement.split()[0].upper() in {"INSERT", "UPDATE", "DELETE", "REPLACE"}:
            writes.append(statement)

    with app.app_context():
        event.listen(db.engine, "before_cursor_execute", record_write)
    preview = client.post(SINGLE, json={**body, "dry_run": True}, headers=ADMIN)
    with app.app_context():
        event.remove(db.engine, "before_cursor_execute", record_write)
    assert preview.status_code == 200
    preview = preview.json["data"]
    assert (preview["matched"], preview["migratable"], preview["succeeded"]) == (1, 1, 0)
    assert not writes and not subtitle_invalidations
    assert transport.get(stream, headers=range_headers).data == b"old"

    headers = open_session(transport, ADMIN_TOKEN)
    listed = rpc(transport, "tools/list", headers=headers).json["result"]["tools"]
    tool = next(entry for entry in listed if entry["name"] == "resources_path_migrate")
    assert set(tool["inputSchema"]["properties"]["body"]["required"]) == {"resource_id", "new_path"}
    result = call(transport, headers, tool["name"], {"body": body})
    assert not result["isError"]
    assert result["structuredContent"]["data"]["items"] == [{**preview["items"][0], "status": "migrated"}]
    assert transport.get(stream, headers=range_headers).data == b"new"
    assert subtitle_invalidations == [{(old_id, "old.mkv"), (new_id, "new.mkv")}]
    assert (old_root / "old.mkv").is_file() and (new_root / "new.mkv").is_file()
    assert transport.post(SINGLE, json=body, headers=ADMIN).json["data"]["skipped"] == 1
    with app.app_context():
        assert dict(snapshot(MediaResource)[0]) == {**row, "source_id": new_id, "path": "new.mkv", "filename": "new.mkv"}
        assert [snapshot(model) for model in models] == original


def test_same_source_batch_reasons_and_retry(app, tmp_path, monkeypatch):
    root = tmp_path / "mount"
    with app.app_context():
        source = add_local(root, "mount")
        resources = {path: add_resource(source, path).id for path in (
            "a/sub/ok.mkv", "a/missing.mkv", "a/occupied.mkv", "a/sub/unknown.mkv",
            "a/b/occupied.mkv", "another/ignored.mkv",
        )}
        db.session.commit()
        source_id = source.id
    def check_file(self, path, **kwargs):
        if path.endswith("unknown.mkv"):
            from backend.app.services.resource_migration_paths import MigrationPathError
            raise MigrationPathError("file_check_failed", "simulated failure")
        return verify_file(self, path, **kwargs)

    from backend.app.services.resource_migration_paths import MigrationPathScope
    verify_file = MigrationPathScope.verify_file
    monkeypatch.setattr(MigrationPathScope, "verify_file", check_file)
    (root / "a/b/sub").mkdir(parents=True)
    (root / "a/b/sub/ok.mkv").touch()
    client = app.test_client()
    body = {"old_storage_source_id": source_id, "old_prefix": "a", "new_prefix": "a/b"}
    preview = client.post(BATCH, json=body, headers=ADMIN).json["data"]
    expected = {"a/sub/ok.mkv": None, "a/missing.mkv": "file_not_found", "a/occupied.mkv": "path_conflict",
                "a/sub/unknown.mkv": "file_check_failed", "a/b/occupied.mkv": "already_at_destination"}
    assert {item["old_path"]: item["reason"] for item in preview["items"]} == expected
    assert (preview["matched"], preview["migratable"], preview["succeeded"], preview["failed"], preview["skipped"]) == (5, 1, 0, 3, 1)
    result = client.post(BATCH, json={**body, "dry_run": False}, headers=ADMIN).json["data"]
    assert (result["matched"], result["migratable"], result["succeeded"], result["failed"], result["skipped"]) == (5, 1, 1, 3, 1)
    assert result["items"] == [
        {**item, "status": "migrated"} if item["status"] == "planned" else item for item in preview["items"]
    ]
    assert client.post(BATCH, json={**body, "dry_run": False}, headers=ADMIN).json["data"]["succeeded"] == 0
    with app.app_context():
        assert db.session.get(MediaResource, resources["a/sub/ok.mkv"]).path == "a/b/sub/ok.mkv"
        assert db.session.get(MediaResource, resources["a/missing.mkv"]).path == "a/missing.mkv"


def test_cross_source_owner_permissions_and_mcp_read_only(app, monkeypatch):
    from backend.app.providers.factory import provider_factory

    owner_client, owner = session_client(app, "owner")
    viewer_client, viewer = session_client(app, "viewer")
    checked = []
    def exists(source, path):
        checked.append((source.id, path))
        return path == "New/sub/film.mkv"

    monkeypatch.setattr(provider_factory, "get_provider",
                        lambda source: SimpleNamespace(file_exists=lambda path: exists(source, path)))
    with app.app_context():
        source_objects = [StorageSource(name=name, type="115cloud", config={
            "auth_state": "ready", "mount_path": f"/cyberstream/115cloud/{name}", "openlist_storage_id": index,
        }, owner_user_id=user) for index, (name, user) in enumerate(
            (("old", owner), ("new", owner), ("other", viewer)), start=1,
        )]
        library = Library(name="Owner", slug="owner", owner_user_id=owner)
        second_library = Library(name="Secondary", slug="secondary", owner_user_id=owner)
        db.session.add_all([*source_objects, library, second_library])
        db.session.flush()
        old, new, other = (source.id for source in source_objects)
        db.session.add_all([
            LibrarySource(library_id=library.id, source_id=old, root_path="Old"),
            LibrarySource(library_id=library.id, source_id=new, root_path="New"),
            LibrarySource(library_id=second_library.id, source_id=new, root_path="Other"),
            LibraryShare(library_id=library.id, user_id=viewer),
        ])
        resource_id = add_resource(source_objects[0], "Old/sub/film.mkv").id
        outside_id = add_resource(source_objects[0], "Private/film.mkv").id
        db.session.commit()

    transport = app.test_client()
    assert transport.get(f"/api/v1/resources/{resource_id}/stream").status_code == 401
    body = {"old_storage_source_id": old, "storage_source_id": new, "old_prefix": "Old", "new_prefix": "New"}
    single = {"resource_id": resource_id, "storage_source_id": new, "new_path": "New/sub/film.mkv"}
    assert viewer_client.post(SINGLE, json=single).status_code == 404
    assert transport.post(SINGLE, json=single).status_code == 401
    assert transport.post(SINGLE, json=single, headers=ADMIN).status_code == 404
    assert owner_client.post(SINGLE, json={**single, "storage_source_id": other}).status_code == 404
    assert owner_client.post(SINGLE, json={**single, "resource_id": outside_id}).status_code == 404
    assert owner_client.post(SINGLE, json={**single, "new_path": "Private/file", "check_exists": False}).status_code == 403
    unsafe = owner_client.post(BATCH, json={**body, "new_prefix": "Other", "check_exists": False})
    assert unsafe.json["data"]["items"][0]["reason"] == "library_membership_change"
    assert not checked

    readonly = open_session(transport, issue(viewer_client, scopes=["catalog_read"]))
    assert "resources_path_migrate" not in tool_names(transport, readonly)
    assert call(transport, readonly, "resources_path_migrate", {"body": single})["isError"]
    reader_with_write_scope = open_session(transport, issue(viewer_client, scopes=["resource_path_migrate"]))
    assert call(transport, reader_with_write_scope, "resources_path_migrate", {"body": single})["structuredContent"]["code"] == 40421

    owner_headers = open_session(transport, issue(owner_client, scopes=["resource_path_migrate"]))
    tool = "resources_path_prefix_migrate"
    assert {tool, "resources_path_migrate"} <= tool_names(transport, owner_headers)
    assert call(transport, owner_headers, tool, {"body": body, "target_user_id": viewer})["isError"]
    preview = owner_client.post(BATCH, json=body).json["data"]
    with app.app_context():
        from backend.app.models import McpAccess
        credential = dict(db.session.execute(select(McpAccess.__table__).where(
            McpAccess.user_id == owner,
        )).mappings().one())
    assert call(transport, owner_headers, tool, {"body": body})["structuredContent"]["data"] == preview
    with app.app_context():
        assert dict(db.session.execute(select(McpAccess.__table__).where(
            McpAccess.user_id == owner,
        )).mappings().one()) == credential
    apply = call(transport, owner_headers, tool, {"body": {**body, "dry_run": False}})
    assert not apply["isError"] and apply["structuredContent"]["data"]["succeeded"] == 1
    assert checked == [(new, "New/sub/film.mkv")] * 3
    assert owner_client.post(BATCH, json={**body, "dry_run": False}).json["data"]["matched"] == 0
    with app.app_context():
        assert db.session.get(MediaResource, resource_id).source_id == new
        assert db.session.get(MediaResource, outside_id).source_id == old
        assert LibraryShare.query.filter_by(user_id=viewer).count() == 1


def test_duplicate_targets_fail_even_if_the_file_exists(app, tmp_path):
    with app.app_context():
        source = add_local(tmp_path / "disk", "disk")
        one = add_resource(source, "old/film.mkv").id
        two = add_resource(source, "/old/film.mkv").id
        db.session.commit()
        source_id = source.id
    result = app.test_client().post(BATCH, headers=ADMIN, json={
        "old_storage_source_id": source_id, "old_prefix": "old", "new_prefix": "new",
        "check_exists": False, "dry_run": False,
    }).json["data"]
    assert result["failed"] == 2 and result["succeeded"] == 0
    assert {item["resource_id"]: item["reason"] for item in result["items"]} == {one: "path_conflict", two: "path_conflict"}


def test_concurrent_requests_use_one_plan_and_invalidate_once(app, tmp_path, monkeypatch):
    root = tmp_path / "disk"
    with app.app_context():
        source = add_local(root, "disk")
        resource_id = add_resource(source, "old.mkv").id
        db.session.commit()
    for path in ("a.mkv", "b.mkv"):
        (root / path).touch()
    barrier = Barrier(2, timeout=10)
    invalidated = []
    verify = resource_path_migration._verify_targets
    def verify_together(items, scope):
        result = verify(items, scope)
        barrier.wait()
        return result

    monkeypatch.setattr(resource_path_migration, "_verify_targets", verify_together)
    monkeypatch.setattr(resource_path_migration, "invalidate_subtitle_discovery_for_locations", invalidated.append)
    def migrate(path):
        return app.test_client().post(SINGLE, json={"resource_id": resource_id, "new_path": path}, headers=ADMIN)

    with ThreadPoolExecutor(max_workers=2) as executor:
        responses = list(executor.map(migrate, ("a.mkv", "b.mkv")))
    assert sorted(response.status_code for response in responses) == [200, 409]
    failure = next(response for response in responses if response.status_code == 409)
    assert failure.json["data"]["reason"] == "concurrent_change"
    assert len(invalidated) == 1
    with app.app_context():
        winner = next(response for response in responses if response.status_code == 200)
        assert db.session.get(MediaResource, resource_id).path == winner.json["data"]["items"][0]["new_path"]


def test_disabled_target_binding_does_not_preserve_active_membership(app, tmp_path):
    with app.app_context():
        source = add_local(tmp_path / "disk", "disk")
        library = Library(name="Bound", slug="bound")
        db.session.add(library)
        db.session.flush()
        db.session.add_all([
            LibrarySource(library_id=library.id, source_id=source.id, root_path="old"),
            LibrarySource(library_id=library.id, source_id=source.id, root_path="new", is_enabled=False),
        ])
        resource_id = add_resource(source, "old/film.mkv").id
        db.session.commit()
    result = app.test_client().post(SINGLE, headers=ADMIN, json={
        "resource_id": resource_id, "new_path": "new/film.mkv", "check_exists": False,
    })
    assert result.status_code == 409
    assert result.json["data"]["reason"] == "library_membership_change"


def test_batch_rolls_back_all_writes_if_any_update_fails(app, tmp_path, monkeypatch):
    invalidated = []
    monkeypatch.setattr(resource_path_migration, "invalidate_subtitle_discovery_for_locations", invalidated.append)
    writes = []
    def fail_second_write(conn, cursor, statement, parameters, context, executemany):
        if statement.startswith("UPDATE media_resources"):
            writes.append(parameters)
            if len(writes) == 2:
                raise IntegrityError(statement, parameters, RuntimeError("simulated unique constraint failure"))

    with app.app_context():
        source = add_local(tmp_path / "disk", "disk")
        add_resource(source, "old/one.mkv")
        add_resource(source, "old/two.mkv")
        db.session.commit()
        source_id = source.id
        original = snapshot(MediaResource)
        engine = db.engine
    event.listen(engine, "before_cursor_execute", fail_second_write)
    try:
        response = app.test_client().post(BATCH, headers=ADMIN, json={
            "old_storage_source_id": source_id, "old_prefix": "old", "new_prefix": "new",
            "dry_run": False, "check_exists": False,
        })
    finally:
        event.remove(engine, "before_cursor_execute", fail_second_write)
    assert response.status_code == 200
    assert response.json["data"]["failed"] == 2 and response.json["data"]["succeeded"] == 0
    assert len(writes) == 2 and not invalidated
    with app.app_context():
        assert snapshot(MediaResource) == original
