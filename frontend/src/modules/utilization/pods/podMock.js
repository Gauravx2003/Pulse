/**
 * POD utilization prototype: seed and period generator (change pod-utilization-prototype, design decision 4).
 *
 * Demo data only. Every person here is fictional, and every issue key uses a mock prefix (RUM-, LOG-, NET-).
 * Nothing is read from Jira or Pulse records. Pure JavaScript with no Vue import, so `node --test` loads it as is.
 *
 * Membership and ownership are separate: a membership says who plans time for a POD, and an item's single
 * `podId` says which POD owns the ticket. Effort counts toward a POD only through the items it owns.
 */

export const ROLES = ['PMG', 'Backend', 'Frontend', 'QA'];

export const STATUSES = ['To Do', 'In Progress', 'In Review', 'In QA', 'Blocked', 'Done'];

export const ITEM_TYPES = ['Story', 'Task', 'Bug'];

export const SEVERITIES = ['Critical', 'High', 'Medium', 'Low'];

/**
 * Contribution activity types (design decisions 4 and 11). Every effort entry carries exactly one. A work type is a
 * kind of work, not a role: any primary role can log any type.
 */
export const WORK_TYPES = [
  { key: 'requirements', label: 'Requirements & Analysis' },
  { key: 'implementation', label: 'Implementation' },
  { key: 'testing', label: 'Testing & Validation' },
  { key: 'support', label: 'Support & Bug Fixes' },
  { key: 'other', label: 'Other Activities' },
];

const DAILY_HOURS = 8;

const EMPLOYEES = [
  ['e01', 'Nikunj Patel', 'PMG'],
  ['e02', 'Deven Chopra', 'PMG'],
  ['e03', 'Umang Sharma', 'PMG'],
  ['e04', 'Vatsal Rathi', 'Backend'],
  ['e05', 'Romil Patel', 'Backend'],
  ['e06', 'Shyam Hinsu', 'Backend'],
  ['e07', 'Vrushti Mehta', 'Backend'],
  ['e08', 'Nandini Shah', 'Backend'],
  ['e09', 'Krupen Patel', 'Backend'],
  ['e10', 'Shaunak Mehta', 'Backend'],
  ['e11', 'Shiven Patel', 'Frontend'],
  ['e12', 'Jyot Patel', 'Frontend'],
  ['e13', 'Vismit Mandlik', 'Frontend'],
  ['e14', 'Ashish Singh', 'Frontend'],
  ['e15', 'Jay Patel', 'Frontend'],
  ['e16', 'Pratham Raval', 'QA'],
  ['e17', 'Kunj Patel', 'QA'],
  ['e18', 'Smit Prajapati', 'QA'],
  ['e19', 'Darshan Parmar', 'QA'],
  ['e20', 'Harekrushn Tejani', 'QA'],
].map(([id, name, role]) => ({ id, name, role, dailyHours: DAILY_HOURS }));

const PODS = [
  {
    id: 'rum',
    code: 'RUM',
    name: 'RUM / APM',
    leadId: 'e01',
    active: true,
    jira: { projects: ['RUM'], components: ['Agent', 'Tracing'] },
  },
  {
    id: 'logs',
    code: 'LOGS',
    name: 'Logs',
    leadId: 'e02',
    active: true,
    jira: { projects: ['LOG'], components: ['Ingest', 'Search'] },
  },
  {
    id: 'net',
    code: 'NET',
    name: 'Network Monitoring',
    leadId: 'e03',
    active: true,
    jira: { projects: ['NET'], components: ['Flows', 'Topology'] },
  },
];

/**
 * Seed memberships. Frontend is shared across PODs. Priya Calloway (e13) sits at 60% + 50% = 110%: a plan that
 * predates the allocation guard (design decision 7), so Shared resources can show Overallocated.
 */
const MEMBERSHIPS = [
  ['rum', 'e01', 100],
  ['rum', 'e04', 100],
  ['rum', 'e05', 100],
  ['rum', 'e10', 50],
  ['rum', 'e16', 100],
  ['rum', 'e19', 50],
  ['rum', 'e11', 50],
  ['rum', 'e12', 40],
  ['rum', 'e13', 60],
  ['rum', 'e14', 50],

  ['logs', 'e02', 100],
  ['logs', 'e06', 100],
  ['logs', 'e07', 100],
  ['logs', 'e10', 50],
  ['logs', 'e17', 100],
  ['logs', 'e20', 100],
  ['logs', 'e11', 50],
  ['logs', 'e12', 40],
  ['logs', 'e13', 50],
  ['logs', 'e14', 50],
  ['logs', 'e15', 40],

  ['net', 'e03', 100],
  ['net', 'e08', 100],
  ['net', 'e09', 100],
  ['net', 'e18', 100],
  ['net', 'e19', 50],
  ['net', 'e12', 20],
  ['net', 'e15', 40],
].map(([podId, employeeId, allocation]) => ({ podId, employeeId, allocation }));

/** The employee seeded above 100% (design decision 7). */
export const OVERALLOCATED_EMPLOYEE_ID = 'e13';

/** A fresh copy of the seed: { employees, pods, memberships }. Callers may mutate it. */
export function seed() {
  return structuredClone({ employees: EMPLOYEES, pods: PODS, memberships: MEMBERSHIPS });
}

/** The fictional roster. Always regenerated, never stored (design decision 8). */
export function seedEmployees() {
  return structuredClone(EMPLOYEES);
}

// ---------------------------------------------------------------------------------------------------------------
// Deterministic randomness

const SALT = 'pods-v1';

/** A 32-bit string hash (FNV-1a). */
export function hash(text) {
  let h = 0x811c9dc5;

  for (let i = 0; i < text.length; i += 1) {
    h ^= text.charCodeAt(i);
    h = Math.imul(h, 0x01000193);
  }

  return h >>> 0;
}

/** mulberry32: a small seeded PRNG returning floats in [0, 1). */
export function mulberry32(seedValue) {
  let a = seedValue >>> 0;

  return () => {
    a = (a + 0x6d2b79f5) >>> 0;
    let t = a;
    t = Math.imul(t ^ (t >>> 15), t | 1);
    t ^= t + Math.imul(t ^ (t >>> 7), t | 61);
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
  };
}

function makeRandom(periodKey, part) {
  const next = mulberry32(hash(`${periodKey}:${SALT}:${part}`));

  const rnd = {
    next,
    between: (lo, hi) => lo + next() * (hi - lo),
    int: (lo, hi) => lo + Math.floor(next() * (hi - lo + 1)),
    chance: (p) => next() < p,
    pick: (list) => list[Math.floor(next() * list.length)],
    weighted: (pairs) => {
      const total = pairs.reduce((s, [, w]) => s + w, 0);
      let r = next() * total;

      for (const [value, w] of pairs) {
        r -= w;

        if (r < 0) {
          return value;
        }
      }

      return pairs[pairs.length - 1][0];
    },
  };

  return rnd;
}

// ---------------------------------------------------------------------------------------------------------------
// Working days

const DAY_MS = 86400000;

function iso(ms) {
  return new Date(ms).toISOString().slice(0, 10);
}

function isWeekday(ms) {
  const d = new Date(ms).getUTCDay();
  return d !== 0 && d !== 6;
}

/** The `count` weekdays ending on or before `endMs`, oldest first. */
function weekdaysEnding(endMs, count) {
  const days = [];
  let ms = endMs;

  while (days.length < count) {
    if (isWeekday(ms)) {
      days.push(iso(ms));
    }

    ms -= DAY_MS;
  }

  return days.reverse();
}

// Sprint 1 starts on this Monday; sprints are two weeks long.
const SPRINT_EPOCH = Date.UTC(2025, 0, 6);

function sprintDays(token) {
  const n = Number(String(token).replace(/\D/g, ''));
  const index = Number.isFinite(n) && n > 0 ? n - 1 : hash(String(token)) % 80;
  const endFriday = SPRINT_EPOCH + index * 14 * DAY_MS + 11 * DAY_MS;

  return weekdaysEnding(endFriday, 10);
}

function monthDays(token) {
  const match = /^(\d{4})-(\d{2})$/.exec(String(token));

  if (!match) {
    return null;
  }

  const year = Number(match[1]);
  const month = Number(match[2]) - 1;
  const days = [];

  for (let ms = Date.UTC(year, month, 1); new Date(ms).getUTCMonth() === month; ms += DAY_MS) {
    if (isWeekday(ms)) {
      days.push(iso(ms));
    }
  }

  return days;
}

function releaseDays(token, sprintCount) {
  const count = Number.isInteger(sprintCount) && sprintCount > 0 ? sprintCount * 10 : 30;
  // A Friday in 2026, seeded from the release name.
  const endFriday = Date.UTC(2026, 0, 2) + (hash(`release:${token}`) % 50) * 7 * DAY_MS;

  return weekdaysEnding(endFriday, count);
}

/**
 * The kind and working days of a period key (`s:S43`, `m:2026-09`, `r:8.2`). An unknown key is treated as a
 * sprint seeded from the key, so every key has data.
 */
export function periodDays(periodKey, options = {}) {
  const [kind, token = ''] = String(periodKey ?? '').split(':');

  if (kind === 'm') {
    const days = monthDays(token);

    if (days) {
      return { kind: 'month', workingDays: days };
    }
  }

  if (kind === 'r') {
    return { kind: 'release', workingDays: releaseDays(token, options.sprintCount) };
  }

  return { kind: 'sprint', workingDays: sprintDays(kind === 's' ? token : String(periodKey ?? '')) };
}

// ---------------------------------------------------------------------------------------------------------------
// Behaviour profiles (design decision 4)

const PROFILES = {
  rum: { completion: 0.85, effort: [0.82, 0.95], blocked: [0, 1], stale: [0, 1], productionBug: 0.35 },
  logs: { completion: 0.6, effort: [0.85, 1.0], blocked: [2, 4], stale: [3, 5], productionBug: 0.5 },
  net: { completion: 0.75, effort: [0.55, 0.65], blocked: [0, 1], stale: [0, 1], productionBug: 0.25 },
};

// Where each primary role tends to spend its effort: a tendency of the mock, never a rule or a target. Every role
// does some of every work type, which is what makes the PODs cross-functional.
const ACTIVITY_TENDENCY = {
  PMG: [['requirements', 52], ['implementation', 10], ['testing', 14], ['support', 6], ['other', 18]],
  Backend: [['requirements', 9], ['implementation', 68], ['testing', 11], ['support', 5], ['other', 7]],
  Frontend: [['requirements', 7], ['implementation', 70], ['testing', 12], ['support', 4], ['other', 7]],
  QA: [['requirements', 10], ['implementation', 14], ['testing', 60], ['support', 9], ['other', 7]],
};

// Effort on a Bug item is often support and bug fixing, whoever does it.
const BUG_SUPPORT_SHARE = 0.45;

// Shared Frontend engineers work at 115–135% of their combined allocation (overloaded), except on Network
// Monitoring, which keeps its underutilized profile.
const FRONTEND_EFFORT = [1.15, 1.35];

const PREFIX = { rum: 'RUM', logs: 'LOG', net: 'NET' };

const COMPONENTS = { rum: ['Agent', 'Tracing', 'Dashboards'], logs: ['Ingest', 'Search', 'Parsing'], net: ['Flows', 'Topology', 'Polling'] };

const SUBJECTS = {
  rum: ['session replay', 'trace sampling', 'span waterfall', 'browser agent', 'service map', 'error grouping', 'Apdex widget', 'RUM beacon'],
  logs: ['log pipeline', 'search query parser', 'retention policy', 'ingest throttling', 'saved searches', 'field extraction', 'archive restore', 'live tail'],
  net: ['NetFlow collector', 'SNMP polling', 'topology view', 'interface alerts', 'device discovery', 'bandwidth chart', 'path analysis', 'syslog relay'],
};

const VERBS = {
  Story: ['Add', 'Support', 'Introduce', 'Allow filtering by', 'Export'],
  Task: ['Refactor', 'Upgrade', 'Document', 'Benchmark', 'Clean up'],
  Bug: ['Fix crash in', 'Fix wrong totals in', 'Fix timeout in', 'Fix memory leak in', 'Fix sorting in'],
};

const BLOCKED_REASONS = [
  'Waiting on platform API change',
  'Test environment unavailable',
  'Pending security review',
  'Upstream library regression',
  'Awaiting product decision',
];

function openStatus(rnd) {
  return rnd.weighted([
    ['To Do', 3],
    ['In Progress', 4],
    ['In Review', 2],
    ['In QA', 2],
  ]);
}

function generateItems(rnd, podId, dayCount, membersByPod, employeesById) {
  const profile = PROFILES[podId];
  const count = Math.round(dayCount * 1.6 + rnd.int(0, 4));
  const assignees = membersByPod[podId].filter((id) => employeesById[id] && employeesById[id].role !== 'PMG');
  const blockedCount = rnd.int(...profile.blocked);
  const staleCount = rnd.int(...profile.stale);
  const items = [];

  for (let i = 0; i < count; i += 1) {
    const type = rnd.weighted([
      ['Story', 45],
      ['Task', 35],
      ['Bug', 20],
    ]);
    const committed = rnd.chance(0.85);
    const done = committed ? rnd.chance(profile.completion) : rnd.chance(0.2);
    const status = done ? 'Done' : openStatus(rnd);
    const storyPoints = type === 'Story' ? rnd.pick([1, 2, 3, 5, 8]) : null;
    const estimateHours = type === 'Story' ? storyPoints * 4 : rnd.pick([2, 4, 6, 8, 12]);
    const remainingHours = done ? 0 : Math.round(estimateHours * rnd.between(0.2, 0.9) * 2) / 2;
    const phaseDays = {
      dev: done || status !== 'To Do' ? rnd.int(1, 5) : 0,
      review: done || status === 'In Review' || status === 'In QA' ? rnd.int(0, 3) : 0,
      qa: done || status === 'In QA' ? rnd.int(0, 3) : 0,
      blocked: 0,
    };
    const productionBug = type === 'Bug' && rnd.chance(profile.productionBug);

    items.push({
      key: `${PREFIX[podId]}-${101 + i}`,
      podId,
      project: PREFIX[podId],
      component: rnd.pick(COMPONENTS[podId]),
      type,
      title: `${rnd.pick(VERBS[type])} ${rnd.pick(SUBJECTS[podId])}`,
      status,
      committed,
      storyPoints,
      estimateHours,
      remainingHours,
      assigneeId: assignees.length ? rnd.pick(assignees) : null,
      phaseDays,
      idleDays: done ? 0 : rnd.weighted([
        [0, 5],
        [1, 3],
        [2, 2],
      ]),
      blocked: false,
      blockedReason: null,
      productionBug,
      severity: type === 'Bug' ? rnd.weighted([
        ['Critical', 1],
        ['High', 3],
        ['Medium', 4],
        ['Low', 2],
      ]) : null,
    });
  }

  // Blocked and stale work follow the POD's profile: chosen among the open committed items.
  const open = items.filter((it) => it.status !== 'Done');

  for (const it of open.slice(0, blockedCount)) {
    it.status = 'Blocked';
    it.blocked = true;
    it.blockedReason = rnd.pick(BLOCKED_REASONS);
    it.phaseDays.blocked = rnd.int(2, 6);
    it.committed = true;
  }

  for (const it of open.slice(blockedCount, blockedCount + staleCount)) {
    it.idleDays = rnd.int(3, 8);
  }

  // Keep at least one review or QA wait of 2+ days in each POD, so Phase bottlenecks has something to show.
  const waiting = open.find((it) => (it.status === 'In Review' && it.phaseDays.review >= 2) || (it.status === 'In QA' && it.phaseDays.qa >= 2));

  if (!waiting) {
    const candidate = open.slice(blockedCount + staleCount).find((it) => it.status !== 'Blocked') ?? open.find((it) => it.status !== 'Blocked');

    if (candidate) {
      candidate.status = 'In Review';
      candidate.phaseDays.dev = Math.max(candidate.phaseDays.dev, 1);
      candidate.phaseDays.review = rnd.int(2, 5);
    }
  }

  return items;
}

/**
 * The mock data of one period (design decision 4): `{ periodKey, kind, workingDays, leave, items, effort }`, where
 * an effort entry is `{ itemKey, employeeId, date, hours, activity }`.
 * The same key always gives the same data. Effort is generated for every employee and POD of the seed, whatever
 * the edited memberships, so it stays tied to tickets when a member is removed.
 *
 * @param {string} periodKey `s:S43`, `m:2026-09` or `r:8.2`
 * @param {Array} employees the roster (`seedEmployees()`)
 * @param {{ sprintCount?: number }} options the number of sprints of a release, when known
 */
export function generatePeriod(periodKey, employees, options = {}) {
  const { kind, workingDays } = periodDays(periodKey, options);
  const employeesById = Object.fromEntries((employees ?? []).map((e) => [e.id, e]));
  const workingSet = new Set(workingDays);

  const membersByPod = {};

  for (const m of MEMBERSHIPS) {
    (membersByPod[m.podId] ??= []).push(m.employeeId);
  }

  // Leave: about a third of people take 1–2 days, and at least one member of every POD is away once.
  const leaveRnd = makeRandom(periodKey, 'leave');
  const leaveKeys = new Set();
  const leave = [];
  const addLeave = (employeeId, date) => {
    const k = `${employeeId}|${date}`;

    if (!leaveKeys.has(k) && workingSet.has(date)) {
      leaveKeys.add(k);
      leave.push({ employeeId, date });
    }
  };

  for (const e of employees ?? []) {
    if (leaveRnd.chance(0.33)) {
      const days = leaveRnd.int(1, 2);
      const start = leaveRnd.int(0, Math.max(workingDays.length - days, 0));

      for (let d = 0; d < days; d += 1) {
        addLeave(e.id, workingDays[start + d]);
      }
    }
  }

  for (const pod of PODS) {
    const members = membersByPod[pod.id].filter((id) => employeesById[id] && employeesById[id].role !== 'PMG');

    if (members.length && !leave.some((l) => members.includes(l.employeeId))) {
      addLeave(leaveRnd.pick(members), leaveRnd.pick(workingDays));
    }
  }

  leave.sort((a, b) => a.date.localeCompare(b.date) || a.employeeId.localeCompare(b.employeeId));

  // Items, owned by exactly one POD each.
  const items = [];

  for (const pod of PODS) {
    items.push(...generateItems(makeRandom(periodKey, `items:${pod.id}`), pod.id, workingDays.length, membersByPod, employeesById));
  }

  // Effort: per seed membership, per working day the person is not on leave, booked on one of the POD's items.
  const effortRnd = makeRandom(periodKey, 'effort');
  const effort = [];
  const itemsByPod = {};

  for (const it of items) {
    (itemsByPod[it.podId] ??= []).push(it);
  }

  for (const m of MEMBERSHIPS) {
    const e = employeesById[m.employeeId];

    if (!e) {
      continue;
    }

    const podItems = itemsByPod[m.podId];
    const own = podItems.filter((it) => it.assigneeId === e.id);
    const range = e.role === 'Frontend' && m.podId !== 'net' ? FRONTEND_EFFORT : PROFILES[m.podId].effort;
    const factor = effortRnd.between(...range);
    const perDay = e.dailyHours * (m.allocation / 100) * factor;

    for (const date of workingDays) {
      if (leaveKeys.has(`${e.id}|${date}`)) {
        continue;
      }

      const hours = Math.round(perDay * effortRnd.between(0.7, 1.3) * 2) / 2;

      if (hours <= 0) {
        continue;
      }

      const item = own.length && effortRnd.chance(0.7) ? effortRnd.pick(own) : effortRnd.pick(podItems);
      effort.push({ itemKey: item.key, employeeId: e.id, date, hours });
    }
  }

  // Activity: drawn after the effort, from its own stream, so items, dates and hours do not depend on it.
  const activityRnd = makeRandom(periodKey, 'activity');
  const itemsByKey = Object.fromEntries(items.map((it) => [it.key, it]));

  for (const entry of effort) {
    const tendency = ACTIVITY_TENDENCY[employeesById[entry.employeeId].role] ?? ACTIVITY_TENDENCY.Backend;
    const onBug = itemsByKey[entry.itemKey].type === 'Bug';

    entry.activity = onBug && activityRnd.chance(BUG_SUPPORT_SHARE) ? 'support' : activityRnd.weighted(tendency);
  }

  return { periodKey, kind, workingDays, leave, items, effort };
}
