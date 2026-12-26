import React, { useState, useEffect } from 'react';
import {
  FolderOpen,
  FolderTree,
  FileText,
  Save,
  ChevronRight,
  ChevronLeft,
  HardDrive,
  Check,
  Loader2,
  Plus,
  RefreshCw,
  Trash2,
  Zap,
} from 'lucide-react';
import { libraryService, storageService } from '../api';
import type { AuthStatus } from '../api/auth';
import { FileItem, StorageSource, StorageProviderType } from '../types';
import { toast } from '../utils';
import { AddStorageSourceModal } from './AddStorageSourceModal';
import { buildLibrarySlug, isNormalUserAccount } from './accountAccess';

interface AddLibraryWizardProps {
  authStatus?: AuthStatus | null;
  onCancel: () => void;
  onSuccess: () => void;
}

interface PendingDirectoryBinding {
  sourceId: number;
  sourceName: string;
  rootPath: string;
}

const normalizeBrowsePath = (rawPath: string): string => {
  const trimmed = (rawPath || '/').trim();
  if (!trimmed || trimmed === '/') return '/';
  return trimmed.startsWith('/') ? trimmed : `/${trimmed}`;
};

export const AddLibraryWizard: React.FC<AddLibraryWizardProps> = ({
  authStatus = null,
  onCancel,
  onSuccess,
}) => {
  const [step, setStep] = useState<1 | 2>(1);
  const isNormalUser = isNormalUserAccount(authStatus);

  // Library Basic Info
  const [libraryName, setLibraryName] = useState('');
  const [libraryDescription, setLibraryDescription] = useState('');

  // Sources & Directory Selection
  const [storageSources, setStorageSources] = useState<StorageSource[]>([]);
  const [activeSourceId, setActiveSourceId] = useState<number | null>(null);
  const [browsePath, setBrowsePath] = useState<string>('/');
  const [browseItems, setBrowseItems] = useState<FileItem[]>([]);
  const [isBrowsing, setIsBrowsing] = useState(false);
  const [isRefreshingBrowse, setIsRefreshingBrowse] = useState(false);
  const [browseError, setBrowseError] = useState<string | null>(null);
  const [selectedBindings, setSelectedBindings] = useState<PendingDirectoryBinding[]>([]);
  const [scanAfterCreate, setScanAfterCreate] = useState(true);

  const [isSaving, setIsSaving] = useState(false);
  const [errorInfo, setErrorInfo] = useState<string | null>(null);

  // New Source Creation
  const [isAddingResource, setIsAddingResource] = useState(false);
  const [providerTypes, setProviderTypes] = useState<StorageProviderType[]>([]);

  const loadSources = async () => {
    try {
      const [sources, ptypes] = await Promise.all([
        storageService.getSources(),
        storageService.getProviderTypes(),
      ]);
      setStorageSources(sources);
      setProviderTypes(ptypes);
      setActiveSourceId((prev) => {
        if (prev !== null && sources.some((s) => s.id === prev)) return prev;
        return sources.length > 0 ? sources[0].id : null;
      });
    } catch (e) {
      console.error(e);
    }
  };

  useEffect(() => {
    void loadSources();
  }, []);

  const loadBrowseDirectory = async (sourceId: number, targetPath: string = '/') => {
    setIsBrowsing(true);
    setBrowseError(null);
    const normalized = normalizeBrowsePath(targetPath);
    const { items, error } = await storageService.getSourceBrowse(sourceId, normalized);
    if (items !== null) {
      setBrowseItems(items);
      setBrowsePath(normalized);
    } else {
      setBrowseItems([]);
      setBrowseError(error || '目录加载失败，请确认网盘授权状态');
    }
    setIsBrowsing(false);
  };

  useEffect(() => {
    if (step !== 2 || activeSourceId === null) return;
    void loadBrowseDirectory(activeSourceId, '/');
  }, [step, activeSourceId]);

  const activeSource = storageSources.find((s) => s.id === activeSourceId) || null;

  const handleRefreshCurrentDir = async () => {
    if (activeSourceId === null || isRefreshingBrowse) return;
    setIsRefreshingBrowse(true);
    try {
      const res = await storageService.refreshSourcePath(activeSourceId, browsePath, true);
      if (!res.ok) {
        toast.error(res.msg || '刷新目录缓存失败');
        return;
      }
      await loadBrowseDirectory(activeSourceId, browsePath);
      toast.success('当前目录缓存已刷新');
    } finally {
      setIsRefreshingBrowse(false);
    }
  };

  const handleAddBinding = (sourceId: number, sourceName: string, rawPath: string) => {
    const normalizedPath = normalizeBrowsePath(rawPath);
    setSelectedBindings((prev) => {
      if (prev.some((b) => b.sourceId === sourceId && b.rootPath === normalizedPath)) {
        toast.info('该目录已在绑定列表中');
        return prev;
      }
      return [...prev, { sourceId, sourceName, rootPath: normalizedPath }];
    });
  };

  const handleRemoveBinding = (sourceId: number, rootPath: string) => {
    setSelectedBindings((prev) =>
      prev.filter((b) => !(b.sourceId === sourceId && b.rootPath === rootPath)),
    );
  };

  const handleNext = () => {
    if (step === 1 && !libraryName.trim()) {
      setErrorInfo('请输入专辑名称');
      return;
    }
    setErrorInfo(null);
    setStep(2);
  };

  const handleCreate = async () => {
    if (!libraryName.trim()) {
      setErrorInfo('请输入专辑名称');
      return;
    }
    setIsSaving(true);
    setErrorInfo(null);
    try {
      const slug = buildLibrarySlug(libraryName, authStatus);
      const createRes = await libraryService.createLibraryWithResult(
        libraryName.trim(),
        slug,
        libraryDescription.trim() || undefined,
      );

      if (!createRes.ok || typeof createRes.id !== 'number') {
        throw new Error(createRes.msg || '创建专辑失败，请检查名称或权限');
      }
      const libraryId = createRes.id;

      // Bind all chosen directories
      const failedBindings: string[] = [];
      let boundCount = 0;
      for (const binding of selectedBindings) {
        const bindRes = await libraryService.bindLibrarySourceWithResult(
          libraryId,
          binding.sourceId,
          binding.rootPath,
        );
        if (bindRes.ok) {
          boundCount += 1;
        } else {
          failedBindings.push(`${binding.sourceName}:${binding.rootPath}（${bindRes.msg || '失败'}）`);
        }
      }

      if (failedBindings.length > 0) {
        toast.error(`部分目录绑定失败：${failedBindings[0]}`);
      } else {
        toast.success(`专辑《${libraryName.trim()}》创建成功`);
      }

      if (scanAfterCreate && boundCount > 0) {
        const scanRes = await libraryService.scanLibrary(libraryId);
        if (scanRes.ok) {
          window.dispatchEvent(new CustomEvent('cyber:scan:started'));
          toast.success(`《${libraryName.trim()}》扫描刮削任务已启动`);
        } else {
          toast.error(scanRes.msg || '专辑已创建，但启动扫描失败');
        }
      }

      onSuccess();
    } catch (e: any) {
      console.error(e);
      setErrorInfo(e.message || '创建专辑时发生错误');
    } finally {
      setIsSaving(false);
    }
  };

  return (
    <div className="min-h-screen w-full pt-28 px-6 md:px-12 pb-12 flex flex-col items-center">
      <div className="w-full max-w-5xl">
        <div className="flex items-center justify-between mb-8 flex-wrap gap-4">
          <div className="flex items-center gap-4">
            <div className="p-3 bg-primary/10 border border-primary text-primary rounded-lg shadow-[0_0_15px_var(--color-primary)]">
              <FolderOpen className="w-6 h-6" />
            </div>
            <div>
              <h1 className="text-3xl font-['Orbitron'] font-bold text-white tracking-widest uppercase">
                {isNormalUser ? '创建个人' : '创建'} <span className="text-primary">专辑</span>
              </h1>
              <p className="text-xs text-gray-400 mt-1">
                {isNormalUser
                  ? '新建的个人专辑默认仅本人可见，可选择本人网盘中的指定子目录并一键扫描刮削'
                  : '创建媒体分区，选择挂载点下的具体目录并启动扫描'}
              </p>
            </div>
          </div>
          <div className="flex items-center gap-2 font-['Orbitron'] text-xs font-bold text-gray-500">
            <span className={step === 1 ? 'text-primary drop-shadow-[0_0_5px_var(--color-primary)]' : 'text-white'}>
              01 命名专辑
            </span>
            <ChevronRight size={14} className="mx-2 opacity-50" />
            <span className={step === 2 ? 'text-primary drop-shadow-[0_0_5px_var(--color-primary)]' : 'text-gray-500'}>
              02 选择目录与扫描
            </span>
          </div>
        </div>

        {errorInfo && (
          <div className="mb-6 p-4 bg-red-500/10 border border-red-500/30 text-red-400 rounded-lg text-sm font-bold flex items-center justify-center">
            {errorInfo}
          </div>
        )}

        <div className="bg-[#0a0a12]/80 border border-white/10 rounded-2xl p-6 md:p-8 relative overflow-hidden backdrop-blur-md min-h-[420px] flex flex-col">
          <div className="absolute inset-0 bg-gradient-to-br from-primary/5 to-transparent pointer-events-none"></div>

          {step === 1 && (
            <div className="animate-in fade-in slide-in-from-right-4 duration-300 flex-1 flex flex-col relative z-10 space-y-6">
              <h2 className="text-xl font-bold font-['Orbitron'] text-white border-b border-white/10 pb-4">
                为专辑命名
              </h2>
              <div className="space-y-4 flex-1">
                <div>
                  <label className="block text-xs font-['Orbitron'] text-gray-400 tracking-widest mb-2">
                    专辑名称 *
                  </label>
                  <input
                    type="text"
                    value={libraryName}
                    onChange={(e) => setLibraryName(e.target.value)}
                    onKeyDown={(e) => {
                      if (e.key === 'Enter') handleNext();
                    }}
                    placeholder="例如：我的电影、追番清单"
                    autoFocus
                    className="w-full bg-black/60 border border-white/20 focus:border-primary focus:bg-black/80 rounded-xl px-5 py-3.5 text-lg text-white outline-none transition-all font-['Rajdhani']"
                  />
                </div>
                <div>
                  <label className="block text-xs font-['Orbitron'] text-gray-400 tracking-widest mb-2">
                    描述信息（可选）
                  </label>
                  <textarea
                    value={libraryDescription}
                    onChange={(e) => setLibraryDescription(e.target.value)}
                    placeholder="记录此专辑收录的内容类型..."
                    className="w-full bg-black/60 border border-white/15 focus:border-primary rounded-xl px-5 py-3 text-sm text-white outline-none transition-all h-24 resize-none"
                  />
                </div>
              </div>

              <div className="pt-6 mt-auto border-t border-white/10 flex justify-between items-center">
                <button
                  type="button"
                  onClick={onCancel}
                  className="px-6 py-3 rounded-xl border border-white/10 hover:bg-white/5 transition-colors font-['Orbitron'] text-gray-400 font-bold text-sm"
                >
                  取消
                </button>
                <button
                  type="button"
                  onClick={handleNext}
                  className="px-8 py-3 rounded-xl bg-primary text-black hover:bg-white transition-colors font-['Orbitron'] font-bold text-sm flex items-center gap-2 shadow-[0_0_20px_var(--color-primary)]"
                >
                  下一步 <ChevronRight size={18} />
                </button>
              </div>
            </div>
          )}

          {step === 2 && (
            <div className="animate-in fade-in slide-in-from-right-4 duration-300 flex-1 flex flex-col relative z-10">
              <div className="flex items-center justify-between mb-5 border-b border-white/10 pb-4 gap-4 flex-wrap">
                <div>
                  <h2 className="text-lg font-bold font-['Orbitron'] text-white flex items-center gap-2">
                    <FolderTree size={20} className="text-primary" />
                    为「{libraryName.trim()}」选择网盘目录
                  </h2>
                  <p className="text-xs text-gray-400 mt-1">
                    点击左侧网盘挂载点浏览目录，添加需要扫描的子目录（也可先建空库稍后在「专辑管理」绑定）。
                  </p>
                </div>
                <button
                  type="button"
                  onClick={() => setIsAddingResource(true)}
                  className="px-4 py-2 shrink-0 bg-primary/20 text-primary border border-primary/50 hover:bg-primary hover:text-black hover:shadow-[0_0_15px_var(--color-primary)] font-bold text-xs rounded-xl flex items-center gap-2 transition-all font-['Orbitron']"
                >
                  <Plus size={16} /> {isNormalUser ? '扫码挂载网盘' : '接入新链路'}
                </button>
              </div>

              {storageSources.length === 0 ? (
                <div className="flex-1 bg-black/40 border border-white/10 rounded-xl p-8 flex flex-col items-center justify-center text-gray-400 gap-4 mb-6">
                  <HardDrive size={44} className="opacity-30 text-primary" />
                  <p className="font-['Orbitron'] text-sm text-white">尚未挂载任何个人网盘</p>
                  <p className="text-xs text-gray-500 max-w-md text-center">
                    点击上方「{isNormalUser ? '扫码挂载网盘' : '接入新链路'}」完成授权后，即可直接在此选择影视目录并建库扫描。
                  </p>
                  <button
                    type="button"
                    onClick={() => setIsAddingResource(true)}
                    className="px-5 py-2.5 rounded-xl bg-primary/15 border border-primary text-primary hover:bg-primary hover:text-black font-['Orbitron'] text-xs font-bold flex items-center gap-2 transition-all"
                  >
                    <Plus size={15} /> 立即挂载网盘
                  </button>
                </div>
              ) : (
                <div className="grid grid-cols-1 lg:grid-cols-12 gap-4 flex-1 mb-5 min-h-[280px]">
                  {/* 左侧：已挂载网盘列表 */}
                  <div className="lg:col-span-4 border border-white/10 rounded-xl bg-black/40 p-3 flex flex-col gap-2 max-h-[320px] overflow-y-auto custom-scrollbar">
                    <div className="text-[10px] font-['Orbitron'] text-gray-500 tracking-widest px-1 pb-1 border-b border-white/5">
                      已挂载网盘 ({storageSources.length})
                    </div>
                    {storageSources.map((source) => {
                      const active = source.id === activeSourceId;
                      return (
                        <button
                          key={source.id}
                          type="button"
                          onClick={() => setActiveSourceId(source.id)}
                          className={`w-full text-left p-3 rounded-lg border transition-all flex items-center gap-3 ${
                            active
                              ? 'bg-primary/15 border-primary text-white shadow-[inset_0_0_12px_rgba(0,243,255,0.18)]'
                              : 'bg-black/40 border-white/5 text-gray-300 hover:border-white/25'
                          }`}
                        >
                          <HardDrive size={16} className={active ? 'text-primary shrink-0' : 'text-gray-500 shrink-0'} />
                          <div className="min-w-0 flex-1">
                            <div className="text-sm font-bold truncate">{source.name || source.display_name}</div>
                            <div className="text-[10px] font-mono text-gray-500 uppercase truncate">
                              {source.type}
                            </div>
                          </div>
                        </button>
                      );
                    })}
                  </div>

                  {/* 右侧：目录浏览器 */}
                  <div className="lg:col-span-8 border border-white/10 rounded-xl bg-black/40 flex flex-col overflow-hidden max-h-[320px]">
                    <div className="px-3.5 py-2.5 border-b border-white/5 bg-white/5 flex items-center gap-2 shrink-0">
                      <span className="text-xs text-gray-400">目录:</span>
                      <span className="text-primary font-mono text-xs flex-1 truncate" title={browsePath}>
                        {browsePath}
                      </span>
                      <button
                        type="button"
                        onClick={handleRefreshCurrentDir}
                        disabled={isRefreshingBrowse || activeSourceId === null}
                        className="px-2 py-1 rounded bg-white/10 hover:bg-emerald-500/20 hover:text-emerald-300 text-[10px] text-gray-200 flex items-center gap-1 disabled:opacity-40"
                        title="刷新目录缓存"
                      >
                        <RefreshCw size={11} className={isRefreshingBrowse ? 'animate-spin' : ''} /> 刷新
                      </button>
                      {browsePath !== '/' && (
                        <button
                          type="button"
                          onClick={() => {
                            if (activeSourceId === null) return;
                            const parts = browsePath.split('/').filter(Boolean);
                            parts.pop();
                            void loadBrowseDirectory(activeSourceId, parts.length ? '/' + parts.join('/') : '/');
                          }}
                          className="px-2 py-1 rounded bg-white/10 hover:bg-primary/20 hover:text-primary text-[10px] text-gray-200 flex items-center gap-1"
                        >
                          <ChevronLeft size={11} /> 上级
                        </button>
                      )}
                      {activeSource && (
                        <button
                          type="button"
                          onClick={() =>
                            handleAddBinding(
                              activeSource.id,
                              activeSource.name || activeSource.display_name || `Source #${activeSource.id}`,
                              browsePath,
                            )
                          }
                          className="px-2.5 py-1 rounded bg-primary/20 border border-primary/50 hover:bg-primary hover:text-black text-primary text-[10px] font-bold flex items-center gap-1 transition-colors"
                        >
                          <Check size={11} /> 添加当前目录
                        </button>
                      )}
                    </div>

                    <div className="flex-1 overflow-y-auto custom-scrollbar p-2 relative">
                      {isBrowsing && (
                        <div className="absolute inset-0 bg-black/60 backdrop-blur-sm z-10 flex items-center justify-center gap-2 text-primary text-xs">
                          <Loader2 size={18} className="animate-spin" /> 正在读取目录…
                        </div>
                      )}
                      {browseError ? (
                        <div className="p-4 text-center text-xs text-red-400 bg-red-500/10 border border-red-500/20 rounded-lg">
                          {browseError}
                        </div>
                      ) : browseItems.length === 0 && !isBrowsing ? (
                        <div className="py-8 text-center text-xs text-gray-500">
                          当前目录下没有子文件夹，可直接点击右上角「添加当前目录」
                        </div>
                      ) : (
                        browseItems.map((item, idx) => (
                          <div
                            key={`${item.path}-${idx}`}
                            className="flex items-center justify-between gap-2 px-3 py-2 rounded-lg hover:bg-white/5 text-sm text-gray-200 group"
                          >
                            <button
                              type="button"
                              onClick={() => {
                                if (item.type === 'dir' && activeSourceId !== null) {
                                  void loadBrowseDirectory(activeSourceId, item.path);
                                }
                              }}
                              className={`flex items-center gap-2 min-w-0 flex-1 text-left ${
                                item.type === 'dir' ? 'cursor-pointer' : 'cursor-default opacity-60'
                              }`}
                            >
                              {item.type === 'dir' ? (
                                <FolderTree size={14} className="text-blue-400 shrink-0" />
                              ) : (
                                <FileText size={14} className="text-gray-500 shrink-0" />
                              )}
                              <span className="truncate">{item.name}</span>
                            </button>
                            {item.type === 'dir' && activeSource && (
                              <button
                                type="button"
                                onClick={() =>
                                  handleAddBinding(
                                    activeSource.id,
                                    activeSource.name || activeSource.display_name || `Source #${activeSource.id}`,
                                    item.path,
                                  )
                                }
                                className="px-2 py-0.5 rounded border border-primary/40 text-primary hover:bg-primary hover:text-black text-[10px] font-bold opacity-80 group-hover:opacity-100 transition-all shrink-0"
                              >
                                + 选择
                              </button>
                            )}
                          </div>
                        ))
                      )}
                    </div>
                  </div>
                </div>
              )}

              {/* 已选目录清单 */}
              <div className="border border-white/10 rounded-xl bg-black/30 p-3.5 mb-5">
                <div className="flex items-center justify-between mb-2">
                  <span className="text-xs font-['Orbitron'] text-gray-400 tracking-widest">
                    已选目录 ({selectedBindings.length})
                  </span>
                  {selectedBindings.length > 0 && (
                    <label className="flex items-center gap-2 text-xs text-cyan-300 cursor-pointer select-none">
                      <input
                        type="checkbox"
                        checked={scanAfterCreate}
                        onChange={(e) => setScanAfterCreate(e.target.checked)}
                        className="accent-primary"
                      />
                      <Zap size={12} /> 创建后立即扫描刮削
                    </label>
                  )}
                </div>
                {selectedBindings.length === 0 ? (
                  <p className="text-xs text-gray-500">
                    尚未选择目录。可以直接创建空专辑，稍后再绑定目录。
                  </p>
                ) : (
                  <div className="flex flex-wrap gap-2">
                    {selectedBindings.map((b) => (
                      <div
                        key={`${b.sourceId}:${b.rootPath}`}
                        className="flex items-center gap-2 px-2.5 py-1 rounded-lg bg-primary/10 border border-primary/30 text-xs text-primary"
                      >
                        <span className="text-gray-300 font-medium">{b.sourceName}</span>
                        <span className="font-mono">{b.rootPath}</span>
                        <button
                          type="button"
                          onClick={() => handleRemoveBinding(b.sourceId, b.rootPath)}
                          className="text-gray-400 hover:text-red-400 transition-colors"
                          title="移除"
                        >
                          <Trash2 size={12} />
                        </button>
                      </div>
                    ))}
                  </div>
                )}
              </div>

              <div className="pt-5 mt-auto border-t border-white/10 flex justify-between items-center">
                <button
                  type="button"
                  onClick={() => setStep(1)}
                  className="px-6 py-3 rounded-xl border border-white/10 hover:bg-white/5 transition-colors font-['Orbitron'] text-gray-400 font-bold text-sm flex items-center gap-2"
                >
                  <ChevronLeft size={18} /> 上一步
                </button>
                <button
                  type="button"
                  onClick={handleCreate}
                  disabled={isSaving}
                  className="px-8 py-3 rounded-xl bg-primary text-black hover:bg-white transition-colors font-['Orbitron'] font-bold text-sm flex items-center gap-2 shadow-[0_0_20px_var(--color-primary)] disabled:opacity-50 disabled:cursor-not-allowed"
                >
                  {isSaving ? <Loader2 size={18} className="animate-spin" /> : <Save size={18} />}
                  {scanAfterCreate && selectedBindings.length > 0 ? '创建并扫描' : '创建专辑'}
                </button>
              </div>
            </div>
          )}
        </div>
      </div>

      {isAddingResource && (
        <AddStorageSourceModal
          providerTypes={providerTypes}
          authStatus={authStatus}
          onClose={() => {
            setIsAddingResource(false);
            void loadSources();
          }}
          onSuccess={() => {
            setIsAddingResource(false);
            void loadSources();
          }}
        />
      )}
    </div>
  );
};
