import { defineConfig } from '@playwright/test'
import { fileURLToPath } from 'node:url'

const port = process.env.AI_E2E_FRONTEND_PORT || '15173'
const baseURL = `http://127.0.0.1:${port}`

export default defineConfig({
  testDir: '.',
  testMatch: 'ai-e2e-k6-three-room.spec.js',
  workers: 1,
  use: { baseURL },
  webServer: {
    command: `npm run dev -- --host 127.0.0.1 --port ${port} --strictPort`,
    cwd: fileURLToPath(new URL('../../', import.meta.url)),
    env: { DEV_BACKEND_URL: process.env.DEV_BACKEND_URL || 'http://127.0.0.1:18080' },
    url: baseURL,
    reuseExistingServer: false,
  },
})
