import React, { useState } from 'react';
import { Lock } from 'lucide-react';
import { authService } from '../api/auth';

const fields = [
  ['current', '当前密码'],
  ['next', '新密码'],
  ['repeat', '确认新密码'],
] as const;

export function PasswordSettings() {
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [done, setDone] = useState(false);

  async function submit(event: React.FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (busy) return;
    const form = event.currentTarget;
    const data = new FormData(form);
    const current = String(data.get('current') ?? '');
    const next = String(data.get('next') ?? '');
    setDone(false);
    if (!current) return setError('请输入当前密码');
    if (Array.from(next).length < 8) return setError('新密码至少 8 位');
    if (current === next) return setError('新密码不能与当前密码相同');
    if (next !== data.get('repeat')) return setError('两次输入的新密码不一致');

    setBusy(true);
    setError('');
    try {
      const result = await authService.changePassword(current, next);
      if (result.ok) {
        form.reset();
        setDone(true);
      } else if (result.code === 40330) {
        setError('当前密码不正确');
      } else if (result.status === 401) {
        setError('登录已过期，请重新登录');
      } else {
        setError(result.status === 0 ? '网络连接异常，请检查连接后重试' : '密码修改失败，请稍后重试');
      }
    } finally {
      setBusy(false);
    }
  }

  return (
    <form onSubmit={submit} onInput={() => { setError(''); setDone(false); }}
      className="bg-[#0a0a12]/80 border border-white/10 p-6">
      <h3 className="text-lg font-bold text-white flex items-center gap-2">
        <Lock size={18} /> 修改密码
      </h3>
      <p className="text-sm text-gray-400 mt-2">新密码至少 8 位。修改后，本机保持登录，其他设备需重新登录。</p>
      <fieldset disabled={busy} className="mt-6 space-y-4 max-w-md">
        {fields.map(([name, label]) => (
          <label key={name} className="block text-sm text-gray-300">
            {label}
            <input type="password" name={name} autoComplete={name === 'current' ? 'current-password' : 'new-password'}
              className="block w-full mt-2 rounded-md border border-white/15 bg-black/40 px-4 py-3 text-white focus:outline-none focus:border-primary" />
          </label>
        ))}
        {error && <p role="alert" className="text-sm text-red-400">{error}</p>}
        {done && <p role="status" className="text-sm text-emerald-400">密码已修改，其他设备需要重新登录。</p>}
        <button type="submit" className="rounded-md bg-primary px-5 py-2.5 text-sm font-bold text-black hover:brightness-110 disabled:opacity-50">
          {busy ? '正在提交…' : '确认修改'}
        </button>
      </fieldset>
    </form>
  );
}
