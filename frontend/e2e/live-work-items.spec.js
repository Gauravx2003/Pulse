import AxeBuilder from '@axe-core/playwright';
import { expect, test } from '@playwright/test';
import { sql } from './db.js';
import { DEMO, distinctIp, expectNoHorizontalScroll, signIn } from './helpers.js';

/**
 * Task 25.2 (change pulse-v2-live-connectors): Work items with a live Jira row beside the seed rows.
 * The row is written as the Jira connector's batch writes it (source 'jira', external id, synced_at,
 * html_url and the assignee's Jira username, linked to Priya in external_accounts). It is a Done issue
 * resolved in June 2026, outside any sprint, so the live sprint and the months the other suites read
 * are unchanged; the insert is idempotent across runs.
 *
 * Checks the source badge, the source filter, "Open in Jira" in the list and the drawer (new tab,
 * rel="noopener noreferrer"), axe WCAG 2.1 A/AA on the screen and the drawer, and that every request
 * that reaches Jira is a GET: no action of the screen writes to Jira.
 */
const JIRA = 'https://jira.e2e.test';
const KEY = 'JIRA-E2E-1';

const card = (page) => page.locator('section.pl-card').filter({ has: page.getByRole('heading', { level: 2, name: /^Issues · / }) });
const drawer = (page) => page.getByRole('dialog');

async function axe(page, include) {
  const result = await new AxeBuilder({ page }).include(include).withTags(['wcag2a', 'wcag2aa', 'wcag21a', 'wcag21aa']).analyze();

  return result.violations.map((v) => `${v.id}: ${v.help} (${v.nodes.map((n) => n.target.join(' ')).join(' | ')})`);
}

test.beforeAll(() => {
  sql(`INSERT INTO external_accounts (tool, tool_account_id, login, display_name, person_id)
       SELECT 'jira', 'priya.e2e', 'priya.e2e', 'Priya Shah', id FROM people WHERE source = 'seed' AND external_id = 'ps'
       ON CONFLICT (tool, tool_account_id) DO NOTHING`);

  sql(`INSERT INTO issues (key, summary, status, story_points, spent_hours, started_on, resolved_on, source, external_id,
                           synced_at, html_url, assignee_account_id)
       VALUES ('${KEY}', 'Live trap collector', 'Done', 2, 5, '2026-06-08', '2026-06-15', 'jira', '${KEY}', now(),
               '${JIRA}/browse/${KEY}', 'priya.e2e')
       ON CONFLICT (source, external_id) DO NOTHING`);
});

test.beforeEach(async ({ context }) => {
  await distinctIp(context);
});

test('a live Jira issue shows its source, filters by source and opens in Jira, with no write to Jira', async ({ page, context }) => {
  const toJira = [];

  context.on('request', (request) => {
    if (request.url().startsWith(JIRA)) {
      toJira.push(request.method());
    }
  });

  await context.route(`${JIRA}/**`, (route) => route.fulfill({ status: 200, contentType: 'text/html', body: '<title>Jira</title>' }));

  await signIn(page, DEMO.employee);
  await page.goto('/work-items');

  await page.getByRole('group', { name: 'Period type' }).getByRole('button', { name: 'Month' }).click();
  await page.getByRole('combobox', { name: 'Period' }).selectOption('m:2026-06');

  const list = card(page);
  const row = list.locator('tbody tr').filter({ hasText: KEY });

  await expect(row).toHaveCount(1);
  await expect(row.locator('.pl-badge').filter({ hasText: /^Jira$/ })).toBeVisible();

  const link = row.getByRole('link', { name: new RegExp(`^Open in Jira ${KEY}`) });

  await expect(link).toHaveAttribute('href', `${JIRA}/browse/${KEY}`);
  await expect(link).toHaveAttribute('target', '_blank');
  await expect(link).toHaveAttribute('rel', 'noopener noreferrer');

  // the source filter: Jira keeps the live row only, Seed leaves it out
  const source = list.getByRole('combobox', { name: 'Source' });

  await source.selectOption('jira');
  await expect(list.locator('tbody tr')).toHaveCount(1);
  await expect(list.locator('tbody tr')).toContainText(KEY);

  await source.selectOption('seed');
  await expect(list.locator('tbody tr').filter({ hasText: KEY })).toHaveCount(0);

  await source.selectOption('all');
  await expect(row).toHaveCount(1);

  expect(await axe(page, '#pl-content')).toEqual([]);
  await expectNoHorizontalScroll(page);

  // the drawer: source badge and Open in Jira
  await row.locator('td').nth(1).click();
  await expect(drawer(page)).toContainText('Live trap collector');
  await expect(drawer(page).locator('.pl-badge').filter({ hasText: /^Jira$/ })).toBeVisible();

  const open = drawer(page).getByRole('link', { name: /^Open in Jira/ });

  await expect(open).toHaveAttribute('href', `${JIRA}/browse/${KEY}`);
  await expect(open).toHaveAttribute('rel', 'noopener noreferrer');

  expect(await axe(page, '[role="dialog"]')).toEqual([]);

  const [tab] = await Promise.all([context.waitForEvent('page'), open.click()]);

  await tab.waitForLoadState();
  await expect(tab).toHaveURL(`${JIRA}/browse/${KEY}`);
  await tab.close();

  expect(toJira.length).toBeGreaterThan(0);
  expect(toJira.every((method) => method === 'GET'), `requests to Jira: ${toJira.join(', ')}`).toBe(true);
});

test('a seed-only list has no source filter and no badges, as before', async ({ page }) => {
  await signIn(page, DEMO.employee);
  await page.goto('/work-items');

  const list = page.locator('section.pl-card').filter({ has: page.getByRole('heading', { level: 2, name: 'Sprint 43', exact: true }) });

  await expect(list.locator('tbody tr').first()).toBeVisible();
  await expect(list.getByRole('combobox', { name: 'Source' })).toHaveCount(0);
  await expect(list.locator('tbody .pl-badge').filter({ hasText: /^(Seed|Jira)$/ })).toHaveCount(0);
  await expect(list.getByRole('link', { name: /^Open in Jira/ })).toHaveCount(0);
});

/**
 * Change phase-dwell-time-tracker, task 2.2: the Bottlenecked chip, the Review wait / QA wait badges with the working days
 * waited, and the drawer's Phase breakdown. The Open issues answer and three drawers are stubbed for Person A
 * (anonymised PROJ-* issues); the stub filters like the server. Every other request reaches the real backend, whose
 * live sprint list offers the same chip.
 */
test.describe('phase bottlenecks', () => {
  const day = (hours) => ({ hours, days: Math.round((hours / 8) * 10) / 10 });

  const wait = (flag, days) => ({ flag, days, threshold: 2, severity: days > 4 ? 'High' : 'Medium' });

  const PHASES = {
    // Dev 16 h, Review 12 h, QA 6 h of which 2 h queue, in QA now: spec work/work-items "Phase breakdown"
    'PROJ-21': {
      hasHistory: true,
      phases: { dev: day(16), review: day(12), qa: day(6), qaQueue: day(2), qaActive: day(4), blocked: day(0) },
      current: { phase: 'qa', since: '2026-09-28T04:30:00Z', ...day(4) },
      bottleneck: null,
    },
    'PROJ-22': {
      hasHistory: true,
      phases: { dev: day(8), review: day(20), qa: day(0), blocked: day(0) },
      current: { phase: 'review', since: '2026-09-23T04:30:00Z', ...day(20) },
      bottleneck: wait('Review wait', 2.5),
    },
    'PROJ-23': {
      hasHistory: true,
      phases: { dev: day(8), review: day(4), qa: day(36), blocked: day(4) },
      current: { phase: 'qa', since: '2026-09-22T04:30:00Z', ...day(36) },
      bottleneck: wait('QA wait', 4.5),
    },
    'PROJ-24': { hasHistory: false, phases: {}, current: null, bottleneck: null },
  };

  const row = (key, status, statusName, flags) => ({
    key, summary: `Live issue ${key}`, status, statusName, storyPoints: 3, remainingHours: 6, dueOn: null, idleDays: 1,
    sprintKey: null, source: 'jira', htmlUrl: null, flags, dormant: false, phase: PHASES[key],
  });

  const ISSUES = [
    row('PROJ-21', 'In Progress', 'In QA', []),
    row('PROJ-22', 'In Review', 'Code Review', [['warn', 'Review wait']]),
    row('PROJ-23', 'In Progress', 'In QA', [['warn', 'QA wait']]),
    row('PROJ-24', 'In Progress', 'In Progress', []),
  ];

  const FILTERS = {
    all: () => true,
    overdue: () => false,
    stale: () => false,
    bottlenecked: (i) => i.flags.some((f) => f[1] === 'Review wait' || f[1] === 'QA wait'),
    dormant: () => false,
  };

  const list = (page) => page.locator('section.pl-card').filter({ has: page.getByRole('heading', { level: 2, name: 'Open issues', exact: true }) });

  test.beforeEach(async ({ page }) => {
    await page.route(/\/api\/v1\/work\/people\/[^/]+\/work-items\?.*view=open/, async (route) => {
      const filter = new URL(route.request().url()).searchParams.get('filter') ?? 'all';

      await route.fulfill({
        json: {
          person: { id: 'stub', name: 'Person A', title: 'Software Engineer' },
          onboarding: false,
          view: 'open',
          live: false,
          activityDays: 30,
          staleAfter: 2,
          chips: Object.fromEntries(Object.entries(FILTERS).map(([k, f]) => [k, ISSUES.filter(f).length])),
          sources: { all: 4, seed: 0, jira: 4 },
          items: ISSUES.filter(FILTERS[filter]),
          filter,
          source: 'all',
          sort: '-signals',
        },
      });
    });

    await page.route(/\/api\/v1\/work\/issues\/PROJ-\d+$/, async (route) => {
      const key = new URL(route.request().url()).pathname.split('/').pop();
      const issue = ISSUES.find((i) => i.key === key);

      await route.fulfill({
        json: {
          issue: { ...issue, id: key, issueType: 'Story', assigneeId: 'stub' },
          assignee: { id: 'stub', name: 'Person A' },
          flags: issue.flags,
          noEstimate: false,
          checks: { idleDays: 1, staleAfter: 2 },
          remainingHours: 6,
          loggedHours: null,
          plannedHours: null,
          lastActivity: '2026-09-25T17:00',
          phases: PHASES[key],
          nudge: null,
          slippage: null,
          violations: [],
          timeline: [],
        },
      });
    });
  });

  test('the Bottlenecked chip counts and lists the waits, with the days waited on each badge', async ({ page }) => {
    await signIn(page, DEMO.employee);
    await page.goto('/work-items?view=open');

    const open = list(page);

    await expect(open.getByRole('tab', { name: /^All/ })).toContainText('4');
    await expect(open.getByRole('tab', { name: /^Bottlenecked/ })).toContainText('2');

    await open.getByRole('tab', { name: /^Bottlenecked/ }).click();

    await expect(open.locator('tbody tr')).toHaveCount(2);
    await expect(open.locator('tbody tr').filter({ hasText: 'PROJ-22' }).locator('.pl-badge').filter({ hasText: 'Review wait · 2.5 d' })).toBeVisible();
    await expect(open.locator('tbody tr').filter({ hasText: 'PROJ-23' }).locator('.pl-badge').filter({ hasText: 'QA wait · 4.5 d' })).toBeVisible();
    await expect(open.locator('tbody tr').filter({ hasText: 'Stale' })).toHaveCount(0);

    // the drawer repeats the badge with its days
    await open.locator('tbody tr').filter({ hasText: 'PROJ-22' }).locator('td').nth(1).click();
    await expect(drawer(page).locator('.pl-badge').filter({ hasText: 'Review wait · 2.5 d' })).toBeVisible();

    expect(await axe(page, '#pl-content')).toEqual([]);
    await expectNoHorizontalScroll(page);
  });

  test('the drawer shows the phase bar in proportion, the QA split, and no bar without history', async ({ page }) => {
    await signIn(page, DEMO.employee);
    await page.goto('/work-items?view=open');

    await list(page).locator('tbody tr').filter({ hasText: 'PROJ-21' }).locator('td').nth(1).click();

    const section = drawer(page).locator('section').filter({ has: page.getByRole('heading', { name: 'Phase breakdown' }) });

    await expect(section).toBeVisible();

    // right above the activity timeline
    const headings = await drawer(page).locator('h3').allTextContents();

    expect(headings.indexOf('Phase breakdown')).toBe(headings.indexOf('Activity (Jira + GitHub)') - 1);

    const bar = section.getByRole('img');

    await expect(bar).toHaveAttribute('aria-label', /Dev 16 h, 2\.0 working days; Review 12 h, 1\.5 working days; QA queue 2 h, 0\.3 working days; Active QA 4 h, 0\.5 working days \(now\)/);

    // QA shows as queue and active QA, never undivided; no Blocked time, no Blocked segment
    await expect(bar.locator('[data-phase]')).toHaveCount(4);
    await expect(bar.locator('[data-phase="qa"], [data-phase="blocked"]')).toHaveCount(0);

    const width = async (phase) => (await bar.locator(`[data-phase="${phase}"]`).boundingBox()).width;

    expect((await width('dev')) / (await width('review'))).toBeCloseTo(16 / 12, 1);
    expect((await width('review')) / (await width('qaActive'))).toBeCloseTo(12 / 4, 0);

    for (const text of ['Dev 16 h · 2.0 d', 'Review 12 h · 1.5 d', 'QA queue 2 h · 0.3 d', 'Active QA 4 h · 0.5 d']) {
      await expect(section.locator('.phase-legend')).toContainText(text);
    }

    await expect(section.locator('.phase-legend li[data-phase="qaActive"] .pl-badge')).toHaveText('now');

    expect(await axe(page, '[role="dialog"]')).toEqual([]);

    // an issue without status history
    await page.keyboard.press('Escape');
    await list(page).locator('tbody tr').filter({ hasText: 'PROJ-24' }).locator('td').nth(1).click();

    const none = drawer(page).locator('section').filter({ has: page.getByRole('heading', { name: 'Phase breakdown' }) });

    await expect(none).toContainText('No status history');
    await expect(none.getByRole('img')).toHaveCount(0);
  });

  test('the live sprint list offers the Bottlenecked chip', async ({ page }) => {
    await signIn(page, DEMO.employee);
    await page.goto('/work-items');

    const live = page.locator('section.pl-card').filter({ has: page.getByRole('heading', { level: 2, name: 'Sprint 43', exact: true }) });

    await expect(live.getByRole('tab', { name: /^Bottlenecked/ })).toContainText('0');
  });
});

test('the Issues card sorts by column and filters by issue type', async ({ page }) => {
  await page.route(/\/api\/v1\/work\/people\/[^/]+\/work-items(\?|$)/, async (route) => {
    const res = await route.fetch();
    const json = await res.json();

    if (!json.live && json.view !== 'open') {
      const base = { summary: 'An issue', status: 'Done', sprintKey: null, sprintName: null, releaseKey: null, source: 'seed', estimateHours: 4, spentHours: 3 };

      json.items = [
        { ...base, key: 'ABC-99', issueType: 'Story', resolvedOn: '2026-06-20', estimateHours: 8 },
        { ...base, key: 'ABC-100', issueType: 'Bug', resolvedOn: '2026-06-05', estimateHours: 2 },
        { ...base, key: 'ABC-7', issueType: 'Story', resolvedOn: '2026-06-12', estimateHours: 5 },
      ];
    }

    await route.fulfill({ response: res, json });
  });

  await signIn(page, DEMO.employee);
  await page.goto('/work-items');
  await page.getByRole('group', { name: 'Period type' }).getByRole('button', { name: 'Month' }).click();
  await page.getByRole('combobox', { name: 'Period' }).selectOption('m:2026-06');

  const issues = card(page);
  const table = issues.getByRole('table', { name: 'Issues of the period' });
  const keys = table.locator('tbody tr td:first-child .pl-key');

  await expect(keys).toHaveText(['ABC-99', 'ABC-100', 'ABC-7']);
  // no sort dropdown: the headers sort
  await expect(issues.getByRole('combobox', { name: 'Sort by' })).toHaveCount(0);

  // the key by project, then number
  await table.getByRole('button', { name: 'Key' }).click();
  await expect(keys).toHaveText(['ABC-7', 'ABC-99', 'ABC-100']);
  // Resolved: newest first, then oldest first
  await table.getByRole('button', { name: 'Resolved' }).click();
  await expect(keys).toHaveText(['ABC-99', 'ABC-7', 'ABC-100']);
  await table.getByRole('button', { name: 'Resolved' }).click();
  await expect(keys).toHaveText(['ABC-100', 'ABC-7', 'ABC-99']);
  // the estimate by its hours, most first
  await table.getByRole('button', { name: /^Estimate/ }).click();
  await expect(keys).toHaveText(['ABC-99', 'ABC-7', 'ABC-100']);

  // the type filter: most issues first, with counts
  const type = issues.getByRole('combobox', { name: 'Issue type' });

  await expect(type.locator('option')).toHaveText(['All types', 'Story (2)', 'Bug (1)']);
  await type.selectOption('Bug');
  await expect(keys).toHaveText(['ABC-100']);
  await type.selectOption('Story');
  await expect(keys).toHaveText(['ABC-99', 'ABC-7']);
  await type.selectOption('');
  await expect(keys).toHaveCount(3);
});

test('the live sprint\'s list sorts by column, with no sort dropdown', async ({ page }) => {
  await page.route(/\/api\/v1\/work\/people\/[^/]+\/work-items(\?|$)/, async (route) => {
    const res = await route.fetch();
    const json = await res.json();

    if (json.live && json.view !== 'open') {
      const base = { summary: 'An issue', status: 'In Progress', sprintKey: null, source: 'seed', remainingHours: 4, flags: [] };

      json.items = [
        { ...base, key: 'ABC-99', dueOn: '2026-10-02', idleDays: 1, remainingHours: 2, flags: [['danger', 'Stale']] },
        { ...base, key: 'ABC-100', dueOn: null, idleDays: 5, remainingHours: 9, flags: [['danger', 'Stale'], ['danger', 'Overdue']] },
        { ...base, key: 'ABC-7', dueOn: '2026-09-29', idleDays: 0, remainingHours: 6 },
      ];
    }

    await route.fulfill({ response: res, json });
  });

  await signIn(page, DEMO.employee);
  await page.goto('/work-items');

  const table = page.getByRole('table', { name: 'Work items of the sprint' });
  const keys = table.locator('tbody tr td:first-child .pl-key');

  await expect(keys).toHaveText(['ABC-99', 'ABC-100', 'ABC-7']);
  await expect(page.getByRole('combobox', { name: 'Sort by' })).toHaveCount(0);

  await table.getByRole('button', { name: 'Key' }).click();
  await expect(keys).toHaveText(['ABC-7', 'ABC-99', 'ABC-100']);
  // Due: soonest first, no date last
  await table.getByRole('button', { name: 'Due' }).click();
  await expect(keys).toHaveText(['ABC-7', 'ABC-99', 'ABC-100']);
  // Last activity: longest idle first
  await table.getByRole('button', { name: 'Last activity' }).click();
  await expect(keys).toHaveText(['ABC-100', 'ABC-99', 'ABC-7']);
  // Signals: most first
  await table.getByRole('button', { name: 'Signals' }).click();
  await expect(keys).toHaveText(['ABC-100', 'ABC-99', 'ABC-7']);
  await table.getByRole('button', { name: 'Remaining' }).click();
  await expect(keys).toHaveText(['ABC-100', 'ABC-7', 'ABC-99']);
});
