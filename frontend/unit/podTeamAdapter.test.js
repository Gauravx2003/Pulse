import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import {
  NO_CAPACITY,
  NO_FIT_OPTIONS,
  RULES,
  band,
  bottleneck,
  capacityFit,
  closedKpis,
  dayUtilization,
  flags,
  forecastOf,
  heatmapRow,
  liveKpis,
  liveMetrics,
  plannedMetrics,
  podRebalance,
  rebalance,
  remainingHours,
  sprintFit,
  teamFor,
} from '../src/modules/utilization/pods/podTeamAdapter.js';
import { seed } from '../src/modules/utilization/pods/podMock.js';

const ACTIVE = 's:S43';
const live = () => teamFor(ACTIVE, [], { activeSprint: ACTIVE });

/** Five working days from Monday 2026-08-24 to Friday 2026-08-28. */
const WEEK = ['2026-08-24', '2026-08-25', '2026-08-26', '2026-08-27', '2026-08-28'];
const everyDay = () => true;
const weekday = (d) => ![0, 6].includes(new Date(`${d}T00:00:00Z`).getUTCDay());
const window5 = { today: WEEK[0], sprintWorkEnd: WEEK[4], working: everyDay };

function openIssue(key, remaining, extra = {}) {
  return { key, summary: key, status: 'In Progress', statusName: 'In Progress', remainingHours: remaining, flags: [], ...extra };
}

test('the live response has every field People reads', () => {
  const t = live();

  assert.equal(t.live, true);
  assert.ok(Array.isArray(t.people) && t.people.length === 21);

  for (const p of t.people) {
    for (const field of ['id', 'name', 'title', 'level', 'open', 'stale', 'overdue', 'work', 'capacity', 'utilization', 'band', 'onboarding', 'forecast']) {
      assert.ok(field in p, `people[].${field}`);
    }
  }

  assert.deepEqual(Object.keys(t.heatmap).sort(), ['days', 'rows', 'today']);
  assert.equal(t.heatmap.today, t.demoDate);

  for (const row of t.heatmap.rows) {
    assert.ok(Array.isArray(row.cells) && row.cells.length === t.heatmap.days.length);
    assert.ok('forecast' in row && 'now' in row && 'onboarding' in row);
  }

  for (const field of ['open', 'storyPoints', 'remainingHours', 'items']) {
    assert.ok(field in t.unassigned, `unassigned.${field}`);
  }

  for (const field of ['utilization', 'overloaded', 'underUtilized', 'stale', 'open', 'staleAlert']) {
    assert.ok(field in t.kpis, `kpis.${field}`);
  }

  for (const f of t.people.map((p) => p.forecast).filter(Boolean)) {
    assert.deepEqual(Object.keys(f).sort(), ['capacityDays', 'capacityHoursLeft', 'excluded', 'focus', 'issues', 'remainingHours', 'util']);
  }
});

test('parity: 36 h over 5 days leaves 30 h, util 120, band Over, five planned cells at 120', () => {
  const issues = [openIssue('A', 6), openIssue('B', 18), openIssue('C', 12)];
  const m = liveMetrics(issues, window5, RULES);
  const f = forecastOf(m, issues, [], RULES);

  assert.equal(m.cap, 5);
  assert.equal(m.util, 120);
  assert.deepEqual(m.band, ['warn', 'Over']);
  assert.equal(f.capacityHoursLeft, 30);
  assert.equal(f.remainingHours, 36);

  const load = WEEK.map((date) => ({ date, today: date === WEEK[0], note: null, kind: 'planned' }));
  const cells = heatmapRow(load, null, false, m.util, RULES);

  assert.deepEqual(cells.map((c) => [c.kind, c.value]), WEEK.map(() => ['planned', 120]));

  // the scenario 3 engineer of the mock reads the same
  const e12 = live().people.find((p) => p.id === 'e12');

  assert.equal(e12.utilization, 120);
  assert.deepEqual(e12.band, ['warn', 'Over']);
  assert.equal(e12.forecast.capacityHoursLeft, 30);
  assert.equal(e12.forecast.remainingHours, 36);
  assert.deepEqual(
    live().heatmap.rows.find((r) => r.id === 'e12').cells.filter((c) => c.kind === 'planned').map((c) => c.value),
    [120, 120, 120, 120, 120],
  );
});

test('2 leave days of the 5 left: capacityDays 3, 18 h, two Leave cells listed as excluded', () => {
  const t = live();
  const f = t.people.find((p) => p.id === 'e17').forecast;
  const cells = t.heatmap.rows.find((r) => r.id === 'e17').cells.filter((c) => c.date >= t.demoDate);

  assert.equal(f.capacityDays, 3);
  assert.equal(f.capacityHoursLeft, 18);
  assert.equal(f.util, 50);
  assert.equal(f.excluded.length, 2);
  assert.ok(f.excluded.every((d) => d.reason === 'leave'));
  assert.deepEqual(
    cells.filter((c) => c.kind === 'leave').map((c) => c.date),
    f.excluded.map((d) => d.date),
  );
  assert.ok(cells.filter((c) => c.kind === 'leave').every((c) => c.label === 'Leave'));
});

test('no working day left gives NO_CAPACITY (999)', () => {
  const m = liveMetrics([openIssue('A', 6)], { ...window5, working: () => false }, RULES);

  assert.equal(m.cap, 0);
  assert.equal(m.util, NO_CAPACITY);
  assert.equal(NO_CAPACITY, 999);
});

test('a past day of 6 h with 3 h in progress reads 88, and a day never reads above 200', () => {
  assert.equal(dayUtilization({ hours: 6, intervalHours: 3, intervalLoad: 3 }, RULES), 88);
  assert.equal(dayUtilization({ hours: 6, intervalHours: 3 }, RULES), 88);
  assert.equal(dayUtilization({ hours: 20, intervalHours: 0 }, RULES), 200);
  assert.equal(dayUtilization({ hours: 12, intervalHours: 12, intervalLoad: 24 }, RULES), 200);
});

test('closed periods have no forecast and no planned cells', () => {
  for (const key of ['s:S42', 'm:2026-09']) {
    const t = teamFor(key, [], { activeSprint: ACTIVE });

    assert.equal(t.live, false);
    assert.ok(t.people.every((p) => !('forecast' in p)));
    assert.ok(t.heatmap.rows.every((r) => r.cells.every((c) => c.kind !== 'planned')));
    assert.ok(t.people.every((p) => p.breakdown && Array.isArray(p.breakdown.issues)));
  }

  const release = teamFor('r:8.2', [], { activeSprint: ACTIVE, sprints: [{ key: 's:S41' }, { key: 's:S42' }, { key: ACTIVE }] });

  assert.equal(release.heatmap, null);
  assert.deepEqual(release.sprints.map((s) => [s.period, s.live]), [['s:S41', false], ['s:S42', false], [ACTIVE, true]]);
});

test('planned sprint: 10 default days give 60 h, and the planned load comes from open work', () => {
  const days = ['2026-09-07', '2026-09-08', '2026-09-09', '2026-09-10', '2026-09-11', '2026-09-14', '2026-09-15', '2026-09-16', '2026-09-17', '2026-09-18'];
  const m = plannedMetrics([openIssue('A', 24, { status: 'To Do' }), openIssue('B', 12, { status: 'To Do' })], days[0], days[9], weekday, RULES);

  assert.equal(m.cap, 10);
  assert.equal(m.cap * RULES.focus, 60);
  assert.equal(m.util, 60); // 36 h ÷ 60 h

  const t = teamFor('s:S44', [], { activeSprint: ACTIVE, planned: true });

  assert.equal(t.planned, true);
  assert.equal(t.kpis.planned, true);
  assert.ok(t.heatmap.rows.every((r) => r.cells.length === 0));
  assert.ok(t.unassigned.open > 0);
});

test('the stale rule: idle 3 days with staleDays 2 is stale; 2 is not', () => {
  const issue = (idleDays) => ({ status: 'In Progress', statusName: 'In Progress', idleDays, dueOn: null });

  assert.ok(flags(issue(3), WEEK[0], RULES).some((f) => f[1] === 'Stale'));
  assert.ok(!flags(issue(2), WEEK[0], RULES).some((f) => f[1] === 'Stale'));
});

test('a stalled review of 5 days with a limit of 2 is High; 3 days is Medium; 2 days is not flagged', () => {
  const dwell = (days) => ({ current: { phase: 'review', hours: days * 8, days } });

  assert.equal(bottleneck(dwell(5), 'In Review', false, RULES).severity, 'High');
  assert.equal(bottleneck(dwell(3), 'In Review', false, RULES).severity, 'Medium');
  assert.equal(bottleneck(dwell(2), 'In Review', false, RULES), null);
});

test('remainingHours: a waiting issue counts 0; points only count points × hoursPerPoint', () => {
  assert.equal(remainingHours({ status: 'In QA', statusName: 'In QA', remainingHours: 6 }, 0), 0);
  assert.equal(remainingHours({ status: 'Blocked', statusName: 'Blocked', waiting: true, remainingHours: 6 }, 0), 0);
  assert.equal(remainingHours({ status: 'To Do', storyPoints: 3 }, 4), 12);
  assert.equal(remainingHours({ status: 'To Do', storyPoints: 3 }, null), 0);
  assert.equal(remainingHours({ status: 'To Do', estimateHours: 10, spentHours: 4 }, 4), 6);
  assert.equal(remainingHours({ status: 'To Do', estimateHours: 10, spentHours: 14 }, 4), 0);
  assert.equal(remainingHours({ status: 'To Do' }, 4), 0);
});

test('closedKpis and liveKpis reproduce hand-computed team figures', () => {
  const closed = closedKpis([
    { id: 'a', name: 'A', logged: 70, work: 10, comSp: 10, dspSp: 8, issuesCommitted: 4, doneIssues: 3, carry: 1, util: 88 },
    { id: 'b', name: 'B', logged: 60, work: 9, comSp: 0, dspSp: 0, issuesCommitted: 2, doneIssues: 1, carry: 1, util: 83 },
  ]);

  assert.equal(closed.utilization, 86); // 130 ÷ (19 × 8) = 85.5
  assert.equal(closed.unit, 'points');
  assert.equal(closed.commitment, 80);
  assert.equal(closed.carriedOver, 2);

  const byIssues = closedKpis([{ id: 'a', name: 'A', logged: 0, work: 10, comSp: 0, dspSp: 0, issuesCommitted: 4, doneIssues: 3 }]);

  assert.equal(byIssues.unit, 'issues');
  assert.equal(byIssues.commitment, 75);

  const k = liveKpis(
    [
      { id: 'a', name: 'A', util: 120, work: 6, cap: 5, open: 3, stale: 1 },
      { id: 'b', name: 'B', util: 20, work: 1, cap: 5, open: 1, stale: 0 },
      { id: 'c', name: 'C', util: 10, work: 0.5, cap: 5, open: 1, stale: 0, onboarding: true },
    ],
    RULES,
    2,
  );

  assert.equal(k.utilization, 50); // 7.5 ÷ 15
  assert.deepEqual(k.overloaded.map((r) => r.id), ['a']);
  assert.deepEqual(k.underUtilized.map((r) => r.id), ['b']);
  assert.equal(k.open, 7);
  assert.equal(k.staleShare, 14);
  assert.equal(k.staleAlert, false);
});

test('band edges: 100 is At capacity, 101 Over, 59 Under, 120 Over, 121 Critical', () => {
  assert.equal(band(100)[1], 'At capacity');
  assert.equal(band(101)[1], 'Over');
  assert.equal(band(59)[1], 'Under');
  assert.equal(band(60)[1], 'Healthy');
  assert.equal(band(120)[1], 'Over');
  assert.equal(band(121)[1], 'Critical');
});

test('one person has one forecast: deep-equal in the full response and every POD filter', () => {
  const t = live();
  const { memberships } = seed();
  const full = new Map(t.heatmap.rows.map((r) => [r.id, r]));
  const people = new Map(t.people.map((p) => [p.id, p]));

  for (const podId of ['rum', 'logs', 'net']) {
    const ids = new Set(memberships.filter((m) => m.podId === podId).map((m) => m.employeeId));
    const filtered = t.heatmap.rows.filter((r) => ids.has(r.id));

    for (const row of filtered) {
      assert.deepEqual(row.forecast, full.get(row.id).forecast);
      assert.deepEqual(row.forecast, people.get(row.id).forecast);
      assert.deepEqual(row.cells, full.get(row.id).cells);
    }
  }

  // the Shared engineer in all three PODs
  assert.ok(['rum', 'logs', 'net'].every((podId) => memberships.some((m) => m.podId === podId && m.employeeId === 'e12')));
});

test('the response carries the PhaseBottlenecksCard payload', () => {
  const t = live();

  assert.ok(t.bottlenecks.averages.n > 0);
  assert.deepEqual(Object.keys(t.bottlenecks.averages.phases).sort(), ['blocked', 'dev', 'qa', 'review']);
  assert.ok(t.bottlenecks.stalled.total > 0);
  assert.ok(t.bottlenecks.stalled.items.length <= 5);

  for (const s of t.bottlenecks.stalled.items) {
    assert.ok(['Review wait', 'QA wait'].includes(s.flag));
    assert.ok(s.days > s.threshold);
    assert.equal(s.severity, s.days > 2 * s.threshold ? 'High' : 'Medium');
  }
});

test('the same inputs give the same response', () => {
  assert.deepEqual(live(), live());
});

// ---------------------------------------------------------------------------------------------------------------
// 10.3: Best capacity fit, rebalance, sprint fit and the assignment overlay

const { memberships: SEED_MEMBERSHIPS } = seed();
const membersOf = (podId) => SEED_MEMBERSHIPS.filter((m) => m.podId === podId).map((m) => m.employeeId);

/** The unassigned live ticket of a POD value with these hours (decision 15). */
function ticketOf(team, owningPod, hours) {
  const items = new Map(team.internal.period.items.map((it) => [it.key, it]));
  return team.unassigned.items.find((i) => items.get(i.key).owningPod === owningPod && i.remainingHours === hours).key;
}

function fitFor(team, owningPod, hours, podId, extra = {}) {
  return capacityFit(team, ticketOf(team, owningPod, hours), extra.hours ?? null, podId, { memberIds: membersOf(podId), ...extra });
}

/** A minimal live response over hand-made load rows and one unassigned ticket. */
function fakeTeam(rows, ticket = { key: 'T-1', remainingHours: 1, dueDate: '2026-08-28' }) {
  const item = { key: ticket.key, title: ticket.key, status: 'To Do', statusName: 'To Do', owningPod: 'X', estimated: true, dueDate: ticket.dueDate, remainingHours: ticket.remainingHours };
  const issue = { key: ticket.key, summary: ticket.key, status: 'To Do', statusName: 'To Do', remainingHours: ticket.remainingHours, dueOn: ticket.dueDate };

  return {
    heatmap: { rows: [] },
    unassigned: { items: [] },
    internal: { layout: 'live', period: { items: [item] }, looseIssues: [issue], loadRows: rows, liveIssues: {}, toDo: {} },
  };
}

function loadRow(id, rem, cap, extra = {}) {
  const work = rem / RULES.focus;
  const util = cap === 0 ? NO_CAPACITY : Math.round((work / cap) * 100);
  return { id, name: id, rem, work, cap, util, band: band(util), overdue: 0, onboarding: false, ...extra };
}

test('forecast availability, not history: A (33%) is offered, B (70%) is listed as not free', () => {
  const t = live();
  const fit = fitFor(t, 'RUM', 12, 'rum');
  const a = fit.free.find((c) => c.id === 'e05');
  const b = fit.notFree.find((c) => c.id === 'e10');

  assert.ok(a, 'A is offered');
  assert.equal(a.now.util, 33);
  assert.deepEqual(b.reasons.map((r) => r.code), ['busy']);
  assert.equal(b.now.util, 70);
  // A's logged history is high, B's is low
  const avg = (id) => t.heatmap.rows.find((r) => r.id === id).cells.filter((c) => c.kind === 'logged').reduce((s, c, _, l) => s + c.value / l.length, 0);
  assert.ok(avg('e05') > 80 && avg('e10') < 15);
});

test('capacity weighting: C (15 h free) is listed above D (7.2 h free)', () => {
  const fit = capacityFit(fakeTeam([loadRow('D', 4.8, 2), loadRow('C', 15, 5)]), 'T-1', 1, 'x', { includeAll: true });

  assert.deepEqual(fit.free.map((c) => [c.id, c.now.freeHours]), [['C', 15], ['D', 7.2]]);
  assert.deepEqual(fit.free.map((c) => c.now.util), [50, 40]);
});

test('projection: 6 h of 30 h plus a 12 h ticket reads 20% → 60%, 24 h → 12 h free, Best capacity fit, as rebalance\'s toAfter', () => {
  const t = live();
  const fit = fitFor(t, 'RUM', 12, 'rum');
  const e04 = fit.free[0];

  assert.equal(fit.best, 'e04');
  assert.equal(e04.label, 'best');
  assert.deepEqual([e04.now.util, e04.after.util, e04.now.freeHours, e04.after.freeHours], [20, 60, 24, 12]);
  assert.equal(e04.line, '30 h capacity left · 6 h remaining · +12 h → 18 h, 60% · 12 h free');
  assert.equal(e04.fit.pct, 100);

  const row = t.internal.loadRows.find((r) => r.id === 'e04');
  const r = rebalance([{ id: 'x', name: 'X', util: 150, work: 7.5, cap: 5, overdue: 0 }, row], { x: [{ key: 'K', remainingHours: 12 }] });

  assert.equal(r.to.id, 'e04');
  assert.equal(r.to.after, e04.after.util);

  // scenario 5: three members offered for the RUM ticket, in free-capacity order; scenario 4: the QA engineer is one
  assert.deepEqual(fit.free.map((c) => [c.id, c.label]), [['e04', 'best'], ['e16', 'available'], ['e05', 'available']]);
});

test('sprint fit (ActionCenter.forecast): carry-over only once the work exceeds the capacity left, naming the issue', () => {
  const fit = sprintFit({ cap: 5, rem: 36, openIssues: [{ key: 'A', rem: 20, due: '2026-08-25' }, { key: 'B', rem: 16, due: null }] });

  assert.equal(fit.pct, 83);
  assert.deepEqual(fit.carry, [{ key: 'B', rem: 16 }]);
  assert.equal(fit.tone, 'accent');
  assert.equal(sprintFit({ cap: 5, rem: 30, openIssues: [{ key: 'A', rem: 30, due: '2026-08-24' }] }).pct, 100);
  assert.deepEqual(sprintFit({ cap: 5, rem: 30, openIssues: [{ key: 'A', rem: 30, due: '2026-08-24' }] }).carry, []);

  // the 36 h ticket on a member with nothing remaining: fit 83%, the ticket named as carry-over, never Best
  const e07 = fitFor(live(), 'Logs', 36, 'logs').free.find((c) => c.id === 'e07');

  assert.equal(e07.fit.pct, 83);
  assert.deepEqual(e07.fit.carry.map((c) => c.rem), [36]);
  assert.equal(e07.label, 'exceed');
});

test('changing the hours from 12 to 24 recalculates every projection and label', () => {
  const t = live();
  const twelve = fitFor(t, 'RUM', 12, 'rum');
  const twentyFour = fitFor(t, 'RUM', 12, 'rum', { hours: 24 });
  const by = (fit) => Object.fromEntries(fit.free.map((c) => [c.id, [c.after.util, c.label]]));

  assert.deepEqual(by(twelve), { e04: [60, 'best'], e16: [65, 'available'], e05: [73, 'available'] });
  assert.deepEqual(by(twentyFour), { e04: [100, 'available'], e16: [105, 'exceed'], e05: [113, 'exceed'] });
  assert.equal(twentyFour.best, null);
  assert.equal(twentyFour.hours, 24);
});

test('onboarding, overdue, no capacity and ≥ 60% members are listed as not free, with reasons', () => {
  const fit = fitFor(live(), 'RUM', 12, 'rum');
  const reasons = Object.fromEntries(fit.notFree.map((c) => [c.id, c.reasons.map((r) => r.code)]));

  assert.deepEqual(reasons.e14, ['onboarding']);
  assert.deepEqual(reasons.e13, ['overdue']);
  assert.deepEqual(reasons.e12, ['busy']);
  assert.ok(fit.notFree.every((c) => c.label === 'notFree' && c.reasons.every((r) => r.label)));
  assert.deepEqual(fit.notFree.map((c) => c.name), [...fit.notFree.map((c) => c.name)].sort());
  // RM may still simulate them: their projection is shown
  assert.ok(fit.notFree.every((c) => c.after && typeof c.after.util === 'number'));

  const noCap = capacityFit(fakeTeam([loadRow('Z', 0, 0)]), 'T-1', 4, 'x', { includeAll: true });

  assert.deepEqual(noCap.notFree[0].reasons.map((r) => r.code), ['noCapacity', 'busy']);
  assert.equal(noCap.notFree[0].after.util, NO_CAPACITY);
});

test('a 36 h ticket nobody free can absorb: no fit, with the four options', () => {
  const fit = fitFor(live(), 'Logs', 36, 'logs');

  assert.equal(fit.noFit, true);
  assert.equal(fit.best, null);
  assert.ok(fit.free.length > 0 && fit.free.every((c) => c.after.util > 100));
  assert.deepEqual(fit.options, NO_FIT_OPTIONS);
  assert.equal(NO_FIT_OPTIONS.length, 4);
});

test('an unestimated ticket requires hours before any projection; members with unestimated issues carry the note', () => {
  const t = live();
  const items = new Map(t.internal.period.items.map((it) => [it.key, it]));
  const key = t.unassigned.items.find((i) => items.get(i.key).estimated === false).key;
  const none = capacityFit(t, key, null, 'net', { memberIds: membersOf('net') });

  assert.equal(none.requiresHours, true);
  assert.equal(none.ticket.estimated, false);
  assert.match(none.ticket.note, /count this ticket as 0 h/);
  assert.ok([...none.free, ...none.notFree].every((c) => c.after === null && c.fit === null));
  assert.equal(none.best, null);
  assert.equal(none.noFit, false);

  const tried = capacityFit(t, key, 8, 'net', { memberIds: membersOf('net') });

  assert.equal(tried.requiresHours, false);
  assert.ok(tried.free.every((c) => c.after));

  // scenario 9: e16's open issue without an estimate
  const e16 = fitFor(t, 'RUM', 12, 'rum').free.find((c) => c.id === 'e16');

  assert.equal(e16.unestimatedNote, '1 open issue without an estimate counts as 0 h — this forecast may be understated');
});

test('role never changes the order: capacityFit reads no role, and the QA engineer is ordered like everyone else', () => {
  const source = readFileSync(new URL('../src/modules/utilization/pods/podTeamAdapter.js', import.meta.url), 'utf8');
  const body = source.slice(source.indexOf('export function capacityFit'), source.indexOf('// The endpoint'));

  assert.equal(/\brole\b/.test(body), false);

  const fit = fitFor(live(), 'RUM', 12, 'rum');
  const order = [...fit.free].sort((a, b) => b.after.freeHours - a.after.freeHours || a.now.util - b.now.util || a.name.localeCompare(b.name));

  assert.deepEqual(fit.free.map((c) => c.id), order.map((c) => c.id));
  assert.ok(fit.free.some((c) => c.id === 'e16')); // QA
});

test('an upcoming ticket is judged on the planned layout (Workload.planned)', () => {
  const planned = teamFor('s:S44', [], { activeSprint: ACTIVE, planned: true });
  const ticket = planned.unassigned.items.find((i) => i.remainingHours > 0);
  const fit = capacityFit(planned, ticket.key, null, null, { includeAll: true });

  assert.equal(fit.layout, 'planned');
  assert.ok(fit.ticket);

  for (const c of [...fit.free, ...fit.notFree]) {
    const row = planned.internal.loadRows.find((r) => r.id === c.id);
    assert.equal(c.now.util, row.util);
    assert.equal(c.after.util, row.cap > 0 ? Math.round(((row.work + fit.hours / 6) / row.cap) * 100) : NO_CAPACITY);
  }

  assert.equal(capacityFit(teamFor('s:S42', [], { activeSprint: ACTIVE }), 'X', 1, null).available, false);
});

test('scenario 12: the per-POD rebalance suggestion matches rebalance\'s from/to and after values', () => {
  const t = live();
  const logs = podRebalance(t, membersOf('logs'));

  assert.deepEqual([logs.from.id, logs.from.utilization, logs.from.after], ['e12', 120, 100]);
  assert.deepEqual([logs.to.id, logs.to.utilization, logs.to.after], ['e17', 50, 83]);
  assert.equal(logs.issue.hours, 6);
  assert.match(logs.text, /^Move MOTADATA-\d+ \(6 h\) from Lark Emberly \(120%\) to Quin Harrowgate \(50%\)\. New levels ≈ 100% and 83%\.$/);
  assert.equal(logs.issue.htmlUrl, null);

  const rows = t.internal.loadRows.filter((r) => membersOf('logs').includes(r.id));
  assert.deepEqual(rebalance(rows, t.internal.toDo), logs);
  assert.equal(podRebalance(teamFor('s:S42', [], { activeSprint: ACTIVE }), membersOf('logs')), null);
});

test('two sequential assignments accumulate, and a later fit in another POD sees them', () => {
  const t0 = live();
  const rum12 = ticketOf(t0, 'RUM', 12);
  const net10 = ticketOf(t0, 'Network', 10);
  const one = teamFor(ACTIVE, [{ itemKey: rum12, employeeId: 'e04', hours: 12 }], { activeSprint: ACTIVE });
  const e04 = (team) => team.people.find((p) => p.id === 'e04');

  assert.equal(e04(one).utilization, 60);
  assert.equal(e04(one).forecast.capacityHoursLeft - e04(one).forecast.remainingHours, 12);
  assert.equal(one.unassigned.items.some((i) => i.key === rum12), false);
  assert.equal(one.unassigned.open, t0.unassigned.open - 1);
  assert.equal(one.unassigned.remainingHours, t0.unassigned.remainingHours - 12);
  assert.ok(e04(one).forecast.issues.some((i) => i.key === rum12 && i.simulated && i.remainingHours === 12));

  // a Logs ticket, looking wider: e04 shows 60% and 12 h free
  const wider = capacityFit(one, ticketOf(one, 'Logs', 10), null, 'logs', { includeAll: true });
  const seen = [...wider.free, ...wider.notFree].find((c) => c.id === 'e04');

  assert.deepEqual([seen.now.util, seen.now.freeHours], [60, 12]);

  const two = teamFor(
    ACTIVE,
    [
      { itemKey: rum12, employeeId: 'e04', hours: 12 },
      { itemKey: net10, employeeId: 'e04', hours: 10 },
    ],
    { activeSprint: ACTIVE },
  );

  assert.equal(e04(two).utilization, 93); // (6 + 12 + 10) ÷ 30
  assert.equal(two.unassigned.open, t0.unassigned.open - 2);

  // the forecast is the same in every view of the person
  assert.deepEqual(two.heatmap.rows.find((r) => r.id === 'e04').forecast, e04(two).forecast);
  assert.ok(two.heatmap.rows.find((r) => r.id === 'e04').cells.filter((c) => c.kind === 'planned').every((c) => c.value === 93));
  assert.equal(two.kpis.open, t0.kpis.open);
});

test('the overlay leaves logged cells, effort and period figures unchanged, and undo restores the forecast', () => {
  const t0 = live();
  const key = ticketOf(t0, 'RUM', 12);
  const t1 = teamFor(ACTIVE, [{ itemKey: key, employeeId: 'e04', hours: 12 }], { activeSprint: ACTIVE });
  // rows are ordered by utilization, which the assignment changes: compare by person
  const logged = (team) => Object.fromEntries(team.heatmap.rows.map((r) => [r.id, r.cells.filter((c) => c.kind === 'logged')]));

  assert.deepEqual(logged(t1), logged(t0));
  assert.deepEqual(t1.internal.period.effort, t0.internal.period.effort);
  assert.deepEqual(t1.internal.periodPeople, t0.internal.periodPeople);
  assert.deepEqual(t1.internal.periodRows, t0.internal.periodRows);

  // undo: the response without the assignment is the earlier one
  assert.deepEqual(teamFor(ACTIVE, [], { activeSprint: ACTIVE }), t0);

  // an assignment for a ticket that is not unassigned here, or an unknown person, is skipped
  assert.deepEqual(teamFor(ACTIVE, [{ itemKey: 'MOTADATA-1', employeeId: 'e04', hours: 4 }, { itemKey: key, employeeId: 'zz', hours: 4 }], { activeSprint: ACTIVE }), t0);

  // asking for a fit assigns nothing
  capacityFit(t0, key, null, 'rum', { memberIds: membersOf('rum') });
  assert.equal(t0.unassigned.items.some((i) => i.key === key), true);
});
