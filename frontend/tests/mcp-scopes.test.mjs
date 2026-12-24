import assert from 'node:assert/strict';
import fs from 'node:fs';
import vm from 'node:vm';
import test from 'node:test';
import ts from 'typescript';

function loadTsModule(relativePath, mocks = {}, globals = {}) {
  const source = fs.readFileSync(new URL(`../src/${relativePath}`, import.meta.url), 'utf8');
  const code = ts.transpileModule(source, {
    compilerOptions: {
      target: ts.ScriptTarget.ES2022,
      module: ts.ModuleKind.CommonJS,
    },
  }).outputText;

  const moduleObj = { exports: {} };
  vm.runInNewContext(
    code,
    {
      exports: moduleObj.exports,
      module: moduleObj,
      console,
      require: (specifier) => {
        assert.ok(Object.hasOwn(mocks, specifier), `Unexpected dependency: ${specifier}`);
        return mocks[specifier];
      },
      ...globals,
    },
    { filename: relativePath },
  );
  return moduleObj.exports;
}

const mcpScopes = loadTsModule('features/mcpScopes.ts');

test('personal cleanup must be offered by server and explicitly selected', () => {
  const key = 'resource_cleanup';
  const available = mcpScopes.getAvailableScopeSet({ available_scopes: [key] });
  assert.ok(available.has(key));
  assert.deepEqual(Array.from(mcpScopes.getDefaultSelectedScopes(available)), []);
  assert.deepEqual(Array.from(mcpScopes.toggleScopeSelection([], key, available, false)), [key]);
  assert.deepEqual(Array.from(mcpScopes.normalizeSelectedScopes([key], [], false)), []);
});

function loadMcpApi(fetchImpl) {
  return loadTsModule(
    'api/mcp.ts',
    {
      '../constants': { DISPLAY_API_BASE: 'https://media.example.invalid/api' },
      '../platform': {
        platform: () => ({ kind: 'web', getApiBase: () => 'https://media.example.invalid/api' }),
      },
      './mcpToolsCatalog': {},
    },
    { fetch: fetchImpl },
  );
}

test('default scope selection checks only catalog_read and history_sync', () => {
  const allSix = [
    'catalog_read',
    'history_sync',
    'subtitle_access',
    'private_favorites',
    'library_manage',
    'user_manage',
  ];
  assert.deepEqual(Array.from(mcpScopes.getDefaultSelectedScopes(allSix)), [
    'catalog_read',
    'history_sync',
  ]);
});

test('private_favorites requires vault unlock and is stripped when vault locks', () => {
  const available = ['catalog_read', 'history_sync', 'private_favorites'];
  const blocked = mcpScopes.toggleScopeSelection(
    ['catalog_read'],
    'private_favorites',
    available,
    false,
  );
  assert.deepEqual(Array.from(blocked), ['catalog_read']);

  const allowed = mcpScopes.toggleScopeSelection(
    ['catalog_read'],
    'private_favorites',
    available,
    true,
  );
  assert.deepEqual(Array.from(allowed), ['catalog_read', 'private_favorites']);

  const afterRelock = mcpScopes.normalizeSelectedScopes(allowed, available, false);
  assert.deepEqual(Array.from(afterRelock), ['catalog_read']);
});

test('older servers without scope_version === 1 are blocked from downgrade issuance', () => {
  const legacyStatus = {
    enabled: false,
    token: null,
    global_enabled: true,
    allow_user_self_service: true,
    effective_enabled: false,
    endpoint_url: 'https://media.example.invalid/api/v1/mcp',
    mode: 'account',
  };
  assert.equal(mcpScopes.supportsScopedMcpTokens(legacyStatus), false);
  const reason = mcpScopes.getIssueBlockedReason(legacyStatus, true);
  assert.ok(reason && reason.includes('禁止降级签发'));

  const scopedStatus = { ...legacyStatus, scope_version: 1, available_scopes: ['catalog_read'] };
  assert.equal(mcpScopes.supportsScopedMcpTokens(scopedStatus), true);
  assert.equal(mcpScopes.getIssueBlockedReason(scopedStatus, false), null);
});

test('buildMcpClientConfig refuses placeholder config when no real bearer token is present', () => {
  const api = loadMcpApi(async () => {
    throw new Error('no fetch expected');
  });
  assert.equal(api.buildMcpClientConfig('https://media.example.invalid/api/v1/mcp', null), null);
  assert.equal(api.buildMcpClientConfig('https://media.example.invalid/api/v1/mcp', '   '), null);

  const cfg = api.buildMcpClientConfig('https://media.example.invalid/api/v1/mcp', 'cs_mcp_real_123');
  assert.ok(cfg);
  assert.equal(cfg.mcpServers.cyberstream.type, 'http');
  assert.equal(cfg.mcpServers.cyberstream.url, 'https://media.example.invalid/api/v1/mcp');
  assert.equal(cfg.mcpServers.cyberstream.headers.Authorization, 'Bearer cs_mcp_real_123');
});

test('issueOrRotateToken posts scopes directly in one request', async () => {
  let captured = null;
  const api = loadMcpApi(async (url, init) => {
    captured = { url, init };
    return {
      ok: true,
      status: 201,
      json: async () => ({
        code: 201,
        msg: 'success',
        data: {
          enabled: true,
          scope_version: 1,
          available_scopes: ['catalog_read', 'history_sync'],
          bearer_token: 'cs_mcp_once',
          token: {
            prefix: 'cs_mcp',
            masked: 'cs_mcp…once',
            created_at: '2026-12-22T00:00:00Z',
            last_used_at: null,
            vault_access_granted: false,
            scopes: ['catalog_read', 'history_sync'],
            legacy: false,
          },
        },
      }),
    };
  });

  const res = await api.mcpService.issueOrRotateToken({ scopes: ['catalog_read', 'history_sync'] });
  assert.equal(res.ok, true);
  assert.equal(captured.url, 'https://media.example.invalid/api/v1/mcp/me/token');
  assert.equal(captured.init.method, 'POST');
  assert.deepEqual(JSON.parse(captured.init.body), { scopes: ['catalog_read', 'history_sync'] });
});

test('resolveGrantedScopeLabels maps granted scopes and supports empty arrays', () => {
  assert.deepEqual(
    Array.from(
      mcpScopes.resolveGrantedScopeLabels({
        prefix: 'p',
        masked: 'm',
        created_at: '2026-01-01',
        last_used_at: null,
        vault_access_granted: false,
        scopes: ['catalog_read', 'library_manage'],
      }),
    ),
    ['浏览片库与影片详情', '管理片库'],
  );
  assert.deepEqual(
    Array.from(
      mcpScopes.resolveGrantedScopeLabels({
        prefix: 'p',
        masked: 'm',
        created_at: '2026-01-01',
        last_used_at: null,
        vault_access_granted: false,
        scopes: [],
      }),
    ),
    [],
  );
});

test('McpSettingsPanel enforces no placeholder token, unmount cleanup, no name/expiry, and no contradictory copy', () => {
  const panelSrc = fs.readFileSync(
    new URL('../src/features/McpSettingsPanel.tsx', import.meta.url),
    'utf8',
  );
  assert.ok(!panelSrc.includes('YOUR_MCP_TOKEN'), 'Must never include placeholder token');
  assert.ok(!panelSrc.includes('有效期'), 'Must not include expiration picker');
  assert.ok(!panelSrc.includes('密钥名称'), 'Must not include key name input');
  assert.ok(!panelSrc.includes('勾选权限后即可生成'), 'Must remove contradictory header copy');
  assert.ok(!panelSrc.includes('选好直接生成'), 'Must remove contradictory footer copy');
  assert.ok(panelSrc.includes('setOneTimeToken(null)'), 'Must clear one-time plaintext token');
  assert.ok(panelSrc.includes('开启并生成'), 'Must offer in-place enable-and-issue button for admin');
  assert.ok(panelSrc.includes('确认开启并生成'), 'Must require explicit confirmation before enabling global policy');
  assert.ok(panelSrc.includes('setConfirmEnableIssueOpen(false)'), 'Cancel must close confirmation cleanly');
});

test('admin required policy patch enables only necessary switches and ordinary users / old backends cannot enable', () => {
  const base = {
    enabled: false,
    token: null,
    scope_version: 1,
    available_scopes: ['catalog_read', 'history_sync'],
    global_enabled: false,
    allow_user_self_service: true,
    effective_enabled: false,
    endpoint_url: 'https://media.example.invalid/api/v1/mcp',
    mode: 'account',
  };

  // Screenshot scenario: admin with global_enabled=false, self_service=true
  assert.deepEqual({ ...mcpScopes.getRequiredAdminPolicyPatch(base, true) }, { enabled: true });

  // Admin with only self_service=false
  assert.deepEqual(
    { ...mcpScopes.getRequiredAdminPolicyPatch({ ...base, global_enabled: true, allow_user_self_service: false }, true) },
    { allow_user_self_service: true },
  );

  // Admin with both false
  assert.deepEqual(
    { ...mcpScopes.getRequiredAdminPolicyPatch({ ...base, global_enabled: false, allow_user_self_service: false }, true) },
    { enabled: true, allow_user_self_service: true },
  );

  // Admin when policy already allows -> no patch needed
  assert.equal(
    mcpScopes.getRequiredAdminPolicyPatch({ ...base, global_enabled: true, allow_user_self_service: true }, true),
    null,
  );

  // Ordinary user -> never allowed to patch global policy
  assert.equal(mcpScopes.getRequiredAdminPolicyPatch(base, false), null);
  assert.ok(mcpScopes.getIssueBlockedReason(base, false)?.includes('管理员当前已关闭全站 MCP 服务'));

  // Old backend without scope_version === 1 -> even admin cannot enable-and-issue
  assert.equal(mcpScopes.getRequiredAdminPolicyPatch({ ...base, scope_version: undefined }, true), null);
});

test('buildAdminEnableImpactSummary lists switches, other-user impact, rotation, and empty selection risks', () => {
  const summary = mcpScopes.buildAdminEnableImpactSummary(
    { enabled: true, allow_user_self_service: true },
    { isRotate: true, selectedCount: 0 },
  );
  assert.deepEqual(Array.from(summary.switchLabels), ['全站 MCP 总开关', '允许用户自助生成']);
  assert.ok(summary.impactLines.some((l) => l.includes('其他账号此前已启用')));
  assert.ok(summary.impactLines.some((l) => l.includes('其他账号也可在个人中心')));
  assert.ok(summary.impactLines.some((l) => l.includes('旧密钥与活跃会话将立即失效')));
  assert.ok(summary.impactLines.some((l) => l.includes('未勾选任何权限')));
});

test('executeAdminEnableAndIssue handles success, admin-config failure, and partial failure cleanly', async () => {
  // 1. Success: patches only necessary switch then issues with selected scopes
  const calls = [];
  const okOutcome = await mcpScopes.executeAdminEnableAndIssue({
    patch: { enabled: true },
    scopes: ['catalog_read', 'history_sync'],
    updateAdminConfig: async (patch) => {
      calls.push({ op: 'admin', patch });
      return { ok: true, status: 200, data: { enabled: true, allow_user_self_service: true, endpoint_url: '' } };
    },
    issueOrRotateToken: async (opts) => {
      calls.push({ op: 'issue', scopes: opts.scopes });
      return { ok: true, status: 201, data: { bearer_token: 'cs_mcp_ok' } };
    },
  });
  assert.equal(okOutcome.ok, true);
  assert.equal(calls.length, 2);
  assert.deepEqual(calls[0], { op: 'admin', patch: { enabled: true } });
  assert.deepEqual(calls[1], { op: 'issue', scopes: ['catalog_read', 'history_sync'] });

  // 2. Admin config failure: must NOT call issueOrRotateToken
  let issueCalledOnAdminFail = false;
  const adminFail = await mcpScopes.executeAdminEnableAndIssue({
    patch: { enabled: true },
    scopes: ['catalog_read'],
    updateAdminConfig: async () => ({ ok: false, status: 403, code: 40310, msg: 'forbidden' }),
    issueOrRotateToken: async () => {
      issueCalledOnAdminFail = true;
      return { ok: true, status: 201, data: {} };
    },
  });
  assert.equal(adminFail.ok, false);
  assert.equal(adminFail.phase, 'admin_config');
  assert.equal(issueCalledOnAdminFail, false);

  // 3. Partial failure: admin config succeeds, token issue fails (e.g. vault locked)
  const partialFail = await mcpScopes.executeAdminEnableAndIssue({
    patch: { enabled: true },
    scopes: ['catalog_read', 'private_favorites'],
    updateAdminConfig: async () => ({
      ok: true,
      status: 200,
      data: { enabled: true, allow_user_self_service: true, endpoint_url: '' },
    }),
    issueOrRotateToken: async () => ({ ok: false, status: 403, code: 40342, msg: 'vault locked' }),
  });
  assert.equal(partialFail.ok, false);
  assert.equal(partialFail.phase, 'issue_token');
  assert.equal(partialFail.adminConfig.enabled, true);
  assert.equal(partialFail.error.code, 40342);
});
