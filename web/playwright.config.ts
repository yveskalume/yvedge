import { defineConfig } from '@playwright/test'
import { mkdtempSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'

// E2E tests run against the packaged server (./gradlew :server:installDist after building web/)
// on a separate port with a throwaway data directory.
const dataDir = mkdtempSync(join(tmpdir(), 'yvedge-e2e-'))
const port = 8799

export default defineConfig({
  testDir: 'e2e',
  timeout: 60_000,
  workers: 1,
  use: { baseURL: `http://127.0.0.1:${port}`, viewport: { width: 1500, height: 900 }, trace: 'off' },
  webServer: {
    command: '../server/build/install/server/bin/server',
    url: `http://127.0.0.1:${port}/api/health`,
    env: { YVEDGE_PORT: String(port), YVEDGE_DATA: dataDir },
    reuseExistingServer: false,
    timeout: 60_000,
  },
})
