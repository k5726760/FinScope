import { globalIgnores } from 'eslint/config'
import { defineConfigWithVueTs, vueTsConfigs } from '@vue/eslint-config-typescript'
import pluginVue from 'eslint-plugin-vue'
import pluginVitest from '@vitest/eslint-plugin'
import pluginOxlint from 'eslint-plugin-oxlint'

// To allow more languages other than `ts` in `.vue` files, uncomment the following lines:
// import { configureVueProject } from '@vue/eslint-config-typescript'
// configureVueProject({ scriptLangs: ['ts', 'tsx'] })
// More info at https://github.com/vuejs/eslint-config-typescript/#advanced-setup

export default defineConfigWithVueTs(
  {
    name: 'app/files-to-lint',
    files: ['**/*.{vue,ts,mts,tsx}'],
  },

  globalIgnores(['**/dist/**', '**/dist-ssr/**', '**/coverage/**']),

  ...pluginVue.configs['flat/essential'],
  vueTsConfigs.recommended,

  {
    ...pluginVitest.configs.recommended,
    files: ['src/**/__tests__/*'],
  },

  {
    name: 'app/finscope-rules',
    files: ['src/**/*.{vue,ts}'],
    rules: {
      // 사용자 데이터를 HTML로 해석하지 않는다(API §2.2, XSS로 토큰 탈취 방지).
      'vue/no-v-html': 'error',
      // Axios는 공통 클라이언트(src/api/http.ts)에서만 쓴다.
      'no-restricted-imports': [
        'error',
        { paths: [{ name: 'axios', message: '화면·스토어는 src/api/http.ts의 request/getShared를 사용합니다.' }] },
      ],
    },
  },
  {
    name: 'app/axios-allowed',
    files: ['src/api/http.ts', 'src/api/errors.ts', 'src/mocks/**', 'src/**/__tests__/**'],
    rules: { 'no-restricted-imports': 'off' },
  },

  ...pluginOxlint.buildFromOxlintConfigFile('.oxlintrc.json'),
)
