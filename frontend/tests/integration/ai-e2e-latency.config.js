import { defineConfig } from '@playwright/test'
import { fileURLToPath } from 'node:url'

// 실제 Gemini 비용이 드는 단일 시나리오만 명시적으로 실행한다.
const port = process.env.AI_E2E_FRONTEND_PORT || '15173'
const baseURL = `http://127.0.0.1:${port}`

export default defineConfig({
  testDir: '.',
  testMatch: 'ai-e2e-latency.spec.js',
  workers: 1,
  outputDir: '../../playwright-report/ai-e2e-latency',
  use: { baseURL },
  webServer: {
    command: `npm run dev -- --host 127.0.0.1 --port ${port} --strictPort`,
    cwd: fileURLToPath(new URL('../../', import.meta.url)),
    env: { DEV_BACKEND_URL: process.env.DEV_BACKEND_URL || 'http://127.0.0.1:18080' },
    url: baseURL,
    reuseExistingServer: false,
  },
})
