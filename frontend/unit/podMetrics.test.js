import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import {
  availableForMore,
  bottlenecks,
  capacity,
  contributionMatrix,
  delivery,
  effortByOwner,
  effortDistribution,
  headcount,
  memberDetail,
  memberHeatmap,
  membersBySprint,
  memberTable,
  memberLoad,
  podEffort,
  podOpenWork,
  podRow,
  quality,
  ratio,
  staleBlocked,
  statusDistribution,
  unassignedWork,
} from '../src/modules/utilization/pods/podMetrics.js';
import { closedKpis, teamFor, utilizationBySprint } from '../src/modules/utilization/pods/podTeamAdapter.js';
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

test('overview (11.1): available for more work, unassigned work and the POD comparison row', () => {
  const m = seeded(ACTIVE);
  const available = availableForMore(m);
  const ids = available.map((p) => p.employeeId);

  // liveKpis.underUtilized over everyone: below 60%, never onboarding; sorted by name
  assert.deepEqual(new Set(ids), new Set(m.team.kpis.underUtilized.map((b) => b.id)));
  assert.ok(ids.includes('e04') && ids.includes('e05')); // scenario 1 (20%) and employee A (33%)
  assert.equal(ids.includes('e10'), false); // employee B (70%)
  assert.equal(ids.includes('e14'), false); // onboarding
  assert.deepEqual(available.map((p) => p.name), [...available.map((p) => p.name)].sort((a, b) => a.localeCompare(b)));

  const e04 = available.find((p) => p.employeeId === 'e04');

  assert.equal(e04.utilization, 20);
  assert.equal(e04.freeHours, 24); // 30 h left − 6 h remaining
  assert.ok(e04.pods.some((p) => p.podId === 'rum'));

  const tickets = unassignedWork(m);

  assert.equal(tickets.length, m.team.unassigned.items.filter((i) => i.status !== 'Done').length);
  assert.ok(tickets.some((t) => t.podId === null)); // Unmapped work
  assert.ok(tickets.some((t) => !t.estimated)); // scenario 9
  assert.equal(
    tickets.filter((t) => t.podId === 'rum').reduce((s, t) => s + t.remainingHours, 0),
    podOpenWork(m, 'rum').unassignedHours,
  );

  const row = podRow(m, 'rum');

  assert.equal(row.dedicated + row.shared, row.members);
  assert.equal(row.unassignedHours, 128);
  assert.equal(row.attributed, podEffort(m, 'rum').attributed);
  assert.equal(row.blocked, staleBlocked(m, 'rum').blocked.length);
  assert.equal('utilization' in row || 'fte' in row || 'capacity' in row, false);

  // outside the live sprint: no forecast list; a closed period has no unassigned queue either
  const closed = seeded('s:S42');

  assert.equal(availableForMore(closed), null);
  assert.equal(unassignedWork(closed), null);
  assert.equal(podRow(closed, 'rum').remainingHours, null);
});

test('detail (11.3): member table, heatmap rows and a release by sprint over the members, one forecast per person', () => {
  const m = seeded(ACTIVE);

  for (const podId of ['rum', 'logs', 'net']) {
    const rows = memberTable(m, podId);
    const members = rows.filter((r) => !r.contributor).map((r) => r.employeeId);

    assert.deepEqual(new Set(members), new Set(m.memberships.filter((x) => x.podId === podId).map((x) => x.employeeId)));
    assert.deepEqual(rows.map((r) => r.name), [...rows.map((r) => r.name)].sort((a, b) => a.localeCompare(b)));
    // the effort split sums to the POD's attributed effort: members plus contributors
    assert.equal(Math.round(rows.reduce((s, r) => s + r.effortHere, 0) * 100) / 100, podEffort(m, podId).attributed);

    for (const r of rows.filter((x) => x.contributor)) {
      assert.ok(r.effortHere > 0);
    }
  }

  // scenario 8: a Logs member's effort on NET items makes them a NET contributor (Sprint 42: the live sprint's first
  // days have no non-member effort)
  const net42 = memberTable(seeded('s:S42'), 'net').filter((r) => r.contributor);

  assert.deepEqual(net42.map((r) => r.employeeId), ['e06']);
  assert.equal(net42[0].kind, 'Dedicated'); // Dedicated in Logs

  // scenario 3: one forecast and one heatmap row for e12, the same in every POD
  const e12 = ['rum', 'logs', 'net'].map((id) => memberTable(m, id).find((r) => r.employeeId === 'e12'));
  const heat = ['rum', 'logs', 'net'].map((id) => memberHeatmap(m, id).rows.find((r) => r.id === 'e12'));

  assert.equal(e12[0].person.utilization, 120);
  assert.equal(e12[0].kind, 'Shared');
  assert.equal(e12[0].freeHours, -6);
  assert.deepEqual(e12[1].person, e12[0].person);
  assert.deepEqual(e12[2].person, e12[0].person);
  assert.deepEqual(heat[1], heat[0]);
  assert.deepEqual(heat[2], heat[0]);
  assert.deepEqual(heat[0].cells.filter((c) => c.kind === 'planned').map((c) => c.value), [120, 120, 120, 120, 120]);

  // closed: no free hours; release: no heatmap, utilization by sprint over the members only
  assert.equal(memberTable(seeded('s:S42'), 'rum')[0].freeHours, null);
  assert.deepEqual(membersBySprint(m, 'rum'), []);

  const release = seeded('r:8.2');
  const rumIds = new Set(release.memberships.filter((x) => x.podId === 'rum').map((x) => x.employeeId));

  assert.equal(memberHeatmap(release, 'rum'), null);
  assert.deepEqual(
    membersBySprint(release, 'rum'),
    utilizationBySprint(
      [{ key: 's:S42', short: 's:S42' }, { key: ACTIVE, short: ACTIVE }],
      release.employees.filter((e) => rumIds.has(e.id)),
      undefined,
      { activeSprint: ACTIVE },
    ),
  );
});

test('member drawer (11.4): the scenario 3 forecast by owning POD, the unestimated count, contribution and contributed-not-assigned', () => {
  const m = seeded(ACTIVE);
  const d = memberDetail(m, 'e12');

  // People's forecast, as is: 5 days × 6 h = 30 h, 36 h remaining → 120%
  assert.equal(d.forecast, m.team.people.find((p) => p.id === 'e12').forecast);
  assert.equal(d.forecast.capacityDays, 5);
  assert.equal(d.forecast.capacityHoursLeft, 30);
  assert.equal(d.forecast.remainingHours, 36);
  assert.equal(d.forecast.util, 120);
  assert.deepEqual(
    d.byPod.map((r) => [r.podId, r.hours]),
    [['logs', 18], ['net', 12], ['rum', 6]],
  );
  assert.equal(d.forecastIssues.length, d.forecast.issues.length);
  assert.equal(d.kind, 'Shared');

  // scenario 9: a member with an unestimated open issue
  assert.equal(memberDetail(m, 'e16').unestimated, 1);
  assert.equal(d.unestimated, 0);

  // scenario 10: excluded leave days come with the forecast
  assert.equal(memberDetail(m, 'e17').forecast.excluded.length, 2);

  // onboarding: no forecast
  assert.equal(memberDetail(m, 'e14').forecast, null);

  // contribution reconciles: by POD = the person's issue hours, by activity = their effort
  const closed = seeded('s:S42');
  const e06 = memberDetail(closed, 'e06');
  const people = closed.team.internal.periodPeople.find((p) => p.id === 'e06');
  const issueTotal = (people.breakdown?.issues ?? []).reduce((s, i) => s + i.hours, 0);

  assert.equal(Math.round(e06.contributionByPod.reduce((s, r) => s + r.hours, 0) * 100) / 100, Math.round(issueTotal * 100) / 100);
  assert.ok(e06.contributionByPod.some((r) => r.podId === 'net')); // scenario 8: effort on NET items
  assert.equal(Math.round(e06.contributionByActivity.reduce((s, r) => s + r.hours, 0) * 100) / 100, e06.effortTotal);
  assert.equal(e06.forecast, null);

  // contributed, not assigned: never their own tickets
  const items = new Map(closed.team.internal.period.items.map((it) => [it.key, it]));

  assert.ok(e06.contributedNotAssigned.length > 0);

  for (const t of e06.contributedNotAssigned) {
    assert.notEqual(items.get(t.key).assigneeId, 'e06');
  }

  for (const t of e06.completed) {
    assert.equal(items.get(t.key).assigneeId, 'e06');
    assert.equal(items.get(t.key).status, 'Done');
  }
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
