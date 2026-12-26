"""Immutable authorization snapshot for a queued library scan."""
from dataclasses import dataclass
from datetime import datetime
import hashlib
import json
import re

from backend.app.extensions import db
from backend.app.models import Library, LibrarySource, StorageSource, User


CLOUD_TYPES = frozenset({
    "115cloud", "aliyundrive", "baidunetdisk", "123pan", "guangyapan",
    "tianyicloud", "quarktv", "uctv",
})


def relative_path(value):
    if not isinstance(value, str):
        raise PermissionError("Invalid scan path")
    path = value.strip("/")
    if (value.startswith("//") or "\\" in value or ":" in value
            or re.search(r"[\x00-\x1f]|%(?:25|2e|2f|5c)", value, re.I)
            or any(part.strip() in {"", ".", ".."} or part != part.strip()
                   for part in path.split("/") if path)):
        raise PermissionError("Invalid scan path")
    return path


def _fresh(model, key):
    return db.session.get(model, key, populate_existing=True)


def is_personal_cloud_source(source, *, session=None):
    if source.type not in CLOUD_TYPES or source.owner_user_id is None:
        return False
    session = db.session if session is None else session
    owner = session.get(User, source.owner_user_id, populate_existing=True)
    return owner is None or not owner.is_admin()


@dataclass(frozen=True)
class ScanActor:
    user_id: int
    version: int
    admin: bool
    created_at: datetime | None = None

    @classmethod
    def current(cls):
        from backend.app.security import get_current_user, is_admin_request, is_user_management_enabled
        if not is_user_management_enabled():
            return cls(0, 0, True)
        user = get_current_user()
        if user is None:
            return cls(0, 0, True) if is_admin_request() else None
        if user.is_enabled:
            return cls(user.id, user.session_version, user.is_admin() and is_admin_request(), user.created_at)
        return None

    def check(self):
        if self.user_id:
            user = _fresh(User, self.user_id)
            if not (user and user.is_enabled and user.session_version == self.version
                    and user.created_at == self.created_at and user.is_admin() == self.admin):
                raise PermissionError("Scan authorization expired")


@dataclass(frozen=True)
class LibraryScan:
    actor: ScanActor
    library_id: int
    owner_id: int | None
    bindings: tuple

    @classmethod
    def capture(cls, actor, library, bindings):
        owner = getattr(library, "owner_user_id", None)
        if not actor or not library.is_enabled or (not actor.admin and owner != actor.user_id):
            raise PermissionError("Library scan denied")
        scope = cls(actor, library.id, owner, ())
        return cls(actor, library.id, owner, tuple(scope._snapshot(b, b.source) for b in bindings))

    def _snapshot(self, binding, source):
        if not (binding and binding.is_enabled and binding.library_id == self.library_id
                and source and binding.source_id == source.id):
            raise PermissionError("Invalid binding")
        if self.owner_id is not None and (
            source.owner_user_id != self.owner_id or source.type not in CLOUD_TYPES
            or not isinstance(source.config, dict)
            or str(source.config.get("auth_state") or "").strip().lower() != "ready"
        ):
            raise PermissionError("Source scan denied")
        if self.owner_id is None and is_personal_cloud_source(source):
            raise PermissionError("Personal cloud sources require a personal library")
        root = relative_path(binding.root_path)
        # Never retain raw provider credentials in the progress snapshot.
        fingerprint = hashlib.sha256(json.dumps(
            [source.config, binding.scraper_policy], sort_keys=True
        ).encode()).digest()
        return (binding.id, source.id, root, source.owner_user_id, source.type,
                binding.content_type, binding.scrape_enabled, binding.created_at, source.created_at, fingerprint)

    def check(self, binding_id, source_id):
        self.actor.check()
        library = _fresh(Library, self.library_id)
        if not (library and library.is_enabled and getattr(library, "owner_user_id", None) == self.owner_id):
            raise PermissionError("Library changed")
        binding = _fresh(LibrarySource, binding_id)
        source = _fresh(StorageSource, source_id)
        if self._snapshot(binding, source) not in self.bindings:
            raise PermissionError("Binding changed")
        return binding, source
