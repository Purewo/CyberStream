import assert from 'node:assert/strict';
import test from 'node:test';
import { episodeTitle, specialTitle } from '../src/episodeTitle.ts';

const source = (title, extra = {}) => ({
  resource_info: {
    display: { title, has_manual_metadata: true, episode_label: 'S02E01', ...extra },
    file: { filename: 'video.mkv' },
  },
});

test('preserves custom title without changing episode identity', () => {
  const res = source('  前瞻篇  ', { episode: 1 });
  assert.equal(episodeTitle(res), '前瞻篇');
  assert.equal(res.resource_info.display.episode, 1);
});

test('empty titles and API fallback labels keep the numbered button', () => {
  for (const title of [null, '', '  ', 'S02E01', 'video.mkv']) {
    assert.equal(episodeTitle(source(title)), undefined);
  }
  assert.equal(episodeTitle({}), undefined);
});

test('a named alternative source can supply the group title', () => {
  const sources = [source('S02E01'), source('特别篇')];
  assert.equal(sources.map(episodeTitle).find(Boolean), '特别篇');
});

test('unnumbered season special keeps title even with misleading filename', () => {
  const res = source('特别篇：长夜将至', { episode_label: null });
  res.resource_info.file.filename = 'S02E12-SP.mp4';
  assert.equal(specialTitle(res, null, true), '特别篇：长夜将至');
  assert.equal(specialTitle(res, undefined, true), '特别篇：长夜将至');
  assert.equal(specialTitle(res, 0, true), undefined);
  assert.equal(specialTitle(res, 12, true), undefined);
  assert.equal(specialTitle(res, null, false), undefined);
  assert.equal(specialTitle(source('video.mkv'), null, true), undefined);
});
