/**
 * POD utilization prototype: demo configuration store (change pod-utilization-prototype, design decisions 8, 12
 * and 13).
 *
 * Holds the editable `{ pods, memberships, assignments }` in a module-level reactive object, persisted in
 * `localStorage` under `pulse.demo.podUtilization.v2`. The first prototype's v1 key is deleted on load. Employees,
 * items and effort are never stored: they always come from the seed and the period generator, so stored state
 * cannot contradict them. There is no percentage allocation anywhere.
 *
 * Validation, classification, the Owning POD match and the JQL preview are pure exported helpers. The only Vue
 * import is `reactive` (which loads under `node --test` as well), so the unit tests exercise this module as is.
 */
import { reactive } from 'vue';
import { PROJECT, seed, seedEmployees } from './podMock.js';

export const STORAGE_KEY = 'pulse.demo.podUtilization.v2';

export const STORAGE_VERSION = 2;

/** Keys of earlier prototype versions, removed on load (decision 12). */
export const LEGACY_KEYS = ['pulse.demo.podUtilization.v1'];

/** The proposed single-select Jira field a POD's ownership is configured on (decision 5). */
export const OWNING_POD_FIELD = 'Owning POD';

const CODE_PATTERN = /^[A-Z]{2,8}$/;

const EMPLOYEES = seedEmployees();

const EMPLOYEES_BY_ID = Object.fromEntries(EMPLOYEES.map((e) => [e.id, e]));

// ---------------------------------------------------------------------------------------------------------------
// Storage

function storage() {
  try {
    return globalThis.localStorage ?? null;
  } catch {
    return null;
  }
}

function seedState() {
  const { pods, memberships } = seed();

  return { pods, memberships, assignments: [] };
}

function same(a, b) {
  return String(a ?? '').trim().toLowerCase() === String(b ?? '').trim().toLowerCase();
}

function isValidPod(pod) {
  return Boolean(pod)
    && typeof pod.id === 'string'
    && typeof pod.code === 'string'
    && typeof pod.name === 'string'
    && typeof pod.active === 'boolean'
    && (pod.leadId === null || Boolean(EMPLOYEES_BY_ID[pod.leadId]))
    && typeof pod.owningPodValue === 'string'
    && pod.owningPodValue.trim() !== '';
}

function isValidAssignment(a) {
  return Boolean(a)
    && typeof a.itemKey === 'string'
    && a.itemKey !== ''
    && Boolean(EMPLOYEES_BY_ID[a.employeeId])
    && typeof a.hours === 'number'
    && Number.isFinite(a.hours)
    && a.hours > 0
    && typeof a.at === 'string';
}

/** One entry per item: a later entry for the same item replaces the earlier one, keeping the later position. */
function onePerItem(assignments) {
  const out = [];

  for (const a of assignments) {
    const at = out.findIndex((x) => x.itemKey === a.itemKey);

    if (at >= 0) {
      out.splice(at, 1);
    }

    out.push(a);
  }

  return out;
}

/**
 * The stored configuration, or `null` when it cannot be used: not an object, a different version, a malformed POD,
 * a duplicate POD id, or a membership naming an unknown POD or employee. Invalid assignments are dropped on their
 * own; they never discard the rest (decision 12).
 */
export function parseStored(raw) {
  let data;

  try {
    data = JSON.parse(raw);
  } catch {
    return null;
  }

  if (!data || data.version !== STORAGE_VERSION || !Array.isArray(data.pods) || !Array.isArray(data.memberships)) {
    return null;
  }

  if (!data.pods.every(isValidPod)) {
    return null;
  }

  const podIds = new Set(data.pods.map((p) => p.id));

  if (podIds.size !== data.pods.length) {
    return null;
  }

  const membershipsOk = data.memberships.every((m) => m && podIds.has(m.podId) && Boolean(EMPLOYEES_BY_ID[m.employeeId]));

  if (!membershipsOk) {
    return null;
  }

  const assignments = Array.isArray(data.assignments) ? data.assignments.filter(isValidAssignment) : [];

  return {
    pods: data.pods.map(({ id, code, name, leadId, active, owningPodValue }) => ({ id, code, name, leadId, active, owningPodValue })),
    memberships: data.memberships.map(({ podId, employeeId }) => ({ podId, employeeId })),
    assignments: onePerItem(assignments.map(({ itemKey, employeeId, hours, at }) => ({ itemKey, employeeId, hours, at }))),
  };
}

/**
 * The configuration in `store`, or the seed when the key is missing, unreadable or unusable. The legacy keys are
 * removed from `store` first.
 */
export function loadPodState(store = storage()) {
  let raw = null;

  try {
    for (const key of LEGACY_KEYS) {
      store?.removeItem(key);
    }

    raw = store ? store.getItem(STORAGE_KEY) : null;
  } catch {
    raw = null;
  }

  return (raw !== null && parseStored(raw)) || seedState();
}

function persist(state) {
  try {
    storage()?.setItem(
      STORAGE_KEY,
      JSON.stringify({ version: STORAGE_VERSION, pods: state.pods, memberships: state.memberships, assignments: state.assignments }),
    );
  } catch {
    // not persisted; the in-memory configuration still applies for this page view
  }
}

/**
 * The live demo configuration: `{ pods, memberships, assignments }`. Read it; change it only through `savePod`,
 * the assignment actions or `resetDemo`.
 */
export const podState = reactive(loadPodState());

function replaceState(next) {
  podState.pods = next.pods;
  podState.memberships = next.memberships;
  podState.assignments = next.assignments;
}

// ---------------------------------------------------------------------------------------------------------------
// Pure helpers

/**
 * A person's classification over the active PODs (decision 4): one membership is Dedicated, two or more Shared, none
 * Unassigned. Derived, never stored. Returns `{ kind: 'Dedicated' | 'Shared' | 'Unassigned', podIds }`, with the
 * active POD ids in the order of `context.pods`.
 */
export function classify(employeeId, context = podState) {
  const mine = new Set((context.memberships ?? []).filter((m) => m.employeeId === employeeId).map((m) => m.podId));
  const podIds = (context.pods ?? []).filter((p) => p.active !== false && mine.has(p.id)).map((p) => p.id);
  const kind = podIds.length === 0 ? 'Unassigned' : podIds.length === 1 ? 'Dedicated' : 'Shared';

  return { kind, podIds };
}

/** The id a POD being created has in `afterSave`, until `savePod` gives it a real one. */
export const DRAFT_POD_ID = '__draft';

/**
 * The configuration as it will be once a draft POD is saved (Manage PODs shows each member's classification "after
 * save"): `{ pods, memberships }` with the draft's details and members in place of the stored ones. A new POD (no
 * `id`) takes `DRAFT_POD_ID`. Pure: nothing is saved.
 */
export function afterSave(pod, members, context = podState) {
  const id = pod?.id && context.pods.some((p) => p.id === pod.id) ? pod.id : DRAFT_POD_ID;
  const draft = { ...pod, id, active: pod?.active !== false };

  return {
    pods: [...context.pods.filter((p) => p.id !== id), draft],
    memberships: [
      ...context.memberships.filter((m) => m.podId !== id),
      ...[...new Set((members ?? []).map((m) => m.employeeId))].map((employeeId) => ({ podId: id, employeeId })),
    ],
  };
}

/**
 * The items whose Owning POD value equals `value`, ignoring case and surrounding spaces (decision 5). Counting only:
 * it never changes an item. An empty value matches nothing.
 */
export function ownershipMatches(value, items) {
  if (!String(value ?? '').trim()) {
    return [];
  }

  return (items ?? []).filter((it) => it.owningPod != null && same(it.owningPod, value));
}

/** The read-only JQL a POD's mapping stands for: `project = MOTADATA AND "Owning POD" = "<value>"`. */
export function jqlPreview(value) {
  const escaped = String(value ?? '').trim().replace(/\\/g, '\\\\').replace(/"/g, '\\"');

  return `project = ${PROJECT} AND "${OWNING_POD_FIELD}" = "${escaped}"`;
}

function employeeName(id) {
  return EMPLOYEES_BY_ID[id]?.name ?? id;
}

/**
 * The reasons a POD cannot be saved, as messages; an empty list means it can (decision 13). `pod` is
 * `{ id?, name, code, leadId, active, owningPodValue }` (no `id` for a new POD) and `members` is
 * `[{ employeeId }]`. `context` is `{ pods, memberships }`. There is no percentage and no limit on how many PODs a
 * person joins.
 */
export function validatePod(pod, members, context = podState) {
  const errors = [];
  const others = context.pods.filter((p) => p.id !== pod?.id);
  const name = String(pod?.name ?? '').trim();
  const code = String(pod?.code ?? '').trim();
  const value = String(pod?.owningPodValue ?? '').trim();

  if (!name) {
    errors.push('Enter a POD name.');
  }

  if (!CODE_PATTERN.test(code)) {
    errors.push('Enter a code of 2–8 uppercase letters.');
  } else if (others.some((p) => p.code === code)) {
    errors.push(`The code ${code} is already used by another POD.`);
  }

  if (!pod?.leadId || !EMPLOYEES_BY_ID[pod.leadId]) {
    errors.push('Choose a lead from the roster.');
  }

  if (!value) {
    errors.push(`Enter the ${OWNING_POD_FIELD} value.`);
  } else {
    const clash = others.find((p) => same(p.owningPodValue, value));

    if (clash) {
      errors.push(`The ${OWNING_POD_FIELD} value "${clash.owningPodValue}" is already used by ${clash.name}.`);
    }
  }

  const seen = new Set();

  for (const m of members ?? []) {
    if (!EMPLOYEES_BY_ID[m.employeeId]) {
      errors.push(`Unknown member ${m.employeeId}.`);
      continue;
    }

    if (seen.has(m.employeeId)) {
      errors.push(`${employeeName(m.employeeId)} is listed more than once.`);
    }

    seen.add(m.employeeId);
  }

  return errors;
}

function newPodId(code, pods) {
  const base = code.toLowerCase();
  let id = base;
  let n = 2;

  while (pods.some((p) => p.id === id)) {
    id = `${base}-${n}`;
    n += 1;
  }

  return id;
}

// ---------------------------------------------------------------------------------------------------------------
// Actions

/**
 * Validates and saves a POD with its members. Returns `{ ok: false, errors }` and changes nothing when invalid,
 * or `{ ok: true, id }` after updating the live state and persisting it.
 */
export function savePod(pod, members) {
  const errors = validatePod(pod, members, podState);

  if (errors.length) {
    return { ok: false, errors };
  }

  const code = pod.code.trim();
  const id = pod.id && podState.pods.some((p) => p.id === pod.id) ? pod.id : newPodId(code, podState.pods);
  const saved = {
    id,
    code,
    name: pod.name.trim(),
    leadId: pod.leadId,
    active: pod.active !== false,
    owningPodValue: pod.owningPodValue.trim(),
  };

  const exists = podState.pods.some((p) => p.id === id);
  const pods = exists ? podState.pods.map((p) => (p.id === id ? saved : p)) : [...podState.pods, saved];
  const memberships = [
    ...podState.memberships.filter((m) => m.podId !== id),
    ...(members ?? []).map((m) => ({ podId: id, employeeId: m.employeeId })),
  ];

  replaceState({ pods, memberships, assignments: podState.assignments });
  persist(podState);

  return { ok: true, id };
}

/**
 * Records a simulated assignment `{ itemKey, employeeId, hours }` (decision 8). An item is assigned at most once:
 * re-simulating replaces the earlier entry and moves it to the end, so later assignments apply after it. Nothing
 * reaches Jira. Returns `{ ok: false, errors }` for an unknown person, a missing key or hours that are not positive,
 * or `{ ok: true, assignment }`.
 */
export function simulateAssignment({ itemKey, employeeId, hours, at } = {}) {
  const assignment = {
    itemKey: String(itemKey ?? ''),
    employeeId,
    hours: Number(hours),
    at: typeof at === 'string' ? at : new Date().toISOString(),
  };
  const errors = [];

  if (!assignment.itemKey) {
    errors.push('Choose a ticket.');
  }

  if (!EMPLOYEES_BY_ID[employeeId]) {
    errors.push('Choose a person from the roster.');
  }

  if (!Number.isFinite(assignment.hours) || assignment.hours <= 0) {
    errors.push('Enter the hours to assign, above 0.');
  }

  if (errors.length) {
    return { ok: false, errors };
  }

  podState.assignments = onePerItem([...podState.assignments, assignment]);
  persist(podState);

  return { ok: true, assignment };
}

/** Removes the simulated assignment of one item. Returns whether there was one. */
export function undoAssignment(itemKey) {
  const before = podState.assignments.length;
  podState.assignments = podState.assignments.filter((a) => a.itemKey !== itemKey);

  if (podState.assignments.length === before) {
    return false;
  }

  persist(podState);
  return true;
}

/** Removes every simulated assignment, keeping PODs and memberships. */
export function resetAssignments() {
  podState.assignments = [];
  persist(podState);
}

/** Deletes the stored configuration (and any legacy key), restores the seed and clears every assignment. */
export function resetDemo() {
  try {
    const store = storage();
    store?.removeItem(STORAGE_KEY);

    for (const key of LEGACY_KEYS) {
      store?.removeItem(key);
    }
  } catch {
    // nothing stored to remove
  }

  replaceState(seedState());
}
