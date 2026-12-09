import { expect, test } from '@playwright/test';
import { sql } from './db.js';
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

// change risk-appetite-rm-confirmation: S241's candidates of Neha (a POC) and Arjun (a refactor PR) back to pending
const resetCandidates = () =>
  sql(`UPDATE extra_items SET state = 'pending', decided_by = NULL, decided_at = NULL, version = version + 1
       WHERE kind = 'risk' AND ref IN ('PLAT-2394', 'PR #812')`);

test('Rahul confirms and rejects Risk Appetite candidates in place in Do today', async ({ page }) => {
  resetCandidates();

  try {
    await signIn(page, DEMO.manager);

    const today = card(page, 'Do today');

    await today.getByRole('searchbox', { name: 'Search Do today' }).fill('Risk Appetite candidate');

    const poc = today.locator('li').filter({ hasText: 'PLAT-2394' });

    await expect(poc).toContainText('Neha Joshi');
    await expect(poc).toContainText('Risk Appetite candidate · POC / spike: PLAT-2394 · POC: anomaly baseline with EWMA');
    await expect(poc).toContainText('Medium');

    await poc.getByRole('button', { name: /^✓ Confirm/ }).click();
    await expect(page.getByText('Confirmed for Neha Joshi: counts in Risk Appetite')).toBeVisible();
    await expect(poc).toHaveCount(0);

    const pr = today.locator('li').filter({ hasText: 'PR #812' });

    await pr.getByRole('button', { name: /^✕ Reject/ }).click();
    await expect(pr).toHaveCount(0);

    expect(sql(`SELECT ref || ':' || state FROM extra_items WHERE kind = 'risk' AND ref IN ('PLAT-2394', 'PR #812') ORDER BY ref`))
      .toBe('PLAT-2394:confirmed\nPR #812:rejected');
  } finally {
    resetCandidates();
  }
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


/**
 * Change tfs-build-attribution-and-pr-cleanup, task 6.5: the four build items (anonymized: Person A, ABC keys) carry the
 * source badge "Build health"; the dispute item's Decide opens the PR Detail Modal at its build section, the breaks and
 * nightly items open the Build health tab, and the test-results item opens Integrations.
 */
test.describe('Action center · Build health items', () => {
  const ITEMS = [
    {
      key: 'work.build-dispute:tfs|9001', priority: 'Medium', source: 'Build health', personId: null, personName: 'Person A',
      text: 'Build dispute awaiting your decision: !301 Product 10.0.3 | ABC-301 | Orders | Fix totals', button: 'Decide',
      target: { module: 'pull_requests', tab: 'pr', prId: 'ac-pr-1', section: 'build' },
    },
    {
      key: 'work.build-breaks:p-a', priority: 'Low', source: 'Build health', personId: null, personName: 'Person A',
      text: '3 own PR build breaks in the last 14 days', button: 'Open', target: { module: 'pull_requests', tab: 'build-health' },
    },
    {
      key: 'work.nightly:def-n:master', priority: 'Medium', source: 'Build health', personId: null, personName: 'Team',
      text: 'Nightly regression: Nightly on master red for 3 runs (1 failing test)', button: 'Open',
      target: { module: 'pull_requests', tab: 'build-health' },
    },
    {
      key: 'work.build-tests-scope:tfs', priority: 'Low', source: 'Build health', personId: null, personName: 'Team',
      text: "Test results can't be read: add Test Management (Read) to the token", button: 'Fix',
      target: { module: 'integrations', id: 'tfs' },
    },
  ];

  const DETAIL = {
    id: 'ac-pr-1',
    checks: [{ k: 'build', l: 'Build / pipeline passed', state: 'fail', ok: false, why: 'Own PR break: Test', attribution: 'disputed', category: 'test' }],
    score: 0.5, titleOk: true, rubberStamp: false, reviewSignals: [], suggestedTitle: null,
    reviews: Array.from({ length: 6 }, (_, i) => ({ reviewerId: `r${i}`, reviewerName: `Person ${'BCDEFG'[i]}`, vote: 'Approved', comments: [] })),
    pr: {
      id: 'ac-pr-1', number: '!301', tool: 'TFS', repo: 'server', title: 'Product 10.0.3 | ABC-301 | Orders | Fix totals', status: 'Completed',
      openedAt: '2026-09-20', mergedAt: '2026-09-21', authorId: 'p-a', authorName: 'Person A', linesChanged: 120, filesChanged: 4,
      firstReviewHours: 2, workItemKey: 'ABC-301', buildState: 'failed', release: '10.0.3', targetBranch: 'master', url: null,
    },
  };

  const BUILD = {
    pr: { id: 'ac-pr-1', tool: 'TFS', buildState: 'failed' },
    check: { ok: false, na: false, why: 'Own PR break: Test', attribution: 'disputed', category: 'test' },
    build: {
      externalId: 'tfs|9001', definitionName: 'PR build', result: 'failed', finishedAt: '2026-09-20T05:20:00Z', category: 'test',
      categoryLabel: 'Test', policyBlocking: true, stale: false, detailCaptured: true, previewOnly: false, testsTruncated: false,
      preview: null, url: null, failedSteps: [], failedTests: [{ name: 'Suite.Orders.CreatesOrder', message: 'Expected 2 but was 3', run: 'Unit' }],
      evidence: null,
    },
    decision: { state: 'open', raisedByName: 'Person A', raisedAt: '2026-09-22T05:00:00Z', reason: 'test is flaky on the shared agent' },
    canDispute: false,
    canDecide: true,
  };

  async function patch(page) {
    await page.route(/\/api\/v1\/action_center\/overview$/, async (route) => {
      const res = await route.fetch();
      const body = await res.json();

      body.sections.items = { ...(body.sections.items ?? {}), items: ITEMS, unavailable: [] };
      await route.fulfill({ response: res, json: body });
    });
    await page.route(/\/api\/v1\/pull_requests\/prs\/ac-pr-1$/, (route) => route.fulfill({ json: DETAIL }));
    await page.route(/\/api\/v1\/pull_requests\/prs\/ac-pr-1\/build$/, (route) => route.fulfill({ json: BUILD }));
  }

  test('6.5 each build item carries the Build health badge and opens its place', async ({ page }) => {
    await patch(page);
    await signIn(page, DEMO.manager);

    const today = card(page, 'Do today');
    const rows = today.locator('li.todo-item');

    await expect(rows).toHaveCount(4);

    for (let i = 0; i < 4; i++) {
      await expect(rows.nth(i).locator('.pl-badge').filter({ hasText: /^Build health$/ })).toHaveCount(1);
    }

    // the nightly item names no person
    await expect(rows.filter({ hasText: 'Nightly regression' })).not.toContainText('Person A');

    await rows.filter({ hasText: 'own PR build breaks' }).getByRole('button', { name: /^Open/ }).click();
    await expect(page).toHaveURL(/\/pull-requests\?.*tab=build-health/);
    await expect(page.getByRole('heading', { level: 1, name: 'Pull requests · Build health' })).toBeVisible();

    await page.goBack();
    await rows.filter({ hasText: 'Nightly regression' }).getByRole('button', { name: /^Open/ }).click();
    await expect(page).toHaveURL(/\/pull-requests\?.*tab=build-health/);

    await page.goBack();
    await rows.filter({ hasText: "Test results can't be read" }).getByRole('button', { name: /^Fix/ }).click();
    await expect(page).toHaveURL(/\/integrations/);
  });

  test('6.5 the dispute item opens the PR detail at its build section, with Keep and Remove', async ({ page }) => {
    await patch(page);
    await signIn(page, DEMO.manager);

    await card(page, 'Do today').locator('li.todo-item').filter({ hasText: 'Build dispute awaiting your decision' }).getByRole('button', { name: /^Decide/ }).click();

    await expect(page).toHaveURL(/\/pull-requests\?.*pr=ac-pr-1/);
    await expect(page).toHaveURL(/section=build/);

    const dialog = page.getByRole('dialog', { name: /!301/ });
    const section = dialog.locator('[data-test="pr-build"]');

    await expect(section).toBeInViewport();
    await expect(section.locator('[data-test="build-attribution"]')).toHaveText('Disputed');
    await expect(section.getByRole('button', { name: 'Keep' })).toBeVisible();
    await expect(section.getByRole('button', { name: 'Remove' })).toBeVisible();

    // closing drops the PR from the address, so a reload does not open it again
    await dialog.getByRole('button', { name: 'Close' }).last().click();
    await expect(page).not.toHaveURL(/pr=ac-pr-1/);
  });
});
