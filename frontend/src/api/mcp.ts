import { DISPLAY_API_BASE } from '../constants';
import { platform } from '../platform';
import type { RawApiResult } from './core';

export * from './mcpToolsCatalog';

export type McpScopeKey =
  | 'catalog_read'
  | 'history_sync'
  | 'subtitle_access'
  | 'resource_cleanup'
  | 'resource_path_migrate'
  | 'private_favorites'
  | 'library_manage'
  | 'user_manage';

export type McpScopeValue = McpScopeKey | (string & {});

export interface McpTokenMeta {
  prefix: string;
  masked: string;
  created_at: string;
  last_used_at: string | null;
  vault_access_granted: boolean;
  scopes?: McpScopeValue[];
  legacy?: boolean;
  can_copy?: boolean;
}

export interface McpPersonalStatus {
  enabled: boolean;
  token: McpTokenMeta | null;
  scope_version?: number;
  available_scopes?: McpScopeValue[];
  token_copy_supported?: boolean;
  token_scope_edit_supported?: boolean;
  global_enabled: boolean;
  allow_user_self_service: boolean;
  effective_enabled: boolean;
  endpoint_url: string;
  mode: 'account' | 'local';
}

export interface McpTokenScopesState {
  scopes: McpScopeValue[];
  available_scopes: McpScopeValue[];
  revision: string;
  personal_status: McpPersonalStatus;
}

export interface McpClientConfig {
  mcpServers: {
    cyberstream: {
      type: 'http';
      url: string;
      headers: {
        Authorization: string;
      };
    };
  };
}

export interface McpTokenIssueResult extends McpPersonalStatus {
  bearer_token: string;
  client_config: McpClientConfig;
}

export interface McpTokenCopyResult {
  bearer_token: string;
  client_config: McpClientConfig;
}

export interface McpAdminConfig {
  enabled: boolean;
  allow_user_self_service: boolean;
  endpoint_url: string;
}

export interface McpAdminUserEntry {
  user_id: number | null;
  username: string | null;
  display_name: string | null;
  role: 'admin' | 'user';
  account_enabled: boolean;
  mode: 'account' | 'local';
  enabled: boolean;
  token: McpTokenMeta | null;
}

export interface McpAdminUsersList {
  items: McpAdminUserEntry[];
}

const MCP_ERROR_MESSAGES: Record<number, string> = {
  40080: '所选权限范围无效或参数格式有误，请刷新页面后重试',
  40100: '需要登录或有效会话凭证后才能操作',
  40180: '个人 MCP 令牌仅可用于 MCP 协议端点，不能调用管理接口',
  40310: '所选权限超出当前账号角色或运行模式允许的范围',
  40340: '无法获取当前账号的保险库上下文，请重新登录后重试',
  40341: '尚未设置数据保险库 PIN，请先前往「数据保险库」配置 PIN',
  40342: '请先在当前浏览器会话中前往「数据保险库」解锁私密库，再新增私密收藏权限',
  40380: '全站 MCP 服务已关闭，请先由管理员开启总开关',
  40381: '管理员已关闭普通用户个人 MCP 自助策略',
  40385: '当前页面来源 (Origin) 未被服务器允许或缺少安全校验头',
  40480: '多用户模式下未找到目标账号',
  40481: '当前尚未签发个人 MCP 密钥',
  40980: '请先开启「个人 MCP 开关」，再生成或轮换访问密钥',
  40981: '个人 MCP 已暂停，请先恢复访问后再复制密钥',
  40982: '当前密钥为旧版摘要记录，无法取回明文；原连接仍可正常使用，如需复制请主动重新生成（将使原连接失效）',
  40983: '密钥权限或状态已在其他位置发生变化（版本冲突），请刷新最新权限并确认后再保存',
  42340: '数据保险库当前处于锁定状态，请稍后再试',
  50380: '服务端持久密钥暂不可用，当前密钥仍保持有效，请稍后重试',
};

export function formatMcpError(
  res: Pick<RawApiResult<unknown>, 'code' | 'msg' | 'status'>,
  fallback = '操作失败，请稍后重试',
): string {
  if (res.code && MCP_ERROR_MESSAGES[res.code]) {
    return MCP_ERROR_MESSAGES[res.code];
  }
  if (res.status === 0) {
    return '网络连接异常，无法访问后端 MCP 管理接口';
  }
  return res.msg || fallback;
}

/**
 * 基于 platform().getApiBase() 推导完整的绝对 /api/v1/mcp 接入地址。
 * - PC 端或配置了完整域名：直接拼接 `${apiBase}/v1/mcp`
 * - Web 端相对路径（如 `/api`）：拼接 `window.location.origin + apiBase + /v1/mcp`
 */
export function deriveMcpEndpointUrl(fallbackEndpointUrl?: string): string {
  const rawBase = (
    platform().kind === 'web' ? DISPLAY_API_BASE : platform().getApiBase()
  )
    .trim()
    .replace(/\/+$/, '');
  if (rawBase) {
    if (/^https?:\/\//i.test(rawBase)) {
      return `${rawBase}/v1/mcp`;
    }
    if (typeof window !== 'undefined' && window.location?.origin) {
      const normalized = rawBase.startsWith('/') ? rawBase : `/${rawBase}`;
      return `${window.location.origin.replace(/\/+$/, '')}${normalized}/v1/mcp`;
    }
  }
  if (fallbackEndpointUrl) {
    return fallbackEndpointUrl;
  }
  return '/api/v1/mcp';
}

/**
 * 仅在拥有真实一次性明文 bearerToken 时构建客户端配置；
 * 无明文密钥时返回 null，严禁生成或复制含占位符的客户端配置。
 */
export function buildMcpClientConfig(
  endpointUrl: string,
  bearerToken?: string | null,
): McpClientConfig | null {
  const token = bearerToken?.trim();
  if (!token) {
    return null;
  }
  return {
    mcpServers: {
      cyberstream: {
        type: 'http',
        url: endpointUrl,
        headers: {
          Authorization: `Bearer ${token}`,
        },
      },
    },
  };
}

/**
 * 专用 MCP 管理接口请求封装：
 * 与 fetchApiRaw 的区别在于同时接受 200 / 201 / 20000 业务码
 * （POST /api/v1/mcp/me/token 返回 HTTP 201 与 code=201）。
 */
async function requestMcpApi<T>(
  path: string,
  options?: RequestInit,
): Promise<RawApiResult<T>> {
  try {
    const res = await fetch(`${platform().getApiBase()}${path}`, {
      credentials: 'include',
      cache: 'no-store',
      ...options,
    });
    let body: any = null;
    try {
      body = await res.json();
    } catch {
      /* non-json or empty */
    }
    const ok =
      res.ok &&
      body != null &&
      (body.code === 200 || body.code === 201 || body.code === 20000);
    return {
      ok,
      status: res.status,
      code: body?.code,
      msg: body?.msg || body?.message,
      data: body?.data as T | undefined,
    };
  } catch (error) {
    console.error(`MCP API Network Error on ${path}`, error);
    return { ok: false, status: 0, msg: '网络连接异常' };
  }
}

export const mcpService = {
  getPersonalStatus: (): Promise<RawApiResult<McpPersonalStatus>> =>
    requestMcpApi<McpPersonalStatus>('/v1/mcp/me'),

  updatePersonalEnabled: (enabled: boolean): Promise<RawApiResult<McpPersonalStatus>> =>
    requestMcpApi<McpPersonalStatus>('/v1/mcp/me', {
      method: 'PATCH',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ enabled }),
    }),

  issueOrRotateToken: (options: {
    scopes: McpScopeValue[];
  }): Promise<RawApiResult<McpTokenIssueResult>> =>
    requestMcpApi<McpTokenIssueResult>('/v1/mcp/me/token', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ scopes: options.scopes }),
    }),

  getPersonalTokenScopes: (): Promise<RawApiResult<McpTokenScopesState>> =>
    requestMcpApi<McpTokenScopesState>('/v1/mcp/me/token/scopes'),

  updatePersonalTokenScopes: (options: {
    scopes: McpScopeValue[];
    revision: string;
  }): Promise<RawApiResult<McpTokenScopesState>> =>
    requestMcpApi<McpTokenScopesState>('/v1/mcp/me/token/scopes', {
      method: 'PATCH',
      headers: {
        'Content-Type': 'application/json',
        'X-Cyber-MCP-Scopes': '1',
      },
      body: JSON.stringify({
        scopes: options.scopes,
        revision: options.revision,
      }),
    }),

  copyPersonalToken: (): Promise<RawApiResult<McpTokenCopyResult>> =>
    requestMcpApi<McpTokenCopyResult>('/v1/mcp/me/token/copy', {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        'X-Cyber-MCP-Copy': '1',
      },
      body: JSON.stringify({}),
    }),

  revokePersonalToken: (): Promise<RawApiResult<McpPersonalStatus>> =>
    requestMcpApi<McpPersonalStatus>('/v1/mcp/me/token', {
      method: 'DELETE',
    }),

  getAdminConfig: (): Promise<RawApiResult<McpAdminConfig>> =>
    requestMcpApi<McpAdminConfig>('/v1/admin/mcp/config'),

  updateAdminConfig: (patch: {
    enabled?: boolean;
    allow_user_self_service?: boolean;
  }): Promise<RawApiResult<McpAdminConfig>> =>
    requestMcpApi<McpAdminConfig>('/v1/admin/mcp/config', {
      method: 'PATCH',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(patch),
    }),

  listAdminUsers: (): Promise<RawApiResult<McpAdminUsersList>> =>
    requestMcpApi<McpAdminUsersList>('/v1/admin/mcp/users'),

  revokeUserToken: (userId: number): Promise<RawApiResult<McpAdminUserEntry>> =>
    requestMcpApi<McpAdminUserEntry>(`/v1/admin/mcp/users/${userId}/token`, {
      method: 'DELETE',
    }),
};
