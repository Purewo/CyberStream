"""Account and filesystem boundaries for managed storage authorization."""

import errno
import os
import time
from contextlib import contextmanager
from pathlib import Path
from urllib.parse import unquote

from requests import Session

from backend.app.providers.base import StorageProviderError


PERSONAL_SOURCE_TYPES = frozenset({
    "guangyapan", "tianyicloud", "115cloud", "aliyundrive",
    "baidunetdisk", "123pan", "quarktv", "uctv",
})
AUTH_SESSION_KEY = "_authorization_session"
AUTH_SESSION_SECONDS = 600


PERSONAL_STORAGE_ENDPOINTS = {
    "GET": frozenset({
        "storage.list_sources", "storage.get_source", "storage.get_source_health",
        "storage.browse_storage_source", "storage.list_provider_types", "storage.list_capabilities",
    }),
    "PATCH": frozenset({"storage.update_storage_source"}),
    "DELETE": frozenset({"storage.delete_source"}),
    "POST": frozenset({"storage.refresh_storage_source_directory"}),
}
MANAGED_AUTH_ACTIONS = {
    "guangyapan/sms": {"start", "restart", "verify"},
    "tianyicloud/qr": {"start", "restart", "poll"},
    "tianyicloud/pc-qr": {"start", "restart", "poll"},
    "115cloud/qr": {"start", "restart", "poll"},
    "aliyundrive/qr": {"start", "restart", "poll"},
    "baidunetdisk/oauth": {"start", "restart", "poll", "complete"},
    "123pan": {"login"},
    "123pan/login": {"restart"},
    "quarktv/qr": {"start", "restart", "poll"},
    "uctv/qr": {"start", "restart", "poll"},
}


def managed_auth_route(rule):
    prefix = "/api/v1/storage/managed/"
    if not rule.startswith(prefix):
        return None, None
    flow, _, action = rule[len(prefix):].rpartition("/")
    return flow, action


def is_personal_storage_endpoint(method, endpoint, rule=""):
    """Global session gate. The blueprint checks individual sources."""
    if endpoint in PERSONAL_STORAGE_ENDPOINTS.get(method, ()):
        return True
    if method != "POST" or not (endpoint or "").startswith("storage."):
        return False
    flow, action = managed_auth_route(rule)
    return action in MANAGED_AUTH_ACTIONS.get(flow, ())


class ManagedStorageSession(Session):
    """Keep runtime and authorization credentials on the intended origin."""

    def request(self, method, url, **kwargs):
        kwargs["allow_redirects"] = False
        return super().request(method, url, **kwargs)


def validated_cloud_path(value):
    """Accept cloud-relative paths, including the legacy leading slash."""
    if value is None:
        return ""
    if not isinstance(value, str):
        raise StorageProviderError("Invalid cloud path", code=40036)
    candidate = value
    # Check both the submitted path and its decoded forms without changing
    # literal percent escapes that are part of a cloud filename.
    for _ in range(4):
        segments = candidate.strip().strip("/").split("/")
        if (
            any(ord(char) < 32 or ord(char) == 127 for char in candidate)
            or chr(92) in candidate
            or candidate.strip().startswith("//")
            or any(part.strip() in {".", ".."} for part in segments)
            or any(":" in part for part in segments)
        ):
            raise StorageProviderError("Invalid cloud path", code=40036)
        decoded = unquote(candidate)
        if decoded == candidate:
            return value.strip().strip("/")
        candidate = decoded
    raise StorageProviderError("Invalid cloud path", code=40036)


def new_auth_session(user, flow):
    return {
        "user_id": user.id,
        "session_version": int(user.session_version or 1),
        "expires_at": int(time.time()) + AUTH_SESSION_SECONDS,
        "flow": flow,
    }


def has_live_auth_session(source, user, flow):
    auth = (source.config or {}).get(AUTH_SESSION_KEY)
    return bool(
        isinstance(auth, dict)
        and user is not None
        and user.is_enabled
        and auth.get("user_id") == source.owner_user_id == user.id
        and auth.get("session_version") == int(user.session_version or 1)
        and auth.get("flow") == flow
        and isinstance(auth.get("expires_at"), int)
        and auth["expires_at"] > time.time()
    )


@contextmanager
def try_source_write_lock(lock_directory, source_id):
    """Serialize provider calls across workers without holding a DB write lock."""
    directory = Path(lock_directory)
    directory.mkdir(parents=True, exist_ok=True)
    # Bound the number of lock files and keep the inode stable between requests.
    path = directory / f"{source_id % 256}.lock"
    with path.open("a+b") as lock_file:
        if os.name == "nt":
            import msvcrt

            def lock():
                msvcrt.locking(lock_file.fileno(), msvcrt.LK_NBLCK, 1)

            def unlock():
                msvcrt.locking(lock_file.fileno(), msvcrt.LK_UNLCK, 1)
        else:
            import fcntl

            def lock():
                fcntl.flock(lock_file.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)

            def unlock():
                fcntl.flock(lock_file.fileno(), fcntl.LOCK_UN)

        lock_file.seek(0)
        try:
            lock()
        except OSError as error:
            if error.errno not in {errno.EACCES, errno.EAGAIN, errno.EDEADLK}:
                raise
            yield False
            return
        try:
            yield True
        finally:
            unlock()
