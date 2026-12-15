import { test } from 'node:test';
import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import {
  DEMO_DAY_INDEX,
  ONBOARDING_IDS,
  UNCLAIMED_OWNING_POD,
  WORK_TYPES,
  generatePeriod,
  seed,
  seedEmployees,
} from '../src/modules/utilization/pods/podMock.js';

const employees = seedEmployees();
const KEYS = ['s:S42', 'm:2026-09', 'r:8.2'];
/** The demo's active sprint, as the live sprint. */
function live() {
  return generatePeriod('s:S43', employees, { active: true });
}

function periods() {
  return [...KEYS.map((key) => generatePeriod(key, employees)), live()];
}

test('the same key and options give deep-equal output', () => {
  assert.deepEqual(generatePeriod('s:S43', employees), generatePeriod('s:S43', employees));
  assert.deepEqual(generatePeriod('s:S43', employees, { active: true }), generatePeriod('s:S43', employees, { active: true }));
});

test('a different key gives different output', () => {
  const a = generatePeriod('s:S43', employees);
  const b = generatePeriod('s:S44', employees);

  assert.notDeepEqual(a.workingDays, b.workingDays);
  assert.notDeepEqual(a.effort, b.effort);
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
    assert.equal(p.demoDate, null);
  }
});

test('effort falls only on working days that are not holidays, leave or visits, on known items', () => {
  for (const p of periods()) {
    const days = new Set(p.workingDays);
    const holidays = new Set(p.holidays);
    const away = new Set([...p.leave, ...p.visits].map((l) => `${l.employeeId}|${l.date}`));
    const keys = new Set(p.items.map((i) => i.key));

    for (const e of p.effort) {
      assert.ok(days.has(e.date), `${p.periodKey}: ${e.date} is not a working day`);
      assert.ok(!holidays.has(e.date), `${p.periodKey}: effort on the holiday ${e.date}`);
      assert.ok(!away.has(`${e.employeeId}|${e.date}`), `${p.periodKey}: effort while away`);
      assert.ok(keys.has(e.itemKey), `${p.periodKey}: unknown item ${e.itemKey}`);
      assert.ok(e.hours > 0);
    }
  }
});

test('a period with a holiday lists it and leaves it out of the day facts', () => {
  const p = generatePeriod('s:S42', employees);

  assert.deepEqual(p.holidays, ['2026-08-14']);

  for (const facts of Object.values(p.days)) {
    const day = facts.find((d) => d.date === '2026-08-14');
    assert.equal(day.hours, 0);
    assert.ok(['holiday', 'prejoin'].includes(day.note));
  }
});

test('no allocation or skills field anywhere', () => {
  const s = seed();
  const text = JSON.stringify([s, ...periods()]);

  assert.ok(!/"allocation"/.test(text), 'an allocation field');
  assert.ok(!/"skills"/.test(text), 'a skills field');

  for (const m of s.memberships) {
    assert.deepEqual(Object.keys(m).sort(), ['employeeId', 'podId']);
  }

  for (const e of s.employees) {
    assert.deepEqual(Object.keys(e).sort(), ['id', 'joinedOn', 'level', 'name', 'role', 'title']);
  }
});

test('every key is a MOTADATA key, unique within its period', () => {
  for (const p of periods()) {
    for (const it of p.items) {
      assert.match(it.key, /^MOTADATA-\d+$/);
      assert.equal(it.project, 'MOTADATA');
    }

    assert.equal(new Set(p.items.map((i) => i.key)).size, p.items.length, `${p.periodKey} keys are unique`);
  }
});

test('Unmapped items exist: no value and an unclaimed value', () => {
  const claimed = new Set(seed().pods.map((p) => p.owningPodValue.toLowerCase()));

  for (const p of periods()) {
    const unmapped = p.items.filter((i) => i.owningPod == null || !claimed.has(i.owningPod.toLowerCase()));
    assert.ok(unmapped.length > 0, `${p.periodKey} has Unmapped work`);
  }

  const current = live();
  assert.ok(current.items.some((i) => i.owningPod === null));
  assert.ok(current.items.some((i) => i.owningPod === UNCLAIMED_OWNING_POD));
});

test('in the active sprint the demo date is the 6th working day and no effort is logged from it on', () => {
  const p = live();

  assert.equal(p.demoDate, p.workingDays[DEMO_DAY_INDEX]);
  assert.equal(p.workingDays.length - DEMO_DAY_INDEX, 5);
  assert.ok(p.effort.length > 0);
  assert.ok(p.effort.every((e) => e.date < p.demoDate), 'effort on or after the demo date');
  assert.ok(p.holidays.every((d) => d < p.demoDate), 'a holiday in the remaining sprint');
});

test('every effort entry has one known activity and source', () => {
  const known = new Set(WORK_TYPES.map((w) => w.key));

  for (const p of periods()) {
    for (const e of p.effort) {
      assert.ok(known.has(e.activity), `${p.periodKey} ${e.itemKey} ${e.activity}`);
      assert.ok(['worklog', 'in_progress'].includes(e.source));
    }
  }
});

test('a primary role does not limit the work: every role logs at least three work types', () => {
  const roleOf = Object.fromEntries(employees.map((e) => [e.id, e.role]));
  const typesByRole = {};

  for (const p of periods()) {
    for (const e of p.effort) {
      (typesByRole[roleOf[e.employeeId]] ??= new Set()).add(e.activity);
    }
  }

  for (const role of ['PMG', 'Backend', 'Frontend', 'QA']) {
    assert.ok(typesByRole[role]?.size >= 3, `${role}: ${[...(typesByRole[role] ?? [])]}`);
  }
});

test('day facts and issue hours add up to the effort', () => {
  for (const p of periods()) {
    for (const e of employees) {
      const mine = p.effort.filter((x) => x.employeeId === e.id);
      const total = mine.reduce((s, x) => s + x.hours, 0);
      const inProgress = mine.filter((x) => x.source === 'in_progress').reduce((s, x) => s + x.hours, 0);
      const facts = p.days[e.id];
      const issues = p.issueHours[e.id];

      assert.equal(facts.length, p.workingDays.length);
      assert.ok(Math.abs(facts.reduce((s, d) => s + d.hours, 0) - total) < 1e-9, `${p.periodKey} ${e.id} day hours`);
      assert.ok(Math.abs(facts.reduce((s, d) => s + d.intervalHours, 0) - inProgress) < 1e-9, `${p.periodKey} ${e.id} interval hours`);
      assert.ok(Math.abs(issues.reduce((s, i) => s + i.hours, 0) - total) < 1e-9, `${p.periodKey} ${e.id} issue hours`);

      for (const i of issues) {
        assert.ok(Math.abs(i.inProgressHours + i.worklogHours - i.hours) < 1e-9);
      }
    }
  }
});

test('the seed: three PODs with Owning POD values, at least four Shared Frontend engineers, one person Unassigned', () => {
  const s = seed();
  const podCounts = {};

  assert.deepEqual(s.pods.map((p) => p.code), ['RUM', 'LOGS', 'NET']);
  assert.deepEqual(s.pods.map((p) => p.owningPodValue), ['RUM', 'Logs', 'Network']);

  for (const m of s.memberships) {
    podCounts[m.employeeId] = (podCounts[m.employeeId] ?? 0) + 1;
  }

  const sharedFrontend = s.employees.filter((e) => e.role === 'Frontend' && podCounts[e.id] >= 2);
  const unassigned = s.employees.filter((e) => !podCounts[e.id]);

  assert.ok(sharedFrontend.length >= 4, `${sharedFrontend.length} Shared Frontend engineers`);
  assert.equal(unassigned.length, 1);
  assert.ok(s.employees.some((e) => podCounts[e.id] === 3), 'someone in all three PODs');
  assert.ok(ONBOARDING_IDS.every((id) => podCounts[id] >= 1));
});

test('the seed returns a fresh copy each time', () => {
  const a = seed();
  a.pods[0].name = 'Changed';

  assert.equal(seed().pods[0].name, 'RUM / APM');
});

test('history profiles: Logs has 2–4 blocked items and several stale ones in closed periods', () => {
  for (const key of ['s:S41', 's:S42', 's:S44', 'm:2026-09']) {
    const logs = generatePeriod(key, employees).items.filter((i) => i.owningPod === 'Logs');
    const blocked = logs.filter((i) => i.blocked).length;
    const stale = logs.filter((i) => ['In Progress', 'In Review'].includes(i.status) && i.idleDays > 2).length;

    assert.ok(blocked >= 2 && blocked <= 4, `${key}: ${blocked} blocked`);
    assert.ok(stale >= 3, `${key}: ${stale} stale`);
  }
});

test('waiting statuses and the estimate flag are set from the raw fields', () => {
  for (const p of periods()) {
    for (const it of p.items) {
      assert.equal(it.waiting, it.status === 'In QA' || it.status === 'Blocked', `${it.key} waiting`);

      const known = it.remainingHours != null || it.estimateHours != null || (it.storyPoints ?? 0) > 0;
      assert.equal(it.estimated, known, `${it.key} estimated`);
    }
  }
});

// The live sprint's raw open work per person (decision 15). The adapter's mirrors resolve the same figures; this
// guards the facts the scenarios are built on.
test('live sprint scenarios: remaining hours per person and the unassigned queue', () => {
  const p = live();
  const open = p.items.filter((i) => i.status !== 'Done');
  const remaining = (i) => (i.waiting ? 0 : i.remainingHours ?? (i.estimateHours != null ? Math.max(0, i.estimateHours - i.spentHours) : 0));
  const byPerson = {};

  for (const i of open.filter((x) => x.assigneeId)) {
    byPerson[i.assigneeId] = (byPerson[i.assigneeId] ?? 0) + remaining(i);
  }

  // scenarios 1, 2, 3, 4, 6, 10, 11 and 13
  assert.equal(byPerson.e04, 6);
  assert.equal(byPerson.e05, 10);
  assert.equal(byPerson.e10, 21);
  assert.equal(byPerson.e12, 36);
  assert.equal(byPerson.e16, 7.5);
  assert.equal(byPerson.e07, undefined);
  assert.equal(byPerson.e17, 9);
  assert.equal(byPerson.e13, 9);
  assert.equal(byPerson.e09, 12);

  // scenario 3: Shared across all three PODs
  const e12 = open.filter((i) => i.assigneeId === 'e12');
  assert.deepEqual(e12.map((i) => [i.owningPod, i.remainingHours]), [['RUM', 6], ['Logs', 18], ['Network', 12]]);
  assert.ok(e12.some((i) => i.status === 'To Do'), 'scenario 12: a To Do issue to rebalance');

  // scenario 10: two leave days among the five left
  const left = p.workingDays.slice(DEMO_DAY_INDEX);
  assert.equal(p.leave.filter((l) => l.employeeId === 'e17' && left.includes(l.date)).length, 2);
  assert.ok(p.leave.every((l) => l.employeeId === 'e17' || l.date < p.demoDate), 'nobody else is away in the remaining sprint');
  assert.ok(p.visits.every((v) => v.date < p.demoDate));

  // scenario 11: an overdue issue
  assert.ok(open.some((i) => i.assigneeId === 'e13' && i.dueDate < p.demoDate));

  // scenarios 5, 6, 7 and 9: the unassigned queue
  const queue = (value) => open.filter((i) => !i.assigneeId && i.owningPod === value);
  assert.equal(queue('RUM').reduce((s, i) => s + remaining(i), 0), 128);
  assert.equal(queue('Logs').reduce((s, i) => s + remaining(i), 0), 100);
  assert.ok(queue('RUM').some((i) => i.remainingHours === 12));
  assert.ok(queue('Logs').some((i) => i.remainingHours === 36));
  assert.ok(queue('Network').some((i) => !i.estimated));
  assert.ok(open.some((i) => i.assigneeId === 'e16' && !i.estimated), 'scenario 9: an unestimated open issue');

  // scenario 2: high and low logged history over the first five days
  assert.deepEqual(p.days.e05.slice(0, 5).map((d) => d.hours), [4.8, 5.3, 6, 6.1, 5.4]);
  assert.deepEqual(p.days.e10.slice(0, 5).map((d) => d.hours), [0.7, 0.65, 0.55, 0.6, 0.7]);
});

test('scenario 8: a Logs member logs effort on Network items', () => {
  for (const key of KEYS) {
    const p = generatePeriod(key, employees);
    const owner = Object.fromEntries(p.items.map((i) => [i.key, i.owningPod]));

    assert.ok(p.effort.some((e) => e.employeeId === 'e06' && owner[e.itemKey] === 'Network'), key);
  }
});

// sha256 prefixes of the real-looking names (full names, first and last names) agreed in review. The roster must
// match none, so no real colleague's name appears in the demo.
const REAL_LOOKING = new Set([
  'a9dadefb4bf321be', 'b10331ccefe94749', 'b26d28f46ceba151', '511d639ec0b6aa96', '4f7b590b301722e7', '1ca629fd3b6e6636',
  'a0d963cd39d71f46', 'fece9f819cbbefb7', 'c97bb3d1fa22affd', 'ad29e6ea59f984f3', '6ac7f00933165014', '85fac80b9d79c5f6',
  'be5b4fe588ef1840', 'f5a53c19e87d6772', '3f64192a7843d3a2', '5648c5cdca917f5a', '0f6489094e84e39a', '45fe2250fb53700a',
  '2e907cd455785b17', 'ff06be44c7e8efa6', '6ce7c176e8fc8fb8', '4633f81221964f32', '24cba1263475f27e', '392ec3c85624174c',
  'f3724c1518169205', '0735d84ee1f3157b', 'f5fa18c36ba362f8', 'f58ff3443c2ea301', '810a27e559b0a96f', '3183a0d88f852149',
  '0a466ca9127d4a99', '7be6765057c38e1b', 'cafef24a32500c75', 'b00112c91202c5db', '3785f7c6044e9a19', '05d08de271d2773a',
  'f4d25158ccdd82c2', 'f038a400cbfa510c', 'bfef4adc39f01b03', '932f80c36b349f4b', '1a704fae81d0d5d2', '81cd13340ff8f4f2',
  '7326dadd7d76309e', '8ebbdae1ca86cf03', '72efb328cff1cbac', '7fa27cbbfc368f8b', 'c305667472173572', 'a53770e9daa0ae65',
  '64a0377aaaa910f3', '48a8a17c382a499a', '665755bcbdaa74c1', 'aeee848a424ba426', '6a65b8b64300f0e6',
]);

test('the roster uses none of the real-looking names agreed in review', () => {
  const digest = (text) => createHash('sha256').update(text).digest('hex').slice(0, 16);

  for (const e of employees) {
    const parts = [e.name, ...e.name.split(/\s+/)].map((t) => t.toLowerCase());

    for (const part of parts) {
      assert.ok(!REAL_LOOKING.has(digest(part)), `${e.id} uses a real-looking name`);
    }
  }
});

test('a planned sprint has only To Do work, some unassigned, and nothing logged', () => {
  const planned = generatePeriod('s:S44', employees, { planned: true });

  assert.deepEqual(planned, generatePeriod('s:S44', employees, { planned: true }));
  assert.equal(planned.demoDate, null);
  assert.ok(planned.items.length > 0);
  assert.ok(planned.items.every((it) => it.status === 'To Do' && it.spentHours === 0));
  assert.ok(planned.items.some((it) => it.assigneeId === null));
  assert.equal(planned.effort.length, 0);
  assert.ok(Object.values(planned.days).every((days) => days.every((d) => d.hours === 0)));
  // the history of the same key is unchanged by the planned mode
  assert.deepEqual(generatePeriod('s:S44', employees), generatePeriod('s:S44', employees, { planned: false }));
});
