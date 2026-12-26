import React, { useEffect, useState } from 'react';
import { Loader2, Share2, Trash2, UserPlus, Users, X, AlertTriangle } from 'lucide-react';
import { libraryService } from '../api';
import { Library, LibraryShareItem } from '../types';
import { toast } from '../utils';

interface LibraryShareModalProps {
  library: Library;
  onClose: () => void;
  onChanged?: () => void;
}

/**
 * 个人库显式共享与撤销弹窗。
 * - 默认私有，仅通过明确输入对方用户名添加只读共享。
 * - 任意已共享用户可随时一键撤销。
 * - 兼容旧后端：若服务端返回 404/405/501，给出清晰提示而不崩溃。
 */
export const LibraryShareModal: React.FC<LibraryShareModalProps> = ({
  library,
  onClose,
  onChanged,
}) => {
  const [shares, setShares] = useState<LibraryShareItem[]>([]);
  const [loading, setLoading] = useState(true);
  const [unsupported, setUnsupported] = useState(false);
  const [errorMsg, setErrorMsg] = useState<string | null>(null);
  const [targetUsername, setTargetUsername] = useState('');
  const [submitting, setSubmitting] = useState(false);
  const [revokingUserId, setRevokingUserId] = useState<number | null>(null);

  const loadShares = async () => {
    setLoading(true);
    setErrorMsg(null);
    const res = await libraryService.getLibraryShares(library.id);
    if (res.unsupported) {
      setUnsupported(true);
      setShares([]);
    } else if (!res.ok) {
      setUnsupported(false);
      setErrorMsg(res.msg || '加载共享列表失败');
    } else {
      setUnsupported(false);
      setShares(res.items);
    }
    setLoading(false);
  };

  useEffect(() => {
    void loadShares();
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [library.id]);

  const handleGrant = async (e: React.FormEvent) => {
    e.preventDefault();
    const username = targetUsername.trim();
    if (!username) {
      toast.warning('请输入要共享给对方的用户名');
      return;
    }
    setSubmitting(true);
    setErrorMsg(null);
    const res = await libraryService.shareLibrary(library.id, { username });
    setSubmitting(false);
    if (res.unsupported) {
      setUnsupported(true);
      toast.error('当前后端版本暂不支持个人库共享');
      return;
    }
    if (!res.ok) {
      const msg = res.msg || '添加共享失败';
      setErrorMsg(msg);
      toast.error(msg);
      return;
    }
    setTargetUsername('');
    toast.success(`已将《${library.name}》只读共享给 ${username}`);
    await loadShares();
    onChanged?.();
  };

  const handleRevoke = async (item: LibraryShareItem) => {
    if (revokingUserId !== null) return;
    setRevokingUserId(item.user_id);
    setErrorMsg(null);
    const res = await libraryService.revokeLibraryShare(library.id, item.user_id);
    setRevokingUserId(null);
    if (res.unsupported) {
      setUnsupported(true);
      toast.error('当前后端版本暂不支持撤销共享');
      return;
    }
    if (!res.ok) {
      const msg = res.msg || '撤销共享失败';
      setErrorMsg(msg);
      toast.error(msg);
      return;
    }
    toast.success(`已撤销 ${item.display_name || item.username} 的访问权限`);
    await loadShares();
    onChanged?.();
  };

  return (
    <div className="fixed inset-0 flex items-center justify-center z-50 p-4">
      <div
        className="absolute inset-0 bg-black/80 backdrop-blur-sm animate-in fade-in duration-200"
        onClick={onClose}
      />
      <div className="relative bg-[#0a0a12] border border-white/10 rounded-2xl w-full max-w-lg shadow-[0_0_50px_rgba(0,0,0,0.85)] p-6 md:p-7 animate-in zoom-in-95 duration-200">
        <div className="flex justify-between items-center mb-5 border-b border-white/5 pb-4">
          <h3 className="text-lg font-['Orbitron'] font-bold text-white flex items-center gap-3 min-w-0">
            <div className="p-2 bg-primary/10 text-primary rounded-lg shadow-[0_0_15px_var(--color-primary)] shrink-0">
              <Share2 size={18} />
            </div>
            <span className="truncate">共享管理 · {library.name}</span>
          </h3>
          <button
            type="button"
            onClick={onClose}
            className="text-gray-500 hover:text-red-500 hover:bg-red-500/10 p-2 rounded-xl transition-all shrink-0"
            title="关闭"
          >
            <X size={18} />
          </button>
        </div>

        <p className="text-xs text-gray-400 leading-relaxed mb-5">
          个人库默认仅本人可见。输入对方账号名可显式授予只读浏览与播放权限，并可随时撤销。
        </p>

        {unsupported ? (
          <div className="p-4 rounded-xl border border-amber-500/30 bg-amber-500/10 text-amber-200 text-xs flex items-start gap-3">
            <AlertTriangle size={16} className="shrink-0 mt-0.5 text-amber-400" />
            <div>
              <div className="font-bold mb-1">当前服务端暂未启用个人库共享接口</div>
              <div className="text-amber-200/80">
                后端升级支持 <code>/api/v1/libraries/{'{id}'}/shares</code> 后，可在此显式共享或撤销。
              </div>
            </div>
          </div>
        ) : (
          <div className="space-y-5">
            <form onSubmit={handleGrant} className="flex gap-2">
              <input
                type="text"
                value={targetUsername}
                onChange={(e) => setTargetUsername(e.target.value)}
                placeholder="输入对方用户名（精确匹配）"
                autoComplete="off"
                spellCheck={false}
                disabled={submitting}
                className="flex-1 bg-black/50 border border-white/15 focus:border-primary rounded-lg px-3.5 py-2.5 text-sm text-white outline-none transition-colors"
              />
              <button
                type="submit"
                disabled={submitting || !targetUsername.trim()}
                className="px-4 py-2.5 rounded-lg bg-primary/15 border border-primary/60 text-primary hover:bg-primary hover:text-black font-['Orbitron'] text-xs font-bold flex items-center gap-1.5 transition-all disabled:opacity-40 disabled:cursor-not-allowed shrink-0"
              >
                {submitting ? <Loader2 size={14} className="animate-spin" /> : <UserPlus size={14} />}
                共享
              </button>
            </form>

            {errorMsg && (
              <div className="px-3 py-2 rounded-lg bg-red-500/10 border border-red-500/30 text-red-300 text-xs">
                {errorMsg}
              </div>
            )}

            <div className="border border-white/10 rounded-xl bg-black/40 overflow-hidden">
              <div className="px-4 py-2.5 border-b border-white/5 bg-white/5 flex items-center justify-between text-xs text-gray-400">
                <span className="flex items-center gap-1.5 font-['Orbitron']">
                  <Users size={13} /> 已共享用户
                </span>
                <span className="font-mono text-[11px]">{shares.length}</span>
              </div>
              <div className="max-h-60 overflow-y-auto custom-scrollbar divide-y divide-white/5">
                {loading ? (
                  <div className="py-8 flex items-center justify-center text-gray-500 text-xs gap-2">
                    <Loader2 size={16} className="animate-spin text-primary" /> 正在加载共享列表…
                  </div>
                ) : shares.length === 0 ? (
                  <div className="py-8 text-center text-xs text-gray-500">
                    尚未共享给任何用户（当前仅本人可见）
                  </div>
                ) : (
                  shares.map((item) => (
                    <div
                      key={item.user_id}
                      className="px-4 py-3 flex items-center justify-between gap-3 hover:bg-white/5 transition-colors"
                    >
                      <div className="min-w-0">
                        <div className="text-sm text-white font-medium truncate">
                          {item.display_name || item.username}
                          {item.display_name && item.display_name !== item.username && (
                            <span className="text-xs text-gray-500 font-mono ml-2">@{item.username}</span>
                          )}
                        </div>
                        <div className="text-[11px] text-gray-500 mt-0.5">
                          只读访问
                          {item.created_at ? ` · ${new Date(item.created_at).toLocaleDateString()}` : ''}
                        </div>
                      </div>
                      <button
                        type="button"
                        onClick={() => handleRevoke(item)}
                        disabled={revokingUserId === item.user_id}
                        className="px-3 py-1.5 rounded-lg border border-red-500/35 bg-red-500/10 text-red-400 hover:bg-red-500 hover:text-black text-xs font-['Orbitron'] flex items-center gap-1 transition-all disabled:opacity-40 shrink-0"
                        title="撤销共享"
                      >
                        {revokingUserId === item.user_id ? (
                          <Loader2 size={12} className="animate-spin" />
                        ) : (
                          <Trash2 size={12} />
                        )}
                        撤销
                      </button>
                    </div>
                  ))
                )}
              </div>
            </div>
          </div>
        )}
      </div>
    </div>
  );
};
