import re
from urllib.parse import urljoin, urlsplit

from flask import current_app, has_app_context

from backend import config as default_config
from backend.app.providers.alist import AListProvider
from backend.app.providers.base import StorageProviderError
from backend.app.storage.authorization import ManagedStorageSession, validated_cloud_path


def _config_value(key, default=None):
    if has_app_context():
        return current_app.config.get(key, default)
    return getattr(default_config, key, default)


class ManagedMountProvider(AListProvider):
    """Keep managed provider traffic inside its mount or provider CDN."""

    MOUNT_TYPES = ()
    DOWNLOAD_DOMAINS = ()
    REDIRECT_STATUS = {301, 302, 303, 307, 308}

    def __init__(self, config, platform):
        super().__init__(config, platform=platform)
        session = ManagedStorageSession()
        session.trust_env = False
        session.headers.update(self.session.headers)
        self.session.close()
        self.session = session

    def _validate_mount(self, mount_path, prefix_setting):
        prefix = str(_config_value(prefix_setting, "/cyberstream") or "/cyberstream")
        normalized_prefix = validated_cloud_path(prefix)
        mount = validated_cloud_path(mount_path)
        for source_type in self.MOUNT_TYPES:
            directory = "/".join(part for part in (normalized_prefix, source_type) if part)
            prefix = directory + "/"
            if mount.startswith(prefix) and re.fullmatch(r"[a-zA-Z0-9_-]+", mount[len(prefix):]):
                return
        raise StorageProviderError("Invalid managed mount", code=40034)

    def _clean_relative_path(self, value):
        return validated_cloud_path(value)

    def _validate_download_url(self, url, allow_mount=False):
        try:
            parsed = urlsplit(url)
            host = (parsed.hostname or "").lower().rstrip(".")
            if parsed.username is not None or parsed.password is not None:
                raise ValueError
            if allow_mount and self._is_same_origin(url):
                path = validated_cloud_path(parsed.path)
                for base in (self.base_url, self.request_base_url):
                    base_path = urlsplit(base).path.strip("/")
                    mount = "/".join(part for part in (base_path, "d", self.root) if part)
                    if path.startswith(mount + "/"):
                        return url
            elif (
                parsed.scheme == "https"
                and parsed.port in (None, 443)
                and any(host == domain or host.endswith("." + domain) for domain in self.DOWNLOAD_DOMAINS)
            ):
                return url
        except (TypeError, ValueError):
            pass
        raise StorageProviderError("Cloud download URL is outside the allowed provider", code=40061)

    def _to_stream_result(self, response, request_url):
        result = super()._to_stream_result(response, request_url)
        if result[1] == 302 and result[3]:
            self._validate_download_url(result[3])
        return result

    def get_ffmpeg_input(self, path):
        public_url, request_url = self._build_signed_download_urls(path)
        response = self._open_stream_response(request_url)
        try:
            if response.status_code in self.REDIRECT_STATUS:
                location = response.headers.get("Location")
                if location:
                    return self._validate_download_url(urljoin(request_url, location))
                raise StorageProviderError("Cloud download redirect is missing", code=40061)
            response.raise_for_status()
            return public_url
        finally:
            self._close_response(response)

    def read_text(self, path, max_bytes=262144, encoding=None):
        if max_bytes <= 0:
            return ""
        url = self._validate_download_url(self._fetch_raw_url(path), allow_mount=True)
        for _ in range(5):
            response = self._open_stream_response(url)
            try:
                if response.status_code in self.REDIRECT_STATUS:
                    location = response.headers.get("Location")
                    if not location:
                        break
                    url = self._validate_download_url(urljoin(url, location), allow_mount=True)
                    continue
                response.raise_for_status()
                data = bytearray()
                for chunk in response.iter_content(chunk_size=min(16384, max_bytes)):
                    data.extend(chunk[:max_bytes - len(data)])
                    if len(data) >= max_bytes:
                        break
                return data.decode(encoding or response.encoding or "utf-8", errors="ignore")
            finally:
                self._close_response(response)
        raise StorageProviderError("Cloud download redirected too many times", code=40061)


class GuangYaPanProvider(ManagedMountProvider):
    """CyberStream-managed GuangYaPan source backed by a localhost AList mount."""

    MOUNT_TYPES = ("guangyapan",)
    DOWNLOAD_DOMAINS = ("guangyapan.com", "139.com")

    def __init__(self, config):
        source_config = dict(config or {})
        auth_state = str(source_config.get("auth_state") or "").strip().lower()
        if auth_state and auth_state != "ready":
            raise StorageProviderError("GuangYaPan source has not completed SMS verification", code=40061)
        if not bool(_config_value("MANAGED_ALIST_ENABLED", False)):
            raise StorageProviderError("Managed AList is disabled", code=40060)

        base_url = str(_config_value("MANAGED_ALIST_BASE_URL", "") or "").strip().rstrip("/")
        token = str(_config_value("MANAGED_ALIST_TOKEN", "") or "").strip()
        username = str(_config_value("MANAGED_ALIST_USERNAME", "") or "").strip()
        password = str(_config_value("MANAGED_ALIST_PASSWORD", "") or "").strip()
        if not base_url:
            raise StorageProviderError("Managed AList base URL is not configured", code=40060)
        if not token and not (username and password):
            raise StorageProviderError("Managed AList credentials are not configured", code=40060)

        mount_path = str(source_config.get("mount_path") or "").strip()
        if not mount_path:
            raise StorageProviderError("Missing GuangYaPan mount path", code=40034)

        self._validate_mount(mount_path, "MANAGED_ALIST_MOUNT_PREFIX")
        runtime_config = {
            "base_url": base_url,
            "root": mount_path,
            "token": token,
            "username": username,
            "password": password,
            "timeout": int(_config_value("MANAGED_ALIST_TIMEOUT_SECONDS", 30) or 30),
            "verify_ssl": bool(_config_value("MANAGED_ALIST_VERIFY_SSL", False)),
            "proxy_stream": False,
            "resolve_redirect_stream": True,
        }
        super().__init__(runtime_config, platform="alist")

    def check_connection(self):
        result = super().check_connection()
        for internal_field in ("base_url", "root", "platform", "site_title", "version"):
            result.pop(internal_field, None)
        if result.get("status") == "online":
            result["message"] = "GuangYaPan reachable"
        return result


class ManagedOpenListProvider(ManagedMountProvider):
    """Base provider for CyberStream-managed OpenList mounts."""

    SOURCE_LABEL = "Managed OpenList"
    NOT_READY_MESSAGE = "Managed OpenList source has not completed QR login"
    MISSING_MOUNT_MESSAGE = "Missing managed OpenList mount path"
    HEALTH_MESSAGE = "Managed OpenList reachable"

    def __init__(self, config):
        source_config = dict(config or {})
        auth_state = str(source_config.get("auth_state") or "").strip().lower()
        if auth_state == "device_limit":
            message = getattr(self, "DEVICE_LIMIT_MESSAGE", self.NOT_READY_MESSAGE)
            raise StorageProviderError(message, code=40061)
        if auth_state and auth_state != "ready":
            raise StorageProviderError(self.NOT_READY_MESSAGE, code=40061)
        if not bool(_config_value("MANAGED_OPENLIST_ENABLED", False)):
            raise StorageProviderError("Managed OpenList is disabled", code=40060)

        base_url = str(_config_value("MANAGED_OPENLIST_BASE_URL", "") or "").strip().rstrip("/")
        token = str(_config_value("MANAGED_OPENLIST_TOKEN", "") or "").strip()
        username = str(_config_value("MANAGED_OPENLIST_USERNAME", "") or "").strip()
        password = str(_config_value("MANAGED_OPENLIST_PASSWORD", "") or "").strip()
        if not base_url:
            raise StorageProviderError("Managed OpenList base URL is not configured", code=40060)
        if not token and not (username and password):
            raise StorageProviderError("Managed OpenList credentials are not configured", code=40060)

        mount_path = str(source_config.get("mount_path") or "").strip()
        if not mount_path:
            raise StorageProviderError(self.MISSING_MOUNT_MESSAGE, code=40034)

        self._validate_mount(mount_path, "MANAGED_OPENLIST_MOUNT_PREFIX")
        runtime_config = {
            "base_url": base_url,
            "root": mount_path,
            "token": token,
            "username": username,
            "password": password,
            "timeout": int(_config_value("MANAGED_OPENLIST_TIMEOUT_SECONDS", 30) or 30),
            "verify_ssl": bool(_config_value("MANAGED_OPENLIST_VERIFY_SSL", False)),
            "proxy_stream": False,
            "resolve_redirect_stream": True,
        }
        super().__init__(runtime_config, platform="openlist")

    def check_connection(self):
        result = super().check_connection()
        for internal_field in ("base_url", "root", "platform", "site_title", "version"):
            result.pop(internal_field, None)
        if result.get("status") == "online":
            result["message"] = self.HEALTH_MESSAGE
        return result


class QuarkUCManagedOpenListProvider(ManagedOpenListProvider):
    DEVICE_LIMIT_MESSAGE = "QuarkTV/UCTV device limit reached"

    @staticmethod
    def _is_device_limit_error(error):
        text = str(error or "").lower()
        return any(marker in text for marker in (
            "设备数超限",
            "设备数量超限",
            "device limit",
            "device count",
            "too many devices",
            "devices exceeded",
        ))

    def check_connection(self):
        result = super().check_connection()
        if result.get("status") != "online":
            return result
        try:
            self.list_items("")
        except Exception as exc:
            if self._is_device_limit_error(exc):
                return {
                    "status": "offline",
                    "reason": "device_limit",
                    "message": self.DEVICE_LIMIT_MESSAGE,
                    "error": str(exc),
                    "path": "/",
                    "path_exists": False,
                }
            return {
                "status": "offline",
                "reason": "request_failed",
                "message": str(exc),
                "error": str(exc),
                "path": "/",
                "path_exists": False,
            }
        return result


class TianYiCloudProvider(ManagedOpenListProvider):
    """CyberStream-managed TianYiCloud source backed by a localhost OpenList mount."""

    MOUNT_TYPES = ('tianyicloud', 'tianyicloud-pc')
    DOWNLOAD_DOMAINS = ('189.cn', '21cn.com')

    NOT_READY_MESSAGE = "TianYiCloud source has not completed QR login"
    MISSING_MOUNT_MESSAGE = "Missing TianYiCloud mount path"
    HEALTH_MESSAGE = "TianYiCloud reachable"


class Cloud115Provider(ManagedOpenListProvider):
    """CyberStream-managed 115 Cloud source backed by a localhost OpenList mount."""

    MOUNT_TYPES = ('115cloud',)
    DOWNLOAD_DOMAINS = ('115.com', '115cdn.com', '115cdn.net')

    NOT_READY_MESSAGE = "115 Cloud source has not completed QR login"
    MISSING_MOUNT_MESSAGE = "Missing 115 Cloud mount path"
    HEALTH_MESSAGE = "115 Cloud reachable"


class AliyundriveProvider(ManagedOpenListProvider):
    """CyberStream-managed Aliyundrive source backed by a localhost OpenList mount."""

    MOUNT_TYPES = ('aliyundrive',)
    DOWNLOAD_DOMAINS = ('aliyundrive.com', 'alipan.com', 'aliyundrive.net')

    NOT_READY_MESSAGE = "Aliyundrive source has not completed QR login"
    MISSING_MOUNT_MESSAGE = "Missing Aliyundrive mount path"
    HEALTH_MESSAGE = "Aliyundrive reachable"


class BaiduNetdiskProvider(ManagedOpenListProvider):
    """CyberStream-managed Baidu Netdisk source backed by a localhost OpenList mount."""

    MOUNT_TYPES = ('baidunetdisk',)
    DOWNLOAD_DOMAINS = ('baidupcs.com', 'pcs.baidu.com', 'pan.baidu.com')

    NOT_READY_MESSAGE = "Baidu Netdisk source has not completed OAuth login"
    MISSING_MOUNT_MESSAGE = "Missing Baidu Netdisk mount path"
    HEALTH_MESSAGE = "Baidu Netdisk reachable"


class Pan123Provider(ManagedOpenListProvider):
    """CyberStream-managed 123Pan source backed by a localhost OpenList mount."""

    MOUNT_TYPES = ('123pan',)
    DOWNLOAD_DOMAINS = ('123pan.com', '123pan.cn', '123865.com', '123684.com')

    NOT_READY_MESSAGE = "123Pan source has not completed password login"
    MISSING_MOUNT_MESSAGE = "Missing 123Pan mount path"
    HEALTH_MESSAGE = "123Pan reachable"


class QuarkTVProvider(QuarkUCManagedOpenListProvider):
    """CyberStream-managed QuarkTV source backed by a localhost OpenList mount."""

    MOUNT_TYPES = ('quarktv',)
    DOWNLOAD_DOMAINS = ('quark.cn', 'quarkcloud.com')

    SOURCE_LABEL = "QuarkTV"
    NOT_READY_MESSAGE = "QuarkTV source has not completed QR login"
    MISSING_MOUNT_MESSAGE = "Missing QuarkTV mount path"
    HEALTH_MESSAGE = "QuarkTV reachable"
    DEVICE_LIMIT_MESSAGE = "QuarkTV device limit reached"


class UCTVProvider(QuarkUCManagedOpenListProvider):
    """CyberStream-managed UCTV source backed by a localhost OpenList mount."""

    MOUNT_TYPES = ('uctv',)
    DOWNLOAD_DOMAINS = ('uc.cn', 'ucweb.com')

    SOURCE_LABEL = "UCTV"
    NOT_READY_MESSAGE = "UCTV source has not completed QR login"
    MISSING_MOUNT_MESSAGE = "Missing UCTV mount path"
    HEALTH_MESSAGE = "UCTV reachable"
    DEVICE_LIMIT_MESSAGE = "UCTV device limit reached"
