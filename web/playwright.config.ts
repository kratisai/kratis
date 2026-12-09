import { defineConfig, devices } from '@playwright/test'

export default defineConfig({
  fullyParallel: true,
  outputDir: '../.kratis/test-results/playwright',
  projects: [
    {
      name: 'desktop',
      use: { ...devices['Desktop Chrome'], viewport: { height: 900, width: 1280 } },
    },
    { name: 'mobile', use: { ...devices['Pixel 7'] } },
  ],
  reporter: 'list',
  retries: 0,
  testDir: './tests.e2e',
  use: {
    baseURL: 'http://127.0.0.1:4173',
    screenshot: 'only-on-failure',
  },
  webServer: {
    command: 'npm run dev -- --host 127.0.0.1 --port 4173',
    reuseExistingServer: true,
    timeout: 120000,
    url: 'http://127.0.0.1:4173/tests.e2e/activity-log.html',
  },
})
