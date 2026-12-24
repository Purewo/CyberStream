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
      setTimeout,
      clearTimeout,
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

const navbarState = loadTsModule('components/layout/navbarState.ts');

function loadNavbar({ matchesDesktop = true } = {}) {
  const iconStub = (name) => (props) => React.createElement('svg', { 'data-icon': name, ...props });
  const lucideIcons = new Proxy(
    {},
    {
      get(_target, prop) {
        return iconStub(String(prop));
      },
    },
  );
  const matchMedia = (query) => {
    assert.equal(query, navbarState.DESKTOP_MEDIA_QUERY);
    return {
      matches: matchesDesktop,
      addEventListener() {},
      removeEventListener() {},
      addListener() {},
      removeListener() {},
    };
  };

  return loadTsModule(
    'components/layout/Navbar.tsx',
    {
      react: React,
      'react/jsx-runtime': jsxRuntime,
      'react-dom': { flushSync: (fn) => fn() },
      'lucide-react': lucideIcons,
      '../../api': { systemService: { getScanStatus: async () => null } },
      '../ui/BrandMark': {
        BrandMark: ({ text, ariaLabel }) =>
          React.createElement('button', { type: 'button', 'aria-label': ariaLabel }, text),
      },
      './navbarState': navbarState,
    },
    { window: { matchMedia } },
  ).default;
}

test('normalizeSearchQuery trims whitespace and rejects empty input', () => {
  assert.equal(navbarState.normalizeSearchQuery('  星际穿越 \t\n '), '星际穿越');
  assert.equal(navbarState.normalizeSearchQuery('   '), '');
  assert.equal(navbarState.normalizeSearchQuery(''), '');
});

test('getInitialMobileSearchValue backfills searchQuery only on the search view', () => {
  assert.equal(navbarState.getInitialMobileSearchValue('search', '沙丘'), '沙丘');
  assert.equal(navbarState.getInitialMobileSearchValue('home', '沙丘'), '');
  assert.equal(navbarState.getInitialMobileSearchValue('history', '沙丘'), '');
  assert.equal(navbarState.getInitialMobileSearchValue('profile', '沙丘'), '');
});

test('shouldCloseMobileSearchOnKeyDown closes on Escape only when not composing IME input', () => {
  assert.equal(navbarState.shouldCloseMobileSearchOnKeyDown('Escape', false), true);
  assert.equal(navbarState.shouldCloseMobileSearchOnKeyDown('Escape', true), false);
  assert.equal(navbarState.shouldCloseMobileSearchOnKeyDown('Enter', false), false);
});

test('reconcileNavbarViewportState cleans up overlays when crossing the md breakpoint', () => {
  assert.deepEqual(
    { ...navbarState.reconcileNavbarViewportState({ isMobileSearchOpen: true, showNotifications: true }, true) },
    { isMobileSearchOpen: false, showNotifications: true },
  );
  assert.deepEqual(
    { ...navbarState.reconcileNavbarViewportState({ isMobileSearchOpen: true, showNotifications: true }, false) },
    { isMobileSearchOpen: true, showNotifications: false },
  );
});

test('createLatestSearchRunner trims queries, ignores blank input, and prevents stale results from overwriting newer searches', async () => {
  const started = [];
  const applied = [];
  const errors = [];
  const pending = new Map();

  const runSearch = navbarState.createLatestSearchRunner({
    onStart: (query) => started.push(query),
    search: (query) =>
      new Promise((resolve, reject) => {
        pending.set(query, { resolve, reject });
      }),
    onSuccess: (results, query) => applied.push({ query, results }),
    onError: (err, query) => errors.push({ query, err }),
  });

  // Blank queries must be ignored completely
  assert.equal(await runSearch('   \t '), false);
  assert.deepEqual(started, []);
  assert.equal(pending.size, 0);

  // Overlapping searches: second finishes before first
  const firstPromise = runSearch('  银翼杀手  ');
  const secondPromise = runSearch(' 黑客帝国 ');
  assert.deepEqual(started, ['银翼杀手', '黑客帝国']);

  pending.get('黑客帝国').resolve([{ id: 'new' }]);
  assert.equal(await secondPromise, true);
  assert.deepEqual(applied, [{ query: '黑客帝国', results: [{ id: 'new' }] }]);

  // Stale first response resolves later and must be discarded
  pending.get('银翼杀手').resolve([{ id: 'stale' }]);
  assert.equal(await firstPromise, false);
  assert.deepEqual(applied, [{ query: '黑客帝国', results: [{ id: 'new' }] }]);

  // Stale error must also be discarded when superseded by a newer search
  const errPromise = runSearch('老词');
  const latestPromise = runSearch('新词');
  pending.get('新词').resolve([{ id: 'latest' }]);
  assert.equal(await latestPromise, true);
  pending.get('老词').reject(new Error('stale network failure'));
  assert.equal(await errPromise, false);
  assert.deepEqual(errors, []);
  assert.deepEqual(applied[applied.length - 1], { query: '新词', results: [{ id: 'latest' }] });
});

test('Navbar renders mobile (< md) topbar with only Search, History, Profile and preserves desktop (>= md) layout', () => {
  const Navbar = loadNavbar({ matchesDesktop: false });
  const html = renderToStaticMarkup(
    React.createElement(Navbar, {
      onNavigate() {},
      currentView: 'history',
      onSearch() {},
      onProfile() {},
      notifications: [{ id: '1', type: 'system', title: 'Notice', desc: 'Body', time: 'now' }],
      searchQuery: '沙丘',
      activeLibraryId: null,
      hideLogo: false,
    }),
  );

  // Extract mobile action block (flex md:hidden) and desktop action block (hidden md:flex)
  const mobileBlockMatch = html.match(/<div class="flex md:hidden[^"]*">([\s\S]*?)<\/div><div class="hidden md:flex/);
  assert.ok(mobileBlockMatch, 'Mobile action container (flex md:hidden) should exist');
  const mobileBlock = mobileBlockMatch[1];

  const labels = Array.from(mobileBlock.matchAll(/aria-label="([^"]+)"/g), (m) => m[1]);
  assert.deepEqual(labels, ['搜索', '观看历史', '个人中心']);
  assert.ok(!mobileBlock.includes('data-icon="Trophy"'), 'Mobile topbar must hide Trophy/Leaderboard');
  assert.ok(!mobileBlock.includes('data-icon="Bell"'), 'Mobile topbar must hide Notification Bell');
  assert.ok(!mobileBlock.includes('bg-red-500'), 'Mobile topbar must hide Notification red dot');
  assert.ok(mobileBlock.includes('aria-label="观看历史" aria-current="page"'), 'History active state should be marked');
  assert.ok(mobileBlock.includes('w-12 h-12'), 'Mobile buttons should have 48px touch targets');

  // Desktop controls remain intact inside hidden md:flex
  assert.ok(html.includes('SEARCH ENTITY...'), 'Desktop search box must remain present');
  assert.ok(html.includes('data-icon="Trophy"'), 'Desktop Trophy must remain present');
  assert.ok(html.includes('data-icon="Bell"'), 'Desktop Bell must remain present');
  assert.ok(html.includes('首页') && html.includes('片库') && html.includes('专辑'), 'Desktop capsule nav must remain present');
});

test('Navbar supports hideLogo=true without breaking right-aligned actions', () => {
  const Navbar = loadNavbar({ matchesDesktop: false });
  const html = renderToStaticMarkup(
    React.createElement(Navbar, {
      onNavigate() {},
      currentView: 'home',
      onSearch() {},
      onProfile() {},
      notifications: [],
      searchQuery: '',
      hideLogo: true,
    }),
  );

  assert.ok(!html.includes('CyberStream home'), 'BrandMark should be hidden when hideLogo=true');
  assert.ok(html.includes('class="flex md:hidden items-center gap-1 ml-auto'), 'Mobile actions stay right-aligned via ml-auto');
  assert.ok(html.includes('class="hidden md:flex items-center gap-6 ml-auto'), 'Desktop actions stay right-aligned via ml-auto');
});

test('Navbar mobile search form uses synchronous flushSync focus and required input attributes', () => {
  const navbarSource = fs.readFileSync(new URL('../src/components/layout/Navbar.tsx', import.meta.url), 'utf8');
  assert.ok(navbarSource.includes('flushSync('), 'Navbar should use flushSync to mount mobile search inside tap gesture');
  assert.ok(navbarSource.includes('type="search"'), 'Mobile search input should use type="search"');
  assert.ok(navbarSource.includes('enterKeyHint="search"'), 'Mobile search input should set enterKeyHint="search"');
  assert.ok(navbarSource.includes('autoComplete="off"'), 'Mobile search input should set autoComplete="off"');
  assert.ok(navbarSource.includes('role="search"'), 'Mobile search form should declare role="search"');

  const appSource = fs.readFileSync(new URL('../src/App.tsx', import.meta.url), 'utf8');
  assert.ok(appSource.includes('searchQuery={searchQuery}'), 'App.tsx must pass searchQuery to Navbar');
});
