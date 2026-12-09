import { expect, test } from '@playwright/test';
import { DEMO, distinctIp, expectNoHorizontalScroll, signIn } from './helpers.js';

/**
 * Change jira-open-issue-flags, task 3.1: the Open issues view of Work items. The answer of
 * GET /work/people/:id/work-items?view=open is stubbed for a person with no active sprint: three open Jira
 * issues outside any started sprint, one Overdue, one Stale, one Dormant (and still Overdue). The stub filters
 * like the server, so the chips, their counts and the rows are checked; the period picker is hidden because
 * the view does not follow it. Every other request reaches the real backend.
 */
const h1 = (page, name) => page.getByRole('heading', { level: 1, name });
const card = (page, name) => page.locator('section.pl-card').filter({ has: page.getByRole('heading', { level: 2, name, exact: true }) });

const ISSUES = [
  {
    key: 'LIVE-101', summary: 'Export screen past its Dev end', status: 'In Progress', storyPoints: 3, remainingHours: 6,
    dueOn: '2026-09-22', idleDays: 0, sprintKey: null, source: 'jira', htmlUrl: 'https://jira.example.test/browse/LIVE-101',
    flags: [['danger', 'Overdue']], dormant: false,
  },
  {
    key: 'LIVE-102', summary: 'Alert rules without an update', status: 'In Review', storyPoints: 2, remainingHours: 4,
    dueOn: null, idleDays: 4, sprintKey: 'J141', source: 'jira', htmlUrl: 'https://jira.example.test/browse/LIVE-102',
    flags: [['accent', 'Stale']], dormant: false,
  },
  {
    key: 'LIVE-103', summary: 'Report query left behind', status: 'In Progress', storyPoints: 5, remainingHours: 10,
    dueOn: '2026-08-01', idleDays: 40, sprintKey: null, source: 'jira', htmlUrl: 'https://jira.example.test/browse/LIVE-103',
    flags: [['danger', 'Overdue']], dormant: true,
  },
];

const FILTERS = {
  all: () => true,
  overdue: (i) => i.flags.some((f) => f[1] === 'Overdue'),
  stale: (i) => i.flags.some((f) => f[1] === 'Stale'),
  dormant: (i) => i.dormant,
};

test.beforeEach(async ({ context, page }) => {
  await distinctIp(context);

  await page.route(/\/api\/v1\/work\/people\/[^/]+\/work-items\?.*view=open/, async (route) => {
    const url = new URL(route.request().url());
    const filter = url.searchParams.get('filter') ?? 'all';
    const chips = Object.fromEntries(Object.entries(FILTERS).map(([k, f]) => [k, ISSUES.filter(f).length]));

    await route.fulfill({
      json: {
        person: { id: 'stub', name: 'Priya Shah', title: 'Software Engineer II' },
        onboarding: false,
        view: 'open',
        live: false,
        activityDays: 30,
        staleAfter: 2,
        chips,
        sources: { all: 3, seed: 0, jira: 3 },
        items: ISSUES.filter(FILTERS[filter]),
        filter,
        source: 'all',
        sort: '-signals',
      },
    });
  });
});

test('Open issues shows Overdue, Stale and Dormant with their counts and no period picker', async ({ page }) => {
  await signIn(page, DEMO.employee);
  await page.goto('/work-items?view=open');

  await expect(h1(page, 'Priya Shah')).toBeVisible();
  await expect(page.getByRole('tab', { name: 'Open issues', selected: true })).toBeVisible();
  await expect(page.locator('.pl-period')).toHaveCount(0);

  const list = card(page, 'Open issues');

  await expect(list).toContainText('Dormant: no activity by anyone for over 30 days');

  for (const [name, count] of [['All', 3], ['Overdue', 2], ['Stale', 1], ['Dormant', 1]]) {
    await expect(list.getByRole('tab', { name: new RegExp(`^${name}`) })).toContainText(String(count));
  }

  await expect(list.locator('tbody tr')).toHaveCount(3);
  await expect(list.locator('tbody tr').filter({ hasText: 'LIVE-101' })).toContainText('Overdue');
  await expect(list.locator('tbody tr').filter({ hasText: 'LIVE-102' })).toContainText('Stale');
  await expect(list.locator('tbody tr').filter({ hasText: 'LIVE-102' })).toContainText('J141');
  await expect(list.locator('tbody tr').filter({ hasText: 'LIVE-103' })).toContainText('Dormant');

  await list.getByRole('tab', { name: /^Stale/ }).click();
  await expect(list.locator('tbody tr')).toHaveCount(1);
  await expect(list.locator('tbody tr')).toContainText('LIVE-102');

  await list.getByRole('tab', { name: /^Dormant/ }).click();
  await expect(list.locator('tbody tr')).toHaveCount(1);
  await expect(list.locator('tbody tr')).toContainText('LIVE-103');

  await list.getByRole('tab', { name: /^Overdue/ }).click();
  await expect(list.locator('tbody tr')).toHaveCount(2);

  await expectNoHorizontalScroll(page);
});

test('switching back to By period shows the live sprint list again', async ({ page }) => {
  await signIn(page, DEMO.employee);
  await page.goto('/work-items?view=open');

  await expect(card(page, 'Open issues')).toBeVisible();

  await page.getByRole('tab', { name: 'By period' }).click();

  await expect(page).not.toHaveURL(/view=open/);
  await expect(page.getByRole('group', { name: 'Live sprint' }).locator('.pl-stat')).toHaveCount(4);
  await expect(page.locator('main').getByRole('combobox', { name: 'Period' })).toBeVisible();
});

test('Open issues sorts by column, with no sort dropdown', async ({ page }) => {
  await page.route(/\/api\/v1\/work\/people\/[^/]+\/work-items\?.*view=open/, async (route) => {
    const res = await route.fetch();
    const json = await res.json();
    const base = { summary: 'An issue', status: 'In Progress', source: 'seed', remainingHours: 4, flags: [] };

    json.items = [
      { ...base, key: 'ABC-99', sprintKey: 'S-2', dueOn: '2026-10-02', idleDays: 1 },
      { ...base, key: 'ABC-100', sprintKey: null, dueOn: null, idleDays: 5, flags: [['danger', 'Stale'], ['danger', 'Overdue']] },
      { ...base, key: 'ABC-7', sprintKey: 'S-1', dueOn: '2026-09-29', idleDays: 0 },
    ];
    await route.fulfill({ response: res, json });
  });

  await signIn(page, DEMO.employee);
  await page.goto('/work-items?view=open');

  const table = page.getByRole('table', { name: 'Open issues' });
  const keys = table.locator('tbody tr td:first-child .pl-key');

  await expect(keys).toHaveText(['ABC-99', 'ABC-100', 'ABC-7']);
  await expect(page.getByRole('combobox', { name: 'Sort by' })).toHaveCount(0);

  await table.getByRole('button', { name: 'Key' }).click();
  await expect(keys).toHaveText(['ABC-7', 'ABC-99', 'ABC-100']);
  // Sprint A to Z, none last
  await table.getByRole('button', { name: 'Sprint' }).click();
  await expect(keys).toHaveText(['ABC-7', 'ABC-99', 'ABC-100']);
  await table.getByRole('button', { name: 'Last activity' }).click();
  await expect(keys).toHaveText(['ABC-100', 'ABC-99', 'ABC-7']);
  await table.getByRole('button', { name: 'Signals' }).click();
  await expect(keys.first()).toHaveText('ABC-100');
});
