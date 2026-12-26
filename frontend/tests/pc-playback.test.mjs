import assert from 'node:assert/strict';
import fs from 'node:fs';
import vm from 'node:vm';
import test from 'node:test';
import ts from 'typescript';

function loadModule(path, mocks = {}, globals = {}) {
  const code = ts.transpileModule(fs.readFileSync(new URL(`../src/${path}`, import.meta.url), 'utf8'), {
    compilerOptions: { target: ts.ScriptTarget.ES2022, module: ts.ModuleKind.CommonJS },
  }).outputText;
  const exports = {};
  vm.runInNewContext(code, {
    exports, URL, Date, console,
    require: (specifier) => {
      assert.ok(Object.hasOwn(mocks, specifier), `Unexpected dependency: ${specifier}`);
      return mocks[specifier];
    }, ...globals,
  }, { filename: path });
  return exports;
}

test('password change sends only current and new credentials and invalidates tickets only on success', async () => {
  let invalidations = 0;
  let ok = false;
  const { authService } = loadModule('api/auth.ts', {
    '../platform': {},
    './playbackTicket': { invalidateTicket: () => invalidations++ },
    './core': { fetchApiRaw: async (path, options) => {
      assert.equal(path, '/v1/user/password');
      assert.equal(options.method, 'POST');
      assert.equal(options.headers['Content-Type'], 'application/json');
      assert.deepEqual(JSON.parse(options.body), { current_password: 'old test', new_password: ' new test ' });
      return { ok, code: ok ? 200 : 40330 };
    } },
  });
  assert.equal((await authService.changePassword('old test', ' new test ')).code, 40330);
  assert.equal(invalidations, 0);
  ok = true;
  assert.equal((await authService.changePassword('old test', ' new test ')).ok, true);
  assert.equal(invalidations, 1);
});

function ticketClient(fetchImpl, getApiBase = () => 'https://backend.example/api') {
  return loadModule('api/playbackTicket.ts', { '../platform': { getApiBase } }, { fetch: fetchImpl });
}

const ticketResponse = (ticket, ttl = 60) => ({
  ok: true,
  json: async () => ({ code: 200, data: { ticket, ttl, expires_at: Math.floor(Date.now() / 1000) + ttl } }),
});

test('native ticket requests carry session cookies, deduplicate and cache short valid TTLs', async () => {
  let requests = 0;
  const api = ticketClient(async (url, options) => {
    requests += 1;
    assert.equal(url, 'https://backend.example/api/v1/auth/playback-ticket');
    assert.equal(options.credentials, 'include');
    assert.equal(options.method, 'POST');
    return ticketResponse('test-ticket');
  });
  assert.deepEqual(await Promise.all([api.ensureTicket(), api.ensureTicket()]), ['test-ticket', 'test-ticket']);
  assert.equal(await api.ensureTicket(), 'test-ticket');
  assert.equal(requests, 1);
});

test('logout invalidation discards a pending old-session ticket', async () => {
  let completeOld;
  let calls = 0;
  const api = ticketClient(async () => {
    calls += 1;
    if (calls === 1) return new Promise(resolve => { completeOld = resolve; });
    return ticketResponse('new-session');
  });
  const old = api.ensureTicket();
  api.invalidateTicket();
  assert.equal(await api.ensureTicket(), 'new-session');
  completeOld(ticketResponse('old-session'));
  assert.equal(await old, null);
  assert.equal(await api.ensureTicket(), 'new-session');
});

test('changing the backend never reuses or accepts the previous backend ticket', async () => {
  let base = 'https://old.example/api';
  let completeOld;
  const api = ticketClient(async url => url.startsWith('https://old.example/')
    ? new Promise(resolve => { completeOld = resolve; }) : ticketResponse('new-backend'), () => base);
  const old = api.ensureTicket();
  base = 'https://new.example/api';
  assert.equal(await api.ensureTicket(), 'new-backend');
  completeOld(ticketResponse('old-backend'));
  assert.equal(await old, null);
  assert.equal(await api.ensureTicket(), 'new-backend');
});

test('expired or malformed tickets fail closed', async () => {
  assert.equal(await ticketClient(async () => ticketResponse('expired', -1)).ensureTicket(), null);
  assert.equal(await ticketClient(async () => ({ ok: true, json: async () => ({ code: 200, data: { ticket: 'no-expiry' } }) })).ensureTicket(), null);
  assert.equal(await ticketClient(async () => ({ ok: false })).ensureTicket(), null);
});

test('ticket URLs preserve parameters/fragments, replace stale tickets, and never leak to external origins', () => {
  const { appendTicket } = ticketClient(() => { throw new Error('No request expected'); });
  const value = appendTicket('https://backend.example/api/v1/resources/id/stream?subtitle_id=x&ticket=stale#fragment', 'valid + ticket');
  const parsed = new URL(value);
  assert.equal(parsed.searchParams.get('subtitle_id'), 'x');
  assert.deepEqual(parsed.searchParams.getAll('ticket'), ['valid + ticket']);
  assert.equal(parsed.hash, '#fragment');
  for (const url of ['https://cdn.example/api/v1/file', 'https://backend.example/unrelated', '//evil.example/api/v1/stream']) {
    assert.equal(appendTicket(url, 'sensitive'), url);
  }
  assert.equal(appendTicket('/api/v1/resources/id/stream', 'valid'), 'https://backend.example/api/v1/resources/id/stream?ticket=valid');
});

test('history sorting uses actual last_watched and preserves specials season zero', async () => {
  const module = loadModule('api/user.ts', {
    '../platform': { getApiBase: () => 'https://backend.example/api' },
    './core': {
      fetchApi: async (_path, options) => {
        assert.equal(options.cache, 'no-store');
        return { items: [
          { resource_id: 'old', last_watched: '2026-01-01T00:00:00', movie: { id: 'm1' } },
          { resource_id: 'new', last_watched: '2026-02-01T00:00:00', season: 0, movie: { id: 'm2', target_season: 2 } },
          { resource_id: 'missing', movie: { id: 'm3' } },
        ] };
      },
      mapApiMovieToUi: movie => movie,
    },
  });
  const history = await module.userService.getHistory();
  assert.deepEqual(Array.from(history, item => item.resourceId), ['new', 'old', 'missing']);
  assert.equal(history[0].target_season, 0);
  assert.equal(history[0].user_data.season, 0);
});

const nativeBridge = invoke => loadModule('platform/nativePlayer.ts', {
  '@tauri-apps/api/core': { invoke, Channel: class {} },
  '../api/user': { unlockBehaviorAchievement: async () => false },
}, { crypto: { randomUUID: () => 'uuid' } });

test('native bridge forwards the ticket and detailed subtitle metadata to Rust', async () => {
  let invoked;
  const bridge = nativeBridge(async (command, args) => { invoked = { command, args }; });
  await bridge.launchNativePlayer({
    url: 'https://backend.example/api/v1/resources/r/stream?ticket=valid',
    apiBase: 'https://backend.example', deviceId: 'device', playbackTicket: 'valid',
    currentResourceId: 'r', movie: { id: 'm', title: 'Movie', resources: [{
      id: 'r', url: 'stream', subtitles: [{ id: 's', url: 'subtitle', language: '简体中文', source: 'online_bound', providerName: 'provider' }],
    }] },
  });
  assert.equal(invoked.command, 'open_pc_player');
  assert.equal(invoked.args.options.playbackTicket, 'valid');
  assert.equal(invoked.args.options.apiBase, 'https://backend.example');
  assert.equal(invoked.args.options.movie.resources[0].subtitles[0].language, '简体中文');
});

test('PC backend configuration accepts root URLs and preserves explicit loopback choices', () => {
  const stored = new Map();
  const localStorage = { getItem: key => stored.get(key) ?? null, setItem: (key, value) => stored.set(key, value), removeItem: key => stored.delete(key) };
  const pc = loadModule('platform/pc.ts', {}, { localStorage });
  const platform = pc.createPcPlatform();
  pc.setApiBase(' https://backend.example:884/ ');
  assert.equal(platform.getApiBase(), 'https://backend.example:884/api');
  pc.setApiBase('http://localhost:5004/api/');
  assert.equal(platform.getApiBase(), 'http://localhost:5004/api');
  assert.throws(() => pc.setApiBase('file:///private'));
  assert.throws(() => pc.setApiBase('https://user:password@example.test/api'));
  assert.equal(platform.getApiBase(), 'http://localhost:5004/api');
});

const nativeResources = () => loadModule('platform/nativeResources.ts', {
  '../episodeTitle': { episodeTitle: () => undefined, specialTitle: () => undefined },
  '../api/movie': { movieService: { getStreamUrl: id => `https://backend.example/api/v1/resources/${id}/stream` } },
  '../api/playbackTicket': { appendTicket: (url, ticket) => `${url}?ticket=${ticket}` },
  '../api/core': { resolveAssetUrl: url => url },
});
const plain = value => JSON.parse(JSON.stringify(value));
const groupsOf = (...ids) => ({ items: ids.map(id => ({ id })), groups: { seasons: [
  { season: 1, display_title: 'One', resource_ids: ['a1', 'a2'] },
  { season: 2, display_title: 'Two', resource_ids: ['b1'] },
] } });

test('playback start reads the resource list once, scoped to the known season', async () => {
  const { loadPlaybackGroups } = nativeResources();
  for (const [options, expected] of [
    [{ resourceId: 'a1', season: 1 }, [1]], [{ resourceId: 'a1' }, [undefined]], [{ season: 0 }, [undefined]],
  ]) {
    const calls = [];
    await loadPlaybackGroups(async season => { calls.push(season); return groupsOf('a1', 'a2'); }, options);
    assert.deepEqual(calls, expected);
  }
});

test('an unusable season response falls back to one full request, and never loops', async () => {
  const { loadPlaybackGroups } = nativeResources();
  for (const first of [null, groupsOf(), groupsOf('other'), new Error('offline')]) {
    const calls = [];
    const result = await loadPlaybackGroups(async season => {
      calls.push(season);
      if (season === undefined) return groupsOf('a1');
      if (first instanceof Error) throw first;
      return first;
    }, { resourceId: 'a1', season: 1 });
    assert.deepEqual(calls, [1, undefined]);
    assert.equal(result.items[0].id, 'a1');
  }
  let attempts = 0;
  assert.equal(await loadPlaybackGroups(async () => { attempts += 1; return null; }, {}), null);
  assert.equal(attempts, 2);
});

test('seasons missing from the response stay switchable; full responses from older backends need no loading', () => {
  const { toNativeSeasons } = nativeResources();
  assert.deepEqual(plain(toNativeSeasons(groupsOf('a1'), 1)), [
    { season: 1, displayTitle: 'One', resourceIds: ['a1'], loaded: true },
    { season: 2, displayTitle: 'Two', resourceIds: ['b1'], loaded: false },
  ]);
  assert.deepEqual(plain(toNativeSeasons(groupsOf('a1', 'a2', 'b1'), 1)).map(s => s.loaded), [true, true]);
});

test('native resources only flag transcoding support and never carry prefetched qualities', () => {
  const { toNativeResource } = nativeResources();
  const cloud = toNativeResource({ id: 'r', playback: { cloud_transcode: { supported: true } } }, 't', true);
  assert.equal(cloud.cloudTranscode, true);
  assert.equal('qualities' in cloud, false);
  assert.equal(cloud.url, 'https://backend.example/api/v1/resources/r/stream?ticket=t');
  assert.equal(toNativeResource({ id: 'r' }, 't', true).cloudTranscode, false);
});

test('season requests are answered with the session id, and failures answer null', async () => {
  const calls = [];
  const bridge = nativeBridge(async (command, args) => { calls.push({ command, args }); });
  await bridge.launchNativePlayer({ url: 'u', apiBase: 'b', deviceId: 'd', sessionId: 'pc-1',
    loadSeason: async season => { if (season === 2) throw new Error('offline'); return { resourceIds: ['x'], resources: [] }; } });
  const channel = calls[0].args.seasonRequests;
  await channel.onmessage(1);
  await channel.onmessage(2);
  assert.deepEqual(plain(calls.slice(1)), [
    { command: 'supply_player_season', args: { sessionId: 'pc-1', season: 1, data: { resourceIds: ['x'], resources: [] } } },
    { command: 'supply_player_season', args: { sessionId: 'pc-1', season: 2, data: null } },
  ]);
});

test('ticket scope changes on logout and backend change', () => {
  let base = 'https://a.example/api';
  const api = ticketClient(() => { throw new Error('No request expected'); }, () => base);
  const scope = api.ticketScope();
  assert.equal(api.ticketScope(), scope);
  api.invalidateTicket();
  const next = api.ticketScope();
  assert.notEqual(next, scope);
  base = 'https://b.example/api';
  assert.notEqual(api.ticketScope(), next);
});
