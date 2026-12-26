import hmac
import ipaddress
import re
from urllib.parse import urlsplit

from flask import current_app, g, has_request_context, request, session
from sqlalchemy import inspect

from backend.app.extensions import db
from backend.app.storage.authorization import is_personal_storage_endpoint
from backend.app.utils.response import api_error

ADMIN_ROLE = "admin"
MCP_INTERNAL_PRINCIPAL = "cyberstream.mcp.principal"
_MCP_INTERNAL_MARKER = object()
RESOURCE_MIGRATION_ENDPOINTS = {"library.migrate_resource_path", "library.migrate_resource_path_prefix"}


UUID_PATTERN = r"[0-9a-fA-F-]{36}"
SEASON_POSTER_GET_PATTERN = re.compile(rf"^/api/v1/movies/{UUID_PATTERN}/seasons/\d+/images/poster$")

PUBLIC_GET_PATH_PATTERNS = (
    re.compile(r"^/api/v1/resources/[^/]+/stream$"),
    re.compile(r"^/api/v1/resources/[^/]+/audio-transcode$"),
    re.compile(r"^/api/v1/movies/[^/]+/images/(?:poster|backdrop)$"),
    SEASON_POSTER_GET_PATTERN,
)

PUBLIC_DOCUMENTATION_GET_PATH_PATTERNS = (
    re.compile(r"^/api/v1/openapi\.json$"),
    re.compile(r"^/api/v1/openapi/modules(?:/[^/]+\.json)?$"),
    re.compile(r"^/api/v1/docs(?:/[^/]+)?$"),
)

PUBLIC_SYSTEM_GET_PATH_PATTERNS = (
    re.compile(r"^/api/v1/system/update-check$"),
)

PUBLIC_OAUTH_GET_PATH_PATTERNS = (
    re.compile(r"^/api/v1/storage/managed/baidunetdisk/oauth/callback$"),
)

AUTH_PUBLIC_PATHS = {
    "/",
    "/api/v1/health",
    "/api/v1/auth/login",
    "/api/v1/auth/logout",
    "/api/v1/auth/me",
}

NORMAL_USER_GET_PATTERNS = (
    re.compile(r"^/api/v1/homepage$"),
    re.compile(r"^/api/v1/featured$"),
    re.compile(r"^/api/v1/recommendations$"),
    re.compile(r"^/api/v1/filters$"),
    re.compile(r"^/api/v1/movies$"),
    re.compile(r"^/api/v1/movies/missing-episodes$"),
    re.compile(rf"^/api/v1/movies/{UUID_PATTERN}$"),
    re.compile(rf"^/api/v1/movies/{UUID_PATTERN}/recommendations$"),
    re.compile(rf"^/api/v1/movies/{UUID_PATTERN}/resources$"),
    re.compile(rf"^/api/v1/movies/{UUID_PATTERN}/seasons$"),
    re.compile(rf"^/api/v1/movies/{UUID_PATTERN}/missing-episodes$"),
    re.compile(rf"^/api/v1/movies/{UUID_PATTERN}/images/(?:poster|backdrop)$"),
    SEASON_POSTER_GET_PATTERN,
    re.compile(r"^/api/v1/libraries$"),
    re.compile(r"^/api/v1/libraries/favorites(?:$|/(?:movies|featured|recommendations|filters))"),
    re.compile(r"^/api/v1/libraries/\d+$"),
    re.compile(r"^/api/v1/libraries/\d+/(?:movies|featured|recommendations|filters)$"),
    re.compile(r"^/api/v1/user/profile$"),
    re.compile(r"^/api/v1/user/history$"),
    re.compile(r"^/api/v1/user/achievements$"),
    re.compile(r"^/api/v1/user/favorites$"),
    re.compile(rf"^/api/v1/user/favorites/{UUID_PATTERN}$"),
    re.compile(r"^/api/v1/user/vault/status$"),
    re.compile(
        rf"^/api/v1/resources/{UUID_PATTERN}/"
        r"(?:stream|streaming-qualities|stream-transcoded|external-playback|audio-transcode|"
        r"audio-transcode/diagnostics|subtitle-settings)$"
    ),
    re.compile(rf"^/api/v1/resources/{UUID_PATTERN}/subtitles/online/search$"),
)

NORMAL_USER_WRITE_PATTERNS = (
    re.compile(r"^/api/v1/user/profile$"),
    re.compile(r"^/api/v1/user/password$"),
    re.compile(r"^/api/v1/user/history$"),
    re.compile(rf"^/api/v1/user/history/{UUID_PATTERN}$"),
    re.compile(r"^/api/v1/user/achievements/unlock$"),
    re.compile(rf"^/api/v1/user/favorites/{UUID_PATTERN}$"),
    re.compile(r"^/api/v1/user/vault/(?:password|unlock|lock)$"),
    re.compile(rf"^/api/v1/resources/{UUID_PATTERN}/subtitle-settings$"),
    re.compile(rf"^/api/v1/resources/{UUID_PATTERN}/audio-transcode$"),
    re.compile(rf"^/api/v1/resources/{UUID_PATTERN}/subtitles/online/download$"),
)

MOVIE_PATH_PATTERNS = (
    re.compile(rf"^/api/v1/movies/(?P<id>{UUID_PATTERN})(?:$|/(?:recommendations|resources|seasons|images/(?:poster|backdrop)))"),
    re.compile(rf"^/api/v1/user/favorites/(?P<id>{UUID_PATTERN})$"),
)

RESOURCE_PATH_PATTERNS = (
    re.compile(
        rf"^/api/v1/resources/(?P<id>{UUID_PATTERN})/"
        r"(?:stream|streaming-qualities|stream-transcoded|external-playback|audio-transcode|"
        r"audio-transcode/diagnostics|subtitle-settings|subtitles/online/(?:search|download|bind)|"
        r"subtitles/[^/]+(?:/default)?)$"
    ),
)

PLAYBACK_TICKET_GET_PATTERNS = (
    re.compile(rf"^/api/v1/movies/{UUID_PATTERN}/images/(?:poster|backdrop)$"),
    SEASON_POSTER_GET_PATTERN,
    re.compile(
        rf"^/api/v1/resources/{UUID_PATTERN}/"
        r"(?:stream|streaming-qualities|stream-transcoded|audio-transcode|subtitles/online/search)$"
    ),
)

PLAYBACK_TICKET_POST_PATTERNS = (
    re.compile(r"^/api/v1/user/history$"),
    re.compile(rf"^/api/v1/resources/{UUID_PATTERN}/subtitles/online/(?:download|bind)$"),
)

PLAYBACK_TICKET_DELETE_PATTERNS = (
    re.compile(rf"^/api/v1/resources/{UUID_PATTERN}/subtitles/[^/]+$"),
)

LIBRARY_PATH_PATTERNS = (
    re.compile(r"^/api/v1/libraries/(?P<id>\d+)/(?:movies|featured|recommendations|filters)$"),
)

PERSONAL_LIBRARY_METHODS = {
    "libraries.create_library": {"POST"},
    "libraries.update_library": {"PATCH"},
    "libraries.delete_library": {"DELETE"},
    "libraries.list_library_sources": {"GET"},
    "libraries.bind_library_source": {"POST"},
    "libraries.update_library_source": {"PATCH"},
    "libraries.delete_library_source": {"DELETE"},
    "libraries.trigger_library_scan": {"POST"},
    "libraries.list_library_shares": {"GET"},
    "libraries.share_library": {"POST"},
    "libraries.revoke_library_share": {"DELETE"},
    "system.get_scan_status": {"GET"},
}

SUBTITLE_WRITE_METHODS = {
    "player.bind_resource_online_subtitle": "POST",
    "player.upload_resource_subtitle_file": "POST",
    "player.set_resource_default_subtitle": "POST",
    "player.delete_resource_subtitle": "DELETE",
}

def _configured_token():
    token = str(current_app.config.get("API_TOKEN") or "").strip()
    return token or None


def is_user_management_enabled():
    return bool(current_app.config.get("USER_MANAGEMENT_ENABLED"))


def is_api_auth_enabled():
    return bool(current_app.config.get("AUTH_ENABLED") and _configured_token())


def _request_token():
    header = request.headers.get("Authorization", "")
    if header.lower().startswith("bearer "):
        return header[7:].strip()
    return str(request.headers.get("X-Cyber-API-Token") or "").strip()


def _is_public_request():
    if request.method == "OPTIONS":
        return True
    if request.path in AUTH_PUBLIC_PATHS:
        return True
    if request.method == "GET" and any(pattern.match(request.path) for pattern in PUBLIC_DOCUMENTATION_GET_PATH_PATTERNS):
        return True
    if request.method == "GET" and any(pattern.match(request.path) for pattern in PUBLIC_SYSTEM_GET_PATH_PATTERNS):
        return True
    if request.method == "GET" and any(pattern.match(request.path) for pattern in PUBLIC_OAUTH_GET_PATH_PATTERNS):
        return True
    if request.method == "GET" and current_app.config.get("AUTH_EXEMPT_MEDIA_GET", True):
        return any(pattern.match(request.path) for pattern in PUBLIC_GET_PATH_PATTERNS)
    return False


def _is_user_management_public_request():
    if request.method == "OPTIONS" or request.path in AUTH_PUBLIC_PATHS:
        return True
    if request.method == "GET":
        return (
            any(pattern.match(request.path) for pattern in PUBLIC_DOCUMENTATION_GET_PATH_PATTERNS)
            or any(pattern.match(request.path) for pattern in PUBLIC_SYSTEM_GET_PATH_PATTERNS)
            or any(pattern.match(request.path) for pattern in PUBLIC_OAUTH_GET_PATH_PATTERNS)
        )
    return False


def _reset_request_auth():
    g.current_user = None
    g.auth_role = None
    g.auth_via = None


def get_current_user():
    return getattr(g, "current_user", None)


def get_current_auth_role():
    return getattr(g, "auth_role", None)


def is_admin_request():
    return get_current_auth_role() == ADMIN_ROLE


def _authenticate_api_token():
    if not is_api_auth_enabled():
        return False
    expected = _configured_token()
    supplied = _request_token()
    if expected and supplied and hmac.compare_digest(supplied, expected):
        g.current_user = None
        g.auth_role = ADMIN_ROLE
        g.auth_via = "api_token"
        return True
    return False


def authenticate_mcp_admin_token(supplied):
    if not is_api_auth_enabled():
        return False
    expected = _configured_token()
    if not expected or not supplied or not hmac.compare_digest(supplied.encode(), expected.encode()):
        return False
    g.current_user = None
    g.auth_role = ADMIN_ROLE
    g.auth_via = "api_token"
    return True


def _is_loopback(value):
    try:
        address = ipaddress.ip_address(value or "")
    except ValueError:
        return False
    return (getattr(address, "ipv4_mapped", None) or address).is_loopback


def mcp_loopback_host():
    host = urlsplit(request.host_url).hostname
    return host == "localhost" or _is_loopback(host)


def _local_mcp_management():
    if not _is_loopback(request.remote_addr) or not mcp_loopback_host():
        return False
    if "Forwarded" in request.headers:
        return False
    if any(key.startswith("X-Forwarded-") for key in request.headers.keys()):
        return bool(
            current_app.config.get("TRUST_PROXY_HEADERS")
            and current_app.config.get("PROXY_FIX_X_FOR", 1)
            and request.headers.get("X-Forwarded-For")
        )
    return True


def _require_mcp_management():
    from backend.app.api.mcp_routes import allowed_origin

    if not allowed_origin(management=True):
        return api_error(code=40385, msg="Origin is not allowed for MCP", http_status=403)

    personal = request.path in {"/api/v1/mcp/me", "/api/v1/mcp/me/token"}
    if is_user_management_enabled():
        authenticated = _load_session_user() if personal else (_authenticate_api_token() or _load_session_user())
    else:
        authenticated = authenticate_mcp_admin_token(_request_token())
        if not authenticated and not is_api_auth_enabled() and _local_mcp_management():
            g.auth_role = ADMIN_ROLE
            g.auth_via = "local"
            authenticated = True
    if not authenticated:
        return api_error(code=40100, msg="Authentication required", http_status=401)
    if not personal and not is_admin_request():
        return api_error(code=40310, msg="Admin permission required", http_status=403)
    return None


def mcp_internal_auth(principal):
    # HTTP headers are mapped to HTTP_* entries and cannot construct this identity marker.
    return (_MCP_INTERNAL_MARKER, principal)


def get_mcp_internal_principal():
    marker = request.environ.get(MCP_INTERNAL_PRINCIPAL)
    if isinstance(marker, tuple) and len(marker) == 2 and marker[0] is _MCP_INTERNAL_MARKER:
        return marker[1]
    return None


def _require_mcp_tool_principal(principal):
    from backend.app.models import User
    from backend.app.services.mcp_scopes import (
        ADMIN_SCOPES, PRIVATE_FAVORITES, RESOURCE_CLEANUP, RESOURCE_PATH_MIGRATE, USER_MANAGE,
    )

    if principal.user_id is not None:
        user = db.session.get(User, principal.user_id)
        if user is None or not user.is_enabled or not is_user_management_enabled():
            return api_error(code=40100, msg="Account is no longer active", http_status=401)
        g.current_user = user
        g.auth_role = user.role
    else:
        g.auth_role = principal.role
    g.auth_via = principal.auth_via
    scoped = principal.scopes is not None
    if scoped:
        g.mcp_token_scopes = principal.scopes
        if principal.tool_scope not in principal.scopes or (
            principal.tool_scope in ADMIN_SCOPES and not is_admin_request()
        ):
            return api_error(code=40310, msg="MCP scope permission required", http_status=403)
    if request.endpoint in RESOURCE_MIGRATION_ENDPOINTS and request.method == "POST":
        if principal.target_user_id is not None or (scoped and principal.tool_scope != RESOURCE_PATH_MIGRATE):
            return api_error(code=40310, msg="MCP scope permission required", http_status=403)
        return None  # The migration plan authorizes each resource and both locations.
    if principal.target_user_id is not None:
        if not is_admin_request() or not is_user_management_enabled() or (
            scoped and USER_MANAGE not in principal.scopes
        ):
            return api_error(code=40310, msg="Admin permission required", http_status=403)
        target = db.session.get(User, principal.target_user_id)
        if target is None or not target.is_enabled:
            return api_error(code=40490, msg="Active account not found", http_status=404)
        from backend.app.services.audit import record_audit

        record_audit("mcp.user.access", target_type="user", target_id=target.id,
                     details={"endpoint": request.endpoint, "method": request.method},
                     outcome="requested", commit=True)
        g.current_user = target
        g.auth_role = target.role
    if scoped and is_user_management_enabled() and principal.tool_scope not in ADMIN_SCOPES:
        # Personal tools use account visibility and personal preferences, including for admins.
        g.auth_role = User.ROLE_USER
    if (
        principal.vault_pin_version is not None and principal.target_user_id in (None, principal.user_id)
        and (not scoped or PRIVATE_FAVORITES in principal.scopes)
    ):
        from backend.app.services.vault import restore_mcp_vault_access

        restore_mcp_vault_access(principal.vault_pin_version)
    if request.endpoint == "storage.create_magnet_offline_download" and not g.current_user:
        return api_error(code=40100, msg="An authenticated personal account is required", http_status=401)
    if request.endpoint == "library.delete_resource_indexes" and principal.tool_scope == RESOURCE_CLEANUP:
        return _enforce_visibility_for_normal_user()  # Scope each resource in the batch.
    if is_admin_request() or _is_user_management_public_request():
        return None
    if request.endpoint != "storage.create_magnet_offline_download" and not _normal_user_can_access_route():
        return api_error(code=40310, msg="Admin permission required", http_status=403)
    return _enforce_visibility_for_normal_user()


def _load_session_user():
    user_id = session.get("user_id")
    if not user_id:
        return False
    from backend.app.models import User

    user = db.session.get(User, user_id)
    if not user or not user.is_enabled:
        session.clear()
        return False
    expected_version = session.get("session_version")
    try:
        expected_version = int(expected_version)
        current_version = int(user.session_version or 1)
    except (TypeError, ValueError):
        session.clear()
        return False
    if expected_version != current_version:
        session.clear()
        return False
    g.current_user = user
    g.auth_role = user.role
    g.auth_via = "session"
    return True


def _is_playback_ticket_request():
    if "ticket" not in request.args:
        return False
    if request.method == "GET":
        return any(pattern.match(request.path) for pattern in PLAYBACK_TICKET_GET_PATTERNS)
    if request.method == "POST":
        return any(pattern.match(request.path) for pattern in PLAYBACK_TICKET_POST_PATTERNS)
    if request.method == "DELETE":
        return any(pattern.match(request.path) for pattern in PLAYBACK_TICKET_DELETE_PATTERNS)
    return False


def _authenticate_playback_ticket():
    if not _is_playback_ticket_request():
        return False, None

    from backend.app.services.playback_tickets import (
        PlaybackTicketError,
        PlaybackTicketExpired,
        validate_playback_ticket,
    )

    try:
        ticket_auth = validate_playback_ticket(request.args.get("ticket"))
    except PlaybackTicketExpired:
        return False, api_error(code=40130, msg="Playback ticket expired", http_status=401)
    except PlaybackTicketError:
        return False, api_error(code=40130, msg="Invalid playback ticket", http_status=401)

    if ticket_auth["type"] == "admin":
        g.current_user = None
        g.auth_role = ADMIN_ROLE
        g.auth_via = "playback_ticket"
        return True, None

    user = ticket_auth["user"]
    g.current_user = user
    g.auth_role = user.role
    g.auth_via = "playback_ticket"
    return True, None


def _normal_user_can_access_route():
    if request.method in PERSONAL_LIBRARY_METHODS.get(request.endpoint, ()):
        return g.auth_via == "session"
    if request.method == SUBTITLE_WRITE_METHODS.get(request.endpoint):
        return g.auth_via in {"session", "playback_ticket"}
    if g.auth_via == "session" and is_personal_storage_endpoint(
        request.method, request.endpoint, request.url_rule.rule if request.url_rule else "",
    ):
        return True
    if request.path == "/api/v1/auth/playback-ticket" and request.method == "POST":
        return True
    if request.method == "GET":
        return any(pattern.match(request.path) for pattern in NORMAL_USER_GET_PATTERNS)
    if request.path == "/api/v1/auth/logout" and request.method == "POST":
        return True
    if request.method in {"POST", "PUT", "PATCH", "DELETE"}:
        return any(pattern.match(request.path) for pattern in NORMAL_USER_WRITE_PATTERNS)
    return False


def personal_resource_view_user_id():
    if not has_request_context() or not is_user_management_enabled():
        return None
    user = get_current_user()
    if user is None:
        return None
    # Administrators keep an unrestricted view for management, while their
    # catalogue and playback requests respect their personal hiding choices.
    if is_admin_request() and not _normal_user_can_access_route():
        return None
    # ORM reads can call this while the user is expired after a commit.
    return inspect(user).identity[0]


def _enforce_visibility_for_normal_user():
    if is_admin_request() or not is_user_management_enabled():
        return None

    from backend.app.services.user_access import (
        can_current_user_access_library_id,
        can_current_user_access_movie_id,
        can_current_user_access_resource_id,
        scope_catalog_request,
    )

    scope_catalog_request()
    for pattern in MOVIE_PATH_PATTERNS:
        match = pattern.match(request.path)
        if match and not can_current_user_access_movie_id(match.group("id")):
            return api_error(code=40320, msg="Movie is not visible for current user", http_status=403)

    for pattern in RESOURCE_PATH_PATTERNS:
        match = pattern.match(request.path)
        if match and not can_current_user_access_resource_id(match.group("id")):
            return api_error(code=40321, msg="Resource is not visible for current user", http_status=403)

    for pattern in LIBRARY_PATH_PATTERNS:
        match = pattern.match(request.path)
        if match and not can_current_user_access_library_id(int(match.group("id"))):
            return api_error(code=40322, msg="Library is not visible for current user", http_status=403)

    return None


def _require_user_session():
    # A request carrying a playback ticket must use that ticket's identity.
    if _is_playback_ticket_request():
        ok, error = _authenticate_playback_ticket()
        if error is not None:
            return error
        if not ok or (
            request.endpoint == "history.report_progress" and get_current_user() is None
        ):
            return api_error(code=40130, msg="Personal playback ticket required", http_status=401)
        if not is_admin_request() and not _normal_user_can_access_route():
            return api_error(code=40310, msg="Permission required for playback operation", http_status=403)
        return _enforce_visibility_for_normal_user()
    if _is_user_management_public_request():
        _authenticate_api_token() or _load_session_user()
        return None
    if _authenticate_api_token():
        return None
    if _load_session_user():
        if request.endpoint in RESOURCE_MIGRATION_ENDPOINTS and request.method == "POST":
            return None  # The migration plan authorizes each resource and both locations.
        if not is_admin_request() and not _normal_user_can_access_route():
            return api_error(code=40310, msg="Admin permission required", http_status=403)
        return _enforce_visibility_for_normal_user()
    return api_error(code=40100, msg="Authentication required", http_status=401)


def require_api_token():
    _reset_request_auth()

    internal_principal = get_mcp_internal_principal()
    if internal_principal is not None:
        return _require_mcp_tool_principal(internal_principal)
    if request.path == "/api/v1/mcp":
        return None  # The transport authenticates Bearer tokens before dispatch.
    if _request_token().startswith("csmcp_") or str(request.headers.get("X-Cyber-API-Token", "")).strip().startswith("csmcp_"):
        return api_error(code=40180, msg="MCP credentials are only accepted at /api/v1/mcp", http_status=401)
    if request.endpoint in {"mcp.copy_personal_token", "mcp.personal_token_scopes"} and request.method != "OPTIONS":
        if (
            not is_user_management_enabled()
            or "Authorization" in request.headers
            or "X-Cyber-API-Token" in request.headers
            or not _load_session_user()
        ):
            return api_error(code=40100, msg="Personal account session required", http_status=401)
        return None
    if request.method != "OPTIONS" and (
        request.path in {"/api/v1/mcp/me", "/api/v1/mcp/me/token"}
        or request.path.startswith("/api/v1/admin/mcp/")
    ):
        return _require_mcp_management()

    # These operations must belong to a real account, even when a shared admin
    # API token or playback ticket would otherwise pass global authentication.
    offline_download = request.endpoint == "storage.create_magnet_offline_download" and request.method == "POST"
    offline_owner = request.endpoint == "storage.set_source_offline_owner" and request.method == "PUT"
    if offline_download or offline_owner:
        if not is_user_management_enabled():
            return api_error(code=50370, msg="Account login must be enabled for cloud offline downloads", http_status=503)
        if not _load_session_user():
            return api_error(code=40100, msg="Account login required; shared tokens are not accepted", http_status=401)
        if offline_owner and not is_admin_request():
            return api_error(code=40310, msg="Admin permission required", http_status=403)
        return None

    if is_user_management_enabled():
        return _require_user_session()
    if request.endpoint in RESOURCE_MIGRATION_ENDPOINTS and request.method == "POST":
        if not _authenticate_api_token():
            return api_error(code=40100, msg="Administrator API token required", http_status=401)
        return None
    if request.method == "POST" and request.path == "/api/v1/user/history" and "ticket" in request.args:
        return api_error(code=40130, msg="Personal account required", http_status=401)

    if not is_api_auth_enabled() or _is_public_request():
        return None

    expected = _configured_token()
    supplied = _request_token()
    if not supplied:
        return api_error(code=40100, msg="Authentication required", http_status=401)
    if not hmac.compare_digest(supplied, expected):
        return api_error(code=40300, msg="Invalid API token", http_status=403)
    return None
