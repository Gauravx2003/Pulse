import { randomBytes } from 'node:crypto';
import { defineConfig, devices } from '@playwright/test';

/**
 * Live-connector end-to-end flows (tasks 26.3 and 26.6, change pulse-v2-live-connectors):
 * `npm run test:live-flows`. They run apart from the main suite, on their own servers and their own
 * database, because they connect a live tool and sync it:
 *  - the database `pulse_e2e_live` is dropped and recreated, so every run starts from the demo seed
 *  - "today" is 26 Nov 2026, inside Jira sprint 147 of the e2e fixtures (live-fixtures/jira-e2e/),
 *    so the synced sprint is the live sprint every screen reads
 *  - the mock tool listens on 127.0.0.1, so loopback origins are allowed (never in production)
 *  - a fresh PULSE_SECRET_KEY per run encrypts the saved credentials
 *
 * The second project, `no-sprint` (change jira-open-issue-flags 4.1), runs jira-open-issues.spec.js on its own
 * backend, database (`pulse_e2e_live_nosprint`) and dev server. Its today is 10 Dec 2026, after Jira sprint
 * 147, so after Sync now no sprint is active.
 * Build the backend first: `mvn -f ../backend package -DskipTests`.
 */
const WEB_PORT = Number(process.env.E2E_LIVE_WEB_PORT ?? 5176);
const API_PORT = Number(process.env.E2E_LIVE_API_PORT ?? 8091);
const DB = 'pulse_e2e_live';

const NO_SPRINT_WEB_PORT = Number(process.env.E2E_LIVE_NO_SPRINT_WEB_PORT ?? 5177);
const NO_SPRINT_API_PORT = Number(process.env.E2E_LIVE_NO_SPRINT_API_PORT ?? 8092);
const NO_SPRINT_DB = 'pulse_e2e_live_nosprint';

process.env.PULSE_E2E_DB = DB;

/** A fresh backend on `db` whose today is `today`, with loopback allowed and its own secret key. */
function backend(port, webPort, db, today) {
  return {
    command: `bash e2e/start-backend.sh ${port} http://localhost:${webPort}`,
    url: `http://localhost:${port}/health`,
    env: {
      PULSE_E2E_DB: db,
      PULSE_E2E_FRESH_DB: 'true',
      PULSE_TODAY: today,
      PULSE_LIVE_ALLOW_LOOPBACK: 'true',
      PULSE_SECRET_KEY: randomBytes(32).toString('base64'),
    },
    reuseExistingServer: false,
    timeout: 180_000,
  };
}

function devServer(webPort, apiPort) {
  return {
    command: `npx vite --port ${webPort} --strictPort`,
    url: `http://localhost:${webPort}`,
    env: { PULSE_API_TARGET: `http://localhost:${apiPort}` },
    reuseExistingServer: false,
    timeout: 180_000,
  };
}

export default defineConfig({
  testDir: './e2e/live-flows',
  fullyParallel: false,
  workers: 1,
  retries: 0,
  timeout: 180_000,
  reporter: [['list']],
  use: {
    channel: 'chrome',
    trace: 'retain-on-failure',
    ...devices['Desktop Chrome'],
  },
  projects: [
    { name: 'live', testIgnore: /jira-open-issues\.spec\.js/, use: { baseURL: `http://localhost:${WEB_PORT}` } },
    { name: 'no-sprint', testMatch: /jira-open-issues\.spec\.js/, use: { baseURL: `http://localhost:${NO_SPRINT_WEB_PORT}` } },
  ],
  webServer: [
    backend(API_PORT, WEB_PORT, DB, '2026-11-26'),
    devServer(WEB_PORT, API_PORT),
    backend(NO_SPRINT_API_PORT, NO_SPRINT_WEB_PORT, NO_SPRINT_DB, '2026-12-10'),
    devServer(NO_SPRINT_WEB_PORT, NO_SPRINT_API_PORT),
  ],
});
