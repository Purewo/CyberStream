"""Persistence and authentication for CyberStream's MCP endpoint."""

import hashlib
import json
import re
import secrets
from dataclasses import dataclass
from datetime import datetime, timedelta, timezone

from flask import current_app, g
from sqlalchemy import delete, update
from sqlalchemy.dialects.sqlite import insert as sqlite_insert
from sqlalchemy.exc import IntegrityError

from backend.app.extensions import db
from backend.app.models import McpAccess, McpConfig, McpSession, User
from backend.app.security import (
    authenticate_mcp_admin_token,
    is_user_management_enabled,
)
from backend.app.services.mcp_scopes import PRIVATE_FAVORITES, available_scopes, effective_scopes
from backend.app.services.mcp_token_copy import seal_token_copy

MCP_PATH = "/api/v1/mcp"
TOKEN_PREFIX = "csmcp_"
_TOKEN_RE = re.compile(r"csmcp_[A-Za-z0-9_-]{43}", re.ASCII)
_SESSION_RE = re.compile(r"[A-Za-z0-9_-]{43}", re.ASCII)
SESSION_TTL = timedelta(days=1)
PROTOCOL_VERSIONS = ("2025-11-25", "2025-06-18", "2025-03-26")


@dataclass(frozen=True)
class McpPrincipal:
    user_id: int | None
    role: str
    auth_via: str
    vault_pin_version: datetime | None = None
    target_user_id: int | None = None
    scopes: frozenset[str] | None = None
    tool_scope: str | None = None
    credential_hash: str | None = None


def now_utc():
    # SQLite DateTime columns store UTC without a timezone offset.
    return datetime.now(timezone.utc).replace(tzinfo=None)


def _digest(value):
    return hashlib.sha256(value.encode("utf-8")).hexdigest()


def _insert_if_absent(model, key, **values):
    if db.engine.dialect.name == "sqlite":
        db.session.execute(sqlite_insert(model).values(**values).on_conflict_do_nothing())
        return
    try:
        with db.session.begin_nested():
            db.session.add(model(**values))
            db.session.flush()
    except IntegrityError:
        if db.session.get(model, key) is None:
            raise


def initialize_mcp_config():
    if db.session.get(McpConfig, 1) is None:
        _insert_if_absent(McpConfig, 1, id=1, enabled=bool(current_app.config["MCP_ENABLED"]))
        db.session.commit()


def get_config(*, lock=False):
    return db.session.get(McpConfig, 1, with_for_update=lock, populate_existing=lock)


def _access_key(user):
    return f"user:{user.id}" if user else "local"


def get_access(user):
    return db.session.get(McpAccess, _access_key(user))


def lock_access(user, *, create=False):
    """Serialize key and session changes against the latest personal access row."""
    key = _access_key(user)
    values = {"scope_key": key, "user_id": user.id if user else None, "enabled": False}
    if db.engine.dialect.name == "sqlite":
        # SQLite obtains its writer lock on a write, not SELECT FOR UPDATE.
        if create:
            _insert_if_absent(McpAccess, key, **values)
        else:
            db.session.execute(
                update(McpAccess).where(McpAccess.scope_key == key).values(enabled=McpAccess.enabled)
            )
        return db.session.get(McpAccess, key, populate_existing=True)
    access = db.session.get(McpAccess, key, with_for_update=True, populate_existing=True)
    if access is None and create:
        _insert_if_absent(McpAccess, key, **values)
        access = db.session.get(McpAccess, key, with_for_update=True, populate_existing=True)
    return access


def scopes_available_to(user):
    return available_scopes(admin=user is None or user.is_admin(), account_mode=is_user_management_enabled())


def token_scope_revision(access, available):
    return _digest(json.dumps([
        access.token_hash, access.token_scope_revision, access.token_scopes, access.enabled, available,
    ]))


def update_token_scopes(access, scopes, available, vault_pin_version):
    # Keep scopes outside the editor's current role and scopes from newer versions.
    stored = access.token_scopes
    if stored is None:
        stored = effective_scopes(access, available)
    if not isinstance(stored, (list, tuple)):
        stored = ()
    updated = [scope for scope in stored if scope not in available or scope in scopes]
    updated.extend(scope for scope in scopes if scope not in updated)
    access.token_scopes = updated
    access.vault_pin_version = vault_pin_version
    access.token_scope_revision = secrets.token_hex(16)


def issue_token(access, vault_pin_version=None, scopes=None):
    token = TOKEN_PREFIX + secrets.token_urlsafe(32)
    fingerprint = _digest(token)
    ciphertext = seal_token_copy(access, fingerprint, token) if access.user_id is not None else None
    revoke_token(access)
    access.token_hash = fingerprint
    access.token_ciphertext = ciphertext
    access.token_prefix = token[:12]
    access.token_suffix = token[-4:]
    access.token_created_at = now_utc()
    access.vault_pin_version = vault_pin_version
    access.token_scopes = scopes
    return token


def invalidate_token_sessions(access):
    if access is not None and access.token_hash is not None:
        db.session.execute(delete(McpSession).where(McpSession.credential_hash == access.token_hash))


def revoke_token(access):
    if access is None or access.token_hash is None:
        return
    invalidate_token_sessions(access)
    access.token_hash = None
    access.token_ciphertext = None
    access.token_prefix = None
    access.token_suffix = None
    access.token_created_at = None
    access.token_last_used_at = None
    access.vault_pin_version = None
    access.token_scopes = None
    access.token_scope_revision = None


def authenticate_transport(token, settings, *, record_usage=True):
    """Authenticate the Bearer credential on every request, independent of its session ID."""
    if not token:
        return None
    if not token.startswith(TOKEN_PREFIX):
        if authenticate_mcp_admin_token(token):
            return McpPrincipal(None, User.ROLE_ADMIN, "api_token"), _digest(token)
        return None

    if not settings.allow_user_self_service or not _TOKEN_RE.fullmatch(token):
        return None
    fingerprint = _digest(token)
    access = McpAccess.query.filter_by(token_hash=fingerprint, enabled=True).first()
    if access is None:
        return None
    user = db.session.get(User, access.user_id) if access.user_id is not None else None
    if is_user_management_enabled():
        if user is None or not user.is_enabled or access.scope_key != f"user:{user.id}":
            return None
    elif access.user_id is not None or access.scope_key != "local":
        return None

    scopes = frozenset(effective_scopes(access, scopes_available_to(user)))
    principal = McpPrincipal(
        user.id if user else None, user.role if user else User.ROLE_ADMIN, "mcp_token",
        vault_pin_version=access.vault_pin_version if PRIVATE_FAVORITES in scopes else None,
        scopes=scopes, credential_hash=fingerprint,
    )
    g.current_user = user
    g.auth_role = principal.role
    g.auth_via = principal.auth_via
    if not record_usage:
        return principal, fingerprint
    changed = db.session.execute(
        update(McpAccess)
        .where(McpAccess.scope_key == access.scope_key, McpAccess.token_hash == fingerprint, McpAccess.enabled.is_(True))
        .values(token_last_used_at=now_utc())
    )
    db.session.commit()
    return (principal, fingerprint) if changed.rowcount == 1 else None


def create_session(fingerprint, version):
    now = now_utc()
    db.session.execute(delete(McpSession).where(McpSession.expires_at <= now))
    session_id = secrets.token_urlsafe(32)
    db.session.add(McpSession(
        session_hash=_digest(session_id),
        credential_hash=fingerprint,
        protocol_version=version,
        expires_at=now + SESSION_TTL,
    ))
    db.session.commit()
    return session_id


def get_session(session_id, fingerprint):
    if not session_id or not _SESSION_RE.fullmatch(session_id):
        return None
    entry = db.session.get(McpSession, _digest(session_id))
    if entry is None or entry.credential_hash != fingerprint or entry.expires_at <= now_utc():
        return None
    return entry
