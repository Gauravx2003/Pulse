import { expect, test } from '@playwright/test';
import { sql } from './db.js';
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

  // change tfs-build-attribution-and-pr-cleanup (tasks 3.3 and 6.3): review signals are auto by default, and no demo repo
  // has 5 commented PRs in Sprint 43, so every repo is off: the comment and rubber-stamp tiles and columns are hidden
  await expect(kpis.locator('.pl-stat')).toHaveCount(3);
  await expect(kpis).toContainText('Target 85%');
  await expect(kpis).not.toContainText('Rubber-stamp');
  await expect(page.getByRole('table', { name: 'People and their pull requests' }).getByRole('columnheader', { name: 'Rubber-stamp' })).toHaveCount(0);

  await expect(page.locator('section.pl-card').filter({ hasText: 'Signals for 1:1s, not a ranking' })).toBeVisible();
  await expect(card(page, 'Checks across the team').locator('li')).not.toHaveCount(0);
  // ... and the comment mix gives way to one line per repo
  const mixCard = card(page, 'Review comments across the team');

  await expect(mixCard.locator('[data-test="review-signals-off"]')).not.toHaveCount(0);
  await expect(mixCard.locator('[data-test="review-signals-off"]').first()).toContainText(/ · Review signals off for this repo: \d+ human comments? on \d+ PRs? in this period/);
  await expect(mixCard.getByRole('img')).toHaveCount(0);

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
      // no review signals answer: the figures show as before task 6.3 (its own cases set the signals)
      json.reviewSignals = [];
      await route.fulfill({ response: res, json });
    });

    await page.route(/\/api\/v1\/pull_requests\/people\/[^/?]+(\?|$)/, async (route) => {
      const res = await route.fetch();
      const json = await res.json();

      json.stats = { ...json.stats, stdPct: null, commentSample: FEW_COMMENTS, stampSample: FEW_REVIEWS };
      json.view = { ...json.view, prs: [TFS_PR, DRAFT_PR] };
      json.reviewSignals = [];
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
    await expect(below.getByRole('columnheader', { name: 'Repo' })).toBeVisible();
    await expect(row.locator('td').nth(1)).toHaveText('server');
    await below.locator('[data-test="below-search"]').fill('serv');
    await expect(below.locator('tbody tr')).toHaveCount(1);
    await below.locator('[data-test="below-search"]').fill('');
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
    await expect(detail.locator('[data-test="pr-repo"]')).toHaveText('server');
    await expect(detail.locator('[data-test="pr-facts"]')).toContainText('Work itemABC-123');
    await expect(detail.locator('[data-test="pr-facts"]')).toContainText('First review3 h');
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
    // toward no rubber-stamp sample (the patch sends no signals, so no per-repo line: task 6.3 has its own cases)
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

/**
 * Change tfs-build-attribution-and-pr-cleanup, tasks 6.1 and 6.2: the release pill and filter on the PR list, and the
 * PR Detail Modal's target branch, review-signals notice, "No review comments" and build section. The component cases
 * patch the answers with anonymized TFS data (Person A style, ABC-123 keys, tfs.example.local); the flow runs on the
 * real backend.
 */
test.describe('Pull requests · releases and build attribution', () => {
  const TFS = 'https://tfs.example.local:8443/tfs/DefaultCollection/Product';
  const PASS = [
    { k: 'title', l: 'Title pattern', state: 'pass' },
    { k: 'item', l: 'Linked work item', state: 'pass' },
  ];

  function row(id, number, title, extra = {}) {
    return {
      id,
      number,
      tool: 'TFS',
      repo: 'server',
      title,
      status: 'Completed',
      openedAt: '2026-09-10',
      linesChanged: 120,
      filesChanged: 4,
      sizeApproximate: false,
      isDraft: false,
      approvals: 1,
      url: `${TFS}/_git/server/pullrequest/${number.slice(1)}`,
      checks: PASS,
      score: 1,
      suggestedTitle: null,
      release: null,
      targetBranch: 'master',
      ...extra,
    };
  }

  const R1 = row('rel-1', '!201', 'Product 10.0.3 | ABC-201 | Search | Export times out', { release: '10.0.3' });
  const R2 = row('rel-2', '!202', 'Product 8.2.10 | ABC-202 | NCM | Fix backup', { release: '8.2.10' });
  const R3 = row('rel-3', '!203', 'ABC-203 fix(search): export timeout', { targetBranch: 'dev' });

  test('6.1 every PR row has a release pill, and the release filter lists only that release', async ({ page }) => {
    const asked = [];

    await page.route(/\/api\/v1\/pull_requests\/people\/[^/?]+(\?|$)/, async (route) => {
      const url = new URL(route.request().url());
      const release = url.searchParams.get('release');
      const res = await route.fetch();
      const json = await res.json();
      const all = [R1, R2, R3];
      const pill = (p) => p.release ?? p.targetBranch;

      asked.push(release);
      json.view = { ...json.view, prs: release ? all.filter((p) => pill(p) === release) : all };
      // the figures (and "PRs raised") are over the period's own PRs, whatever the release filter lists
      json.stats = { ...json.stats, mine: all.map((p) => p.id) };
      json.release = release;
      json.releases = ['10.0.3', '8.2.10', 'dev'];
      delete json.groups;
      await route.fulfill({ response: res, json });
    });

    await signIn(page, DEMO.employee);
    await page.goto('/pull-requests');

    const prs = page.locator('section.pl-card').filter({ has: page.getByRole('heading', { level: 2, name: /^Pull requests · / }) });

    await expect(prs.locator('tbody tr')).toHaveCount(3);
    await expect(prs.locator('tbody tr').filter({ hasText: '!201' }).locator('[data-test="release-pill"]')).toHaveText('→ 10.0.3');
    await expect(prs.locator('tbody tr').filter({ hasText: '!202' }).locator('[data-test="release-pill"]')).toHaveText('→ 8.2.10');
    // no version in the title: the target branch
    await expect(prs.locator('tbody tr').filter({ hasText: '!203' }).locator('[data-test="release-pill"]')).toHaveText('→ dev');
    await expect(prs.locator('[data-test="release-pill"]')).toHaveCount(3);

    const filter = prs.getByRole('combobox', { name: 'Release' });

    await expect(filter.locator('option')).toHaveText(['All releases', '→ 10.0.3', '→ 8.2.10', '→ dev']);

    const kpis = page.getByRole('group', { name: 'Pull requests of the person' });
    const raised = kpis.locator('.pl-stat').first();

    await expect(raised).toContainText('3');

    await filter.selectOption('10.0.3');
    await expect(prs.locator('tbody tr')).toHaveCount(1);
    await expect(prs.locator('tbody tr')).toContainText('!201');
    expect(asked).toContain('10.0.3');
    // the figures stay the whole period's
    await expect(raised).toContainText('3');

    await filter.selectOption('');
    await expect(prs.locator('tbody tr')).toHaveCount(3);
    await expectNoHorizontalScroll(page);
  });

  test('6.1 the Team tab\'s PRs merged below the standard carry the pill', async ({ page }) => {
    await page.route(/\/api\/v1\/pull_requests\/team(\?|$)/, async (route) => {
      const res = await route.fetch();
      const json = await res.json();

      json.belowStandard = [{ id: R3.id, checks: R3.checks, score: 1, reviews: [], pr: R3 }];
      await route.fulfill({ response: res, json });
    });

    await signIn(page, DEMO.manager);
    await page.goto('/pull-requests');

    const below = card(page, 'Merged without meeting the standard');

    await expect(below.locator('tbody tr').first().locator('[data-test="release-pill"]')).toHaveText('→ dev');
  });

  test('the PR lists search by number, title or release and sort by column', async ({ page }) => {
    const prs3 = [
      { ...R1, openedAt: '2026-09-12', linesChanged: 40 },
      { ...R2, openedAt: '2026-09-02', linesChanged: 900 },
      { ...R3, openedAt: '2026-09-20', linesChanged: 300 },
    ];

    await page.route(/\/api\/v1\/pull_requests\/team(\?|$)/, async (route) => {
      const res = await route.fetch();
      const json = await res.json();

      json.belowStandard = prs3.map((p) => ({ id: p.id, checks: p.checks, score: 0.5, reviews: [], pr: p }));
      await route.fulfill({ response: res, json });
    });

    await signIn(page, DEMO.manager);
    await page.goto('/pull-requests');

    const below = card(page, 'Merged without meeting the standard');
    const numbers = (c) => c.locator('tbody tr td:first-child');

    await expect(below.locator('tbody tr')).toHaveCount(3);

    // sort: Created oldest first, then newest first; Size largest first
    const table = below.getByRole('table', { name: 'PRs merged below the standard' });

    await table.getByRole('button', { name: 'Created' }).click();
    await expect(numbers(below)).toContainText(['!202', '!201', '!203']);
    await table.getByRole('button', { name: 'Created' }).click();
    await expect(numbers(below)).toContainText(['!203', '!201', '!202']);
    await table.getByRole('button', { name: 'Size' }).click();
    await expect(numbers(below)).toContainText(['!202', '!203', '!201']);

    // search: by release, by number, by title, and nothing
    const search = below.getByRole('searchbox', { name: 'Search PRs merged below the standard' });

    await search.fill('8.2.10');
    await expect(numbers(below)).toContainText(['!202']);
    await expect(below.locator('tbody tr')).toHaveCount(1);
    await search.fill('#203');
    await expect(numbers(below)).toContainText(['!203']);
    await search.fill('export');
    await expect(below.locator('tbody tr')).toHaveCount(2);
    await search.fill('no such pr');
    await expect(below).toContainText('No PRs match “no such pr”.');

    // the team's People table sorts too
    await expect(page.getByRole('table', { name: 'People and their pull requests' }).getByRole('button', { name: 'PRs' })).toBeVisible();
  });

  test('"PRs raised" leaves out Abandoned PRs, as the Team tab\'s PRs column does, while the list still shows them', async ({ page }) => {
    await page.route(/\/api\/v1\/pull_requests\/people\/[^/?]+(\?|$)/, async (route) => {
      const res = await route.fetch();
      const json = await res.json();

      json.view = { ...json.view, prs: [R1, R2, { ...R3, status: 'Abandoned' }] };
      json.stats = { ...json.stats, mine: [R1.id, R2.id], title: 1 };
      delete json.groups;
      await route.fulfill({ response: res, json });
    });

    await signIn(page, DEMO.employee);
    await page.goto('/pull-requests');

    const prs = page.locator('section.pl-card').filter({ has: page.getByRole('heading', { level: 2, name: /^Pull requests · / }) });
    const kpis = page.getByRole('group', { name: 'Pull requests of the person' });

    await expect(prs.locator('tbody tr')).toHaveCount(3);
    await expect(kpis.locator('.pl-stat').first()).toContainText('2');
    await expect(kpis.locator('.pl-stat').nth(2)).toContainText('/ 2');
    await expect(kpis.locator('.pl-stat').nth(2)).toContainText('1 to fix');
  });

  test('a standard check filters the PR list to the PRs that failed or passed it, and a click on a check scrolls there', async ({ page }) => {
    const ITEM = { k: 'item', l: 'Linked work item' };
    const fail = (c) => ({ ...c, state: 'fail' });

    await page.route(/\/api\/v1\/pull_requests\/people\/[^/?]+(\?|$)/, async (route) => {
      const res = await route.fetch();
      const json = await res.json();

      json.view = {
        ...json.view,
        prs: [
          { ...R1, checks: [fail(PASS[0]), PASS[1]] },
          { ...R2, checks: [PASS[0], fail(PASS[1])] },
          { ...R3, checks: [fail(PASS[0]), fail(PASS[1])] },
          { ...row('rel-4', '!204', 'ABC-204 docs: a draft', { isDraft: true }), checks: [] },
        ],
        checkShare: [
          { k: 'title', l: 'Title pattern', pct: 33 },
          { k: ITEM.k, l: ITEM.l, pct: 33 },
        ],
      };
      delete json.groups;
      await route.fulfill({ response: res, json });
    });

    await signIn(page, DEMO.employee);
    await page.goto('/pull-requests');

    const prs = page.locator('[data-test="person-prs"]');
    const numbers = prs.locator('tbody tr td:first-child');
    const filter = prs.getByRole('combobox', { name: 'Standard check' });

    await expect(prs.locator('tbody tr')).toHaveCount(4);
    await expect(filter.locator('option')).toHaveText(['All checks', 'Title pattern', ITEM.l]);
    await expect(prs.getByRole('combobox', { name: 'Check result' })).toHaveCount(0);

    // a click on a check in Standard checks lists the PRs that failed it, and brings the list into view
    await card(page, /^Standard checks · /).getByRole('button', { name: /^Linked work item/ }).click();
    await expect(filter).toHaveValue('item');
    await expect(prs.getByRole('combobox', { name: 'Check result' })).toHaveValue('fail');
    await expect(prs.locator('tbody tr')).toHaveCount(2);
    await expect(numbers).toContainText(['!202', '!203']);
    await expect(prs).toBeInViewport();

    // the PRs that passed it; a draft is never scored, so neither list has it
    await prs.getByRole('combobox', { name: 'Check result' }).selectOption('pass');
    await expect(numbers).toContainText(['!201']);
    await expect(prs.locator('tbody tr')).toHaveCount(1);

    // with the search, and nothing left
    await prs.getByRole('searchbox', { name: 'Search pull requests' }).fill('zzz');
    await expect(prs.locator('[data-test="pr-search-empty"]')).toHaveText('No pull requests passed “Linked work item” and match “zzz”.');
    await prs.getByRole('searchbox', { name: 'Search pull requests' }).fill('');

    await filter.selectOption('');
    await expect(prs.locator('tbody tr')).toHaveCount(4);
    await expect(prs.getByRole('combobox', { name: 'Check result' })).toHaveCount(0);
  });

  test('the Person tab\'s PR list searches and sorts', async ({ page }) => {
    await page.route(/\/api\/v1\/pull_requests\/people\/[^/?]+(\?|$)/, async (route) => {
      const res = await route.fetch();
      const json = await res.json();

      json.view = { ...json.view, prs: [{ ...R1, linesChanged: 40 }, { ...R2, linesChanged: 900 }, { ...R3, linesChanged: 300 }] };
      delete json.groups;
      await route.fulfill({ response: res, json });
    });

    await signIn(page, DEMO.employee);
    await page.goto('/pull-requests');

    const prs = page.locator('section.pl-card').filter({ has: page.getByRole('heading', { level: 2, name: /^Pull requests · / }) });
    const numbers = prs.locator('tbody tr td:first-child');

    await expect(prs.locator('tbody tr')).toHaveCount(3);
    await prs.getByRole('button', { name: 'Size' }).click();
    await expect(numbers).toContainText(['!202', '!203', '!201']);

    const search = prs.getByRole('searchbox', { name: 'Search pull requests' });

    await search.fill('ncm');
    await expect(prs.locator('tbody tr')).toHaveCount(1);
    await expect(numbers).toContainText(['!202']);
    await search.fill('dev');
    await expect(numbers).toContainText(['!203']);
    await search.fill('zzz');
    await expect(prs.locator('[data-test="pr-search-empty"]')).toHaveText('No pull requests match “zzz”.');
    await search.fill('');
    await expect(prs.locator('tbody tr')).toHaveCount(3);
    await expectNoHorizontalScroll(page);
  });

  // ------------------------------------------------------------------ 6.2

  const BUILD_LABEL = 'Build / pipeline passed';

  /** The detail and build answers of one attribution state. */
  function state(attribution, { category = 'test', na = false, why, buildState = 'failed', canDispute = false, canDecide = false, decision = null, build = {} } = {}) {
    const id = `b-${attribution}`;
    const check = { k: 'build', l: BUILD_LABEL, state: na ? 'na' : 'fail', ok: na ? null : false, why, attribution, category, na };
    const labels = { test: 'Test', build_script: 'Build/script', infra: 'Infra/timeout', canceled: 'Canceled', unknown: 'No evidence' };

    return {
      id,
      row: row(id, `!3${Object.keys(STATES_ORDER).indexOf(attribution)}0`, `Product 10.0.3 | ABC-300 | Build | ${attribution}`, { checks: [...PASS, { k: 'build', l: BUILD_LABEL, state: check.state, why }] }),
      detail: {
        id,
        checks: [...PASS.map((c) => ({ ...c, ok: true, why: '' })), check],
        score: na ? 1 : 0.67,
        titleOk: true,
        rubberStamp: false,
        reviewSignals: [{ repo: 'server', on: true, humanComments: 7, prsWithComments: 5 }],
        reviews: [{ reviewerId: 'r1', reviewerName: 'Person B', vote: 'Approved', comments: [] }],
        suggestedTitle: null,
        pr: { ...row(id, '!300', 'x'), title: `Product 10.0.3 | ABC-300 | Build | ${attribution}`, authorId: 'p1', authorName: 'Person A', mergedAt: '2026-09-11', firstReviewHours: 2, workItemKey: 'ABC-300', buildState, release: '10.0.3', targetBranch: 'master' },
      },
      build: {
        pr: { id, tool: 'TFS', buildState },
        check: { ok: na ? null : false, na, why, attribution, category },
        build: {
          externalId: 'tfs|9001',
          definitionName: 'PR build',
          result: 'failed',
          finishedAt: '2026-09-10T05:20:00Z',
          category,
          categoryLabel: labels[category],
          policyBlocking: true,
          stale: false,
          detailCaptured: true,
          previewOnly: false,
          testsTruncated: false,
          preview: null,
          url: `${TFS}/_build/results?buildId=9001`,
          failedSteps: [
            { recordType: 'Stage', name: 'Build and test', id: 's1', errors: [] },
            { recordType: 'Job', name: 'Agent job 1', id: 'j1', parent: 's1', errors: [] },
            { recordType: 'Task', name: 'Publish test results', id: 't1', parent: 'j1', errors: ['There are one or more test failures detected'] },
          ],
          failedTests: [
            { name: 'Suite.Orders.CreatesOrder', message: 'Expected 2 but was 3', run: 'Unit' },
            { name: 'Suite.Orders.CancelsOrder', message: 'Timed out after 30 s', run: 'Unit' },
            { name: 'Suite.Orders.ListsOrders', message: 'Null reference', run: 'Unit' },
          ],
          evidence: { message: 'There are one or more test failures detected', from: 'Publish test results' },
          ...build,
        },
        decision,
        canDispute,
        canDecide,
      },
    };
  }

  const STATES_ORDER = { own_break: 0, disputed: 1, kept: 2, removed: 3, infra: 4, canceled: 5, no_evidence: 6, not_run: 7 };

  const STATES = [
    { badge: 'Own PR break', counts: true, s: state('own_break', { why: 'Own PR break: Test · 3 failed tests', canDispute: true, canDecide: true }) },
    {
      badge: 'Disputed',
      counts: true,
      s: state('disputed', {
        why: 'Own PR break: Test · 200+ failed tests',
        canDecide: true,
        decision: { state: 'open', raisedByName: 'Person A', raisedAt: '2026-09-12T05:00:00Z', reason: 'test is flaky on the shared agent' },
        build: { testsTruncated: true },
      }),
    },
    {
      badge: 'Kept',
      counts: true,
      s: state('kept', { category: 'unknown', why: 'Own PR break: No evidence', decision: { state: 'kept', decidedByName: 'Person C', decisionReason: 'confirmed broken compile with the author' }, build: { failedSteps: [], failedTests: [], evidence: null } }),
    },
    {
      badge: 'Removed',
      counts: false,
      na: 'Removed by a manager as Flaky',
      s: state('removed', { na: true, why: 'Removed by a manager as Flaky', decision: { state: 'removed', removedAs: 'flaky', decidedByName: 'Person C', decisionReason: 'flaky on the shared agent pool' } }),
    },
    {
      badge: 'Infra/timeout',
      counts: false,
      na: 'Infra/timeout (agent timeout)',
      s: state('infra', {
        category: 'infra',
        na: true,
        why: 'Infra/timeout (agent timeout)',
        build: {
          failedSteps: [{ recordType: 'Job', name: 'Agent job 1', id: 'j1', errors: ['The job running on agent Agent-01 ran longer than the maximum time of 120 minutes.'] }],
          failedTests: [],
          evidence: { message: 'The job running on agent Agent-01 ran longer than the maximum time of 120 minutes.', from: 'Agent job 1' },
        },
      }),
    },
    { badge: 'Canceled', counts: false, na: 'Canceled', s: state('canceled', { category: 'canceled', na: true, why: 'Canceled', build: { failedTests: [] } }) },
    {
      badge: 'No evidence',
      counts: false,
      na: 'No evidence: build deleted before capture',
      s: state('no_evidence', { category: 'unknown', na: true, why: 'No evidence: build deleted before capture', build: { result: null, detailCaptured: false, previewOnly: true, url: null, failedSteps: [], failedTests: [], evidence: null } }),
    },
    { badge: 'Not run before merge', counts: false, na: 'Not run before merge', s: state('not_run', { na: true, why: 'Not run before merge', buildState: 'pending' }) },
  ];

  async function patchStates(page, list) {
    const buildCalls = [];

    await page.route(/\/api\/v1\/pull_requests\/people\/[^/?]+(\?|$)/, async (route) => {
      const res = await route.fetch();
      const json = await res.json();

      json.view = { ...json.view, prs: list.map((x) => x.s.row) };
      delete json.groups;
      await route.fulfill({ response: res, json });
    });

    for (const x of list) {
      await page.route(new RegExp(`/api/v1/pull_requests/prs/${x.s.id}$`), (route) => route.fulfill({ json: x.s.detail }));
      await page.route(new RegExp(`/api/v1/pull_requests/prs/${x.s.id}/build$`), (route) => {
        buildCalls.push(x.s.id);

        return route.fulfill({ json: x.s.build });
      });
    }

    return buildCalls;
  }

  test('6.2 the build section shows each attribution badge with its category, evidence, N/A reason and controls', async ({ page }) => {
    const buildCalls = await patchStates(page, STATES);

    await signIn(page, DEMO.employee);
    await page.goto('/pull-requests');

    const prs = page.locator('section.pl-card').filter({ has: page.getByRole('heading', { level: 2, name: /^Pull requests · / }) });
    const dialog = page.getByRole('dialog');

    for (const x of STATES) {
      await prs.locator('tbody tr').filter({ hasText: x.s.row.number }).click();

      const section = dialog.locator('[data-test="pr-build"]');

      await expect(section.locator('[data-test="build-attribution"]'), x.badge).toHaveText(x.badge);
      await expect(section).toContainText(x.counts ? 'counts against the PR' : 'not counted');

      if (x.na) {
        await expect(section.locator('[data-test="build-na"]')).toHaveText(`N/A — ${x.na}`);
        await expect(dialog.getByRole('listitem').filter({ hasText: BUILD_LABEL })).toContainText(x.na);
      } else {
        await expect(section.locator('[data-test="build-na"]')).toHaveCount(0);
      }

      if (x.s.detail.pr.buildState === 'failed') {
        await expect(section.locator('[data-test="build-category"]')).toHaveText(x.s.build.build.categoryLabel);
      } else {
        // Not run before merge: no failed build to read
        await expect(section.locator('[data-test="build-category"]')).toHaveCount(0);
      }

      await expect(section.getByRole('button', { name: 'Dispute' })).toHaveCount(x.s.build.canDispute && x.s.detail.pr.buildState === 'failed' ? 1 : 0);
      await expect(section.getByRole('button', { name: 'Keep' })).toHaveCount(x.s.build.canDecide ? 1 : 0);
      await expect(section.getByRole('button', { name: 'Remove' })).toHaveCount(x.s.build.canDecide ? 1 : 0);

      await dialog.getByRole('button', { name: 'Close' }).last().click();
      await expect(dialog).toHaveCount(0);
    }

    expect(buildCalls).not.toContain('b-not_run');
  });

  test('6.2 an own PR break lists its failed stages, jobs, tasks and tests, and the matched evidence', async ({ page }) => {
    await patchStates(page, STATES);
    await signIn(page, DEMO.employee);
    await page.goto('/pull-requests');

    const prs = page.locator('section.pl-card').filter({ has: page.getByRole('heading', { level: 2, name: /^Pull requests · / }) });

    await prs.locator('tbody tr').filter({ hasText: STATES[0].s.row.number }).click();

    const section = page.getByRole('dialog').locator('[data-test="pr-build"]');

    await expect(section.locator('[data-test="build-pipeline"]')).toHaveText('PR build');
    await expect(section).toContainText('Pipeline PR build · build tfs|9001');
    await expect(section.locator('[data-test="build-evidence"]')).toContainText('There are one or more test failures detected');
    await expect(section.locator('[data-test="build-steps"] li')).toHaveCount(3);
    await expect(section.locator('[data-test="build-steps"]')).toContainText('Stage');
    await expect(section.locator('[data-test="build-steps"]')).toContainText('Agent job 1');
    await expect(section.locator('[data-test="build-steps"]')).toContainText('Publish test results');
    await expect(section.locator('[data-test="build-tests"] li')).toHaveCount(3);
    await expect(section.locator('[data-test="build-tests"]')).toContainText('Suite.Orders.CreatesOrder');
    await expect(section.locator('[data-test="build-tests"]')).toContainText('Expected 2 but was 3');
    await expect(section.locator('[data-test="build-tests-truncated"]')).toHaveCount(0);
    await expect(section.getByRole('link', { name: 'Open build in TFS' })).toHaveAttribute('href', `${TFS}/_build/results?buildId=9001`);
    await page.getByRole('dialog').getByRole('button', { name: 'Close' }).last().click();

    // a disputed break with more failed tests than stored, and who disputed it
    await prs.locator('tbody tr').filter({ hasText: STATES[1].s.row.number }).click();
    await expect(section.locator('[data-test="build-tests-truncated"]')).toContainText('More failed tests than shown');
    await expect(section.locator('[data-test="build-decision"]')).toContainText('Dispute · awaiting a decision');
    await expect(section.locator('[data-test="dispute-reason"]')).toHaveText('test is flaky on the shared agent');
    await expect(section.locator('[data-test="build-decision"]')).toContainText('Raised by Person A');
    await page.getByRole('dialog').getByRole('button', { name: 'Close' }).last().click();

    // a build deleted before capture: the preview alone, no tool link
    await prs.locator('tbody tr').filter({ hasText: STATES[6].s.row.number }).click();
    await expect(section.locator('[data-test="build-preview-only"]')).toBeVisible();
    await expect(section.getByRole('link', { name: /Open build in/ })).toHaveCount(0);
  });

  test('6.2 the detail shows the target branch, hides comments while review signals are off, and "No review comments"', async ({ page }) => {
    const base = state('own_break', { why: 'Own PR break: Test' }).detail;
    const off = {
      ...base,
      id: 'sig-off',
      reviewSignals: [{ repo: 'server', on: false, humanComments: 9, prsWithComments: 2 }],
      reviews: [
        { reviewerId: 'r1', reviewerName: 'Person B', vote: 'Approved', comments: [{ class: 'Too short', body: 'issue: fix', isResolved: false, rewrite: null }] },
        // a reviewer whose TFS account matches no person (seen on live data): calc null, not a name
        { reviewerId: 'r2', reviewerName: { notApplicable: true }, vote: 'Approved', comments: [] },
      ],
      pr: { ...base.pr, buildState: 'passed' },
      checks: base.checks.filter((c) => c.k !== 'build'),
    };
    const empty = { ...off, id: 'sig-on', reviewSignals: [{ repo: 'server', on: true, humanComments: 7, prsWithComments: 5 }], reviews: [{ ...off.reviews[0], comments: [] }] };

    await page.route(/\/api\/v1\/pull_requests\/people\/[^/?]+(\?|$)/, async (route) => {
      const res = await route.fetch();
      const json = await res.json();

      json.view = { ...json.view, prs: [row('sig-off', '!401', 'Product 8.2.10 | ABC-401 | NCM | Off', { release: '8.2.10' }), row('sig-on', '!402', 'Product 8.2.10 | ABC-402 | NCM | On')] };
      delete json.groups;
      await route.fulfill({ response: res, json });
    });
    await page.route(/\/api\/v1\/pull_requests\/prs\/sig-off$/, (route) => route.fulfill({ json: off }));
    await page.route(/\/api\/v1\/pull_requests\/prs\/sig-on$/, (route) => route.fulfill({ json: empty }));

    await signIn(page, DEMO.employee);
    await page.goto('/pull-requests');

    const prs = page.locator('section.pl-card').filter({ has: page.getByRole('heading', { level: 2, name: /^Pull requests · / }) });
    const dialog = page.getByRole('dialog');

    await prs.locator('tbody tr').filter({ hasText: '!401' }).click();
    await expect(dialog.locator('[data-test="target-branch"]')).toHaveText('master');
    await expect(dialog.locator('[data-test="release-pill"]')).toHaveText('→ 10.0.3');
    await expect(dialog.locator('[data-test="review-signals-off"]')).toHaveText('Review signals off for this repo: 9 human comments on 2 PRs in this period');
    // reviewers and votes stay, the comment and its class do not
    await expect(dialog).toContainText('Person B');
    await expect(dialog.locator('li.review b').nth(1)).toHaveText('—');
    await expect(dialog).not.toContainText('notApplicable');
    await expect(dialog).not.toContainText('issue: fix');
    await expect(dialog.locator('.pl-badge').filter({ hasText: /^Too short$/ })).toHaveCount(0);
    await expect(dialog.locator('[data-test="pr-build"]')).toHaveCount(0);
    await dialog.getByRole('button', { name: 'Close' }).last().click();

    await prs.locator('tbody tr').filter({ hasText: '!402' }).click();
    await expect(dialog.locator('[data-test="review-signals-off"]')).toHaveCount(0);
    await expect(dialog.locator('[data-test="no-review-comments"]')).toHaveText('No review comments');
  });

  /**
   * The e2e flow on the real backend: a fresh TFS pull request of Priya's (a new id each run, so no cached result is
   * stale) merged in June 2026, outside the periods the other suites read, whose blocking build failed on tests.
   * Priya disputes it (badge Disputed, still counted); Rahul, her direct manager, removes it as flaky (the check
   * turns N/A, badge Removed). Only the PR lists are patched, to reach the PR; every build call is the backend's.
   */
  test.describe('dispute and remove', () => {
    const run = `${Date.now()}`;
    const EXT = `tfs|e2e-${run}`;
    const NUMBER = `!E2E${run.slice(-6)}`;
    let prId;

    test.beforeAll(() => {
      prId = sql(`INSERT INTO pull_requests (number, tool, repo, title, author_id, work_item_key, status, opened_at, merged_at,
                                             lines_changed, files_changed, build_state, target_branch, url, source, external_id)
                  SELECT '${NUMBER}', 'TFS', 'server', 'Product 10.0.3 | ABC-501 | Orders | Build flow check', id, 'ABC-501',
                         'Completed', '2026-06-10T05:00:00Z', '2026-06-11T05:00:00Z', 120, 4, 'failed', 'master',
                         '${TFS}/_git/server/pullrequest/501', 'e2e', 'e2e-${run}'
                  FROM people WHERE source = 'seed' AND external_id = 'ps'
                  RETURNING id`)
        .split('\n')[0]
        .trim();

      sql(`WITH b AS (
             INSERT INTO build_runs (definition_id, definition_name, reason, branch, commit_id, repository_id, result, started_at,
                                     finished_at, category, detail_captured, url, pull_request_id, policy_blocking,
                                     evaluation_status, source, external_id)
             VALUES ('def-pr', 'PR build', 'pullRequest', 'refs/pull/501/merge', 'c-e2e', 'repo-1', 'failed',
                     '2026-06-10T06:00:00Z', '2026-06-10T06:20:00Z', 'test', true, '${TFS}/_build/results?buildId=501',
                     '${prId}', true, 'rejected', 'tfs', '${EXT}')
             RETURNING id),
           s AS (INSERT INTO build_failed_steps (build_run_id, record_type, name, result, errors, source, external_id)
                 SELECT id, 'Task', 'Publish test results', 'failed', ARRAY['There are one or more test failures detected'], 'tfs', '${EXT}|t1' FROM b)
           INSERT INTO build_test_failures (build_run_id, test_run_name, automated_test_name, error_message, source, external_id)
           SELECT id, 'Unit', 'Suite.Orders.CreatesOrder', 'Expected 2 but was 3', 'tfs', '${EXT}|1|1' FROM b`);
    });

    test.afterAll(() => {
      sql(`DELETE FROM build_disputes WHERE build_external_id = '${EXT}'`);
      sql(`DELETE FROM pull_requests WHERE external_id = 'e2e-${run}' AND source = 'e2e'`);
    });

    function listed(extra = {}) {
      return row(prId, NUMBER, 'Product 10.0.3 | ABC-501 | Orders | Build flow check', { openedAt: '2026-06-10', release: '10.0.3', ...extra });
    }

    test('the author disputes, and the manager removes it as flaky', async ({ browser }) => {
      // Priya, the author
      const author = await browser.newPage();

      await author.route(/\/api\/v1\/pull_requests\/people\/[^/?]+(\?|$)/, async (route) => {
        const res = await route.fetch();
        const json = await res.json();

        json.view = { ...json.view, prs: [listed()] };
        delete json.groups;
        await route.fulfill({ response: res, json });
      });

      await signIn(author, DEMO.employee);
      await author.goto('/pull-requests');

      const prs = author.locator('section.pl-card').filter({ has: author.getByRole('heading', { level: 2, name: /^Pull requests · / }) });

      await prs.locator('tbody tr').filter({ hasText: NUMBER }).click();

      const dialog = author.getByRole('dialog').first();
      const section = dialog.locator('[data-test="pr-build"]');

      await expect(section.locator('[data-test="build-attribution"]')).toHaveText('Own PR break');
      await expect(section.locator('[data-test="build-category"]')).toHaveText('Test');
      await expect(section.locator('[data-test="build-tests"]')).toContainText('Suite.Orders.CreatesOrder');
      // never on one's own PR
      await expect(section.getByRole('button', { name: 'Keep' })).toHaveCount(0);
      await expect(section.getByRole('button', { name: 'Remove' })).toHaveCount(0);

      await section.getByRole('button', { name: 'Dispute' }).click();

      const form = author.getByRole('dialog', { name: 'Dispute this build failure' });

      await form.getByLabel('Why this is not an own PR break').fill('too short');
      await form.getByRole('button', { name: 'Dispute' }).click();
      await expect(form).toContainText('at least 10 characters');

      await form.getByLabel('Why this is not an own PR break').fill('test is flaky on the shared agent');
      await form.getByRole('button', { name: 'Dispute' }).click();
      await expect(form).toHaveCount(0);

      await expect(section.locator('[data-test="build-attribution"]')).toHaveText('Disputed');
      await expect(section).toContainText('counts against the PR');
      await expect(section.locator('[data-test="build-decision"]')).toContainText('test is flaky on the shared agent');
      await expect(section.getByRole('button', { name: 'Dispute' })).toHaveCount(0);
      await expect(dialog.getByRole('listitem').filter({ hasText: BUILD_LABEL }).locator('.pl-badge')).toHaveText('Fail');
      await author.close();

      // Rahul, her direct manager
      const manager = await browser.newPage();

      await manager.route(/\/api\/v1\/pull_requests\/team(\?|$)/, async (route) => {
        const res = await route.fetch();
        const json = await res.json();
        const pr = listed();

        json.belowStandard = [{ id: prId, checks: pr.checks, score: 0.67, reviews: [], pr }];
        await route.fulfill({ response: res, json });
      });

      await signIn(manager, DEMO.manager);
      await manager.goto('/pull-requests');
      await card(manager, 'Merged without meeting the standard').locator('tbody tr').filter({ hasText: NUMBER }).click();

      const mdialog = manager.getByRole('dialog').first();
      const msection = mdialog.locator('[data-test="pr-build"]');

      await expect(msection.locator('[data-test="build-attribution"]')).toHaveText('Disputed');
      // the dispute heads the build section, with its reason and Keep / Remove beside it
      const callout = msection.locator('[data-test="build-decision"]');

      await expect(callout).toContainText('Dispute · awaiting a decision');
      await expect(callout.locator('[data-test="dispute-reason"]')).toHaveText('test is flaky on the shared agent');
      await expect(callout.getByRole('button', { name: 'Keep' })).toBeVisible();
      // only the author disputes: the manager decides
      await expect(msection.getByRole('button', { name: 'Dispute' })).toHaveCount(0);
      await callout.getByRole('button', { name: 'Remove' }).click();

      const remove = manager.getByRole('dialog', { name: 'Remove this build failure' });

      await remove.getByLabel('Remove as').selectOption('flaky');
      await remove.getByLabel('Why it does not count').fill('flaky on the shared agent pool');
      await remove.getByRole('button', { name: 'Remove' }).click();
      await expect(remove).toHaveCount(0);

      await expect(msection.locator('[data-test="build-attribution"]')).toHaveText('Removed');
      await expect(msection).toContainText('not counted');
      await expect(msection.locator('[data-test="build-na"]')).toContainText('Removed by a manager as Flaky');

      const check = mdialog.getByRole('listitem').filter({ hasText: BUILD_LABEL });

      await expect(check.locator('.pl-badge')).toHaveText('N/A');
      await expect(check).toContainText('Removed by a manager as Flaky');
      await manager.close();
    });
  });
});

/**
 * Change tfs-build-attribution-and-pr-cleanup, task 6.3: review signals per repo on the Team and Person tabs. The
 * answers are patched with anonymized repos (server, web, mobile): all off hides the comment and rubber-stamp figures
 * and shows one line per repo, all on shows them as before, and a mix shows the figures of the repos that are on with
 * a line for each repo that is off.
 */
test.describe('Pull requests · review signals per repo', () => {
  const OFF = { repo: 'server', on: false, humanComments: 9, prsWithComments: 2 };
  const ON = { repo: 'web', on: true, humanComments: 14, prsWithComments: 6 };
  const OFF_ELSEWHERE = { repo: 'mobile', on: false, humanComments: 1, prsWithComments: 1 };
  const NOTICE = 'server · Review signals off for this repo: 9 human comments on 2 PRs in this period';
  const CLASSES = { Standard: 4, 'No label': 2, 'Too short': 1, 'Too short · no label': 0 };

  async function patchTeam(page, signals) {
    await page.route(/\/api\/v1\/pull_requests\/team(\?|$)/, async (route) => {
      const res = await route.fetch();
      const json = await res.json();

      json.reviewSignals = signals;
      json.stats = { ...(json.stats ?? {}), commentClasses: signals.some((r) => r.on) ? CLASSES : {}, stamps: 2 };
      await route.fulfill({ response: res, json });
    });
  }

  for (const [name, signals, expected] of [
    ['off', [OFF], { tiles: 3, notices: [NOTICE], mix: false, columns: false }],
    ['on', [{ ...OFF, on: true }], { tiles: 5, notices: [], mix: true, columns: true }],
    ['mixed', [OFF, ON], { tiles: 5, notices: [NOTICE], mix: true, columns: true }],
  ]) {
    test(`6.3 Team tab with review signals ${name}`, async ({ page }) => {
      await patchTeam(page, signals);
      await signIn(page, DEMO.manager);
      await page.goto('/pull-requests');

      const kpis = page.getByRole('group', { name: 'Team pull requests' });
      const mixCard = card(page, 'Review comments across the team');
      const people = page.getByRole('table', { name: 'People and their pull requests' });

      await expect(kpis.locator('.pl-stat')).toHaveCount(expected.tiles);
      await expect(kpis.getByText('Rubber-stamp approvals')).toHaveCount(expected.mix ? 1 : 0);
      await expect(mixCard.locator('[data-test="review-signals-off"]')).toHaveText(expected.notices);
      await expect(mixCard.getByRole('img')).toHaveCount(expected.mix ? 1 : 0);
      await expect(mixCard.locator('.pl-badge').filter({ hasText: /^Standard$/ })).toHaveCount(expected.mix ? 1 : 0);
      await expect(people.getByRole('columnheader', { name: 'Comments OK' })).toHaveCount(expected.columns ? 1 : 0);
      await expect(people.getByRole('columnheader', { name: 'Rubber-stamp' })).toHaveCount(expected.columns ? 1 : 0);
      // the by-period history never carries the comment and rubber-stamp columns, whatever the signals
      const history = page.getByRole('table', { name: 'Team pull requests by period' });

      await expect(history.getByRole('columnheader', { name: 'Comments OK' })).toHaveCount(0);
      await expect(history.getByRole('columnheader', { name: 'Rubber-stamp' })).toHaveCount(0);

      if (name === 'mixed') {
        await expect(mixCard).toContainText('Repos with review signals on');
      }

      await expectNoHorizontalScroll(page);
    });
  }

  async function patchPerson(page, signals, classes) {
    await page.route(/\/api\/v1\/pull_requests\/people\/[^/?]+(\?|$)/, async (route) => {
      const res = await route.fetch();
      const json = await res.json();
      const pr = (id, number, repo) => ({
        id, number, tool: 'TFS', repo, title: `Product 10.0.3 | ABC-${number.slice(1)} | Search | Change`, status: 'Completed',
        openedAt: '2026-09-10', linesChanged: 120, filesChanged: 4, sizeApproximate: false, isDraft: false, approvals: 1,
        url: null, checks: [], score: 1, suggestedTitle: null, release: '10.0.3', targetBranch: 'master',
      });

      json.reviewSignals = signals;
      json.stats = { ...json.stats, commentSample: null, stampSample: null, stamps: 1 };
      json.view = {
        ...json.view,
        prs: [pr('sg-1', '!601', 'server'), pr('sg-2', '!602', 'web')],
        reviews: [],
        comments: { classes, items: [{ class: 'No label', number: '!601', body: 'rename this', rewrite: 'suggestion: rename this, because …' }] },
      };
      delete json.groups;
      await route.fulfill({ response: res, json });
    });
  }

  test('6.3 Person tab: a line for each of their repos that is off, and the figures hidden while all are', async ({ page }) => {
    // server and web are off; mobile is off too but has none of the person's PRs, so it gets no line
    await patchPerson(page, [OFF, { ...ON, on: false }, OFF_ELSEWHERE], {});
    await signIn(page, DEMO.employee);
    await page.goto('/pull-requests');

    const mixCard = card(page, 'Review comments Priya wrote');
    const kpis = page.getByRole('group', { name: 'Pull requests of the person' });

    await expect(mixCard.locator('[data-test="review-signals-off"]')).toHaveText([
      NOTICE,
      'web · Review signals off for this repo: 14 human comments on 6 PRs in this period',
    ]);
    await expect(mixCard).not.toContainText('Rewrite to the standard');
    await expect(mixCard.locator('.pl-badge')).toHaveCount(0);
    await expect(kpis).toContainText('review signals off');
    await expect(kpis).not.toContainText('rubber-stamps');
  });

  test('6.3 Person tab with a mix: the figures of the repo that is on, and a line for the one that is off', async ({ page }) => {
    await patchPerson(page, [OFF, ON], CLASSES);
    await signIn(page, DEMO.employee);
    await page.goto('/pull-requests');

    const mixCard = card(page, 'Review comments Priya wrote');

    await expect(mixCard.locator('[data-test="review-signals-off"]')).toHaveText([NOTICE]);
    await expect(mixCard).toContainText('Repos with review signals on');
    await expect(mixCard.locator('.pl-badge').filter({ hasText: /^Standard$/ })).toHaveCount(1);
    await expect(mixCard).toContainText('Rewrite to the standard');
    await expect(page.getByRole('group', { name: 'Pull requests of the person' })).toContainText('1 rubber-stamps');
  });
});

/**
 * Change tfs-build-attribution-and-pr-cleanup, task 6.4: the Build health tab, with the answer patched (anonymized:
 * Person A, ABC keys, Suite.* tests). The spec's summary: 4 test and 2 build/script breaks counted, 5 agent timeouts
 * excluded. A nightly row opens its latest run with the commit range and merged PRs as "context, not attribution".
 */
test.describe('Pull requests · Build health', () => {
  const brk = (n, category, attribution, extra = {}) => ({
    prId: `bh-${n}`, number: `!7${String(n).padStart(2, '0')}`, title: `Product 10.0.3 | ABC-7${n} | Orders | Change ${n}`, repo: 'server',
    definitionName: 'Server PR build', workItemKey: `ABC-7${n}`, tool: 'TFS', openedAt: '2026-09-1' + (n % 10), authorId: 'p-a', authorName: 'Person A', attribution,
    counted: ['own_break', 'disputed', 'kept'].includes(attribution), category, why: null, ...extra,
  });

  const BREAKS = [
    ...[1, 2, 3].map((n) => brk(n, 'test', 'own_break')),
    brk(4, 'test', 'disputed', { dispute: { reason: 'The shared agent ran out of disk during the test run', raisedByName: 'Person A', raisedAt: '2026-09-20T09:30:00Z' } }),
    brk(5, 'build_script', 'own_break'),
    // ABC-71 again, in the ui repo: one ticket failing in two repos (server !701, ui !706) is "Multi-repo"
    brk(6, 'build_script', 'own_break', { authorId: 'p-b', authorName: 'Person B', repo: 'ui', definitionName: 'UI PR build', workItemKey: 'ABC-71' }),
    ...[7, 8, 9].map((n) => brk(n, 'infra', 'infra', { why: 'Infra/timeout (agent timeout)' })),
    // an author whose TFS account is linked to no person: calc sends the missing name as N/A (only all.view sees it)
    brk(10, 'infra', 'infra', { why: 'Infra/timeout (agent timeout)', authorId: { notApplicable: true }, authorName: { notApplicable: true } }),
    brk(11, 'infra', 'infra', { why: 'Infra/timeout (agent timeout)', authorId: 'p-b', authorName: 'Person B' }),
  ];

  const PEOPLE = [
    { personId: 'p-a', name: 'Person A', passed: 14, ownBreaks: 6, test: 4, buildScript: 2, judged: 20, excluded: 4, openDisputes: 1 },
    { personId: 'p-b', name: 'Person B', passed: 4, ownBreaks: 1, test: 0, buildScript: 1, judged: 5, excluded: 1, openDisputes: 0 },
    // none passed of 2 judged: 0 and 0% passed, never "—" or NaN
    { personId: 'p-c', name: 'Person C', passed: 0, ownBreaks: 2, test: 2, buildScript: 0, judged: 2, excluded: 0, openDisputes: 0 },
    // a server without `passed`: judged minus own breaks
    { personId: 'p-d', name: 'Person D', ownBreaks: 1, test: 1, buildScript: 0, judged: 3, excluded: 0, openDisputes: 0 },
  ];

  // passed PR builds: two of Person A's, one of Person B's (the list a Manager sees; the counts above are the period's)
  const PASSED = [
    // ABC-71's PR in a third repo passed
    brk(21, null, 'passed', { counted: false, repo: 'agent', definitionName: 'Agent PR build', workItemKey: 'ABC-71' }),
    brk(22, null, 'passed', { counted: false }),
    brk(23, null, 'passed', { counted: false, authorId: 'p-b', authorName: 'Person B' }),
  ];

  const HEALTH = {
    period: { from: '2026-09-15', to: '2026-09-28' },
    ownBreaks: {
      counted: 6,
      byCategory: { build_script: 2, test: 4 },
      excluded: 5,
      byReason: [
        { reason: 'infra', label: 'Infra/timeout', count: 5 },
        { reason: 'canceled', label: 'Canceled', count: 0 },
        { reason: 'no_evidence', label: 'No evidence', count: 0 },
        { reason: 'removed', label: 'Removed', count: 0 },
      ],
      openDisputes: 1,
      breaks: BREAKS,
      topTests: [
        { name: 'Suite.Orders.CreatesOrder', count: 3, prs: ['bh-1', 'bh-2', 'bh-4'] },
        { name: 'Suite.Orders.ListsOrders', count: 1, prs: ['bh-3'] },
      ],
    },
    passedBuilds: { passed: 3, judged: 9, builds: PASSED },
    people: PEOPLE,
    nightly: [
      {
        definitionId: 'def-n', definitionName: 'Nightly', branch: 'master',
        lastGreen: { id: 'run-g', startedAt: '2026-09-20T22:00:00Z', commitId: 'aaaaaaaa1111' },
        noGreenSince: { notApplicable: true },
        redStreak: 3,
        latest: { id: 'run-3', startedAt: '2026-09-27T22:00:00Z', commitId: 'cccccccc3333', result: 'failed' },
        failing: ['Suite.Orders.CreatesOrder', 'Suite.Billing.Totals'],
        newFailures: ['Suite.Billing.Totals'],
        flaky: ['Suite.Orders.CreatesOrder'],
        failingCount: 2, flakyCount: 1, runs: 6,
      },
      {
        definitionId: 'def-ci', definitionName: 'CI', branch: 'dev',
        lastGreen: { notApplicable: true },
        noGreenSince: '2026-09-15',
        redStreak: 4,
        latest: { id: 'run-ci', startedAt: '2026-09-27T10:00:00Z', commitId: 'dddddddd4444', result: 'failed' },
        failing: ['Suite.Api.Health'], newFailures: [], flaky: [], failingCount: 1, flakyCount: 0, runs: 4,
      },
    ],
  };

  const RUN = {
    run: {
      id: 'run-3', definitionId: 'def-n', definitionName: 'Nightly', branch: 'master', commitId: 'cccccccc3333', result: 'failed',
      category: 'test', url: 'https://tfs.example.local:8443/tfs/DefaultCollection/Product/_build/results?buildId=903', testsTruncated: true,
      startedAt: '2026-09-27T22:00:00Z',
      failedTestDetail: [
        { name: 'Suite.Billing.Totals', message: 'Expected 10 but was 12' },
        { name: 'Suite.Orders.CreatesOrder', message: 'Timed out after 30 s' },
      ],
      failedTests: ['Suite.Billing.Totals', 'Suite.Orders.CreatesOrder'],
    },
    previous: { id: 'run-2', result: 'failed', startedAt: '2026-09-26T22:00:00Z', commitId: 'bbbbbbbb2222' },
    newFailures: ['Suite.Billing.Totals'],
    sameCommit: false,
    context: {
      context: true,
      reason: 'new_commits',
      commitRange: { commits: [{ commitId: 'cccccccc3333', message: 'Round totals per line', date: '2026-09-27T12:00:00Z' }], truncated: false },
      rangeUnavailable: false,
      prs: [{ id: 'm-1', number: '!801', tool: 'TFS', repo: 'server', title: 'Product 10.0.3 | ABC-801 | Billing | Round totals', mergedAt: '2026-09-27T12:05:00Z' }],
    },
  };

  async function patch(page) {
    const asked = [];

    await page.route(/\/api\/v1\/pull_requests\/build-health(\?|$)/, (route) => {
      asked.push(new URL(route.request().url()).searchParams.toString());

      return route.fulfill({ json: HEALTH });
    });
    await page.route(/\/api\/v1\/pull_requests\/build-health\/def-n\/master\/runs\/run-3$/, (route) => route.fulfill({ json: RUN }));
    await page.route(/\/api\/v1\/pull_requests\/build-health\/def-ci\/dev\/runs\/run-ci$/, (route) =>
      route.fulfill({
        json: {
          ...RUN,
          run: { ...RUN.run, id: 'run-ci', definitionName: 'CI', branch: 'dev', testsTruncated: false, failedTestDetail: [{ name: 'Suite.Api.Health', message: 'HTTP 500' }] },
          newFailures: [],
          sameCommit: true,
          context: { context: true, reason: 'same_commit', commitRange: null, prs: [] },
        },
      }),
    );

    return asked;
  }

  test('6.4 a Manager sees own PR breaks by category and reason, and the nightly regressions', async ({ page }) => {
    const asked = await patch(page);

    await signIn(page, DEMO.manager);
    await page.goto('/pull-requests');
    await page.getByRole('tab', { name: 'Build health' }).click();

    await expect(page).toHaveURL(/tab=build-health/);
    await expect(h1(page, 'Pull requests · Build health')).toBeVisible();
    // All is not offered here: Build health reads a sprint or a month
    await expect(page.locator('.pl-hdr').getByRole('button', { name: 'All' })).toHaveCount(0);
    await expect.poll(() => asked.length).toBeGreaterThan(0);
    expect(asked.at(-1)).toMatch(/from=\d{4}-\d{2}-\d{2}&to=\d{4}-\d{2}-\d{2}/);

    const breaks = page.getByRole('group', { name: 'Own PR breaks' });

    // passed PR builds first: the count and the pass rate of judged builds (3 passed + 6 counted breaks)
    await expect(breaks.locator('.pl-stat').nth(0)).toContainText('Passed PR builds');
    await expect(breaks.locator('.pl-stat').nth(0)).toContainText('3');
    await expect(breaks.locator('.pl-stat').nth(0)).toContainText('33% of 9 judged');
    // each count reads against every PR build that ran: 3 passed + 6 counted + 5 excluded
    await expect(breaks.locator('.pl-stat-value').nth(0)).toHaveText('3 / 14');
    await expect(breaks.locator('.pl-stat-value').nth(1)).toHaveText('6 / 14');
    await expect(breaks.locator('.pl-stat-value').nth(2)).toHaveText('5 / 14');
    await expect(breaks.locator('.pl-stat').nth(1)).toContainText('6');
    await expect(breaks.locator('.pl-stat').nth(1)).toContainText('2 Build/script · 4 Test');
    await expect(breaks.locator('.pl-stat').nth(2)).toContainText('5');
    await expect(breaks.locator('.pl-stat').nth(2)).toContainText('5 Infra/timeout');
    await expect(breaks.locator('.pl-stat').nth(3)).toContainText('Awaiting a decision');

    // excluded failures by reason: a pie with every reason in its legend; hovering a slice shows its reason and count
    const reasons = card(page, 'Excluded, by reason');

    await expect(reasons.getByRole('list', { name: 'Excluded failures by reason, as a list' }).locator('li')).toHaveText([
      'Infra/timeout5', 'Canceled0', 'No evidence0', 'Removed0',
    ]);
    await expect(reasons.locator('[data-test="pie-slice"]')).toHaveCount(1);
    // a slice's box centre can be the donut's hole: point at the ring's left edge, on the 9 o'clock side
    await reasons.locator('svg').scrollIntoViewIfNeeded();

    const ring = await reasons.locator('svg').boundingBox();

    // the ring's middle radius is 69 of the 200-unit box, so 31 units in from the left edge
    await page.mouse.move(ring.x + ring.width * 0.155, ring.y + ring.height / 2);
    await expect(reasons.locator('[data-test="pie-tip"]')).toContainText('Infra/timeout');
    await expect(reasons.locator('[data-test="pie-tip"]')).toContainText('5 · 100%');

    // counted breaks by person: most first; hovering shows the person and their count, a click filters Failed PR builds
    const byPerson = card(page, 'Counted breaks, by person');

    await expect(byPerson.getByRole('list', { name: 'Counted breaks by person, as a list' }).locator('li')).toHaveText(['Person A5', 'Person B1']);
    await expect(byPerson.locator('[data-test="pie-slice"]').first()).toHaveAttribute('aria-label', 'Person A: 5 (83%)');
    await byPerson.locator('svg').scrollIntoViewIfNeeded();

    const personRing = await byPerson.locator('svg').boundingBox();

    // Person A's slice runs from 12 o'clock to 10 o'clock, so 9 o'clock is theirs
    await page.mouse.move(personRing.x + personRing.width * 0.155, personRing.y + personRing.height / 2);
    await expect(byPerson.locator('[data-test="pie-tip"]')).toContainText('Person A');
    await expect(byPerson.locator('[data-test="pie-tip"]')).toContainText('5 · 83%');
    await expect(page.getByRole('list', { name: 'Most frequent failing tests' })).toHaveCount(0);

    const failed = page.getByRole('table', { name: 'Failed PR builds' });

    await expect(failed.locator('tbody tr')).toHaveCount(11);
    await expect(failed.locator('tbody tr').filter({ hasText: '!704' }).locator('td').last().locator('.pl-badge')).toHaveText('Disputed');
    // the dispute's reason, who raised it and when, under its badge
    await expect(failed.locator('tbody tr').filter({ hasText: '!704' }).locator('[data-test="dispute-reason"]'))
      .toHaveText('“The shared agent ran out of disk during the test run” · Person A, 20 Sep');
    await expect(failed.locator('[data-test="dispute-reason"]')).toHaveCount(1);
    await expect(failed.locator('tbody tr').filter({ hasText: '!707' })).toContainText('not counted');
    await expect(failed.locator('tbody tr').filter({ hasText: '!710' })).toContainText('Unlinked account');
    await expect(failed).not.toContainText('notApplicable');

    // People · Build health: most own breaks first, split by category, against the judged PR builds
    const people = page.getByRole('table', { name: 'People and their PR builds' });

    await expect(people.locator('tbody tr')).toHaveCount(4);
    await expect(people.locator('tbody tr').nth(0)).toContainText('Person A');
    await expect(people.locator('tbody tr').nth(0)).toContainText('2 build · 4 test');
    // four columns: the counts are one Build breakdown (a bar and its numbers); Open disputes as someone has one
    await expect(people.getByRole('columnheader')).toHaveText(['Person', 'Build breakdown', 'Pass %', 'Open disputes']);

    const counts = (i) => people.locator('tbody tr').nth(i).locator('[data-test="breakdown-counts"]');
    const rate = (i) => people.locator('tbody tr').nth(i).locator('[data-test="pass-rate"]');

    await expect(counts(0)).toHaveText('14 pass · 6 breaks · 4 excl. / 24');
    await expect(rate(0)).toHaveText('70%');
    await expect(counts(1)).toHaveText('4 pass · 1 break · 1 excl. / 6');
    await expect(rate(1)).toHaveText('80%');
    // none passed of 2 judged: 0 pass and 0%
    await expect(counts(2)).toHaveText('0 pass · 2 breaks · 0 excl. / 2');
    await expect(rate(2)).toHaveText('0%');
    // a server without `passed`: judged minus own breaks
    await expect(counts(3)).toHaveText('2 pass · 1 break · 0 excl. / 3');
    await expect(rate(3)).toHaveText('67%');
    await expect(people).not.toContainText('NaN');

    // the bar: a segment per non-zero count, sized by its share of the person's builds, named for screen readers
    const bar = people.locator('tbody tr').nth(0).locator('.bar');

    await expect(bar).toHaveAttribute('aria-label', '14 passed, 6 own breaks, 4 excluded of 24 PR builds');
    await expect(bar.locator('.seg')).toHaveCount(3);
    await expect(people.locator('tbody tr').nth(2).locator('.bar .seg')).toHaveCount(1);

    const widths = await bar.locator('.seg').evaluateAll((els) => els.map((e) => e.style.width));

    expect(widths.map((w) => Math.round(parseFloat(w)))).toEqual([58, 25, 17]);
    // a zero is plain text, never a coloured badge
    await expect(people.locator('tbody tr').nth(1).locator('td').last().locator('.pl-badge')).toHaveCount(0);
    await expect(people.locator('tbody tr').nth(1).locator('td').last()).toHaveText('0');
    await expect(people.locator('tbody tr').nth(0).locator('td').last().locator('.pl-badge')).toHaveText('1');

    // the PR builds table: Failed by default, then Passed and All, each with its count and title
    const chips = page.getByRole('tablist', { name: 'Show PR builds' });

    await expect(chips.getByRole('tab')).toHaveText(['Failed11', 'Passed3', 'All14']);
    await chips.getByRole('tab', { name: /Passed/ }).click();
    await expect(page.locator('[data-test="failed-pr-builds"]')).toContainText('Passed PR builds');

    const passedTable = page.getByRole('table', { name: 'Passed PR builds' });

    await expect(passedTable.locator('tbody tr')).toHaveCount(3);
    await expect(passedTable.locator('tbody tr').first().locator('td').last().locator('.pl-badge')).toHaveText('Passed');
    await expect(passedTable).not.toContainText('not counted');
    await chips.getByRole('tab', { name: /All/ }).click();
    await expect(page.getByRole('table', { name: 'Judged PR builds' }).locator('tbody tr')).toHaveCount(14);
    await chips.getByRole('tab', { name: /Failed/ }).click();

    // a person filters Failed PR builds to theirs, counted and excluded; the pill resets it
    await people.locator('tbody tr').nth(1).click();
    await expect(page.locator('[data-test="person-filter"]')).toContainText('Person: Person B');
    await expect(page.locator('[data-test="failed-pr-builds"]')).toBeInViewport();
    // Person B owns !706 (counted) and !711 (excluded), and passed !723
    await expect(failed.locator('tbody tr')).toHaveCount(2);
    await expect(failed.locator('tbody tr').filter({ hasText: '!711' })).toHaveCount(1);
    await expect(failed.locator('tbody tr').filter({ hasText: '!706' })).toHaveCount(1);
    await expect(chips.getByRole('tab')).toHaveText(['Failed2', 'Passed1', 'All3']);
    await chips.getByRole('tab', { name: /Passed/ }).click();
    await expect(page.getByRole('table', { name: 'Passed PR builds' }).locator('tbody tr')).toHaveCount(1);
    await expect(page.getByRole('table', { name: 'Passed PR builds' })).toContainText('!723');
    await chips.getByRole('tab', { name: /Failed/ }).click();
    await page.locator('[data-test="person-filter"]').click();
    await expect(page.locator('[data-test="person-filter"]')).toHaveCount(0);
    await expect(failed.locator('tbody tr')).toHaveCount(11);

    // a person's slice filters Failed PR builds the same way
    await byPerson.locator('[data-test="pie-slice"]').nth(1).focus();
    await page.keyboard.press('Enter');
    await expect(page.locator('[data-test="person-filter"]')).toContainText('Person: Person B');
    await expect(failed.locator('tbody tr')).toHaveCount(2);
    await page.locator('[data-test="person-filter"]').click();

    // the search narrows the PR builds and their tab counts by number, author or title
    const buildSearch = page.getByRole('searchbox', { name: 'Search PR builds' });

    await buildSearch.fill('!711');
    await expect(failed.locator('tbody tr')).toHaveCount(1);
    await expect(failed.locator('tbody tr')).toContainText('!711');
    await expect(chips.getByRole('tab').first()).toHaveText('Failed1');
    await buildSearch.fill('unlinked');
    await expect(failed.locator('tbody tr').filter({ hasText: '!710' })).toHaveCount(1);
    await buildSearch.fill('zzz');
    await expect(page.locator('[data-test="builds-empty"]')).toHaveText('No failed PR builds match “zzz”.');
    await buildSearch.fill('');
    await expect(failed.locator('tbody tr')).toHaveCount(11);

    // nightly regressions: no person anywhere; both definitions' latest runs are red
    const nightly = page.getByRole('table', { name: 'Nightly regressions' });

    await expect(page.locator('[data-test="nightly-summary"]')).toHaveText('0 green · 2 failing');

    const nightlyChips = page.getByRole('tablist', { name: 'Show definitions' });

    await expect(nightlyChips.getByRole('tab')).toHaveText(['All2', 'Failing2', 'Green0']);
    await nightlyChips.getByRole('tab', { name: /Green/ }).click();
    await expect(nightly).toHaveCount(0);
    await expect(page.getByText('No green definitions in this period.')).toBeVisible();
    await nightlyChips.getByRole('tab', { name: /All/ }).click();
    await expect(nightly.locator('tbody tr')).toHaveCount(2);
    await expect(nightly.locator('tbody tr').nth(0)).toContainText('Nightly');
    await expect(nightly.locator('tbody tr').nth(0)).toContainText('master');
    await expect(nightly.locator('tbody tr').nth(1)).toContainText('No green run since 15 Sep');
    await expect(nightly).not.toContainText('Person A');

    await nightly.locator('tbody tr').nth(0).click();

    const run = page.getByRole('dialog', { name: 'Nightly · master' });

    await expect(run.locator('li').filter({ hasText: 'Suite.Billing.Totals' }).locator('.pl-badge')).toHaveText('New failure');
    await expect(run.locator('li').filter({ hasText: 'Suite.Orders.CreatesOrder' }).locator('.pl-badge')).toHaveText('Flaky');
    await expect(run).toContainText('Expected 10 but was 12');
    await expect(run).toContainText('More failed tests not shown.');

    const context = run.locator('[data-test="run-context"]');

    await expect(context.getByRole('heading', { name: 'Context, not attribution' })).toBeVisible();
    await expect(context).toContainText('Round totals per line');
    await expect(context).toContainText('!801');
    await expect(context).not.toContainText('Person A');
    await expect(run.getByRole('link', { name: 'Open the build in TFS' })).toHaveAttribute('href', /buildId=903/);
    await run.getByRole('button', { name: 'Close' }).last().click();

    // the same commit as the previous run: no range, no PRs
    await nightly.locator('tbody tr').nth(1).click();

    const same = page.getByRole('dialog', { name: 'CI · dev' });

    await expect(same.locator('[data-test="run-context"]')).toContainText('Same commit as the previous run');
    await expect(same.locator('[data-test="run-context"]')).not.toContainText('Commit range');
    await same.getByRole('button', { name: 'Close' }).last().click();

    await expectNoHorizontalScroll(page);
  });

  test('People sort by Pass %, Passed, Breaks, Total builds and Excluded; PR builds show their repo and group by Jira ticket across repos', async ({ page }) => {
    await patch(page);
    await signIn(page, DEMO.manager);
    await page.goto('/pull-requests?tab=build-health');

    const people = page.getByRole('table', { name: 'People and their PR builds' });
    const names = () => people.locator('tbody tr td:first-child');
    const pills = page.getByRole('group', { name: 'Sort people by' });
    const pill = (name) => pills.getByRole('button', { name: new RegExp(`^${name.replace('%', '\\%')}`) });

    await expect(pills.getByRole('button')).toHaveText(['Pass %', 'Passed', 'Breaks', 'Total builds', 'Excluded']);
    // the server's order until a pill is picked; a pill sorts largest first, the same pill again smallest first
    await expect(names()).toHaveText(['PAPerson A', 'PBPerson B', 'PCPerson C', 'PDPerson D']);
    // Pass % by its value: 80%, 70%, 67%, 0%
    await pill('Pass %').click();
    await expect(pill('Pass %')).toHaveAttribute('aria-pressed', 'true');
    await expect(pill('Pass %')).toContainText('↓');
    await expect(names()).toHaveText(['PBPerson B', 'PAPerson A', 'PDPerson D', 'PCPerson C']);
    await pill('Pass %').click();
    await expect(pill('Pass %')).toContainText('↑');
    await expect(names()).toHaveText(['PCPerson C', 'PDPerson D', 'PAPerson A', 'PBPerson B']);
    await pill('Passed').click();
    await expect(pill('Pass %')).toHaveAttribute('aria-pressed', 'false');
    await expect(names()).toHaveText(['PAPerson A', 'PBPerson B', 'PDPerson D', 'PCPerson C']);
    // a tie (one break each) goes by name
    await pill('Breaks').click();
    await expect(names()).toHaveText(['PAPerson A', 'PCPerson C', 'PBPerson B', 'PDPerson D']);
    // total builds: judged and excluded, 24 · 6 · 3 · 2
    await pill('Total builds').click();
    await expect(names()).toHaveText(['PAPerson A', 'PBPerson B', 'PDPerson D', 'PCPerson C']);
    await pill('Excluded').click();
    await expect(names()).toHaveText(['PAPerson A', 'PBPerson B', 'PCPerson C', 'PDPerson D']);
    // a row still filters the PR builds to that person
    await people.locator('tbody tr').filter({ hasText: 'Person B' }).click();
    await expect(page.locator('[data-test="person-filter"]')).toContainText('Person: Person B');
    await page.locator('[data-test="person-filter"]').click();

    // By PR: every row names its repo and build definition, and its Jira key under the number
    const failed = page.getByRole('table', { name: 'Failed PR builds' });

    await expect(failed.getByRole('columnheader')).toHaveText(['PR', 'Repo', 'Title', 'Author', 'Category', 'Attribution']);

    const row706 = failed.locator('tbody tr').filter({ hasText: '!706' });

    await expect(row706.locator('[data-test="pr-repo"]')).toHaveText('ui');
    await expect(row706.locator('[data-test="pr-definition"]')).toHaveText('UI PR build');
    await expect(row706.locator('[data-test="pr-jira"]')).toHaveText('ABC-71');
    // ABC-71 failed in server (!701) and ui (!706): both rows say Multi-repo; a ticket failing in one repo does not
    await expect(row706.locator('[data-test="multi-repo"]')).toHaveAttribute('title', 'ABC-71 has failed PR builds in 2 repos: server, ui');
    await expect(failed.locator('[data-test="multi-repo"]')).toHaveCount(2);
    await expect(failed.locator('tbody tr').filter({ hasText: '!701' }).locator('[data-test="multi-repo"]')).toHaveCount(1);
    await expect(failed.locator('tbody tr').filter({ hasText: '!702' }).locator('[data-test="multi-repo"]')).toHaveCount(0);
    // the search finds a repo or a Jira key
    await page.getByRole('searchbox', { name: 'Search PR builds' }).fill('UI PR');
    await expect(failed.locator('tbody tr')).toHaveCount(1);
    await page.getByRole('searchbox', { name: 'Search PR builds' }).fill('');

    // By Jira ticket: one row per ticket, the multi-repo one first, with all its PR builds (the passed one too) side by side
    await page.getByRole('tablist', { name: 'Group PR builds' }).getByRole('tab', { name: 'By Jira ticket' }).click();

    const tickets = page.getByRole('table', { name: 'Failed PR builds by Jira ticket' });

    await expect(page.locator('[data-test="ticket-summary"]')).toContainText('10 Jira tickets · 1 failing in more than one repo');
    await expect(tickets.locator('tbody tr')).toHaveCount(10);

    const first = tickets.locator('tbody tr').first();

    await expect(first).toHaveClass(/is-flagged/);
    await expect(first.locator('td').first()).toContainText('ABC-71');
    await expect(first.locator('[data-test="multi-repo"]')).toHaveCount(1);
    await expect(first.locator('td').nth(1)).toHaveText('3 · 2 failing');
    await expect(first.locator('[data-test="ticket-build"]')).toHaveCount(3);
    await expect(first.locator('[data-test="ticket-build"]').nth(0)).toContainText('agent');
    await expect(first.locator('[data-test="ticket-build"]').nth(0)).toContainText('!721');
    await expect(first.locator('[data-test="ticket-build"]').nth(0)).toContainText('Passed');
    await expect(first.locator('[data-test="ticket-build"]').nth(1)).toContainText('server');
    await expect(first.locator('[data-test="ticket-build"]').nth(1)).toContainText('Own PR break');
    await expect(first.locator('[data-test="ticket-build"]').nth(2)).toContainText('ui');
    await expect(first.locator('[data-test="ticket-build"]').nth(2)).toContainText('Build/script');
    await expect(tickets.locator('tbody tr.is-flagged')).toHaveCount(1);

    // a PR build opens its PR
    await first.locator('[data-test="ticket-build"]').nth(2).click();
    await expect(page.getByRole('dialog')).toBeVisible();
    await page.keyboard.press('Escape');
    await expectNoHorizontalScroll(page);
  });

  test('People · Build health has no Open disputes column when nobody in the period has one', async ({ page }) => {
    await page.route(/\/api\/v1\/pull_requests\/build-health(\?|$)/, (route) =>
      route.fulfill({ json: { ...HEALTH, people: PEOPLE.map((p) => ({ ...p, openDisputes: 0 })) } }),
    );
    await signIn(page, DEMO.manager);
    await page.goto('/pull-requests?tab=build-health');

    const people = page.getByRole('table', { name: 'People and their PR builds' });

    await expect(people.getByRole('columnheader')).toHaveText(['Person', 'Build breakdown', 'Pass %']);
    await expect(people.locator('tbody tr')).toHaveCount(4);
  });

  test('the Person tab\'s Build / pipeline check opens Build health on that person\'s failed PR builds', async ({ page }) => {
    await patch(page);

    // the viewed person stands in for Person B of the fixtures, who owns !706 (counted) and !711 (excluded)
    let viewed = null;

    await page.route(/\/api\/v1\/pull_requests\/people\/[^/?]+(\?|$)/, async (route) => {
      const res = await route.fetch();
      const json = await res.json();

      viewed = { id: new URL(route.request().url()).pathname.split('/').pop(), name: json.person?.name };
      json.view = {
        ...json.view,
        checkShare: [
          { k: 'title', l: 'Title follows the standard', pct: 100, passed: 2, judged: 2 },
          { k: 'build', l: 'Build / pipeline passed', pct: 50, passed: 1, judged: 2 },
        ],
      };
      await route.fulfill({ response: res, json });
    });
    await page.route(/\/api\/v1\/pull_requests\/build-health(\?|$)/, (route) =>
      route.fulfill({ json: JSON.parse(JSON.stringify(HEALTH).replaceAll('"p-b"', JSON.stringify(viewed.id)).replaceAll('"Person B"', JSON.stringify(viewed.name))) }),
    );

    await signIn(page, DEMO.manager);
    await page.goto('/pull-requests?tab=person');

    const checks = card(page, /^Standard checks · /);

    // only the build check opens Build health; the others filter the PR list on this tab
    await expect(checks.locator('[data-test="check-build-link"]')).toHaveCount(1);
    await expect(checks.locator('[data-test="check-build-link"]')).toContainText('Build / pipeline passed');
    await expect(checks.locator('[data-test="check-filter-link"]')).toHaveText(['Title follows the standard: list the PRs that failed it']);

    await checks.locator('[data-test="check-build-link"]').click();

    await expect(page).toHaveURL(/tab=build-health/);
    await expect(page.locator('[data-test="person-filter"]')).toHaveText(`Person: ${viewed.name} ×`);
    await expect(page.locator('[data-test="failed-pr-builds"]')).toBeInViewport();

    const failed = page.getByRole('table', { name: 'Failed PR builds' });

    await expect(failed.locator('tbody tr')).toHaveCount(2);
    await expect(failed.locator('tbody tr').filter({ hasText: '!706' })).toHaveCount(1);
    await expect(failed.locator('tbody tr').filter({ hasText: '!711' })).toHaveCount(1);

    // the pill still clears it to everyone's
    await page.locator('[data-test="person-filter"]').click();
    await expect(failed.locator('tbody tr')).toHaveCount(11);
  });

  test('6.4 an Employee has the Person and Build health tabs, and a break opens the PR at its build', async ({ page }) => {
    await patch(page);
    await page.route(/\/api\/v1\/pull_requests\/prs\/bh-1$/, (route) =>
      route.fulfill({
        json: {
          id: 'bh-1', checks: [{ k: 'build', l: 'Build / pipeline passed', state: 'na', ok: null, why: 'Not run before merge', attribution: 'not_run' }],
          score: 1, titleOk: true, rubberStamp: false, reviewSignals: [], reviews: [], suggestedTitle: null,
          pr: { id: 'bh-1', number: '!701', tool: 'TFS', repo: 'server', title: 'Product 10.0.3 | ABC-71 | Orders | Change 1', status: 'Completed',
            openedAt: '2026-09-11', mergedAt: '2026-09-12', authorName: 'Person A', linesChanged: 120, filesChanged: 4, firstReviewHours: 2,
            workItemKey: 'ABC-71', buildState: 'pending', release: '10.0.3', targetBranch: 'master', url: null },
        },
      }),
    );

    await signIn(page, DEMO.employee);
    await page.goto('/pull-requests');

    await expect(page.locator('.pl-hdr').getByRole('tab')).toHaveText(['Person', 'Build health']);
    await page.getByRole('tab', { name: 'Build health' }).click();

    // their own view: the KPIs, the reasons, their PR builds and nightly; no team breakdowns
    await expect(page.getByRole('group', { name: 'Own PR breaks' }).locator('.pl-stat')).toHaveCount(4);
    await expect(card(page, 'Excluded, by reason')).toBeVisible();
    await expect(card(page, 'Counted breaks, by person')).toHaveCount(0);
    await expect(page.getByRole('table', { name: 'People and their PR builds' })).toHaveCount(0);
    await expect(page.getByText('Signals for 1:1s, not a ranking')).toHaveCount(0);
    await expect(page.getByRole('tablist', { name: 'Show PR builds' }).getByRole('tab')).toHaveText(['Failed11', 'Passed3', 'All14']);
    await expect(page.getByRole('table', { name: 'Nightly regressions' })).toBeVisible();

    await page.getByRole('table', { name: 'Failed PR builds' }).locator('tbody tr').filter({ hasText: '!701' }).click();

    const dialog = page.getByRole('dialog');

    await expect(dialog.locator('[data-test="pr-build"]')).toBeInViewport();
    await expectNoHorizontalScroll(page);
  });
});
