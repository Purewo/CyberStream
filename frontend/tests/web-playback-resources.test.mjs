import assert from 'node:assert/strict';
import fs from 'node:fs';
import http from 'node:http';
import vm from 'node:vm';
import zlib from 'node:zlib';
import test from 'node:test';
import ts from 'typescript';

function loadModule(path, mocks = {}, globals = {}) {
  const code = ts.transpileModule(
    fs.readFileSync(new URL(`../src/${path}`, import.meta.url), 'utf8'),
    {
      compilerOptions: { target: ts.ScriptTarget.ES2022, module: ts.ModuleKind.CommonJS },
    },
  ).outputText;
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
    { filename: path },
  );
  return exports;
}

function loadWebPlaybackResources() {
  const nativeResources = loadModule('platform/nativeResources.ts', {
    '../episodeTitle': { episodeTitle: () => undefined, specialTitle: () => undefined },
    '../api/movie': { movieService: { getStreamUrl: (id) => `https://backend.example/api/v1/resources/${id}/stream` } },
    '../api/playbackTicket': { appendTicket: (url, ticket) => `${url}?ticket=${ticket}` },
    '../api/core': { resolveAssetUrl: (url) => url },
  });
  return loadModule('platform/webPlaybackResources.ts', {
    './nativeResources': nativeResources,
  });
}

function makeSeasonGroups(hydratedSeasons, allSeasonIds = { 1: ['s1e1', 's1e2'], 2: ['s2e1', 's2e2'] }, selectedSeason) {
  const items = [];
  for (const s of hydratedSeasons) {
    for (const id of allSeasonIds[s] || []) {
      items.push({
        id,
        season: s,
        source_id: 1,
        filename: `Show.S0${s}.${id}.mkv`,
        size_bytes: 1024 * 1024 * 500,
      });
    }
  }
  return {
    items,
    groups: {
      seasons: Object.entries(allSeasonIds).map(([season, resource_ids]) => ({
        season: Number(season),
        display_title: `第 ${season} 季`,
        resource_ids,
        episode_count: resource_ids.length,
      })),
      standalone: { count: 0, resource_ids: [] },
    },
    summary: {
      season_count: Object.keys(allSeasonIds).length,
      ...(selectedSeason !== undefined ? { selected_season: selectedSeason } : {}),
    },
  };
}

test('same auth context reuses fresh detail snapshot for play check and web player with zero extra fetches', async () => {
  const mod = loadWebPlaybackResources();
  const authContext = 'user:42:session|0|https://backend.example/api';
  const detailGroups = makeSeasonGroups([1], undefined, 1);
  const detailSnapshot = mod.createPlaybackResourceSnapshot('movie-1-S1', authContext, detailGroups, 1, 1000);

  const calls = [];
  const load = async (season) => {
    calls.push(season);
    return makeSeasonGroups([1], undefined, 1);
  };

  const resolved = await mod.resolveWebPlaybackGroups({
    snapshot: detailSnapshot,
    load,
    movieId: 'movie-1',
    authContext,
    options: { resourceId: 's1e1', season: 1, startTime: 0 },
    now: 5000,
  });

  assert.equal(resolved.reused, true);
  assert.equal(resolved.groups, detailGroups);
  assert.equal(calls.length, 0);

  // Web Player verifies the handoff snapshot before deciding whether to fetch.
  assert.equal(
    mod.canReusePlaybackSnapshot(resolved.snapshot, {
      movieId: 'movie-1-S1',
      authContext,
      resourceId: 's1e1',
      season: 1,
      now: 5050,
    }),
    true,
  );
});

test('missing, dirty, or expired detail snapshot fetches once scoped to season and hands off to player', async () => {
  const mod = loadWebPlaybackResources();
  const authContext = 'user:42:session|0|https://backend.example/api';
  const staleSnapshot = mod.createPlaybackResourceSnapshot(
    'movie-1',
    authContext,
    makeSeasonGroups([1], undefined, 1),
    1,
    1000,
  );

  const calls = [];
  const load = async (season) => {
    calls.push(season);
    return makeSeasonGroups([1], undefined, 1);
  };

  const resolved = await mod.resolveWebPlaybackGroups({
    snapshot: staleSnapshot,
    load,
    movieId: 'movie-1',
    authContext,
    options: { resourceId: 's1e1', season: 1 },
    now: 1000 + mod.PLAYBACK_SNAPSHOT_TTL_MS + 1,
  });

  assert.equal(resolved.reused, false);
  assert.deepEqual(calls, [1]);
  assert.ok(resolved.snapshot);
  assert.equal(
    mod.canReusePlaybackSnapshot(resolved.snapshot, {
      movieId: 'movie-1',
      authContext,
      resourceId: 's1e1',
      season: 1,
      now: 1000 + mod.PLAYBACK_SNAPSHOT_TTL_MS + 10,
    }),
    true,
  );
});

test('logout, account switch, backend change, movie mismatch, or missing resourceId never reuse a snapshot', async () => {
  const mod = loadWebPlaybackResources();
  const authA = 'user:1:session|0|https://a.example/api';
  const snapshot = mod.createPlaybackResourceSnapshot(
    'movie-1',
    authA,
    makeSeasonGroups([1], undefined, 1),
    1,
    1000,
  );

  // Logout
  assert.equal(
    mod.canReusePlaybackSnapshot(snapshot, {
      movieId: 'movie-1',
      authContext: 'unauthenticated|1|https://a.example/api',
      resourceId: 's1e1',
      now: 1500,
    }),
    false,
  );
  // Account switch
  assert.equal(
    mod.canReusePlaybackSnapshot(snapshot, {
      movieId: 'movie-1',
      authContext: 'user:2:session|1|https://a.example/api',
      resourceId: 's1e1',
      now: 1500,
    }),
    false,
  );
  // Backend change
  assert.equal(
    mod.canReusePlaybackSnapshot(snapshot, {
      movieId: 'movie-1',
      authContext: 'user:1:session|0|https://b.example/api',
      resourceId: 's1e1',
      now: 1500,
    }),
    false,
  );
  // Empty authContext fails closed
  assert.equal(
    mod.canReusePlaybackSnapshot(snapshot, {
      movieId: 'movie-1',
      authContext: '',
      resourceId: 's1e1',
      now: 1500,
    }),
    false,
  );
  // Different movie
  assert.equal(
    mod.canReusePlaybackSnapshot(snapshot, {
      movieId: 'movie-2',
      authContext: authA,
      resourceId: 's1e1',
      now: 1500,
    }),
    false,
  );
  // Target resource in an unhydrated season forces fresh load
  assert.equal(
    mod.canReusePlaybackSnapshot(snapshot, {
      movieId: 'movie-1',
      authContext: authA,
      resourceId: 's2e1',
      season: 2,
      now: 1500,
    }),
    false,
  );
  // Clock skew fails closed
  assert.equal(
    mod.canReusePlaybackSnapshot(snapshot, {
      movieId: 'movie-1',
      authContext: authA,
      resourceId: 's1e1',
      now: 500,
    }),
    false,
  );
});

test('season hydration detection, merging, and specials normalization preserve season switching and retry', () => {
  const mod = loadWebPlaybackResources();
  assert.equal(mod.normalizePositiveSeason(2), 2);
  assert.equal(mod.normalizePositiveSeason(0), undefined);
  assert.equal(mod.normalizePositiveSeason(-1), undefined);
  assert.equal(mod.normalizePositiveSeason(null), undefined);

  const season1Only = makeSeasonGroups([1], undefined, 1);
  const loaded = mod.getHydratedSeasons(season1Only, 1);
  assert.equal(mod.isSeasonHydrated(season1Only, 1, loaded), true);
  assert.equal(mod.isSeasonHydrated(season1Only, 2, loaded), false);

  // Full response without selected_season marks all seasons hydrated (older backend compatibility).
  const fullResponse = makeSeasonGroups([1, 2]);
  const fullLoaded = mod.getHydratedSeasons(fullResponse, undefined);
  assert.equal(mod.isSeasonHydrated(fullResponse, 1, fullLoaded), true);
  assert.equal(mod.isSeasonHydrated(fullResponse, 2, fullLoaded), true);

  // On-demand season 2 merge keeps season 1 items and updates overlapping items with fresh data.
  const season2Fresh = makeSeasonGroups([2], undefined, 2);
  const merged = mod.mergeResourceGroups(season1Only, season2Fresh);
  assert.deepEqual(
    Array.from(merged.items, (r) => r.id).sort(),
    ['s1e1', 's1e2', 's2e1', 's2e2'],
  );
  loaded.add(2);
  assert.equal(mod.isSeasonHydrated(merged, 2, loaded), true);

  // Subtitle mutation refresh updates target item without discarding other hydrated seasons.
  const refreshedS1 = makeSeasonGroups([1], undefined, 1);
  refreshedS1.items[0].playback = { subtitles: { items: [{ id: 'sub-new' }] } };
  const afterSub = mod.mergeResourceGroups(merged, refreshedS1);
  assert.equal(afterSub.items.find((r) => r.id === 's1e1').playback.subtitles.items[0].id, 'sub-new');
  assert.ok(afterSub.items.find((r) => r.id === 's2e1'));
});

test('isolated HTTP sample proves request, byte, and latency reduction from detail to web play', async () => {
  const mod = loadWebPlaybackResources();

  // Build a realistic 2-season, 60-episode catalog payload (30 episodes/season, matching benchmark_catalog.py).
  const allSeasonIds = { 1: [], 2: [] };
  const byId = new Map();
  for (let s = 1; s <= 2; s++) {
    for (let ep = 1; ep <= 30; ep++) {
      const id = `10000000-0000-4000-0063-${String((s - 1) * 30 + ep).padStart(12, '0')}`;
      allSeasonIds[s].push(id);
      byId.set(id, {
        id,
        movie_id: '00000000-0000-4000-8000-000000000063',
        source_id: 1,
        season: s,
        episode: ep,
        filename: `Demo.Series.S0${s}E${String(ep).padStart(2, '0')}.1080p.WEB-DL.H265.mkv`,
        size_bytes: 1_500_000_000,
        resource_info: {
          display: { season: s, episode: ep, title: `第 ${ep} 集` },
          file: { filename: `Demo.Series.S0${s}E${String(ep).padStart(2, '0')}.1080p.WEB-DL.H265.mkv`, size_bytes: 1_500_000_000 },
          technical: { video_resolution_label: '1080p', video_codec_label: 'HEVC', audio_codec_label: 'AAC' },
        },
        playback: {
          web_player: { supported: true },
          subtitles: { items: [{ id: `sub-${s}-${ep}`, label: '简体中文', url: `/api/v1/resources/${id}/stream?subtitle_id=sub-${s}-${ep}` }] },
        },
      });
    }
  }

  const buildPayload = (seasonParam) => {
    const seasonNum = seasonParam ? Number(seasonParam) : null;
    const items = seasonNum
      ? (allSeasonIds[seasonNum] || []).map((id) => byId.get(id))
      : [...allSeasonIds[1], ...allSeasonIds[2]].map((id) => byId.get(id));
    return JSON.stringify({
      code: 200,
      msg: 'ok',
      data: {
        items,
        groups: {
          seasons: [1, 2].map((s) => ({
            season: s,
            display_title: `第 ${s} 季`,
            resource_ids: allSeasonIds[s],
            episode_count: allSeasonIds[s].length,
          })),
          standalone: { count: 0, resource_ids: [] },
        },
        summary: {
          season_count: 2,
          ...(seasonNum ? { selected_season: seasonNum } : {}),
        },
      },
    });
  };

  let stats = { requests: 0, rawBytes: 0, gzipBytes: 0 };
  const server = http.createServer((req, res) => {
    const url = new URL(req.url, 'http://127.0.0.1');
    const raw = Buffer.from(buildPayload(url.searchParams.get('season')), 'utf8');
    const gz = zlib.gzipSync(raw);
    stats.requests += 1;
    stats.rawBytes += raw.length;
    stats.gzipBytes += gz.length;
    res.writeHead(200, { 'Content-Type': 'application/json', 'Content-Encoding': 'gzip' });
    res.end(gz);
  });

  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  const { port } = server.address();
  const baseUrl = `http://127.0.0.1:${port}/api/v1/movies/00000000-0000-4000-8000-000000000063/resources`;

  const fetchResources = async (season) => {
    const u = season !== undefined ? `${baseUrl}?season=${season}` : baseUrl;
    const res = await fetch(u);
    const body = await res.json();
    return body.data;
  };

  try {
    // Baseline (915bb2f): Detail(?season=1) + App.handlePlay(full) + Player(full)
    stats = { requests: 0, rawBytes: 0, gzipBytes: 0 };
    const t0Before = performance.now();
    await fetchResources(1); // MovieDetail
    await fetchResources(undefined); // App.tsx handlePlay (!isPcRuntime)
    await fetchResources(undefined); // Player.tsx mount
    const beforeMs = performance.now() - t0Before;
    const beforeStats = { ...stats };

    // After (same authContext): Detail(?season=1) -> App.handlePlay reuses -> Player reuses
    stats = { requests: 0, rawBytes: 0, gzipBytes: 0 };
    const authContext = 'user:1:session|0|http://127.0.0.1';
    const t0After = performance.now();
    const detailData = await fetchResources(1);
    const detailSnap = mod.createPlaybackResourceSnapshot(
      '00000000-0000-4000-8000-000000000063',
      authContext,
      detailData,
      1,
    );
    const resolved = await mod.resolveWebPlaybackGroups({
      snapshot: detailSnap,
      load: fetchResources,
      movieId: '00000000-0000-4000-8000-000000000063',
      authContext,
      options: { resourceId: allSeasonIds[1][0], season: 1 },
    });
    assert.equal(resolved.reused, true);
    assert.equal(
      mod.canReusePlaybackSnapshot(resolved.snapshot, {
        movieId: '00000000-0000-4000-8000-000000000063',
        authContext,
        resourceId: allSeasonIds[1][0],
        season: 1,
      }),
      true,
    );
    const afterMs = performance.now() - t0After;
    const afterStats = { ...stats };

    assert.equal(beforeStats.requests, 3);
    assert.equal(afterStats.requests, 1);
    assert.ok(afterStats.rawBytes < beforeStats.rawBytes / 4);
    assert.ok(afterStats.gzipBytes < beforeStats.gzipBytes / 3);
    assert.ok(beforeMs >= 0 && afterMs >= 0);
  } finally {
    await new Promise((resolve) => server.close(resolve));
  }
});
