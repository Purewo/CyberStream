import assert from 'node:assert/strict';
import fs from 'node:fs';
import vm from 'node:vm';
import test from 'node:test';
import React from 'react';
import * as jsxRuntime from 'react/jsx-runtime';
import { renderToStaticMarkup } from 'react-dom/server';
import ts from 'typescript';

function loadTsModule(relativePath, mocks = {}, globals = {}) {
  const source = fs.readFileSync(new URL(`../src/${relativePath}`, import.meta.url), 'utf8');
  const code = ts.transpileModule(source, {
    compilerOptions: {
      target: ts.ScriptTarget.ES2022,
      module: ts.ModuleKind.CommonJS,
      jsx: ts.JsxEmit.ReactJSX,
    },
  }).outputText;

  const moduleObj = { exports: {} };
  vm.runInNewContext(
    code,
    {
      exports: moduleObj.exports,
      module: moduleObj,
      console,
      URL,
      Date,
      Math,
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

const seasonTitle = loadTsModule('utils/seasonTitle.ts');

test('ordinary season (screenshot case) keeps series title and shows season label underneath', () => {
  const res = seasonTitle.resolveSeasonCardTitles('剑来', 2, '第 2 季', null);
  assert.deepEqual({ ...res }, {
    title: '剑来',
    seasonLabel: '第 2 季',
    fullTitle: '剑来 · 第 2 季',
  });

  assert.equal(seasonTitle.resolveSeasonCardTitles('剑来', 2, 'Season 2', null).seasonLabel, '第 2 季');
  assert.equal(seasonTitle.resolveSeasonCardTitles('剑来', 2, 'S02', null).seasonLabel, '第 2 季');
});

test('display_title that already includes series name avoids duplicate series or season labels', () => {
  assert.deepEqual({ ...seasonTitle.resolveSeasonCardTitles('剑来', 2, '剑来 第 2 季', null) }, {
    title: '剑来',
    seasonLabel: '第 2 季',
    fullTitle: '剑来 · 第 2 季',
  });

  assert.deepEqual({ ...seasonTitle.resolveSeasonCardTitles('剑来', 2, '剑来：第2季 剑气长城', null) }, {
    title: '剑来',
    seasonLabel: '第 2 季 · 剑气长城',
    fullTitle: '剑来 · 第 2 季 · 剑气长城',
  });

  assert.deepEqual({ ...seasonTitle.resolveSeasonCardTitles('剑来', 2, '剑来', null) }, {
    title: '剑来',
    seasonLabel: '第 2 季',
    fullTitle: '剑来 · 第 2 季',
  });
});

test('custom season subtitle is preserved cleanly alongside season number without duplication', () => {
  assert.deepEqual({ ...seasonTitle.resolveSeasonCardTitles('鬼灭之刃', 2, '游郭篇', null) }, {
    title: '鬼灭之刃',
    seasonLabel: '第 2 季 · 游郭篇',
    fullTitle: '鬼灭之刃 · 第 2 季 · 游郭篇',
  });

  assert.deepEqual({ ...seasonTitle.resolveSeasonCardTitles('剑来', 2, '第 2 季 · 剑气长城', null) }, {
    title: '剑来',
    seasonLabel: '第 2 季 · 剑气长城',
    fullTitle: '剑来 · 第 2 季 · 剑气长城',
  });
});

test('empty or missing titles fall back cleanly without losing series name or season number', () => {
  assert.deepEqual({ ...seasonTitle.resolveSeasonCardTitles('剑来', 2, '', null) }, {
    title: '剑来',
    seasonLabel: '第 2 季',
    fullTitle: '剑来 · 第 2 季',
  });

  assert.deepEqual({ ...seasonTitle.resolveSeasonCardTitles('剑来', 3, '   ', '   ') }, {
    title: '剑来',
    seasonLabel: '第 3 季',
    fullTitle: '剑来 · 第 3 季',
  });

  assert.deepEqual({ ...seasonTitle.resolveSeasonCardTitles('', 1, '', null) }, {
    title: 'Unknown Title',
    seasonLabel: '第 1 季',
    fullTitle: 'Unknown Title · 第 1 季',
  });
});

test('specials (season 0) format cleanly and avoid duplicating 特别篇', () => {
  assert.deepEqual({ ...seasonTitle.resolveSeasonCardTitles('进击的巨人', 0, '特别篇', null) }, {
    title: '进击的巨人',
    seasonLabel: '特别篇',
    fullTitle: '进击的巨人 · 特别篇',
  });

  assert.deepEqual({ ...seasonTitle.resolveSeasonCardTitles('进击的巨人', 0, 'Specials', null) }, {
    title: '进击的巨人',
    seasonLabel: '特别篇',
    fullTitle: '进击的巨人 · 特别篇',
  });

  assert.deepEqual({ ...seasonTitle.resolveSeasonCardTitles('鬼灭之刃', 0, '无限列车特别篇', null) }, {
    title: '鬼灭之刃',
    seasonLabel: '无限列车特别篇',
    fullTitle: '鬼灭之刃 · 无限列车特别篇',
  });

  assert.deepEqual({ ...seasonTitle.resolveSeasonCardTitles('鬼灭之刃', 0, '番外剧场', null) }, {
    title: '鬼灭之刃',
    seasonLabel: '特别篇 · 番外剧场',
    fullTitle: '鬼灭之刃 · 特别篇 · 番外剧场',
  });

  assert.deepEqual({ ...seasonTitle.resolveSeasonCardTitles('鬼灭之刃', 0, '鬼灭之刃 特别篇：游郭前夜', null) }, {
    title: '鬼灭之刃',
    seasonLabel: '特别篇 · 游郭前夜',
    fullTitle: '鬼灭之刃 · 特别篇 · 游郭前夜',
  });
});

test('mapSeasonCardToUi preserves parent id-S{n}, target_season, series title, and season_label', () => {
  const core = loadTsModule('api/core.ts', {
    '../constants/index': { API_BASE: '/api' },
    '../platform': {
      getApiBase: () => 'https://media.example.invalid/api',
      storage: () => ({ get: () => 'dev-id', set() {} }),
    },
    '../utils/index': {
      formatBytes: () => '1 GB',
      toast: { error() {}, info() {}, success() {} },
    },
    '../utils/seasonTitle': seasonTitle,
  });

  const parent = {
    id: 'movie-42',
    title: '剑来',
    rating: 8.3,
    year: 2024,
    poster_url: '/api/v1/images/poster.jpg',
    has_multi_season_content: true,
  };
  const sc = {
    id: 'sc-2',
    movie_id: 'movie-42',
    season: 2,
    title: null,
    display_title: '第 2 季',
    overview: null,
    air_date: '2024-08-15',
    poster_url: '/api/v1/images/s2.jpg',
    poster_source: 'season',
    has_distinct_poster: true,
    resource_count: 10,
    available_episode_count: 10,
    episode_count: 26,
    episode_numbers: [1, 2],
    primary_resource_id: 'res-1',
    has_manual_metadata: false,
    has_metadata: true,
    metadata_edited_at: null,
  };

  const seasonMovie = core.mapSeasonCardToUi(sc, parent);
  assert.equal(seasonMovie.id, 'movie-42-S2');
  assert.equal(seasonMovie.target_season, 2);
  assert.equal(seasonMovie.title, '剑来');
  assert.equal(seasonMovie.season_label, '第 2 季');

  const ordinaryMovie = core.mapApiMovieToUi({ id: 'm-1', title: '星际穿越', rating: 9.4, year: 2014 });
  assert.equal(ordinaryMovie.title, '星际穿越');
  assert.equal(ordinaryMovie.season_label, undefined);
});

test('MovieCard renders series title, season_label, full tooltip, and PLAY button while leaving ordinary movies unchanged', () => {
  const iconStub = (name) => (props) => React.createElement('svg', { 'data-icon': name, ...props });
  const lucideIcons = new Proxy({}, { get: (_t, prop) => iconStub(String(prop)) });

  const { MovieCard } = loadTsModule('components/movies/Cards.tsx', {
    react: React,
    'react/jsx-runtime': jsxRuntime,
    'lucide-react': lucideIcons,
    '../ui/CyberComponents': {
      TechBadge: ({ children, className }) => React.createElement('span', { className }, children),
    },
    '../ui/ResilientImage': {
      ResilientImage: ({ alt, className }) => React.createElement('img', { alt, className }),
      uniqueImageSources: (list) => list.filter(Boolean),
    },
    '../../utils/seasonTitle': seasonTitle,
  });

  const seasonHtml = renderToStaticMarkup(
    React.createElement(MovieCard, {
      movie: {
        id: 'movie-42-S2',
        title: '非常非常长的多季动漫剧集名称用于验证窄卡片省略号',
        season_label: '第 2 季 · 剑气长城',
        rating: '8.3',
        year: 2024,
        cover_url: 'https://media.example.invalid/s2.jpg',
        tech_specs: { resolution: '4K' },
      },
      onClick() {},
    }),
  );

  assert.ok(seasonHtml.includes('非常非常长的多季动漫剧集名称用于验证窄卡片省略号'));
  assert.ok(seasonHtml.includes('第 2 季 · 剑气长城'));
  assert.ok(seasonHtml.includes('title="非常非常长的多季动漫剧集名称用于验证窄卡片省略号 · 第 2 季 · 剑气长城"'));
  assert.ok(seasonHtml.includes('PLAY'));

  const ordinaryHtml = renderToStaticMarkup(
    React.createElement(MovieCard, {
      movie: {
        id: 'm-1',
        title: '星际穿越',
        rating: '9.4',
        year: 2014,
        cover_url: 'https://media.example.invalid/m1.jpg',
      },
      onClick() {},
    }),
  );

  assert.ok(ordinaryHtml.includes('星际穿越'));
  assert.ok(ordinaryHtml.includes('title="星际穿越"'));
  assert.ok(!ordinaryHtml.includes('text-cyan-200/90'), 'Ordinary movie must not render season subtitle row');
});
