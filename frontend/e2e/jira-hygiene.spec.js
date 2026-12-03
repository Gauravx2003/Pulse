import { expect, test } from '@playwright/test';
import { sql } from './db.js';
import { DEMO, distinctIp, expectNoHorizontalScroll, signIn } from './helpers.js';

/**
 * Change jira-hygiene-and-slippage, group 6: the Jira violations card (6.1), the issue drawer's slippage (6.2) and
 * the in-place review actions of the Action center (6.3). The hygiene answers are stubbed for a person with Jira data
 * (PROJ-* keys, Person A); the review endpoint is stubbed and records each body sent. Every other request reaches the
 * real backend.
 */
const card = (page, name) => page.locator('section.pl-card').filter({ has: page.getByRole('heading', { level: 2, name, exact: true }) });
const toast = (page, text) => page.getByRole('status').filter({ hasText: text });

function push(id, key, state, extra = {}) {
  return {
    id,
    rule: 'end_push',
    label: 'End date pushed',
    issueKey: key,
    issueSummary: `Summary of ${key}`,
    occurredAt: '2026-09-23T06:30:00Z',
    day: '2026-09-23',
    detail: { from: '2026-09-21T23:00+05:30', to: '2026-09-28T23:00+05:30', days: 7, late: true, silent: true, pushNo: 1 },
    reviewStatus: state === 'ignored' ? 'open' : state,
    version: 1,
    state,
    ...extra,
  };
}

const ITEMS = [
  push('v1', 'PROJ-101', 'open'),
  {
    id: 'v2', rule: 'start_missing', label: 'Missing Start Time', issueKey: 'PROJ-109', day: '2026-09-22',
    occurredAt: '2026-09-22T05:30:00Z', detail: { from: 'To Do', to: 'In Progress' }, reviewStatus: 'open', version: 1, state: 'open',
  },
  push('v3', 'PROJ-103', 'ignored', {
    ignoredReason: 'typo',
    detail: { from: '2026-01-13T23:00+05:30', to: '2027-01-13T23:00+05:30', days: 365, late: true, silent: true, pushNo: 1 },
  }),
  push('v4', 'PROJ-121', 'legit', { reviewer: 'Rahul Nair', reviewedAt: '2026-09-24T10:00:00Z', reviewNote: 'Scope added by product', version: 2 }),
];

function section(canReview, items = ITEMS) {
  const counts = {};

  for (const r of ['end_push', 'start_missing', 'end_missing', 'todo_done', 'reopened', 'qa_send_back', 'blocked_no_comment', 'wip_excess']) {
    counts[r] = { open: 0, flagged: 0, legit: 0, ignored: 0 };
  }

  items.forEach((i) => {
    counts[i.rule][i.state] += 1;
  });

  return {
    hasJira: true,
    person: 'stub',
    canReview,
    window: { days: 30, from: '2026-08-30', to: '2026-09-28' },
    counts,
    unexcused: items.filter((i) => i.state === 'open' || i.state === 'flagged').length,
    slippage: { issues: 2, pushes: 3, late: 1, silent: 1 },
    items: items.map((i) => ({ ...i, canReview })),
  };
}

/** Stubs the section (read-only or reviewable) and records every review body. */
async function stubSection(page, canReview) {
  const reviews = [];
  let items = ITEMS.map((i) => ({ ...i }));

  await page.route(/\/api\/v1\/work\/people\/[^/]+\/jira-violations/, (route) => route.fulfill({ json: section(canReview, items) }));

  await page.route(/\/api\/v1\/work\/jira-violations\/[^/]+\/review$/, async (route) => {
    const id = route.request().url().split('/').at(-2);
    const body = route.request().postDataJSON();

    reviews.push({ id, ...body });

    items = items.map((i) => (i.id === id ? { ...i, state: body.decision, reviewStatus: body.decision, reviewer: 'Rahul Nair', reviewNote: body.note, version: i.version + 1 } : i));

    const nudge = body.nudge ? { sent: true, channel: 'slack', key: 'PROJ-101' } : null;

    await route.fulfill({ json: { violation: items.find((i) => i.id === id), nudge } });
  });

  return reviews;
}

test.beforeEach(async ({ context }) => {
  await distinctIp(context);
});

// ------------------------------------------------------------------ 6.1 Jira violations card

test('a manager marks a push legit with a note and keeps a violation flagged with a nudge (6.1)', async ({ page }) => {
  const reviews = await stubSection(page, true);

  await signIn(page, DEMO.manager);
  await page.goto('/overview');

  const jira = card(page, 'Jira violations');

  await expect(jira).toBeVisible();
  await expect(jira).toContainText('2 unexcused');

  // rule chips on the left, the state filter on the right, with their counts
  await expect(jira.getByRole('button', { name: /^All rules/ })).toContainText('4');
  await expect(jira.getByRole('button', { name: /^End date pushed/ })).toContainText('3');

  const states = jira.getByRole('tablist', { name: 'Filter by state' });

  await expect(states.getByRole('tab', { name: /^Unexcused/ })).toHaveAttribute('aria-selected', 'true');
  await expect(states.getByRole('tab', { name: /^Unexcused/ })).toContainText('2');
  await expect(states.getByRole('tab', { name: /^Ignored/ })).toContainText('1');

  const rows = jira.getByRole('list', { name: 'Jira violations' }).locator(':scope > li');

  // actionable by default: the open ones, no ignored or legit row
  await expect(rows).toHaveCount(2);
  await expect(rows.filter({ hasText: 'PROJ-103' })).toHaveCount(0);

  // one line a row: rule, key and date | summary | state and the actions on the right
  for (const box of await rows.evaluateAll((els) => els.map((el) => el.getBoundingClientRect().height))) {
    expect(box).toBeLessThan(56);
  }

  await expect(rows.filter({ hasText: 'PROJ-101' }).getByRole('button', { name: /Mark legit · End date pushed PROJ-101/ })).toHaveText('✓ Legit');
  await expect(rows.filter({ hasText: 'PROJ-101' }).getByRole('button', { name: /Keep flagged/ })).toHaveText('⚑ Flag');

  await states.getByRole('tab', { name: /^All/ }).click();
  await expect(rows).toHaveCount(4);
  await expect(rows.filter({ hasText: 'PROJ-101' })).toContainText('21 Sep → 28 Sep · push 1 · late, silent');
  await expect(rows.filter({ hasText: 'PROJ-103' })).toContainText('Ignored · typo correction');
  await expect(rows.filter({ hasText: 'PROJ-121' })).toContainText('Legit by Rahul Nair');
  await expect(rows.filter({ hasText: 'PROJ-103' }).getByRole('button', { name: 'Mark legit' })).toHaveCount(0);

  await jira.getByRole('button', { name: /^Missing Start Time/ }).click();
  await expect(rows).toHaveCount(1);
  await jira.getByRole('button', { name: /^All rules/ }).click();

  // Mark legit with a note
  await rows.filter({ hasText: 'PROJ-101' }).getByRole('button', { name: 'Mark legit' }).click();

  const dialog = page.getByRole('dialog', { name: 'Mark legit' });

  await dialog.getByLabel('Note (optional)').fill('Scope added by product');
  await dialog.getByRole('button', { name: 'Mark legit' }).click();

  await expect(toast(page, 'Marked legit')).toBeVisible();
  await expect(dialog).toHaveCount(0);
  await expect(rows.filter({ hasText: 'PROJ-101' })).toContainText('Legit');
  expect(reviews[0]).toMatchObject({ id: 'v1', decision: 'legit', note: 'Scope added by product', version: 1 });

  // Keep flagged with a nudge
  await rows.filter({ hasText: 'PROJ-109' }).getByRole('button', { name: 'Keep flagged' }).click();

  const flag = page.getByRole('dialog', { name: 'Keep flagged' });

  await flag.getByRole('checkbox').check();
  await flag.getByRole('button', { name: 'Keep flagged and nudge' }).click();

  await expect(toast(page, 'nudge sent')).toBeVisible();
  expect(reviews[1]).toMatchObject({ id: 'v2', decision: 'flagged', nudge: true, version: 1 });
  await expect(rows.filter({ hasText: 'PROJ-109' })).toContainText('Flagged');

  await expectNoHorizontalScroll(page);
});

test('an employee sees their own Jira violations without review buttons (6.1)', async ({ page }) => {
  await stubSection(page, false);

  await signIn(page, DEMO.employee);
  await page.goto('/overview');

  const jira = card(page, 'Jira violations');

  const rows = jira.getByRole('list', { name: 'Jira violations' }).locator(':scope > li');

  await expect(rows).toHaveCount(2);
  await jira.getByRole('tablist', { name: 'Filter by state' }).getByRole('tab', { name: /^All/ }).click();
  await expect(rows).toHaveCount(4);
  await expect(jira.getByRole('button', { name: 'Mark legit' })).toHaveCount(0);
  await expect(jira.getByRole('button', { name: 'Keep flagged' })).toHaveCount(0);
});

test('a WIP row shows its date range and issue keys, and a key opens its drawer', async ({ page }) => {
  const wip = {
    id: 'w1', rule: 'wip_excess', label: 'WIP over the limit', day: '2026-09-14', occurredAt: '2026-09-13T18:30:00Z',
    detail: { firstDay: '2026-09-14', lastDay: '2026-09-25', peak: 3, keys: ['PLAT-2217', 'PLAT-2247', 'PLAT-2271', 'PROJ-114', 'PROJ-115'] },
    reviewStatus: 'open', version: 1, state: 'open',
  };

  await page.route(/\/api\/v1\/work\/people\/[^/]+\/jira-violations/, (route) => route.fulfill({ json: section(false, [wip]) }));

  await signIn(page, DEMO.employee);
  await page.goto('/overview');

  const row = card(page, 'Jira violations').getByRole('list', { name: 'Jira violations' }).locator(':scope > li');

  await expect(row).toHaveCount(1);
  await expect(row).toContainText('14 Sep – 25 Sep');
  await expect(row).toContainText('peak 3 in progress · PLAT-2217, PLAT-2247, PLAT-2271 +2 more');
  await expect(row).not.toContainText('PROJ-114');

  await row.getByRole('button', { name: 'Open PLAT-2217' }).click();
  await expect(page.getByRole('dialog')).toContainText('SNMP trap parser');
});

test('the Jira violations card is hidden for a person with no Jira data (6.1)', async ({ page }) => {
  await page.route(/\/api\/v1\/work\/people\/[^/]+\/jira-violations/, (route) =>
    route.fulfill({ json: { hasJira: false, person: 'stub', canReview: false, unexcused: 0, counts: {}, items: [] } }),
  );

  await signIn(page, DEMO.employee);
  await page.goto('/overview');

  await expect(card(page, 'Utilization by sprint')).toBeVisible();
  await expect(card(page, 'Jira violations')).toHaveCount(0);
});

// ------------------------------------------------------------------ 6.2 issue drawer

test('the drawer of the pushed-twice issue shows original, current, 2 pushes and 14 days (6.2)', async ({ page }) => {
  await page.route(/\/api\/v1\/work\/issues\/PROJ-120$/, (route) =>
    route.fulfill({
      json: {
        issue: { id: 'i120', key: 'PROJ-120', summary: 'Pushed twice', issueType: 'Story', status: 'In Progress', storyPoints: 3, source: 'jira' },
        assignee: { id: 'p1', name: 'Person B' },
        flags: [],
        checks: { idleDays: 0, staleAfter: 2, stale: false, longerThanEstimate: false },
        remainingHours: 4,
        loggedHours: 2,
        nudge: { enabled: true, channel: 'slack', nudgeable: false, count: 0 },
        slippage: {
          originalDevEnd: '2026-03-10T17:30:00Z', currentDevEnd: '2026-03-24T17:30:00Z', pushCount: 2, daysPushed: 14,
          latePushCount: 0, silentPushCount: 0, ignoredPushCount: 0,
          pushes: [
            { externalId: 'PROJ-120|h1', from: '2026-03-10T23:00+05:30', to: '2026-03-17T23:00+05:30', days: 7, late: false, silent: false, pushNo: 1, comment: 'Waiting on the API' },
            { externalId: 'PROJ-120|h2', from: '2026-03-17T23:00+05:30', to: '2026-03-24T23:00+05:30', days: 7, late: false, silent: false, pushNo: 2, comment: 'Review comments' },
          ],
        },
        violations: [],
        timeline: [
          { id: 'e2', externalId: 'PROJ-120|h2', occurredAt: '2026-03-16T06:00:00Z', kind: 'field_change', actorName: 'Person B', summary: 'End Time (Dev) changed', counted: true },
          { id: 'e1', externalId: 'PROJ-120|h1', occurredAt: '2026-03-09T06:00:00Z', kind: 'field_change', actorName: 'Person B', summary: 'End Time (Dev) changed', counted: true },
        ],
      },
    }),
  );

  await signIn(page, DEMO.manager);
  await page.goto('/work-items?id=PROJ-120');

  const drawer = page.getByRole('dialog').filter({ hasText: 'Pushed twice' });
  const slip = drawer.locator('section').filter({ has: page.getByRole('heading', { name: 'End Time (Dev) slippage' }) });

  await expect(slip).toContainText('Original');
  await expect(slip).toContainText('10 Mar');
  await expect(slip).toContainText('24 Mar');
  await expect(slip.locator('.pl-stat').nth(2)).toContainText('2');
  await expect(slip.locator('.pl-stat').nth(3)).toContainText('14 d');
  await expect(slip).toContainText('0 late · 0 silent · 0 ignored');

  const timeline = drawer.locator('.timeline > li');

  await expect(timeline.filter({ hasText: 'Push 1' })).toContainText('10 Mar → 17 Mar');
  await expect(timeline.filter({ hasText: 'Push 2' })).toContainText('Reason: “Review comments”');

  await expectNoHorizontalScroll(page);
});

test('a drawer with no pushes hides the late/silent/ignored line; signal badges explain themselves', async ({ page }) => {
  await page.route(/\/api\/v1\/work\/issues\/PROJ-121$/, (route) =>
    route.fulfill({
      json: {
        issue: { id: 'i121', key: 'PROJ-121', summary: 'Never pushed', issueType: 'Story', status: 'In Progress', storyPoints: 2, source: 'jira' },
        assignee: { id: 'p1', name: 'Person B' },
        flags: [['danger', 'Overdue'], ['accent', 'Stale']],
        checks: { idleDays: 4, staleAfter: 2, stale: true, workingDaysInProgress: 6, longerThanEstimate: true },
        remainingHours: 4,
        loggedHours: 2,
        nudge: { enabled: true, channel: 'slack', nudgeable: false, count: 0 },
        slippage: {
          originalDevEnd: '2026-03-10T17:30:00Z', currentDevEnd: '2026-03-10T17:30:00Z', pushCount: 0, daysPushed: 0,
          latePushCount: 0, silentPushCount: 0, ignoredPushCount: 0, pushes: [],
        },
        violations: [],
        timeline: [],
      },
    }),
  );

  await signIn(page, DEMO.manager);
  await page.goto('/work-items?id=PROJ-121');

  const drawer = page.getByRole('dialog').filter({ hasText: 'Never pushed' });
  const slip = drawer.locator('section').filter({ has: page.getByRole('heading', { name: 'End Time (Dev) slippage' }) });

  await expect(slip.locator('.pl-stat').nth(2)).toContainText('0');
  await expect(slip).not.toContainText('late ·');

  const badge = (text) => drawer.locator('.pl-badge').filter({ hasText: new RegExp(`^${text}$`) });

  await expect(badge('Stale')).toHaveAttribute('title', 'No assignee activity for 4 working days, more than the 2 allowed.');
  await expect(badge('Overdue')).toHaveAttribute('title', /End Time \(Dev\)/);
  await expect(badge('Longer than estimated')).toHaveAttribute('title', /6 working days, more than twice its estimate/);
  await expect(drawer).not.toContainText('Date & time verification');
});

// ------------------------------------------------------------------ 6.3 Action center

test('a push item is reviewed in place in Do today; other items keep one button (6.3)', async ({ page }) => {
  const reviews = await stubSection(page, true);

  const item = {
    key: 'work.jira-push:v1',
    priority: 'High',
    source: 'Jira hygiene',
    personId: 'p1',
    personName: 'Person A',
    text: 'PROJ-101 · End Time (Dev) 21 Sep → 28 Sep · push 1 · late, silent',
    button: 'Open',
    target: { module: 'work-items', personId: 'p1', id: 'PROJ-101' },
    actions: [
      { id: 'legit', label: 'Mark legit', review: 'v1', version: 1 },
      { id: 'flagged', label: 'Keep flagged / Nudge', review: 'v1', version: 1 },
    ],
  };

  await page.route(/\/api\/v1\/action_center\/overview$/, async (route) => {
    const res = await route.fetch();
    const body = await res.json();

    body.sections.items.items = [item, ...(body.sections.items.items ?? [])];

    await route.fulfill({ response: res, json: body });
  });

  await signIn(page, DEMO.manager);
  await page.goto('/actions');

  const todo = card(page, 'Do today');
  const pushItem = todo.locator('.todo-item').filter({ hasText: 'PROJ-101' });

  await expect(pushItem.getByRole('button')).toHaveCount(3);

  // every other item still has its one button
  const others = todo.locator('.todo-item').filter({ hasNotText: 'PROJ-101' });
  const count = await others.count();

  expect(count).toBeGreaterThan(0);

  for (let n = 0; n < count; n++) {
    await expect(others.nth(n).getByRole('button')).toHaveCount(1);
  }

  await pushItem.getByRole('button', { name: /^Mark legit/ }).click();
  await page.getByRole('dialog', { name: 'Mark legit' }).getByRole('button', { name: 'Mark legit' }).click();

  await expect(toast(page, 'Marked legit')).toBeVisible();
  await expect(pushItem).toHaveCount(0);
  expect(reviews[0]).toMatchObject({ id: 'v1', decision: 'legit', version: 1 });

  await expectNoHorizontalScroll(page);
});

test('Open on a push item shows the issue drawer on the Action center; a review there drops the item', async ({ page }) => {
  const reviews = await stubSection(page, true);

  const item = {
    key: 'work.jira-push:v1',
    priority: 'High',
    source: 'Jira hygiene',
    personId: 'p1',
    personName: 'Person A',
    text: 'PROJ-101 · End Time (Dev) 21 Sep → 28 Sep · push 1 · late, silent',
    button: 'Open',
    target: { module: 'work-items', personId: 'p1', id: 'PROJ-101' },
    actions: [
      { id: 'legit', label: 'Mark legit', review: 'v1', version: 1 },
      { id: 'flagged', label: 'Keep flagged / Nudge', review: 'v1', version: 1 },
    ],
  };

  await page.route(/\/api\/v1\/action_center\/overview$/, async (route) => {
    const res = await route.fetch();
    const body = await res.json();

    body.sections.items.items = [item, ...(body.sections.items.items ?? [])];

    await route.fulfill({ response: res, json: body });
  });

  await page.route(/\/api\/v1\/work\/issues\/PROJ-101$/, (route) =>
    route.fulfill({
      json: {
        issue: { id: 'i101', key: 'PROJ-101', summary: 'Late silent push', issueType: 'Story', status: 'In Review', storyPoints: 3, source: 'jira' },
        assignee: { id: 'p1', name: 'Person A' },
        flags: [],
        checks: { idleDays: 0, staleAfter: 2, stale: false, longerThanEstimate: false },
        nudge: { enabled: true, channel: 'slack', nudgeable: false, count: 0 },
        slippage: {
          originalDevEnd: '2026-09-21T17:30:00Z', currentDevEnd: '2026-09-28T17:30:00Z', pushCount: 1, daysPushed: 7,
          latePushCount: 1, silentPushCount: 1, ignoredPushCount: 0, pushes: [],
        },
        violations: [{ ...push('v1', 'PROJ-101', 'open'), canReview: true }],
        timeline: [],
      },
    }),
  );

  await signIn(page, DEMO.manager);
  await page.goto('/actions');

  const pushItem = card(page, 'Do today').locator('.todo-item').filter({ hasText: 'PROJ-101' });

  await pushItem.getByRole('button', { name: /^Open/ }).click();

  const drawer = page.getByRole('dialog').filter({ hasText: 'Late silent push' });

  await expect(drawer).toBeVisible();
  await expect(page).toHaveURL(/\/actions$/);
  await expect(drawer).toContainText('End Time (Dev) slippage');

  await drawer.getByRole('button', { name: 'Mark legit' }).click();
  await page.getByRole('dialog', { name: 'Mark legit' }).getByRole('button', { name: 'Mark legit' }).click();

  await expect(toast(page, 'Marked legit')).toBeVisible();
  expect(reviews[0]).toMatchObject({ id: 'v1', decision: 'legit' });

  await drawer.getByRole('button', { name: 'Close' }).click();

  await expect(pushItem).toHaveCount(0);
  await expect(page).toHaveURL(/\/actions$/);
});

test('the employee is told in the bell how a manager reviewed their item, and the notification opens the issue', async ({ page }) => {
  // the notification the review endpoint stores for the person (JiraViolationReviewTest checks it is sent)
  const text = 'Rahul Nair kept \u201cEnd date pushed\u201d on PLAT-2217 flagged \u00b7 please add the reason in Jira';

  sql(`DELETE FROM notifications WHERE kind = 'work.violation_reviewed' AND user_id = (SELECT id FROM users WHERE email = 'priya@pulse.demo')`);
  sql(`INSERT INTO notifications (user_id, kind, text, link) SELECT id, 'work.violation_reviewed', '${text}', '/work-items?issue=PLAT-2217'
       FROM users WHERE email = 'priya@pulse.demo'`);

  await signIn(page, DEMO.employee);

  await page.getByRole('button', { name: /^Notifications/ }).click();

  const notice = page.getByRole('dialog', { name: 'Notifications' }).getByRole('button', { name: new RegExp(text.slice(0, 40)) });

  await expect(notice).toContainText('work item');
  await notice.click();

  await expect(page).toHaveURL(/\/work-items\?issue=PLAT-2217/);
  await expect(page.getByRole('dialog')).toContainText('SNMP trap parser');

  // closing the drawer drops ?issue, so a reload does not open it again
  await page.keyboard.press('Escape');
  await expect(page).not.toHaveURL(/issue=/);
});
