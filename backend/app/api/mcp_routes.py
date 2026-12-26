"""Native MCP Streamable HTTP transport and CyberStream management API."""

import json
import re
from urllib.parse import urlsplit

from flask import Blueprint, current_app, jsonify, make_response, request
from werkzeug.exceptions import RequestEntityTooLarge

from backend.app.api.docs_routes import _load_openapi_contract
from backend.app.extensions import db
from backend.app.models import McpAccess, User
from backend.app.security import get_current_user, is_user_management_enabled, mcp_loopback_host
from backend.app.services.audit import record_audit
from backend.app.services.mcp_scopes import ALL_SCOPES, PRIVATE_FAVORITES, effective_scopes
from backend.app.services.mcp_service import (
    MCP_PATH,
    PROTOCOL_VERSIONS,
    authenticate_transport,
    create_session,
    get_access,
    get_config,
    get_session,
    invalidate_token_sessions,
    issue_token,
    lock_access,
    revoke_token,
    scopes_available_to,
    token_scope_revision,
    update_token_scopes,
)
from backend.app.services.mcp_token_copy import TokenCopyKeyUnavailable, has_token_copy, recover_token_copy
from backend.app.services.mcp_tools import TOOLS, can_call, describe_tool, invoke_tool, tool_error
from backend.app.services.urls import api_url_for
from backend.app.services.vault import VaultAccessError, require_vault_unlocked
from backend.app.utils.response import api_error, api_response

mcp_bp = Blueprint("mcp", __name__, url_prefix="/api/v1")
SESSION_HEADER = "Mcp-Session-Id"
VERSION_HEADER = "MCP-Protocol-Version"


def _matches_configured_origin(key, origin):
    value = current_app.config.get(key) or []
    if isinstance(value, str):
        value = value.split(",")
    for item in value:
        if isinstance(item, str):
            if "*" not in item and item.strip().rstrip("/") == origin:
                return True
        elif isinstance(item, re.Pattern) and isinstance(item.pattern, str):
            if item.fullmatch(origin):
                return True
    return False


def allowed_origin(*, management=False):
    origin = request.headers.get("Origin")
    if origin is None:
        return True
    if not origin or origin == "null":
        return False
    if any(_matches_configured_origin(key, origin) for key in ("MCP_ALLOWED_ORIGINS", "CORS_ORIGINS")):
        return True
    public_url = current_app.config.get("BACKEND_PUBLIC_BASE_URL")
    if public_url:
        parsed = urlsplit(public_url)
        if origin == f"{parsed.scheme}://{parsed.netloc}":
            return True
    return (management or mcp_loopback_host()) and origin == request.host_url.rstrip("/")


def _trusted_management_origin():
    origin = request.headers.get("Origin")
    if not origin or not origin.startswith(("https://", "http://")):
        return False
    configured = current_app.config.get("CORS_ORIGINS") or []
    if isinstance(configured, str):
        configured = configured.split(",")
    if any(isinstance(item, str) and "*" not in item and item.strip().rstrip("/") == origin for item in configured):
        return True
    public_url = urlsplit(current_app.config.get("BACKEND_PUBLIC_BASE_URL") or "")
    return origin in {request.host_url.rstrip("/"), f"{public_url.scheme}://{public_url.netloc}"}


@mcp_bp.after_request
def protect_mcp_response(response):
    response.cache_control.no_store = True
    if request.endpoint == "mcp.copy_personal_token":
        response.cache_control.private = True
        response.headers["Pragma"] = "no-cache"
    origin = request.headers.get("Origin")
    if origin and request.path == MCP_PATH and allowed_origin():
        response.headers["Access-Control-Allow-Origin"] = origin
        response.headers["Access-Control-Expose-Headers"] = f"{SESSION_HEADER}, {VERSION_HEADER}"
        if request.method == "OPTIONS":
            response.headers["Access-Control-Allow-Methods"] = "POST, GET, DELETE, OPTIONS"
            response.headers["Access-Control-Allow-Headers"] = f"Authorization, Content-Type, {SESSION_HEADER}, {VERSION_HEADER}"
    return response


def _config_data(settings):
    return {
        "enabled": settings.enabled,
        "allow_user_self_service": settings.allow_user_self_service,
        "endpoint_url": api_url_for("mcp.transport"),
    }


def _iso(value):
    return value.isoformat(timespec="seconds") + "Z" if value else None


def _access_data(access, available, *, copy_allowed=False):
    token = None
    if access and access.token_hash:
        token = {
            "prefix": access.token_prefix,
            "masked": f"{access.token_prefix}…{access.token_suffix}",
            "created_at": _iso(access.token_created_at),
            "last_used_at": _iso(access.token_last_used_at),
            "vault_access_granted": access.vault_pin_version is not None,
            "scopes": list(effective_scopes(access, available)),
            "legacy": access.token_scopes is None,
            "can_copy": bool(copy_allowed and access.enabled and has_token_copy(access)),
        }
    return {"enabled": bool(access and access.enabled), "token": token}


def _personal_data(settings, access, user):
    available = scopes_available_to(user)
    state = _access_data(
        access, available,
        copy_allowed=user is not None and settings.enabled and settings.allow_user_self_service,
    )
    return {
        **state,
        "scope_version": 1,
        "token_copy_supported": user is not None,
        "token_scope_edit_supported": user is not None,
        "available_scopes": list(available),
        "global_enabled": settings.enabled,
        "allow_user_self_service": settings.allow_user_self_service,
        "effective_enabled": bool(settings.enabled and settings.allow_user_self_service and state["enabled"] and state["token"]),
        "endpoint_url": api_url_for("mcp.transport"),
        "mode": "account" if is_user_management_enabled() else "local",
    }


def _boolean_patch(fields):
    payload = request.get_json(silent=True)
    if not isinstance(payload, dict) or not payload or payload.keys() - fields:
        return None
    return payload if all(type(value) is bool for value in payload.values()) else None


def _self_service_error(settings):
    if not settings.enabled:
        return api_error(code=40380, msg="MCP is disabled", http_status=403)
    if not settings.allow_user_self_service:
        return api_error(code=40381, msg="Personal MCP self-service is disabled", http_status=403)
    return None


def _personal_audit(action, user, **details):
    record_audit(
        action, target_type="mcp_access", target_id=user.id if user else "local",
        target_username=user.username if user else None, details=details,
    )


def _token_data(token, endpoint_url):
    return {
        "bearer_token": token,
        "client_config": {"mcpServers": {"cyberstream": {
            "type": "http",
            "url": endpoint_url,
            "headers": {"Authorization": f"Bearer {token}"},
        }}},
    }


@mcp_bp.route("/mcp/me", methods=["GET", "PATCH"])
def personal_settings():
    settings = get_config()
    user = get_current_user()
    if request.method in {"GET", "HEAD"}:
        return api_response(data=_personal_data(settings, get_access(user), user))

    payload = _boolean_patch({"enabled"})
    if payload is None:
        return api_error(code=40080, msg="Expected an enabled boolean")
    if payload["enabled"]:
        policy_error = _self_service_error(settings)
        if policy_error:
            return policy_error
    access = lock_access(user, create=True)
    access.enabled = payload["enabled"]
    if not access.enabled:
        invalidate_token_sessions(access)
    _personal_audit("mcp.personal.update", user, enabled=access.enabled)
    db.session.commit()
    return api_response(data=_personal_data(settings, access, user))


@mcp_bp.route("/mcp/me/token", methods=["POST", "DELETE"])
def personal_token():
    settings = get_config()
    user = get_current_user()
    if request.method == "DELETE":
        access = lock_access(user)
        revoke_token(access)
        _personal_audit("mcp.token.revoke", user)
        db.session.commit()
        return api_response(data=_personal_data(settings, access, user))

    policy_error = _self_service_error(settings)
    if policy_error:
        return policy_error
    payload = request.get_json(silent=True) if request.get_data(cache=True) else {}
    if (
        not isinstance(payload, dict) or payload.keys() - {"scopes", "allow_vault"}
        or type(payload.get("allow_vault", False)) is not bool
    ):
        return api_error(code=40080, msg="Expected an optional scopes array or allow_vault boolean")
    available = scopes_available_to(user)
    explicit_scopes = "scopes" in payload
    if explicit_scopes:
        scopes = payload["scopes"]
        if (
            not isinstance(scopes, list) or len(scopes) > len(ALL_SCOPES)
            or any(not isinstance(scope, str) or scope not in ALL_SCOPES for scope in scopes)
            or len(set(scopes)) != len(scopes)
        ):
            return api_error(code=40080, msg="Expected an array of distinct known MCP scopes")
        if any(scope not in available for scope in scopes):
            return api_error(code=40310, msg="Requested MCP scopes are not available for this account", http_status=403)
        allow_vault = PRIVATE_FAVORITES in scopes
        if "allow_vault" in payload and payload["allow_vault"] != allow_vault:
            return api_error(code=40080, msg="allow_vault must agree with the private_favorites scope")
    else:
        access = lock_access(user)
        if access is None or not access.enabled:
            return api_error(code=40980, msg="Enable personal MCP before issuing a token", http_status=409)
        scopes = None
        allow_vault = payload.get("allow_vault", False)
        if access.token_scopes is not None:
            scopes = list(effective_scopes(access, available))
            has_favorites = PRIVATE_FAVORITES in scopes
            if allow_vault and not has_favorites:
                return api_error(code=40310, msg="Select private_favorites explicitly to grant vault access", http_status=403)
            allow_vault = payload.get("allow_vault", has_favorites)
            if has_favorites and not allow_vault:
                scopes.remove(PRIVATE_FAVORITES)
    vault_pin_version = None
    if allow_vault:
        try:
            vault_pin_version = require_vault_unlocked().pin_changed_at
        except VaultAccessError as exc:
            return api_error(code=exc.code, msg=exc.msg, http_status=exc.http_status)
    if explicit_scopes:
        access = lock_access(user, create=True)
    action = "mcp.token.rotate" if access.token_hash else "mcp.token.issue"
    try:
        token = issue_token(access, vault_pin_version, scopes)
    except TokenCopyKeyUnavailable:
        db.session.rollback()
        return api_error(code=50380, msg="MCP key storage is unavailable", http_status=503)
    access.enabled = True
    _personal_audit(
        action, user, vault_access_granted=vault_pin_version is not None,
        scopes=list(effective_scopes(access, available)), legacy=scopes is None,
    )
    db.session.commit()
    data = _personal_data(settings, access, user)
    return api_response(data={
        **data,
        **_token_data(token, data["endpoint_url"]),
    }, http_status=201, code=201)


@mcp_bp.post("/mcp/me/token/copy")
def copy_personal_token():
    if not _trusted_management_origin() or request.headers.get("X-Cyber-MCP-Copy") != "1":
        return api_error(code=40385, msg="Explicit MCP copy request from a trusted origin required", http_status=403)
    if request.args or not request.is_json or request.get_json(silent=True) != {}:
        return api_error(code=40080, msg="Expected an empty JSON object and no query parameters")
    policy_error = _self_service_error(get_config())
    if policy_error:
        return policy_error
    user = get_current_user()
    access = get_access(user)
    if access is None or not access.token_hash:
        return api_error(code=40481, msg="Personal MCP key not found", http_status=404)
    if not access.enabled:
        return api_error(code=40981, msg="Personal MCP is disabled", http_status=409)
    token = recover_token_copy(access)
    if token is None:
        return api_error(
            code=40982, msg="This MCP key cannot be copied. Generate a new key to enable copying.",
            http_status=409,
        )
    _personal_audit("mcp.token.copy", user)
    db.session.commit()
    return api_response(data=_token_data(token, api_url_for("mcp.transport")))


@mcp_bp.route("/mcp/me/token/scopes", methods=["GET", "PATCH"])
def personal_token_scopes():
    editing = request.method == "PATCH"
    if (
        ((editing or "Origin" in request.headers) and not _trusted_management_origin())
        or (editing and request.headers.get("X-Cyber-MCP-Scopes") != "1")
    ):
        return api_error(code=40385, msg="Trusted origin and explicit MCP permissions request required", http_status=403)
    if request.args:
        return api_error(code=40080, msg="No query parameters are accepted")

    user = get_current_user()
    if editing:
        payload = request.get_json(silent=True)
        if not isinstance(payload, dict) or payload.keys() != {"scopes", "revision"}:
            return api_error(code=40080, msg="Expected scopes and revision")
        scopes, revision = payload["scopes"], payload["revision"]
        if (
            not isinstance(scopes, list) or len(scopes) > len(ALL_SCOPES)
            or any(not isinstance(scope, str) or scope not in ALL_SCOPES for scope in scopes)
            or len(set(scopes)) != len(scopes)
            or not isinstance(revision, str) or not re.fullmatch(r"[0-9a-f]{64}", revision)
        ):
            return api_error(code=40080, msg="Expected distinct known scopes and a valid revision")

        session_version = user.session_version
        access = lock_access(user)
        settings = get_config(lock=True)
        user = db.session.get(User, user.id, with_for_update=True, populate_existing=True)
        if user is None or not user.is_enabled or user.session_version != session_version:
            return api_error(code=40100, msg="Personal account session required", http_status=401)
    else:
        settings, access = get_config(), get_access(user)

    policy_error = _self_service_error(settings)
    if policy_error:
        return policy_error
    if access is None or not access.token_hash:
        return api_error(code=40481, msg="Personal MCP key not found", http_status=404)
    available = scopes_available_to(user)
    current = effective_scopes(access, available)
    current_revision = token_scope_revision(access, available)

    if editing:
        if any(scope not in available for scope in scopes):
            return api_error(code=40310, msg="Requested MCP scopes are not available for this account", http_status=403)
        if revision != current_revision:
            return api_error(code=40983, msg="MCP permissions changed. Reload before saving.", http_status=409)

        vault_pin_version = None
        if PRIVATE_FAVORITES in scopes:
            vault_pin_version = access.vault_pin_version
            if PRIVATE_FAVORITES not in current:
                try:
                    vault_pin_version = require_vault_unlocked().pin_changed_at
                except VaultAccessError as exc:
                    return api_error(code=exc.code, msg=exc.msg, http_status=exc.http_status)

        if set(scopes) != set(current):
            update_token_scopes(access, scopes, available, vault_pin_version)
            current = effective_scopes(access, available)
            current_revision = token_scope_revision(access, available)
            _personal_audit("mcp.token.scopes.update", user, scopes=list(current))
    data = {
        "scopes": list(current),
        "available_scopes": list(available),
        "revision": current_revision,
        "personal_status": _personal_data(settings, access, user),
    }
    if editing:
        db.session.commit()
    return api_response(data=data)


@mcp_bp.route("/admin/mcp/config", methods=["GET", "PATCH"])
def admin_config():
    settings = get_config()
    if request.method == "PATCH":
        payload = _boolean_patch({"enabled", "allow_user_self_service"})
        if payload is None:
            return api_error(code=40080, msg="Expected enabled and/or allow_user_self_service booleans")
        for key, value in payload.items():
            setattr(settings, key, value)
        record_audit("mcp.config.update", target_type="mcp_config", target_id=1, details=payload)
        db.session.commit()
    return api_response(data=_config_data(settings))


def _user_access_entry(user, access):
    return {
        "user_id": user.id if user else None,
        "username": user.username if user else None,
        "display_name": user.display_name if user else None,
        "role": user.role if user else User.ROLE_ADMIN,
        "account_enabled": user.is_enabled if user else True,
        "mode": "account" if user else "local",
        **_access_data(access, scopes_available_to(user)),
    }


@mcp_bp.route("/admin/mcp/users", methods=["GET"])
def admin_users():
    if not is_user_management_enabled():
        return api_response(data={"items": [_user_access_entry(None, get_access(None))]})
    rows = (
        db.session.query(User, McpAccess)
        .outerjoin(McpAccess, McpAccess.user_id == User.id)
        .order_by(User.id.asc())
    )
    return api_response(data={"items": [_user_access_entry(user, access) for user, access in rows]})


@mcp_bp.route("/admin/mcp/users/<int:user_id>/token", methods=["DELETE"])
def admin_revoke(user_id):
    if not is_user_management_enabled() or not 0 < user_id < 2**63:
        return api_error(code=40480, msg="Account not found", http_status=404)
    user = db.session.get(User, user_id)
    if user is None:
        return api_error(code=40480, msg="Account not found", http_status=404)
    access = lock_access(user)
    revoke_token(access)
    _personal_audit("mcp.admin.token.revoke", user)
    db.session.commit()
    return api_response(data=_user_access_entry(user, access))


def _rpc_result(rpc_id, result):
    return jsonify(jsonrpc="2.0", id=rpc_id, result=result)


def _rpc_error(code, message, *, rpc_id=None, status=200):
    return jsonify(jsonrpc="2.0", id=rpc_id, error={"code": code, "message": message}), status


def _transport_error(code, message, status):
    response = make_response(_rpc_error(code, message, status=status))
    if status == 401:
        response.headers["WWW-Authenticate"] = 'Bearer realm="CyberStream MCP"'
    if status == 405:
        response.headers["Allow"] = "POST, DELETE, OPTIONS"
    return response


def _reject_nonfinite(_value):
    raise ValueError("Non-finite JSON number")


def _read_rpc_message():
    limits = [current_app.config["MCP_MAX_REQUEST_BYTES"]]
    if request.max_content_length is not None:
        limits.append(request.max_content_length)
    request.max_content_length = min(limits)
    return json.loads(request.get_data().decode("utf-8"), parse_constant=_reject_nonfinite)


def _is_migration_preview(message):
    if not isinstance(message, dict) or message.get("method") != "tools/call":
        return False
    params = message.get("params")
    if not isinstance(params, dict):
        return False
    name = params.get("name")
    if name not in ("resources_path_migrate", "resources_path_prefix_migrate"):
        return False
    arguments = params.get("arguments")
    body = arguments.get("body") if isinstance(arguments, dict) else None
    return isinstance(body, dict) and body.get("dry_run", name == "resources_path_prefix_migrate") is True


def _list_tools(principal):
    spec = _load_openapi_contract() or {}
    return {"tools": [describe_tool(tool, spec, principal) for tool in TOOLS.values() if can_call(tool, principal)]}


def _call_tool(params, principal, rpc_id):
    name = params.get("name")
    arguments = params.get("arguments", {})
    if not isinstance(name, str) or not isinstance(arguments, dict):
        return _rpc_error(-32602, "Expected a tool name and an arguments object", rpc_id=rpc_id)
    tool = TOOLS.get(name)
    if tool is None:
        return _rpc_error(-32602, "Unknown tool", rpc_id=rpc_id)
    try:
        payload = invoke_tool(tool, arguments, principal)
    except Exception:
        # Avoid logging untrusted tool arguments or provider errors that may carry credentials.
        current_app.logger.error("MCP tool failed (%s)", tool.name)
        payload = tool_error("Tool execution failed", status=500)
    return _rpc_result(rpc_id, payload)


@mcp_bp.route("/mcp", methods=["GET", "POST", "DELETE", "OPTIONS"])
def transport():
    if not allowed_origin():
        return _transport_error(-32003, "Origin is not allowed for MCP", 403)
    if request.method == "OPTIONS":
        return "", 204

    settings = get_config()
    if not settings.enabled:
        return _transport_error(-32003, "MCP is disabled", 403)
    authorization = request.headers.get("Authorization", "")
    token = authorization[7:].strip() if authorization.lower().startswith("bearer ") else ""
    message = None
    parse_error = None
    if token and request.method == "POST" and request.is_json:
        try:
            message = _read_rpc_message()
        except (RequestEntityTooLarge, ValueError, RecursionError) as error:
            parse_error = error
    auth = authenticate_transport(token, settings, record_usage=not _is_migration_preview(message))
    if auth is None:
        return _transport_error(-32001, "Valid MCP Bearer authentication required", 401)
    principal, fingerprint = auth

    session_id = request.headers.get(SESSION_HEADER)
    mcp_session = get_session(session_id, fingerprint)
    if session_id is not None and mcp_session is None:
        return _transport_error(-32004, "MCP session not found or expired", 404)
    version_header = request.headers.get(VERSION_HEADER)
    if version_header is not None and (
        version_header not in PROTOCOL_VERSIONS or (mcp_session and version_header != mcp_session.protocol_version)
    ):
        return _transport_error(-32600, "Unsupported MCP protocol version for this session", 400)

    if request.method in {"GET", "HEAD"}:
        return _transport_error(-32005, "This endpoint returns JSON over POST", 405)
    if request.method == "DELETE":
        if mcp_session is None:
            return _transport_error(-32600, "Mcp-Session-Id is required", 400)
        db.session.delete(mcp_session)
        db.session.commit()
        return "", 204

    if not request.is_json:
        return _transport_error(-32600, "Content-Type must be application/json", 415)
    if request.headers.get("Accept") and request.accept_mimetypes.quality("application/json") <= 0:
        return _transport_error(-32600, "Accept must allow application/json", 406)
    if isinstance(parse_error, RequestEntityTooLarge):
        return _transport_error(-32600, "MCP request exceeds the configured size limit", 413)
    if parse_error is not None:
        return _rpc_error(-32700, "Parse error", status=400)
    if not isinstance(message, dict) or message.get("jsonrpc") != "2.0":
        return _rpc_error(-32600, "Invalid JSON-RPC message", status=400)
    rpc_id = message.get("id")
    has_id = "id" in message
    if has_id and type(rpc_id) not in {int, str}:
        return _rpc_error(-32600, "Invalid JSON-RPC ID", status=400)
    method = message.get("method")
    params = message.get("params", {})
    if method == "initialize" and has_id:
        if session_id is not None or not isinstance(params, dict) or not isinstance(params.get("protocolVersion"), str):
            return _rpc_error(-32602, "Initialize requires protocolVersion and a new session", rpc_id=rpc_id)
        requested_version = params["protocolVersion"]
        version = requested_version if requested_version in PROTOCOL_VERSIONS else PROTOCOL_VERSIONS[0]
        response = _rpc_result(rpc_id, {
            "protocolVersion": version,
            "capabilities": {"tools": {}, "resources": {}, "prompts": {}},
            "serverInfo": {"name": "CyberStream", "version": str(current_app.config.get("APP_VERSION", "unknown"))},
        })
        response.headers[SESSION_HEADER] = create_session(fingerprint, version)
        return response

    if mcp_session is None:
        return _transport_error(-32600, "Initialize first and send Mcp-Session-Id", 400)
    if method is None and has_id and (("result" in message) != ("error" in message)):
        return "", 202
    if not isinstance(method, str):
        return _rpc_error(-32600, "Invalid JSON-RPC method", rpc_id=rpc_id, status=400)
    if not has_id:
        if method.startswith("notifications/") and isinstance(params, dict):
            return "", 202
        return _rpc_error(-32600, "Invalid JSON-RPC notification", status=400)
    if not isinstance(params, dict):
        return _rpc_error(-32602, "params must be an object", rpc_id=rpc_id)
    if method == "ping":
        return _rpc_result(rpc_id, {})
    if method == "tools/list":
        return _rpc_result(rpc_id, _list_tools(principal))
    if method == "tools/call":
        return _call_tool(params, principal, rpc_id)
    if method == "resources/list":
        return _rpc_result(rpc_id, {"resources": []})
    if method == "resources/templates/list":
        return _rpc_result(rpc_id, {"resourceTemplates": []})
    if method == "prompts/list":
        return _rpc_result(rpc_id, {"prompts": []})
    return _rpc_error(-32601, "Method not found", rpc_id=rpc_id)
