import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  AlertCircle,
  AlertTriangle,
  Check,
  ChevronDown,
  Copy,
  FileJson,
  KeyRound,
  Lock,
  RefreshCw,
  RotateCw,
  Search,
  ShieldCheck,
  SlidersHorizontal,
  Trash2,
  Users,
  Wrench,
} from 'lucide-react';
import type { AuthStatus } from '../api/auth';
import type { VaultAccessState } from '../api/user';
import {
  buildMcpClientConfig,
  deriveMcpEndpointUrl,
  formatMcpError,
  getAccessibleMcpTools,
  getMcpToolGrantStatus,
  MCP_TOOL_ACCESS_META,
  MCP_TOOL_CATEGORIES,
  mcpService,
  type McpAdminConfig,
  type McpAdminUserEntry,
  type McpPersonalStatus,
  type McpScopeValue,
  type McpToolCategoryId,
} from '../api/mcp';
import {
  buildAdminEnableImpactSummary,
  buildScopeEditDraft,
  buildScopeEditPayload,
  executeAdminEnableAndIssue,
  getAvailableScopeSet,
  getDefaultSelectedScopes,
  getIssueBlockedReason,
  getRawAvailableScopeSet,
  getRequiredAdminPolicyPatch,
  getScopeEditBlockedReason,
  getTokenCopyState,
  getUnrecognizedScopes,
  isScopeEditConflictError,
  MCP_SCOPE_DEFINITIONS,
  normalizeSelectedScopes,
  resolveGrantedScopeLabels,
  supportsScopedMcpTokens,
  supportsTokenScopeEdit,
  toggleScopeSelection,
  type McpScopeDefinition,
} from './mcpScopes';
import { platform } from '../platform';
import { toast } from '../utils';

interface McpSettingsPanelProps {
  authStatus: AuthStatus | null;
  vaultState?: VaultAccessState | null;
  onNavigateToVault?: () => void;
}

const CHAMFER_PRIMARY_STYLE: React.CSSProperties = {
  clipPath: 'polygon(0 0, calc(100% - 9px) 0, 100% 9px, 100% 100%, 9px 100%, 0 calc(100% - 9px))',
};

function formatDateTime(iso: string | null | undefined): string {
  if (!iso) return '尚未使用';
  try {
    const d = new Date(iso);
    if (Number.isNaN(d.getTime())) return iso;
    return d.toLocaleString();
  } catch {
    return iso;
  }
}

type CopyKey = 'endpoint' | 'token' | 'config';

const selectAllText = (el: HTMLTextAreaElement) => {
  el.focus();
  el.select();
};

/** 自动复制失败时的原位兜底：完整只读文本，出现即全选，可直接按 Ctrl+C 或点「重试复制」。 */
const ManualCopyField: React.FC<{
  label: string;
  text: string;
  onRetryCopy?: () => void;
  onClose: () => void;
}> = ({ label, text, onRetryCopy, onClose }) => {
  const ref = useRef<HTMLTextAreaElement>(null);
  useEffect(() => {
    if (ref.current) selectAllText(ref.current);
  }, []);

  return (
    <div className="px-3.5 py-3 border border-[#f5b942]/35 border-l-2 border-l-[#f5b942] bg-[#f5b942]/10 space-y-2 text-xs text-[#fde6b0]">
      <div className="flex flex-wrap items-center justify-between gap-2">
        <span>自动复制未完成，可点「重试复制」或按 Ctrl+C 手动复制{label}。</span>
        <div className="flex items-center gap-2">
          {onRetryCopy && (
            <button
              type="button"
              onClick={onRetryCopy}
              className="px-2 py-0.5 text-[11px] border border-primary/40 bg-primary/10 text-primary hover:bg-primary/20 transition-colors"
            >
              重试复制
            </button>
          )}
          <button
            type="button"
            onClick={() => ref.current && selectAllText(ref.current)}
            className="px-2 py-0.5 text-[11px] border border-[#f5b942]/40 hover:bg-[#f5b942]/20 transition-colors"
          >
            全选
          </button>
          <button
            type="button"
            onClick={onClose}
            className="px-2 py-0.5 text-[11px] border border-white/15 text-gray-300 hover:bg-white/10 transition-colors"
          >
            收起
          </button>
        </div>
      </div>
      <textarea
        ref={ref}
        readOnly
        value={text}
        rows={Math.min(Math.max(text.split('\n').length, 2), 14)}
        aria-label={`${label}（只读，可全选复制）`}
        autoComplete="off"
        spellCheck={false}
        onFocus={(e) => e.currentTarget.select()}
        className="block w-full resize-y px-3 py-2 bg-[#04060b] border border-white/15 font-mono text-xs text-gray-100 break-all select-text outline-none focus:border-primary/50"
      />
    </div>
  );
};

export const McpSettingsPanel: React.FC<McpSettingsPanelProps> = ({
  authStatus,
  vaultState = null,
  onNavigateToVault,
}) => {
  const [loading, setLoading] = useState(true);
  const [refreshing, setRefreshing] = useState(false);
  const [loadError, setLoadError] = useState<string | null>(null);

  const [personalStatus, setPersonalStatus] = useState<McpPersonalStatus | null>(null);
  const [adminConfig, setAdminConfig] = useState<McpAdminConfig | null>(null);
  const [adminUsers, setAdminUsers] = useState<McpAdminUserEntry[]>([]);

  // 内存态明文密钥：仅驻留当前页面与当前账号内存，离开页面、切换账号或撤销时立即清除，绝不写入任何持久化存储
  const [oneTimeToken, setOneTimeToken] = useState<string | null>(null);
  const [copyingKey, setCopyingKey] = useState<'token' | 'config' | null>(null);
  const mountedRef = useRef(true);
  const copyReqIdRef = useRef(0);
  const scopeReqIdRef = useRef(0);
  const activeSessionKeyRef = useRef('');
  const [selectedScopes, setSelectedScopes] = useState<McpScopeValue[]>(['catalog_read', 'history_sync']);
  const [scopesInitialized, setScopesInitialized] = useState(false);
  const [panelMode, setPanelMode] = useState<'overview' | 'edit_scopes' | 'rotate'>('overview');
  const [loadingScopesEdit, setLoadingScopesEdit] = useState(false);
  const [savingScopesEdit, setSavingScopesEdit] = useState(false);
  const [editRevision, setEditRevision] = useState<string | null>(null);
  const [editAvailableScopes, setEditAvailableScopes] = useState<string[]>([]);
  const [editPreserveExistingFavorites, setEditPreserveExistingFavorites] = useState(false);
  const [editConflictMessage, setEditConflictMessage] = useState<string | null>(null);
  const [confirmRevokeOpen, setConfirmRevokeOpen] = useState(false);
  const [confirmRotateOpen, setConfirmRotateOpen] = useState(false);
  const [confirmEnableIssueOpen, setConfirmEnableIssueOpen] = useState(false);
  const [confirmAdminRevokeUserId, setConfirmAdminRevokeUserId] = useState<number | null>(null);

  // 操作中状态
  const [savingAdminKey, setSavingAdminKey] = useState<string | null>(null);
  const [savingPersonal, setSavingPersonal] = useState(false);
  const [issuingToken, setIssuingToken] = useState(false);
  const [revokingPersonal, setRevokingPersonal] = useState(false);
  const [revokingUserId, setRevokingUserId] = useState<number | null>(null);

  // 复制成功瞬态反馈
  const [copiedKey, setCopiedKey] = useState<CopyKey | null>(null);
  // 复制失败时要展开手动复制框的项目。只记录是哪一项，文本始终取自当前状态，
  // 因此明文密钥一旦清除，手动复制框里的内容也随之消失。
  const [manualCopy, setManualCopy] = useState<{ key: CopyKey; attempt: number } | null>(null);

  // 工具目录筛选状态（收起在次要折叠区）
  const [selectedCategory, setSelectedCategory] = useState<McpToolCategoryId | 'all'>('all');
  const [toolKeyword, setToolKeyword] = useState('');

  const accountScopeKey = useMemo(
    () =>
      `${authStatus?.user?.id ?? 'anon'}:${authStatus?.user_management_enabled ? 'account' : 'local'}:${authStatus?.authenticated ? '1' : '0'}`,
    [authStatus?.user?.id, authStatus?.user_management_enabled, authStatus?.authenticated],
  );

  const tokenIdentityKey = useMemo(
    () => `${personalStatus?.token?.prefix ?? ''}:${personalStatus?.token?.created_at ?? ''}`,
    [personalStatus?.token?.prefix, personalStatus?.token?.created_at],
  );

  activeSessionKeyRef.current = `${accountScopeKey}|${tokenIdentityKey}`;

  // 离开页面时立即清理内存中的明文密钥并作废在途异步请求
  useEffect(() => {
    mountedRef.current = true;
    return () => {
      mountedRef.current = false;
      copyReqIdRef.current += 1;
      scopeReqIdRef.current += 1;
      setOneTimeToken(null);
      setManualCopy(null);
    };
  }, []);

  // 账号切换时立即清理旧账号内存明文与界面状态，防止异步串号
  useEffect(() => {
    copyReqIdRef.current += 1;
    scopeReqIdRef.current += 1;
    setOneTimeToken(null);
    setManualCopy(null);
    setCopiedKey(null);
    setCopyingKey(null);
    setConfirmRevokeOpen(false);
    setConfirmRotateOpen(false);
    setConfirmEnableIssueOpen(false);
    setPanelMode('overview');
    setLoadingScopesEdit(false);
    setSavingScopesEdit(false);
    setEditRevision(null);
    setEditAvailableScopes([]);
    setEditPreserveExistingFavorites(false);
    setEditConflictMessage(null);
    setScopesInitialized(false);
  }, [accountScopeKey]);

  // 密钥被清除后收起密钥类手动复制框，避免残留旧密钥展开态
  useEffect(() => {
    if (!oneTimeToken) {
      setManualCopy((prev) => (prev?.key === 'endpoint' ? prev : null));
    }
  }, [oneTimeToken]);

  const vaultUnlocked = !!vaultState?.unlocked;

  const mode: 'account' | 'local' = useMemo(() => {
    if (personalStatus?.mode) return personalStatus.mode;
    if (authStatus) {
      return authStatus.user_management_enabled ? 'account' : 'local';
    }
    return 'local';
  }, [personalStatus?.mode, authStatus]);

  const isMultiUser = mode === 'account';

  const isAdmin = useMemo(() => {
    if (!isMultiUser) return true;
    return !!(authStatus?.permissions?.admin || authStatus?.role === 'admin');
  }, [isMultiUser, authStatus]);

  const supportsScoped = useMemo(
    () => supportsScopedMcpTokens(personalStatus),
    [personalStatus],
  );

  const canEditTokenScopes = useMemo(
    () => supportsTokenScopeEdit(personalStatus),
    [personalStatus],
  );

  const scopeEditBlockedReason = useMemo(
    () => getScopeEditBlockedReason(personalStatus, isAdmin),
    [personalStatus, isAdmin],
  );

  const availableScopeSet = useMemo(
    () => getAvailableScopeSet(personalStatus),
    [personalStatus],
  );

  const editAvailableScopeSet = useMemo(
    () => getRawAvailableScopeSet(editAvailableScopes),
    [editAvailableScopes],
  );

  // 同步默认勾选与可用范围 / 保险库解锁态
  useEffect(() => {
    if (!personalStatus) return;
    if (!scopesInitialized) {
      const defaults = getDefaultSelectedScopes(availableScopeSet);
      setSelectedScopes(defaults);
      setScopesInitialized(true);
      return;
    }
    if (panelMode === 'edit_scopes') {
      setSelectedScopes((prev) =>
        normalizeSelectedScopes(prev, editAvailableScopeSet, vaultUnlocked, {
          preserveExistingPrivateFavorites: editPreserveExistingFavorites,
        }),
      );
      return;
    }
    setSelectedScopes((prev) => normalizeSelectedScopes(prev, availableScopeSet, vaultUnlocked));
  }, [
    personalStatus,
    availableScopeSet,
    editAvailableScopeSet,
    editPreserveExistingFavorites,
    panelMode,
    vaultUnlocked,
    scopesInitialized,
  ]);

  const loadAll = useCallback(
    async (silent = false) => {
      if (silent) {
        setRefreshing(true);
      } else {
        setLoading(true);
      }
      setLoadError(null);

      try {
        const personalRes = await mcpService.getPersonalStatus();
        if (!personalRes.ok || !personalRes.data) {
          setLoadError(formatMcpError(personalRes, '加载 MCP 服务状态失败'));
          return;
        }
        const nextPersonal = personalRes.data;
        setPersonalStatus(nextPersonal);

        const nextIsMultiUser = nextPersonal.mode === 'account';
        const nextIsAdmin =
          !nextIsMultiUser || !!(authStatus?.permissions?.admin || authStatus?.role === 'admin');

        if (nextIsAdmin) {
          const [cfgRes, usersRes] = await Promise.all([
            mcpService.getAdminConfig(),
            nextIsMultiUser ? mcpService.listAdminUsers() : Promise.resolve(null),
          ]);
          if (cfgRes.ok && cfgRes.data) {
            setAdminConfig(cfgRes.data);
          }
          if (usersRes && usersRes.ok && usersRes.data) {
            setAdminUsers(usersRes.data.items || []);
          } else if (!nextIsMultiUser) {
            setAdminUsers([]);
          }
        } else {
          setAdminConfig(null);
          setAdminUsers([]);
        }
      } finally {
        setLoading(false);
        setRefreshing(false);
      }
    },
    [authStatus],
  );

  useEffect(() => {
    void loadAll(false);
  }, [loadAll]);

  const copyText = async (text: string, key: CopyKey, successLabel: string) => {
    try {
      await platform().writeClipboard(text);
      if (!mountedRef.current) return;
      setCopiedKey(key);
      setManualCopy((prev) => (prev?.key === key ? null : prev));
      toast.success(successLabel);
      window.setTimeout(() => {
        if (!mountedRef.current) return;
        setCopiedKey((prev) => (prev === key ? null : prev));
      }, 1800);
    } catch {
      if (!mountedRef.current) return;
      setCopiedKey((prev) => (prev === key ? null : prev));
      setManualCopy((prev) => ({ key, attempt: (prev?.attempt ?? 0) + 1 }));
      toast.error('自动复制失败，已展开完整文本，可点「重试复制」或按 Ctrl+C');
    }
  };

  const renderManualCopy = (key: CopyKey, label: string, text: string | null) =>
    text && manualCopy?.key === key ? (
      <ManualCopyField
        key={manualCopy.attempt}
        label={label}
        text={text}
        onRetryCopy={() =>
          void copyText(
            text,
            key,
            key === 'endpoint'
              ? '服务地址已复制'
              : key === 'token'
                ? '个人密钥已复制'
                : '完整客户端配置已复制',
          )
        }
        onClose={() => setManualCopy(null)}
      />
    ) : null;

  // ── 按需获取并复制原密钥或完整客户端配置（不影响现有连接、绝不自动轮换） ──
  const handleCopyTokenOrConfig = async (kind: 'token' | 'config') => {
    if (copyingKey !== null) return;
    const successLabel = kind === 'token' ? '个人密钥已复制' : '完整客户端配置已复制';

    // 内存已有当前会话的明文时直接同步触发剪贴板写入，完整保留 Web 用户手势
    if (oneTimeToken) {
      const text =
        kind === 'token'
          ? oneTimeToken
          : JSON.stringify(buildMcpClientConfig(endpointUrl, oneTimeToken), null, 2);
      if (text && text !== 'null') {
        await copyText(text, kind, successLabel);
      }
      return;
    }

    if (!tokenCopyState.canFetchCopy) {
      toast.error(tokenCopyState.notice || '当前密钥不支持重复复制');
      return;
    }

    const reqId = ++copyReqIdRef.current;
    const expectedSession = activeSessionKeyRef.current;
    setCopyingKey(kind);
    try {
      const res = await mcpService.copyPersonalToken();
      if (
        !mountedRef.current ||
        reqId !== copyReqIdRef.current ||
        activeSessionKeyRef.current !== expectedSession
      ) {
        return;
      }
      if (!res.ok || !res.data?.bearer_token) {
        toast.error(formatMcpError(res, '获取个人密钥失败'));
        await loadAll(true);
        return;
      }

      const fetchedToken = res.data.bearer_token;
      setOneTimeToken(fetchedToken);

      const configObj = buildMcpClientConfig(endpointUrl, fetchedToken) ?? res.data.client_config;
      const text = kind === 'token' ? fetchedToken : JSON.stringify(configObj, null, 2);
      await copyText(text, kind, successLabel);
    } finally {
      if (mountedRef.current && reqId === copyReqIdRef.current) {
        setCopyingKey(null);
      }
    }
  };

  // ── 一次点击签发 / 轮换个人限权密钥（策略已允许时） ──
  const handleIssueToken = async () => {
    if (issuingToken || savingAdminKey !== null || !personalStatus) return;
    const blocked = getIssueBlockedReason(personalStatus, isAdmin);
    if (blocked) {
      toast.error(blocked);
      return;
    }

    const scopesToSend = normalizeSelectedScopes(selectedScopes, availableScopeSet, vaultUnlocked);
    setIssuingToken(true);
    try {
      const isRotate = !!personalStatus.token;
      const res = await mcpService.issueOrRotateToken({ scopes: scopesToSend });
      if (!res.ok || !res.data) {
        toast.error(formatMcpError(res, isRotate ? '重新生成密钥失败' : '生成密钥失败'));
        await loadAll(true);
        return;
      }
      const { bearer_token, client_config: _ignored, ...statusPart } = res.data;
      setPersonalStatus(statusPart);
      setOneTimeToken(bearer_token);
      setPanelMode('overview');
      setEditRevision(null);
      setEditConflictMessage(null);
      setConfirmRevokeOpen(false);
      setConfirmRotateOpen(false);
      setConfirmEnableIssueOpen(false);
      toast.success(
        isRotate
          ? '已重新生成个人密钥，旧密钥与活跃会话已立即失效'
          : '个人密钥已生成并启用，可点击下方复制密钥或完整配置',
      );
      if (isAdmin && isMultiUser) {
        const usersRes = await mcpService.listAdminUsers();
        if (usersRes.ok && usersRes.data) {
          setAdminUsers(usersRes.data.items || []);
        }
      }
    } finally {
      setIssuingToken(false);
    }
  };

  // ── 管理员确认后：只开启必要全站开关，再按所选权限签发密钥 ──
  const handleConfirmEnableAndIssue = async () => {
    if (issuingToken || savingAdminKey !== null || !personalStatus) return;
    const patch = getRequiredAdminPolicyPatch(personalStatus, isAdmin);
    if (!patch) {
      setConfirmEnableIssueOpen(false);
      return;
    }

    const scopesToSend = normalizeSelectedScopes(selectedScopes, availableScopeSet, vaultUnlocked);
    const isRotate = !!personalStatus.token;
    setIssuingToken(true);
    try {
      const outcome = await executeAdminEnableAndIssue({
        patch,
        scopes: scopesToSend,
        updateAdminConfig: mcpService.updateAdminConfig,
        issueOrRotateToken: mcpService.issueOrRotateToken,
      });

      if ('phase' in outcome) {
        if (outcome.phase === 'admin_config') {
          toast.error(formatMcpError(outcome.error, '开启全站 MCP 策略失败'));
        } else {
          if (outcome.adminConfig) {
            setAdminConfig(outcome.adminConfig);
          }
          setConfirmEnableIssueOpen(false);
          toast.error(
            `全站策略已开启，但个人密钥生成失败：${formatMcpError(outcome.error, '请重试')}。当前勾选已保留。`,
          );
        }
        await loadAll(true);
        return;
      }

      setAdminConfig(outcome.adminConfig);
      const { bearer_token, client_config: _ignored, ...statusPart } = outcome.issueResult;
      setPersonalStatus(statusPart);
      setOneTimeToken(bearer_token);
      setPanelMode('overview');
      setEditRevision(null);
      setEditConflictMessage(null);
      setConfirmRevokeOpen(false);
      setConfirmRotateOpen(false);
      setConfirmEnableIssueOpen(false);
      toast.success(
        isRotate
          ? '已开启所选全站策略并重新生成个人密钥，旧密钥已立即失效'
          : '已开启所选全站策略并生成个人密钥，可点击下方复制密钥或完整配置',
      );
      if (isAdmin && isMultiUser) {
        const usersRes = await mcpService.listAdminUsers();
        if (usersRes.ok && usersRes.data) {
          setAdminUsers(usersRes.data.items || []);
        }
      }
    } finally {
      setIssuingToken(false);
    }
  };

  // ── 撤销个人密钥（就地确认） ──
  const handleConfirmRevokePersonal = async () => {
    if (revokingPersonal) return;
    setRevokingPersonal(true);
    try {
      const res = await mcpService.revokePersonalToken();
      if (!res.ok || !res.data) {
        toast.error(formatMcpError(res, '撤销密钥失败'));
        return;
      }
      setPersonalStatus(res.data);
      setOneTimeToken(null);
      setConfirmRevokeOpen(false);
      setConfirmRotateOpen(false);
      setPanelMode('overview');
      setEditRevision(null);
      setEditConflictMessage(null);
      setSelectedScopes(getDefaultSelectedScopes(getAvailableScopeSet(res.data)));
      toast.success('已撤销个人 MCP 密钥');
      if (isAdmin && isMultiUser) {
        const usersRes = await mcpService.listAdminUsers();
        if (usersRes.ok && usersRes.data) {
          setAdminUsers(usersRes.data.items || []);
        }
      }
    } finally {
      setRevokingPersonal(false);
    }
  };

  // ── 暂停 / 恢复个人 MCP 访问 ──
  const handleTogglePersonal = async (nextValue: boolean) => {
    if (savingPersonal || !personalStatus) return;
    setSavingPersonal(true);
    try {
      const res = await mcpService.updatePersonalEnabled(nextValue);
      if (!res.ok || !res.data) {
        toast.error(formatMcpError(res, '更新个人 MCP 状态失败'));
        return;
      }
      setPersonalStatus(res.data);
      toast.success(nextValue ? '已恢复个人 MCP 访问' : '已暂停个人 MCP 访问');
      if (isAdmin && isMultiUser) {
        const usersRes = await mcpService.listAdminUsers();
        if (usersRes.ok && usersRes.data) {
          setAdminUsers(usersRes.data.items || []);
        }
      }
    } finally {
      setSavingPersonal(false);
    }
  };

  // ── 管理员全站开关 ──
  const handleToggleAdminConfig = async (
    field: 'enabled' | 'allow_user_self_service',
    nextValue: boolean,
  ) => {
    if (savingAdminKey) return;
    setSavingAdminKey(field);
    try {
      const res = await mcpService.updateAdminConfig({ [field]: nextValue });
      if (!res.ok || !res.data) {
        toast.error(formatMcpError(res, '更新全站 MCP 配置失败'));
        return;
      }
      setAdminConfig(res.data);
      toast.success(
        field === 'enabled'
          ? nextValue
            ? '已开启全站 MCP 服务'
            : '已关闭全站 MCP 服务'
          : nextValue
            ? '已允许用户自助生成密钥'
            : '已关闭用户自助策略',
      );
      await loadAll(true);
    } finally {
      setSavingAdminKey(null);
    }
  };

  // ── 管理员吊销指定用户密钥 ──
  const handleConfirmAdminRevoke = async (entry: McpAdminUserEntry) => {
    if (!entry.user_id || revokingUserId !== null) return;
    const label = entry.display_name || entry.username || `用户 #${entry.user_id}`;
    setRevokingUserId(entry.user_id);
    try {
      const res = await mcpService.revokeUserToken(entry.user_id);
      if (!res.ok || !res.data) {
        toast.error(formatMcpError(res, '吊销用户密钥失败'));
        return;
      }
      const updated = res.data;
      setAdminUsers((prev) =>
        prev.map((u) => (u.user_id === updated.user_id ? updated : u)),
      );
      setConfirmAdminRevokeUserId(null);
      if (authStatus?.user?.id === entry.user_id) {
        setOneTimeToken(null);
        await loadAll(true);
      }
      toast.success(`已吊销「${label}」的 MCP 密钥`);
    } finally {
      setRevokingUserId(null);
    }
  };

  // ── 原密钥原地修改权限：进入编辑或冲突后刷新最新权限（不换密钥、不取回明文） ──
  const handleLoadScopesForEdit = async (isRefresh = false) => {
    if (loadingScopesEdit || savingScopesEdit || !personalStatus) return;
    if (!supportsTokenScopeEdit(personalStatus)) {
      toast.error('当前服务端版本不支持原密钥原地修改权限');
      return;
    }
    const blocked = getScopeEditBlockedReason(personalStatus, isAdmin);
    if (blocked) {
      toast.error(blocked);
      return;
    }

    const reqId = ++scopeReqIdRef.current;
    const expectedSession = activeSessionKeyRef.current;
    setLoadingScopesEdit(true);
    try {
      const res = await mcpService.getPersonalTokenScopes();
      if (
        !mountedRef.current ||
        reqId !== scopeReqIdRef.current ||
        activeSessionKeyRef.current !== expectedSession
      ) {
        return;
      }
      if (!res.ok || !res.data) {
        toast.error(formatMcpError(res, '读取密钥权限失败'));
        if (res.code === 40481) {
          setPanelMode('overview');
          setEditRevision(null);
          setEditConflictMessage(null);
        }
        await loadAll(true);
        return;
      }

      const draft = buildScopeEditDraft(res.data, vaultUnlocked);
      setPersonalStatus(res.data.personal_status);
      setEditRevision(draft.revision);
      setEditAvailableScopes(draft.availableScopes);
      setEditPreserveExistingFavorites(draft.preserveExistingPrivateFavorites);
      setSelectedScopes(draft.selectedScopes);
      setEditConflictMessage(null);
      setConfirmRevokeOpen(false);
      setConfirmRotateOpen(false);
      setConfirmEnableIssueOpen(false);
      setPanelMode('edit_scopes');
      if (isRefresh) {
        toast.success('已刷新最新密钥权限，请确认勾选后再保存');
      }
    } finally {
      if (mountedRef.current && reqId === scopeReqIdRef.current) {
        setLoadingScopesEdit(false);
      }
    }
  };

  // ── 原密钥原地保存权限（只调用 PATCH /v1/mcp/me/token/scopes，绝不轮换或暴露密钥） ──
  const handleSaveScopesEdit = async () => {
    if (savingScopesEdit || loadingScopesEdit || !editRevision || editConflictMessage) return;

    const payload = buildScopeEditPayload(
      {
        selectedScopes,
        availableScopes: editAvailableScopes,
        preserveExistingPrivateFavorites: editPreserveExistingFavorites,
        revision: editRevision,
      },
      vaultUnlocked,
    );

    const reqId = ++scopeReqIdRef.current;
    const expectedSession = activeSessionKeyRef.current;
    setSavingScopesEdit(true);
    try {
      const res = await mcpService.updatePersonalTokenScopes(payload);
      if (
        !mountedRef.current ||
        reqId !== scopeReqIdRef.current ||
        activeSessionKeyRef.current !== expectedSession
      ) {
        return;
      }
      if (!res.ok || !res.data) {
        if (isScopeEditConflictError(res)) {
          const msg = formatMcpError(res);
          setEditConflictMessage(msg);
          toast.error(msg);
          return;
        }
        toast.error(formatMcpError(res, '保存密钥权限失败'));
        if (res.code === 40481) {
          setPanelMode('overview');
          setEditRevision(null);
          setEditConflictMessage(null);
          await loadAll(true);
        } else if (res.code === 40310 || res.code === 40380 || res.code === 40381) {
          await loadAll(true);
        }
        return;
      }

      setPersonalStatus(res.data.personal_status);
      setEditRevision(res.data.revision);
      setEditAvailableScopes(res.data.available_scopes);
      setEditPreserveExistingFavorites(res.data.scopes.includes('private_favorites'));
      setEditConflictMessage(null);
      setPanelMode('overview');
      toast.success('已保存密钥权限（原密钥保持不变，现有连接无需更换密钥）');
      if (isAdmin && isMultiUser) {
        const usersRes = await mcpService.listAdminUsers();
        if (usersRes.ok && usersRes.data) {
          setAdminUsers(usersRes.data.items || []);
        }
      }
    } finally {
      if (mountedRef.current && reqId === scopeReqIdRef.current) {
        setSavingScopesEdit(false);
      }
    }
  };

  const handleEnterRotate = () => {
    if (!personalStatus) return;
    const currentGranted = personalStatus.token?.scopes ?? [];
    const nextScopes =
      currentGranted.length > 0
        ? normalizeSelectedScopes(currentGranted, availableScopeSet, vaultUnlocked)
        : getDefaultSelectedScopes(availableScopeSet);
    setSelectedScopes(nextScopes);
    setConfirmRevokeOpen(false);
    setConfirmRotateOpen(false);
    setConfirmEnableIssueOpen(false);
    setEditConflictMessage(null);
    setPanelMode('rotate');
  };

  const endpointUrl = useMemo(
    () => deriveMcpEndpointUrl(personalStatus?.endpoint_url),
    [personalStatus?.endpoint_url],
  );

  // 严禁在无明文密钥时构建含占位符的配置
  const clientConfigJson = useMemo(() => {
    const cfg = buildMcpClientConfig(endpointUrl, oneTimeToken);
    return cfg ? JSON.stringify(cfg, null, 2) : null;
  }, [endpointUrl, oneTimeToken]);

  const tokenCopyState = useMemo(
    () => getTokenCopyState(personalStatus),
    [personalStatus],
  );

  const issueBlockedReason = useMemo(
    () => getIssueBlockedReason(personalStatus, isAdmin),
    [personalStatus, isAdmin],
  );

  const hasToken = !!personalStatus?.token;
  const isEditScopesMode = hasToken && panelMode === 'edit_scopes';
  const isRotateMode = hasToken && panelMode === 'rotate';
  const activeAvailableScopeSet = isEditScopesMode ? editAvailableScopeSet : availableScopeSet;

  const personalScopeDefs = useMemo(
    () =>
      MCP_SCOPE_DEFINITIONS.filter(
        (def) =>
          def.section === 'personal' &&
          (!supportsScoped || activeAvailableScopeSet.has(def.key)),
      ),
    [supportsScoped, activeAvailableScopeSet],
  );

  const vaultScopeDef = useMemo(
    () =>
      MCP_SCOPE_DEFINITIONS.find(
        (def) =>
          def.section === 'vault' &&
          (!supportsScoped || activeAvailableScopeSet.has(def.key)),
      ) ?? null,
    [supportsScoped, activeAvailableScopeSet],
  );

  const adminScopeDefs = useMemo(() => {
    if (!isAdmin) return [];
    if (!supportsScoped) return [];
    return MCP_SCOPE_DEFINITIONS.filter(
      (def) => def.section === 'admin' && activeAvailableScopeSet.has(def.key),
    );
  }, [isAdmin, supportsScoped, activeAvailableScopeSet]);

  const unrecognizedSelectedScopes = useMemo(
    () => getUnrecognizedScopes(selectedScopes),
    [selectedScopes],
  );

  const grantedScopeLabels = useMemo(
    () => resolveGrantedScopeLabels(personalStatus?.token),
    [personalStatus?.token],
  );

  // 工具目录（折叠次要区）
  const accessibleTools = useMemo(
    () => getAccessibleMcpTools({ isAdmin, mode }),
    [isAdmin, mode],
  );

  const grantedToolCount = useMemo(() => {
    if (!personalStatus?.token) return 0;
    return accessibleTools.filter(
      (tool) => getMcpToolGrantStatus(tool.name, personalStatus.token?.scopes) === 'granted',
    ).length;
  }, [accessibleTools, personalStatus?.token]);

  const categoryCounts = useMemo(() => {
    const counts: Record<string, number> = { all: accessibleTools.length };
    for (const cat of MCP_TOOL_CATEGORIES) counts[cat.id] = 0;
    for (const tool of accessibleTools) counts[tool.category] = (counts[tool.category] || 0) + 1;
    return counts;
  }, [accessibleTools]);

  const visibleCategories = useMemo(
    () => MCP_TOOL_CATEGORIES.filter((cat) => (categoryCounts[cat.id] || 0) > 0),
    [categoryCounts],
  );

  const filteredTools = useMemo(() => {
    const q = toolKeyword.trim().toLowerCase();
    return accessibleTools.filter((tool) => {
      if (selectedCategory !== 'all' && tool.category !== selectedCategory) return false;
      if (!q) return true;
      const catLabel = MCP_TOOL_CATEGORIES.find((c) => c.id === tool.category)?.label || '';
      const accessLabel = MCP_TOOL_ACCESS_META[tool.access].label;
      return (
        tool.name.toLowerCase().includes(q) ||
        tool.descriptionZh.toLowerCase().includes(q) ||
        catLabel.toLowerCase().includes(q) ||
        accessLabel.toLowerCase().includes(q)
      );
    });
  }, [accessibleTools, selectedCategory, toolKeyword]);

  const globalEnabled = personalStatus?.global_enabled ?? adminConfig?.enabled ?? false;
  const allowSelfService =
    personalStatus?.allow_user_self_service ?? adminConfig?.allow_user_self_service ?? true;

  const showScopeFormView = !hasToken || isEditScopesMode || isRotateMode;
  const requiredAdminPatch = useMemo(
    () => getRequiredAdminPolicyPatch(personalStatus, isAdmin),
    [personalStatus, isAdmin],
  );
  const canEnableAndIssue =
    !issuingToken && savingAdminKey === null && supportsScoped && requiredAdminPatch !== null;
  const canDirectIssue =
    !issuingToken && savingAdminKey === null && supportsScoped && !issueBlockedReason;
  const canSaveScopesEdit =
    isEditScopesMode &&
    !savingScopesEdit &&
    !loadingScopesEdit &&
    !editConflictMessage &&
    !!editRevision &&
    !scopeEditBlockedReason;
  const adminEnableImpact = useMemo(
    () =>
      requiredAdminPatch
        ? buildAdminEnableImpactSummary(requiredAdminPatch, {
            isRotate: hasToken,
            selectedCount: selectedScopes.length,
          })
        : null,
    [requiredAdminPatch, hasToken, selectedScopes.length],
  );

  // 若全站策略已恢复允许或离开生成/轮换视图，自动收起确认条
  useEffect(() => {
    if (!requiredAdminPatch || !showScopeFormView || isEditScopesMode) {
      setConfirmEnableIssueOpen(false);
    }
    if (!isRotateMode) {
      setConfirmRotateOpen(false);
    }
  }, [requiredAdminPatch, showScopeFormView, isEditScopesMode, isRotateMode]);

  const renderScopeRow = (def: McpScopeDefinition) => {
    const checked = selectedScopes.includes(def.key);
    const isVaultRow = def.requiresVaultUnlock;
    const preserveExistingFavorites = isEditScopesMode && editPreserveExistingFavorites;
    const locked = isVaultRow && !vaultUnlocked && !preserveExistingFavorites;
    const busy = issuingToken || savingScopesEdit || loadingScopesEdit;
    const disabled = !supportsScoped || locked || busy || (isEditScopesMode && !!editConflictMessage);
    const toggleOpts = isEditScopesMode
      ? { preserveExistingPrivateFavorites: editPreserveExistingFavorites }
      : undefined;

    const rowBorderClass = locked
      ? 'bg-[#f5b942]/[0.03] border-[#f5b942]/25 border-l-2 border-l-[#f5b942]'
      : checked
        ? 'bg-primary/[0.055] border-primary/25 border-l-2 border-l-primary'
        : def.adminOnly
          ? 'bg-white/[0.02] border-white/[0.08] border-l-2 border-l-white/15 hover:border-white/20'
          : 'bg-white/[0.02] border-white/[0.07] border-l-2 border-l-transparent hover:border-white/15';

    return (
      <div
        key={def.key}
        className={`flex items-start sm:items-center gap-3 px-3.5 py-2.5 border transition-colors ${rowBorderClass} ${
          disabled ? 'opacity-85' : 'cursor-pointer'
        }`}
        onClick={() => {
          if (disabled) return;
          setSelectedScopes((prev) =>
            toggleScopeSelection(prev, def.key, activeAvailableScopeSet, vaultUnlocked, toggleOpts),
          );
        }}
        role="checkbox"
        aria-checked={checked}
        aria-disabled={disabled}
        tabIndex={disabled ? -1 : 0}
        onKeyDown={(e) => {
          if (disabled) return;
          if (e.key === ' ' || e.key === 'Enter') {
            e.preventDefault();
            setSelectedScopes((prev) =>
              toggleScopeSelection(prev, def.key, activeAvailableScopeSet, vaultUnlocked, toggleOpts),
            );
          }
        }}
      >
        <span
          className={`w-4 h-4 mt-0.5 sm:mt-0 border flex items-center justify-center shrink-0 transition-colors ${
            locked
              ? 'border-[#f5b942]/40 bg-[#f5b942]/10 text-[#f5b942]'
              : checked
                ? 'border-primary bg-primary text-[#031015] shadow-[0_0_8px_rgba(0,243,255,0.35)]'
                : 'border-white/20 bg-[#070910]'
          }`}
          aria-hidden="true"
        >
          {locked ? <Lock size={10} /> : checked ? <Check size={11} strokeWidth={3} /> : null}
        </span>

        <div className="flex-1 min-w-0">
          <div className="flex flex-wrap items-center gap-2 text-[13.5px] font-semibold">
            <span className={locked ? 'text-gray-300' : 'text-white'}>{def.label}</span>
            {locked && (
              <span className="px-1.5 py-0.5 text-[11px] font-semibold border border-[#f5b942]/35 bg-[#f5b942]/10 text-[#f5b942]">
                未解锁
              </span>
            )}
            {isVaultRow && !vaultUnlocked && preserveExistingFavorites && checked && (
              <span className="px-1.5 py-0.5 text-[11px] font-semibold border border-primary/35 bg-primary/10 text-primary">
                已授保留
              </span>
            )}
            {def.sensitiveTag && (
              <span
                className={`px-1.5 py-0.5 text-[11px] font-semibold border ${
                  def.key === 'user_manage'
                    ? 'border-[#ff4769]/40 bg-[#ff4769]/10 text-[#ff4769]'
                    : 'border-white/15 bg-white/5 text-gray-300'
                }`}
              >
                {def.sensitiveTag}
              </span>
            )}
          </div>
          <div className="mt-0.5 text-xs text-gray-400">{def.description}</div>
          {def.toolNames && def.toolNames.length > 0 && (
            <div className="mt-1.5 flex flex-wrap items-center gap-1.5">
              <span className="text-[11px] text-gray-500">对应工具：</span>
              {def.toolNames.map((toolName) => (
                <code
                  key={toolName}
                  className="px-1.5 py-0.5 text-[11px] font-mono border border-white/10 bg-black/50 text-cyan-300"
                >
                  {toolName}
                </code>
              ))}
            </div>
          )}
        </div>

        {locked && onNavigateToVault && (
          <button
            type="button"
            onClick={(e) => {
              e.stopPropagation();
              onNavigateToVault();
            }}
            className="px-2.5 py-1 text-xs font-semibold text-[#f5b942] border border-[#f5b942]/35 bg-[#f5b942]/10 hover:bg-[#f5b942]/20 transition-colors shrink-0"
          >
            去解锁
          </button>
        )}
      </div>
    );
  };

  if (loading) {
    return (
      <div className="bg-[#0a0b13] border border-white/10 p-10 flex flex-col items-center justify-center gap-3 text-primary animate-in fade-in duration-200">
        <RefreshCw size={22} className="animate-spin" />
        <span className="text-xs tracking-widest">正在加载 MCP 服务状态…</span>
      </div>
    );
  }

  if (loadError) {
    return (
      <div className="bg-[#0a0b13] border border-red-500/30 p-6 space-y-4 animate-in fade-in duration-200">
        <div className="flex items-center gap-2.5 text-red-400 font-bold text-sm">
          <AlertTriangle size={18} />
          <span>无法加载 MCP 服务配置</span>
        </div>
        <p className="text-sm text-gray-300">{loadError}</p>
        <button
          type="button"
          onClick={() => void loadAll(false)}
          className="px-4 py-2 text-xs font-bold border border-primary text-primary hover:bg-primary hover:text-black transition-colors inline-flex items-center gap-2"
        >
          <RefreshCw size={14} /> 重新加载
        </button>
      </div>
    );
  }

  const activeBadge = (() => {
    if (!personalStatus) return { label: '未知', cls: 'border-white/15 bg-white/5 text-gray-400' };
    if (personalStatus.effective_enabled) {
      return { label: '运行中', cls: 'border-primary/40 bg-primary/10 text-primary' };
    }
    if (!personalStatus.global_enabled) {
      return { label: '全站已关闭', cls: 'border-[#ff4769]/40 bg-[#ff4769]/10 text-[#ff4769]' };
    }
    if (!personalStatus.enabled) {
      return { label: '已暂停', cls: 'border-[#f5b942]/40 bg-[#f5b942]/10 text-[#f5b942]' };
    }
    return { label: '未启用', cls: 'border-white/15 bg-white/5 text-gray-300' };
  })();

  return (
    <div className="space-y-4 animate-in slide-in-from-right-4 fade-in duration-300">
      {/* 主单列原生控制台（生成前 / 生成后原位切换） */}
      <div className="tech-border bg-[#0a0b13] border border-white/10 shadow-[0_20px_48px_rgba(0,0,0,0.48)]">
        {/* 顶部轻量服务地址栏（两态常驻锚定） */}
        <div className="flex flex-wrap sm:flex-nowrap items-center gap-2.5 px-4 sm:px-5 py-3 bg-black/40 border-b border-white/10">
          <span className="text-xs text-gray-400 whitespace-nowrap">服务地址</span>
          <code className="flex-1 min-w-0 font-mono text-xs text-gray-200 truncate" title={endpointUrl}>
            {endpointUrl}
          </code>
          <button
            type="button"
            onClick={() => void copyText(endpointUrl, 'endpoint', '服务地址已复制')}
            className="inline-flex items-center gap-1.5 px-2.5 py-1 text-xs font-semibold text-primary border border-primary/40 bg-primary/5 hover:bg-primary/15 transition-colors whitespace-nowrap shrink-0"
          >
            {copiedKey === 'endpoint' ? <Check size={12} /> : <Copy size={12} />}
            <span>{copiedKey === 'endpoint' ? '已复制' : '复制'}</span>
          </button>
        </div>
        {renderManualCopy('endpoint', '服务地址', endpointUrl)}

        {showScopeFormView ? (
          <>
            {/* 生成前 / 原地修改权限 / 重新生成视图 */}
            <div className="p-4 sm:p-5 space-y-5">
              <div className="flex flex-wrap items-center justify-between gap-2">
                <div className="flex flex-wrap items-center gap-2">
                  <h2 className="inline-flex items-center gap-2 text-[17px] font-bold text-white tracking-wide">
                    {isEditScopesMode ? (
                      <SlidersHorizontal size={18} className="text-primary shrink-0" />
                    ) : (
                      <KeyRound size={18} className="text-primary shrink-0" />
                    )}
                    <span>
                      {isEditScopesMode
                        ? '修改密钥权限'
                        : isRotateMode
                          ? '重新生成密钥'
                          : '生成密钥'}
                    </span>
                  </h2>
                  {isEditScopesMode && (
                    <span className="px-2 py-0.5 text-[11px] font-semibold border border-primary/35 bg-primary/10 text-primary">
                      保留原密钥 · 不更换密钥
                    </span>
                  )}
                </div>
                {(isEditScopesMode || isRotateMode) && (
                  <button
                    type="button"
                    disabled={savingScopesEdit || issuingToken}
                    onClick={() => {
                      setConfirmEnableIssueOpen(false);
                      setConfirmRotateOpen(false);
                      setEditConflictMessage(null);
                      setPanelMode('overview');
                    }}
                    className="px-2.5 py-1 text-xs border border-white/15 text-gray-300 hover:text-white hover:bg-white/5 transition-colors disabled:opacity-50"
                  >
                    返回
                  </button>
                )}
              </div>

              {/* 原地改权并发版本冲突提示 + 刷新按钮 */}
              {isEditScopesMode && editConflictMessage && (
                <div className="flex flex-wrap items-center justify-between gap-3 px-3.5 py-3 border border-[#f5b942]/45 border-l-2 border-l-[#f5b942] bg-[#f5b942]/10 text-xs text-[#fde6b0]">
                  <div className="flex items-start gap-2 min-w-0 flex-1">
                    <AlertTriangle size={15} className="text-[#f5b942] shrink-0 mt-0.5" />
                    <span className="leading-relaxed">{editConflictMessage}</span>
                  </div>
                  <button
                    type="button"
                    disabled={loadingScopesEdit}
                    onClick={() => void handleLoadScopesForEdit(true)}
                    className="inline-flex items-center gap-1.5 px-3 py-1.5 text-xs font-bold bg-[#f5b942] text-[#031015] hover:brightness-110 transition-all shrink-0 disabled:opacity-50"
                  >
                    <RefreshCw size={12} className={loadingScopesEdit ? 'animate-spin' : ''} />
                    <span>{loadingScopesEdit ? '刷新中…' : '刷新最新权限'}</span>
                  </button>
                </div>
              )}

              {/* 旧版密钥原地改权说明 */}
              {isEditScopesMode && personalStatus?.token?.legacy && (
                <div className="flex items-start gap-2 px-3.5 py-2.5 border border-primary/25 border-l-2 border-l-primary bg-primary/5 text-xs text-gray-200 leading-relaxed">
                  <AlertCircle size={15} className="text-primary shrink-0 mt-0.5" />
                  <span>
                    当前为旧版密钥，已按现有有效权限回显。保存权限变更后将转为明确授权且保留原密钥与已连接会话（不返回明文）。
                  </span>
                </div>
              )}

              {/* 策略受阻 / 旧服务端禁止降级提示 */}
              {!isEditScopesMode && issueBlockedReason && (
                <div
                  className={`flex items-start gap-2.5 px-3.5 py-2.5 border border-l-2 text-xs leading-relaxed ${
                    !supportsScoped || !globalEnabled
                      ? 'border-[#ff4769]/40 border-l-[#ff4769] bg-[#ff4769]/10 text-[#ffd0d8]'
                      : 'border-[#f5b942]/35 border-l-[#f5b942] bg-[#f5b942]/10 text-[#fde6b0]'
                  }`}
                >
                  <AlertCircle size={15} className="shrink-0 mt-0.5" />
                  <span>
                    {issueBlockedReason}
                    {canEnableAndIssue ? ' 点击下方「开启并生成」确认后可同步开启并签发。' : ''}
                  </span>
                </div>
              )}

              {isEditScopesMode && scopeEditBlockedReason && (
                <div className="flex items-start gap-2.5 px-3.5 py-2.5 border border-[#ff4769]/40 border-l-2 border-l-[#ff4769] bg-[#ff4769]/10 text-[#ffd0d8] text-xs leading-relaxed">
                  <AlertCircle size={15} className="shrink-0 mt-0.5" />
                  <span>{scopeEditBlockedReason}</span>
                </div>
              )}

              {/* 分区一：我的片库与播放 */}
              <div className="space-y-2">
                <div className="flex items-center justify-between gap-2 pb-1 border-b border-white/[0.06]">
                  <span className="text-xs font-bold text-gray-300 tracking-wide">我的片库与播放</span>
                  <span className="text-[11.5px] text-gray-500">仅限本人账号</span>
                </div>
                <div className="space-y-1.5">
                  {personalScopeDefs.map(renderScopeRow)}
                </div>
              </div>

              {/* 分区二：私密收藏 */}
              {vaultScopeDef && (
                <div className="space-y-2">
                  <div className="flex items-center justify-between gap-2 pb-1 border-b border-white/[0.06]">
                    <span className="text-xs font-bold text-gray-300 tracking-wide">私密收藏</span>
                    <span className="text-[11.5px] text-gray-500">独立授权 · 不跨账号</span>
                  </div>
                  <div className="space-y-1.5">
                    {renderScopeRow(vaultScopeDef)}
                  </div>
                </div>
              )}

              {/* 分区三：管理员权限（仅管理员且后端返回对应权限时显示） */}
              {adminScopeDefs.length > 0 && (
                <div className="space-y-2">
                  <div className="flex items-center justify-between gap-2 pb-1 border-b border-white/[0.06]">
                    <span className="text-xs font-bold text-gray-300 tracking-wide">管理员权限</span>
                    <span className="text-[11.5px] text-gray-500">仅管理员可见 · 默认不选</span>
                  </div>
                  <div className="space-y-1.5">
                    {adminScopeDefs.map(renderScopeRow)}
                  </div>
                </div>
              )}

              {/* 未识别已授权项（保存时原样保留） */}
              {isEditScopesMode && unrecognizedSelectedScopes.length > 0 && (
                <div className="space-y-2">
                  <div className="flex items-center justify-between gap-2 pb-1 border-b border-white/[0.06]">
                    <span className="text-xs font-bold text-gray-300 tracking-wide">其他已授权项</span>
                    <span className="text-[11.5px] text-gray-500">未识别项 · 保存时原样保留</span>
                  </div>
                  <div className="flex flex-wrap gap-1.5 px-3 py-2.5 bg-white/[0.02] border border-white/10">
                    {unrecognizedSelectedScopes.map((scope) => (
                      <code
                        key={scope}
                        className="px-2 py-0.5 text-[11px] font-mono border border-primary/30 bg-primary/10 text-primary"
                      >
                        {scope}
                      </code>
                    ))}
                  </div>
                </div>
              )}
            </div>

            {/* 底部操作条：原地保存权限 / 独立二次确认重新生成 / 管理员原位开启确认 */}
            <div className="px-4 sm:px-5 py-3.5 bg-black/35 border-t border-white/10 space-y-3">
              <div className="flex flex-wrap items-center justify-between gap-3">
                <div className="text-xs text-gray-300 space-y-0.5">
                  <div>
                    已选 <strong className="text-primary font-bold">{selectedScopes.length}</strong> 项权限
                    {isEditScopesMode ? (
                      <span className="text-primary/90"> · 仅更新权限，原密钥保持不变</span>
                    ) : isRotateMode ? (
                      <span className="text-[#f5b942]"> · 重新生成将使旧密钥立即失效</span>
                    ) : null}
                  </div>
                  {selectedScopes.length === 0 && (
                    <div className="text-[11.5px] text-[#f5b942]">
                      未勾选任何权限时，该密钥将无法调用任何工具。
                    </div>
                  )}
                </div>

                {isEditScopesMode ? (
                  <button
                    type="button"
                    disabled={!canSaveScopesEdit}
                    onClick={() => void handleSaveScopesEdit()}
                    style={canSaveScopesEdit ? CHAMFER_PRIMARY_STYLE : undefined}
                    className={`inline-flex items-center justify-center gap-2 px-5 py-2.5 text-sm font-bold tracking-wide transition-all ${
                      canSaveScopesEdit
                        ? 'bg-primary text-[#031015] shadow-[0_0_18px_rgba(0,243,255,0.28)] hover:brightness-110'
                        : 'bg-white/5 border border-white/10 text-gray-500 cursor-not-allowed'
                    }`}
                  >
                    {savingScopesEdit ? (
                      <RefreshCw size={15} className="animate-spin" />
                    ) : (
                      <Check size={15} />
                    )}
                    <span>{savingScopesEdit ? '保存中…' : '保存权限'}</span>
                  </button>
                ) : canEnableAndIssue ? (
                  <button
                    type="button"
                    disabled={issuingToken || savingAdminKey !== null}
                    onClick={() => setConfirmEnableIssueOpen((prev) => !prev)}
                    style={CHAMFER_PRIMARY_STYLE}
                    className="inline-flex items-center justify-center gap-2 px-5 py-2.5 text-sm font-bold tracking-wide bg-primary text-[#031015] shadow-[0_0_18px_rgba(0,243,255,0.28)] hover:brightness-110 transition-all disabled:opacity-50"
                  >
                    {issuingToken ? (
                      <RefreshCw size={15} className="animate-spin" />
                    ) : (
                      <KeyRound size={15} />
                    )}
                    <span>
                      {issuingToken
                        ? '处理中…'
                        : isRotateMode
                          ? '开启并重新生成'
                          : '开启并生成'}
                    </span>
                  </button>
                ) : isRotateMode ? (
                  <button
                    type="button"
                    disabled={!canDirectIssue}
                    onClick={() => setConfirmRotateOpen((prev) => !prev)}
                    style={canDirectIssue ? CHAMFER_PRIMARY_STYLE : undefined}
                    className={`inline-flex items-center justify-center gap-2 px-5 py-2.5 text-sm font-bold tracking-wide transition-all ${
                      canDirectIssue
                        ? 'bg-primary text-[#031015] shadow-[0_0_18px_rgba(0,243,255,0.28)] hover:brightness-110'
                        : 'bg-white/5 border border-white/10 text-gray-500 cursor-not-allowed'
                    }`}
                  >
                    {issuingToken ? (
                      <RefreshCw size={15} className="animate-spin" />
                    ) : (
                      <RotateCw size={15} />
                    )}
                    <span>{issuingToken ? '生成中…' : '重新生成密钥'}</span>
                  </button>
                ) : (
                  <button
                    type="button"
                    disabled={!canDirectIssue}
                    onClick={() => void handleIssueToken()}
                    style={canDirectIssue ? CHAMFER_PRIMARY_STYLE : undefined}
                    className={`inline-flex items-center justify-center gap-2 px-5 py-2.5 text-sm font-bold tracking-wide transition-all ${
                      canDirectIssue
                        ? 'bg-primary text-[#031015] shadow-[0_0_18px_rgba(0,243,255,0.28)] hover:brightness-110'
                        : 'bg-white/5 border border-white/10 text-gray-500 cursor-not-allowed'
                    }`}
                  >
                    {issuingToken ? (
                      <RefreshCw size={15} className="animate-spin" />
                    ) : (
                      <KeyRound size={15} />
                    )}
                    <span>{issuingToken ? '生成中…' : '生成密钥'}</span>
                  </button>
                )}
              </div>

              {/* 重新生成独立二次确认条 */}
              {isRotateMode && confirmRotateOpen && !canEnableAndIssue && (
                <div className="px-3.5 py-3 border border-[#ff4769]/40 border-l-2 border-l-[#ff4769] bg-[#ff4769]/10 space-y-2.5 text-xs text-[#ffd0d8]">
                  <div className="font-bold text-white">确认重新生成个人 MCP 密钥？</div>
                  <ul className="list-disc pl-4 space-y-1 text-[#ffd0d8]/90 leading-relaxed">
                    <li>重新生成将签发一把全新密钥，旧密钥与所有已连接客户端会话将立即失效。</li>
                    {canEditTokenScopes && (
                      <li>如仅需增删权限且希望保留原密钥，请返回使用「修改权限」。</li>
                    )}
                    {selectedScopes.length === 0 && (
                      <li>当前未勾选任何权限，签发出的新密钥将不具备任何工具调用权限。</li>
                    )}
                  </ul>
                  <div className="flex flex-wrap items-center justify-end gap-2 pt-1">
                    <button
                      type="button"
                      disabled={issuingToken}
                      onClick={() => setConfirmRotateOpen(false)}
                      className="px-3 py-1.5 border border-white/15 bg-white/5 text-gray-200 hover:bg-white/10 transition-colors"
                    >
                      取消
                    </button>
                    <button
                      type="button"
                      disabled={issuingToken}
                      onClick={() => void handleIssueToken()}
                      className="px-3.5 py-1.5 bg-[#ff4769] text-white font-bold hover:brightness-110 transition-all inline-flex items-center gap-1.5 disabled:opacity-50"
                    >
                      {issuingToken && <RefreshCw size={12} className="animate-spin" />}
                      <span>确认重新生成</span>
                    </button>
                  </div>
                </div>
              )}

              {!isEditScopesMode && confirmEnableIssueOpen && adminEnableImpact && (
                <div className="px-3.5 py-3 border border-[#f5b942]/40 border-l-2 border-l-[#f5b942] bg-[#f5b942]/10 space-y-2.5 text-xs text-[#fde6b0]">
                  <div className="font-bold text-white">
                    确认开启以下全站策略并签发密钥：{adminEnableImpact.switchLabels.join('、')}
                  </div>
                  <ul className="list-disc pl-4 space-y-1 text-[#fde6b0]/90 leading-relaxed">
                    {adminEnableImpact.impactLines.map((line) => (
                      <li key={line}>{line}</li>
                    ))}
                  </ul>
                  <div className="flex flex-wrap items-center justify-end gap-2 pt-1">
                    <button
                      type="button"
                      disabled={issuingToken}
                      onClick={() => setConfirmEnableIssueOpen(false)}
                      className="px-3 py-1.5 border border-white/15 bg-white/5 text-gray-200 hover:bg-white/10 transition-colors"
                    >
                      取消
                    </button>
                    <button
                      type="button"
                      disabled={issuingToken}
                      onClick={() => void handleConfirmEnableAndIssue()}
                      className="px-3.5 py-1.5 bg-primary text-[#031015] font-bold hover:brightness-110 transition-all inline-flex items-center gap-1.5 disabled:opacity-50"
                    >
                      {issuingToken && <RefreshCw size={12} className="animate-spin" />}
                      <span>{isRotateMode ? '确认开启并重新生成' : '确认开启并生成'}</span>
                    </button>
                  </div>
                </div>
              )}
            </div>
          </>
        ) : (
          /* 生成后原位视图 */
          <div className="p-4 sm:p-5 space-y-4">
            <div className="flex flex-wrap items-center justify-between gap-2">
              <h2 className="inline-flex items-center gap-2 text-[17px] font-bold text-white tracking-wide">
                <ShieldCheck size={18} className="text-primary shrink-0" />
                <span>{personalStatus?.enabled ? '个人密钥已生效' : '个人密钥已暂停'}</span>
              </h2>
              <div className="flex items-center gap-2">
                {personalStatus?.token?.legacy && (
                  <span className="px-2 py-0.5 text-[11px] font-semibold border border-[#f5b942]/35 bg-[#f5b942]/10 text-[#f5b942]">
                    旧版密钥
                  </span>
                )}
                <span className={`px-2 py-0.5 text-[11px] font-semibold border ${activeBadge.cls}`}>
                  {activeBadge.label}
                </span>
              </div>
            </div>

            {/* 密钥默认掩码展示板（点击复制时按需取回原密钥，不暴露明文且不影响现有连接） */}
            <div className="px-4 py-3.5 bg-[#04060b] border border-white/15 border-l-[3px] border-l-primary/70 space-y-2">
              <div className="flex flex-wrap items-center justify-between gap-2">
                <span className="text-[11.5px] text-gray-400">个人密钥（默认掩码保护）</span>
                <span className="text-[11px] text-gray-500">
                  最近调用：{formatDateTime(personalStatus?.token?.last_used_at)}
                </span>
              </div>
              <code className="block font-mono text-[13.5px] text-primary break-all">
                {personalStatus?.token?.masked}
              </code>
              <div className="text-[11.5px] text-gray-500">
                签发于 {formatDateTime(personalStatus?.token?.created_at)}
                {tokenCopyState.canFetchCopy
                  ? ' · 可随时重复复制原密钥与完整配置，不影响现有连接'
                  : ''}
              </div>
            </div>

            {/* 不可重复复制时的准确说明（旧服务端 / 本地模式 / 仅存摘要旧密钥 / 停用态） */}
            {tokenCopyState.notice && (
              <div className="flex items-start gap-2 px-3 py-2.5 border border-[#f5b942]/35 border-l-2 border-l-[#f5b942] bg-[#f5b942]/10 text-[#fde6b0] text-xs leading-relaxed">
                <AlertCircle size={15} className="text-[#f5b942] shrink-0 mt-0.5" />
                <span>
                  {tokenCopyState.notice}
                  {oneTimeToken ? ' 本次刚生成的密钥在离开本页前仍可直接复制。' : ''}
                </span>
              </div>
            )}

            {/* 真实已授权范围 */}
            <div className="flex flex-wrap items-center gap-1.5 text-xs text-gray-400">
              <span>已授权限：</span>
              {grantedScopeLabels.length > 0 ? (
                grantedScopeLabels.map((label) => (
                  <span
                    key={label}
                    className="px-2 py-0.5 text-[11px] font-semibold border border-primary/35 bg-primary/10 text-primary"
                  >
                    {label}
                  </span>
                ))
              ) : (
                <span className="px-2 py-0.5 text-[11px] border border-white/15 bg-white/5 text-gray-400">
                  无工具权限
                </span>
              )}
            </div>

            {personalStatus?.token?.legacy && (
              <div className="text-xs text-[#f5b942]/90">
                {canEditTokenScopes
                  ? '此密钥沿用旧版个人基础权限；点击「修改权限」可在不更换密钥的前提下调整授权（首次保存变更后转为明确授权）。'
                  : '此密钥沿用旧版个人基础权限；如需调整权限或开启管理员操作，请主动重新生成（重新签发将使原连接失效）。'}
              </div>
            )}

            {/* 主操作行：复制密钥 / 复制完整配置 / 修改权限（原密钥原地改权） / 撤销密钥 */}
            <div className="flex flex-wrap gap-2.5 pt-1">
              {tokenCopyState.canFetchCopy || oneTimeToken ? (
                <>
                  <button
                    type="button"
                    disabled={copyingKey !== null}
                    onClick={() => void handleCopyTokenOrConfig('token')}
                    style={CHAMFER_PRIMARY_STYLE}
                    className="flex-1 min-w-[140px] inline-flex items-center justify-center gap-2 px-4 py-2.5 text-sm font-bold bg-primary text-[#031015] shadow-[0_0_18px_rgba(0,243,255,0.28)] hover:brightness-110 transition-all disabled:opacity-60"
                  >
                    {copyingKey === 'token' ? (
                      <RefreshCw size={15} className="animate-spin" />
                    ) : copiedKey === 'token' ? (
                      <Check size={15} />
                    ) : (
                      <Copy size={15} />
                    )}
                    <span>
                      {copyingKey === 'token'
                        ? '获取中…'
                        : copiedKey === 'token'
                          ? '已复制密钥'
                          : '复制密钥'}
                    </span>
                  </button>
                  <button
                    type="button"
                    disabled={copyingKey !== null}
                    onClick={() => void handleCopyTokenOrConfig('config')}
                    className="inline-flex items-center justify-center gap-2 px-4 py-2.5 text-sm font-bold border border-primary/40 bg-primary/10 text-primary hover:bg-primary/20 transition-colors disabled:opacity-60"
                  >
                    {copyingKey === 'config' ? (
                      <RefreshCw size={15} className="animate-spin" />
                    ) : copiedKey === 'config' ? (
                      <Check size={15} />
                    ) : (
                      <FileJson size={15} />
                    )}
                    <span>
                      {copyingKey === 'config'
                        ? '获取中…'
                        : copiedKey === 'config'
                          ? '已复制配置'
                          : '复制完整配置'}
                    </span>
                  </button>
                </>
              ) : null}

              {canEditTokenScopes && (
                <button
                  type="button"
                  disabled={loadingScopesEdit || !!scopeEditBlockedReason}
                  title={scopeEditBlockedReason ?? '不更换密钥，原地修改当前密钥权限'}
                  onClick={() => void handleLoadScopesForEdit(false)}
                  className={`inline-flex items-center justify-center gap-2 px-4 py-2.5 text-sm font-bold border transition-colors ${
                    !loadingScopesEdit && !scopeEditBlockedReason
                      ? 'border-primary/40 bg-primary/10 text-primary hover:bg-primary/20'
                      : 'border-white/10 bg-white/5 text-gray-500 cursor-not-allowed'
                  } ${!(tokenCopyState.canFetchCopy || oneTimeToken) ? 'flex-1 min-w-[160px]' : ''}`}
                >
                  {loadingScopesEdit ? (
                    <RefreshCw size={15} className="animate-spin" />
                  ) : (
                    <SlidersHorizontal size={15} />
                  )}
                  <span>{loadingScopesEdit ? '读取中…' : '修改权限'}</span>
                </button>
              )}

              {!(tokenCopyState.canFetchCopy || oneTimeToken) && !canEditTokenScopes && (
                <button
                  type="button"
                  disabled={!supportsScoped || (!canDirectIssue && !canEnableAndIssue)}
                  onClick={handleEnterRotate}
                  className={`flex-1 min-w-[160px] inline-flex items-center justify-center gap-2 px-4 py-2.5 text-sm font-bold border transition-colors ${
                    supportsScoped && (canDirectIssue || canEnableAndIssue)
                      ? 'border-primary/40 bg-primary/10 text-primary hover:bg-primary/20'
                      : 'border-white/10 bg-white/5 text-gray-500 cursor-not-allowed'
                  }`}
                >
                  <RotateCw size={15} />
                  <span>重新生成密钥</span>
                </button>
              )}

              <button
                type="button"
                disabled={revokingPersonal}
                onClick={() => setConfirmRevokeOpen((prev) => !prev)}
                className="inline-flex items-center justify-center gap-2 px-4 py-2.5 text-sm font-bold border border-[#ff4769]/40 bg-[#ff4769]/10 text-[#ff4769] hover:bg-[#ff4769]/20 transition-colors"
              >
                <Trash2 size={15} />
                <span>撤销密钥</span>
              </button>
            </div>

            {renderManualCopy('token', '个人密钥', oneTimeToken)}
            {renderManualCopy('config', '完整客户端配置', clientConfigJson)}

            {/* 撤销就地轻量确认条 */}
            {confirmRevokeOpen && (
              <div className="px-3.5 py-3 border border-[#ff4769]/40 border-l-2 border-l-[#ff4769] bg-[#ff4769]/10 flex flex-wrap items-center justify-between gap-3 text-xs text-[#ffd0d8]">
                <span>撤销后已接入的客户端将立即失效，确认撤销？</span>
                <div className="flex items-center gap-2 shrink-0">
                  <button
                    type="button"
                    disabled={revokingPersonal}
                    onClick={() => setConfirmRevokeOpen(false)}
                    className="px-3 py-1.5 border border-white/15 bg-white/5 text-gray-200 hover:bg-white/10 transition-colors"
                  >
                    取消
                  </button>
                  <button
                    type="button"
                    disabled={revokingPersonal}
                    onClick={() => void handleConfirmRevokePersonal()}
                    className="px-3 py-1.5 border border-[#ff4769] bg-[#ff4769] text-white font-bold hover:brightness-110 transition-all inline-flex items-center gap-1.5"
                  >
                    {revokingPersonal && <RefreshCw size={12} className="animate-spin" />}
                    <span>确认撤销</span>
                  </button>
                </div>
              </div>
            )}
          </div>
        )}
      </div>

      {/* 次要能力折叠区 1：更多个人操作（仅已有密钥时展示） */}
      {hasToken && (
        <details className="bg-[#0a0b13]/85 border border-white/10 group">
          <summary className="list-none cursor-pointer px-4 sm:px-5 py-3 flex items-center justify-between gap-3 select-none hover:bg-white/[0.02]">
            <span className="inline-flex items-center gap-2 text-xs font-bold text-gray-300">
              <SlidersHorizontal size={14} className="text-primary" />
              <span>更多操作</span>
              <span className="font-normal text-gray-500">暂停/恢复服务 · 修改权限 · 刷新状态</span>
            </span>
            <ChevronDown size={15} className="text-gray-400 transition-transform group-open:rotate-180" />
          </summary>
          <div className="px-4 sm:px-5 pb-4 pt-2 border-t border-white/[0.06] space-y-2.5">
            <div className="flex flex-wrap items-center justify-between gap-3 px-3.5 py-2.5 bg-black/35 border border-white/[0.07]">
              <div>
                <div className="text-xs font-semibold text-white">个人 MCP 访问开关</div>
                <div className="text-[11.5px] text-gray-400 mt-0.5">
                  暂停后会立即断开活跃会话但保留密钥，随时可重新开启。
                </div>
              </div>
              <button
                type="button"
                disabled={savingPersonal || (!personalStatus?.enabled && !!issueBlockedReason)}
                onClick={() => void handleTogglePersonal(!personalStatus?.enabled)}
                className={`px-3 py-1.5 text-xs font-bold border transition-colors ${
                  personalStatus?.enabled
                    ? 'border-[#f5b942]/40 bg-[#f5b942]/10 text-[#f5b942] hover:bg-[#f5b942]/20'
                    : 'border-primary/40 bg-primary/10 text-primary hover:bg-primary/20'
                } disabled:opacity-40 disabled:cursor-not-allowed`}
              >
                {savingPersonal ? '处理中…' : personalStatus?.enabled ? '暂停访问' : '恢复访问'}
              </button>
            </div>

            <div className="flex flex-wrap items-center justify-between gap-2 pt-1">
              <div className="flex flex-wrap items-center gap-2">
                {canEditTokenScopes && (
                  <button
                    type="button"
                    disabled={loadingScopesEdit || !!scopeEditBlockedReason}
                    onClick={() => void handleLoadScopesForEdit(false)}
                    className="inline-flex items-center gap-1.5 px-3 py-1.5 text-xs border border-primary/35 text-primary hover:bg-primary/10 transition-colors disabled:opacity-40 disabled:cursor-not-allowed"
                  >
                    <SlidersHorizontal size={12} /> 修改权限（保留原密钥）
                  </button>
                )}
                {supportsScoped && (canDirectIssue || canEnableAndIssue) && (
                  <button
                    type="button"
                    onClick={handleEnterRotate}
                    className="inline-flex items-center gap-1.5 px-3 py-1.5 text-xs border border-white/15 text-gray-300 hover:text-white hover:bg-white/5 transition-colors"
                  >
                    <RotateCw size={12} /> 重新生成密钥（更换密钥）
                  </button>
                )}
              </div>
              <button
                type="button"
                disabled={refreshing}
                onClick={() => void loadAll(true)}
                className="inline-flex items-center gap-1.5 px-3 py-1.5 text-xs border border-white/15 text-gray-300 hover:text-white hover:bg-white/5 transition-colors ml-auto"
              >
                <RefreshCw size={12} className={refreshing ? 'animate-spin' : ''} /> 刷新状态
              </button>
            </div>
          </div>
        </details>
      )}

      {/* 次要能力折叠区 2：管理员设置（仅管理员可见） */}
      {isAdmin && (
        <details className="bg-[#0a0b13]/85 border border-white/10 group">
          <summary className="list-none cursor-pointer px-4 sm:px-5 py-3 flex items-center justify-between gap-3 select-none hover:bg-white/[0.02]">
            <span className="inline-flex items-center gap-2 text-xs font-bold text-gray-300">
              <Users size={14} className="text-primary" />
              <span>管理员设置</span>
              <span className="px-1.5 py-0.5 text-[10px] border border-white/15 bg-white/5 text-gray-400 font-normal">
                仅管理员
              </span>
              <span className="font-normal text-gray-500 hidden sm:inline">
                全站策略{isMultiUser ? ` · 账号密钥管理（${adminUsers.length}）` : ''}
              </span>
            </span>
            <ChevronDown size={15} className="text-gray-400 transition-transform group-open:rotate-180" />
          </summary>
          <div className="px-4 sm:px-5 pb-4 pt-3 border-t border-white/[0.06] space-y-3">
            <div className="grid grid-cols-1 md:grid-cols-2 gap-2.5">
              <div className="flex items-center justify-between gap-3 px-3.5 py-2.5 bg-black/35 border border-white/[0.07]">
                <div className="min-w-0">
                  <div className="text-xs font-semibold text-white">全站 MCP 总开关</div>
                  <div className="text-[11px] text-gray-400 mt-0.5">关闭后阻断全站所有账号的 MCP 调用与签发</div>
                </div>
                <button
                  type="button"
                  disabled={savingAdminKey !== null}
                  onClick={() => void handleToggleAdminConfig('enabled', !globalEnabled)}
                  className={`px-3 py-1.5 text-xs font-bold border shrink-0 transition-colors ${
                    globalEnabled
                      ? 'border-primary/40 bg-primary/15 text-primary'
                      : 'border-white/15 bg-white/5 text-gray-400'
                  }`}
                >
                  {savingAdminKey === 'enabled' ? '保存中…' : globalEnabled ? '已开启' : '已关闭'}
                </button>
              </div>

              <div className="flex items-center justify-between gap-3 px-3.5 py-2.5 bg-black/35 border border-white/[0.07]">
                <div className="min-w-0">
                  <div className="text-xs font-semibold text-white">允许用户自助生成</div>
                  <div className="text-[11px] text-gray-400 mt-0.5">关闭后普通用户仅可撤销已有密钥</div>
                </div>
                <button
                  type="button"
                  disabled={savingAdminKey !== null}
                  onClick={() =>
                    void handleToggleAdminConfig('allow_user_self_service', !allowSelfService)
                  }
                  className={`px-3 py-1.5 text-xs font-bold border shrink-0 transition-colors ${
                    allowSelfService
                      ? 'border-primary/40 bg-primary/15 text-primary'
                      : 'border-white/15 bg-white/5 text-gray-400'
                  }`}
                >
                  {savingAdminKey === 'allow_user_self_service'
                    ? '保存中…'
                    : allowSelfService
                      ? '已允许'
                      : '已关闭'}
                </button>
              </div>
            </div>

            {isMultiUser && adminUsers.length > 0 && (
              <div className="overflow-x-auto border border-white/10 bg-black/40">
                <table className="w-full text-left text-xs min-w-[600px]">
                  <thead>
                    <tr className="border-b border-white/10 text-gray-400 bg-white/[0.02]">
                      <th className="px-3 py-2 font-semibold">账号</th>
                      <th className="px-3 py-2 font-semibold">状态</th>
                      <th className="px-3 py-2 font-semibold">密钥与权限</th>
                      <th className="px-3 py-2 font-semibold">最近调用</th>
                      <th className="px-3 py-2 font-semibold text-right">操作</th>
                    </tr>
                  </thead>
                  <tbody className="divide-y divide-white/[0.06]">
                    {adminUsers.map((entry) => {
                      const entryScopes = resolveGrantedScopeLabels(entry.token);
                      const isConfirming =
                        entry.user_id != null && confirmAdminRevokeUserId === entry.user_id;
                      const isRevoking =
                        entry.user_id != null && revokingUserId === entry.user_id;
                      return (
                        <tr key={entry.user_id ?? entry.username ?? 'local'}>
                          <td className="px-3 py-2.5">
                            <div className="font-semibold text-white">
                              {entry.display_name || entry.username || '本地账号'}
                            </div>
                            <div className="text-[11px] text-gray-500 font-mono">
                              {entry.username || 'local'} · {entry.role === 'admin' ? '管理员' : '普通用户'}
                            </div>
                          </td>
                          <td className="px-3 py-2.5">
                            <span
                              className={`px-1.5 py-0.5 text-[11px] border ${
                                entry.enabled
                                  ? 'border-primary/35 bg-primary/10 text-primary'
                                  : 'border-white/10 bg-white/5 text-gray-400'
                              }`}
                            >
                              {entry.enabled ? '已启用' : '未启用'}
                            </span>
                          </td>
                          <td className="px-3 py-2.5">
                            {entry.token ? (
                              <div className="space-y-1">
                                <div className="font-mono text-gray-200 flex items-center gap-1.5">
                                  <span>{entry.token.masked}</span>
                                  {entry.token.legacy && (
                                    <span className="px-1 text-[10px] border border-[#f5b942]/35 text-[#f5b942]">
                                      旧版
                                    </span>
                                  )}
                                </div>
                                {entryScopes.length > 0 && (
                                  <div className="flex flex-wrap gap-1">
                                    {entryScopes.map((label) => (
                                      <span
                                        key={label}
                                        className="px-1.5 py-0.2 text-[10px] border border-white/10 bg-white/5 text-gray-300"
                                      >
                                        {label}
                                      </span>
                                    ))}
                                  </div>
                                )}
                              </div>
                            ) : (
                              <span className="text-gray-500">未生成</span>
                            )}
                          </td>
                          <td className="px-3 py-2.5 text-gray-400 whitespace-nowrap">
                            {formatDateTime(entry.token?.last_used_at)}
                          </td>
                          <td className="px-3 py-2.5 text-right whitespace-nowrap">
                            {entry.token && entry.user_id != null ? (
                              isConfirming ? (
                                <span className="inline-flex items-center gap-1.5">
                                  <button
                                    type="button"
                                    disabled={isRevoking}
                                    onClick={() => setConfirmAdminRevokeUserId(null)}
                                    className="px-2 py-1 border border-white/15 text-gray-300 hover:bg-white/5"
                                  >
                                    取消
                                  </button>
                                  <button
                                    type="button"
                                    disabled={isRevoking}
                                    onClick={() => void handleConfirmAdminRevoke(entry)}
                                    className="px-2 py-1 bg-[#ff4769] text-white font-bold"
                                  >
                                    {isRevoking ? '吊销中…' : '确认吊销'}
                                  </button>
                                </span>
                              ) : (
                                <button
                                  type="button"
                                  onClick={() => setConfirmAdminRevokeUserId(entry.user_id)}
                                  className="px-2.5 py-1 border border-[#ff4769]/40 bg-[#ff4769]/10 text-[#ff4769] hover:bg-[#ff4769]/20 transition-colors"
                                >
                                  吊销密钥
                                </button>
                              )
                            ) : (
                              <span className="text-gray-600">—</span>
                            )}
                          </td>
                        </tr>
                      );
                    })}
                  </tbody>
                </table>
              </div>
            )}
          </div>
        </details>
      )}

      {/* 次要能力折叠区 3：可用工具目录（默认收起） */}
      <details className="bg-[#0a0b13]/85 border border-white/10 group">
        <summary className="list-none cursor-pointer px-4 sm:px-5 py-3 flex items-center justify-between gap-3 select-none hover:bg-white/[0.02]">
          <span className="inline-flex items-center gap-2 text-xs font-bold text-gray-300">
            <Wrench size={14} className="text-primary" />
            <span>可用工具目录</span>
            <span className="font-mono text-[11px] text-gray-500">
              {hasToken
                ? `(已授权 ${grantedToolCount} / 共 ${accessibleTools.length})`
                : `(${accessibleTools.length})`}
            </span>
          </span>
          <ChevronDown size={15} className="text-gray-400 transition-transform group-open:rotate-180" />
        </summary>
        <div className="px-4 sm:px-5 pb-4 pt-3 border-t border-white/[0.06] space-y-3">
          <div className="flex flex-wrap items-center gap-2">
            <div className="flex-1 min-w-[200px] flex items-center gap-2 px-3 py-1.5 bg-black/50 border border-white/15">
              <Search size={14} className="text-gray-400 shrink-0" />
              <input
                type="search"
                value={toolKeyword}
                onChange={(e) => setToolKeyword(e.target.value)}
                placeholder="搜索工具名或说明…"
                className="flex-1 bg-transparent outline-none text-xs text-white placeholder-gray-500"
              />
            </div>
            <span className="text-[11px] text-gray-500">
              显示 {filteredTools.length} / {accessibleTools.length}
            </span>
          </div>

          <div className="flex flex-wrap gap-1.5">
            <button
              type="button"
              onClick={() => setSelectedCategory('all')}
              className={`px-2.5 py-1 text-[11px] border transition-colors ${
                selectedCategory === 'all'
                  ? 'border-primary bg-primary/15 text-primary font-bold'
                  : 'border-white/10 bg-white/[0.02] text-gray-400 hover:text-white'
              }`}
            >
              全部 ({categoryCounts.all || 0})
            </button>
            {visibleCategories.map((cat) => (
              <button
                key={cat.id}
                type="button"
                onClick={() => setSelectedCategory(cat.id)}
                className={`px-2.5 py-1 text-[11px] border transition-colors ${
                  selectedCategory === cat.id
                    ? 'border-primary bg-primary/15 text-primary font-bold'
                    : 'border-white/10 bg-white/[0.02] text-gray-400 hover:text-white'
                }`}
              >
                {cat.label} ({categoryCounts[cat.id] || 0})
              </button>
            ))}
          </div>

          <div className="grid grid-cols-1 md:grid-cols-2 gap-2 max-h-72 overflow-y-auto pr-1">
            {filteredTools.map((tool) => {
              const accessMeta = MCP_TOOL_ACCESS_META[tool.access];
              const grantStatus = hasToken
                ? getMcpToolGrantStatus(tool.name, personalStatus?.token?.scopes)
                : null;
              return (
                <div
                  key={tool.name}
                  className="px-3 py-2 bg-black/40 border border-white/[0.07] space-y-1"
                >
                  <div className="flex items-center justify-between gap-2">
                    <code className="text-xs font-mono text-primary font-semibold truncate">
                      {tool.name}
                    </code>
                    <div className="flex items-center gap-1 shrink-0">
                      {grantStatus === 'granted' && (
                        <span className="px-1.5 py-0.5 text-[10px] border border-emerald-500/35 bg-emerald-500/15 text-emerald-300">
                          已授权
                        </span>
                      )}
                      {grantStatus === 'not_granted' && (
                        <span className="px-1.5 py-0.5 text-[10px] border border-white/10 bg-white/5 text-gray-400">
                          未授权
                        </span>
                      )}
                      {grantStatus === 'shared_admin_only' && (
                        <span className="px-1.5 py-0.5 text-[10px] border border-white/10 bg-white/[0.03] text-gray-500">
                          仅共享令牌
                        </span>
                      )}
                      <span className={`px-1.5 py-0.5 text-[10px] border ${accessMeta.badgeClass}`}>
                        {accessMeta.label}
                      </span>
                    </div>
                  </div>
                  <p className="text-[11.5px] text-gray-400 leading-snug">{tool.descriptionZh}</p>
                </div>
              );
            })}
          </div>
        </div>
      </details>
    </div>
  );
};
