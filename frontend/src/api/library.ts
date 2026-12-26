import { getApiBase } from '../platform';
import { fetchApi, fetchApiRaw, mapApiMovieToUi, mapSeasonCardToUi, getDeviceId, ApiPagination, ApiMovieSimple, ApiMovieDetailed, ApiResponse, ApiMovieList } from './core';
import { Movie, Episode, HistoryItem, Notification, Resource, Genre, TechSpecs, FilterDictionaries } from '../types/index';

import { movieService } from './movie';
export const libraryService = {
  getLibraries: async (): Promise<import('../types/index').Library[]> => {
    const data = await fetchApi<import('../types/index').Library[]>('/v1/libraries');
    return data || [];
  },
  
  createLibrary: async (name: string, slug: string, description?: string): Promise<number | null> => {
    const res = await libraryService.createLibraryWithResult(name, slug, description);
    return res.ok && typeof res.id === 'number' ? res.id : null;
  },

  createLibraryWithResult: async (
    name: string,
    slug: string,
    description?: string,
  ): Promise<{ ok: boolean; id?: number; msg?: string; code?: number; status: number }> => {
    const res = await fetchApiRaw<{ id: number }>('/v1/libraries', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ name, slug, description }),
    });
    if (res.ok && typeof res.data?.id === 'number') {
      return { ok: true, id: res.data.id, code: res.code, status: res.status };
    }
    return { ok: false, msg: res.msg || `HTTP ${res.status}`, code: res.code, status: res.status };
  },

  updateLibrary: async (id: number, data: any): Promise<boolean> => {
    try {
      const res = await fetch(`${getApiBase()}/v1/libraries/${id}`, {
        method: 'PATCH',
        credentials: 'include',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(data)
      });
      return res.ok;
    } catch {
      return false;
    }
  },

  deleteLibrary: async (id: number): Promise<boolean> => {
    try {
      const res = await fetch(`${getApiBase()}/v1/libraries/${id}`, {
        method: 'DELETE',
        credentials: 'include'
      });
      return res.ok;
    } catch {
      return false;
    }
  },

  getLibrarySources: async (id: number): Promise<import('../types/index').LibrarySourceBinding[]> => {
    const data = await fetchApi<import('../types/index').LibrarySourceBinding[]>(`/v1/libraries/${id}/sources`);
    return data || [];
  },

  bindLibrarySource: async (libraryId: number, sourceId: number, rootPath: string = '/'): Promise<boolean> => {
    const res = await libraryService.bindLibrarySourceWithResult(libraryId, sourceId, rootPath);
    return res.ok;
  },

  bindLibrarySourceWithResult: async (
    libraryId: number,
    sourceId: number,
    rootPath: string = '/',
  ): Promise<{ ok: boolean; msg?: string; code?: number; status: number }> => {
    const res = await fetchApiRaw<unknown>(`/v1/libraries/${libraryId}/sources`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ source_id: sourceId, root_path: rootPath }),
    });
    if (res.ok) return { ok: true, code: res.code, status: res.status };
    return { ok: false, msg: res.msg || `HTTP ${res.status}`, code: res.code, status: res.status };
  },

  /**
   * 个人库显式共享列表：GET /v1/libraries/{id}/shares
   * 兼容旧后端（404/405/501 返回 unsupported=true，不崩溃）。
   */
  getLibraryShares: async (
    libraryId: number,
  ): Promise<{
    ok: boolean;
    items: import('../types/index').LibraryShareItem[];
    unsupported?: boolean;
    status: number;
    msg?: string;
  }> => {
    const res = await fetchApiRaw<any>(`/v1/libraries/${libraryId}/shares`, { cache: 'no-store' });
    if (res.status === 404 || res.status === 405 || res.status === 501) {
      return { ok: false, items: [], unsupported: true, status: res.status, msg: res.msg };
    }
    if (!res.ok) {
      return { ok: false, items: [], status: res.status, msg: res.msg || `HTTP ${res.status}` };
    }
    const rawItems = Array.isArray(res.data)
      ? res.data
      : Array.isArray(res.data?.items)
        ? res.data.items
        : [];
    const items: import('../types/index').LibraryShareItem[] = rawItems
      .filter((item: any) => item && typeof item.user_id === 'number')
      .map((item: any) => ({
        id: item.id,
        library_id: item.library_id ?? libraryId,
        user_id: item.user_id,
        username: String(item.username || item.user?.username || ''),
        display_name: item.display_name ?? item.user?.display_name ?? null,
        permission: item.permission || item.mode || 'read',
        created_at: item.created_at ?? null,
      }));
    return { ok: true, items, status: res.status };
  },

  /**
   * 显式共享个人库给指定用户：POST /v1/libraries/{id}/shares
   */
  shareLibrary: async (
    libraryId: number,
    target: { username?: string; userId?: number },
  ): Promise<{ ok: boolean; unsupported?: boolean; status: number; msg?: string; data?: any }> => {
    const body: Record<string, unknown> = {};
    if (target.username) body.username = target.username.trim();
    if (typeof target.userId === 'number') body.user_id = target.userId;
    const res = await fetchApiRaw<any>(`/v1/libraries/${libraryId}/shares`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(body),
    });
    if (res.status === 404 || res.status === 405 || res.status === 501) {
      return { ok: false, unsupported: true, status: res.status, msg: res.msg };
    }
    if (res.ok) return { ok: true, status: res.status, data: res.data };
    return { ok: false, status: res.status, msg: res.msg || `HTTP ${res.status}` };
  },

  /**
   * 撤销个人库共享：DELETE /v1/libraries/{id}/shares/{targetUserId}
   */
  revokeLibraryShare: async (
    libraryId: number,
    targetUserId: number,
  ): Promise<{ ok: boolean; unsupported?: boolean; status: number; msg?: string }> => {
    const res = await fetchApiRaw<unknown>(`/v1/libraries/${libraryId}/shares/${targetUserId}`, {
      method: 'DELETE',
    });
    if (res.status === 404 || res.status === 405 || res.status === 501) {
      return { ok: false, unsupported: true, status: res.status, msg: res.msg };
    }
    if (res.ok) return { ok: true, status: res.status };
    return { ok: false, status: res.status, msg: res.msg || `HTTP ${res.status}` };
  },

  unbindLibrarySource: async (libraryId: number, bindingId: number): Promise<boolean> => {
    try {
      const res = await fetch(`${getApiBase()}/v1/libraries/${libraryId}/sources/${bindingId}`, {
        method: 'DELETE',
        credentials: 'include'
      });
      return res.ok;
    } catch {
      return false;
    }
  },

  getFilteredMovies: async (libraryId: number, limit = 20, page = 1, genre?: string, sort_by?: string, order?: string, country?: string, year?: string): Promise<{ items: Movie[], meta?: ApiPagination }> => {
    let url = `/v1/libraries/${libraryId}/movies?page=${page}&page_size=${limit}`;
    if (genre && genre !== '全部类型') url += `&genre=${encodeURIComponent(genre)}`;
    if (country && country !== 'all' && country !== '全部地区') url += `&country=${encodeURIComponent(country)}`;
    if (year && year !== 'all' && year !== '全部年份') url += `&year=${encodeURIComponent(year)}`;
    if (sort_by) url += `&sort_by=${sort_by}`;
    if (order) url += `&order=${order}`;

    const data = await fetchApi<ApiMovieList>(url);
    if (!data) return { items: [] };

    return {
      items: movieService.flattenMovies(data.items),
      meta: data.pagination
    };
  },

  getFilters: async (libraryId: number): Promise<FilterDictionaries | null> => {
    const data = await fetchApi<FilterDictionaries>(`/v1/libraries/${libraryId}/filters`);
    return data || null;
  },

  getFeatured: async (libraryId: number): Promise<Movie[]> => {
    const data = await fetchApi<ApiMovieSimple[]>(`/v1/libraries/${libraryId}/featured`);
    if (!data) return [];
    return data.map(mapApiMovieToUi);
  },

  getRecommendations: async (libraryId: number): Promise<Movie[]> => {
    const data = await fetchApi<ApiMovieSimple[]>(`/v1/libraries/${libraryId}/recommendations`);
    if (!data) return [];
    return data.map(mapApiMovieToUi);
  },

  scanLibrary: async (libraryId: number, opts?: { refresh?: boolean }): Promise<{ ok: boolean; msg?: string }> => {
    // 用 fetchApiRaw 是为了把后端 msg 透出来：未绑定目录时后端返 40013
    // 「未配置任何媒体库的目录绑定…」，UI 直接弹这条提示，比之前笼统的
    // 「扫描启动失败」对用户友好得多。202 在 fetchApiRaw 里也算 ok。
    const headers: Record<string, string> = {};
    let body: BodyInit | undefined;
    if (opts && opts.refresh === false) {
      headers['Content-Type'] = 'application/json';
      body = JSON.stringify({ refresh: false });
    } else {
      headers['Content-Type'] = 'application/json';
      body = JSON.stringify({});
    }
    const res = await fetchApiRaw<unknown>(`/v1/libraries/${libraryId}/scan`, {
      method: 'POST',
      headers,
      body,
    });
    if (res.ok || res.status === 202) return { ok: true };
    return { ok: false, msg: res.msg || `HTTP ${res.status}` };
  },

  getMovieMemberships: async (libraryId: number, page = 1, limit = 20, mode?: string): Promise<any> => {
    let url = `/v1/libraries/${libraryId}/movie-memberships?page=${page}&page_size=${limit}`;
    if (mode) url += `&mode=${mode}`;
    const data = await fetchApi<any>(url);
    if (!data) return { items: [], meta: null };
    return {
      items: (data.items || []).map((item: any) => ({
        ...item,
        movie: item.movie ? mapApiMovieToUi(item.movie) : null
      })),
      meta: data.pagination
    };
  },

  createMovieMembership: async (libraryId: number, mode: 'include' | 'exclude', movieIds: string[], sortOrder = 0): Promise<boolean> => {
    try {
      const res = await fetch(`${getApiBase()}/v1/libraries/${libraryId}/movie-memberships`, {
        method: 'POST',
        credentials: 'include',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ mode, movie_ids: movieIds, sort_order: sortOrder })
      });
      return res.ok;
    } catch {
      return false;
    }
  },

  deleteMovieMemberships: async (libraryId: number, movieIds: string[]): Promise<boolean> => {
    try {
      const res = await fetch(`${getApiBase()}/v1/libraries/${libraryId}/movie-memberships/delete`, {
        method: 'POST',
        credentials: 'include',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ movie_ids: movieIds })
      });
      return res.ok;
    } catch {
      return false;
    }
  }
};

