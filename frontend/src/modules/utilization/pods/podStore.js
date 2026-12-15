/**
 * POD utilization prototype: demo configuration store (change pod-utilization-prototype, design decisions 7 and 8).
 *
 * Holds the editable `{ pods, memberships }` in a module-level reactive object, persisted in `localStorage` under
 * `pulse.demo.podUtilization.v1`. Employees, items and effort are never stored: they always come from the seed and
 * the period generator, so stored state cannot contradict them.
 *
 * Validation, totals and the Jira match count are pure exported helpers. The only Vue import is `reactive`
 * (which loads under `node --test` as well), so the unit tests exercise this module as is.
 */
import { reactive } from 'vue';
import { seed, seedEmployees } from './podMock.js';

export const STORAGE_KEY = 'pulse.demo.podUtilization.v1';

export const STORAGE_VERSION = 1;

export const MAX_TOTAL_ALLOCATION = 100;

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

  return { pods, memberships };
}

function isStringArray(value) {
  return Array.isArray(value) && value.every((v) => typeof v === 'string');
}

function isValidPod(pod) {
  return Boolean(pod)
    && typeof pod.id === 'string'
    && typeof pod.code === 'string'
    && typeof pod.name === 'string'
    && typeof pod.active === 'boolean'
    && (pod.leadId === null || Boolean(EMPLOYEES_BY_ID[pod.leadId]))
    && Boolean(pod.jira)
    && isStringArray(pod.jira.projects)
    && isStringArray(pod.jira.components);
}

/**
 * The stored configuration, or `null` when it cannot be used: not an object, a different version, a malformed
 * POD, a duplicate POD id, or a membership naming an unknown POD or employee.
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

  const membershipsOk = data.memberships.every((m) => m
    && podIds.has(m.podId)
    && Boolean(EMPLOYEES_BY_ID[m.employeeId])
    && Number.isInteger(m.allocation));

  if (!membershipsOk) {
    return null;
  }

  return {
    pods: data.pods,
    memberships: data.memberships.map(({ podId, employeeId, allocation }) => ({ podId, employeeId, allocation })),
  };
}

/** The configuration in `store`, or the seed when the key is missing, unreadable or unusable. */
export function loadPodState(store = storage()) {
  let raw = null;

  try {
    raw = store ? store.getItem(STORAGE_KEY) : null;
  } catch {
    raw = null;
  }

  return (raw !== null && parseStored(raw)) || seedState();
}

function persist(state) {
  try {
    storage()?.setItem(STORAGE_KEY, JSON.stringify({ version: STORAGE_VERSION, pods: state.pods, memberships: state.memberships }));
  } catch {
    // not persisted; the in-memory configuration still applies for this page view
  }
}

/** The live demo configuration: `{ pods, memberships }`. Read it; change it only through `savePod` or `resetDemo`. */
export const podState = reactive(loadPodState());

function replaceState(next) {
  podState.pods = next.pods;
  podState.memberships = next.memberships;
}

// ---------------------------------------------------------------------------------------------------------------
// Pure helpers

/**
 * Each person's total allocation across PODs, with the draft's unsaved members replacing the saved memberships
 * of the POD being edited. `draft` is `{ podId, members: [{ employeeId, allocation }] }`; a new POD has no
 * `podId`. Returns `{ [employeeId]: percent }`.
 */
export function allocationTotals(draft, memberships = podState.memberships) {
  const totals = {};
  const add = (employeeId, allocation) => {
    totals[employeeId] = (totals[employeeId] ?? 0) + (Number(allocation) || 0);
  };

  for (const m of memberships) {
    if (!draft?.podId || m.podId !== draft.podId) {
      add(m.employeeId, m.allocation);
    }
  }

  for (const m of draft?.members ?? []) {
    add(m.employeeId, m.allocation);
  }

  return totals;
}

/** The (project, component) pairs a mapping claims. A mapping with no component claims the whole project. */
function mappingPairs(mapping) {
  const projects = mapping?.projects ?? [];
  const components = mapping?.components?.length ? mapping.components : ['*'];

  return projects.flatMap((project) => components.map((component) => ({ project, component })));
}

function pairsOverlap(a, b) {
  return a.project === b.project && (a.component === '*' || b.component === '*' || a.component === b.component);
}

/**
 * How many mock items a Jira mapping matches: the item's project is mapped, and its component is mapped (or the
 * mapping names no component). Counting only: it never changes an item's `podId` (design decision 7).
 */
export function jiraMatches(mapping, items) {
  const pairs = mappingPairs(mapping);

  if (!pairs.length) {
    return 0;
  }

  return (items ?? []).filter((it) => pairs.some((p) => pairsOverlap(p, { project: it.project, component: it.component }))).length;
}

function employeeName(id) {
  return EMPLOYEES_BY_ID[id]?.name ?? id;
}

/**
 * The reasons a POD cannot be saved, as messages; an empty list means it can. `pod` is
 * `{ id?, name, code, leadId, active, jira }` (no `id` for a new POD) and `members` is
 * `[{ employeeId, allocation }]`. `context` is `{ pods, memberships }`.
 */
export function validatePod(pod, members, context = podState) {
  const errors = [];
  const others = context.pods.filter((p) => p.id !== pod?.id);
  const name = String(pod?.name ?? '').trim();
  const code = String(pod?.code ?? '').trim();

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

    if (!Number.isInteger(m.allocation) || m.allocation < 1 || m.allocation > 100) {
      errors.push(`${employeeName(m.employeeId)}: allocation must be a whole number from 1 to 100.`);
    }
  }

  // Only members of the POD being edited block the save (design decision 7).
  const totals = allocationTotals({ podId: pod?.id, members: members ?? [] }, context.memberships);

  for (const employeeId of seen) {
    const total = totals[employeeId];

    if (total > MAX_TOTAL_ALLOCATION) {
      errors.push(`${employeeName(employeeId)} is at ${total}% across PODs (${total - MAX_TOTAL_ALLOCATION}% over).`);
    }
  }

  const claimed = mappingPairs(pod?.jira);

  for (const other of others) {
    const theirs = mappingPairs(other.jira);
    const clash = claimed.find((a) => theirs.some((b) => pairsOverlap(a, b)));

    if (clash) {
      const label = clash.component === '*' ? clash.project : `${clash.project} / ${clash.component}`;
      errors.push(`The Jira mapping ${label} is already claimed by ${other.name}.`);
    }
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
    jira: { projects: [...(pod.jira?.projects ?? [])], components: [...(pod.jira?.components ?? [])] },
  };

  const exists = podState.pods.some((p) => p.id === id);
  const pods = exists ? podState.pods.map((p) => (p.id === id ? saved : p)) : [...podState.pods, saved];
  const memberships = [
    ...podState.memberships.filter((m) => m.podId !== id),
    ...members.map((m) => ({ podId: id, employeeId: m.employeeId, allocation: m.allocation })),
  ];

  replaceState({ pods, memberships });
  persist(podState);

  return { ok: true, id };
}

/** Deletes the stored configuration and restores the seed. */
export function resetDemo() {
  try {
    storage()?.removeItem(STORAGE_KEY);
  } catch {
    // nothing stored to remove
  }

  replaceState(seedState());
}
