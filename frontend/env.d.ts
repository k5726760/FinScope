/// <reference types="vite/client" />

interface ImportMetaEnv {
  /** 개발 서버에서만 의미가 있다. 운영 빌드에서는 무시된다. */
  readonly VITE_USE_MOCK?: string
}

interface ImportMeta {
  readonly env: ImportMetaEnv
}
