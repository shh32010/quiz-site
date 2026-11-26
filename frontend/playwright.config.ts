import fs from 'node:fs'
import { chromium, defineConfig, devices } from '@playwright/test'

const externalBaseUrl = process.env.PLAYWRIGHT_BASE_URL

function resolveBrowserChannel(): string | undefined {
  if (process.env.PLAYWRIGHT_CHANNEL) return process.env.PLAYWRIGHT_CHANNEL
  if (process.env.CI) return undefined
  try {
    // 若已安装 Playwright 捆绑 Chromium 则优先使用，否则平滑回退宿主机 Chrome
    return fs.existsSync(chromium.executablePath()) ? undefined : 'chrome'
  } catch {
    return 'chrome'
  }
}

const channel = resolveBrowserChannel()

export default defineConfig({
  testDir: './e2e',
  fullyParallel: true,
  timeout: 30_000,
  retries: process.env.CI ? 1 : 0,
  use: {
    baseURL: externalBaseUrl || 'http://127.0.0.1:3100',
    trace: 'on-first-retry',
  },
  // 未指定外部 PLAYWRIGHT_BASE_URL 时自动拉起确定性离线 API 桩与 Nuxt 生产构建产物
  webServer: externalBaseUrl
    ? undefined
    : [
        {
          command: 'node ./e2e/mock-api.mjs',
          url: 'http://127.0.0.1:8080/api/health',
          // 离线桩禁止复用既有 8080 进程，防止本地跑着真实后端时误将测试流量打入真实库
          reuseExistingServer: false,
          timeout: 15_000,
        },
        {
          command: 'node ./.output/server/index.mjs',
          url: 'http://127.0.0.1:3100/',
          env: {
            HOST: '127.0.0.1',
            PORT: '3100',
            NODE_ENV: 'production',
            QUIZ_API_BASE: 'http://127.0.0.1:8080',
          },
          reuseExistingServer: !process.env.CI,
          timeout: 30_000,
        },
      ],
  projects: [
    {
      name: 'chromium-desktop',
      use: { ...devices['Desktop Chrome'], channel },
    },
    {
      name: 'chromium-mobile',
      use: { ...devices['Pixel 7'], channel },
    },
  ],
})
