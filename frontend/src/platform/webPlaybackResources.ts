import type { MovieResourceGroups, PlayOptions, Resource } from '../types';
import { loadPlaybackGroups } from './nativeResources';

export const PLAYBACK_SNAPSHOT_TTL_MS = 60_000;

export interface PlaybackResourceSnapshot {
  movieId: string;
  authContext: string;
  groups: MovieResourceGroups;
  requestedSeason?: number;
  fetchedAt: number;
}

export type LoadMovieResources = (season?: number) => Promise<MovieResourceGroups | null>;

export function normalizeRealMovieId(id: string | number): string {
  const raw = String(id);
  return raw.includes('-S') ? raw.split('-S')[0] : raw;
}

export function normalizePositiveSeason(season?: number | null): number | undefined {
  return typeof season === 'number' && Number.isInteger(season) && season > 0 ? season : undefined;
}

export function createPlaybackResourceSnapshot(
  movieId: string | number,
  authContext: string,
  groups: MovieResourceGroups,
  requestedSeason?: number | null,
  fetchedAt: number = Date.now(),
): PlaybackResourceSnapshot {
  return {
    movieId: normalizeRealMovieId(movieId),
    authContext,
    groups,
    requestedSeason: normalizePositiveSeason(requestedSeason),
    fetchedAt,
  };
}

export function getHydratedSeasons(
  groups: MovieResourceGroups | null | undefined,
  requestedSeason?: number | null,
): Set<number> {
  const hydrated = new Set<number>();
  if (!groups) return hydrated;

  const itemIds = new Set((groups.items || []).map((item) => item.id));
  const seasons = groups.groups?.seasons || [];
  const selectedSeason = (groups as any).summary?.selected_season;
  const normalizedRequested = normalizePositiveSeason(requestedSeason);

  if (typeof selectedSeason === 'number') {
    hydrated.add(selectedSeason);
  }
  if (normalizedRequested !== undefined) {
    hydrated.add(normalizedRequested);
  }

  for (const sg of seasons) {
    if ((sg.resource_ids || []).some((id) => itemIds.has(id))) {
      hydrated.add(sg.season);
    }
  }

  // Full unfiltered fetch hydrates every season returned by the backend.
  if (normalizedRequested === undefined && selectedSeason === undefined) {
    for (const sg of seasons) {
      hydrated.add(sg.season);
    }
  }

  return hydrated;
}

export function isSeasonHydrated(
  groups: MovieResourceGroups | null | undefined,
  season: number,
  loadedSeasons: ReadonlySet<number>,
): boolean {
  if (!groups) return false;
  if (loadedSeasons.has(season)) return true;
  const sg = groups.groups?.seasons?.find((s) => s.season === season);
  if (!sg || (sg.resource_ids?.length || 0) === 0) return true;
  const itemIds = new Set((groups.items || []).map((item) => item.id));
  return sg.resource_ids.some((id) => itemIds.has(id));
}

export function canReusePlaybackSnapshot(
  snapshot: PlaybackResourceSnapshot | null | undefined,
  params: {
    movieId: string | number;
    authContext: string;
    resourceId?: string;
    season?: number;
    now?: number;
    ttlMs?: number;
  },
): snapshot is PlaybackResourceSnapshot {
  if (!snapshot || !params.authContext) return false;
  if (snapshot.authContext !== params.authContext) return false;
  if (snapshot.movieId !== normalizeRealMovieId(params.movieId)) return false;

  const now = params.now ?? Date.now();
  const ttlMs = params.ttlMs ?? PLAYBACK_SNAPSHOT_TTL_MS;
  const age = now - snapshot.fetchedAt;
  if (!Number.isFinite(age) || age < 0 || age > ttlMs) return false;

  const items = snapshot.groups?.items || [];
  if (items.length === 0) return false;

  if (params.resourceId) {
    return items.some((item) => item.id === params.resourceId);
  }

  const targetSeason = normalizePositiveSeason(params.season);
  if (targetSeason !== undefined) {
    const hydrated = getHydratedSeasons(snapshot.groups, snapshot.requestedSeason);
    return isSeasonHydrated(snapshot.groups, targetSeason, hydrated);
  }

  return true;
}

export async function resolveWebPlaybackGroups(params: {
  snapshot?: PlaybackResourceSnapshot | null;
  load: LoadMovieResources;
  movieId: string | number;
  authContext: string;
  options: PlayOptions;
  now?: number;
  ttlMs?: number;
}): Promise<{
  groups: MovieResourceGroups | null;
  snapshot: PlaybackResourceSnapshot | null;
  reused: boolean;
}> {
  if (
    canReusePlaybackSnapshot(params.snapshot, {
      movieId: params.movieId,
      authContext: params.authContext,
      resourceId: params.options.resourceId,
      season: params.options.season,
      now: params.now,
      ttlMs: params.ttlMs,
    })
  ) {
    return {
      groups: params.snapshot.groups,
      snapshot: params.snapshot,
      reused: true,
    };
  }

  const groups = await loadPlaybackGroups(params.load, params.options);
  if (!groups) {
    return { groups: null, snapshot: null, reused: false };
  }

  const requestedSeason =
    (groups as any).summary?.selected_season ?? normalizePositiveSeason(params.options.season);
  const nextSnapshot = createPlaybackResourceSnapshot(
    params.movieId,
    params.authContext,
    groups,
    requestedSeason,
    params.now ?? Date.now(),
  );
  return {
    groups,
    snapshot: nextSnapshot,
    reused: false,
  };
}

export function mergeResourceGroups(
  prev: MovieResourceGroups | null,
  fresh: MovieResourceGroups,
): MovieResourceGroups {
  if (!prev) return fresh;

  const byId = new Map<string, Resource>();
  for (const item of prev.items || []) byId.set(item.id, item);
  for (const item of fresh.items || []) byId.set(item.id, item);

  const prevSeasons = prev.groups?.seasons || [];
  const freshSeasons = fresh.groups?.seasons || [];
  const mergedSeasons = prevSeasons.map((ps) => {
    const updated = freshSeasons.find((fs) => fs.season === ps.season);
    if (updated && (updated.resource_ids?.length || 0) > 0) {
      return { ...ps, ...updated };
    }
    return ps;
  });
  for (const fs of freshSeasons) {
    if (!mergedSeasons.some((ms) => ms.season === fs.season)) {
      mergedSeasons.push(fs);
    }
  }

  return {
    ...prev,
    ...fresh,
    items: Array.from(byId.values()),
    groups: {
      ...prev.groups,
      ...fresh.groups,
      seasons: mergedSeasons,
      standalone: fresh.groups?.standalone ?? prev.groups?.standalone,
    },
    summary: fresh.summary ?? prev.summary,
  };
}
