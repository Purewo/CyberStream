import type { McpPersonalStatus, McpScopeKey, McpScopeValue, McpTokenMeta } from '../api/mcp';

export type McpScopeSectionId = 'personal' | 'vault' | 'admin';

export interface McpScopeDefinition {
  key: McpScopeKey;
  label: string;
  description: string;
  section: McpScopeSectionId;
  defaultChecked: boolean;
  adminOnly: boolean;
  requiresVaultUnlock: boolean;
  sensitiveTag?: string;
  toolNames?: readonly string[];
}

export const MCP_SCOPE_DEFINITIONS: readonly McpScopeDefinition[] = [
  {
    key: 'catalog_read',
    label: '浏览片库与影片详情',
    description: '检索获授权片库、查看剧集与播放信息',
    section: 'personal',
    defaultChecked: true,
    adminOnly: false,
    requiresVaultUnlock: false,
  },
  {
    key: 'history_sync',
    label: '同步观看记录',
    description: '读取和更新本人的历史与播放进度',
    section: 'personal',
    defaultChecked: true,
    adminOnly: false,
    requiresVaultUnlock: false,
  },
  {
    key: 'subtitle_access',
    label: '字幕搜索与偏好',
    description: '搜索在线字幕并调整本人的字幕设置',
    section: 'personal',
    defaultChecked: false,
    adminOnly: false,
    requiresVaultUnlock: false,
  },
  {
    key: 'resource_cleanup',
    label: '清理个人资源索引',
    description: '仅对自己隐藏所选资源，保留原文件。管理员同时勾选管理片库时会删除全站索引。',
    section: 'personal',
    defaultChecked: false,
    adminOnly: false,
    requiresVaultUnlock: false,
    toolNames: ['resources_delete'],
  },
  {
    key: 'resource_path_migrate',
    label: '资源路径迁移',
    description: '允许调用单条与批量前缀路径迁移工具调整资源位置，逐资源校验存储源与目录管理权（默认不授予）。',
    section: 'personal',
    defaultChecked: false,
    adminOnly: false,
    requiresVaultUnlock: false,
    toolNames: ['resources_path_migrate', 'resources_path_prefix_migrate'],
  },
  {
    key: 'private_favorites',
    label: '访问我的私密收藏',
    description: '需先解锁数据保险库后才可勾选',
    section: 'vault',
    defaultChecked: false,
    adminOnly: false,
    requiresVaultUnlock: true,
  },
  {
    key: 'library_manage',
    label: '管理片库',
    description: '可删除全站资源索引、调整专辑影片、编辑元数据、重刮削、管理专辑扫描与共享字幕',
    section: 'admin',
    defaultChecked: false,
    adminOnly: true,
    requiresVaultUnlock: false,
    sensitiveTag: '仅管理员',
  },
  {
    key: 'user_manage',
    label: '管理其他用户数据',
    description: '查看与维护其他账号的片库可见性及跨账号状态',
    section: 'admin',
    defaultChecked: false,
    adminOnly: true,
    requiresVaultUnlock: false,
    sensitiveTag: '敏感',
  },
] as const;

const SCOPE_DEF_MAP = new Map<string, McpScopeDefinition>(
  MCP_SCOPE_DEFINITIONS.map((def) => [def.key, def]),
);

const SCOPE_ORDER = new Map<string, number>(
  MCP_SCOPE_DEFINITIONS.map((def, idx) => [def.key, idx]),
);

export function isKnownScopeKey(scope: string): scope is McpScopeKey {
  return SCOPE_DEF_MAP.has(scope);
}

export function getScopeLabel(scope: string): string {
  return SCOPE_DEF_MAP.get(scope)?.label ?? scope;
}

export function supportsScopedMcpTokens(status: Pick<McpPersonalStatus, 'scope_version'> | null | undefined): boolean {
  return status?.scope_version === 1;
}

export function supportsTokenScopeEdit(
  status: Pick<McpPersonalStatus, 'token_scope_edit_supported' | 'token'> | null | undefined,
): boolean {
  return status?.token_scope_edit_supported === true && !!status?.token;
}

export function getScopeEditBlockedReason(
  status: McpPersonalStatus | null,
  isAdmin: boolean,
): string | null {
  if (!status || !status.token) {
    return '当前尚未签发个人 MCP 密钥';
  }
  if (status.token_scope_edit_supported !== true) {
    return '当前服务端版本不支持原密钥原地修改权限。';
  }
  if (!status.global_enabled && !status.allow_user_self_service) {
    return isAdmin
      ? '全站 MCP 总开关与用户自助策略当前均已关闭，开启后可修改原密钥权限。'
      : '管理员当前已关闭全站 MCP 服务与自助策略，暂无法修改密钥权限。';
  }
  if (!status.global_enabled) {
    return isAdmin
      ? '全站 MCP 总开关当前已关闭，开启后可修改原密钥权限。'
      : '管理员当前已关闭全站 MCP 服务，暂无法修改密钥权限。';
  }
  if (!status.allow_user_self_service) {
    return isAdmin
      ? '「允许用户自助生成」策略当前已关闭，开启后可修改原密钥权限。'
      : '管理员当前已关闭个人 MCP 自助策略，暂无法修改密钥权限。';
  }
  return null;
}

export function isScopeEditConflictError(
  res: { status?: number; code?: number } | null | undefined,
): boolean {
  return res?.code === 40983;
}

export function getAvailableScopeSet(
  status: Pick<McpPersonalStatus, 'available_scopes'> | null | undefined,
): Set<McpScopeKey> {
  const list = Array.isArray(status?.available_scopes) ? status.available_scopes : [];
  return new Set(list.filter((s): s is McpScopeKey => SCOPE_DEF_MAP.has(s)));
}

export function getRawAvailableScopeSet(
  availableScopes: Iterable<string> | null | undefined,
): Set<string> {
  const result = new Set<string>();
  if (!availableScopes) return result;
  for (const s of availableScopes) {
    if (typeof s === 'string' && s.trim()) {
      result.add(s);
    }
  }
  return result;
}

export function getUnrecognizedScopes(
  scopes: Iterable<string> | null | undefined,
): string[] {
  if (!scopes) return [];
  const seen = new Set<string>();
  for (const s of scopes) {
    if (typeof s === 'string' && s.trim() && !SCOPE_DEF_MAP.has(s)) {
      seen.add(s);
    }
  }
  return Array.from(seen);
}

export function getDefaultSelectedScopes(availableScopes: Iterable<string>): McpScopeKey[] {
  const available = new Set(availableScopes);
  return MCP_SCOPE_DEFINITIONS
    .filter((def) => def.defaultChecked && available.has(def.key))
    .map((def) => def.key);
}

export interface NormalizeScopesOptions {
  /** 原地编辑已有密钥时，若原密钥已授私密收藏权限，保留该授权无需再次解锁保险库 */
  preserveExistingPrivateFavorites?: boolean;
}

export function normalizeSelectedScopes(
  selected: Iterable<McpScopeValue>,
  availableScopes: Iterable<string>,
  vaultUnlocked: boolean,
  options?: NormalizeScopesOptions,
): McpScopeValue[] {
  const available = new Set(availableScopes);
  const canKeepPrivateFavorites = vaultUnlocked || !!options?.preserveExistingPrivateFavorites;
  const deduped = new Set<McpScopeValue>();
  for (const key of selected) {
    if (!available.has(key)) continue;
    if (key === 'private_favorites' && !canKeepPrivateFavorites) continue;
    deduped.add(key);
  }
  return Array.from(deduped).sort((a, b) => {
    const orderA = SCOPE_ORDER.get(a);
    const orderB = SCOPE_ORDER.get(b);
    if (orderA !== undefined && orderB !== undefined) return orderA - orderB;
    if (orderA !== undefined) return -1;
    if (orderB !== undefined) return 1;
    return 0;
  });
}

export function toggleScopeSelection(
  current: McpScopeValue[],
  target: McpScopeValue,
  availableScopes: Iterable<string>,
  vaultUnlocked: boolean,
  options?: NormalizeScopesOptions,
): McpScopeValue[] {
  const next = new Set(current);
  const canSelectPrivateFavorites = vaultUnlocked || !!options?.preserveExistingPrivateFavorites;
  if (next.has(target)) {
    next.delete(target);
  } else {
    if (target === 'private_favorites' && !canSelectPrivateFavorites) {
      return normalizeSelectedScopes(current, availableScopes, vaultUnlocked, options);
    }
    next.add(target);
  }
  return normalizeSelectedScopes(next, availableScopes, vaultUnlocked, options);
}

export interface AdminEnablePatch {
  enabled?: true;
  allow_user_self_service?: true;
}

export interface AdminEnableImpactSummary {
  patch: AdminEnablePatch;
  switchLabels: string[];
  impactLines: string[];
}

export function getRequiredAdminPolicyPatch(
  status: McpPersonalStatus | null,
  isAdmin: boolean,
): AdminEnablePatch | null {
  if (!status || !isAdmin || !supportsScopedMcpTokens(status)) {
    return null;
  }
  const patch: AdminEnablePatch = {};
  if (!status.global_enabled) {
    patch.enabled = true;
  }
  if (!status.allow_user_self_service) {
    patch.allow_user_self_service = true;
  }
  return patch.enabled || patch.allow_user_self_service ? patch : null;
}

export function buildAdminEnableImpactSummary(
  patch: AdminEnablePatch,
  options: { isRotate: boolean; selectedCount: number },
): AdminEnableImpactSummary {
  const switchLabels: string[] = [];
  const impactLines: string[] = [];

  if (patch.enabled) {
    switchLabels.push('全站 MCP 总开关');
    impactLines.push('开启全站总开关后，其他账号此前已启用且未吊销的个人密钥也将恢复可用。');
  }
  if (patch.allow_user_self_service) {
    switchLabels.push('允许用户自助生成');
    impactLines.push('开启用户自助后，其他账号也可在个人中心自行启用并生成本人范围的 MCP 密钥。');
  }
  if (options.isRotate) {
    impactLines.push('本次为重新生成密钥，你当前的旧密钥与活跃会话将立即失效。');
  }
  if (options.selectedCount === 0) {
    impactLines.push('当前未勾选任何权限，签发出的密钥将不具备任何工具调用权限。');
  }

  return { patch, switchLabels, impactLines };
}

export function getIssueBlockedReason(
  status: McpPersonalStatus | null,
  isAdmin: boolean,
): string | null {
  if (!status) return '正在加载 MCP 服务状态';
  if (!supportsScopedMcpTokens(status)) {
    return '当前服务端版本不支持按密钥限权，已禁止降级签发无范围限制的密钥。请先升级后端服务。';
  }
  if (!status.global_enabled && !status.allow_user_self_service) {
    return isAdmin
      ? '全站 MCP 总开关与用户自助策略当前均已关闭。'
      : '管理员当前已关闭全站 MCP 服务与自助策略，暂无法生成个人密钥。';
  }
  if (!status.global_enabled) {
    return isAdmin
      ? '全站 MCP 总开关当前已关闭。'
      : '管理员当前已关闭全站 MCP 服务，暂无法生成个人密钥。';
  }
  if (!status.allow_user_self_service) {
    return isAdmin
      ? '「允许用户自助生成」策略当前已关闭。'
      : '管理员当前已关闭个人 MCP 自助策略，你仍可撤销已有密钥，但无法新签发密钥。';
  }
  return null;
}

export interface EnableAndIssueApiResult<T> {
  ok: boolean;
  status: number;
  code?: number;
  msg?: string;
  data?: T;
}

export type EnableAndIssueOutcome<TAdmin, TIssue> =
  | { ok: true; adminConfig: TAdmin; issueResult: TIssue }
  | { ok: false; phase: 'admin_config'; error: EnableAndIssueApiResult<TAdmin> }
  | {
      ok: false;
      phase: 'issue_token';
      adminConfig?: TAdmin;
      error: EnableAndIssueApiResult<TIssue>;
    };

export async function executeAdminEnableAndIssue<TAdmin, TIssue>(params: {
  patch: AdminEnablePatch;
  scopes: McpScopeValue[];
  updateAdminConfig: (patch: AdminEnablePatch) => Promise<EnableAndIssueApiResult<TAdmin>>;
  issueOrRotateToken: (options: { scopes: McpScopeValue[] }) => Promise<EnableAndIssueApiResult<TIssue>>;
}): Promise<EnableAndIssueOutcome<TAdmin, TIssue>> {
  const cfgRes = await params.updateAdminConfig(params.patch);
  if (!cfgRes.ok || !cfgRes.data) {
    return { ok: false, phase: 'admin_config', error: cfgRes };
  }
  const issueRes = await params.issueOrRotateToken({ scopes: params.scopes });
  if (!issueRes.ok || !issueRes.data) {
    return {
      ok: false,
      phase: 'issue_token',
      adminConfig: cfgRes.data,
      error: issueRes,
    };
  }
  return {
    ok: true,
    adminConfig: cfgRes.data,
    issueResult: issueRes.data,
  };
}

export interface TokenScopeEditDraft {
  revision: string;
  availableScopes: string[];
  baselineScopes: string[];
  selectedScopes: McpScopeValue[];
  preserveExistingPrivateFavorites: boolean;
  unrecognizedScopes: string[];
}

export function buildScopeEditDraft(
  state: { scopes: string[]; available_scopes: string[]; revision: string },
  vaultUnlocked: boolean,
): TokenScopeEditDraft {
  const available = getRawAvailableScopeSet(state.available_scopes);
  const preserveExistingPrivateFavorites = state.scopes.includes('private_favorites');
  const selectedScopes = normalizeSelectedScopes(state.scopes, available, vaultUnlocked, {
    preserveExistingPrivateFavorites,
  });
  return {
    revision: state.revision,
    availableScopes: Array.from(available),
    baselineScopes: [...state.scopes],
    selectedScopes,
    preserveExistingPrivateFavorites,
    unrecognizedScopes: getUnrecognizedScopes(selectedScopes),
  };
}

export function buildScopeEditPayload(
  draft: Pick<
    TokenScopeEditDraft,
    'selectedScopes' | 'availableScopes' | 'preserveExistingPrivateFavorites' | 'revision'
  >,
  vaultUnlocked: boolean,
): { scopes: McpScopeValue[]; revision: string } {
  return {
    scopes: normalizeSelectedScopes(draft.selectedScopes, draft.availableScopes, vaultUnlocked, {
      preserveExistingPrivateFavorites: draft.preserveExistingPrivateFavorites,
    }),
    revision: draft.revision,
  };
}

export function resolveGrantedScopeLabels(token: McpTokenMeta | null | undefined): string[] {
  if (!token || !Array.isArray(token.scopes)) return [];
  return token.scopes.map((scope) => getScopeLabel(scope));
}

export type McpTokenCopyCapability =
  | 'copyable'
  | 'policy_disabled'
  | 'personal_paused'
  | 'unrecoverable_legacy'
  | 'local_mode_unsupported'
  | 'server_unsupported';

export interface McpTokenCopyState {
  capability: McpTokenCopyCapability;
  canFetchCopy: boolean;
  notice: string | null;
}

/**
 * 依据个人状态、站点策略与服务端能力判定已签发密钥的可重复复制状态。
 * - 先依据现有站点/个人启用状态提示原因，再判定服务端支持与单密钥可恢复性。
 * - 不可恢复的旧密钥或旧服务端绝不自动轮换，由用户主动决定是否重新生成。
 */
export function getTokenCopyState(status: McpPersonalStatus | null): McpTokenCopyState {
  if (!status || !status.token) {
    return { capability: 'server_unsupported', canFetchCopy: false, notice: null };
  }
  if (!status.global_enabled) {
    return {
      capability: 'policy_disabled',
      canFetchCopy: false,
      notice: '全站 MCP 已关闭，开启后可再次复制原密钥。',
    };
  }
  if (!status.allow_user_self_service) {
    return {
      capability: 'policy_disabled',
      canFetchCopy: false,
      notice: '管理员已关闭个人 MCP 自助策略，暂无法取回复制原密钥。',
    };
  }
  if (!status.enabled) {
    return {
      capability: 'personal_paused',
      canFetchCopy: false,
      notice: '个人 MCP 已暂停，恢复访问后可再次复制原密钥（不影响已签发密钥内容）。',
    };
  }
  if (status.token_copy_supported === undefined) {
    return {
      capability: 'server_unsupported',
      canFetchCopy: false,
      notice:
        '当前服务端版本不支持再次取回已签发密钥；原连接仍可正常使用，如需获取新密钥请主动重新生成（重新签发将使原连接失效）。',
    };
  }
  if (status.token_copy_supported === false) {
    if (status.mode === 'local') {
      return {
        capability: 'local_mode_unsupported',
        canFetchCopy: false,
        notice:
          '单用户本地模式不支持重复取回密钥；原连接仍可正常使用，如需新密钥请主动重新生成（重新签发将使原连接失效）。',
      };
    }
    return {
      capability: 'server_unsupported',
      canFetchCopy: false,
      notice:
        '当前服务端未开启密钥重复复制能力；原连接仍可正常使用，如需新密钥请主动重新生成（重新签发将使原连接失效）。',
    };
  }
  if (status.token.can_copy === true) {
    return {
      capability: 'copyable',
      canFetchCopy: true,
      notice: null,
    };
  }
  return {
    capability: 'unrecoverable_legacy',
    canFetchCopy: false,
    notice:
      '此密钥仅存摘要无法取回明文；原连接仍可继续使用。如需调整权限且保留原密钥，请使用「修改权限」；如需长期可重复复制，可主动点击「重新生成密钥」（重新签发将使原连接失效）。',
  };
}
