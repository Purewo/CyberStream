/// <reference types="vite/client" />

interface ImportMetaEnv {
  readonly VITE_CYBER_PREVIEW_DISPLAY_API_BASE?: string;
}

interface ImportMeta {
  readonly env: ImportMetaEnv;
}
