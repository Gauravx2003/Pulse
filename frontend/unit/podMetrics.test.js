import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import {
  bottlenecks,
  capacity,
  contributionMatrix,
  delivery,
  effortByOwner,
  effortDistribution,
  headcount,
  memberLoad,
  podEffort,
  podOpenWork,
  quality,
  ratio,
  staleBlocked,
  statusDistribution,
} from '../src/modules/utilization/pods/podMetrics.js';
import { closedKpis, teamFor } from '../src/modules/utilization/pods/podTeamAdapter.js';
import { seed, seedEmployees } from '../src/modules/utilization/pods/podMock.js';

const TODAY = '2026-09-18';

function emp(id, role = 'Backend') {
  return { id, name: `Person ${id}`, role };
}

function pod(id, active = true) {
  return { id, code: id.toUpperCase(), name: `Pod ${id}`, leadId: null, active, owningPodValue: id };
}

/** A mock item owned by the POD `podId` (its Owning POD value is the POD's id, see `pod`). */
function item(key, podId, extra = {}) {
  return {
    key,
    owningPod: podId,
    type: 'Task',
    title: key,
    status: 'In Progress',
    statusName: 'In Progress',
    committed: true,
    storyPoints: null,
    assigneeId: null,
    phaseDays: { dev: 0, review: 0, qa: 0, blocked: 0 },
    stints: [],
    idleDays: 0,
    blocked: false,
    blockedReason: null,
    environment: null,
    severity: null,
    ...extra,
  };
}

/**
 * A model over a hand-made adapter response in the closed layout. `people` are `{id, logged, work, issues: [{key,
 * hours}]}`: the closed people row (`closedKpis` input) and the table row with its breakdown (capacity = work × 8).
 */
function model({ pods, memberships, employees, items = [], effort = [], people = [] }) {
  const periodRows = people.map((p) => ({ id: p.id, name: `Person ${p.id}`, logged: p.logged ?? 0, work: p.work ?? 10, util: 0 }));
  const periodPeople = people.map((p) => ({
    id: p.id,
    name: `Person ${p.id}`,
    breakdown: { capacityHours: (p.work ?? 10) * 8, issues: p.issues ?? [] },
  }));

  return {
    pods,
    memberships,
    employees,
    team: { internal: { layout: 'closed', today: TODAY, period: { items, effort }, periodRows, periodPeople } },
  };
}

function activityEffort(itemKey, employeeId, hours, activity) {
  return [{ itemKey, employeeId, date: TODAY, hours, activity }];
}

/** Hours compare to the cent: every figure is rounded to two decimals. */
function near(actual, expected, message) {
  assert.ok(Math.abs(actual - expected) < 0.011, `${message}: ${actual} vs ${expected}`);
}

test('ratio gives null for a zero denominator', () => {
  assert.equal(ratio(5, 0), null);
  assert.equal(ratio(null, 5), null);
  assert.equal(ratio(3, 4), 0.75);
});

test('dedicated capacity and utilization equal closedKpis over the same rows: 152 h, 86%, 72% used by the POD', () => {
  const m = model({
    pods: [pod('a'), pod('b')],
    memberships: [
      { podId: 'a', employeeId: '1' },
      { podId: 'a', employeeId: '2' },
    ],
    employees: [emp('1'), emp('2')],
    items: [item('A-1', 'a'), item('B-1', 'b')],
    people: [
      { id: '1', logged: 70, work: 10, issues: [{ key: 'A-1', hours: 60 }, { key: 'B-1', hours: 10 }] },
      { id: '2', logged: 60, work: 9, issues: [{ key: 'A-1', hours: 50 }, { key: 'B-1', hours: 10 }] },
    ],
  });

  const d = capacity(m).pods.a.dedicated;
  const kpis = closedKpis(m.team.internal.periodRows);

  assert.equal(d.people, 2);
  assert.equal(d.capacityHours, 152);
  assert.equal(d.utilization, 86); // 130 ÷ 152
  assert.equal(d.utilization, kpis.utilization);
  assert.equal(d.homeEffort, 110);
  assert.equal(d.elsewhereEffort, 20);
  assert.equal(d.homeShare, 72); // 110 ÷ 152
});

test('a Shared person is counted once: in the pool and the organization, in no POD\'s dedicated capacity', () => {
  const m = model({
    pods: [pod('a'), pod('b'), pod('c')],
    memberships: [
      { podId: 'a', employeeId: 's' },
      { podId: 'b', employeeId: 's' },
      { podId: 'c', employeeId: 's' },
      { podId: 'a', employeeId: '1' },
    ],
    employees: [emp('s', 'Frontend'), emp('1'), emp('u')],
    people: [
      { id: 's', logged: 70, work: 10 },
      { id: '1', logged: 60, work: 10 },
      { id: 'u', logged: 40, work: 5 },
    ],
  });

  const c = capacity(m);

  assert.equal(c.organization.capacityHours, 200);
  assert.equal(c.pool.people, 1);
  assert.equal(c.pool.capacityHours, 80);
  assert.equal(c.pods.a.dedicated.capacityHours, 80);
  assert.equal(c.pods.b.dedicated.capacityHours, 0);
  assert.equal(c.pods.b.dedicated.utilization, null);
  assert.equal(c.unassigned.capacityHours, 40);
});

test('unique headcount: 8 + 7 + 6 members with 3 people in two PODs reads 18', () => {
  const ids = Array.from({ length: 18 }, (_, i) => String(i + 1));
  const memberships = [
    ...ids.slice(0, 8).map((employeeId) => ({ podId: 'a', employeeId })),
    ...ids.slice(8, 15).map((employeeId) => ({ podId: 'b', employeeId })),
    ...ids.slice(15, 18).map((employeeId) => ({ podId: 'c', employeeId })),
    // three people also in a second POD: c reaches 6
    ...ids.slice(0, 3).map((employeeId) => ({ podId: 'c', employeeId })),
  ];
  const h = headcount({ pods: [pod('a'), pod('b'), pod('c')], memberships, employees: ids.map((id) => emp(id)) });

  assert.equal(memberships.filter((m) => m.podId === 'c').length, 6);
  assert.equal(h.uniqueMembers, 18);
  assert.equal(h.shared, 3);
  assert.equal(h.dedicated, 15);
  assert.equal(h.activePods, 3);
});

test('a membership in an inactive POD does not make a person Shared', () => {
  const h = headcount({
    pods: [pod('a'), pod('x', false)],
    memberships: [
      { podId: 'a', employeeId: '1' },
      { podId: 'x', employeeId: '1' },
    ],
    employees: [emp('1')],
  });

  assert.equal(h.dedicated, 1);
  assert.equal(h.shared, 0);
});

test('delivery: in points when points are committed, else in issues; nothing committed gives null', () => {
  const pods = [pod('a'), pod('b'), pod('c')];
  const items = [
    item('A-1', 'a', { storyPoints: 5, status: 'Done' }),
    item('A-2', 'a', { storyPoints: 3 }),
    item('A-3', 'a', { storyPoints: 2, status: 'Done' }),
    ...Array.from({ length: 20 }, (_, i) => item(`B-${i}`, 'b', { status: i < 15 ? 'Done' : 'In Progress' })),
    item('C-1', 'c', { committed: false }),
  ];
  const m = model({ pods, memberships: [], employees: [], items });

  assert.deepEqual(
    [delivery(m, 'a').unit, delivery(m, 'a').committed, delivery(m, 'a').done, delivery(m, 'a').commitment],
    ['points', 10, 7, 70],
  );
  assert.deepEqual([delivery(m, 'b').unit, delivery(m, 'b').commitment], ['issues', 75]);
  assert.equal(delivery(m, 'b').carriedOver, 5);
  assert.equal(delivery(m, 'c').commitment, null);
});

test('non-member effort counts toward the POD that owns the item, and stays after the member is removed', () => {
  const base = {
    pods: [pod('a'), pod('b')],
    employees: [emp('1'), emp('2'), emp('3', 'Frontend')],
    items: [item('A-1', 'a'), item('B-1', 'b')],
    people: [
      { id: '1', issues: [{ key: 'A-1', hours: 30 }] },
      { id: '2', issues: [{ key: 'A-1', hours: 12 }] },
      { id: '3', issues: [{ key: 'A-1', hours: 8 }, { key: 'B-1', hours: 4 }] },
    ],
  };
  const withMember = podEffort(
    model({
      ...base,
      memberships: [
        { podId: 'a', employeeId: '1' },
        { podId: 'a', employeeId: '2' },
        { podId: 'a', employeeId: '3' },
        { podId: 'b', employeeId: '3' },
      ],
    }),
    'a',
  );

  assert.deepEqual([withMember.attributed, withMember.dedicated, withMember.shared, withMember.nonMember], [50, 42, 8, 0]);

  const removed = podEffort(model({ ...base, memberships: [{ podId: 'a', employeeId: '1' }, { podId: 'b', employeeId: '3' }] }), 'a');

  assert.deepEqual([removed.attributed, removed.dedicated, removed.shared, removed.nonMember], [50, 30, 0, 20]);
  assert.deepEqual(removed.byPerson.get('3'), { employeeId: '3', here: 8, elsewhere: 4 });
});

test('effort distribution: 40 h of 100 h on Implementation reads 40% of effort; no effort gives null shares', () => {
  const m = model({
    pods: [pod('a'), pod('b')],
    memberships: [{ podId: 'a', employeeId: '1' }],
    employees: [emp('1'), emp('2', 'QA')],
    items: [item('A-1', 'a')],
    effort: [
      ...activityEffort('A-1', '1', 40, 'implementation'),
      ...activityEffort('A-1', '2', 30, 'testing'),
      ...activityEffort('A-1', '1', 20, 'requirements'),
      ...activityEffort('A-1', '2', 10, 'support'),
    ],
  });

  const d = effortDistribution(m, 'a');

  assert.equal(d.total, 100);
  assert.deepEqual(d.types.map((t) => t.hours), [20, 40, 30, 10, 0]);
  assert.deepEqual(d.types.map((t) => t.share), [20, 40, 30, 10, 0]);
  assert.equal(d.types.some((t) => 'utilization' in t), false);

  const empty = effortDistribution(m, 'b');

  assert.equal(empty.total, 0);
  assert.equal(empty.types.every((t) => t.share === null && t.hours === 0), true);
});

test('contribution matrix: QA Implementation hours, non-members under their role, totals on both edges', () => {
  const m = model({
    pods: [pod('a')],
    memberships: [
      { podId: 'a', employeeId: '1' },
      { podId: 'a', employeeId: '2' },
    ],
    employees: [emp('1', 'Backend'), emp('2', 'QA'), emp('3', 'PMG')],
    items: [item('A-1', 'a'), item('A-2', 'a', { type: 'Bug' })],
    effort: [
      ...activityEffort('A-1', '1', 30, 'implementation'),
      ...activityEffort('A-1', '1', 5, 'requirements'),
      ...activityEffort('A-1', '2', 6, 'implementation'),
      ...activityEffort('A-2', '2', 12, 'testing'),
      ...activityEffort('A-1', '3', 4, 'requirements'),
      ...activityEffort('A-2', '3', 2, 'testing'),
    ],
  });

  const c = contributionMatrix(m, 'a');
  const row = (role) => c.rows.find((r) => r.role === role);

  assert.equal(row('QA').cells.implementation, 6);
  assert.equal(row('QA').total, 18);
  assert.deepEqual(row('PMG').cells, { requirements: 4, implementation: 0, testing: 2, support: 0, other: 0 });
  assert.deepEqual(c.totals, { requirements: 9, implementation: 36, testing: 14, support: 0, other: 0 });
  assert.equal(c.total, 59);
});

test('status, stale (Pulse rule: idle above 2 days), overdue, bottlenecks (PhaseDwell) and quality', () => {
  const m = model({
    pods: [pod('a')],
    memberships: [],
    employees: [emp('1')],
    items: [
      item('A-1', 'a', { idleDays: 3, assigneeId: '1' }),
      item('A-2', 'a', { idleDays: 2 }),
      item('A-3', 'a', { status: 'Blocked', statusName: 'Blocked', waiting: true, blocked: true, blockedReason: 'Env', phaseDays: { dev: 1, review: 0, qa: 0, blocked: 4 } }),
      item('A-4', 'a', { status: 'In Review', statusName: 'In Review', stints: [{ phase: 'dev', days: 2 }, { phase: 'review', days: 5 }] }),
      item('A-5', 'a', { dueDate: '2026-09-10' }),
      item('A-6', 'a', { type: 'Bug', status: 'Done', environment: 'Production', severity: 'High', stints: [{ phase: 'dev', days: 2 }] }),
    ],
  });

  assert.deepEqual(statusDistribution(m, 'a').filter((s) => s.count).map((s) => [s.status, s.count]), [
    ['In Progress', 3],
    ['In Review', 1],
    ['Blocked', 1],
    ['Done', 1],
  ]);

  const sb = staleBlocked(m, 'a');

  assert.deepEqual(sb.stale.map((r) => r.key), ['A-1']);
  assert.deepEqual(sb.blocked.map((r) => r.key), ['A-3']);
  assert.deepEqual(sb.overdue.map((r) => r.key), ['A-5']);

  const b = bottlenecks(m, 'a', 'S43');

  assert.equal(b.period.short, 'S43');
  assert.equal(b.averages.n, 1);
  assert.equal(b.averages.phases.dev.days, 2);
  assert.deepEqual(b.stalled.items.map((s) => [s.key, s.flag, s.severity]), [['A-4', 'Review wait', 'High']]);

  const q = quality(m, 'a');

  assert.deepEqual([q.bugs, q.productionBugs, q.openProductionBugs, q.bySeverity.High], [1, 1, 0, 1]);
});

// ---------------------------------------------------------------------------------------------------------------
// Over the adapter and the seed

const ACTIVE = 's:S43';
const KEYS = ['s:S42', 'm:2026-09', 'r:8.2', ACTIVE];

function seeded(key) {
  const { pods, memberships } = seed();
  const team = teamFor(key, [], { activeSprint: ACTIVE, sprints: key.startsWith('r:') ? [{ key: 's:S42' }, { key: ACTIVE }] : [] });

  return { pods, memberships, employees: seedEmployees(), team };
}

test('reconciliation identities of decision 6, for every POD in sprint, month and release keys', () => {
  for (const key of KEYS) {
    const m = seeded(key);
    const byOwner = effortByOwner(m);
    const allIssueHours = m.team.internal.periodPeople.flatMap((p) => p.breakdown.issues).reduce((s, i) => s + i.hours, 0);
    const cap = capacity(m);

    assert.ok(byOwner.total > 0, `${key} has effort`);
    near(Object.values(byOwner.pods).reduce((s, v) => s + v, 0) + byOwner.unmapped, byOwner.total, `${key} PODs + Unmapped`);
    near(byOwner.total, allIssueHours, `${key} total = Σ breakdown issue hours`);
    assert.ok(byOwner.unmapped > 0, `${key} has Unmapped work`);

    for (const p of m.team.internal.periodPeople) {
      const b = p.breakdown;
      near(b.issues.reduce((s, i) => s + i.hours, 0) - b.cappedHours + b.otherHours, b.current.loggedHours, `${key} ${p.id} breakdown`);
    }

    for (const podId of ['rum', 'logs', 'net']) {
      const e = podEffort(m, podId);
      const dist = effortDistribution(m, podId);
      const matrix = contributionMatrix(m, podId);

      near(e.dedicated + e.shared + e.nonMember, e.attributed, `${key} ${podId} split`);
      near(e.attributed, byOwner.pods[podId], `${key} ${podId} attributed`);
      near(dist.total, e.attributed, `${key} ${podId} distribution`);
      near(matrix.total, e.attributed, `${key} ${podId} matrix`);

      for (const t of dist.types) {
        near(matrix.totals[t.key], t.hours, `${key} ${podId} ${t.key} column`);
      }
    }

    near(
      Object.values(cap.pods).reduce((s, p) => s + p.dedicated.capacityHours, 0) + cap.pool.capacityHours + cap.unassigned.capacityHours,
      cap.organization.capacityHours,
      `${key} capacity`,
    );
  }
});

test('the seed: 3 active PODs, 20 unique members, the members\' live load only in the live sprint', () => {
  const m = seeded(ACTIVE);
  const h = headcount(m);

  assert.equal(h.activePods, 3);
  assert.equal(h.uniqueMembers, 20);
  assert.equal(h.unassigned, 1);

  const load = memberLoad(m, 'logs');

  assert.deepEqual(load.overloaded.map((r) => r.id), ['e12']);
  assert.equal(memberLoad(seeded('s:S42'), 'logs'), null);

  const work = podOpenWork(m, 'rum');

  assert.equal(work.unassignedHours, 128); // scenario 7
  assert.equal(podOpenWork(seeded('s:S42'), 'rum'), null);
  assert.ok(podOpenWork(m, 'net').unestimated >= 1);
});

test('no FTE, allocation or POD-level utilization field', () => {
  const m = seeded('s:S42');
  const text = JSON.stringify({
    capacity: capacity(m),
    effort: ['rum', 'logs', 'net'].map((id) => ({ ...podEffort(m, id), byPerson: [...podEffort(m, id).byPerson.values()] })),
    delivery: delivery(m, 'rum'),
  });

  assert.equal(/"fte"|allocation/i.test(text), false);

  const c = capacity(m);

  for (const p of Object.values(c.pods)) {
    assert.deepEqual(Object.keys(p), ['dedicated']);
  }
});

test('podMetrics.js holds no working-days, band or threshold arithmetic of its own', () => {
  const source = readFileSync(new URL('../src/modules/utilization/pods/podMetrics.js', import.meta.url), 'utf8');

  for (const pattern of [/workingDays/, /dayHours/, /\bfocus\b/, /DEMO_BANDS|BAND_TONES|bandOf/, /STALE_DAYS|WAIT_DAYS/, /availableHours/, /allocation/i, /\* 8\b|\b8 \*/]) {
    assert.equal(pattern.test(source), false, `found ${pattern}`);
  }
});
