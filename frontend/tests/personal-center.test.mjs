import assert from 'node:assert/strict';
import fs from 'node:fs';
import vm from 'node:vm';
import test from 'node:test';
import ts from 'typescript';

function loadTsModule(relPath, mocks = {}, globals = {}) {
  const source = fs.readFileSync(new URL(`../src/${relPath}`, import.meta.url), 'utf8');
  const code = ts.transpileModule(source, {
    compilerOptions: { target: ts.ScriptTarget.ES2022, module: ts.ModuleKind.CommonJS },
  }).outputText;
  const exports = {};
  vm.runInNewContext(
    code,
    {
      exports,
      URL,
      Date,
      console,
      require: (specifier) => {
        assert.ok(Object.hasOwn(mocks, specifier), `Unexpected dependency: ${specifier}`);
        return mocks[specifier];
      },
      ...globals,
    },
    { filename: relPath },
  );
  return exports;
}

const legacyAuth = {
  user_management_enabled: false,
  authenticated: false,
  role: null,
  auth_via: null,
  user: null,
  permissions: {
    admin: false,
    read_catalog: false,
    manage_catalog: false,
    manage_users: false,
    personal_history: false,
    personal_subtitle_settings: false,
  },
};

const adminAuth = {
  user_management_enabled: true,
  authenticated: true,
  role: 'admin',
  auth_via: 'session',
  user: { id: 1, username: 'admin', display_name: 'Admin', role: 'admin', is_enabled: true },
  permissions: {
    admin: true,
    read_catalog: true,
    manage_catalog: true,
    manage_users: true,
    personal_history: true,
    personal_subtitle_settings: true,
  },
};

const userAAuth = {
  user_management_enabled: true,
  authenticated: true,
  role: 'user',
  auth_via: 'session',
  user: { id: 12, username: 'alice', display_name: 'Alice', role: 'user', is_enabled: true },
  permissions: {
    admin: false,
    read_catalog: true,
    manage_catalog: false,
    manage_users: false,
    personal_history: true,
    personal_subtitle_settings: true,
  },
};

test('normal users only see managed cloud drive providers and never local/internal protocols', () => {
  const access = loadTsModule('features/accountAccess.ts');
  const allProviders = [
    { type: 'local', display_name: 'Local' },
    { type: 'smb', display_name: 'SMB' },
    { type: 'webdav', display_name: 'WebDAV' },
    { type: 'ftp', display_name: 'FTP' },
    { type: 'alist', display_name: 'AList' },
    { type: 'openlist', display_name: 'OpenList' },
    { type: 'aliyundrive', display_name: 'Aliyundrive' },
    { type: 'quarktv', display_name: 'QuarkTV' },
    { type: 'baidunetdisk', display_name: 'Baidu Netdisk' },
    { type: 'tianyicloud', display_name: 'TianYiCloud' },
    { type: '115cloud', display_name: '115Cloud' },
    { type: 'guangyapan', display_name: 'GuangYaPan' },
    { type: '123pan', display_name: '123Pan' },
  ];

  const userProviders = access.filterProviderTypesForAccount(allProviders, userAAuth);
  assert.deepEqual(
    userProviders.map((p) => p.type),
    ['aliyundrive', 'quarktv', 'baidunetdisk', 'tianyicloud', '115cloud', 'guangyapan', '123pan'],
  );
  assert.equal(access.shouldShowBaseProtocols(userAAuth), false);
  assert.equal(access.shouldShowBaseProtocols(adminAuth), true);
  assert.equal(access.shouldShowBaseProtocols(legacyAuth), true);
  assert.equal(access.filterProviderTypesForAccount(allProviders, adminAuth).length, allProviders.length);
  assert.equal(access.filterProviderTypesForAccount(allProviders, legacyAuth).length, allProviders.length);
});

test('system management tabs and admin TMDB precheck are restricted to admins while preserving PC settings and password change', () => {
  const access = loadTsModule('features/accountAccess.ts');

  const webUserTabs = access.getVisibleProfileTabs(userAAuth, 'web');
  assert.ok(webUserTabs.includes('RESOURCES'));
  assert.ok(webUserTabs.includes('LIBRARIES'));
  assert.ok(!webUserTabs.includes('REVIEW'));
  assert.ok(!webUserTabs.includes('SYSTEM'));
  assert.ok(!webUserTabs.includes('PASSWORD'));
  assert.equal(access.resolveProfileTab('REVIEW', userAAuth, 'web'), 'IDENTITY');
  assert.equal(access.resolveProfileTab('SYSTEM', userAAuth, 'web'), 'IDENTITY');

  const pcUserTabs = access.getVisibleProfileTabs(userAAuth, 'pc');
  assert.ok(!pcUserTabs.includes('REVIEW'));
  assert.ok(pcUserTabs.includes('SYSTEM'));
  assert.ok(pcUserTabs.includes('PASSWORD'));
  assert.equal(access.isAdminAccount(userAAuth), false);

  const webAdminTabs = access.getVisibleProfileTabs(adminAuth, 'web');
  assert.ok(webAdminTabs.includes('REVIEW'));
  assert.ok(webAdminTabs.includes('SYSTEM'));

  assert.equal(access.shouldRunAdminTmdbPrecheck(userAAuth), false);
  assert.equal(access.shouldRunAdminTmdbPrecheck(adminAuth), true);
  assert.equal(access.shouldRunAdminTmdbPrecheck(legacyAuth), true);
  assert.equal(access.canUseCatalogAdminActions(userAAuth), false);
  assert.equal(access.canUseCatalogAdminActions(adminAuth), true);
});

test('library ownership, sharing permissions, and per-user slugs prevent cross-user management and collisions', () => {
  const access = loadTsModule('features/accountAccess.ts');

  const ownedLib = { id: 101, name: '我的电影', slug: 'u12-我的电影', owner_user_id: 12 };
  const sharedLib = { id: 102, name: '好友片单', slug: 'u99-好友片单', owner_user_id: 99, is_shared: true };
  const systemLib = { id: 1, name: '默认库', slug: 'default', owner_user_id: null };

  assert.equal(access.canManageLibrary(ownedLib, userAAuth), true);
  assert.equal(access.canShareLibrary(ownedLib, userAAuth), true);
  assert.equal(access.isSharedWithMeLibrary(ownedLib, userAAuth), false);

  assert.equal(access.canManageLibrary(sharedLib, userAAuth), false);
  assert.equal(access.canShareLibrary(sharedLib, userAAuth), false);
  assert.equal(access.isSharedWithMeLibrary(sharedLib, userAAuth), true);

  assert.equal(access.canManageLibrary(systemLib, userAAuth), false);
  assert.equal(access.canShareLibrary(systemLib, userAAuth), false);
  assert.equal(access.isSharedWithMeLibrary(systemLib, userAAuth), true);

  assert.deepEqual(
    access.filterManageableLibraries([ownedLib, sharedLib, systemLib], userAAuth).map((l) => l.id),
    [101],
  );
  assert.deepEqual(
    access.filterManageableLibraries([ownedLib, sharedLib, systemLib], adminAuth).map((l) => l.id),
    [101, 102, 1],
  );

  assert.equal(access.buildLibrarySlug('我的电影', userAAuth), 'u12-我的电影');
  assert.equal(access.buildLibrarySlug('我的电影', adminAuth), '我的电影');
});

test('scoped localStorage keys isolate preferences per account while preserving legacy keys', () => {
  const access = loadTsModule('features/accountAccess.ts');
  assert.equal(access.getScopedStorageKey('cyber_settings', 'local'), 'cyber_settings');
  assert.equal(access.getScopedStorageKey('cyber_settings', null), 'cyber_settings');
  assert.equal(access.getScopedStorageKey('cyber_settings', 'user:12:session'), 'cyber_settings::user:12:session');
  assert.notEqual(
    access.getScopedStorageKey('cyber_settings', 'user:12:session'),
    access.getScopedStorageKey('cyber_settings', 'user:13:session'),
  );
});

test('libraryService sharing API calls expected endpoints and falls back cleanly on older backends', async () => {
  const calls = [];
  let nextResponse = { ok: true, status: 200, data: { items: [{ user_id: 13, username: 'bob', display_name: 'Bob' }] } };
  const { libraryService } = loadTsModule('api/library.ts', {
    '../platform': { getApiBase: () => 'https://backend.example/api' },
    './movie': { movieService: { flattenMovies: (x) => x } },
    './core': {
      fetchApi: async () => null,
      fetchApiRaw: async (path, options) => {
        calls.push({ path, options });
        return nextResponse;
      },
      mapApiMovieToUi: (x) => x,
      mapSeasonCardToUi: (x) => x,
      getDeviceId: () => 'dev-1',
    },
  });

  const listRes = await libraryService.getLibraryShares(101);
  assert.equal(listRes.ok, true);
  assert.equal(listRes.items.length, 1);
  assert.equal(listRes.items[0].username, 'bob');
  assert.equal(calls[0].path, '/v1/libraries/101/shares');

  nextResponse = { ok: true, status: 200, data: { user_id: 13, username: 'bob' } };
  const shareRes = await libraryService.shareLibrary(101, { username: ' bob ' });
  assert.equal(shareRes.ok, true);
  assert.equal(calls[1].path, '/v1/libraries/101/shares');
  assert.equal(calls[1].options.method, 'POST');
  assert.deepEqual(JSON.parse(calls[1].options.body), { username: 'bob' });

  nextResponse = { ok: true, status: 200 };
  const revokeRes = await libraryService.revokeLibraryShare(101, 13);
  assert.equal(revokeRes.ok, true);
  assert.equal(calls[2].path, '/v1/libraries/101/shares/13');
  assert.equal(calls[2].options.method, 'DELETE');

  nextResponse = { ok: false, status: 404, msg: 'Not Found' };
  const legacyRes = await libraryService.getLibraryShares(101);
  assert.equal(legacyRes.ok, false);
  assert.equal(legacyRes.unsupported, true);
  assert.equal(legacyRes.items.length, 0);
});

test('App, Home, AddLibraryWizard, and Profile wire cache clearing, directory selection, and admin guards', () => {
  const read = (rel) => fs.readFileSync(new URL(`../src/${rel}`, import.meta.url), 'utf8');
  const appSrc = read('App.tsx');
  const homeSrc = read('features/Home.tsx');
  const wizardSrc = read('features/AddLibraryWizard.tsx');
  const profileSrc = read('features/Profile.tsx');
  const scanModalSrc = read('features/ScanSourceModal.tsx');

  assert.match(appSrc, /useThemeSettings\(authScopeKey\)/);
  assert.match(appSrc, /clearHomepageCache\(\)/);
  assert.match(appSrc, /<React\.Fragment key=\{authScopeKey \?\? 'local'\}>/);
  assert.match(appSrc, /canManageCatalog=\{canManageCatalog\}/);
  assert.match(appSrc, /libraries=\{manageableLibraries\}/);

  assert.match(homeSrc, /export function clearHomepageCache\(/);
  assert.match(homeSrc, /cachedHomepageData\.scopeKey === scopeKey/);

  assert.match(wizardSrc, /storageService\.getSourceBrowse\(/);
  assert.match(wizardSrc, /libraryService\.bindLibrarySourceWithResult\(/);
  assert.match(wizardSrc, /libraryService\.scanLibrary\(/);

  assert.match(profileSrc, /\{isAdmin && <HomepageEditor \/>\}/);
  assert.match(profileSrc, /\{isAdmin && <TmdbSettingsCard \/>\}/);
  assert.match(profileSrc, /<LibraryShareModal/);
  assert.match(profileSrc, /shouldRunAdminTmdbPrecheck\(authStatus\)/);

  assert.match(scanModalSrc, /shouldRunAdminTmdbPrecheck\(authStatus\)/);
});
