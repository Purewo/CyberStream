"""Explicit list of REST operations callable through MCP."""

import base64
import binascii
import json
import re
from dataclasses import dataclass, replace
from io import BytesIO
from urllib.parse import quote, quote_plus, urlsplit
from uuid import UUID

from flask import current_app, request
from werkzeug.http import parse_options_header
from werkzeug.test import EnvironBuilder

from backend.app.models import User
from backend.app.security import MCP_INTERNAL_PRINCIPAL, is_user_management_enabled, mcp_internal_auth
from backend.app.services.mcp_scopes import (
    ADMIN_SCOPES, CATALOG_READ, HISTORY_SYNC, LIBRARY_MANAGE, PRIVATE_FAVORITES, RESOURCE_CLEANUP,
    RESOURCE_PATH_MIGRATE, SUBTITLE_ACCESS, USER_MANAGE, resource_delete_scope,
)
from backend.app.services.subtitles import _decode_subtitle_text


@dataclass(frozen=True)
class Tool:
    name: str
    method: str
    path: str
    description: str
    access: str = "admin"
    adapter: str = "json"


# Paths are literals with typed identifiers. There is no generic REST proxy.
TOOLS = {
    tool.name: tool for tool in (
        Tool("movies_search", "GET", "/movies", "Search and browse movies with filters and pagination.", "user"),
        Tool("movies_missing_episodes", "GET", "/movies/missing-episodes", "Scan visible series for aired episodes missing from the library.", "user"),
        Tool("movie_detail", "GET", "/movies/{movie_id}", "Get a movie and its metadata.", "user"),
        Tool("movie_resources", "GET", "/movies/{movie_id}/resources", "List grouped playback resources for a movie.", "user"),
        Tool("movie_seasons", "GET", "/movies/{movie_id}/seasons", "List a series' seasons and episodes.", "user"),
        Tool("movie_recommendations", "GET", "/movies/{movie_id}/recommendations", "Recommend movies related to a movie.", "user"),
        Tool("catalog_recommendations", "GET", "/recommendations", "Recommend movies from the visible catalog.", "user"),
        Tool("catalog_featured", "GET", "/featured", "List featured movies.", "user"),
        Tool("catalog_filters", "GET", "/filters", "List available catalog filters.", "user"),
        Tool("homepage", "GET", "/homepage", "Get the personalized homepage and sections.", "user"),
        Tool("other_videos", "GET", "/other-videos", "Browse videos outside the public catalog."),
        Tool("libraries_list", "GET", "/libraries", "List available libraries.", "user"),
        Tool("library_detail", "GET", "/libraries/{library_id}", "Get a library.", "user"),
        Tool("library_movies", "GET", "/libraries/{library_id}/movies", "Browse a library's movies.", "user"),
        Tool("library_featured", "GET", "/libraries/{library_id}/featured", "List featured movies in a library.", "user"),
        Tool("library_recommendations", "GET", "/libraries/{library_id}/recommendations", "Get library recommendations.", "user"),
        Tool("library_filters", "GET", "/libraries/{library_id}/filters", "Get library filters.", "user"),
        Tool("favorites_library", "GET", "/libraries/favorites", "Get the virtual favorites library.", "personal"),
        Tool("favorites_library_movies", "GET", "/libraries/favorites/movies", "Browse the virtual favorites library.", "personal"),
        Tool("favorites_library_featured", "GET", "/libraries/favorites/featured", "Get featured favorites.", "personal"),
        Tool("favorites_library_recommendations", "GET", "/libraries/favorites/recommendations", "Get recommendations from favorites.", "personal"),
        Tool("favorites_library_filters", "GET", "/libraries/favorites/filters", "Get available favorites filters.", "personal"),
        Tool("library_create", "POST", "/libraries", "Create a library."),
        Tool("library_update", "PATCH", "/libraries/{library_id}", "Update a library."),
        Tool("library_delete", "DELETE", "/libraries/{library_id}", "Delete a library."),
        Tool("library_sources", "GET", "/libraries/{library_id}/sources", "List a library's source bindings."),
        Tool("library_source_add", "POST", "/libraries/{library_id}/sources", "Add a library source binding."),
        Tool("library_source_update", "PATCH", "/libraries/{library_id}/sources/{binding_id}", "Update a library source binding."),
        Tool("library_source_delete", "DELETE", "/libraries/{library_id}/sources/{binding_id}", "Remove a library source binding."),
        Tool("library_memberships", "GET", "/libraries/{library_id}/movie-memberships", "List explicit movie memberships."),
        Tool("library_memberships_set", "POST", "/libraries/{library_id}/movie-memberships", "Set explicit include or exclude memberships."),
        Tool("library_memberships_remove", "POST", "/libraries/{library_id}/movie-memberships/delete", "Remove explicit memberships."),
        Tool("library_scan", "POST", "/libraries/{library_id}/scan", "Start a scan of a library."),
        Tool("history_list", "GET", "/user/history", "List personal viewing history.", "personal"),
        Tool("history_report", "POST", "/user/history", "Save personal viewing progress.", "personal"),
        Tool("history_delete", "DELETE", "/user/history/{resource_id}", "Delete a personal history entry.", "personal"),
        Tool("history_clear", "DELETE", "/user/history", "Clear viewing history for the authenticated scope.", "personal"),
        Tool("favorites_list", "GET", "/user/favorites", "List personal favorites.", "personal"),
        Tool("favorite_get", "GET", "/user/favorites/{movie_id}", "Get personal favorite status.", "personal"),
        Tool("favorite_add", "POST", "/user/favorites/{movie_id}", "Add a personal favorite.", "personal"),
        Tool("favorite_remove", "DELETE", "/user/favorites/{movie_id}", "Remove a personal favorite.", "personal"),
        Tool("achievements_list", "GET", "/user/achievements", "List personal achievements.", "personal"),
        Tool("achievement_unlock", "POST", "/user/achievements/unlock", "Unlock a supported personal achievement.", "personal"),
        Tool("playback_info", "GET", "/resources/{resource_id}/external-playback", "Get the JSON playback manifest for a resource.", "user"),
        Tool("playback_qualities", "GET", "/resources/{resource_id}/streaming-qualities", "List stream qualities for a resource.", "user"),
        Tool("subtitle_settings", "GET", "/resources/{resource_id}/subtitle-settings", "Get subtitle settings.", "user"),
        Tool("subtitle_settings_update", "PATCH", "/resources/{resource_id}/subtitle-settings", "Update subtitle settings for the current scope.", "user"),
        Tool("subtitles_online_search", "GET", "/resources/{resource_id}/subtitles/online/search", "Search for online subtitles.", "user"),
        Tool("subtitles_online_preview", "POST", "/resources/{resource_id}/subtitles/online/download", "Download a candidate and preview its decoded subtitle text.", "user", "subtitle_preview"),
        Tool("subtitles_online_bind", "POST", "/resources/{resource_id}/subtitles/online/bind", "Bind an online subtitle to a shared resource."),
        Tool("subtitles_upload", "POST", "/resources/{resource_id}/subtitles/upload", "Upload text or Base64 and bind it to a shared resource.", "admin", "subtitle_upload"),
        Tool("subtitle_set_default", "POST", "/resources/{resource_id}/subtitles/{subtitle_id}/default", "Set a shared resource's default subtitle."),
        Tool("subtitle_delete", "DELETE", "/resources/{resource_id}/subtitles/{subtitle_id}", "Delete a shared resource's bound subtitle."),
        Tool("metadata_overview", "GET", "/metadata/overview", "Summarize metadata coverage."),
        Tool("metadata_quality_summary", "GET", "/metadata/quality-summary", "Summarize metadata quality and review queues."),
        Tool("metadata_review_taxonomy", "GET", "/metadata/review-taxonomy", "List review issue types."),
        Tool("metadata_providers", "GET", "/metadata/providers", "List metadata providers and capabilities."),
        Tool("metadata_work_items", "GET", "/metadata/work-items", "List metadata review work items."),
        Tool("metadata_episode_review", "GET", "/metadata/episode-review-items", "List episode review items."),
        Tool("metadata_episode_diagnostics", "GET", "/movies/{movie_id}/episode-diagnostics", "Diagnose a series' episode metadata."),
        Tool("metadata_pending_publish", "POST", "/metadata/pending-review/publish", "Publish reviewed pending items."),
        Tool("metadata_pending_backfill", "POST", "/metadata/pending-review/backfill", "Backfill review status for matching items."),
        Tool("metadata_search", "GET", "/movies/{movie_id}/metadata/search", "Search metadata provider candidates."),
        Tool("metadata_preview", "POST", "/movies/{movie_id}/metadata/preview", "Preview a metadata candidate."),
        Tool("metadata_match", "POST", "/movies/{movie_id}/metadata/match", "Match a movie to a chosen metadata candidate."),
        Tool("metadata_refresh", "POST", "/movies/{movie_id}/metadata/refresh", "Refresh metadata for a matched movie."),
        Tool("metadata_rescrape", "POST", "/movies/{movie_id}/metadata/re-scrape", "Re-scrape a movie."),
        Tool("metadata_rescrape_batch", "POST", "/metadata/re-scrape", "Re-scrape a batch of movies."),
        Tool("metadata_rescrape_plan", "POST", "/metadata/re-scrape/plan", "Preview a batch re-scrape plan."),
        Tool("metadata_rescrape_job", "POST", "/metadata/re-scrape/jobs", "Start a batch re-scrape job."),
        Tool("movie_create_manual", "POST", "/movies/manual", "Create a manual movie record."),
        Tool("movie_edit", "PATCH", "/movies/{movie_id}", "Edit movie metadata."),
        Tool("movie_visibility", "PATCH", "/movies/{movie_id}/catalog-visibility", "Change a movie's catalog visibility."),
        Tool("movie_resources_sync", "POST", "/movies/{movie_id}/resources/sync", "Synchronize a movie's resources."),
        Tool("movie_resources_attach", "POST", "/movies/{movie_id}/resources/attach", "Attach resources to a movie."),
        Tool("resources_path_migrate", "POST", "/resources/path-migrate",
             "Update the location of one existing resource. Set body.dry_run=true to preview.", "user"),
        Tool("resources_path_prefix_migrate", "POST", "/resources/path-prefix-migrate",
             "Preview a directory prefix migration. Set body.dry_run=false to apply eligible rows.", "user"),
        Tool("resources_delete", "POST", "/resources/delete-index",
             "Pass resource_id or up to 100 resource_ids and check each data.results entry."),
        Tool("resource_metadata_edit", "PATCH", "/resources/{resource_id}/metadata", "Edit a resource's metadata. episode accepts signed integers including zero, sorted ascending within a season. Set title for a custom name."),
        Tool("resources_metadata_edit", "PATCH", "/movies/{movie_id}/resources/metadata", "Edit multiple resources' metadata. Each episode may be negative, zero or positive, sorted ascending within its season."),
        Tool("season_metadata_edit", "PATCH", "/movies/{movie_id}/seasons/{season}/metadata", "Edit season metadata."),
        Tool("images_status", "GET", "/movies/{movie_id}/images/status", "Get movie image cache status."),
        Tool("images_preload", "POST", "/images/preload", "Preload image assets."),
        Tool("images_refresh", "POST", "/images/refresh", "Refresh image assets."),
        Tool("image_delete", "DELETE", "/movies/{movie_id}/images/{kind}", "Delete a movie image asset."),
        Tool("resource_reviews", "GET", "/reviews/resources", "List resource review items."),
        Tool("storage_sources", "GET", "/storage/sources", "List storage mount points."),
        Tool("storage_source", "GET", "/storage/sources/{source_id}", "Get a storage mount point."),
        Tool("storage_health", "GET", "/storage/sources/{source_id}/health", "Check a storage mount point."),
        Tool("storage_browse", "GET", "/storage/sources/{source_id}/browse", "Browse files in a storage mount point."),
        Tool("storage_refresh", "POST", "/storage/sources/{source_id}/refresh", "Refresh a storage mount point."),
        Tool("storage_scan", "POST", "/storage/sources/{source_id}/scan", "Start a storage mount scan."),
        Tool("storage_provider_types", "GET", "/storage/provider-types", "List supported storage provider types."),
        Tool("storage_capabilities", "GET", "/storage/capabilities", "Get storage provider capabilities."),
        Tool("storage_offline_download", "POST", "/storage/offline-download", "Submit a magnet to a cloud mount owned by the current account.", "account"),
        Tool("resource_governance_summary", "GET", "/resources/governance-summary", "Summarize resource governance state."),
        Tool("resource_governance_items", "GET", "/resources/governance-items", "List resource governance items."),
        Tool("resource_governance_plan", "POST", "/resources/governance/plan", "Preview a resource governance plan."),
        Tool("resource_governance_job", "POST", "/resources/governance/jobs", "Start a resource governance job."),
        Tool("resource_governance_live_check", "POST", "/resources/governance/live-check/jobs", "Start a live resource health check."),
        Tool("resource_governance_restore_plan", "POST", "/resources/governance/restore/plan", "Preview a resource restore plan."),
        Tool("resource_governance_restore_job", "POST", "/resources/governance/restore/jobs", "Start a resource restore job."),
        Tool("system_health", "GET", "/health", "Get backend and database health.", "user"),
        Tool("system_scan_status", "GET", "/scan", "Get media scan status."),
        Tool("system_scan", "POST", "/scan", "Start a media scan."),
        Tool("jobs_list", "GET", "/jobs", "List background jobs."),
        Tool("job_detail", "GET", "/jobs/{job_id}", "Get a background job."),
        Tool("jobs_prune", "POST", "/jobs/prune", "Prune completed background jobs according to the given limits."),
        Tool("tmdb_config_status", "GET", "/system/tmdb-config", "Get redacted TMDB configuration state."),
        Tool("tmdb_check", "GET", "/system/tmdb-config/check", "Check TMDB connectivity and credential status."),
        Tool("homepage_config", "GET", "/homepage/config", "Read homepage configuration."),
        Tool("homepage_config_update", "PATCH", "/homepage/config", "Update homepage configuration."),
        Tool("users_list", "GET", "/admin/users", "List accounts and their library rules."),
        Tool("user_detail", "GET", "/admin/users/{user_id}", "Get an account and its library rules."),
        Tool("user_visibility", "GET", "/admin/users/{user_id}/visibility-preview", "Preview which libraries and movies an account can access."),
        Tool("user_library_rules_update", "PUT", "/admin/users/{user_id}/library-rules", "Replace an account's library visibility rules.", "scoped_admin"),
        Tool("audit_list", "GET", "/admin/audit-logs", "Query the audit log."),
    )
}

# Unmapped tools stay unavailable to personal keys, including privileged keys.
SCOPE_TOOLS = {
    CATALOG_READ: (
        "movies_search", "movies_missing_episodes", "movie_detail", "movie_resources", "movie_seasons",
        "movie_recommendations", "catalog_recommendations", "catalog_featured", "catalog_filters", "homepage",
        "libraries_list", "library_detail", "library_movies", "library_featured", "library_recommendations",
        "library_filters", "playback_info", "playback_qualities",
    ),
    HISTORY_SYNC: ("history_list", "history_report", "history_delete", "history_clear"),
    SUBTITLE_ACCESS: (
        "subtitle_settings", "subtitle_settings_update", "subtitles_online_search", "subtitles_online_preview",
    ),
    PRIVATE_FAVORITES: (
        "favorites_library", "favorites_library_movies", "favorites_library_featured",
        "favorites_library_recommendations", "favorites_library_filters", "favorites_list",
        "favorite_get", "favorite_add", "favorite_remove",
    ),
    LIBRARY_MANAGE: (
        "library_memberships", "library_memberships_set", "library_memberships_remove",
        "library_scan", "storage_scan", "system_scan_status", "system_scan",
        "subtitles_online_bind", "subtitles_upload", "subtitle_set_default", "subtitle_delete",
        "metadata_overview", "metadata_quality_summary", "metadata_review_taxonomy", "metadata_providers",
        "metadata_work_items", "metadata_episode_review", "metadata_episode_diagnostics", "metadata_pending_publish",
        "metadata_pending_backfill", "metadata_search", "metadata_preview", "metadata_match", "metadata_refresh",
        "metadata_rescrape", "metadata_rescrape_batch", "metadata_rescrape_plan", "metadata_rescrape_job",
        "movie_create_manual", "movie_edit", "movie_visibility", "movie_resources_sync", "movie_resources_attach",
        "resources_delete", "resource_metadata_edit", "resources_metadata_edit", "season_metadata_edit",
    ),
    USER_MANAGE: ("users_list", "user_detail", "user_visibility", "user_library_rules_update"),
    RESOURCE_CLEANUP: ("resources_delete",),
    RESOURCE_PATH_MIGRATE: ("resources_path_migrate", "resources_path_prefix_migrate"),
}
_TOOL_SCOPES = {name: scope for scope, names in SCOPE_TOOLS.items() for name in names if name != "resources_delete"}
_SUBTITLE_SETTINGS_TOOLS = {"subtitle_settings", "subtitle_settings_update"}

_PATH_PARAMETER = re.compile(r"{(\w+)}")
_INTEGER_PATHS = {"library_id", "binding_id", "source_id", "user_id", "season"}
_UUID_PATHS = {"movie_id", "resource_id"}
_OPENAPI_ID_ALIASES = {"movie_id", "resource_id", "library_id", "source_id"}
_SAFE_PATH_STRING = re.compile(r"[a-zA-Z0-9_-]{1,160}")
_OBJECT = {"type": "object"}
_UPLOAD_SCHEMA = {
    "type": "object",
    "properties": {
        "filename": {"type": "string", "description": "Subtitle filename including its extension."},
        "content": {"type": "string", "description": "UTF-8 subtitle text."},
        "content_base64": {"type": "string", "description": "Standard Base64-encoded subtitle bytes."},
        "set_default": {"type": "boolean", "default": False},
    },
    "required": ["filename"],
    "oneOf": [{"required": ["content"]}, {"required": ["content_base64"]}],
    "additionalProperties": False,
}
_BODY_METHODS = {"POST", "PUT", "PATCH", "DELETE"}
_QUERY_TYPES = [
    {"type": "string"}, {"type": "integer"}, {"type": "number"}, {"type": "boolean"},
]


def _can_target(tool, principal):
    if principal.role != User.ROLE_ADMIN or not is_user_management_enabled():
        return False
    if principal.scopes is not None:
        return USER_MANAGE in principal.scopes and (
            _TOOL_SCOPES.get(tool.name) == HISTORY_SYNC or tool.name in _SUBTITLE_SETTINGS_TOOLS
        )
    return tool.access in {"personal", "account"} or tool.name in _SUBTITLE_SETTINGS_TOOLS


def can_call(tool, principal):
    if tool.name == "resources_delete":
        return resource_delete_scope(principal) is not None
    if principal.auth_via == "mcp_token":
        scope = _TOOL_SCOPES.get(tool.name)
        if not principal.scopes or scope not in principal.scopes:
            return False
        if scope in ADMIN_SCOPES and principal.role != User.ROLE_ADMIN:
            return False
    elif tool.access == "scoped_admin":
        return False
    if _can_target(tool, principal):
        return True
    if tool.access == "account":
        return principal.user_id is not None
    if tool.access == "personal":
        return principal.user_id is not None or not is_user_management_enabled()
    return tool.access == "user" or principal.role == User.ROLE_ADMIN


def _inline_schema(value, spec, refs=()):
    if isinstance(value, list):
        return [_inline_schema(item, spec, refs) for item in value]
    if not isinstance(value, dict):
        return value
    ref = value.get("$ref")
    if ref:
        if not ref.startswith("#/components/") or ref in refs:
            return {}
        target = spec
        for segment in ref[2:].split("/"):
            target = target.get(segment, {})
        return _inline_schema(target, spec, (*refs, ref))
    return {
        key: _inline_schema(item, spec, refs)
        for key, item in value.items()
        if key not in {"example", "examples", "nullable"}
    }


def input_schema(tool, spec):
    if tool.name == "resources_delete":
        uid = {"type": "string", "format": "uuid"}
        return {
            "type": "object", "additionalProperties": False,
            "properties": {"resource_id": uid, "resource_ids": {
                "type": "array", "items": uid, "minItems": 1, "maxItems": 100,
            }},
            "oneOf": [{"required": ["resource_id"]}, {"required": ["resource_ids"]}],
        }
    names = _PATH_PARAMETER.findall(tool.path)
    properties = {}
    for name in names:
        if name in _INTEGER_PATHS:
            properties[name] = {"type": "integer", "minimum": 0 if name == "season" else 1, "maximum": 2**63 - 1}
        else:
            properties[name] = {"type": "string"}
            if name in _UUID_PATHS:
                properties[name]["format"] = "uuid"
    legacy_path = _PATH_PARAMETER.sub(
        lambda match: "{id}" if match[1] in _OPENAPI_ID_ALIASES else match[0], tool.path,
    )
    paths = spec.get("paths", {})
    path_item = paths.get("/api/v1" + tool.path) or paths.get("/api/v1" + legacy_path, {})
    operation = path_item.get(tool.method.lower(), {})
    query = {}
    query_required = []
    for param in path_item.get("parameters", []) + operation.get("parameters", []):
        param = _inline_schema(param, spec)
        if param.get("in") != "query" or param.get("name") == "ticket":
            continue
        key = param["name"]
        query[key] = {**param.get("schema", {})}
        if param.get("description"):
            query[key]["description"] = param["description"]
        if param.get("required"):
            query_required.append(key)
    if tool.name == "playback_info":
        query.pop("format", None)
    properties["query"] = {
        **_OBJECT, "properties": query,
        "additionalProperties": {"anyOf": _QUERY_TYPES + [{"type": "array", "items": {"anyOf": _QUERY_TYPES}}]},
    }
    required = list(names)
    if query_required:
        properties["query"]["required"] = query_required
        required.append("query")
    if tool.adapter == "subtitle_upload":
        properties["body"] = _UPLOAD_SCHEMA
        required.append("body")
    elif tool.method in _BODY_METHODS:
        body = _inline_schema(operation.get("requestBody", {}), spec)
        schema = body.get("content", {}).get("application/json", {}).get("schema", {})
        properties["body"] = {**schema, **_OBJECT}
        if body.get("required"):
            required.append("body")
    return {**_OBJECT, "properties": properties, "required": required, "additionalProperties": False}


def describe_tool(tool, spec, principal):
    schema = input_schema(tool, spec)
    if _can_target(tool, principal):
        schema["properties"]["target_user_id"] = {
            "type": "integer", "minimum": 1, "maximum": 2**63 - 1,
            "description": "Admin only. Select one account from users_list. Vault access is not transferred.",
        }
        if principal.user_id is None:
            schema["required"].append("target_user_id")
    if tool.name == "resources_delete":
        description = (
            "Remove shared indexes and subtitle bindings for the selected resources. Preserve files and movies. "
            "Detach history from the removed indexes."
            if resource_delete_scope(principal) == LIBRARY_MANAGE else
            "Hide selected resources from your account. Shared indexes, files and history are preserved."
        )
        return {"name": tool.name, "description": f"{description} {tool.description}", "inputSchema": schema,
                "annotations": {"readOnlyHint": False, "destructiveHint": True}}
    return {
        "name": tool.name,
        "description": tool.description,
        "inputSchema": schema,
        "annotations": {"readOnlyHint": tool.method == "GET" or tool.adapter == "subtitle_preview"},
    }


def _path_argument(name, value):
    if name in _INTEGER_PATHS:
        minimum = 0 if name == "season" else 1
        if type(value) is int and minimum <= value < 2**63:
            return str(value)
    elif isinstance(value, str):
        if name in _UUID_PATHS:
            try:
                return str(UUID(value))
            except ValueError:
                pass
        elif _SAFE_PATH_STRING.fullmatch(value):
            return value
    raise ValueError(f"Invalid or missing {name}")


def _query_arguments(tool, arguments):
    query = arguments.get("query", {})
    if not isinstance(query, dict):
        raise ValueError("query must be an object")
    pairs = []
    for key, value in query.items():
        if key == "ticket" or (tool.name == "playback_info" and key == "format"):
            raise ValueError("Unsupported query field")
        for item in value if isinstance(value, list) else [value]:
            if type(item) not in {str, int, float, bool}:
                raise ValueError("Query values must be scalars or arrays of scalars")
            pairs.append((key, str(item).lower() if isinstance(item, bool) else str(item)))
    return pairs


def _subtitle_upload(body):
    filename = body.get("filename")
    default = body.get("set_default", False)
    if (
        set(body) - _UPLOAD_SCHEMA["properties"].keys()
        or not isinstance(filename, str) or not filename.strip()
        or len(filename) > 255 or re.search(r'[/\\\x00-\x1f\x7f"]', filename)
        or type(default) is not bool
    ):
        raise ValueError("Invalid subtitle filename or set_default")
    if ("content" in body) == ("content_base64" in body):
        raise ValueError("Provide exactly one of content or content_base64")
    try:
        if "content" in body and isinstance(body["content"], str):
            content = body["content"].encode("utf-8")
        elif isinstance(body.get("content_base64"), str):
            content = base64.b64decode(body["content_base64"], validate=True)
        else:
            raise ValueError
    except (UnicodeError, binascii.Error, ValueError):
        raise ValueError("Invalid subtitle text or Base64 content") from None
    return {"file": (BytesIO(content), filename), "set_default": str(default).lower()}


_SENSITIVE_KEY = re.compile(
    r"password|passwd|(?:^|_)pin(?:_|$)|secret|credential|cookie|authorization"
    r"|(?:^|_)(?:access_?|refresh_?|api_?|tmdb_?)?token(?:_hash)?$|api_?key$",
    re.IGNORECASE,
)
_URL = re.compile(r"(?i)\b(?:https?|ftp|smb|webdavs?)://[^\s<>\"']+")
_SECRET_QUERY = re.compile(r"(?i)([?&](?:access_token|refresh_token|token|api_key|password)=)[^&#\s]*")
_PASSWORD_HASH = re.compile(r"\b(?:scrypt|pbkdf2:[a-z0-9]+):[^\s\"'<>]+", re.IGNORECASE)


def _url_authority(parsed):
    default_ports = {"http": 80, "https": 443}
    return (parsed.hostname or "").casefold(), parsed.port or default_ports.get(parsed.scheme)


def _result_redactor():
    config = current_app.config
    keys = ["TMDB_TOKEN", "API_TOKEN", "SESSION_SECRET", "SECRET_KEY", "PLAYBACK_TICKET_SECRET"]
    managed_authorities = set()
    for prefix in ("MANAGED_ALIST", "MANAGED_OPENLIST"):
        keys += [key for key in config if key.startswith(prefix) and _SENSITIVE_KEY.search(key)]
        keys.append(f"{prefix}_BASE_URL")
        parsed = urlsplit(str(config.get(f"{prefix}_BASE_URL") or ""))
        if parsed.hostname:
            managed_authorities.add(_url_authority(parsed))
    secrets = set()
    for key in keys:
        value = config.get(key)
        if isinstance(value, str) and value:
            secrets.update((value, quote(value, safe=""), quote_plus(value, safe="")))
    managed_addresses = [
        re.escape(f"{'[' + host + ']' if ':' in host else host}:{port}")
        for host, port in managed_authorities if port is not None
    ]
    bare_addresses = re.compile(
        rf"(?<![\w.])(?:{'|'.join(managed_addresses)})(?!\d)", re.IGNORECASE,
    ) if managed_addresses else None
    alternatives = []
    for value in sorted(secrets, key=len, reverse=True):
        escaped = re.escape(value)
        alternatives.append(escaped if len(value) >= 6 else rf"(?<!\w){escaped}(?!\w)")
    literals = re.compile("|".join(alternatives)) if alternatives else None

    def scrub_text(text):
        def scrub_url(match):
            value = match[0]
            try:
                parsed = urlsplit(value)
                if parsed.username is not None or _url_authority(parsed) in managed_authorities:
                    return "[redacted URL]"
            except ValueError:
                return "[redacted URL]"
            return _SECRET_QUERY.sub(r"\1[redacted]", value)

        text = _URL.sub(scrub_url, text)
        if bare_addresses:
            text = bare_addresses.sub("[redacted address]", text)
        text = _PASSWORD_HASH.sub("[redacted]", text)
        return literals.sub("[redacted]", text) if literals else text

    def scrub(value):
        if isinstance(value, dict):
            return {scrub_text(key): scrub(item) for key, item in value.items() if not _SENSITIVE_KEY.search(key)}
        if isinstance(value, list):
            return [scrub(item) for item in value]
        return scrub_text(value) if isinstance(value, str) else value

    return scrub


def tool_result(payload, *, error=False):
    return {
        "content": [{"type": "text", "text": json.dumps(payload, ensure_ascii=True, allow_nan=False)}],
        "structuredContent": payload,
        "isError": error,
    }


def tool_error(message, *, status=400, code=None):
    return tool_result({"status": status, "code": code, "msg": message, "data": None}, error=True)


def _adapt_response(response, tool):
    status = response.status_code
    if response.is_json:
        payload = response.get_json()
        if isinstance(payload, dict):
            return tool_result(_result_redactor()(payload), error=status >= 400)
    if status == 200 and tool.adapter == "subtitle_preview":
        content = response.get_data()
        if response.headers.get("X-Cyber-Subtitle-Archive-Kind"):
            return tool_error("Subtitle preview requires an extracted text track", status=422)
        preview = _decode_subtitle_text(content)
        if "\x00" in preview:
            return tool_error("Subtitle preview requires a text track", status=422)
        limit = 16_000
        _, options = parse_options_header(response.headers.get("Content-Disposition", ""))
        payload = {
            "code": 200,
            "msg": "Subtitle preview",
            "data": {
                "filename": options.get("filename"),
                "content": preview[:limit],
                "truncated": len(preview) > limit,
            },
        }
        return tool_result(_result_redactor()(payload))
    return tool_error("Operation returned an unsupported response", status=status)


def invoke_tool(tool, arguments, principal):
    if not can_call(tool, principal):
        return tool_error("This tool is not available to the current account", status=403, code=40310)
    if tool.name == "resources_delete":
        if set(arguments) not in ({"resource_id"}, {"resource_ids"}):
            return tool_error("Pass only resource_id or resource_ids")
        arguments = {"body": arguments}
    if tool.name == "user_library_rules_update" and arguments.get("user_id") == principal.user_id:
        return tool_error("This tool can only change other accounts' library rules", status=403, code=40310)
    if principal.scopes is not None:
        scope = resource_delete_scope(principal) if tool.name == "resources_delete" else _TOOL_SCOPES[tool.name]
        principal = replace(principal, tool_scope=scope)
    if "target_user_id" in arguments:
        if not _can_target(tool, principal):
            return tool_error("Account selection is not permitted", status=403, code=40310)
        arguments = arguments.copy()
        target = arguments.pop("target_user_id")
        if type(target) is not int or not 0 < target < 2**63:
            return tool_error("Invalid target_user_id")
        principal = replace(principal, target_user_id=target)
    elif _can_target(tool, principal) and principal.user_id is None:
        return tool_error("target_user_id is required for this administrator credential")
    for key in ("query", "body"):
        obj = arguments.get(key)
        if isinstance(obj, dict) and {"target_user_id", "user_id"} & obj.keys():
            return tool_error("Account selection is not accepted in query or body")
    try:
        path = _PATH_PARAMETER.sub(lambda match: _path_argument(match[1], arguments.get(match[1])), tool.path)
        allowed = {"query", *_PATH_PARAMETER.findall(tool.path)}
        if tool.method in _BODY_METHODS:
            allowed.add("body")
        if arguments.keys() - allowed:
            raise ValueError("Unexpected tool arguments")
        query = _query_arguments(tool, arguments)
        body = arguments.get("body")
        if "body" in arguments and not isinstance(body, dict):
            raise ValueError("body must be an object")
        data = {}
        if tool.adapter == "subtitle_upload":
            data = {"data": _subtitle_upload(body or {})}
        elif body is not None:
            data = {"json": body}
    except ValueError as exc:
        return tool_error(str(exc))

    app = current_app._get_current_object()
    remote_addr = request.remote_addr
    builder = EnvironBuilder(
        path="/api/v1" + path, method=tool.method, query_string=query,
        base_url=request.url_root, headers={"User-Agent": request.user_agent.string}, **data,
    )
    try:
        environ = builder.get_environ()
        environ["REMOTE_ADDR"] = remote_addr
        environ[MCP_INTERNAL_PRINCIPAL] = mcp_internal_auth(principal)
        # A new app context gives the internal request its own g and DB session.
        with app.app_context(), app.request_context(environ):
            response = app.full_dispatch_request()
            try:
                return _adapt_response(response, tool)
            finally:
                response.close()
    finally:
        builder.close()
