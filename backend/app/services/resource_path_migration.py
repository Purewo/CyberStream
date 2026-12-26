"""Plan and commit changes to existing resource locators."""

from collections import Counter
from dataclasses import asdict, dataclass, replace
from pathlib import PurePosixPath
from uuid import UUID

from sqlalchemy import select, text, update
from sqlalchemy.exc import IntegrityError, OperationalError
from sqlalchemy.orm import Session

from backend.app.extensions import db
from backend.app.models import (
    Library, LibrarySource, McpAccess, McpConfig, MediaResource, ResourceSubtitle, StorageSource, User,
)
from backend.app.security import get_current_user, get_mcp_internal_principal, is_admin_request
from backend.app.services.mcp_scopes import RESOURCE_PATH_MIGRATE
from backend.app.services.resource_migration_paths import (
    MigrationPathError, MigrationPathScope, PrefixMigration, find_location_conflicts,
    normalize_migration_path,
)
from backend.app.services.subtitles import invalidate_subtitle_discovery_for_locations
from backend.app.services.user_access import _normalize_library_root_path, binding_allowed_for_library


@dataclass(frozen=True)
class MigrationRequest:
    resource_id: str | None
    old_source_id: int | None
    old_prefix: str | None
    new_path: str
    new_source_id: int | None
    check_exists: bool
    dry_run: bool


@dataclass(frozen=True)
class Item:
    resource_id: str | None
    old_storage_source_id: int | None
    old_path: str | None
    storage_source_id: int | None
    new_path: str | None
    status: str = "planned"
    reason: str | None = None


def parse_migration_request(payload, *, batch):
    fields = {"old_storage_source_id", "old_prefix", "new_prefix"} if batch else {"resource_id", "new_path"}
    optional = {"storage_source_id", "check_exists", "dry_run"}
    if not isinstance(payload, dict) or fields - payload.keys() or payload.keys() - (fields | optional):
        raise MigrationPathError("invalid_request", "Invalid migration request fields")

    check_exists = payload.get("check_exists", True)
    dry_run = payload.get("dry_run", batch)
    if type(check_exists) is not bool or type(dry_run) is not bool:
        raise MigrationPathError("invalid_request", "check_exists and dry_run must be booleans")

    for key in ("storage_source_id", "old_storage_source_id"):
        if key in payload and (type(payload[key]) is not int or not 0 < payload[key] < 2**63):
            raise MigrationPathError("invalid_request", f"{key} must be a positive source ID")

    if batch:
        old_prefix = normalize_migration_path(payload["old_prefix"], directory=True)
        new_path = normalize_migration_path(payload["new_prefix"], directory=True)
        return MigrationRequest(None, payload["old_storage_source_id"], old_prefix, new_path,
                                payload.get("storage_source_id"), check_exists, dry_run)
    try:
        resource_id = str(UUID(payload["resource_id"]))
    except (ValueError, TypeError, AttributeError):
        raise MigrationPathError("invalid_request", "resource_id must be a UUID") from None
    return MigrationRequest(resource_id, None, None, normalize_migration_path(payload["new_path"]),
                            payload.get("storage_source_id"), check_exists, dry_run)


def _source_scope(session, source_id, actor):
    source = session.get(StorageSource, source_id) if source_id is not None else None
    actor_id, admin = actor
    if not source or (
        source.owner_user_id != actor_id and (not admin or source.owner_user_id is not None)
    ):
        raise MigrationPathError("source_not_found", "Storage source is unavailable")
    bindings = [
        binding for binding in session.scalars(
            select(LibrarySource).join(Library).where(LibrarySource.source_id == source.id)
        )
        if binding_allowed_for_library(binding.library, binding, session=session)
    ]
    # Include disabled bindings in the membership comparison so their eventual
    # reactivation cannot give recipients access to newly migrated resources.
    roots = [
        (binding.library_id, _normalize_library_root_path(binding.root_path).strip("/"),
         binding.is_enabled and binding.library.is_enabled)
        for binding in bindings
    ]
    if admin:
        return MigrationPathScope(source, ("/",)), roots
    managed = [
        binding.root_path for binding in bindings
        if binding.is_enabled and binding.library.is_enabled
        and binding.library.owner_user_id == actor_id
    ]
    if not managed:
        raise MigrationPathError("source_not_found", "Storage source is unavailable")
    return MigrationPathScope(source, managed), roots


def _libraries(path, roots):
    matches = [(library_id, enabled) for library_id, root, enabled in roots
               if not root or path == root or path.startswith(root + "/")]
    return {library_id for library_id, enabled in matches if enabled}, {library_id for library_id, _ in matches}


def _items_for_request(session, spec, actor):
    resources = MediaResource.__table__
    if spec.resource_id is not None:
        row = session.execute(select(resources).where(resources.c.id == spec.resource_id)).one_or_none()
        if row is None:
            raise MigrationPathError("resource_not_found", "Resource is unavailable")
        old_source = row.source_id
        rows = [row]
    else:
        old_source = spec.old_source_id
        rows = None
    new_source = spec.new_source_id if spec.new_source_id is not None else old_source
    try:
        old_scope, old_roots = _source_scope(session, old_source, actor)
        if rows is not None:
            old_scope.file_path(rows[0].path)
    except MigrationPathError as error:
        if rows is not None and (error.reason == "source_not_found" or not actor[1]):
            raise MigrationPathError("resource_not_found", "Resource is unavailable") from None
        raise
    new_scope, new_roots = (old_scope, old_roots) if old_source == new_source else _source_scope(session, new_source, actor)
    if old_scope.source.owner_user_id != new_scope.source.owner_user_id:
        raise MigrationPathError("ownership_change", "Migration would change storage ownership")

    prefix = None
    if rows is None:
        prefix = PrefixMigration(old_scope, new_scope, spec.old_prefix, spec.new_path)
        rows = session.execute(
            select(resources).where(resources.c.source_id == old_source).order_by(resources.c.id)
        ).all()

    items = []
    fingerprints = {}
    for row in rows:
        if prefix and prefix.old_prefix:
            # Match whole path segments, including legacy stored leading slashes.
            indexed_path = "/".join(part for part in row.path.split("/") if part)
            if not indexed_path.startswith(prefix.old_prefix + "/"):
                continue
        if prefix:
            try:
                old_scope.file_path(row.path)
            except MigrationPathError as error:
                # A source may contain resources outside this actor's managed roots.
                if actor[1]:
                    items.append(Item(row.id, old_source, row.path, new_source, None, "failed", error.reason))
                continue
        item = Item(row.id, old_source, row.path, new_source, None)
        try:
            path = prefix.destination(old_source, row.path) if prefix else new_scope.file_path(spec.new_path)
            if path is None or (old_source == new_source and path == row.path):
                items.append(replace(item, new_path=path, status="skipped", reason="already_at_destination"))
                continue
            item = replace(item, new_path=path)
            if _libraries(row.path, old_roots) != _libraries(path, new_roots):
                raise MigrationPathError("library_membership_change", "Migration would change library membership")
        except MigrationPathError as error:
            item = replace(item, status="failed", reason=error.reason)
        else:
            fingerprints[row.id] = (row.movie_id, row.created_at)
        items.append(item)

    planned = {item.resource_id: item.new_path for item in items if item.status == "planned"}
    if planned:
        occupied = session.execute(
            select(resources.c.id, resources.c.path).where(resources.c.source_id == new_source)
        ).all()
        conflicts = find_location_conflicts(new_scope, planned.items(), occupied)
        subtitles = ResourceSubtitle.__table__
        external_subtitles = select(subtitles.c.resource_id).join(
            resources, resources.c.id == subtitles.c.resource_id
        ).where(resources.c.source_id == old_source, subtitles.c.storage_kind != "cache")
        unsafe = set(session.scalars(external_subtitles))
        for index, item in enumerate(items):
            if item.status != "planned":
                continue
            reason = "path_conflict" if item.resource_id in conflicts else None
            if item.resource_id in unsafe:
                reason = "unsupported_subtitle_binding"
            if reason:
                items[index] = replace(item, status="failed", reason=reason)

    source_versions = tuple(
        (source.id, source.type, source.owner_user_id, source.config, source.created_at)
        for source in (old_scope.source, new_scope.source)
    )
    return items, fingerprints, source_versions, new_scope


def _verify_targets(items, scope):
    checked = []
    for item in items:
        if item.status == "planned":
            try:
                scope.verify_file(item.new_path)
            except MigrationPathError as error:
                item = replace(item, status="failed", reason=error.reason)
        checked.append(item)
    return checked


def _assert_actor(session, user_id, admin, version, mcp_principal):
    if mcp_principal and mcp_principal.credential_hash:
        config = session.get(McpConfig, 1)
        access = session.get(McpAccess, f"user:{user_id}" if user_id is not None else "local")
        if not (config and config.enabled and config.allow_user_self_service and access
                and access.enabled and access.user_id == user_id and access.token_hash == mcp_principal.credential_hash
                and RESOURCE_PATH_MIGRATE in (access.token_scopes or ())):
            raise MigrationPathError("permission_denied", "MCP migration permission changed")
    if user_id is None:
        if not admin:
            raise MigrationPathError("permission_denied", "Resource migration permission required")
        return
    user = session.get(User, user_id)
    if not user or not user.is_enabled or user.is_admin() != admin or user.session_version != version:
        raise MigrationPathError("permission_denied", "Resource migration permission changed")


def _apply_plan(session, items):
    locations = set()
    resources = MediaResource.__table__
    for item in items:
        if item.status != "planned":
            continue
        result = session.execute(update(resources).where(
            resources.c.id == item.resource_id,
            resources.c.source_id == item.old_storage_source_id,
            resources.c.path == item.old_path,
        ).values(source_id=item.storage_source_id, path=item.new_path,
                 filename=PurePosixPath(item.new_path).name))
        if result.rowcount != 1:
            raise MigrationPathError("concurrent_change", "Resource location changed")
        locations.update(((item.old_storage_source_id, item.old_path), (item.storage_source_id, item.new_path)))
    return locations


def migrate_paths(spec):
    user = get_current_user()
    actor = (user.id if user else None, is_admin_request())
    actor_version = user.session_version if user else None
    mcp_principal = get_mcp_internal_principal()
    if db.engine.dialect.name != "sqlite":
        raise MigrationPathError("unsupported_database", "Resource migration requires SQLite")

    try:
        with Session(db.engine) as session:
            session.execute(text("BEGIN"))
            _assert_actor(session, *actor, actor_version, mcp_principal)
            planned, fingerprints, sources, destination = _items_for_request(session, spec, actor)
    except OperationalError:
        raise MigrationPathError("database_unavailable", "Resource migration database unavailable") from None

    initial = _verify_targets(planned, destination) if spec.check_exists else planned

    count = Counter(item.status for item in initial)
    items = initial
    if not spec.dry_run and count["planned"]:
        # Take the SQLite writer reservation after the provider I/O. Rebuild the
        # DB plan while holding it, including grants and occupied destinations.
        try:
            with Session(db.engine) as session:
                session.execute(text("BEGIN IMMEDIATE"))
                _assert_actor(session, *actor, actor_version, mcp_principal)
                latest, current_fingerprints, current_sources, _ = _items_for_request(session, spec, actor)
                if (latest, current_fingerprints, current_sources) != (planned, fingerprints, sources):
                    raise MigrationPathError("concurrent_change", "Migration plan changed")
                locations = _apply_plan(session, initial)
                session.commit()
        except (MigrationPathError, IntegrityError, OperationalError) as error:
            reason = error.reason if isinstance(error, MigrationPathError) else (
                "path_conflict" if isinstance(error, IntegrityError) else "database_unavailable"
            )
            items = [replace(item, status="failed", reason=reason) if item.status == "planned" else item
                     for item in initial]
        else:
            invalidate_subtitle_discovery_for_locations(locations)
            items = [replace(item, status="migrated") if item.status == "planned" else item for item in initial]

    final = Counter(item.status for item in items)
    return {
        "dry_run": spec.dry_run,
        "check_exists": spec.check_exists,
        "matched": len(items),
        "migratable": count["planned"],
        "succeeded": final["migrated"],
        "failed": final["failed"],
        "skipped": final["skipped"],
        "items": [asdict(item) for item in items],
    }
