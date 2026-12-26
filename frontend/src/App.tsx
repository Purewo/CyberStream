import React, { useEffect, useRef, useState } from 'react';
import Navbar, { Footer } from './components/layout/Navbar';
import { createLatestSearchRunner } from './components/layout/navbarState';
import { Home, Library, Leaderboard, HistoryPage, SearchResults, ReviewWorkbench } from './features/Views';
import { ProfilePage } from './features/Profile';
import { MovieDetail } from './features/MovieDetail';
import { MetadataEditor } from './features/MetadataEditor';
import { Player } from './components/Player';
import { LibrariesList } from './features/LibrariesList';
import { AddLibraryWizard } from './features/AddLibraryWizard';
import { AddToLibraryModal } from './features/AddToLibraryModal';
import { ContextMenu } from './components/ui/ContextMenu';
import { ScanProgressBar } from './components/ui/ScanProgressBar';
import { BackgroundJobProgressBar } from './components/ui/BackgroundJobProgressBar';
import { Toaster } from './components/ui/Toaster';
import { movieService, libraryService, userService, storageService, ensureTicket, ticketScope, appendTicket, invalidateTicket } from './api';
import { authService, AuthStatus } from './api/auth';
import { clearHomepageCache } from './features/Home';
import { canManageLibrary, canUseCatalogAdminActions, filterManageableLibraries, isAdminAccount } from './features/accountAccess';
import { Login } from './features/Login';
import { getDeviceId } from './api/core';
import { getPublicUrlBase, writeClipboard, platform, getApiBase } from './platform';
import { launchNativePlayer, needsUserAgentRewrite, pickUserAgentForRewrite } from './platform/nativePlayer';
import { loadPlaybackGroups, toNativeResource, toNativeSeasons } from './platform/nativeResources';
import { resolveWebPlaybackGroups, type PlaybackResourceSnapshot } from './platform/webPlaybackResources';
import { getStyles, toast } from './utils';
import { useGlobalHotkeys } from './hooks/useGlobalHotkeys';
import { Movie, MovieResourceGroups, ViewState, PlayOptions, Resource, StorageSource } from './types';
import { useThemeSettings } from './hooks/useThemeSettings';
import { useUserData } from './hooks/useUserData';
import { useAppRouting } from './hooks/useAppRouting';
import { TMDBMatchModal } from './features/TMDBMatchModal';

const App = () => {
  useGlobalHotkeys();

  // 鉴权门：null=未探测，true=可进入主体，false=要求登录。
  // 启动时被动探测 /auth/me；user_management_enabled=false 直接放行（旧模式）。
  // 调试旁路：URL 带 ?force_login=1 时直接渲染登录页（视觉验收用，不参与生产逻辑）。
  const [authStatus, setAuthStatus] = useState<AuthStatus | null>(null);
  const [authReady, setAuthReady] = useState(false);
  const forceLogin = typeof window !== 'undefined' && new URLSearchParams(window.location.search).get('force_login') === '1';
  const requireLogin = forceLogin || (!!authStatus && authStatus.user_management_enabled && !authStatus.authenticated);

  useEffect(() => {
    let cancelled = false;
    authService.getStatus().then(s => {
      if (cancelled) return;
      // 后端不可达时 s=null：先按"用户管理未启用"放行，避免登录页阻塞所有自托管/本地开发环境。
      // 真有后端要求会在受保护接口 401 时再回弹。
      if (!s) {
        setAuthStatus({
          user_management_enabled: false,
          authenticated: false,
          role: null,
          auth_via: null,
          user: null,
          permissions: { admin: false, read_catalog: false, manage_catalog: false, manage_users: false, personal_history: false, personal_subtitle_settings: false },
        });
      } else {
        setAuthStatus(s);
      }
      setAuthReady(true);
    });
    return () => { cancelled = true; };
  }, []);

  const authScopeKey = !authReady || requireLogin
    ? null
    : authStatus?.user_management_enabled
      ? `user:${authStatus.user?.id ?? authStatus.role ?? 'authenticated'}:${authStatus.auth_via ?? 'session'}`
      : 'local';
  const { settings, setSettings, themeName, setThemeName, currentTheme } = useThemeSettings(authScopeKey);
  const authScopeKeyRef = useRef<string | null>(authScopeKey);
  authScopeKeyRef.current = authScopeKey;
  const getPlaybackAuthContext = () => `${authScopeKeyRef.current ?? 'unauthenticated'}|${ticketScope()}`;
  const currentPlaybackAuthContext = `${authScopeKey ?? 'unauthenticated'}|${ticketScope()}`;
  const [webPlayerResources, setWebPlayerResources] = useState<PlaybackResourceSnapshot | null>(null);

  useEffect(() => {
    setWebPlayerResources(null);
  }, [authScopeKey]);

  const {
    favorites, handleToggleFavorite, refreshFavorites,
    history, setHistory, handleClearHistory, handleDeleteHistoryItem, refreshHistory,
    notifications,
    libraries, setLibraries, refreshLibraries,
    vaultState, vaultLoading, vaultError, refreshVaultStatus,
  } = useUserData(authScopeKey);

  const {
    currentView, setCurrentView,
    profileInitialTab, setProfileInitialTab,
    profileOpenAddResource, setProfileOpenAddResource,
    overlayView, setOverlayView,
    scrollContainerRef, savedScroll, setSavedScroll,
    libraryInitialType, setLibraryInitialType,
    selectedMovie, setSelectedMovie,
    activeLibraryId, setActiveLibraryId,
    searchQuery, setSearchQuery,
    searchResults, setSearchResults,
    playOptions, setPlayOptions,
    contextMenu, setContextMenu,
    metadataMovie, setMetadataMovie,
    matchMovie, setMatchMovie,
    addToLibraryMovie, setAddToLibraryMovie,
    navigateTo, closeOverlay, openMovie: handleMovieSelect, openPlayer
  } = useAppRouting();


  const appliedLandingScopeRef = useRef<string | null>(null);

  // 登录、退出或切换账号时彻底清理所有前端内存缓存和瞬态视图状态，
  // 防止上一个账号的首页缓存、播放快照、搜索结果、打开的详情页或弹窗残留到新账号。
  useEffect(() => {
    clearHomepageCache();
    setWebPlayerResources(null);
    setSelectedMovie(null);
    setOverlayView('none');
    setActiveLibraryId(null);
    setSearchQuery('');
    setSearchResults([]);
    setPlayOptions({});
    setContextMenu({ visible: false, x: 0, y: 0, movie: null });
    setMetadataMovie(null);
    setMatchMovie(null);
    setAddToLibraryMovie(null);
    setProfileInitialTab('IDENTITY');
    setProfileOpenAddResource(false);
    setCurrentView('home');
    if (authScopeKey === null) {
      appliedLandingScopeRef.current = null;
    }
  }, [authScopeKey]);

  // Apply user-preferred default landing once per authenticated scope.
  // settings.homepage.defaultLanding 形如 'home' | 'libraries' | 'library' | 'library:42'。
  useEffect(() => {
    if (!authScopeKey || appliedLandingScopeRef.current === authScopeKey) return;
    appliedLandingScopeRef.current = authScopeKey;
    const landing = settings.homepage?.defaultLanding;
    if (!landing || landing === 'home') return;
    if (landing === 'libraries') {
      navigateTo('libraries');
    } else if (landing === 'library') {
      navigateTo('library', { libraryId: null });
    } else if (landing.startsWith('library:')) {
      const id = parseInt(landing.split(':')[1] || '', 10);
      if (!isNaN(id)) navigateTo('library', { libraryId: id });
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [authScopeKey, settings.homepage?.defaultLanding]);

  // PC 冷启动 splash：React mount + 首次 paint 落地后通知 Rust 关 splash 显主窗。
  // requestAnimationFrame 双套一层，确保浏览器 layout/paint 至少跑过一帧，避免
  // splash 关掉的瞬间用户看到一个还没着色完的空架子。
  useEffect(() => {
    if (platform().kind !== 'pc') return;
    const raf1 = requestAnimationFrame(() => {
      requestAnimationFrame(() => {
        import('./platform/pc').then(m => m.signalSplashDone()).catch(() => {});
      });
    });
    return () => cancelAnimationFrame(raf1);
  }, []);


  // Global Context Menu Event Listener
  useEffect(() => {
    const handleContextMenuEvent = (e: CustomEvent) => {
      setContextMenu({ visible: true, x: e.detail.x, y: e.detail.y, movie: e.detail.movie });
    };
    window.addEventListener('show-movie-context-menu', handleContextMenuEvent as EventListener);
    return () => window.removeEventListener('show-movie-context-menu', handleContextMenuEvent as EventListener);
  }, []);

  // 扫描结束后：把当前页面的数据刷新一遍，免得用户手动 F5。
  // ScanProgressBar 完成时派发 cyber:scan:completed；这里转成 library-list-dirty
  // 让 Library 列表重新拉一次，并 refreshLibraries 同步左侧虚拟库列表，
  // 同时让 Home 重新拉首页（监听器在 Home 自己里）。
  useEffect(() => {
    const handleScanCompleted = () => {
      window.dispatchEvent(new CustomEvent('library-list-dirty'));
      refreshLibraries();
    };
    window.addEventListener('cyber:scan:completed', handleScanCompleted);
    return () => window.removeEventListener('cyber:scan:completed', handleScanCompleted);
  }, [refreshLibraries]);
  

  const searchRunnerRef = useRef<((query: string) => Promise<boolean>) | null>(null);
  if (!searchRunnerRef.current) {
    searchRunnerRef.current = createLatestSearchRunner<Movie[]>({
      onStart: (query) => {
        setSearchQuery(query);
        navigateTo('search');
      },
      search: (query) => movieService.search(query),
      onSuccess: (data) => {
        setSearchResults(data);
      },
      onError: (e) => {
        console.error("Search failed", e);
      },
    });
  }

  const handleSearch = async (query: string) => {
    await searchRunnerRef.current?.(query);
  }; 
  

  
  const handleNavigate = (view: ViewState) => { 
    if (view === 'history') { 
      refreshHistory();
    } 
    navigateTo(view); 
  }; 
  
  const handleViewCategory = (categoryId: string) => {
    // 后端 homepage 返回的 section.genre 已是中文标签（科幻/动作/剧情/动画），直接当 type 过滤；
    // 老英文 key 兜底兼容历史调用方
    const legacyMapping: Record<string, string> = { scifi: '科幻', sci_fi: '科幻', action: '动作', romance: '剧情', drama: '剧情', anime: '动画', animation: '动画' };
    const filterLabel = legacyMapping[categoryId] || categoryId || '全部类型';
    navigateTo('library', { libraryInitialType: filterLabel });
  };
  
  const manageableLibraries = filterManageableLibraries(libraries, authStatus);
  const activeLibrary = activeLibraryId != null ? libraries.find((l) => l.id === activeLibraryId) || null : null;
  const canManageCatalog = canUseCatalogAdminActions(authStatus);
  const canManageActiveLibrary = activeLibrary ? canManageLibrary(activeLibrary, authStatus) : isAdminAccount(authStatus);

  const handleContextMenuAction = async (action: string, movie: Movie) => {
    setContextMenu(prev => ({ ...prev, visible: false }));
    switch (action) {
       case 'add_to_library':
         if (manageableLibraries.length === 0) {
           toast.info("当前没有任何可管理的专辑，请先创建专辑。");
           navigateTo('libraries');
         } else {
           setAddToLibraryMovie(movie);
         }
         break;
       case 'remove_from_library':
         if (activeLibraryId) {
           // We attempt to delete any manual include/exclude rule first
           await libraryService.deleteMovieMemberships(activeLibraryId, [String(movie.id)]);
           // Then we explicitly exclude it to override directory matches
           const success = await libraryService.createMovieMembership(activeLibraryId, 'exclude', [String(movie.id)]);
           if (success) {
             toast.success(`《${movie.title}》已从当前专辑移除。`);
             window.dispatchEvent(new CustomEvent('library-list-dirty'));
           } else {
             toast.error("移除失败，请重试。");
           }
         }
         break;
       case 'scrape':
         setMatchMovie(movie);
         break;
       case 'sync_resources': {
         toast.info(`正在同步《${movie.title}》的资源...`);
         const result = await movieService.syncResources(movie.id);
         if (result.ok) {
           toast.success(`《${movie.title}》资源同步任务已下发，可在扫描进度处查看。`);
         } else if (result.status === 429) {
           toast.error('扫描器正忙，请等当前任务结束后重试。');
         } else if (result.status === 400) {
           toast.error(result.msg || '该影片没有可同步的资源路径。');
         } else {
           toast.error(result.msg || '资源同步任务下发失败。');
         }
         break;
       }
       case 'edit':
         setMetadataMovie(movie);
         break;
       case 'share':
         try {
           const origin = getPublicUrlBase();
           const link = origin ? `${origin}/movie/${movie.id}` : `/movie/${movie.id}`;
           await writeClipboard(`你看《${movie.title}》了吗？超赞：${link}`);
           toast.success('分享链接已复制到剪贴板');
         } catch {
           toast.error('复制失败，请检查剪贴板权限');
         }
         break;
       case 'favorite':
         await handleToggleFavorite(movie);
         break;
       case 'watched':
         // Simulate marking as watched locally + report to API if possible
         await userService.reportHistory(String(movie.id), Number(movie.duration) || 3600, Number(movie.duration) || 3600);
         {
           const now = new Date();
           setHistory(prev => [{
             ...movie,
             resourceId: String(movie.id),
             progress: 1,
             duration: 1,
             time_str: now.toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' }),
             date: now.toLocaleDateString(),
             updated_at: now.toISOString(),
           }, ...prev]);
         }
         break;
       case 'delete':
         // Removed window.confirm because it is blocked in iframe environment
         const success = await movieService.delete(movie.id);
         if (success) {
           if (selectedMovie && selectedMovie.id === movie.id) {
               closeOverlay();
               setSelectedMovie(null);
           }
           toast.success(`档案《${movie.title}》已销毁。`);
           window.dispatchEvent(new CustomEvent('library-list-dirty'));
         } else {
           toast.error("档案销毁任务失败，请检查数据库权限。");
         }
         break;
    }
  };

  // v3：PC 模式下播放页改成 Rust 原生窗口（src-tauri/native_player）。
  // 用户在详情页点「播放」时，前端不再切换到 player overlay；而是
  // 解析出 stream URL + startTime 直接 invoke open_pc_player，原生窗口
  // 关闭后回到详情页并刷新历史。Web 模式仍然用 React Player overlay。
  const isPcRuntime = platform().kind === 'pc';

  const storageSourceNeedsReauthorization = (source?: StorageSource | null) => {
    const reason = String(source?.health?.reason || '').toLowerCase();
    return Boolean(source?.requires_reauthorization) || reason === 'auth_expired';
  };

  const openStorageReauthorizationSettings = () => {
    setProfileInitialTab('RESOURCES');
    setCurrentView('profile');
    setOverlayView('none');
    setTimeout(() => {
      if (scrollContainerRef.current) scrollContainerRef.current.scrollTop = 0;
    }, 0);
  };

  const blockPlayIfStorageAuthExpired = async (movie: Movie, options: PlayOptions, groups: MovieResourceGroups | null) => {
    let playResources: Resource[] = groups?.items || [];
    if (playResources.length === 0) {
      playResources = ((movie.resources || []) as unknown as Resource[]);
    }

    const targetResource = options.resourceId
      ? playResources.find((r) => r.id === options.resourceId)
      : playResources[0];
    const sourceId = targetResource?.source_id;
    if (!sourceId) return false;

    try {
      const sources = await storageService.getSources({ includeHealth: true });
      const source = sources.find((s) => Number(s.id) === Number(sourceId));
      if (!storageSourceNeedsReauthorization(source)) return false;
      const sourceLabel = source?.name || source?.display_name || '光鸭云盘';
      toast.error(`「${sourceLabel}」登录已过期，请在设置的「资源接入与挂载」中重新授权。`, 8000);
      openStorageReauthorizationSettings();
      return true;
    } catch {
      return false;
    }
  };

  const handlePlay = async (
    movie: Movie,
    options: PlayOptions = {},
    detailSnapshot?: PlaybackResourceSnapshot | null,
  ) => {
    const scope = ticketScope();
    const loadGroups = (season?: number) => movieService.getResources(String(movie.id), season);
    if (!isPcRuntime) {
      const authContext = getPlaybackAuthContext();
      // 同一授权上下文下安全复用详情页已取到的资源快照，否则按季拉取一次并交给 Web 播放器复用。
      const resolved = await resolveWebPlaybackGroups({
        snapshot: detailSnapshot,
        load: loadGroups,
        movieId: movie.id,
        authContext,
        options,
      });
      if (getPlaybackAuthContext() !== authContext) {
        return;
      }
      if (await blockPlayIfStorageAuthExpired(movie, options, resolved.groups)) {
        return;
      }
      if (getPlaybackAuthContext() !== authContext) {
        return;
      }
      setWebPlayerResources(resolved.snapshot);
      setPlayOptions(options);
      setOverlayView('player');
      return;
    }
    // 授权检查和播放启动共用这一份资源列表。
    const groups = await loadPlaybackGroups(loadGroups, options);
    if (await blockPlayIfStorageAuthExpired(movie, options, groups)) {
      return;
    }
    let resources: Resource[] = groups?.items || [];
    // Rust 用季列表渲染「第 1 季 / 第 2 季」并过滤集数网格；空数组走单季 fallback。
    const seasonsMeta = toNativeSeasons(groups, options.season);
    if (resources.length === 0) {
      // 兜底：detail 页可能已经把 resources 塞 movie 上
      resources = ((movie.resources || []) as unknown as Resource[]);
    }
    if (resources.length === 0) {
      toast.error('该影片没有可播放的资源');
      return;
    }
    const currentResourceId = options.resourceId
      ?? resources[0]?.id
      ?? String(movie.id);
    const startTime = Number(options.startTime) || 0;
    const ticket = await ensureTicket();
    if (!ticket) {
      const status = await authService.getStatus();
      if (!status || status.user_management_enabled) {
        toast.error('无法取得播放授权，请检查后端连接或重新登录。');
        return;
      }
    }
    // 准备期间登录会话或后端变了：资源列表与票据不属于同一身份，放弃本次播放。
    if (ticketScope() !== scope) return;
    // 首帧 loadfile 用的 URL：一律用原始 /stream。夸克/UC 现在也是 download
    // 原文件链路，原始 URL 就能直接播且画质最高；清晰度切换由 HUD 菜单接管。
    const url = appendTicket(movieService.getStreamUrl(currentResourceId), ticket);

    const isSeries = movie.type === 'series' || movie.type === 'tv' || !!movie.has_multi_season_content ||
      seasonsMeta.length > 0 || resources.some(r => (r.resource_info?.display?.episode ?? r.episode) != null);
    const nativeResources = resources.map(r => toNativeResource(r, ticket, isSeries));

    // 夸克/UC 资源：后端 1.21 起把挂载固定为 download 原文件链路，/stream 就是
    // 可直接播放的原始文件（画质最高、不经转码、不耗 provider 转码资源），是 PC
    // 的首选入口。所以首帧直接用原始 url，不再覆盖成转码档。清晰度切换仍保留——
    // 用户打开 HUD 清晰度菜单时，播放器才为当前资源获取档位。

    launchNativePlayer({
      url,
      startTime,
      currentResourceId,
      // 百度网盘上游 d.pcs.baidu.com 直链对 UA 敏感（普通播放器 UA 会被反爬挡掉）。
      // 后端 stream URL 走 302 跳到上游，UA 由播放方决定，所以这里要在 mpv
      // 请求 header 里塞百度专用 UA。判定信号来自 resource.playback.external_player：
      //   - requires_user_agent_rewrite=true，或
      //   - reason=baidunetdisk_requires_user_agent_rewrite
      headers: (() => {
        const cur = resources.find(r => r.id === currentResourceId) as any;
        const hint = cur?.playback?.external_player ?? null;
        if (!needsUserAgentRewrite(hint)) return [];
        const ua = pickUserAgentForRewrite(hint);
        return ua ? [['User-Agent', ua] as [string, string]] : [];
      })(),
      // device_id + api_base 给 Rust 心跳线程发 /v1/user/history 用。
      // api_base 去掉末尾 `/api`，让 Rust 端按 `/api/v1/...` 拼接。
      // sessionId 前缀 `pc-` 方便后端日志区分 PC 与 web 来源。
      deviceId: getDeviceId(),
      apiBase: getApiBase().replace(/\/api\/?$/, ''),
      sessionId: `pc-${(crypto as any)?.randomUUID?.() ?? Math.random().toString(36).slice(2)}`,
      playbackTicket: ticket,
      movie: {
        id: String(movie.id),
        title: movie.title || '',
        originalTitle: (movie as any).original_title,
        year: typeof movie.year === 'number' ? movie.year : undefined,
        overview: (movie as any).overview,
        resources: nativeResources,
        seasons: seasonsMeta.length > 0 ? seasonsMeta : undefined,
      },
      loadSeason: async (season) => {
        // 播放期间退出登录、换账号或换后端后，不再往旧播放窗口补数据。
        if (ticketScope() !== scope) return null;
        const fresh = await loadGroups(season > 0 ? season : undefined);
        const entry = toNativeSeasons(fresh, season).find(sg => sg.season === season);
        if (!fresh || ticketScope() !== scope) return null;
        const ids = new Set(entry?.resourceIds || []);
        return {
          resourceIds: [...ids],
          resources: fresh.items.filter(r => ids.has(r.id)).map(r => toNativeResource(r, ticket, isSeries)),
        };
      },
    })
      .catch((e) => {
        const msg = e instanceof Error ? e.message : String(e);
        toast.error(`原生播放器启动失败: ${msg}`);
      })
      .finally(() => {
        // 不论成功与否，原生窗口关闭后刷新一次历史（M3.5 加上结束态心跳后才完整）
        refreshHistory();
      });
  };

  return (
    <div className="min-h-screen font-sans selection:bg-secondary selection:text-white relative text-white flex overflow-hidden" style={{ backgroundColor: currentTheme.bg }}>
      <style>{getStyles(settings, currentTheme)}</style>

      {/* 启动鉴权探测期间显示一帧 splash，避免主界面闪一下又被 Login 盖掉 */}
      {!authReady && (
        <div className="fixed inset-0 z-[300] flex items-center justify-center" style={{ backgroundColor: currentTheme.bg }}>
          <div className="font-['Orbitron'] tracking-[0.5em] text-xs animate-pulse"
            style={{ color: 'var(--color-primary)', textShadow: '0 0 8px var(--color-primary)' }}>
            INITIALIZING…
          </div>
        </div>
      )}

      {/* 用户管理开启 + 未登录：只渲染 Login，连主体的全局 scanlines/grid 也跳过，
          否则它们会盖在 Login 之上影响交互；scanlines 单独在 Login 内画。 */}
      {authReady && requireLogin && (
        <Login
          themeName={themeName}
          onLoggedIn={(s) => {
            // 调试旁路 ?force_login=1 在登录成功后自动清掉，避免下次刷新又被强制弹回登录页
            if (forceLogin && typeof window !== 'undefined') {
              const url = new URL(window.location.href);
              url.searchParams.delete('force_login');
              window.history.replaceState(null, '', url.toString());
            }
            clearHomepageCache();
            invalidateTicket();
            setWebPlayerResources(null);
            setAuthStatus(s);
          }}
        />
      )}

      {authReady && !requireLogin && (
        <React.Fragment key={authScopeKey ?? 'local'}>
          <div className="scanlines pointer-events-none z-[100]"></div>
          <div className="perspective-grid"></div>

      <div ref={scrollContainerRef} className={`flex-1 flex flex-col relative w-full h-screen overflow-y-auto transition-all duration-300`}>
        {overlayView !== 'player' && (
          <Navbar onNavigate={handleNavigate} currentView={currentView} activeLibraryId={activeLibraryId} onSearch={handleSearch} searchQuery={searchQuery} onProfile={() => { setProfileInitialTab('IDENTITY'); setCurrentView('profile'); setOverlayView('none'); setTimeout(() => { if (scrollContainerRef.current) scrollContainerRef.current.scrollTop = 0; }, 0); }} notifications={notifications} hideLogo={overlayView === 'detail'} />
        )}

        <main className={`flex-1 flex flex-col w-full`}>
          <div style={{ display: overlayView === 'none' ? 'block' : 'none', flex: 1, minHeight: 0 }}>
            {currentView === 'home' && (<Home authScopeKey={authScopeKey} authStatus={authStatus} onMovieSelect={handleMovieSelect} onViewMore={handleViewCategory} onRequestBindStorage={() => { setProfileInitialTab('RESOURCES'); setProfileOpenAddResource(true); setCurrentView('profile'); setOverlayView('none'); setTimeout(() => { if (scrollContainerRef.current) scrollContainerRef.current.scrollTop = 0; }, 0); }} />)}
            {currentView === 'library' && (<Library authScopeKey={authScopeKey} authStatus={authStatus} activeLibrary={activeLibrary} onMovieSelect={handleMovieSelect} initialType={settings.homepage?.libraryDefaults?.type || libraryInitialType} initialSort={settings.homepage?.libraryDefaults?.sort || 'update_time'} activeLibraryId={activeLibraryId} onRequestBind={() => { setProfileInitialTab('LIBRARIES'); setCurrentView('profile'); setOverlayView('none'); }} />)}
            {currentView === 'libraries' && (<LibrariesList libraries={libraries} onSelectLibrary={(id) => { setActiveLibraryId(id); setCurrentView('library'); }} onAddLibrary={() => setCurrentView('add_library')} />)}
            {currentView === 'add_library' && (<AddLibraryWizard authStatus={authStatus} onCancel={() => setCurrentView('libraries')} onSuccess={() => {
              refreshLibraries();
              setCurrentView('libraries');
            }} />)}
            {currentView === 'leaderboard' && (<Leaderboard onMovieSelect={handleMovieSelect} />)} 
            {currentView === 'history' && (<HistoryPage history={history} onMovieSelect={handleMovieSelect} onClearHistory={handleClearHistory} onDeleteHistoryItem={handleDeleteHistoryItem} />)} 
            {currentView === 'profile' && (<ProfilePage initialTab={profileInitialTab} initialOpenAddResource={profileOpenAddResource} onConsumeOpenAddResource={() => setProfileOpenAddResource(false)} settings={settings} setSettings={setSettings} favorites={favorites} onToggleFavorite={handleToggleFavorite} onMovieSelect={handleMovieSelect} onEditMetadata={setMetadataMovie} currentTheme={themeName} setTheme={setThemeName} libraries={libraries} onRefreshLibraries={refreshLibraries} vaultState={vaultState} vaultLoading={vaultLoading} vaultError={vaultError} onRefreshVaultStatus={refreshVaultStatus} onRefreshFavorites={refreshFavorites} authStatus={authStatus} onLoggedOut={async () => {
              clearHomepageCache();
              invalidateTicket();
              setWebPlayerResources(null);
              const fresh = await authService.getStatus();
              if (fresh) setAuthStatus(fresh);
              else setAuthStatus(prev => prev ? { ...prev, authenticated: false, user: null, role: null, auth_via: null } : prev);
              setCurrentView('home');
            }} />)}
            {currentView === 'search' && (<SearchResults query={searchQuery} results={searchResults} onMovieSelect={handleMovieSelect} />)} 
            {currentView === 'review' && canManageCatalog && (<ReviewWorkbench onMovieSelect={handleMovieSelect} onEditMetadata={setMetadataMovie} />)}
          </div>
          
          {overlayView === 'detail' && selectedMovie && (
            <MovieDetail 
              movie={selectedMovie} history={history} onBack={() => {
              setWebPlayerResources(null);
              setOverlayView('none');
              setTimeout(() => { if (scrollContainerRef.current) scrollContainerRef.current.scrollTop = savedScroll; }, 0);
            }} 
              onPlay={(options = {}, resourceSnapshot) => handlePlay(selectedMovie, options, resourceSnapshot)}
              onMovieSelect={(nextMovie) => {
                setWebPlayerResources(null);
                handleMovieSelect(nextMovie);
              }}
              isFavorite={favorites.some(f => f.id === selectedMovie.id)} 
              onToggleFavorite={handleToggleFavorite} 
              onUpdateMovie={(updatedMovie) => {
                setSelectedMovie(updatedMovie);
              }}
              authContext={currentPlaybackAuthContext}
            />
          )} 
          
          {overlayView === 'player' && selectedMovie && !isPcRuntime && (
            <Player
              movie={selectedMovie}
              initialOptions={playOptions}
              initialResources={webPlayerResources}
              authContext={currentPlaybackAuthContext}
              onBack={() => {
                setWebPlayerResources(null);
                setOverlayView('detail');
                refreshHistory();
              }}
            />
          )}
          
          {overlayView !== 'player' && <Footer />} 
        </main>
      </div>

      {/* Global Context Menu */}
      <ContextMenu 
        visible={contextMenu.visible} 
        x={contextMenu.x} 
        y={contextMenu.y} 
        movie={contextMenu.movie} 
        activeLibraryId={currentView === 'library' ? activeLibraryId : null}
        canManageCatalog={canManageCatalog}
        canManageActiveLibrary={canManageActiveLibrary}
        isFavorite={contextMenu.movie ? favorites.some(f => f.id === contextMenu.movie!.id) : false}
        onClose={() => setContextMenu(prev => ({ ...prev, visible: false }))}
        onAction={handleContextMenuAction}
      />

      {/* Add to Library Modal */}
      {addToLibraryMovie && (
        <AddToLibraryModal
          movie={addToLibraryMovie}
          libraries={manageableLibraries}
          onClose={() => setAddToLibraryMovie(null)}
          onAdded={() => {
            // Optional: trigger library refresh if we want, but it's okay not to
          }}
        />
      )}

      {/* Global Metadata Editor */}
      {metadataMovie && (
        <MetadataEditor 
          movie={metadataMovie}
          onClose={() => setMetadataMovie(null)}
          onUpdateQuietly={(updatedMovie) => {
            if (selectedMovie && selectedMovie.id === updatedMovie.id) {
              setSelectedMovie(updatedMovie);
            }
          }}
          onSave={(updatedMovie) => {
            setMetadataMovie(null);
            // Also update selectedMovie if it's the one being edited
            if (selectedMovie && selectedMovie.id === updatedMovie.id) {
              setSelectedMovie(updatedMovie);
            }
            window.dispatchEvent(new CustomEvent('movie-updated', { detail: updatedMovie }));
          }}
        />
      )}

      {/* Global TMDB Match Modal */}
      {matchMovie && (
        <TMDBMatchModal
          movieId={String(matchMovie.id)}
          initialQuery={matchMovie.title || ''}
          initialYear={matchMovie.year ? String(matchMovie.year) : ''}
          onClose={() => setMatchMovie(null)}
          onMatch={(updatedMovie) => {
             setMatchMovie(null);
             if (selectedMovie && selectedMovie.id === updatedMovie.id) {
                 setSelectedMovie(updatedMovie);
             }
             toast.success(`《${updatedMovie.title}》元数据匹配已应用`);
             window.dispatchEvent(new CustomEvent('movie-updated', { detail: updatedMovie }));
          }}
        />
      )}

      {/* Global Scan Progress */}
      <ScanProgressBar />
      <BackgroundJobProgressBar />

      {/* Global Notification System */}
      <Toaster />
        </React.Fragment>
      )}
    </div>
  );
};

export default App;
