"""Read-only path planning for in-place media resource migration."""

import os
import re
import stat
from pathlib import Path, PureWindowsPath
from urllib.parse import unquote

from backend.app.providers.base import StorageProviderError
from backend.app.providers.factory import provider_factory
from backend.app.storage.authorization import validated_cloud_path
from backend.app.storage.source_registry import normalize_source_config, normalize_source_type


class MigrationPathError(ValueError):
    def __init__(self, reason, message):
        super().__init__(message)
        self.reason = reason


def normalize_migration_path(value, *, directory=False):
    """Return a slash-separated provider-relative path. The root directory is ''."""
    if not isinstance(value, str) or re.search(r"[\ud800-\udfff]", value):
        raise MigrationPathError("invalid_path", "Invalid storage path")
    try:
        validated_cloud_path(value)
    except StorageProviderError:
        raise MigrationPathError("invalid_path", "Invalid storage path") from None

    # Reject encoded separators even within a segment. Upstream URL handlers
    # can otherwise disagree about where the authorized directory ends.
    decoded = value
    while True:
        if re.search(r"%2f", decoded, re.IGNORECASE):
            raise MigrationPathError("invalid_path", "Invalid storage path")
        next_value = unquote(decoded)
        if next_value == decoded:
            break
        decoded = next_value

    parts = [part for part in value.split("/") if part]
    path = "/".join(parts)
    if len(path) > 500 or any(part != part.strip() for part in parts):
        raise MigrationPathError("invalid_path", "Invalid storage path")
    if not directory and (not path or value.endswith("/") or len(parts[-1]) > 255):
        raise MigrationPathError("invalid_path", "A storage file path is required")
    return path


def _contains(path, directory, *, inclusive):
    return not directory or path.startswith(directory + "/") or (inclusive and path == directory)


class MigrationPathScope:
    """One loaded source and its caller-authorized provider-relative directories.

    The caller supplies actual management grants. Use ('/',) only for an
    actor authorized to manage the full source. An empty iterable grants
    nothing. Provider access happens only after a matching grant.
    """

    def __init__(self, source, allowed_roots):
        self.source = source
        self.source_id = source.id
        self._provider = None
        try:
            self.source_type = normalize_source_type(source.type)
            config = normalize_source_config(self.source_type, source.config)
        except StorageProviderError:
            raise MigrationPathError("invalid_source", "Invalid storage source") from None
        self._windows_paths = self.source_type == "smb" or (self.source_type == "local" and os.name == "nt")
        if isinstance(allowed_roots, str):
            raise TypeError("Pass authorized directories as an iterable of paths")
        self._roots = tuple(self._normalize(root, directory=True) for root in allowed_roots)
        self._local_root = None
        if self.source_type == "local":
            try:
                self._local_root = Path(config["root_path"]).expanduser().resolve()
            except (OSError, RuntimeError, ValueError):
                raise MigrationPathError("invalid_source", "Invalid local storage root") from None

    def _normalize(self, value, *, directory=False):
        path = normalize_migration_path(value, directory=directory)
        if self.source_type == "local" and (
            path.startswith(('"', "'")) or path.endswith(('"', "'"))
        ):
            raise MigrationPathError("invalid_path", "Invalid local storage path")
        if self._windows_paths and any(
            part.endswith(".") or PureWindowsPath(part).is_reserved() or re.search(r'[<>"|?*]', part)
            for part in path.split("/") if part
        ):
            raise MigrationPathError("invalid_path", "Invalid Windows storage path")
        if self.source_type == "webdav" and any(part and not part.strip(".") for part in path.split("/")):
            # webdavclient3 collapses directory segments consisting of dots.
            raise MigrationPathError("invalid_path", "Invalid WebDAV storage path")
        return path

    def _location_key(self, path):
        return path.lower() if self._windows_paths else path

    def _check_local_path(self, path):
        if self._local_root is None:
            return
        candidate = self._local_root
        try:
            for part in path.split("/") if path else ():
                candidate /= part
                info = candidate.lstat()
                if stat.S_ISLNK(info.st_mode) or (
                    getattr(info, "st_file_attributes", 0) & stat.FILE_ATTRIBUTE_REPARSE_POINT
                ):
                    raise MigrationPathError("outside_root", "Local storage path uses a link")
                if os.path.normcase(os.path.realpath(candidate)) != os.path.normcase(str(candidate)):
                    raise MigrationPathError("outside_root", "Local storage path uses an alias")
        except FileNotFoundError:
            # Absent paths are permitted until the separate existence check.
            return
        except OSError:
            raise MigrationPathError("invalid_path", "Local storage path could not be resolved") from None

    def _authorize(self, path, *, directory):
        if not any(_contains(path, root, inclusive=directory) for root in self._roots):
            raise MigrationPathError("outside_root", "Path is outside the authorized storage directories")
        self._check_local_path(path)
        return path

    def directory_path(self, value):
        return self._authorize(self._normalize(value, directory=True), directory=True)

    def file_path(self, value):
        return self._authorize(self._normalize(value), directory=False)

    def verify_file(self, value, *, check_exists=True):
        """Validate scope on every call and return the canonical path."""
        path = self.file_path(value)
        if check_exists:
            try:
                if self._provider is None:
                    self._provider = provider_factory.get_provider(self.source)
                exists = self._provider.file_exists(path)
            except Exception:
                # Provider errors can contain private URLs and credentials.
                raise MigrationPathError("file_check_failed", "Storage file check failed") from None
            if not exists:
                raise MigrationPathError("file_not_found", "Storage file was not found")
        return path


class PrefixMigration:
    """Plan one directory replacement on an explicit old source."""

    def __init__(self, old_scope, new_scope, old_prefix, new_prefix):
        self.old_scope = old_scope
        self.new_scope = new_scope
        self.old_prefix = old_scope.directory_path(old_prefix)
        self.new_prefix = new_scope.directory_path(new_prefix)
        self._same_source = old_scope.source_id == new_scope.source_id
        self._target_in_old = self._same_source and _contains(self.new_prefix, self.old_prefix, inclusive=True)
        self._old_depth = len(self.old_prefix.split("/")) if self.old_prefix else 0

    def destination(self, source_id, current_path):
        """Return a scoped destination, or None for a nonmatch or already-target file."""
        if source_id != self.old_scope.source_id:
            return None
        path = self.old_scope._normalize(current_path)
        if not _contains(path, self.old_prefix, inclusive=False):
            return None
        self.old_scope.file_path(path)
        if self._target_in_old and _contains(path, self.new_prefix, inclusive=False):
            return None
        suffix = path.split("/")[self._old_depth:]
        result = self.new_scope.file_path("/".join(filter(None, (self.new_prefix, *suffix))))
        if self._same_source and not self._target_in_old and _contains(
            result, self.old_prefix, inclusive=False
        ):
            # An upward move with a repeated directory in the suffix could
            # turn the result into another source match on retry.
            raise MigrationPathError("ambiguous_prefix", "The destination would still match the old directory")
        return result


def check_location_conflicts(target_scope, proposed, occupied):
    """Check (resource_id, path) iterables for one destination source.

    Occupied includes all existing locators on that source, even those
    inaccessible to the actor or scheduled to move. Recheck under the
    caller's transaction and retain the database uniqueness constraint.
    """
    if find_location_conflicts(target_scope, proposed, occupied):
        raise MigrationPathError("path_conflict", "A resource already uses the destination")


def find_location_conflicts(target_scope, proposed, occupied):
    """Return the proposed resource IDs whose destinations are occupied or duplicated."""
    owners = {}
    conflicts = set()
    for resource_id, path in proposed:
        key = target_scope._location_key(target_scope.file_path(path))
        if key in owners:
            conflicts.update((owners[key], resource_id))
        owners[key] = resource_id
    if not owners:
        return conflicts
    for resource_id, path in occupied:
        key = target_scope._location_key(target_scope._normalize(path))
        if key in owners and owners[key] != resource_id:
            conflicts.add(owners[key])
    return conflicts
