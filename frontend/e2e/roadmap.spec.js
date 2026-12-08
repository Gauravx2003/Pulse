import { expect, test } from '@playwright/test';
import { sql } from './db.js';
import { DEMO, distinctIp, expectNoHorizontalScroll, signIn } from './helpers.js';
import {
  milestoneActions,
  milestoneBadge,
  reasonError,
  targetActions,
  targetErrors,
  targetLine,
  updateErrors,
} from '../src/modules/roadmap/presentation.js';

/**
 * Task 15.3: the Road map screen against the real backend (demo seed, today pinned to 28 Sep 2026),
 * following reference 9.2 "Screen detail — Road map": Priya's timeline, promotion readiness and skills
 * matrix, and a milestone she proposes that waits for her manager; Rahul confirming a proposed
 * milestone on Priya's road map; a peer (Arjun) getting the no-access card. Milestones made here start
 * with "E2E " and each test removes its own, so repeated runs leave the data as it was.
 *
 * Change roadmap-milestone-completion (task 6.4) adds, at the end: the presentation rules (which
 * actions show for which `can` flags, and the form checks), and the screen against a mocked API, so
 * action visibility and form validation are checked without depending on the backend's data.
 */
const h1 = (page, name) => page.getByRole('heading', { level: 1, name });
const card = (page, name) => page.locator('section.pl-card').filter({ has: page.getByRole('heading', { level: 2, name, exact: true }) });
const toast = (page, text) => page.getByRole('status').filter({ hasText: text });
const unique = () => `${Date.now().toString(36)}${Math.floor(Math.random() * 1e4)}`;

const PRIYA = "(SELECT id FROM people WHERE source = 'seed' AND external_id = 'ps')";

/** Titles of the milestones this worker's current test made; removed after each test (tests run in parallel). */
const made = [];

test.afterEach(() => {
  made.splice(0).forEach((title) => sql(`DELETE FROM milestones WHERE title = '${title}' AND person_id = ${PRIYA}`));
});

test.beforeEach(async ({ context }) => {
  await distinctIp(context);
});

test('Priya sees her road map and proposes a milestone that waits for her manager', async ({ page }) => {
  await signIn(page, DEMO.employee);
  await page.goto('/roadmap');

  await expect(h1(page, 'Priya Shah')).toBeVisible();
  await expect(page.locator('.pl-hdr .pl-eyebrow')).toHaveText('Road map');

  const road = card(page, 'Road map');

  await expect(road).toContainText('Agreed in 1:1s · employee proposes, manager confirms');
  await expect(road).toContainText('Senior Engineer track');
  await expect(road.locator('.pl-road-item').filter({ hasText: 'Owned alerting service end-to-end' })).toContainText('Done');

  const readiness = card(page, 'Promotion readiness');

  await expect(readiness).toContainText('L4 · Senior Engineer · Apr 2027');
  await expect(readiness.locator('.criterion')).toHaveCount(4);
  await expect(readiness).toContainText('Performance index');
  await expect(readiness).toContainText('cross-team epic');

  const skills = card(page, 'Skills matrix');

  await expect(skills).toContainText('Rated by manager against the level guide');
  await expect(skills.locator('thead th')).toHaveText(['Skill', 'Current', 'Needed for next level', 'Gap']);
  await expect(skills.locator('tbody tr').first()).toBeVisible();

  const title = `E2E outcome ${unique()}`;

  made.push(title);

  await page.getByRole('button', { name: 'Add milestone' }).click();

  const modal = page.getByRole('dialog', { name: 'Add milestone' });

  await expect(modal.getByRole('textbox', { name: 'When', exact: false })).toHaveValue('Q4 2026');
  await modal.getByRole('button', { name: 'Propose' }).click();
  await expect(modal).toContainText('Write the outcome.');

  await modal.getByRole('textbox', { name: 'Outcome', exact: false }).fill(title);
  await modal.getByRole('combobox', { name: 'Grows value' }).selectOption('Collaboration');
  await modal.getByRole('button', { name: 'Propose' }).click();

  await expect(toast(page, 'Milestone proposed — manager will confirm')).toBeVisible();
  await expect(modal).toHaveCount(0);

  const item = road.locator('.pl-road-item').filter({ hasText: title });

  await expect(item).toContainText('Proposed');
  await expect(item).toContainText('Collaboration');
  await expect(item.getByRole('button', { name: /^Confirm/ })).toHaveCount(0);
  await expectNoHorizontalScroll(page);
});

test('Rahul confirms a milestone Priya proposed', async ({ page }) => {
  const title = `E2E confirm ${unique()}`;

  made.push(title);

  sql(`INSERT INTO milestones (person_id, sort_order, title, when_label, stage, note, status)
       VALUES (${PRIYA}, 99, '${title}', 'Q1 2027', 'next', 'Planned', 'proposed')`);

  const priya = sql(`SELECT id FROM people WHERE source = 'seed' AND external_id = 'ps'`);

  await signIn(page, DEMO.manager);
  await page.goto(`/roadmap?person=${priya}`);
  await expect(h1(page, 'Priya Shah')).toBeVisible();

  const item = card(page, 'Road map').locator('.pl-road-item').filter({ hasText: title });

  await expect(item).toContainText('Proposed');
  await item.getByRole('button', { name: `Confirm: ${title}` }).click();

  await expect(toast(page, 'Milestone confirmed')).toBeVisible();
  await expect(item).toContainText('Planned');
  await expect(item.getByRole('button', { name: /^Confirm/ })).toHaveCount(0);
});

test('a peer opening another person’s road map gets the no-access card', async ({ page }) => {
  const priya = sql(`SELECT id FROM people WHERE source = 'seed' AND external_id = 'ps'`);

  await signIn(page, 'arjun@pulse.demo');
  await page.goto(`/roadmap?person=${priya}`);

  await expect(page.getByRole('heading', { name: "You don't have access" })).toBeVisible();
  await expect(page.getByText('Senior Engineer (L4)')).toHaveCount(0);
});

test('phone width: the timeline and readiness stack without horizontal scroll', async ({ page }) => {
  await page.setViewportSize({ width: 390, height: 844 });
  await signIn(page, DEMO.employee);
  await page.goto('/roadmap');

  await expect(card(page, 'Promotion readiness')).toBeVisible();
  await expectNoHorizontalScroll(page);
});

// ------------------------------------------------------------------ presentation rules (task 6.4)

const MANAGER_CAN = { propose: true, confirm: true, rate: true, update: true, complete: true, setTarget: true };
const EMPLOYEE_CAN = { propose: true, update: true, requestDone: true };

const OPEN = { id: 'm1', status: 'confirmed', stage: 'now', version: 3 };
const PENDING = { ...OPEN, id: 'm2', doneRequest: { at: '2026-09-20', note: 'Shipped' } };
const PROPOSED = { id: 'm3', status: 'proposed', stage: 'next', version: 1 };
const DONE = { id: 'm4', status: 'confirmed', stage: 'done', version: 5 };

test.describe('presentation rules', () => {
  test('milestone actions follow the can flags and the milestone state', () => {
    const none = { confirm: false, update: false, requestDone: false, markDone: false, decide: false };

    expect(milestoneActions(OPEN, MANAGER_CAN)).toEqual({ ...none, update: true, markDone: true });
    expect(milestoneActions(PENDING, MANAGER_CAN)).toEqual({ ...none, update: true, decide: true });
    expect(milestoneActions(PROPOSED, MANAGER_CAN)).toEqual({ ...none, confirm: true });
    expect(milestoneActions(DONE, MANAGER_CAN)).toEqual(none);

    expect(milestoneActions(OPEN, EMPLOYEE_CAN)).toEqual({ ...none, update: true, requestDone: true });
    expect(milestoneActions(PENDING, EMPLOYEE_CAN)).toEqual({ ...none, update: true });
    expect(milestoneActions(PROPOSED, EMPLOYEE_CAN)).toEqual(none);

    // a peer with view only, or a manager on their own road map: the server sends no write flags
    expect(milestoneActions(OPEN, {})).toEqual(none);
    expect(milestoneActions(PENDING, {})).toEqual(none);
  });

  test('the badge shows the stage over a stale stage-word note, and a real status note otherwise', () => {
    expect(milestoneBadge(PROPOSED)).toBe('Proposed');
    expect(milestoneBadge({ ...DONE, note: 'Planned' })).toBe('Done');
    expect(milestoneBadge({ ...OPEN, note: 'Planned' })).toBe('In progress');
    expect(milestoneBadge({ ...OPEN, note: 'On track' })).toBe('On track');
    expect(milestoneBadge({ ...OPEN, stage: 'next', note: null })).toBe('Planned');
    expect(milestoneBadge({ ...OPEN, stage: 'next', note: 'Target' })).toBe('Target');
  });

  test('promotion target actions: Set with no target, Edit and Clear with one, nothing without setTarget', () => {
    const target = { level: 'L3', title: 'Senior Engineer', on: '2027-04-01', version: 1 };

    expect(targetActions(null, MANAGER_CAN)).toEqual({ set: true, edit: false, clear: false });
    expect(targetActions(target, MANAGER_CAN)).toEqual({ set: false, edit: true, clear: true });
    expect(targetActions(null, EMPLOYEE_CAN)).toEqual({ set: false, edit: false, clear: false });
    expect(targetActions(target, EMPLOYEE_CAN)).toEqual({ set: false, edit: false, clear: false });

    expect(targetLine(target)).toBe('L3 · Senior Engineer · Apr 2027');
    expect(targetLine(null)).toBe('');
  });

  test('progress must be a whole number from 0 to 100; the person cannot move back to Up next', () => {
    for (const ok of [0, '0', 40, '100']) {
      expect(updateErrors({ stage: 'now', progressPct: ok }, true)).toEqual({});
    }

    for (const bad of [-1, 101, '120', 12.5, '', null, 'abc']) {
      expect(updateErrors({ stage: 'now', progressPct: bad }, true)).toHaveProperty('progressPct');
    }

    expect(updateErrors({ stage: 'now', progressPct: 10, note: 'x'.repeat(41) }, true)).toHaveProperty('note');
    expect(updateErrors({ stage: 'next', progressPct: 10 }, false)).toHaveProperty('stage');
    expect(updateErrors({ stage: 'next', progressPct: 10 }, true)).toEqual({});
  });

  test('a send-back reason needs at least 10 characters, not counting surrounding spaces', () => {
    expect(reasonError('')).toContain('at least 10 characters (0 so far)');
    expect(reasonError('   too short   ')).toContain('(9 so far)');
    expect(reasonError('Demo still missing')).toBe('');
    expect(reasonError('0123456789')).toBe('');
  });

  test('promotion target form: level L1–L5, a title, a month not before last month, a Jira epic key', () => {
    const today = '2026-09-28';
    const valid = { targetLevel: 'L3', targetTitle: 'Senior Engineer', targetOn: '2027-04', crossTeamEpicKey: '' };

    expect(targetErrors(valid, today)).toEqual({});
    expect(targetErrors({ ...valid, crossTeamEpicKey: 'PLAT-1234' }, today)).toEqual({});
    expect(targetErrors({ ...valid, crossTeamEpicKey: 'AB2-7' }, today)).toEqual({});
    expect(targetErrors({ ...valid, targetOn: '2026-08' }, today)).toEqual({});

    expect(targetErrors({ ...valid, targetLevel: 'L7' }, today)).toHaveProperty('targetLevel');
    expect(targetErrors({ ...valid, targetLevel: '' }, today)).toHaveProperty('targetLevel');
    expect(targetErrors({ ...valid, targetTitle: '   ' }, today)).toHaveProperty('targetTitle');
    expect(targetErrors({ ...valid, targetOn: '' }, today)).toHaveProperty('targetOn');
    expect(targetErrors({ ...valid, targetOn: '2027-13' }, today)).toHaveProperty('targetOn');
    expect(targetErrors({ ...valid, targetOn: '2026-07' }, today).targetOn).toBe('Pick Aug 2026 or later.');
    expect(targetErrors({ ...valid, targetOn: '2025-12' }, '2026-01-15')).toEqual({});
    expect(targetErrors({ ...valid, targetOn: '2025-11' }, '2026-01-15')).toHaveProperty('targetOn');

    for (const bad of ['PLAT1234', 'plat-1234', '1PLAT-12', 'P-12', 'PLAT-', 'PLAT-12a']) {
      expect(targetErrors({ ...valid, crossTeamEpicKey: bad }, today), bad).toHaveProperty('crossTeamEpicKey');
    }
  });
});

// ------------------------------------------------------------------ screen on a mocked API (task 6.4)

/**
 * A signed-in session and a road map served by Playwright. `can` and `promotionTarget` set what the
 * server would allow; every write is recorded in `writes` and answered by `reply` (default 200).
 */
async function mockRoadmap(page, { can, promotionTarget = null, reply = () => ({ json: {} }) }) {
  const state = { promotionTarget, writes: [] };
  const me = {
    user: { id: 'u1', name: 'Person A', email: 'a@example.test', personId: 'p1' },
    role: 'Manager',
    permissions: ['self.view', 'team.view'],
    menu: [{ group: 'Growth', items: [{ key: 'roadmap', label: 'Road map', path: '/roadmap', group: 'Growth', order: 10 }] }],
    csrfToken: 'csrf-test',
    landing: '/roadmap',
  };
  const periods = {
    today: '2026-09-28',
    activeSprint: 's:S43',
    sprints: [{ key: 's:S43', label: 'Sprint 43 (active)', live: true }],
    months: [{ key: 'm:2026-09', label: 'September 2026 (to date)', live: true }],
    releases: [],
  };

  const roadmap = () => ({
    can,
    promotionTarget: state.promotionTarget,
    milestones: [
      { ...OPEN, title: 'Ship tracing', when: 'Q4 2026', progress: 40 },
      { ...PENDING, title: 'Write two ADRs', when: 'Q4 2026', progress: 90 },
      { ...PROPOSED, title: 'Mentor a new joiner', when: 'Q1 2027' },
    ],
    readiness: {
      target: state.promotionTarget ? { ...state.promotionTarget, targetOn: state.promotionTarget.on } : { notApplicable: true },
      criteria: [{ key: 'epic', label: 'Led a cross-team epic', status: state.promotionTarget?.epicKey ? 'Met' : 'Open', met: !!state.promotionTarget?.epicKey }],
    },
    skills: { items: [{ id: 's1', skill: 'Distributed tracing', current: 2, needed: 3, gap: '−1' }], empty: false },
  });

  await page.route('**/api/v1/**', async (route) => {
    const request = route.request();
    const path = new URL(request.url()).pathname.replace('/api/v1', '');
    const method = request.method();

    if (method !== 'GET') {
      const write = { method, path, body: request.postDataJSON() };

      state.writes.push(write);

      const answer = reply(write);

      if (!answer.status || answer.status < 300) {
        if (path.endsWith('/promotion-target')) {
          state.promotionTarget =
            method === 'DELETE'
              ? null
              : { level: write.body.targetLevel, title: write.body.targetTitle, on: `${write.body.targetOn}-01`, epicKey: write.body.crossTeamEpicKey ?? null, version: (state.promotionTarget?.version ?? 0) + 1 };
        }
      }

      return route.fulfill(answer);
    }

    const bodies = {
      '/me': me,
      '/periods': periods,
      '/people': [
        { id: 'p1', name: 'Person A' },
        { id: 'p2', name: 'Person B', title: 'Engineer' },
      ],
      '/sync-status': { tool: 'jira', state: 'synced', lastSyncedAt: new Date().toISOString() },
      '/roadmap/people/p2': roadmap(),
    };

    if (path in bodies) {
      return route.fulfill({ json: bodies[path] });
    }

    return route.fulfill({ status: 404, json: { error: { code: 'not_found', message: 'Not found' } } });
  });

  await page.goto('/roadmap?person=p2');
  await expect(h1(page, 'Person B')).toBeVisible();

  return state;
}

const row = (page, title) => card(page, 'Road map').locator('.pl-road-item').filter({ hasText: title });

test.describe('road map actions on a mocked API', () => {
  test('the manager sees Update, Mark done, Review, Confirm, Rate skill and Set target, and no Request done', async ({ page }) => {
    await mockRoadmap(page, { can: MANAGER_CAN });

    const open = row(page, 'Ship tracing');

    await expect(open.getByRole('button', { name: 'Update: Ship tracing' })).toBeVisible();
    await expect(open.getByRole('button', { name: 'Mark done: Ship tracing' })).toBeVisible();
    await expect(open.getByRole('button', { name: /^Request done/ })).toHaveCount(0);

    const pending = row(page, 'Write two ADRs');

    await expect(pending).toContainText('Done requested');
    await expect(pending.getByRole('button', { name: 'Review done request: Write two ADRs' })).toBeVisible();
    await expect(pending.getByRole('button', { name: /^Mark done/ })).toHaveCount(0);

    await expect(row(page, 'Mentor a new joiner').getByRole('button', { name: 'Confirm: Mentor a new joiner' })).toBeVisible();

    await expect(card(page, 'Skills matrix').getByRole('button', { name: 'Rate skill' })).toBeVisible();
    await expect(card(page, 'Promotion readiness').getByRole('button', { name: 'Set target' })).toBeVisible();
  });

  test('the person sees Update and Request done only', async ({ page }) => {
    await mockRoadmap(page, { can: EMPLOYEE_CAN });

    const open = row(page, 'Ship tracing');

    await expect(open.getByRole('button', { name: 'Update: Ship tracing' })).toBeVisible();
    await expect(open.getByRole('button', { name: 'Request done: Ship tracing' })).toBeVisible();

    await expect(page.getByRole('button', { name: /^(Mark done|Review done request|Confirm):/ })).toHaveCount(0);
    await expect(row(page, 'Write two ADRs').getByRole('button', { name: /^Request done/ })).toHaveCount(0);
    await expect(page.getByRole('button', { name: 'Rate skill' })).toHaveCount(0);
    await expect(page.getByRole('button', { name: /^(Set target|Edit promotion target|Clear promotion target)$/ })).toHaveCount(0);
  });

  test('view only: no actions at all', async ({ page }) => {
    await mockRoadmap(page, { can: {}, promotionTarget: { level: 'L3', title: 'Senior Engineer', on: '2027-04-01', version: 1 } });

    await expect(card(page, 'Promotion readiness')).toContainText('L3 · Senior Engineer · Apr 2027');
    await expect(page.locator('.pl-road-item button')).toHaveCount(0);
    await expect(card(page, 'Promotion readiness').getByRole('button')).toHaveCount(0);
  });

  test('Update refuses a progress outside 0–100 before sending', async ({ page }) => {
    const state = await mockRoadmap(page, { can: MANAGER_CAN });

    await row(page, 'Ship tracing').getByRole('button', { name: 'Update: Ship tracing' }).click();

    const modal = page.getByRole('dialog', { name: 'Update milestone' });

    await modal.getByLabel('Progress (%)').fill('120');
    await modal.getByRole('button', { name: 'Save' }).click();

    await expect(modal).toContainText('Enter a whole number from 0 to 100.');
    expect(state.writes).toEqual([]);
  });

  test('Send back needs a 10-character reason, counted live', async ({ page }) => {
    const state = await mockRoadmap(page, { can: MANAGER_CAN });

    await row(page, 'Write two ADRs').getByRole('button', { name: /^Review done request/ }).click();

    const modal = page.getByRole('dialog', { name: 'Review done request' });
    const reason = modal.getByLabel('Reason to send back');

    await expect(modal).toContainText('0/10 characters minimum');
    await reason.fill('Too short');
    await expect(modal).toContainText('9/10 characters minimum');
    await modal.getByRole('button', { name: 'Send back' }).click();
    await expect(modal).toContainText('at least 10 characters (9 so far)');
    expect(state.writes).toEqual([]);

    await reason.fill('The demo is still missing');
    await expect(modal).toContainText('25 characters');
    await modal.getByRole('button', { name: 'Send back' }).click();

    await expect(toast(page, 'Sent back with your reason')).toBeVisible();
    expect(state.writes).toEqual([{ method: 'POST', path: '/roadmap/milestones/m2/send-back', body: { version: 3, reason: 'The demo is still missing' } }]);
  });

  test('Set target checks the fields inline, then saves and Readiness shows it', async ({ page }) => {
    const state = await mockRoadmap(page, { can: MANAGER_CAN });
    const readiness = card(page, 'Promotion readiness');

    await readiness.getByRole('button', { name: 'Set target' }).click();

    const modal = page.getByRole('dialog', { name: 'Set promotion target' });

    await expect(modal.getByRole('combobox', { name: 'Target level' }).locator('option')).toHaveText(['Select…', 'L1', 'L2', 'L3', 'L4', 'L5']);
    await expect(modal).toContainText('Aug 2026 or later');

    await modal.getByRole('button', { name: 'Save' }).click();
    await expect(modal).toContainText('Pick a level from L1 to L5.');
    await expect(modal).toContainText('Name the target role.');
    await expect(modal).toContainText('Pick the target month.');

    // the epic key is checked as it is typed
    const epic = modal.getByLabel('Cross-team epic');

    await epic.fill('PLAT1234');
    await expect(modal).toContainText('Use a Jira key such as PLAT-1234.');
    await epic.fill('plat-1234');
    await expect(modal).not.toContainText('Use a Jira key such as PLAT-1234.');

    await modal.getByRole('combobox', { name: 'Target level' }).selectOption('L3');
    await modal.getByLabel('Target title').fill('Senior Engineer');
    await modal.getByLabel('Target month').fill('2026-07');
    await modal.getByRole('button', { name: 'Save' }).click();
    await expect(modal).toContainText('Pick Aug 2026 or later.');
    expect(state.writes).toEqual([]);

    await modal.getByLabel('Target month').fill('2027-04');
    await modal.getByRole('button', { name: 'Save' }).click();

    await expect(toast(page, 'Promotion target set')).toBeVisible();
    await expect(modal).toHaveCount(0);
    expect(state.writes).toEqual([
      {
        method: 'PUT',
        path: '/roadmap/people/p2/promotion-target',
        body: { targetLevel: 'L3', targetTitle: 'Senior Engineer', targetOn: '2027-04', crossTeamEpicKey: 'PLAT-1234' },
      },
    ]);

    await expect(readiness).toContainText('L3 · Senior Engineer · Apr 2027');
    await expect(readiness.locator('.criterion')).toContainText('Met');
    await expect(readiness.getByRole('button', { name: 'Edit promotion target' })).toBeVisible();
    await expect(readiness.getByRole('button', { name: 'Set target' })).toHaveCount(0);
  });

  test('Edit sends the version it read; a stale version reloads with a notice; Clear asks first', async ({ page }) => {
    let stale = true;
    const state = await mockRoadmap(page, {
      can: MANAGER_CAN,
      promotionTarget: { level: 'L3', title: 'Senior Engineer', on: '2027-04-01', epicKey: null, version: 2 },
      reply: (w) => (w.method === 'PUT' && stale ? ((stale = false), { status: 409, json: { error: { code: 'stale_version', message: 'Changed' } } }) : { json: {} }),
    });
    const readiness = card(page, 'Promotion readiness');

    await readiness.getByRole('button', { name: 'Edit promotion target' }).click();

    const modal = page.getByRole('dialog', { name: 'Edit promotion target' });

    await expect(modal.getByRole('combobox', { name: 'Target level' })).toHaveValue('L3');
    await expect(modal.getByLabel('Target title')).toHaveValue('Senior Engineer');
    await expect(modal.getByLabel('Target month')).toHaveValue('2027-04');

    await modal.getByRole('combobox', { name: 'Target level' }).selectOption('L4');
    await modal.getByRole('button', { name: 'Save' }).click();

    await expect(toast(page, 'This changed since you opened it. Review and try again.')).toBeVisible();
    await expect(modal).toHaveCount(0);
    expect(state.writes[0].body).toEqual({ targetLevel: 'L4', targetTitle: 'Senior Engineer', targetOn: '2027-04', version: 2 });

    await readiness.getByRole('button', { name: 'Edit promotion target' }).click();
    await modal.getByRole('combobox', { name: 'Target level' }).selectOption('L4');
    await modal.getByRole('button', { name: 'Save' }).click();
    await expect(toast(page, 'Promotion target updated')).toBeVisible();
    await expect(readiness).toContainText('L4 · Senior Engineer · Apr 2027');

    await readiness.getByRole('button', { name: 'Clear promotion target' }).click();

    const confirm = page.getByRole('dialog', { name: 'Clear promotion target' });

    await confirm.getByRole('button', { name: 'Cancel' }).click();
    expect(state.writes.filter((w) => w.method === 'DELETE')).toEqual([]);

    await readiness.getByRole('button', { name: 'Clear promotion target' }).click();
    await confirm.getByRole('button', { name: 'Clear' }).click();

    await expect(toast(page, 'Promotion target cleared')).toBeVisible();
    expect(state.writes.at(-1)).toMatchObject({ method: 'DELETE', path: '/roadmap/people/p2/promotion-target' });
    await expect(readiness).toContainText('No target level set');
    await expect(readiness.locator('.criterion')).toContainText('Open');
    await expect(readiness.getByRole('button', { name: 'Set target' })).toBeVisible();
  });
});

// ------------------------------------------------------------------ the full flow on the real backend (task 6.5)

/**
 * Change roadmap-milestone-completion, end to end: Rahul (manager) and Anjali (his report, a demo-seed
 * fixture with an empty road map that no other suite touches, so it can run beside the Priya tests).
 * The steps share one milestone and run in order. Everything they make starts with "E2E flow" or
 * belongs to Anjali's road map, and is removed before and after, so repeated runs start clean.
 */
test.describe('milestone Done flow, skills and promotion target', () => {
  test.describe.configure({ mode: 'serial' });

  const ANJALI = "(SELECT id FROM people WHERE source = 'seed' AND external_id = 'an')";
  const ANJALI_USER = "(SELECT user_id FROM people WHERE source = 'seed' AND external_id = 'an')";
  const RAHUL_USER = "(SELECT id FROM users WHERE email = 'rahul@pulse.demo')";
  const ANJALI_EMAIL = 'anjali@pulse.demo';
  const title = `E2E flow ${unique()}`;
  const skill = `E2E skill ${unique()}`;

  let anjali;

  function clean() {
    sql(`DELETE FROM notifications WHERE user_id IN (${ANJALI_USER}, ${RAHUL_USER})
           AND (text LIKE '%E2E flow %' OR kind = 'roadmap.promotion_target_set')`);
    sql(`DELETE FROM milestones WHERE person_id = ${ANJALI} AND title LIKE 'E2E flow %'`);
    sql(`DELETE FROM skills_matrix WHERE person_id = ${ANJALI} AND skill LIKE 'E2E skill %'`);
    sql(`DELETE FROM promotion_targets WHERE person_id = ${ANJALI}`);
  }

  test.beforeAll(() => {
    clean();
    anjali = sql(`SELECT id FROM people WHERE source = 'seed' AND external_id = 'an'`);
  });

  test.afterAll(clean);

  const item = (page) => card(page, 'Road map').locator('.pl-road-item').filter({ hasText: title });

  async function bell(page, text) {
    await page.getByRole('button', { name: /^Notifications/ }).click();
    await expect(page.getByRole('dialog', { name: 'Notifications' })).toContainText(text);
    await page.keyboard.press('Escape');
  }

  /** Signs in as another account in the same page: the old session and the viewed person go first. */
  async function as(page, who) {
    if (page.url().startsWith('http')) {
      await page.evaluate(() => sessionStorage.clear());
    }

    await page.context().clearCookies();
    await signIn(page, who);
  }

  async function openAnjali(page) {
    await as(page, DEMO.manager);
    await page.goto(`/roadmap?person=${anjali}`);
    await expect(h1(page, 'Anjali Nair')).toBeVisible();
  }

  test('the manager adds a milestone, it is confirmed at once, and the employee is notified', async ({ page }) => {
    await openAnjali(page);
    await page.getByRole('button', { name: 'Add milestone' }).click();

    const modal = page.getByRole('dialog', { name: 'Add milestone' });

    await modal.getByRole('textbox', { name: 'Outcome', exact: false }).fill(title);
    await modal.getByRole('textbox', { name: 'When', exact: false }).fill('Q1 2027');
    await modal.getByRole('button', { name: 'Propose' }).click();

    await expect(toast(page, 'Milestone added')).toBeVisible();
    await expect(item(page)).toContainText('Planned');
    await expect(item(page)).not.toContainText('Proposed');
    await expect(item(page).getByRole('button', { name: /^Confirm/ })).toHaveCount(0);
    await expect(item(page).getByRole('button', { name: `Mark done: ${title}` })).toBeVisible();

    await as(page, ANJALI_EMAIL);
    await bell(page, `New milestone on your road map: ${title}`);
  });

  test('the employee updates and requests Done, without Mark done, Rate skill or Set target; the manager sees it', async ({ page }) => {
    await as(page, ANJALI_EMAIL);
    await page.goto('/roadmap');
    await expect(h1(page, 'Anjali Nair')).toBeVisible();

    await expect(item(page).getByRole('button', { name: /^Mark done/ })).toHaveCount(0);
    await expect(page.getByRole('button', { name: 'Rate skill' })).toHaveCount(0);
    await expect(page.getByRole('button', { name: /^(Set target|Edit promotion target|Clear promotion target)$/ })).toHaveCount(0);

    await item(page).getByRole('button', { name: `Update: ${title}` }).click();

    const update = page.getByRole('dialog', { name: 'Update milestone' });

    await update.getByRole('combobox', { name: 'Stage' }).selectOption('now');
    await update.getByLabel('Progress (%)').fill('40');
    await update.getByRole('button', { name: 'Save' }).click();
    await expect(toast(page, 'Milestone updated')).toBeVisible();
    await expect(item(page)).toContainText('40%');
    await expect(item(page)).toContainText('In progress');

    await item(page).getByRole('button', { name: `Request done: ${title}` }).click();

    const request = page.getByRole('dialog', { name: 'Request done' });

    await request.getByLabel('Note for your manager').fill('Shipped and demoed in the 1:1');
    await request.getByRole('button', { name: 'Request done' }).click();

    await expect(toast(page, 'Done requested — your manager will review it')).toBeVisible();
    await expect(item(page)).toContainText('Done requested');
    await expect(item(page).getByRole('button', { name: /^Request done/ })).toHaveCount(0);

    await as(page, DEMO.manager);
    await bell(page, `Anjali Nair asks to mark a milestone done: ${title}`);

    await page.goto('/actions');
    await expect(page.getByRole('heading', { level: 1, name: 'Action center' })).toBeVisible();

    const today = card(page, 'Do today');

    await today.getByRole('searchbox', { name: 'Search Do today' }).fill(title);
    await expect(today.locator('li').filter({ hasText: `Done requested: ${title} (Q1 2027)` }).getByRole('button', { name: /^Review/ })).toBeVisible();
  });

  test('the manager sends it back with a reason, the employee asks again, and the manager confirms Done', async ({ page }) => {
    await openAnjali(page);
    await item(page).getByRole('button', { name: `Review done request: ${title}` }).click();

    let review = page.getByRole('dialog', { name: 'Review done request' });

    await expect(review).toContainText('Shipped and demoed in the 1:1');
    await review.getByLabel('Reason to send back').fill('Too short');
    await review.getByRole('button', { name: 'Send back' }).click();
    await expect(review).toContainText('at least 10 characters');

    await review.getByLabel('Reason to send back').fill('Add the runbook link first');
    await review.getByRole('button', { name: 'Send back' }).click();
    await expect(toast(page, 'Sent back with your reason')).toBeVisible();
    await expect(item(page)).toContainText('Sent back');
    await expect(item(page)).toContainText('Add the runbook link first');

    await as(page, ANJALI_EMAIL);
    await bell(page, `Milestone sent back: ${title}`);
    await page.goto('/roadmap');
    await expect(item(page)).toContainText('Add the runbook link first');
    await item(page).getByRole('button', { name: `Request done: ${title}` }).click();
    await page.getByRole('dialog', { name: 'Request done' }).getByRole('button', { name: 'Request done' }).click();
    await expect(item(page)).toContainText('Done requested');
    await expect(item(page)).not.toContainText('Sent back');

    await openAnjali(page);
    await item(page).getByRole('button', { name: `Review done request: ${title}` }).click();
    review = page.getByRole('dialog', { name: 'Review done request' });
    await review.getByRole('button', { name: 'Confirm done' }).click();

    await expect(toast(page, 'Milestone marked done')).toBeVisible();
    await expect(item(page)).toContainText('Done');
    await expect(item(page)).toContainText('by Rahul Nair');
    await expect(item(page).getByRole('img', { name: `${title}: 100%` })).toBeVisible();
    await expect(item(page).getByRole('button')).toHaveCount(0);

    await as(page, ANJALI_EMAIL);
    await bell(page, `Milestone done: ${title}`);
  });

  test('the manager rates a skill and the gap shows; sets a target and Readiness shows it', async ({ page }) => {
    await openAnjali(page);

    const skills = card(page, 'Skills matrix');

    await skills.getByRole('button', { name: 'Rate skill' }).click();

    const rate = page.getByRole('dialog', { name: 'Rate skill' });

    await rate.getByRole('textbox', { name: 'Skill', exact: false }).fill(skill);
    await rate.getByRole('radiogroup', { name: 'Current level' }).getByRole('radio', { name: /^2/ }).click();
    await rate.getByRole('radiogroup', { name: 'Needed for next level' }).getByRole('radio', { name: /^3/ }).click();
    await rate.getByRole('button', { name: 'Save' }).click();

    await expect(toast(page, 'Skill rated')).toBeVisible();
    await expect(skills.locator('tbody tr').filter({ hasText: skill })).toContainText('−1');

    const readiness = card(page, 'Promotion readiness');

    await readiness.getByRole('button', { name: 'Set target' }).click();

    const target = page.getByRole('dialog', { name: 'Set promotion target' });

    await target.getByRole('combobox', { name: 'Target level' }).selectOption('L3');
    await target.getByLabel('Target title').fill('Senior Engineer');
    await target.getByLabel('Target month').fill('2027-04');
    await target.getByRole('button', { name: 'Save' }).click();

    await expect(toast(page, 'Promotion target set')).toBeVisible();
    await expect(readiness).toContainText('L3 · Senior Engineer · Apr 2027');
    await expect(readiness.getByRole('button', { name: 'Edit promotion target' })).toBeVisible();
  });

  test('the employee sees the target and the rating but cannot change them', async ({ page }) => {
    await as(page, ANJALI_EMAIL);
    await bell(page, 'Promotion target set: L3 · Senior Engineer · Apr 2027');
    await page.goto('/roadmap');
    await expect(h1(page, 'Anjali Nair')).toBeVisible();

    await expect(card(page, 'Promotion readiness')).toContainText('L3 · Senior Engineer · Apr 2027');
    await expect(card(page, 'Skills matrix')).toContainText(skill);
    await expect(page.getByRole('button', { name: /^(Mark done|Review done request|Confirm):/ })).toHaveCount(0);
    await expect(page.getByRole('button', { name: /^(Rate skill|Set target|Edit promotion target|Clear promotion target)$/ })).toHaveCount(0);
    await expect(page.getByRole('button', { name: /^(Edit|Remove) E2E skill/ })).toHaveCount(0);
  });
});
