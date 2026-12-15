import { test } from 'node:test';
import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { generatePeriod, seed, seedEmployees, OVERALLOCATED_EMPLOYEE_ID, WORK_TYPES } from '../src/modules/utilization/pods/podMock.js';

const employees = seedEmployees();
const podIds = new Set(seed().pods.map((p) => p.id));

test('the same key gives deep-equal output', () => {
  assert.deepEqual(generatePeriod('s:S43', employees), generatePeriod('s:S43', employees));
});

test('a different key gives different output', () => {
  const a = generatePeriod('s:S43', employees);
  const b = generatePeriod('s:S44', employees);

  assert.notDeepEqual(a.workingDays, b.workingDays);
  assert.notDeepEqual(a.effort, b.effort);
});

test('every item has exactly one known podId', () => {
  const { items } = generatePeriod('s:S43', employees);

  assert.ok(items.length > 0);

  for (const it of items) {
    assert.equal(typeof it.podId, 'string');
    assert.ok(podIds.has(it.podId), `${it.key} has unknown POD ${it.podId}`);
  }

  assert.equal(new Set(items.map((i) => i.key)).size, items.length, 'item keys are unique');
});

test('every effort entry falls on a working day, not on leave', () => {
  for (const key of ['s:S43', 'm:2026-09', 'r:8.2']) {
    const p = generatePeriod(key, employees);
    const days = new Set(p.workingDays);
    const onLeave = new Set(p.leave.map((l) => `${l.employeeId}|${l.date}`));
    const keys = new Set(p.items.map((i) => i.key));

    for (const e of p.effort) {
      assert.ok(days.has(e.date), `${key}: ${e.date} is not a working day`);
      assert.ok(!onLeave.has(`${e.employeeId}|${e.date}`), `${key}: effort on leave`);
      assert.ok(keys.has(e.itemKey), `${key}: unknown item ${e.itemKey}`);
      assert.ok(e.hours > 0);
    }
  }
});

test('sprint, month and release keys all produce data', () => {
  const sprint = generatePeriod('s:S43', employees);
  const month = generatePeriod('m:2026-09', employees);
  const release = generatePeriod('r:8.2', employees);
  const releaseOf4 = generatePeriod('r:8.2', employees, { sprintCount: 4 });

  assert.equal(sprint.kind, 'sprint');
  assert.equal(sprint.workingDays.length, 10);
  assert.equal(month.kind, 'month');
  assert.equal(month.workingDays.length, 22); // September 2026 has 22 weekdays
  assert.ok(month.workingDays.every((d) => d.startsWith('2026-09')));
  assert.equal(release.kind, 'release');
  assert.equal(release.workingDays.length, 30);
  assert.equal(releaseOf4.workingDays.length, 40);

  for (const p of [sprint, month, release]) {
    assert.ok(p.items.length > 0);
    assert.ok(p.effort.length > 0);
    assert.ok(p.leave.length > 0);
  }
});

test('the seed has the three PODs, shared Frontend and one person at 110%', () => {
  const s = seed();

  assert.deepEqual(s.pods.map((p) => p.code), ['RUM', 'LOGS', 'NET']);
  assert.ok(s.employees.length >= 18 && s.employees.length <= 22);

  const totals = {};
  const podCounts = {};

  for (const m of s.memberships) {
    totals[m.employeeId] = (totals[m.employeeId] ?? 0) + m.allocation;
    podCounts[m.employeeId] = (podCounts[m.employeeId] ?? 0) + 1;
  }

  for (const e of s.employees.filter((x) => x.role === 'Frontend')) {
    assert.ok(podCounts[e.id] >= 2 && podCounts[e.id] <= 3, `${e.name} is in ${podCounts[e.id]} PODs`);
  }

  assert.deepEqual(Object.keys(totals).filter((id) => totals[id] > 100), [OVERALLOCATED_EMPLOYEE_ID]);
  assert.equal(totals[OVERALLOCATED_EMPLOYEE_ID], 110);
});

test('behaviour profiles: Logs has 2–4 blocked items and several stale ones', () => {
  for (const key of ['s:S41', 's:S42', 's:S43', 'm:2026-09']) {
    const logs = generatePeriod(key, employees).items.filter((i) => i.podId === 'logs');
    const blocked = logs.filter((i) => i.blocked).length;
    const stale = logs.filter((i) => i.status !== 'Done' && i.idleDays >= 3).length;

    assert.ok(blocked >= 2 && blocked <= 4, `${key}: ${blocked} blocked`);
    assert.ok(stale >= 3, `${key}: ${stale} stale`);
  }
});

test('the seed returns a fresh copy each time', () => {
  const a = seed();
  a.pods[0].name = 'Changed';

  assert.equal(seed().pods[0].name, 'RUM / APM');
});

// Task 8.1: a fingerprint of the generator's output before effort entries carried an activity. The activity draw
// runs on its own stream, so items, dates and hours must stay exactly as they were.
const BEFORE_ACTIVITY = {
  's:S43': '9bfc4f81ee671a808a6033794987956ee0b19779b5b132c0db34358d8fd61ebf',
  'm:2026-09': 'eb2896ec479b1c4fc91ac1d7c87b58e4aa5f70f2f100d31e00d15cb228f8cb7b',
  'r:8.2': 'f66bfab9fb661793508763db201946ca5b9f7f7d8796a8f4e7633ed3ae6e75de',
};

test('the activity draw leaves items, dates and hours unchanged', () => {
  for (const [key, digest] of Object.entries(BEFORE_ACTIVITY)) {
    const p = generatePeriod(key, seedEmployees());
    const stripped = { ...p, effort: p.effort.map((e) => ({ itemKey: e.itemKey, employeeId: e.employeeId, date: e.date, hours: e.hours })) };

    assert.equal(createHash('sha256').update(JSON.stringify(stripped)).digest('hex'), digest, key);
  }
});

test('every effort entry has exactly one known activity', () => {
  const known = new Set(WORK_TYPES.map((w) => w.key));

  for (const key of Object.keys(BEFORE_ACTIVITY)) {
    for (const e of generatePeriod(key, seedEmployees()).effort) {
      assert.ok(known.has(e.activity), `${key} ${e.itemKey} ${e.activity}`);
    }
  }
});

test('a primary role does not limit the work: every role logs at least three work types', () => {
  const employees = seedEmployees();
  const roleOf = Object.fromEntries(employees.map((e) => [e.id, e.role]));
  const typesByRole = {};

  for (const key of Object.keys(BEFORE_ACTIVITY)) {
    for (const e of generatePeriod(key, employees).effort) {
      (typesByRole[roleOf[e.employeeId]] ??= new Set()).add(e.activity);
    }
  }

  for (const role of ['PMG', 'Backend', 'Frontend', 'QA']) {
    assert.ok(typesByRole[role]?.size >= 3, `${role}: ${[...(typesByRole[role] ?? [])]}`);
  }
});
