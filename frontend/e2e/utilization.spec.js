import { expect, test } from '@playwright/test';
import { DEMO, distinctIp, expectNoHorizontalScroll, signIn } from './helpers.js';

/**
 * Task 9.2: Team utilization as rahul@ (Manager) against the real backend (demo seed, today pinned to
 * 28 Sep 2026, Sprint 43 active), following reference 6.3 "Screen detail": the rebalance suggestion,
 * KPIs, the daily heatmap and people table, closed periods with the chart by sprint and the release
 * card; and the no-access card for priya@ (Employee).
 */
const h1 = (page, name) => page.getByRole('heading', { level: 1, name });
const card = (page, name) => page.locator('section.pl-card').filter({ has: page.getByRole('heading', { level: 2, name, exact: true }) });
const period = (page) => page.getByRole('combobox', { name: 'Period' });

test.beforeEach(async ({ context }) => {
  await distinctIp(context);
});

test('Rahul sees the live sprint: suggestion, KPIs, heatmap and people', async ({ page }) => {
  await signIn(page, DEMO.manager);
  await page.goto('/team-utilization');

  await expect(h1(page, 'Platform team · Sprint 43')).toBeVisible();
  await expect(page.locator('.pl-hdr .pl-eyebrow')).toHaveText('Manager view');
  await expect(page.locator('.pl-hdr .pl-caption')).toContainText('8 people');

  const alert = page.locator('.pl-alert').filter({ hasText: 'Suggestion' });

  await expect(alert).toContainText(/^Suggestion\s*Move PLAT-2198 \(24 h\) from Priya Shah \(\d+%\) to Dev Patel \(52%\)\. New levels ≈ \d+% and 96%\./);
  await expect(alert.getByRole('button', { name: 'Reassign in Jira' })).toBeVisible();

  const kpis = page.getByRole('group', { name: 'Team this sprint' });

  await expect(kpis.locator('.pl-stat')).toHaveCount(4);
  await expect(kpis).toContainText('Overloaded');
  await expect(kpis).toContainText('Priya');

  const heat = page.getByRole('region', { name: 'Daily utilization' });

  await expect(heat.getByRole('button', { name: /^Open .*'s sprint work$/ })).toHaveCount(8);

  const people = card(page, 'People');

  await expect(people.locator('thead th')).toHaveText(['Person', 'Open', 'Stale', 'Work', 'Capacity', 'Utilization', 'Daily updates', 'Discipline', 'Index']);
  await expect(people.locator('tbody tr').first()).toContainText('Priya Shah');

  await expectNoHorizontalScroll(page);

  await people.locator('tbody tr').first().click();
  await expect(page).toHaveURL(/\/overview$/);
  await expect(h1(page, 'Priya Shah')).toBeVisible();
});

test('closed periods show history, the chart by sprint and the release card', async ({ page }) => {
  await signIn(page, DEMO.manager);
  await page.goto('/team-utilization');

  await period(page).selectOption('s:S42');

  await expect(h1(page, 'Platform team · Sprint 42')).toBeVisible();
  await expect(page.getByRole('group', { name: 'Sprint 42' }).locator('.pl-stat')).toHaveCount(5);
  await expect(card(page, 'People · Sprint 42').locator('tbody tr')).not.toHaveCount(0);

  await page.getByRole('group', { name: 'Period type' }).getByRole('button', { name: 'Month' }).click();
  await period(page).selectOption('m:2026-09');

  const chart = card(page, 'Team utilization by sprint');

  await expect(chart.getByRole('button')).toHaveCount(3);
  await chart.getByRole('button', { name: /Sprint 41/ }).click();
  await expect(h1(page, 'Platform team · Sprint 41')).toBeVisible();

  await page.getByRole('group', { name: 'Period type' }).getByRole('button', { name: 'Release' }).click();
  await period(page).selectOption('r:8.2');

  await expect(card(page, 'NMS 8.2 · release 8.2')).toContainText('team delivered');
  await expectNoHorizontalScroll(page);
});

test('an Employee gets the no-access card', async ({ page }) => {
  await signIn(page, DEMO.employee);
  await page.goto('/team-utilization');

  await expect(page.getByRole('heading', { name: "You don't have access" })).toBeVisible();
});

/**
 * Task 3.2 (change phase-dwell-time-tracker): the Phase bottlenecks card. The seed records no status history, so
 * `phaseBottlenecks` of GET /utilization/team is stubbed with anonymised issues (PROJ-*, Person A-D) for the live
 * sprint and a closed month, and the drawer's GET /work/issues/PROJ-12 is stubbed too.
 */
const STALLED = [
  ['PROJ-12', 'Person A', 'review', 'Review wait', 6.0, 'High'],
  ['PROJ-14', 'Person B', 'qa', 'QA wait', 5.0, 'High'],
  ['PROJ-15', 'Person C', 'review', 'Review wait', 4.0, 'Medium'],
  ['PROJ-16', 'Person D', 'review', 'Review wait', 3.0, 'Medium'],
  ['PROJ-17', 'Person A', 'qa', 'QA wait', 2.5, 'Medium'],
].map(([key, assignee, phase, flag, days, severity]) => ({ key, summary: `Issue ${key}`, assignee, assigneeId: 'x', phase, flag, days, threshold: 2, severity }));

function phaseCard(short, withHistory) {
  const amount = (days) => ({ hours: days * 8, days });

  return {
    period: { key: 'stub', short },
    averages: withHistory
      ? { n: 4, phases: { dev: amount(2.0), review: amount(3.0), qa: amount(1.5), blocked: amount(0) } }
      : { n: 0, phases: {} },
    stalled: { items: STALLED, total: 7 },
  };
}

async function stubPhases(page, withHistory = true) {
  await page.route(/\/api\/v1\/utilization\/team/, async (route) => {
    const res = await route.fetch();
    const json = await res.json();

    await route.fulfill({ response: res, json: { ...json, phaseBottlenecks: phaseCard(json.period.short, withHistory) } });
  });

  await page.route(/\/api\/v1\/work\/issues\/PROJ-12$/, (route) =>
    route.fulfill({
      json: {
        issue: { key: 'PROJ-12', summary: 'Issue PROJ-12', status: 'In Review', issueType: 'Story', source: 'jira' },
        assignee: { name: 'Person A' },
        flags: [['warn', 'Review wait']],
        checks: {},
        timeline: [],
      },
    }),
  );
}

test('the Phase bottlenecks card shows the averages and the stalled issues, and a row opens the drawer', async ({ page }) => {
  await stubPhases(page);
  await signIn(page, DEMO.manager);
  await page.goto('/team-utilization');

  await expect(h1(page, 'Platform team · Sprint 43')).toBeVisible();

  const phases = card(page, 'Phase bottlenecks · Sprint 43');

  await expect(phases.getByRole('img')).toHaveAttribute('aria-label', 'Average working days per issue done, over 4 issues: Dev 2 days, Review 3 days, QA 1.5 days');
  await expect(phases).toContainText('Based on 4 issues done with status history');
  await expect(phases.locator('.avg-row')).toHaveCount(3);

  const rows = phases.locator('tbody tr');

  await expect(rows).toHaveCount(5);
  await expect(rows.first()).toContainText('PROJ-12');
  await expect(rows.first()).toContainText('Person A');
  await expect(rows.first()).toContainText('Review wait');
  await expect(rows.first()).toContainText('6 d');
  await expect(phases).toContainText('+2 more');
  await expectNoHorizontalScroll(page);

  await rows.first().click();

  const drawer = page.getByRole('dialog');

  await expect(drawer).toContainText('PROJ-12');
  await expect(drawer).toContainText('Issue PROJ-12');
});

test('a closed period shows the card with its period, and "No status history" without history', async ({ page }) => {
  await stubPhases(page, false);
  await signIn(page, DEMO.manager);
  await page.goto('/team-utilization');

  await page.getByRole('group', { name: 'Period type' }).getByRole('button', { name: 'Month' }).click();
  await period(page).selectOption('m:2026-09');

  const phases = card(page, /^Phase bottlenecks · /);

  await expect(phases).toContainText('No status history in this period');
  await expect(phases.locator('tbody tr')).toHaveCount(5);
  await expect(phases).toContainText('+2 more');
});
