import { expect, test } from '@playwright/test';
import { DEMO, distinctIp, signInViaApi } from '../helpers.js';
import { startMockTool } from './mockTool.js';

/**
 * Change jira-open-issue-flags, task 4.1: Overdue and Stale with no active sprint, after Sync now. Runs in the
 * `no-sprint` project of playwright.live.config.js: a fresh database with the demo seed and today 10 Dec 2026,
 * after Jira sprint 147 (23 Nov to 4 Dec) and the seed's last sprint, so no sprint is active.
 *
 * The connection is saved through the API (the form is covered by jira.spec.js); Sync now runs from the tile.
 * Then, from live-fixtures/jira-e2e/:
 *  - PUL-211 (Priya, in no sprint) is past its planned End Time (Dev) of 24 Nov: Overdue in Open issues;
 *  - PUL-207 (Priya, In Progress, last touched 23 Nov) is Stale, and inside the 30-day activity window;
 *  - Rahul's Action center shows Priya's stale item, which counts both;
 *  - PUL-212 (Priya, Done, Code Review -> In QA -> Done in Jira, Start Time (QA) set) opens a drawer whose Phase
 *    breakdown shows Dev, Review and QA split at Start Time (QA) into queue and active (change
 *    phase-dwell-time-tracker 5.1).
 */
test.describe.configure({ mode: 'serial' });

const PASSWORD = 'e2e-Jira-pass-7Q';
const TOOL = 'Jira Software';
const PRIYA = 'Priya Shah';

const card = (page, name) =>
  page.locator('section.pl-card').filter({ has: page.getByRole('heading', { level: 2, name, exact: true }) });
const toast = (page, text) => page.locator('.pl-toast').filter({ hasText: text });
const tile = (page) => page.locator('.pl-int').filter({ has: page.locator('.pl-int-name', { hasText: TOOL }) });

let mock;

/** Signs in as `who` on a clean cookie jar; returns the CSRF token for direct API calls. */
async function as(page, who) {
  if (page.url().startsWith('http')) {
    await page.evaluate(() => sessionStorage.clear());
  }

  await page.context().clearCookies();
  await distinctIp(page.context());

  return (await signInViaApi(page, who)).csrfToken;
}

test.beforeAll(async () => {
  mock = await startMockTool('jira-e2e');
});

test.afterAll(async () => {
  await mock?.close();
});

test('with no active sprint, Sync now flags Priya\'s open Jira issues in Open issues and the Action center, and a drawer shows the Jira phases', async ({ page }) => {
  await test.step('Admin saves the Jira connection and runs Sync now', async () => {
    const csrf = await as(page, DEMO.admin);
    const headers = { 'X-CSRF-Token': csrf };
    const values = {
      config: {
        baseUrl: mock.baseUrl,
        authMode: 'basic',
        username: 'pulse.readonly',
        projectKeys: ['PUL'],
        storyPointsField: 'customfield_10111',
        sprintField: 'customfield_10108',
        devStartField: 'customfield_10200',
        devEndField: 'customfield_10201',
        qaStartField: 'customfield_11000',
        qaEndField: 'customfield_10701',
        ignoreBotEdits: true,
      },
      secret: PASSWORD,
    };

    const tested = await page.request.post('/api/v1/integrations/jira/test', { headers, data: values });

    expect(tested.status(), await tested.text()).toBe(200);

    const saved = await page.request.put('/api/v1/integrations/jira/connection', {
      headers,
      data: { ...values, proof: (await tested.json()).proof },
    });

    expect(saved.status(), await saved.text()).toBe(200);

    await page.goto('/integrations');
    await tile(page).getByRole('button', { name: `Sync ${TOOL} now` }).click();
    await expect(toast(page, `${TOOL} · synced`)).toBeVisible();

    const periods = await (await page.request.get('/api/v1/periods')).json();

    expect(periods.today).toBe('2026-12-10');
    expect(periods.activeSprint === null || periods.activeSprint?.notApplicable === true, 'no sprint holds 10 Dec').toBe(true);
  });

  await test.step('Priya: PUL-211, past its planned Dev end, is Overdue in Open issues', async () => {
    await as(page, DEMO.employee);
    await page.goto('/work-items?view=open');

    const list = card(page, 'Open issues');
    const overdue = list.locator('tbody tr').filter({ hasText: 'PUL-211' });

    await expect(overdue).toHaveCount(1);
    await expect(overdue.locator('.pl-badge').filter({ hasText: /^Overdue$/ })).toBeVisible();
    await expect(overdue.locator('.pl-badge').filter({ hasText: /^Jira$/ })).toBeVisible();
    await expect(overdue.locator('.pl-badge').filter({ hasText: /^Dormant$/ })).toHaveCount(0);

    await expect(list.locator('tbody tr').filter({ hasText: 'PUL-207' }).locator('.pl-badge').filter({ hasText: /^Stale$/ })).toBeVisible();

    await list.getByRole('tab', { name: /^Overdue/ }).click();
    await expect(list.locator('tbody tr').filter({ hasText: 'PUL-211' })).toHaveCount(1);
    await expect(list.locator('tbody tr').filter({ hasText: 'PUL-207' })).toHaveCount(0);
  });

  await test.step('Rahul: Priya\'s Action center row shows the stale item', async () => {
    await as(page, DEMO.manager);
    await page.goto('/actions');

    // Do today shows ten items a page: search finds the row wherever it is
    await card(page, 'Do today').getByRole('searchbox', { name: 'Search Do today' }).fill('need attention');

    const item = card(page, 'Do today').locator('li').filter({ hasText: PRIYA }).filter({ hasText: 'issues need attention' });

    await expect(item).toHaveCount(1);
    await expect(item).toContainText('Medium');
    await expect(item).toContainText('PUL-207');
    await expect(item).toContainText('PUL-211');
  });

  await test.step('Priya: PUL-212\'s drawer shows its Review and QA time from the Jira history', async () => {
    await as(page, DEMO.employee);
    await page.goto('/work-items?id=PUL-212');

    const drawer = page.getByRole('dialog');
    const phases = drawer.locator('section[aria-labelledby="phases-title"]');

    await expect(phases.getByRole('heading', { name: 'Phase breakdown' })).toBeVisible();
    await expect(phases).not.toContainText('No status history');

    // 26 Oct to 3 Nov on the company calendar, 10:00-18:00
    const legend = phases.locator('.phase-legend li');

    await expect(legend.filter({ hasText: /^Dev / })).toHaveText('Dev 17 h · 2.1 d');
    await expect(legend.filter({ hasText: /^Review / })).toHaveText('Review 20 h · 2.5 d');
    await expect(legend.filter({ hasText: /^QA queue / })).toHaveText('QA queue 7 h · 0.9 d');
    await expect(legend.filter({ hasText: /^Active QA / })).toHaveText('Active QA 10 h · 1.3 d');

    const bar = phases.getByRole('img');

    await expect(bar.locator('.phase-seg[data-phase="review"]')).toHaveCount(1);
    await expect(bar.locator('.phase-seg[data-phase="qaQueue"]')).toHaveCount(1);
    await expect(bar.locator('.phase-seg[data-phase="qaActive"]')).toHaveCount(1);
    await expect(bar).toHaveAttribute('aria-label', /Review 20 h, 2\.5 working days/);
  });
});
