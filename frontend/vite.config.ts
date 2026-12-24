import path from 'path';
import { defineConfig, loadEnv } from 'vite';
import react from '@vitejs/plugin-react';

const DEFAULT_LIVE_BACKEND_ORIGIN = 'https://pioneer.fan:884';

function rewriteCookieForHttpPreview(cookie: string): string {
  return cookie
    .replace(/;\s*Domain=[^;]*/gi, '')
    .replace(/;\s*Secure\b/gi, '')
    .replace(/;\s*Partitioned\b/gi, '')
    .replace(/;\s*SameSite=None\b/gi, '; SameSite=Lax');
}

export default defineConfig(({ command, mode }) => {
    const env = loadEnv(mode, '.', '');
    const isServe = command === 'serve';
    const previewBackendOrigin = (
      process.env.CYBER_PREVIEW_BACKEND_URL ||
      env.CYBER_PREVIEW_BACKEND_URL ||
      DEFAULT_LIVE_BACKEND_ORIGIN
    )
      .trim()
      .replace(/\/+$/, '');
    const previewApiBase = previewBackendOrigin.endsWith('/api')
      ? previewBackendOrigin
      : `${previewBackendOrigin}/api`;
    const proxyTargetOrigin = previewBackendOrigin.replace(/\/api$/i, '');

    return {
      server: {
        port: 3000,
        host: '0.0.0.0',
        ...(isServe
          ? {
              proxy: {
                '/api': {
                  target: proxyTargetOrigin,
                  changeOrigin: true,
                  secure: true,
                  cookieDomainRewrite: '',
                  configure: (proxy) => {
                    proxy.on('proxyReq', (proxyReq) => {
                      const origin = proxyReq.getHeader('origin');
                      if (origin) {
                        proxyReq.setHeader('origin', proxyTargetOrigin);
                      }
                      const referer = proxyReq.getHeader('referer');
                      if (typeof referer === 'string') {
                        try {
                          const parsed = new URL(referer);
                          proxyReq.setHeader(
                            'referer',
                            `${proxyTargetOrigin}${parsed.pathname}${parsed.search}`,
                          );
                        } catch {
                          /* keep original referer if malformed */
                        }
                      }
                    });
                    proxy.on('proxyRes', (proxyRes) => {
                      const setCookie = proxyRes.headers['set-cookie'];
                      if (Array.isArray(setCookie) && setCookie.length > 0) {
                        proxyRes.headers['set-cookie'] = setCookie.map(
                          rewriteCookieForHttpPreview,
                        );
                      }
                    });
                  },
                },
              },
            }
          : {}),
      },
      plugins: [react()],
      define: {
        'process.env.API_KEY': JSON.stringify(env.GEMINI_API_KEY),
        'process.env.GEMINI_API_KEY': JSON.stringify(env.GEMINI_API_KEY),
        'import.meta.env.VITE_CYBER_PREVIEW_DISPLAY_API_BASE': JSON.stringify(
          isServe ? previewApiBase : '',
        ),
      },
      resolve: {
        alias: {
          '@': path.resolve(__dirname, './src'),
        }
      }
    };
});
