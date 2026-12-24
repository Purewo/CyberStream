import { useState, useEffect, useCallback, useRef } from 'react';
import { userService, systemService, libraryService, VaultError } from '../api';
import type { VaultAccessState, VaultStatusError } from '../api/user';
import { Movie, Notification, Library as LibraryType, HistoryItem } from '../types/index';
import { toast } from '../utils';

/**
 * 按当前鉴权作用域（authScopeKey）加载并隔离个人数据与专辑列表。
 * - authScopeKey === null：未确认登录态或当前未登录，清空数据且不发起请求。
 * - authScopeKey 变化（登录、退出、切换账号）：递增代际号 requestSeqRef，立即清空旧账号数据，
 *   并丢弃任何迟到的旧请求响应，防止跨账号残留（尤其是收藏/保险库状态）。
 */
export function useUserData(authScopeKey: string | null = 'local') {
  const [favorites, setFavorites] = useState<Movie[]>([]);
  const [history, setHistory] = useState<HistoryItem[]>([]);
  const [notifications, setNotifications] = useState<Notification[]>([]);
  const [libraries, setLibraries] = useState<LibraryType[]>([]);
  // 保险库会话态：configured/unlocked/locked + 限额计数。整个 app 共享一份，
  // 详情页/右键菜单/Profile VAULT tab 都从这里读，避免各自重复请求。
  const [vaultState, setVaultState] = useState<VaultAccessState | null>(null);
  const [vaultLoading, setVaultLoading] = useState<boolean>(false);
  const [vaultError, setVaultError] = useState<VaultStatusError | null>(null);

  const requestSeqRef = useRef(0);
  const authScopeKeyRef = useRef<string | null>(authScopeKey);
  authScopeKeyRef.current = authScopeKey;

  const isStale = (seq: number) => seq !== requestSeqRef.current || authScopeKeyRef.current === null;

  const refreshLibraries = useCallback(async () => {
    if (authScopeKeyRef.current === null) return;
    const seq = requestSeqRef.current;
    try {
      const libs = await libraryService.getLibraries();
      if (isStale(seq)) return;
      setLibraries(libs);
    } catch (e) {
      console.error(e);
    }
  }, []);

  const refreshVaultStatus = useCallback(async () => {
    if (authScopeKeyRef.current === null) {
      setVaultState(null);
      setVaultError(null);
      setVaultLoading(false);
      return null;
    }
    const seq = requestSeqRef.current;
    setVaultLoading(true);
    try {
      const res = await userService.getVaultStatusResult();
      if (isStale(seq)) return null;
      if (res.ok && res.data) {
        setVaultState(res.data);
        setVaultError(null);
        if (!res.data.unlocked) {
          setFavorites([]);
        }
        return res.data;
      }
      setVaultState(null);
      setVaultError(res.error);
      setFavorites([]);
      return null;
    } catch {
      if (isStale(seq)) return null;
      setVaultState(null);
      setVaultError({
        kind: 'network',
        status: 0,
        message: '网络连接异常，无法获取数据保险库状态',
      });
      setFavorites([]);
      return null;
    } finally {
      if (!isStale(seq)) {
        setVaultLoading(false);
      }
    }
  }, []);

  const refreshFavorites = useCallback(async () => {
    if (authScopeKeyRef.current === null) return;
    const seq = requestSeqRef.current;
    const fresh = await userService.getVault();
    if (isStale(seq)) return;
    setFavorites(fresh);
  }, []);

  const refreshHistory = useCallback(async () => {
    if (authScopeKeyRef.current === null) return;
    const seq = requestSeqRef.current;
    try {
      const h = await userService.getHistory();
      if (isStale(seq)) return;
      setHistory(h);
    } catch (e) {
      console.error(e);
    }
  }, []);

  useEffect(() => {
    const seq = ++requestSeqRef.current;
    // 无论进入未登录态还是切换账号，立即清空上一账号的个人数据与专辑列表
    setFavorites([]);
    setHistory([]);
    setNotifications([]);
    setLibraries([]);
    setVaultState(null);
    setVaultError(null);

    if (authScopeKey === null) {
      setVaultLoading(false);
      return;
    }

    const fetchData = async () => {
      setVaultLoading(true);
      try {
        const [historyData, vaultRes, notificationsData, librariesData] = await Promise.all([
          userService.getHistory(),
          userService.getVaultStatusResult(),
          systemService.getNotifications(),
          libraryService.getLibraries(),
        ]);

        if (seq !== requestSeqRef.current) return;

        setHistory(historyData);
        setNotifications(notificationsData);
        setLibraries(librariesData);

        if (vaultRes.ok && vaultRes.data) {
          setVaultState(vaultRes.data);
          setVaultError(null);
          setVaultLoading(false);
          // vault status 先拉——保险库锁着的时候 getVault 会 403，没必要再拉一次空数组
          if (vaultRes.data.unlocked) {
            const favs = await userService.getVault();
            if (seq !== requestSeqRef.current) return;
            setFavorites(favs);
          }
        } else {
          setVaultState(null);
          setVaultError(vaultRes.error);
          setVaultLoading(false);
        }
      } catch (e) {
        if (seq !== requestSeqRef.current) return;
        console.error('Failed to fetch initial data', e);
        setVaultLoading(false);
        setVaultError({
          kind: 'network',
          status: 0,
          message: '网络连接异常，无法获取数据保险库状态',
        });
      }
    };

    void fetchData();

    return () => {
      // 卸载或 scope 变更前使本轮请求失效
      requestSeqRef.current += 1;
    };
  }, [authScopeKey]);

  const handleToggleFavorite = async (movie: Movie) => {
    const isFav = favorites.some(f => f.id === movie.id);
    // 乐观更新：先动 UI，失败再回滚。后端用 device_id 识别用户、幂等响应；
    // 保险库锁着或没 PIN 时会 403，UI 层提示去解锁。
    const optimistic = isFav
      ? favorites.filter(f => f.id !== movie.id)
      : [...favorites, movie];
    setFavorites(optimistic);
    try {
      const result = await userService.toggleFavorite(movie, isFav);
      const expected = !isFav;
      if (result.isFavorite !== expected) {
        // 后端 is_favorite 跟乐观结果不一致——以后端为准重拉
        await refreshFavorites();
      }
      const title = movie.title || '影片';
      toast.success(result.isFavorite ? `已收藏《${title}》` : `已取消收藏《${title}》`);
    } catch (e) {
      console.error('toggleFavorite failed', e);
      setFavorites(favorites); // 回滚
      if (e instanceof VaultError) {
        if (e.http === 403) {
          toast.error('请先在「数据保险库」中解锁');
        } else if (e.http === 423) {
          toast.error('保险库已被锁定，请稍后再试');
        } else {
          toast.error(e.message || '保险库不可用');
        }
      } else {
        toast.error(isFav ? '取消收藏失败' : '加入收藏失败');
      }
    }
  };

  const handleClearHistory = async () => {
    // 乐观清空。后端真删失败时回滚并提示，避免"看着删了实际还在"。
    const previous = history;
    setHistory([]);
    const res = await userService.clearHistory();
    if (!res.ok) {
      setHistory(previous);
      toast.error(`清空历史失败：${res.msg || '请重试'}`);
      return;
    }
    // 幽灵成就：清除观看历史。
    const { unlockBehaviorAchievement } = await import('../api');
    unlockBehaviorAchievement('ghost');
  };

  const handleDeleteHistoryItem = async (resourceId: string) => {
    if (!resourceId) return;
    const previous = history;
    setHistory(prev => prev.filter(item => item.resourceId !== resourceId));
    const res = await userService.deleteHistoryItem(resourceId);
    if (!res.ok) {
      setHistory(previous);
      toast.error(`删除记录失败：${res.msg || '请重试'}`);
    }
  };

  return {
    favorites, handleToggleFavorite, refreshFavorites, setFavorites,
    history, setHistory, handleClearHistory, handleDeleteHistoryItem, refreshHistory,
    notifications,
    libraries, setLibraries, refreshLibraries,
    vaultState, vaultLoading, vaultError, refreshVaultStatus, setVaultState,
  };
}
