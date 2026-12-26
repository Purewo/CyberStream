"""Scopes for personal MCP credentials."""

from flask import g, has_request_context

CATALOG_READ = "catalog_read"
HISTORY_SYNC = "history_sync"
SUBTITLE_ACCESS = "subtitle_access"
PRIVATE_FAVORITES = "private_favorites"
LIBRARY_MANAGE = "library_manage"
USER_MANAGE = "user_manage"
RESOURCE_CLEANUP = "resource_cleanup"
RESOURCE_PATH_MIGRATE = "resource_path_migrate"

PERSONAL_SCOPES = (CATALOG_READ, HISTORY_SYNC, SUBTITLE_ACCESS, PRIVATE_FAVORITES)
ADMIN_SCOPES = frozenset({LIBRARY_MANAGE, USER_MANAGE})
ALL_SCOPES = ADMIN_SCOPES.union(PERSONAL_SCOPES, {RESOURCE_CLEANUP, RESOURCE_PATH_MIGRATE})


def available_scopes(*, admin, account_mode):
    return (
        PERSONAL_SCOPES
        + ((RESOURCE_CLEANUP,) if account_mode else ())
        + (RESOURCE_PATH_MIGRATE,)
        + ((LIBRARY_MANAGE,) if admin else ())
        + ((USER_MANAGE,) if admin and account_mode else ())
    )


def resource_delete_scope(principal):
    if principal.role == "admin" and (
        principal.auth_via == "api_token" or LIBRARY_MANAGE in (principal.scopes or ())
    ):
        return LIBRARY_MANAGE
    if principal.user_id is not None and RESOURCE_CLEANUP in (principal.scopes or ()):
        return RESOURCE_CLEANUP
    return None


def effective_scopes(access, available):
    stored = access.token_scopes
    if stored is None:
        stored = PERSONAL_SCOPES
    if not isinstance(stored, (list, tuple)):
        return ()
    return tuple(
        scope for scope in available
        if scope in stored and (scope != PRIVATE_FAVORITES or access.vault_pin_version is not None)
    )


def request_allows_scope(scope):
    """Apply scope checks to data embedded in ordinary REST results."""
    scopes = getattr(g, "mcp_token_scopes", None) if has_request_context() else None
    return scopes is None or scope in scopes
