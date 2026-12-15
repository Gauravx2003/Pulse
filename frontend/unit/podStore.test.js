import { test, beforeEach } from 'node:test';
import assert from 'node:assert/strict';
import { generatePeriod, seed, seedEmployees, OVERALLOCATED_EMPLOYEE_ID } from '../src/modules/utilization/pods/podMock.js';

// A Map-backed localStorage stub, installed before the store module loads (it reads storage on import).
const backing = new Map();

globalThis.localStorage = {
  getItem: (k) => (backing.has(k) ? backing.get(k) : null),
  setItem: (k, v) => backing.set(k, String(v)),
  removeItem: (k) => backing.delete(k),
  clear: () => backing.clear(),
};

const store = await import('../src/modules/utilization/pods/podStore.js');
const { STORAGE_KEY, podState, savePod, resetDemo, loadPodState, allocationTotals, jiraMatches, validatePod } = store;

const plain = (value) => JSON.parse(JSON.stringify(value));

function podById(id) {
  return plain(podState.pods.find((p) => p.id === id));
}

function membersOf(podId) {
  return podState.memberships.filter((m) => m.podId === podId).map(({ employeeId, allocation }) => ({ employeeId, allocation }));
}

beforeEach(() => {
  resetDemo();
  backing.clear();
});

test('starts from the seed when nothing is stored', () => {
  const { pods, memberships } = seed();

  assert.deepEqual(plain(podState), { pods, memberships });
});

test('save and reload round-trip', () => {
  const result = savePod(
    { name: 'Synthetics', code: 'SYN', leadId: 'e05', active: true, jira: { projects: ['SYN'], components: [] } },
    [{ employeeId: 'e05', allocation: 1 }],
  );

  // e05 is already at 100% in RUM, so even a 1% share is refused; save the POD with no members instead.
  assert.equal(result.ok, false);

  const ok = savePod(
    { name: 'Synthetics', code: 'SYN', leadId: 'e05', active: true, jira: { projects: ['SYN'], components: [] } },
    [],
  );

  assert.equal(ok.ok, true);
  assert.ok(backing.has(STORAGE_KEY));

  const reloaded = loadPodState(globalThis.localStorage);

  assert.deepEqual(reloaded, plain(podState));
  assert.ok(reloaded.pods.some((p) => p.code === 'SYN'));
});

test('a corrupt, outdated or unknown-employee value falls back to the seed', () => {
  const { pods, memberships } = seed();
  const expected = { pods, memberships };

  for (const raw of [
    '{not json',
    JSON.stringify({ version: 2, pods, memberships }),
    JSON.stringify({ version: 1, pods, memberships: [...memberships, { podId: 'rum', employeeId: 'e99', allocation: 10 }] }),
    JSON.stringify({ version: 1, pods: 'nope', memberships }),
  ]) {
    backing.set(STORAGE_KEY, raw);
    assert.deepEqual(loadPodState(globalThis.localStorage), expected, raw.slice(0, 40));
  }

  backing.delete(STORAGE_KEY);
  assert.deepEqual(loadPodState(globalThis.localStorage), expected);
  assert.deepEqual(loadPodState(null), expected);
});

test('the 60% + 50% save is refused, naming the person at 110%', () => {
  // The seeded engineer sits at 60% in RUM and 50% in Logs. Saving Logs unchanged is refused.
  const before = plain(podState);
  const result = savePod(podById('logs'), membersOf('logs'));
  const name = seedEmployees().find((e) => e.id === OVERALLOCATED_EMPLOYEE_ID).name;

  assert.equal(result.ok, false);
  assert.ok(result.errors.some((e) => e.includes(name) && e.includes('110%')), result.errors.join(' | '));
  assert.deepEqual(plain(podState), before);
  assert.equal(backing.has(STORAGE_KEY), false);
});

test('an edit to a POD the 110% engineer is not in is allowed, and changes capacity inputs', () => {
  assert.equal(membersOf('net').some((m) => m.employeeId === OVERALLOCATED_EMPLOYEE_ID), false);

  const members = membersOf('net').map((m) => (m.employeeId === 'e18' ? { ...m, allocation: 80 } : m));
  const result = savePod(podById('net'), members);

  assert.deepEqual(result, { ok: true, id: 'net' });
  assert.equal(podState.memberships.find((m) => m.podId === 'net' && m.employeeId === 'e18').allocation, 80);
});

test('fixing the 110% engineer lets their POD save', () => {
  const members = membersOf('logs').map((m) => (m.employeeId === OVERALLOCATED_EMPLOYEE_ID ? { ...m, allocation: 40 } : m));

  assert.equal(savePod(podById('logs'), members).ok, true);
});

test('a duplicate code is refused', () => {
  const result = savePod({ name: 'Another', code: 'LOGS', leadId: 'e05', active: true, jira: { projects: [], components: [] } }, []);

  assert.equal(result.ok, false);
  assert.ok(result.errors.some((e) => e.includes('LOGS')));
});

test('name, code format, lead and allocation range are validated', () => {
  const errors = validatePod({ name: ' ', code: 'x', leadId: 'nobody', active: true, jira: { projects: [], components: [] } }, [
    { employeeId: 'e20', allocation: 0 },
    { employeeId: 'e15', allocation: 1.5 },
  ]);

  assert.equal(errors.length, 5, errors.join(' | '));
});

test('a mapping claimed by another POD is refused', () => {
  const draft = { name: 'Tracing', code: 'TRC', leadId: 'e05', active: true, jira: { projects: ['RUM'], components: ['Tracing'] } };
  const result = savePod(draft, []);

  assert.equal(result.ok, false);
  assert.ok(result.errors.some((e) => e.includes('RUM / Tracing') && e.includes('RUM / APM')), result.errors.join(' | '));

  // A whole-project claim overlaps every component of that project.
  assert.equal(savePod({ ...draft, jira: { projects: ['NET'], components: [] } }, []).ok, false);

  // An unclaimed component of the same project is fine.
  assert.equal(savePod({ ...draft, jira: { projects: ['RUM'], components: ['Dashboards'] } }, []).ok, true);
});

test('allocationTotals adds the draft over the other PODs', () => {
  const saved = allocationTotals({ podId: 'logs', members: membersOf('logs') });

  assert.equal(saved[OVERALLOCATED_EMPLOYEE_ID], 110);

  const edited = allocationTotals({ podId: 'logs', members: [{ employeeId: OVERALLOCATED_EMPLOYEE_ID, allocation: 30 }] });

  assert.equal(edited[OVERALLOCATED_EMPLOYEE_ID], 90);
  assert.equal(edited.e06, undefined);

  const fresh = allocationTotals({ members: [{ employeeId: 'e04', allocation: 20 }] }, [{ podId: 'rum', employeeId: 'e04', allocation: 100 }]);

  assert.deepEqual(fresh, { e04: 120 });
});

test('jiraMatches counts matches and never changes podId', () => {
  const { items } = generatePeriod('s:S43', seedEmployees());
  const owners = items.map((it) => it.podId);
  const expected = items.filter((it) => it.project === 'LOG' && it.component === 'Search').length;

  assert.ok(expected > 0);
  assert.equal(jiraMatches({ projects: ['LOG'], components: ['Search'] }, items), expected);
  assert.equal(jiraMatches({ projects: ['LOG'], components: [] }, items), items.filter((it) => it.project === 'LOG').length);
  assert.equal(jiraMatches({ projects: [], components: ['Search'] }, items), 0);
  assert.deepEqual(items.map((it) => it.podId), owners);
});

test('reset restores the seed', () => {
  savePod({ name: 'Synthetics', code: 'SYN', leadId: 'e05', active: true, jira: { projects: [], components: [] } }, []);
  assert.equal(podState.pods.length, 4);

  resetDemo();

  const { pods, memberships } = seed();

  assert.deepEqual(plain(podState), { pods, memberships });
  assert.equal(backing.has(STORAGE_KEY), false);
});
