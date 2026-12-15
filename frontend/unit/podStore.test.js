import { test, beforeEach } from 'node:test';
import assert from 'node:assert/strict';
import { generatePeriod, seed, seedEmployees } from '../src/modules/utilization/pods/podMock.js';

// A Map-backed localStorage stub, installed before the store module loads (it reads storage on import).
const backing = new Map();
const LEGACY_KEY = 'pulse.demo.podUtilization.v1';

// a v1 value left by the first prototype: the store deletes it on load
backing.set(LEGACY_KEY, JSON.stringify({ version: 1, pods: [], memberships: [] }));

globalThis.localStorage = {
  getItem: (k) => (backing.has(k) ? backing.get(k) : null),
  setItem: (k, v) => backing.set(k, String(v)),
  removeItem: (k) => backing.delete(k),
  clear: () => backing.clear(),
};

const store = await import('../src/modules/utilization/pods/podStore.js');
const {
  DRAFT_POD_ID,
  STORAGE_KEY,
  afterSave,
  classify,
  jqlPreview,
  loadPodState,
  ownershipMatches,
  podState,
  resetAssignments,
  resetDemo,
  savePod,
  simulateAssignment,
  undoAssignment,
  validatePod,
} = store;

const plain = (value) => JSON.parse(JSON.stringify(value));

// what loading the module did, captured before any test or hook runs
const ON_IMPORT = { legacyKept: backing.has(LEGACY_KEY), state: plain(podState) };

function seedState() {
  const { pods, memberships } = seed();

  return { pods, memberships, assignments: [] };
}

function podById(id) {
  return plain(podState.pods.find((p) => p.id === id));
}

function membersOf(podId) {
  return podState.memberships.filter((m) => m.podId === podId).map(({ employeeId }) => ({ employeeId }));
}

const NEW_POD = { name: 'Synthetics', code: 'SYN', leadId: 'e21', active: true, owningPodValue: 'Synthetics' };

test('the v1 key is deleted on load and the seed is used', () => {
  // the module loaded with the v1 value in storage
  assert.equal(ON_IMPORT.legacyKept, false);
  assert.deepEqual(ON_IMPORT.state, seedState());

  backing.set(LEGACY_KEY, '{"version":1}');
  assert.deepEqual(loadPodState(globalThis.localStorage), seedState());
  assert.equal(backing.has(LEGACY_KEY), false);
});

beforeEach(() => {
  resetDemo();
  backing.clear();
});

test('save and reload round-trip, with assignments', () => {
  assert.equal(savePod(NEW_POD, [{ employeeId: 'e21' }]).ok, true);
  assert.equal(simulateAssignment({ itemKey: 'MOTADATA-1001', employeeId: 'e04', hours: 12, at: '2026-12-15T10:00:00Z' }).ok, true);
  assert.ok(backing.has(STORAGE_KEY));

  const reloaded = loadPodState(globalThis.localStorage);

  assert.deepEqual(reloaded, plain(podState));
  assert.ok(reloaded.pods.some((p) => p.code === 'SYN' && p.owningPodValue === 'Synthetics'));
  assert.deepEqual(reloaded.assignments, [{ itemKey: 'MOTADATA-1001', employeeId: 'e04', hours: 12, at: '2026-12-15T10:00:00Z' }]);
  assert.equal(JSON.parse(backing.get(STORAGE_KEY)).version, 2);
});

test('corrupt, outdated or unknown-id data falls back to the seed', () => {
  const { pods, memberships } = seed();

  for (const raw of [
    '{not json',
    JSON.stringify({ version: 1, pods, memberships }),
    JSON.stringify({ version: 2, pods, memberships: [...memberships, { podId: 'rum', employeeId: 'e99' }] }),
    JSON.stringify({ version: 2, pods, memberships: [...memberships, { podId: 'nope', employeeId: 'e04' }] }),
    JSON.stringify({ version: 2, pods: 'nope', memberships }),
    JSON.stringify({ version: 2, pods: pods.map((p) => ({ ...p, owningPodValue: undefined })), memberships }),
  ]) {
    backing.set(STORAGE_KEY, raw);
    assert.deepEqual(loadPodState(globalThis.localStorage), seedState(), raw.slice(0, 60));
  }

  backing.delete(STORAGE_KEY);
  assert.deepEqual(loadPodState(globalThis.localStorage), seedState());
  assert.deepEqual(loadPodState(null), seedState());
});

test('an invalid stored assignment is dropped and the rest kept', () => {
  const { pods, memberships } = seed();
  const good = { itemKey: 'MOTADATA-1001', employeeId: 'e04', hours: 12, at: '2026-12-15T10:00:00Z' };

  backing.set(STORAGE_KEY, JSON.stringify({
    version: 2,
    pods,
    memberships,
    assignments: [
      good,
      { ...good, itemKey: 'MOTADATA-1002', employeeId: 'e99' },
      { ...good, itemKey: 'MOTADATA-1003', hours: 0 },
      { ...good, itemKey: 'MOTADATA-1004', hours: '6' },
      { ...good, itemKey: '' },
      null,
    ],
  }));

  const loaded = loadPodState(globalThis.localStorage);

  assert.deepEqual(loaded.pods, pods);
  assert.deepEqual(loaded.assignments, [good]);
});

test('joining a third POD saves with no percentage check, and the person is Shared in three', () => {
  // e11 is in RUM and Logs
  assert.equal(classify('e11').kind, 'Shared');

  const result = savePod(podById('net'), [...membersOf('net'), { employeeId: 'e11' }]);

  assert.deepEqual(result, { ok: true, id: 'net' });
  assert.deepEqual(classify('e11'), { kind: 'Shared', podIds: ['rum', 'logs', 'net'] });
});

test('classification: Dedicated, Shared and Unassigned over active PODs; an inactive POD is not counted', () => {
  assert.equal(classify('e04').kind, 'Dedicated');
  assert.equal(classify('e12').kind, 'Shared');
  assert.deepEqual(classify('e21'), { kind: 'Unassigned', podIds: [] });

  // e06 is in Logs; a membership of an inactive POD leaves them Dedicated
  assert.equal(savePod({ ...NEW_POD, active: false }, [{ employeeId: 'e06' }]).ok, true);
  assert.deepEqual(classify('e06'), { kind: 'Dedicated', podIds: ['logs'] });

  // a Dedicated Logs member added to Network Monitoring becomes Shared
  assert.equal(savePod(podById('net'), [...membersOf('net'), { employeeId: 'e06' }]).ok, true);
  assert.deepEqual(classify('e06'), { kind: 'Shared', podIds: ['logs', 'net'] });
});

test('an Owning POD value already used, ignoring case, is refused naming the POD', () => {
  const result = savePod({ ...NEW_POD, owningPodValue: 'logs' }, []);

  assert.equal(result.ok, false);
  assert.ok(result.errors.some((e) => e.includes('"Logs"') && e.includes('Logs')), result.errors.join(' | '));
  assert.equal(savePod({ ...NEW_POD, owningPodValue: ' NETWORK ' }, []).ok, false);

  // the POD's own value is not a clash
  assert.equal(savePod(podById('logs'), membersOf('logs')).ok, true);
});

test('name, code, lead, Owning POD value and duplicate members are validated', () => {
  const errors = validatePod({ name: ' ', code: 'x', leadId: 'nobody', active: true, owningPodValue: '  ' }, [
    { employeeId: 'e20' },
    { employeeId: 'e20' },
    { employeeId: 'e99' },
  ]);

  assert.equal(errors.length, 6, errors.join(' | '));
  assert.ok(errors.some((e) => e.includes('more than once')));

  const duplicateCode = savePod({ ...NEW_POD, code: 'LOGS' }, []);
  assert.equal(duplicateCode.ok, false);
  assert.ok(duplicateCode.errors.some((e) => e.includes('LOGS')));
});

test('the JQL preview and the Owning POD match count', () => {
  assert.equal(jqlPreview('Logs'), 'project = MOTADATA AND "Owning POD" = "Logs"');
  assert.equal(jqlPreview('Say "hi"'), 'project = MOTADATA AND "Owning POD" = "Say \\"hi\\""');

  const { items } = generatePeriod('s:S43', seedEmployees());
  const owners = items.map((it) => it.owningPod);
  const logs = items.filter((it) => it.owningPod === 'Logs').length;

  assert.ok(logs > 0);
  assert.equal(ownershipMatches('Logs', items).length, logs);
  assert.equal(ownershipMatches(' logs ', items).length, logs);
  assert.equal(ownershipMatches('Nothing carries this', items).length, 0);
  assert.equal(ownershipMatches('', items).length, 0);
  assert.deepEqual(items.map((it) => it.owningPod), owners, 'counting changes no item');
});

test('simulated assignments: one per item, a re-simulation replaces the earlier one, undo removes one', () => {
  simulateAssignment({ itemKey: 'MOTADATA-1001', employeeId: 'e04', hours: 12, at: 't1' });
  simulateAssignment({ itemKey: 'MOTADATA-1002', employeeId: 'e05', hours: 8, at: 't2' });
  simulateAssignment({ itemKey: 'MOTADATA-1001', employeeId: 'e16', hours: 10, at: 't3' });

  assert.deepEqual(plain(podState.assignments), [
    { itemKey: 'MOTADATA-1002', employeeId: 'e05', hours: 8, at: 't2' },
    { itemKey: 'MOTADATA-1001', employeeId: 'e16', hours: 10, at: 't3' },
  ]);

  assert.equal(simulateAssignment({ itemKey: 'MOTADATA-1003', employeeId: 'e99', hours: 4 }).ok, false);
  assert.equal(simulateAssignment({ itemKey: 'MOTADATA-1003', employeeId: 'e04', hours: 0 }).ok, false);
  assert.equal(podState.assignments.length, 2);

  assert.equal(undoAssignment('MOTADATA-1002'), true);
  assert.equal(undoAssignment('MOTADATA-1002'), false);
  assert.deepEqual(podState.assignments.map((a) => a.itemKey), ['MOTADATA-1001']);
  assert.deepEqual(loadPodState(globalThis.localStorage).assignments.map((a) => a.itemKey), ['MOTADATA-1001']);

  resetAssignments();
  assert.deepEqual(plain(podState.assignments), []);
  assert.equal(podState.pods.length, 3, 'reset assignments keeps PODs');
});

test('reset clears everything: PODs, memberships, assignments and storage', () => {
  savePod(NEW_POD, [{ employeeId: 'e21' }]);
  simulateAssignment({ itemKey: 'MOTADATA-1001', employeeId: 'e04', hours: 12 });
  backing.set(LEGACY_KEY, '{}');
  assert.equal(podState.pods.length, 4);

  resetDemo();

  assert.deepEqual(plain(podState), seedState());
  assert.equal(backing.has(STORAGE_KEY), false);
  assert.equal(backing.has(LEGACY_KEY), false);
});

test('afterSave: a Dedicated Logs member added to NET is Shared in both once saved; a new POD takes the draft id', () => {
  const state = seedState();
  const dedicated = state.memberships
    .filter((m) => m.podId === 'logs')
    .map((m) => m.employeeId)
    .find((id) => classify(id, state).kind === 'Dedicated');
  const net = state.pods.find((p) => p.id === 'net');
  const netMembers = state.memberships.filter((m) => m.podId === 'net').map((m) => ({ employeeId: m.employeeId }));
  const next = afterSave(net, [...netMembers, { employeeId: dedicated }], state);

  assert.equal(classify(dedicated, state).kind, 'Dedicated');
  assert.deepEqual(classify(dedicated, next), { kind: 'Shared', podIds: classify(dedicated, next).podIds });
  assert.deepEqual(new Set(classify(dedicated, next).podIds), new Set(['logs', 'net']));
  // nothing saved
  assert.equal(classify(dedicated, state).kind, 'Dedicated');

  const created = afterSave({ name: 'Security', code: 'SEC', owningPodValue: 'Security' }, [{ employeeId: dedicated }], state);

  assert.ok(created.pods.some((p) => p.id === DRAFT_POD_ID));
  assert.ok(classify(dedicated, created).podIds.includes(DRAFT_POD_ID));

  // an inactive draft does not count
  assert.equal(classify(dedicated, afterSave({ ...net, active: false }, [...netMembers, { employeeId: dedicated }], state)).kind, 'Dedicated');
});
