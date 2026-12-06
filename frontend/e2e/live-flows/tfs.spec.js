import { expect, test } from '@playwright/test';
import { DEMO, distinctIp, signInViaApi } from '../helpers.js';
import { startMockTool } from './mockTool.js';

/**
 * Change tfs-live-connector 8.1: the Integrations TFS tile is live. Against the TFS fixture server
 * (backend/src/test/resources/live-fixtures/tfs/, anonymized: Person A–D, tfs.example.local shapes,
 * invented GUIDs), an Admin connects TFS through the generic form, tests, saves, sees the 15-minute
 * sync mode text, runs Sync now, and the tile shows "synced just now".
 */

const TOOL = 'Microsoft TFS (Azure DevOps Server)';
const PAT = 'pat-e2e-tfs-0000';

const tile = (page) => page.locator('.pl-int').filter({ has: page.locator('.pl-int-name', { hasText: TOOL }) });

let mock;

test.beforeAll(async () => {
  mock = await startMockTool('tfs');
});

test.afterAll(async () => {
  await mock?.close();
});

test('TFS: connect with the generic form, test, save, 15-minute mode, Sync now', async ({ page }) => {
  await page.context().clearCookies();
  await distinctIp(page.context());
  await signInViaApi(page, DEMO.admin);
  await page.goto('/integrations');

  await test.step('1 · the generic form: collection URL, project, repositories, token', async () => {
    const t = tile(page);

    await expect(t).toBeVisible();
    await t.getByRole('button', { name: new RegExp(`^(Settings|Connect|Fix) ${TOOL.replace(/[()]/g, '\\$&')}$`) }).click();

    const settings = page.getByRole('dialog', { name: TOOL });

    if (await settings.isVisible().catch(() => false)) {
      await settings.getByRole('button', { name: 'Change credentials' }).click();
    }

    const form = page.getByRole('dialog', { name: new RegExp(`^(Connect|Change credentials) · ${TOOL.replace(/[()]/g, '\\$&')}$`) });

    await form.getByLabel('Collection URL').fill(`${mock.baseUrl}/DefaultCollection`);
    await form.getByLabel('Project').fill('PRJ');
    await expect(form.getByLabel('Personal access token')).toHaveAttribute('type', 'password');
    await form.getByLabel('Personal access token').fill(PAT);

    await form.getByRole('button', { name: 'Test connection' }).click();

    const result = form.locator('[data-test="live-test-result"]');

    await expect(result).toContainText('Passed');

    await form.getByRole('button', { name: /^Save/ }).click();
    await expect(form).toBeHidden();
    await expect(tile(page).locator('.pl-int-name')).toContainText('Live');

    // GET only, to the fixture origin, with the token as Basic auth and an empty user name
    expect(mock.requests.length).toBeGreaterThan(0);
    expect(mock.requests.every((r) => r.method === 'GET')).toBe(true);
    expect(mock.requests.every((r) => r.authorization === `Basic ${Buffer.from(`:${PAT}`).toString('base64')}`)).toBe(true);
  });

  await test.step('2 · the sync mode is every 15 minutes, with its text', async () => {
    await tile(page).getByRole('button', { name: `Settings ${TOOL}` }).click();

    const settings = page.getByRole('dialog', { name: TOOL });

    await settings.getByRole('tab', { name: 'Sync', exact: true }).click();
    await expect(settings.getByLabel('Sync mode')).toHaveValue('quarter_hourly');
    await expect(settings).toContainText('A poll every 15 minutes, and a full re-read nightly at 01:00.');
    await expect(settings).toContainText('Sync now always works.');
    await settings.getByRole('button', { name: 'Close' }).last().click();
  });

  await test.step('3 · Sync now; the tile shows "synced just now"', async () => {
    mock.reset();

    const sync = tile(page).getByRole('button', { name: `Sync ${TOOL} now` });

    await sync.click();
    await expect(sync).toBeEnabled({ timeout: 60_000 });
    await expect(tile(page)).toContainText('Connected · synced just now');
    expect(mock.requests.some((r) => r.path.endsWith('/pullrequests'))).toBe(true);
  });
});
