import { useState, useEffect, useRef } from 'react';
import { THEMES } from '../constants/index';
import { UserSettings } from '../types/index';
import { getScopedStorageKey } from '../features/accountAccess';

const DEFAULT_SETTINGS: UserSettings = { scanlines: false, glitch: true };

function readScopedSettings(scopeKey: string | null): UserSettings {
  try {
    const saved = localStorage.getItem(getScopedStorageKey('cyber_settings', scopeKey));
    const parsed = saved ? JSON.parse(saved) : null;
    return parsed && typeof parsed === 'object' && !Array.isArray(parsed)
      ? {
          ...parsed,
          scanlines: typeof parsed.scanlines === 'boolean' ? parsed.scanlines : false,
          glitch: typeof parsed.glitch === 'boolean' ? parsed.glitch : true,
        }
      : { ...DEFAULT_SETTINGS };
  } catch {
    return { ...DEFAULT_SETTINGS };
  }
}

function readScopedTheme(scopeKey: string | null): string {
  try {
    const saved = localStorage.getItem(getScopedStorageKey('cyber_theme', scopeKey));
    return saved && Object.hasOwn(THEMES, saved) ? saved : 'CYBER';
  } catch {
    return 'CYBER';
  }
}

export function useThemeSettings(authScopeKey: string | null = 'local') {
  const [settings, setSettings] = useState<UserSettings>(() => readScopedSettings(authScopeKey));
  const [themeName, setThemeName] = useState<string>(() => readScopedTheme(authScopeKey));
  const loadedScopeRef = useRef<string | null>(authScopeKey);

  // 账号切换时重新加载对应账号的本地偏好，避免账号 A 的偏好（主题/默认入口/默认筛选）污染账号 B。
  useEffect(() => {
    loadedScopeRef.current = authScopeKey;
    setSettings(readScopedSettings(authScopeKey));
    setThemeName(readScopedTheme(authScopeKey));
  }, [authScopeKey]);

  const currentTheme = THEMES[themeName] || THEMES.CYBER;

  useEffect(() => {
    if (loadedScopeRef.current !== authScopeKey) return;
    if (authScopeKey === null) return;
    try {
      localStorage.setItem(getScopedStorageKey('cyber_settings', authScopeKey), JSON.stringify(settings));
    } catch { /* storage unavailable */ }
  }, [settings, authScopeKey]);

  useEffect(() => {
    if (loadedScopeRef.current !== authScopeKey) return;
    if (authScopeKey === null) return;
    try {
      localStorage.setItem(getScopedStorageKey('cyber_theme', authScopeKey), themeName);
    } catch { /* storage unavailable */ }
  }, [themeName, authScopeKey]);

  useEffect(() => {
    const root = document.documentElement;
    root.style.setProperty('--scanline-opacity', settings.scanlines ? '0.2' : '0');
    root.style.setProperty('--scanline-display', settings.scanlines ? 'block' : 'none');
    root.style.setProperty('--glitch-active', settings.glitch ? 'block' : 'none');
    root.style.setProperty('--color-primary', currentTheme.primary);
    root.style.setProperty('--color-secondary', currentTheme.secondary);
    root.style.setProperty('--color-bg', currentTheme.bg);
    root.style.setProperty('--color-text', currentTheme.text);
    root.style.setProperty('--color-accent', currentTheme.accent);
  }, [settings, currentTheme]);

  return { settings, setSettings, themeName, setThemeName, currentTheme };
}
