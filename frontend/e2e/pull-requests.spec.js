import { expect, test } from '@playwright/test';
import { DEMO, distinctIp, expectNoHorizontalScroll, signIn } from './helpers.js';

/**
 * Task 10.3: the Pull requests screens against the real backend (demo seed, today pinned to 28 Sep
 * 2026), following reference 7.3 "Screen detail — Pull requests": Rahul's Team tab with the PR detail
 * and PR standard modals, Priya's Person tab with All grouped by month, and the Admin's link to Rules.
 */
const h1 = (page, name) => page.getByRole('heading', { level: 1, name });
const card = (page, name) => page.locator('section.pl-card').filter({ has: page.getByRole('heading', { level: 2, name, exact: true }) });

test.beforeEach(async ({ context }) => {
  await distinctIp(context);
});

test('Rahul reviews the team and opens a PR merged below the standard', async ({ page }) => {
  await signIn(page, DEMO.manager);
  await page.goto('/pull-requests');

  await expect(h1(page, 'Pull requests · Platform team')).toBeVisible();
  await expect(page.locator('.pl-hdr .pl-eyebrow')).toHaveText('Manager view');
  await expect(page.locator('.pl-hdr .pl-caption')).toContainText('checked against the PR standard and the review comment standard');

  const kpis = page.getByRole('group', { name: 'Team pull requests' });

  await expect(kpis.locator('.pl-stat')).toHaveCount(5);
  await expect(kpis).toContainText('Target 85%');

  await expect(page.locator('section.pl-card').filter({ hasText: 'Signals for 1:1s, not a ranking' })).toBeVisible();
  await expect(card(page, 'Checks across the team').locator('li')).not.toHaveCount(0);
  // change tfs-build-attribution-and-pr-cleanup (task 3.3): review signals are auto by default, and no demo repo has
  // 5 commented PRs in Sprint 43, so the team's comment mix is hidden (the per-repo notice comes with task 6.3)
  await expect(card(page, 'Review comments across the team')).toContainText('No review comments yet.');

  const below = card(page, 'Merged without meeting the standard');

  await expect(below.locator('tbody tr')).not.toHaveCount(0);
  await below.locator('tbody tr').first().click();

  const detail = page.getByRole('dialog');

  await expect(detail).toContainText(/PR standard · \d+%/);
  await expect(detail).toContainText('Reviewers and comments');
  await expect(detail.getByText('Fail', { exact: true }).first()).toBeVisible();
  await detail.getByRole('button', { name: 'Close' }).last().click();

  await page.locator('.pl-hdr').getByRole('button', { name: 'PR standard' }).click();

  const standard = page.getByRole('dialog', { name: 'PR standard' });

  await expect(standard).toContainText('Part 1 · Title');
  await expect(standard).toContainText('Part 2 · The pull request');
  await expect(standard).toContainText('Part 3 · Review comments');
  await expect(standard.getByRole('link', { name: 'Edit in Rules & thresholds' })).toHaveCount(0);
  await standard.getByRole('button', { name: 'Close' }).last().click();

  await expectNoHorizontalScroll(page);
});

test('Priya sees her PRs with a dot per check, and All groups them by month', async ({ page }) => {
  await signIn(page, DEMO.employee);
  await page.goto('/pull-requests');

  await expect(h1(page, 'Priya Shah')).toBeVisible();
  await expect(page.getByRole('tab', { name: 'Team' })).toHaveCount(0);
  await expect(page.getByRole('group', { name: 'Pull requests of the person' }).locator('.pl-stat')).toHaveCount(5);

  await page.locator('.pl-hdr').getByRole('button', { name: 'All', exact: true }).click();

  await expect(page.getByRole('combobox', { name: 'Period' })).toHaveCount(0);

  const prs = card(page, 'Pull requests · All');

  await expect(prs.locator('.pl-eyebrow').first()).toHaveText(/^\d{4}-\d{2}$/);
  await expect(prs.getByRole('listitem').first()).toHaveAttribute('aria-label', /: (Pass|Fail|Pending|N\/A)( — .*)?$/);

  await prs.locator('tbody tr').first().click();
  await expect(page.getByRole('dialog')).toContainText('Reviewers and comments');
  await page.getByRole('dialog').getByRole('button', { name: 'Close' }).last().click();

  await page.locator('.pl-hdr').getByRole('button', { name: 'Back to periods' }).click();
  await expect(page.getByRole('combobox', { name: 'Period' })).toBeVisible();
  await expectNoHorizontalScroll(page);
});

test('an Admin can open Rules from the PR standard', async ({ page }) => {
  await signIn(page, DEMO.admin);
  await page.goto('/pull-requests');

  await page.locator('.pl-hdr').getByRole('button', { name: 'PR standard' }).click();
  await expect(page.getByRole('dialog', { name: 'PR standard' }).getByRole('link', { name: 'Edit in Rules & thresholds' })).toBeVisible();
});

/**
 * Change tfs-live-connector 8.2: the PR views for TFS rows. The real answers are patched with
 * anonymized TFS pull requests (Person A–D style data, ABC-123 keys, tfs.example.local) that cover
 * every new state: the TFS badge and "Open in TFS" link, Draft, an N/A build dot, an approximate size
 * with its reason, and "Not enough data" below the Rules minimum sample.
 */
test.describe('Pull requests · TFS states', () => {
  const URL_BASE = 'https://tfs.example.local:8443/tfs/DefaultCollection/Product/_git/server/pullrequest';
  const CHECKS = [
    { k: 'title', l: 'Title pattern', state: 'pass' },
    { k: 'item', l: 'Linked work item', state: 'pass' },
    { k: 'size', l: 'Size ≤ 400 lines', state: 'fail' },
    { k: 'build', l: 'Build passed', state: 'na' },
  ];
  const TFS_PR = {
    id: 'tfs-pr-1',
    number: '!101',
    tool: 'TFS',
    repo: 'server',
    title: 'Product 10.0.3 | ABC-123 | Search | Export times out on long windows',
    status: 'Completed',
    openedAt: '2026-09-10',
    linesChanged: 0,
    filesChanged: 140,
    sizeApproximate: true,
    isDraft: false,
    buildState: 'na',
    approvals: 1,
    url: `${URL_BASE}/101`,
    checks: CHECKS,
    score: 0.67,
    suggestedTitle: null,
  };
  const DRAFT_PR = {
    ...TFS_PR,
    id: 'tfs-pr-2',
    number: '!102',
    title: 'ABC-124 feat(search): draft of the export rework',
    status: 'Active',
    linesChanged: 120,
    filesChanged: 4,
    sizeApproximate: false,
    isDraft: true,
    buildState: 'pending',
    approvals: 0,
    url: `${URL_BASE}/102`,
    checks: [],
    score: null,
  };
  const DETAIL = {
    id: 'tfs-pr-1',
    checks: CHECKS.map((c) => ({ ...c, why: c.k === 'size' ? '140 files — size approximate' : null })),
    score: 0.67,
    titleOk: true,
    rubberStamp: false,
    reviews: [],
    suggestedTitle: null,
    pr: { ...TFS_PR, authorId: null, authorName: 'Person A', mergedAt: '2026-09-11', firstReviewHours: 3, workItemKey: 'ABC-123' },
  };
  const FEW_COMMENTS = { state: 'insufficient', count: 3, min: 10, unit: 'comments' };
  const FEW_REVIEWS = { state: 'insufficient', count: 4, min: 10, unit: 'reviews' };

  async function patch(page) {
    await page.route(/\/api\/v1\/pull_requests\/team(\?|$)/, async (route) => {
      const res = await route.fetch();
      const json = await res.json();

      json.people = (json.people ?? []).map((p, i) => (i === 0 ? { ...p, commentSample: FEW_COMMENTS, stampSample: FEW_REVIEWS } : p));
      json.belowStandard = [DETAIL];
      await route.fulfill({ response: res, json });
    });

    await page.route(/\/api\/v1\/pull_requests\/people\/[^/?]+(\?|$)/, async (route) => {
      const res = await route.fetch();
      const json = await res.json();

      json.stats = { ...json.stats, stdPct: null, commentSample: FEW_COMMENTS, stampSample: FEW_REVIEWS };
      json.view = { ...json.view, prs: [TFS_PR, DRAFT_PR] };
      delete json.groups;
      await route.fulfill({ response: res, json });
    });

    await page.route(/\/api\/v1\/pull_requests\/prs\/tfs-pr-1$/, (route) => route.fulfill({ json: DETAIL }));
  }

  test('Team tab: TFS badge, link, approximate size, N/A build and "Not enough data"', async ({ page }) => {
    await patch(page);
    await signIn(page, DEMO.manager);
    await page.goto('/pull-requests');

    const people = page.getByRole('table', { name: 'People and their pull requests' });

    await expect(people.locator('tbody tr').first()).toContainText('Not enough data (3 of 10 comments)');
    await expect(people.locator('tbody tr').first()).toContainText('Not enough data (4 of 10 reviews)');

    const below = card(page, 'Merged without meeting the standard');
    const row = below.locator('tbody tr').first();

    await expect(row.locator('.pl-badge').filter({ hasText: /^TFS$/ })).toBeVisible();
    await expect(row.getByRole('link', { name: 'Open !101 in TFS (new tab)' })).toHaveAttribute('href', `${URL_BASE}/101`);
    await expect(row.getByRole('link', { name: 'Open !101 in TFS (new tab)' })).toHaveAttribute('target', '_blank');
    await expect(row).toContainText('140 files');
    await expect(row.locator('.pl-badge').filter({ hasText: 'Approximate' })).toHaveAttribute('title', /could not be counted in full/);
    await expect(row.getByRole('listitem', { name: /^Build passed: N\/A — No build policy/ })).toHaveClass(/is-na/);

    // the deep link does not open the detail
    await row.getByRole('link', { name: 'Open !101 in TFS (new tab)' }).evaluate((a) => a.addEventListener('click', (e) => e.preventDefault()));
    await row.getByRole('link', { name: 'Open !101 in TFS (new tab)' }).click();
    await expect(page.getByRole('dialog')).toHaveCount(0);

    await row.click();

    const detail = page.getByRole('dialog');

    await expect(detail.locator('.pl-badge').filter({ hasText: /^TFS$/ })).toBeVisible();
    await expect(detail.getByRole('link', { name: 'Open in TFS' })).toHaveAttribute('href', `${URL_BASE}/101`);
    await expect(detail).toContainText('140 files changed');
    await expect(detail.locator('[data-test="size-approximate-reason"]')).toContainText('could not be counted in full');
    await expect(detail).toContainText('N/A');
    await expect(detail).toContainText('No build policy on the target branch');
  });

  test('Person tab: Draft listed but not scored, and "Not enough data" for the comment mix and rubber-stamps', async ({ page }) => {
    await patch(page);
    await signIn(page, DEMO.employee);
    await page.goto('/pull-requests');

    // change tfs-build-attribution-and-pr-cleanup (task 3.3): with review signals auto, the repos of these PRs have
    // fewer than 5 commented PRs in the period, so Priya's comments feed no comment mix and her reviews there count
    // toward no rubber-stamp sample (the per-repo notice comes with task 6.3)
    await expect(card(page, 'Review comments Priya wrote')).toContainText('No review comments in this period.');
    await expect(page.getByRole('group', { name: 'Pull requests of the person' })).toContainText(
      /rubber-stamps: Not enough data \(\d of 10 reviews\)/,
    );

    const prs = page.locator('section.pl-card').filter({ has: page.getByRole('heading', { level: 2, name: /^Pull requests · / }) });
    const draft = prs.locator('tbody tr').filter({ hasText: '!102' });

    await expect(draft.locator('.pl-badge').filter({ hasText: /^Draft$/ })).toBeVisible();
    await expect(draft).toContainText('Not scored · draft');
    await expect(draft).toContainText('120 lines');
    await expect(draft.getByRole('listitem')).toHaveCount(0);

    const approximate = prs.locator('tbody tr').filter({ hasText: '!101' });

    await expect(approximate.locator('.pl-badge').filter({ hasText: /^Draft$/ })).toHaveCount(0);
    await expect(approximate.locator('.pl-badge').filter({ hasText: 'Approximate' })).toBeVisible();
    await expect(approximate.getByRole('link', { name: 'Open !101 in TFS (new tab)' })).toBeVisible();

    await expectNoHorizontalScroll(page);
  });
});
