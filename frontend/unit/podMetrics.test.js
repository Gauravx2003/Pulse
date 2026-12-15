import { test } from 'node:test';
import assert from 'node:assert/strict';
import {
  availableHours,
  bandOf,
  bottlenecks,
  DEMO_BANDS,
  contributionMatrix,
  effortDistribution,
  heatmapRows,
  memberRows,
  overview,
  podSummary,
  quality,
  ratio,
  sharedResources,
  staleBlocked,
  statusDistribution,
} from '../src/modules/utilization/pods/podMetrics.js';
import { generatePeriod, seed, seedEmployees } from '../src/modules/utilization/pods/podMock.js';

// Ten working days (two weeks), so available hours are 80 per person at 8 h a day.
const DAYS = ['2026-09-07', '2026-09-08', '2026-09-09', '2026-09-10', '2026-09-11', '2026-09-14', '2026-09-15', '2026-09-16', '2026-09-17', '2026-09-18'];

function emp(id, role = 'Backend') {
  return { id, name: `Person ${id}`, role, dailyHours: 8 };
}

function pod(id, active = true) {
  return { id, code: id.toUpperCase(), name: `Pod ${id}`, leadId: null, active, jira: { projects: [], components: [] } };
}

function item(key, podId, extra = {}) {
  return {
    key,
    podId,
    type: 'Task',
    title: key,
    status: 'In Progress',
    committed: false,
    remainingHours: 0,
    assigneeId: null,
    phaseDays: { dev: 0, review: 0, qa: 0, blocked: 0 },
    idleDays: 0,
    blocked: false,
    blockedReason: null,
    productionBug: false,
    severity: null,
    ...extra,
  };
}

/** Effort entries that add up to `total` hours for one person on one item, spread over the days. */
function effortOf(itemKey, employeeId, total, days = DAYS) {
  const per = total / days.length;
  return days.map((date) => ({ itemKey, employeeId, date, hours: per }));
}

function period(extra = {}) {
  return { kind: 'sprint', workingDays: DAYS, leave: [], items: [], effort: [], ...extra };
}

test('ratio gives null for a zero denominator', () => {
  assert.equal(ratio(5, 0), null);
  assert.equal(ratio(null, 5), null);
  assert.equal(ratio(3, 4), 0.75);
});

test('capacity from allocation: 80 h at 100% and 25% gives 100 h and FTE 1.25', () => {
  const model = {
    pods: [pod('a')],
    memberships: [
      { podId: 'a', employeeId: '1', allocation: 100 },
      { podId: 'a', employeeId: '2', allocation: 25 },
    ],
    employees: [emp('1'), emp('2')],
    period: period(),
  };

  const s = podSummary(model, 'a');
  assert.equal(s.capacity, 100);
  assert.equal(s.fte, 1.25);
});

test('overall utilization is 83% (totals), not the 70% mean of 90% and 50%', () => {
  // POD A: 100 h capacity (1.25 FTE of 80 h), 90 h effort. POD B: 20 h capacity (25% of 80 h), 10 h effort.
  const model = {
    pods: [pod('a'), pod('b')],
    memberships: [
      { podId: 'a', employeeId: '1', allocation: 100 },
      { podId: 'a', employeeId: '2', allocation: 25 },
      { podId: 'b', employeeId: '3', allocation: 25 },
    ],
    employees: [emp('1'), emp('2'), emp('3')],
    period: period({
      items: [item('A-1', 'a'), item('B-1', 'b')],
      effort: [...effortOf('A-1', '1', 90), ...effortOf('B-1', '3', 10)],
    }),
  };

  assert.equal(Math.round(podSummary(model, 'a').utilization), 90);
  assert.equal(Math.round(podSummary(model, 'b').utilization), 50);
  assert.equal(Math.round(overview(model).utilization), 83);
});

test('zero capacity gives null utilization and 0 h capacity', () => {
  const model = { pods: [pod('a')], memberships: [], employees: [], period: period() };
  const s = podSummary(model, 'a');

  assert.equal(s.capacity, 0);
  assert.equal(s.utilization, null);
  assert.equal(overview(model).utilization, null);
});

test('unique headcount: 8 + 7 + 6 members with 3 shared reads 18', () => {
  const ids = Array.from({ length: 18 }, (_, i) => String(i + 1));
  // a: 1–8; b: 9–15; c: 16–18 plus 1, 2, 9 (the three shared people)
  const groups = { a: ids.slice(0, 8), b: ids.slice(8, 15), c: [...ids.slice(15), '1', '2', '9'] };
  const memberships = Object.entries(groups).flatMap(([podId, list]) => list.map((employeeId) => ({ podId, employeeId, allocation: 50 })));
  const model = { pods: [pod('a'), pod('b'), pod('c')], memberships, employees: ids.map((id) => emp(id)), period: period() };

  assert.deepEqual(Object.values(groups).map((g) => g.length), [8, 7, 6]);
  assert.equal(overview(model).uniqueMembers, 18);
  assert.equal(overview(model).activePods, 3);
});

test('inactive PODs are left out of the overview totals', () => {
  const model = {
    pods: [pod('a'), pod('b', false)],
    memberships: [
      { podId: 'a', employeeId: '1', allocation: 100 },
      { podId: 'b', employeeId: '2', allocation: 100 },
    ],
    employees: [emp('1'), emp('2')],
    period: period(),
  };

  const o = overview(model);
  assert.equal(o.activePods, 1);
  assert.equal(o.uniqueMembers, 1);
  assert.equal(o.capacity, 80);
});

test('completion: 15 of 20 committed Done gives 75%; nothing committed gives null', () => {
  const items = Array.from({ length: 22 }, (_, i) =>
    item(`A-${i}`, 'a', { committed: i < 20, status: i < 15 || i === 21 ? 'Done' : 'In Progress', remainingHours: 2 }),
  );
  const model = { pods: [pod('a'), pod('b')], memberships: [], employees: [], period: period({ items }) };
  const s = podSummary(model, 'a');

  assert.equal(s.committed, 20);
  assert.equal(s.completed, 15);
  assert.equal(s.completion, 75);
  assert.equal(s.remaining, 6 * 2); // remaining hours of the 6 items not Done (A-15 … A-20)
  assert.equal(podSummary(model, 'b').completion, null);
  assert.equal(overview(model).completion, 75);
});

test('effort from a non-member counts toward the POD that owns the item', () => {
  const model = {
    pods: [pod('a'), pod('b')],
    memberships: [{ podId: 'a', employeeId: '1', allocation: 100 }],
    employees: [emp('1'), emp('2')],
    period: period({
      items: [item('A-1', 'a'), item('B-1', 'b')],
      effort: [...effortOf('A-1', '1', 40), ...effortOf('A-1', '2', 10), ...effortOf('B-1', '1', 5)],
    }),
  };

  const a = podSummary(model, 'a');
  assert.equal(a.effort, 50);
  assert.equal(a.memberEffort, 40);
  assert.equal(a.nonMemberEffort, 10);
  assert.equal(podSummary(model, 'b').effort, 5);
});

test('shared resources: 120 h on 100 h available reads 120% with Overloaded', () => {
  // 12.5 working days are not possible, so use 10 h days: 10 days × 10 h = 100 h available.
  const e = { ...emp('1', 'Frontend'), dailyHours: 10 };
  const model = {
    pods: [pod('a'), pod('b')],
    memberships: [
      { podId: 'a', employeeId: '1', allocation: 50 },
      { podId: 'b', employeeId: '1', allocation: 50 },
      { podId: 'a', employeeId: '2', allocation: 100 },
    ],
    employees: [e, emp('2')],
    period: period({
      items: [item('A-1', 'a'), item('B-1', 'b')],
      effort: [...effortOf('A-1', '1', 70), ...effortOf('B-1', '1', 50)],
    }),
  };

  const rows = sharedResources(model);
  assert.equal(rows.length, 1);
  const [r] = rows;
  assert.equal(r.utilization, 120);
  assert.equal(r.overloaded, true);
  assert.equal(r.overallocated, false);
  assert.deepEqual(
    r.pods.map((p) => [p.podId, p.allocatedHours, p.actualHours, p.variance]),
    [
      ['a', 50, 70, 20],
      ['b', 50, 50, 0],
    ],
  );
});

test('shared resources: planned above 100% is Overallocated', () => {
  const model = {
    pods: [pod('a'), pod('b')],
    memberships: [
      { podId: 'a', employeeId: '1', allocation: 60 },
      { podId: 'b', employeeId: '1', allocation: 50 },
    ],
    employees: [emp('1')],
    period: period(),
  };

  const [r] = sharedResources(model);
  assert.equal(r.totalAllocation, 110);
  assert.equal(r.overallocated, true);
  assert.equal(r.overloaded, false);
});

test('leave is left out of capacity and shows as a Leave cell', () => {
  const e = emp('1');
  const model = {
    pods: [pod('a')],
    memberships: [{ podId: 'a', employeeId: '1', allocation: 50 }],
    employees: [e],
    period: period({
      leave: [{ employeeId: '1', date: DAYS[2] }],
      items: [item('A-1', 'a')],
      effort: [{ itemKey: 'A-1', employeeId: '1', date: DAYS[0], hours: 4 }],
    }),
  };

  assert.equal(availableHours(e, model.period), 72);
  assert.equal(podSummary(model, 'a').capacity, 36);

  const { days, rows } = heatmapRows(model, 'a');
  assert.equal(days.length, 10);
  assert.deepEqual(rows[0].cells[2], { label: 'Leave' });
  assert.equal(rows[0].cells[0].value, 100); // 4 h ÷ (8 h × 50%)
  assert.equal(rows[0].cells[1].value, 0);
  assert.equal(rows[0].avg, Math.round((4 / 36) * 100));
});

test('a release heatmap has one column per ISO week', () => {
  const model = {
    pods: [pod('a')],
    memberships: [{ podId: 'a', employeeId: '1', allocation: 100 }],
    employees: [emp('1')],
    period: period({ kind: 'release', leave: DAYS.slice(0, 5).map((date) => ({ employeeId: '1', date })) }),
  };

  const { days, rows } = heatmapRows(model, 'a');
  assert.equal(days.length, 2);
  assert.deepEqual(rows[0].cells[0], { label: 'Leave' });
  assert.equal(rows[0].cells[1].value, 0);
});

test('band edges: 100 is At capacity, 100.1 is Over', () => {
  assert.equal(bandOf(100).label, 'At capacity');
  assert.equal(bandOf(100.1).label, 'Over');
  assert.equal(bandOf(59.9).label, 'Under');
  assert.equal(bandOf(60).label, 'Healthy');
  assert.equal(bandOf(85).label, 'At capacity');
  assert.equal(bandOf(120).label, 'Over');
  assert.equal(bandOf(120.1).label, 'Critical');
  assert.equal(bandOf(null), null);
  assert.deepEqual(DEMO_BANDS.map((b) => b.tone), ['info', 'ok', 'accent', 'warn', 'danger']);
});

test('function breakdown, members, status, bottlenecks, stale/blocked and quality', () => {
  const model = {
    pods: [pod('a')],
    memberships: [
      { podId: 'a', employeeId: 'z', allocation: 100 },
      { podId: 'a', employeeId: 'y', allocation: 50 },
    ],
    employees: [{ ...emp('z', 'QA'), name: 'Zed' }, { ...emp('y', 'Frontend'), name: 'Amy' }],
    period: period({
      items: [
        item('A-1', 'a', { status: 'Done', phaseDays: { dev: 2, review: 1, qa: 1, blocked: 0 } }),
        item('A-2', 'a', { status: 'In Review', assigneeId: 'y', phaseDays: { dev: 1, review: 4, qa: 0, blocked: 0 } }),
        item('A-3', 'a', { status: 'In QA', phaseDays: { dev: 1, review: 1, qa: 1, blocked: 0 } }),
        item('A-4', 'a', { status: 'Blocked', blocked: true, blockedReason: 'Waiting', idleDays: 5 }),
        item('A-5', 'a', { type: 'Bug', productionBug: true, severity: 'High' }),
      ],
      effort: [...effortOf('A-1', 'z', 40), ...effortOf('A-2', 'y', 20)],
    }),
  };

  assert.deepEqual(memberRows(model, 'a').map((r) => r.name), ['Amy', 'Zed']);

  const dist = statusDistribution(model, 'a');
  assert.equal(dist.find((d) => d.status === 'Blocked').count, 1);
  assert.equal(dist.reduce((s, d) => s + d.count, 0), 5);

  const b = bottlenecks(model, 'a', 'S43');
  assert.equal(b.period.short, 'S43');
  assert.equal(b.averages.n, 1);
  assert.equal(b.averages.phases.dev.days, 2);
  assert.equal(b.stalled.total, 1);
  assert.deepEqual(b.stalled.items[0], {
    key: 'A-2',
    summary: 'A-2',
    assignee: 'Amy',
    phase: 'review',
    flag: 'Review wait',
    days: 4,
    severity: 'High',
  });

  const sb = staleBlocked(model, 'a');
  assert.deepEqual(sb.blocked.map((i) => i.key), ['A-4']);
  assert.deepEqual(sb.stale.map((i) => i.key), ['A-4']);

  const q = quality(model, 'a');
  assert.equal(q.productionBugs, 1);
  assert.equal(q.bySeverity.High, 1);
});

test('on the seeded data: profiles hold and nothing is NaN', () => {
  const s = seed();
  const model = { ...s, employees: seedEmployees(), period: generatePeriod('s:S43', seedEmployees()) };
  const sums = Object.fromEntries(s.pods.map((p) => [p.id, podSummary(model, p.id)]));

  assert.ok(sums.net.utilization < sums.rum.utilization, 'Network is the least utilized');
  assert.ok(sums.logs.blocked >= 2);

  const shared = sharedResources(model);
  const frontend = s.employees.filter((e) => e.role === 'Frontend').map((e) => e.id);
  assert.ok(frontend.every((id) => shared.some((r) => r.employeeId === id)));
  assert.ok(shared.some((r) => r.overallocated && r.totalAllocation === 110));
  assert.ok(shared.some((r) => r.role === 'Frontend' && r.overloaded));

  const o = overview(model);
  for (const v of Object.values(o)) {
    assert.ok(Number.isFinite(v), `overview figure ${v}`);
  }
});

// ---- Task 8.2: cross-functional effort (design decisions 5 and 11)

/** Effort entries of one activity: `effortOf` with an activity on each entry. */
function activityEffort(itemKey, employeeId, total, activity) {
  return effortOf(itemKey, employeeId, total).map((e) => ({ ...e, activity }));
}

test('effort distribution: 40 h of 100 h on Implementation reads 40% of effort; no effort gives null shares', () => {
  const model = {
    pods: [pod('a'), pod('b')],
    memberships: [{ podId: 'a', employeeId: '1', allocation: 100 }],
    employees: [emp('1'), emp('2', 'QA')],
    period: period({
      items: [item('A-1', 'a')],
      effort: [
        ...activityEffort('A-1', '1', 40, 'implementation'),
        ...activityEffort('A-1', '2', 30, 'testing'),
        ...activityEffort('A-1', '1', 20, 'requirements'),
        ...activityEffort('A-1', '2', 10, 'support'),
      ],
    }),
  };

  const d = effortDistribution(model, 'a');

  assert.equal(d.total, 100);
  assert.deepEqual(d.types.map((t) => t.label), ['Requirements & Analysis', 'Implementation', 'Testing & Validation', 'Support & Bug Fixes', 'Other Activities']);
  assert.deepEqual(d.types.map((t) => t.hours), [20, 40, 30, 10, 0]);
  assert.deepEqual(d.types.map((t) => t.share), [20, 40, 30, 10, 0]);
  assert.equal(d.types.some((t) => 'utilization' in t), false);

  const empty = effortDistribution(model, 'b');

  assert.equal(empty.total, 0);
  assert.equal(empty.types.every((t) => t.share === null && t.hours === 0), true);
});

test('an entry without a known activity counts as Other Activities, so the total still reconciles', () => {
  const model = {
    pods: [pod('a')],
    memberships: [],
    employees: [emp('1')],
    period: period({ items: [item('A-1', 'a')], effort: [...effortOf('A-1', '1', 8), ...activityEffort('A-1', '1', 2, 'nope')] }),
  };

  const d = effortDistribution(model, 'a');

  assert.equal(d.types.find((t) => t.key === 'other').hours, 10);
  assert.equal(d.total, 10);
});

test('contribution matrix: QA Implementation hours, non-members under their role, totals on both edges', () => {
  const model = {
    pods: [pod('a')],
    // '3' (PMG) is not a member: their effort still counts, under PMG
    memberships: [
      { podId: 'a', employeeId: '1', allocation: 100 },
      { podId: 'a', employeeId: '2', allocation: 100 },
    ],
    employees: [emp('1', 'Backend'), emp('2', 'QA'), emp('3', 'PMG')],
    period: period({
      items: [item('A-1', 'a'), item('A-2', 'a', { type: 'Bug' })],
      effort: [
        ...activityEffort('A-1', '1', 30, 'implementation'),
        ...activityEffort('A-1', '1', 5, 'requirements'),
        ...activityEffort('A-1', '2', 6, 'implementation'),
        ...activityEffort('A-2', '2', 12, 'testing'),
        ...activityEffort('A-1', '3', 4, 'requirements'),
        ...activityEffort('A-2', '3', 2, 'testing'),
      ],
    }),
  };

  const m = contributionMatrix(model, 'a');
  const row = (role) => m.rows.find((r) => r.role === role);

  assert.deepEqual(m.rows.map((r) => r.role), ['PMG', 'Backend', 'Frontend', 'QA']);
  assert.equal(row('QA').cells.implementation, 6);
  assert.equal(row('QA').total, 18);
  assert.deepEqual(row('PMG').cells, { requirements: 4, implementation: 0, testing: 2, support: 0, other: 0 });
  assert.equal(row('Frontend').total, 0);
  assert.deepEqual(m.totals, { requirements: 9, implementation: 36, testing: 14, support: 0, other: 0 });
  assert.equal(m.total, 59);
  assert.equal(m.total, podSummary(model, 'a').effort);
});

/** Hours compare to the cent: every figure is rounded to two decimals. */
function near(actual, expected, message) {
  assert.ok(Math.abs(actual - expected) < 0.011, `${message}: ${actual} vs ${expected}`);
}

test('reconciliation: every breakdown equals the POD and member totals, for every POD and period kind', () => {
  const { employees, pods, memberships } = seed();

  for (const key of ['s:S43', 'm:2026-09', 'r:8.2']) {
    const model = { employees, pods, memberships, period: generatePeriod(key, employees) };
    let podTotal = 0;

    for (const p of pods) {
      const where = `${key} ${p.id}`;
      const effort = podSummary(model, p.id).effort;
      const dist = effortDistribution(model, p.id);
      const matrix = contributionMatrix(model, p.id);
      const podKeys = new Set(model.period.items.filter((i) => i.podId === p.id).map((i) => i.key));
      const roleOf = new Map(employees.map((e) => [e.id, e.role]));
      // effort on the POD's items by the contributor's primary role, summed straight from the entries
      const byRole = (role) =>
        model.period.effort.filter((e) => podKeys.has(e.itemKey) && roleOf.get(e.employeeId) === role).reduce((s, e) => s + e.hours, 0);

      podTotal += effort;

      // the two breakdowns each total the POD's consumed effort
      near(dist.total, effort, `${where} distribution total`);
      near(dist.types.reduce((s, t) => s + t.hours, 0), effort, `${where} distribution sum`);
      near(matrix.total, effort, `${where} matrix total`);
      near(dist.types.reduce((s, t) => s + (t.share ?? 0), 0), 100, `${where} shares`);

      // the matrix's columns are the distribution and its rows the effort by primary role
      for (const t of dist.types) {
        near(matrix.totals[t.key], t.hours, `${where} column ${t.key}`);
        near(matrix.rows.reduce((s, r) => s + r.cells[t.key], 0), t.hours, `${where} column sum ${t.key}`);
      }

      for (const r of matrix.rows) {
        near(Object.values(r.cells).reduce((s, h) => s + h, 0), r.total, `${where} row ${r.role}`);
        near(r.total, byRole(r.role), `${where} row vs role ${r.role}`);
      }

      // a member's hours across work types sum to their effort in the POD

      for (const m of memberRows(model, p.id)) {
        const byType = {};

        for (const e of model.period.effort) {
          if (e.employeeId === m.employeeId && podKeys.has(e.itemKey)) {
            byType[e.activity] = (byType[e.activity] ?? 0) + e.hours;
          }
        }

        near(Object.values(byType).reduce((s, h) => s + h, 0), m.effort, `${where} member ${m.employeeId}`);
      }
    }

    // nothing counted twice across PODs: the PODs' effort is the period's effort
    near(podTotal, model.period.effort.reduce((s, e) => s + e.hours, 0), `${key} all PODs`);
  }
});
