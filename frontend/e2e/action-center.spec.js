import { expect, test } from '@playwright/test';
import { DEMO, distinctIp, expectNoHorizontalScroll, signIn } from './helpers.js';

/**
 * Task 13.4: the Action center against the real backend (demo seed, today pinned to 28 Sep 2026),
 * following reference 6.1 "Screen detail — Action center": Rahul's landing page with the five KPIs, Do
 * today with one button per item, people signals opening Progress, the sprint forecast, next-sprint
 * capacity with the team total, skills coverage, team pulse, team wins and the Weekly digest preview; an
 * Employee gets the no-access card.
 */
const card = (page, name) => page.locator('section.pl-card').filter({ has: page.getByRole('heading', { level: 2, name, exact: true }) });

test.beforeEach(async ({ context }) => {
  await distinctIp(context);
});

test('Rahul lands on the Action center with the KPIs and Do today', async ({ page }) => {
  await signIn(page, DEMO.manager);
  await expect(page).toHaveURL(/\/actions$/);

  await expect(page.getByRole('heading', { level: 1, name: 'Action center' })).toBeVisible();
  await expect(page.locator('.pl-hdr .pl-eyebrow')).toHaveText('Manager view · 28 Sep');
  await expect(page.getByRole('group', { name: 'Action center summary' }).locator('.pl-stat')).toHaveCount(3);
  // the sprint forecast and next-sprint capacity are cards, not tiles
  await expect(page.getByRole('group', { name: 'Action center summary' })).not.toContainText('forecast');
  await expect(page.getByRole('group', { name: 'Action center summary' })).not.toContainText('Next sprint capacity');

  const today = card(page, 'Do today');

  const pulse = today.locator('li').filter({ hasText: 'Weekly pulse: mood 2/5, workload 5/5' }).filter({ hasText: 'Priya Shah' });

  await expect(pulse).toContainText('High');
  await expect(pulse).toContainText('Pulse');

  // Rebalance on the overload item opens Team utilization
  await today.locator('li').filter({ hasText: 'of capacity in Sprint 43' }).getByRole('button', { name: /^Rebalance/ }).first().click();
  await expect(page).toHaveURL(/\/team-utilization/);
});

test('Open on a stale-issues row lists only the issues the row names', async ({ page }) => {
  await signIn(page, DEMO.manager);

  // Do today shows ten items a page: search finds the row wherever it is
  await card(page, 'Do today').getByRole('searchbox', { name: 'Search Do today' }).fill('need attention');

  const row = card(page, 'Do today').locator('li').filter({ hasText: '3 issues need attention: 1 overdue, 2 stale (PLAT-2198, PLAT-2217, PLAT-2271)' });

  await row.getByRole('button', { name: /^Open/ }).click();

  await expect(page).toHaveURL(/\/work-items\?.*view=open/);
  await expect(page).toHaveURL(/keys=PLAT-2198%2CPLAT-2217%2CPLAT-2271|keys=PLAT-2198,PLAT-2217,PLAT-2271/);
  await expect(page.getByRole('heading', { level: 1, name: 'Priya Shah' })).toBeVisible();
  await expect(page.locator('.pl-alert')).toContainText('Showing only the 3 issues named in the Action center');

  const list = card(page, 'Open issues');
  const rows = list.locator('tbody tr');

  await expect(rows).toHaveCount(3);

  for (const key of ['PLAT-2198', 'PLAT-2217', 'PLAT-2271']) {
    await expect(rows.filter({ hasText: key })).toHaveCount(1);
  }

  // Show all drops the keys and lists every open issue again
  await page.getByRole('button', { name: 'Show all open issues' }).click();
  await expect(page).not.toHaveURL(/keys=/);
  await expect(page.locator('.pl-alert')).toHaveCount(0);
  await expect.poll(() => rows.count()).toBeGreaterThan(3);
});

test('Do today filters by priority, source and person, searches and pages', async ({ page }) => {
  await signIn(page, DEMO.manager);

  const today = card(page, 'Do today');
  const rows = today.locator('li.todo-item');

  await expect(rows.first()).toBeVisible();
  expect(await rows.count()).toBeLessThanOrEqual(10);

  // priority tab: only High items
  await today.getByRole('tab', { name: /^High/ }).click();
  await expect(rows.first()).toBeVisible();
  for (const text of await rows.allInnerTexts()) {
    expect(text).toContain('High');
  }

  // search narrows within the tab
  await today.getByRole('searchbox', { name: 'Search Do today' }).fill('weekly pulse');
  await expect(rows.filter({ hasText: 'Weekly pulse' }).first()).toBeVisible();
  expect(await rows.filter({ hasNotText: 'Weekly pulse' }).count()).toBe(0);

  // person filter
  await today.getByRole('combobox', { name: 'Person' }).selectOption('Priya Shah');
  await expect(rows).toHaveCount(1);
  await expect(rows.first()).toContainText('Priya Shah');

  // nothing matches, then Clear filters brings every item back
  await today.getByRole('searchbox', { name: 'Search Do today' }).fill('no such item at all');
  await expect(today.getByText('No items match.')).toBeVisible();
  await today.getByRole('button', { name: 'Clear filters' }).first().click();
  await expect(today.getByRole('tab', { name: /^All/ })).toHaveAttribute('aria-selected', 'true');

  // source filter: only that source
  await today.getByRole('combobox', { name: 'Source' }).selectOption('Work items');
  for (const text of await rows.allInnerTexts()) {
    expect(text).toContain('Work items');
  }
  await today.getByRole('combobox', { name: 'Source' }).selectOption('all');

  // pages of ten when there are more
  const total = Number((await today.getByRole('tab', { name: /^All/ }).innerText()).match(/\d+/)[0]);

  if (total > 10) {
    await expect(today.getByText(`1–10 of ${total}`)).toBeVisible();
    const first = await rows.first().innerText();
    await today.getByRole('button', { name: 'Next page', exact: true }).click();
    await expect(today.getByText(`Page 2 of ${Math.ceil(total / 10)}`)).toBeVisible();
    expect(await rows.first().innerText()).not.toBe(first);
    await today.getByRole('button', { name: 'Previous page', exact: true }).click();
    await expect(today.getByText(`Page 1 of ${Math.ceil(total / 10)}`)).toBeVisible();
  }

  await expectNoHorizontalScroll(page);
});

test('people signals open Progress for the person', async ({ page }) => {
  await signIn(page, DEMO.manager);

  const signals = card(page, 'People signals');

  const priya = signals.locator('tbody tr').filter({ hasText: 'Priya Shah' });

  await expect(priya).toContainText('High');
  await expect(priya).toContainText('Pulse check-in low');

  await priya.click();
  await expect(page).toHaveURL(/\/progress$/);
  await expect(page.getByRole('heading', { level: 1, name: 'Priya Shah' })).toBeVisible();
});

test('skills coverage, team pulse and team wins; no sprint forecast or next-sprint capacity cards', async ({ page }) => {
  await signIn(page, DEMO.manager);

  await expect(page.getByRole('heading', { level: 2, name: /forecast$/ })).toHaveCount(0);
  await expect(page.getByRole('heading', { level: 2, name: /^Next sprint capacity/ })).toHaveCount(0);

  const coverage = card(page, 'Skills coverage');

  await expect(coverage.locator('tbody tr').filter({ hasText: 'quota' })).toContainText('Single point of failure');

  await expect(card(page, 'Team pulse · last 6 weeks').locator('li')).toHaveCount(6);
  await expect(card(page, 'Team wins')).toContainText('without being asked');
  await expectNoHorizontalScroll(page);
});

test('the Weekly digest preview opens and closes', async ({ page }) => {
  await signIn(page, DEMO.manager);

  await page.getByRole('button', { name: 'Weekly digest' }).click();

  const modal = page.getByRole('dialog', { name: /^Weekly digest · Monday 28 Sep/ });

  await expect(modal).toContainText('high-priority action');
  await expect(modal).toContainText('People to watch:');
  await expect(modal).toContainText('Priya Shah');

  await modal.getByRole('button', { name: 'Close' }).last().click();
  await expect(modal).toHaveCount(0);
});

test('an Employee gets the no-access card', async ({ page }) => {
  await signIn(page, DEMO.employee);
  await page.goto('/actions');

  await expect(page.getByRole('heading', { name: "You don't have access" })).toBeVisible();
});

test('phone width: no horizontal scroll', async ({ page }) => {
  await page.setViewportSize({ width: 390, height: 844 });
  await signIn(page, DEMO.manager);

  await expect(card(page, 'People signals')).toBeVisible();
  await expectNoHorizontalScroll(page);
});

test('no pulse answers: the pulse tile says so instead of "No low scores"', async ({ page }) => {
  await page.route(/\/api\/v1\/action_center\/overview$/, async (route) => {
    const res = await route.fetch();
    const body = await res.json();

    body.sections.pulse = { weeks: [], answered: 0, mood: { notApplicable: true }, low: [] };

    await route.fulfill({ response: res, json: body });
  });

  await signIn(page, DEMO.manager);

  const tiles = page.getByRole('group', { name: 'Action center summary' });

  await expect(tiles).toContainText('No answers yet');
  await expect(tiles).not.toContainText('No low scores');
});

