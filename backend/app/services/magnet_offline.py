"""Resolve magnets through an existing cloud mount, never through a local downloader."""

import posixpath
import re
import threading
import time
import uuid
from collections import deque
from urllib.parse import parse_qs, urlsplit

import requests
from flask import current_app
from urllib3.util import Timeout

from backend.app.providers.base import StorageProviderError
from backend.app.providers.factory import provider_factory


# Driver names, not user-controlled labels. Never select a globally-ready tool
# belonging to a different mount (OpenList otherwise downloads then transfers).
NATIVE_TOOLS = {
    "115 Cloud": "115cloud",
    "115 Open": "115cloud",
    "GuangYaPan": "guangyapan",
}
UNSUPPORTED_CLOUD_DRIVERS = {"Quark", "QuarkTV", "QuarkOpen", "BaiduNetdisk"}
SOURCE_TYPES = {"alist", "openlist", "115cloud", "guangyapan", "baidunetdisk", "quarktv"}
_active_request = threading.BoundedSemaphore(1)


class MagnetOfflineError(Exception):
    def __init__(self, message, reason="upstream_error", http_status=502, data=None):
        super().__init__(message)
        self.message = message
        self.reason = reason
        self.http_status = http_status
        self.data = dict(data or {})


def validate_request(payload):
    if not isinstance(payload, dict) or set(payload) - {"source_id", "magnet", "path"}:
        raise MagnetOfflineError("Only source_id, magnet and path are accepted", "invalid_request", 400)
    source_id = payload.get("source_id")
    if type(source_id) is not int or not 0 < source_id < 2**63:
        raise MagnetOfflineError("source_id must be a positive integer", "invalid_request", 400)
    magnet = payload.get("magnet")
    if not isinstance(magnet, str) or not 1 <= len(magnet) <= 8192:
        raise MagnetOfflineError("A magnet link is required (maximum 8192 characters)", "invalid_magnet", 400)
    magnet = magnet.strip()
    try:
        parsed = urlsplit(magnet)
        topics = parse_qs(parsed.query).get("xt", [])
    except ValueError:
        topics = []
        parsed = None
    valid_hash = any(re.fullmatch(r"urn:btih:(?:[0-9a-fA-F]{40}|[A-Za-z2-7]{32})", topic) for topic in topics)
    if (not parsed or parsed.scheme != "magnet" or parsed.netloc or parsed.path or parsed.fragment
            or not valid_hash or any(ord(char) < 32 or ord(char) == 127 for char in magnet)):
        raise MagnetOfflineError("Expected a magnet link with a valid BTIH hash", "invalid_magnet", 400)
    path = payload.get("path", "")
    if (not isinstance(path, str) or len(path) > 1024 or path.startswith("/") or "\\" in path
            or any(part in {".", ".."} for part in path.split("/"))
            or any(ord(char) < 32 or ord(char) == 127 for char in path)):
        raise MagnetOfflineError("path must be a relative directory without traversal", "invalid_path", 400)
    return source_id, magnet, path.strip("/")


class OfflineClient:
    """Deadline-aware transport reusing the source provider's login and session."""

    def __init__(self, provider, remaining, check_access=None):
        self.provider = provider
        self.remaining = remaining
        self.check_access = check_access or (lambda: None)
        self.token = provider._resolved_token or provider.token or provider._get_cached_token()

    def _send(self, method, path, payload=None, params=None, authenticated=True):
        self.check_access()
        budget = min(float(current_app.config["MAGNET_OFFLINE_HTTP_TIMEOUT_SECONDS"]), self.remaining())
        headers = {"Authorization": self.token} if authenticated and self.token else {}
        try:
            with self.provider.session.request(
                method, self.provider._api_url(path), json=payload, params=params,
                headers=self.provider._request_headers(headers),
                timeout=Timeout(total=budget, connect=min(3, budget)),
                verify=self.provider.verify_ssl, allow_redirects=False,
            ) as response:
                self.remaining()
                body = response.json()
                if not isinstance(body, dict):
                    raise ValueError("invalid envelope")
                code = body.get("code")
                if response.status_code in {401, 403} or code in {401, 403}:
                    raise MagnetOfflineError("Saved AList/OpenList credentials lack permission or have expired", "credentials_rejected")
                if response.status_code != 200 or code != 200:
                    message = str(body.get("message") or body.get("msg") or "").lower()
                    if "tool" in message and any(marker in message for marker in ("not found", "failed init", "not ready")):
                        raise MagnetOfflineError("The native cloud offline tool is unavailable in AList/OpenList", "tool_unavailable", 409)
                    raise MagnetOfflineError("AList/OpenList rejected the offline operation", "upstream_rejected")
                return body.get("data")
        except requests.Timeout as exc:
            self.remaining()
            raise MagnetOfflineError("AList/OpenList request timed out", "upstream_timeout") from exc
        except (requests.RequestException, ValueError) as exc:
            raise MagnetOfflineError("AList/OpenList is unavailable or returned an invalid response", "upstream_unavailable") from exc

    def login(self):
        if self.token:
            return
        if not (self.provider.username and self.provider.password):
            raise MagnetOfflineError("Saved AList/OpenList credentials are required", "credentials_missing", 409)
        payload = {"username": self.provider.username, "password": self.provider.password}
        if self.provider.otp_code:
            payload["otp_code"] = self.provider.otp_code
        data = self._send("POST", "/api/auth/login", payload, authenticated=False)
        self.token = (data or {}).get("token")
        if not isinstance(self.token, str) or not self.token:
            raise MagnetOfflineError("AList/OpenList login did not return a token", "credentials_rejected")
        self.provider._store_cached_token(self.token)

    def request(self, method, path, payload=None, params=None):
        self.check_access()
        self.remaining()
        self.login()
        # Never automatically retry submission: a network error can happen after
        # the cloud has accepted it, and a retry could create a second task.
        try:
            return self._send(method, path, payload, params)
        except MagnetOfflineError as exc:
            if (method != "GET" or exc.reason != "credentials_rejected" or self.provider.token
                    or not (self.provider.username and self.provider.password)):
                raise
            self.token = None
            self.provider._clear_cached_token()
            self.login()
            return self._send(method, path, payload, params)


def _within(path, root):
    return root == "/" or path == root or path.startswith(root + "/")


def _storage_for_path(client, path):
    mounts = []
    for page in range(1, 21):
        data = client.request("GET", "/api/admin/storage/list", params={"page": page, "per_page": 100})
        if not isinstance(data, dict) or not isinstance(data.get("content"), list):
            raise MagnetOfflineError("Cannot verify the destination storage driver", "invalid_storage_response")
        rows = data["content"]
        for row in rows:
            mount = str(row.get("mount_path") or "")
            if mount.startswith("/") and _within(path, mount.rstrip("/") or "/"):
                mounts.append(row)
        if page * 100 >= int(data.get("total", 0)):
            break
    else:
        raise MagnetOfflineError("Too many storage mounts to verify safely", "storage_limit", 409)
    if not mounts:
        raise MagnetOfflineError("No cloud mount exists at the destination", "unsupported_provider", 400)
    mount = max(mounts, key=lambda row: len(row["mount_path"].rstrip("/")))
    driver = mount.get("driver")
    if driver not in NATIVE_TOOLS:
        message = ("This Quark/Baidu driver cannot submit native magnet offline tasks using its existing credentials"
                   if driver in UNSUPPORTED_CLOUD_DRIVERS else "Only native 115 and GuangYaPan offline drivers are currently supported")
        raise MagnetOfflineError(message, "unsupported_provider", 400)
    if mount.get("disabled") or mount.get("status") != "work":
        raise MagnetOfflineError("The destination cloud mount is not ready", "storage_not_ready", 409)
    return driver


def _collect_links(client, destination, source_root, remaining, tool):
    queue = deque([destination])
    files = []
    visited = set()
    while queue:
        directory = queue.popleft()
        if directory in visited:
            raise MagnetOfflineError("Invalid recursive cloud listing", "invalid_file_response")
        visited.add(directory)
        if len(visited) > current_app.config["MAGNET_OFFLINE_MAX_DIRECTORIES"]:
            raise MagnetOfflineError("Offline result contains too many directories", "result_limit", 409)
        for page in range(1, 22):
            data = client.request("POST", "/api/fs/list", {
                "path": directory, "password": client.provider.path_password,
                "page": page, "per_page": 100, "refresh": True,
            })
            if not isinstance(data, dict) or not isinstance(data.get("content"), list):
                raise MagnetOfflineError("Invalid offline result listing", "invalid_file_response")
            rows = data["content"]
            for item in rows:
                name = item.get("name")
                if (not isinstance(name, str) or name in {"", ".", ".."} or "/" in name or "\\" in name
                        or any(ord(char) < 32 for char in name)):
                    raise MagnetOfflineError("Unsafe filename in offline result", "invalid_file_response")
                path = posixpath.join(directory, name)
                if item.get("is_dir"):
                    queue.append(path)
                    continue
                if len(files) >= current_app.config["MAGNET_OFFLINE_MAX_FILES"]:
                    raise MagnetOfflineError("Offline result contains too many files", "result_limit", 409)
                link = client.request("POST", "/api/fs/link", {"path": path})
                url = (link or {}).get("url")
                try:
                    parsed = urlsplit(url) if isinstance(url, str) else None
                except ValueError:
                    parsed = None
                if not parsed or parsed.scheme not in {"http", "https"} or not parsed.hostname or parsed.username or parsed.password:
                    raise MagnetOfflineError("Cloud drive did not return an HTTP(S) direct link", "direct_link_unavailable")
                if client.provider._is_same_origin(url):
                    raise MagnetOfflineError("Cloud drive returned an AList/OpenList proxy instead of a direct link", "direct_link_unavailable")
                # Cookie-based 115 links require the account download Cookie.
                # Only this driver may return it, to the authenticated owner,
                # with no-store; never return AList tokens or bearer credentials.
                headers = {}
                for key, value in (link.get("header") or {}).items():
                    allowed = {"user-agent", "referer", "origin"}
                    if tool == "115 Cloud":
                        allowed.add("cookie")
                    if key.lower() not in allowed:
                        raise MagnetOfflineError("This direct link requires private cloud credentials", "direct_link_requires_credentials")
                    separator = "; " if key.lower() == "cookie" else ", "
                    header_value = separator.join(value) if isinstance(value, list) else str(value)
                    if any(ord(char) < 32 or ord(char) == 127 for char in header_value):
                        raise MagnetOfflineError("Invalid direct-link download headers", "invalid_file_response")
                    headers[key] = header_value
                files.append({
                    "name": name, "path": posixpath.relpath(path, source_root),
                    "size": item.get("size", 0), "url": url, "headers": headers,
                })
            if page * 100 >= int(data.get("total", 0)):
                break
        else:
            raise MagnetOfflineError("Offline result exceeds the listing limit", "result_limit", 409)
    remaining()
    return sorted(files, key=lambda item: (-int(item["size"] or 0), item["path"]))


def resolve_magnet(source, magnet, path="", clock=time.monotonic, sleep=time.sleep,
                   check_access=None, user_id=None):
    check_access = check_access or (lambda: None)
    check_access()
    if source.type not in SOURCE_TYPES:
        raise MagnetOfflineError("This storage type cannot accept cloud offline downloads", "unsupported_provider", 400)
    if source.type in {"quarktv", "baidunetdisk"}:
        raise MagnetOfflineError("The existing QuarkTV/Baidu OAuth driver does not support native magnet offline downloads", "unsupported_provider", 400)
    if not _active_request.acquire(blocking=False):
        raise MagnetOfflineError("Another magnet offline request is running; try later", "busy", 429)
    provider = None
    context = {"source_id": source.id, "task_id": None, "submission_state": "not_submitted"}
    deadline = clock() + min(60, max(0.01, float(current_app.config["MAGNET_OFFLINE_TIMEOUT_SECONDS"])))

    def remaining():
        budget = deadline - clock()
        if budget <= 0:
            raise MagnetOfflineError("Magnet offline download timed out (maximum 60 seconds)", "timeout", 504)
        return budget

    try:
        provider = provider_factory.get_provider(source)
        remaining()
        client = OfflineClient(provider, remaining, check_access=check_access)
        root = provider._remote_path("")
        account_directory = str(user_id) if user_id is not None else "legacy"
        relative_destination = posixpath.join(path, "CyberStreamOffline", account_directory, uuid.uuid4().hex)
        destination = provider._remote_path(relative_destination)
        context["path"] = relative_destination
        tool = _storage_for_path(client, destination)
        if source.type in {"115cloud", "guangyapan"} and NATIVE_TOOLS[tool] != source.type:
            raise MagnetOfflineError("Cloud driver does not match the saved source type", "unsupported_provider", 400)
        # AList's public tools list only advertises tools with a configured
        # global temp directory. Native matching destinations do not need one.
        # Submit the exact native tool: if absent, upstream rejects it; never
        # fall back to SimpleHttp or a tool belonging to another cloud account.
        context["provider"] = NATIVE_TOOLS[tool]
        # A fresh destination prevents old/unrelated files from becoming results.
        client.request("POST", "/api/fs/mkdir", {"path": destination})
        context["submission_state"] = "unknown"
        submitted = client.request("POST", "/api/fs/add_offline_download", {
            "path": destination, "urls": [magnet], "tool": tool, "delete_policy": "delete_never",
        })
        tasks = (submitted or {}).get("tasks")
        task_id = tasks[0].get("id") if isinstance(tasks, list) and len(tasks) == 1 and isinstance(tasks[0], dict) else None
        if not isinstance(task_id, str) or not 1 <= len(task_id) <= 255:
            raise MagnetOfflineError("Offline submission did not return a task ID; do not retry blindly", "invalid_task_response")
        context.update(task_id=task_id, submission_state="submitted")
        while True:
            remaining()
            task = client.request("POST", "/api/task/offline_download/info", params={"tid": context["task_id"]})
            if not isinstance(task, dict) or task.get("id") != context["task_id"] or type(task.get("state")) is not int:
                raise MagnetOfflineError("Invalid offline task status", "invalid_task_response")
            state = task["state"]
            if state in {3, 4, 5, 6, 7, 8, 9} or task.get("error"):
                raise MagnetOfflineError("Cloud offline task failed, was canceled or entered retry", "task_failed")
            if state not in {0, 1, 2}:
                raise MagnetOfflineError("Unknown offline task state", "invalid_task_response")
            if state == 2:
                files = _collect_links(client, destination, root, remaining, tool)
                if files:
                    check_access()
                    return {**context, "status": "completed", "url": files[0]["url"], "headers": files[0]["headers"], "files": files}
            sleep(min(float(current_app.config["MAGNET_OFFLINE_POLL_INTERVAL_SECONDS"]), remaining()))
    except StorageProviderError as exc:
        raise MagnetOfflineError("The saved cloud source is not configured or authenticated", "storage_not_ready", 409, context) from exc
    except MagnetOfflineError as exc:
        exc.data = {**context, **exc.data}
        raise
    except Exception as exc:
        raise MagnetOfflineError("Invalid AList/OpenList offline response", "invalid_upstream_response", 502, context) from exc
    finally:
        try:
            if provider is not None:
                provider.session.close()
        finally:
            _active_request.release()
