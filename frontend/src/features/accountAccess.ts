import type { AuthStatus } from '../api/auth';
import type { Library, StorageProviderType, StorageSource } from '../types';

/**
 * 托管云盘白名单：普通用户仅允许通过安全托管云盘协议接入个人网盘，
 * 禁止暴露服务器本地路径（local）或任意内网/自架协议（smb/webdav/ftp/alist/openlist）。
 */
export const MANAGED_CLOUD_PROVIDER_TYPES = new Set<string>([
  'aliyundrive',
  'baidunetdisk',
  'tianyicloud',
  'quarktv',
  'uctv',
  '115cloud',
  'guangyapan',
  '123pan',
]);

export type ProfileTabId =
  | 'APPEARANCE'
  | 'IDENTITY'
  | 'ACCOUNT'
  | 'PASSWORD'
  | 'MCP'
  | 'VAULT'
  | 'MEDALS'
  | 'LIBRARIES'
  | 'RESOURCES'
  | 'REVIEW'
  | 'SYSTEM'
  | 'ABOUT';

export function isUserManagementActive(authStatus?: AuthStatus | null): boolean {
  return Boolean(authStatus?.user_management_enabled);
}

/**
 * 是否拥有管理员权限。
 * - 用户管理未启用（本地/旧模式）：视为管理员，保持完全向后兼容。
 * - 用户管理已启用：仅当已认证且角色/权限为 admin 时为 true。
 */
export function isAdminAccount(authStatus?: AuthStatus | null): boolean {
  if (!authStatus?.user_management_enabled) return true;
  if (!authStatus.authenticated) return false;
  return Boolean(
    authStatus.role === 'admin' ||
      authStatus.permissions?.admin ||
      authStatus.user?.role === 'admin',
  );
}

export function isNormalUserAccount(authStatus?: AuthStatus | null): boolean {
  return Boolean(
    authStatus?.user_management_enabled &&
      authStatus.authenticated &&
      !isAdminAccount(authStatus),
  );
}

export function getCurrentUserId(authStatus?: AuthStatus | null): number | null {
  const id = authStatus?.user?.id;
  return typeof id === 'number' && Number.isFinite(id) ? id : null;
}

export function shouldShowBaseProtocols(authStatus?: AuthStatus | null): boolean {
  return isAdminAccount(authStatus);
}

export function filterProviderTypesForAccount(
  providerTypes: StorageProviderType[],
  authStatus?: AuthStatus | null,
): StorageProviderType[] {
  if (isAdminAccount(authStatus)) return providerTypes;
  return providerTypes.filter((p) => MANAGED_CLOUD_PROVIDER_TYPES.has(String(p.type || '').toLowerCase()));
}

/**
 * 扫描前 TMDB 配置预检仅对管理员执行。
 * 普通用户无权访问 /v1/system/tmdb-config（会 403），不能据此拦截普通用户的个人库扫描。
 */
export function shouldRunAdminTmdbPrecheck(authStatus?: AuthStatus | null): boolean {
  return isAdminAccount(authStatus);
}

export function canUseCatalogAdminActions(authStatus?: AuthStatus | null): boolean {
  return isAdminAccount(authStatus);
}

export function isOwnedLibrary(lib?: Library | null, authStatus?: AuthStatus | null): boolean {
  if (!lib) return false;
  if (isAdminAccount(authStatus)) return true;
  if (typeof lib.is_owner === 'boolean') return lib.is_owner;
  const uid = getCurrentUserId(authStatus);
  if (uid !== null && lib.owner_user_id !== undefined) {
    return lib.owner_user_id !== null && Number(lib.owner_user_id) === uid;
  }
  if (typeof lib.can_manage === 'boolean') return lib.can_manage;
  return false;
}

export function isSharedWithMeLibrary(lib?: Library | null, authStatus?: AuthStatus | null): boolean {
  if (!lib || !isNormalUserAccount(authStatus)) return false;
  if (lib.is_shared === true) return true;
  const uid = getCurrentUserId(authStatus);
  if (lib.owner_user_id !== undefined) {
    return lib.owner_user_id === null || Number(lib.owner_user_id) !== uid;
  }
  return lib.is_owner === false;
}

export function canManageLibrary(lib?: Library | null, authStatus?: AuthStatus | null): boolean {
  if (!lib) return false;
  if (isAdminAccount(authStatus)) return true;
  return isOwnedLibrary(lib, authStatus);
}

export function canShareLibrary(lib?: Library | null, authStatus?: AuthStatus | null): boolean {
  if (!lib || !authStatus?.user_management_enabled || !authStatus.authenticated) return false;
  return isAdminAccount(authStatus) || isOwnedLibrary(lib, authStatus);
}

export function filterManageableLibraries(
  libraries: Library[],
  authStatus?: AuthStatus | null,
): Library[] {
  if (isAdminAccount(authStatus)) return libraries;
  return libraries.filter((lib) => canManageLibrary(lib, authStatus));
}

export function canManageStorageSource(
  source?: StorageSource | null,
  authStatus?: AuthStatus | null,
): boolean {
  if (!source) return false;
  if (isAdminAccount(authStatus)) return true;
  if (typeof source.can_manage === 'boolean') return source.can_manage;
  if (typeof source.is_owner === 'boolean') return source.is_owner;
  const uid = getCurrentUserId(authStatus);
  if (uid !== null && source.owner_user_id !== undefined) {
    return source.owner_user_id !== null && Number(source.owner_user_id) === uid;
  }
  return true;
}

export function getVisibleProfileTabs(
  authStatus?: AuthStatus | null,
  platformKind: 'web' | 'pc' = 'web',
): ProfileTabId[] {
  const isAdmin = isAdminAccount(authStatus);
  const canChangePassword =
    platformKind === 'pc' &&
    Boolean(authStatus?.user_management_enabled && authStatus.authenticated && authStatus.user != null);

  const tabs: ProfileTabId[] = [
    'APPEARANCE',
    'IDENTITY',
    'ACCOUNT',
  ];
  if (canChangePassword) {
    tabs.push('PASSWORD');
  }
  tabs.push('MCP', 'VAULT', 'MEDALS', 'LIBRARIES', 'RESOURCES');
  if (isAdmin) {
    tabs.push('REVIEW');
  }
  // Web 端普通用户不需要系统配置页（后端地址固定、代理仅 PC 可用、TMDB 限管理员）；
  // PC 端普通用户保留系统配置页以配置本机后端地址与客户端代理，但隐藏管理员 TMDB 配置卡。
  if (isAdmin || platformKind === 'pc') {
    tabs.push('SYSTEM');
  }
  tabs.push('ABOUT');
  return tabs;
}

export function resolveProfileTab(
  requestedTab: string,
  authStatus?: AuthStatus | null,
  platformKind: 'web' | 'pc' = 'web',
): ProfileTabId {
  const visible = getVisibleProfileTabs(authStatus, platformKind);
  if (visible.includes(requestedTab as ProfileTabId)) {
    return requestedTab as ProfileTabId;
  }
  return 'IDENTITY';
}

/**
 * 为本地持久化偏好生成按账号隔离的 storage key。
 * - 本地/匿名模式（'local' 或 null）保持原 key，兼容既有部署与旧数据。
 * - 已登录账号模式使用 `${baseKey}::${authScopeKey}`，确保不同账号在同机互不串用偏好。
 */
export function getScopedStorageKey(baseKey: string, authScopeKey?: string | null): string {
  if (!authScopeKey || authScopeKey === 'local') {
    return baseKey;
  }
  return `${baseKey}::${authScopeKey}`;
}

export function buildLibrarySlug(name: string, authStatus?: AuthStatus | null): string {
  const cleaned = name
    .trim()
    .toLowerCase()
    .replace(/\s+/g, '-')
    .replace(/[^\p{L}\p{N}_-]+/gu, '-')
    .replace(/-+/g, '-')
    .replace(/^-|-$/g, '');
  const base = cleaned || `lib-${Date.now().toString(36)}`;
  const uid = getCurrentUserId(authStatus);
  if (isNormalUserAccount(authStatus) && uid !== null) {
    return `u${uid}-${base}`;
  }
  return base;
}
