/**
 * POD utilization prototype: seed and period generator (change pod-utilization-prototype, design decisions 4, 5
 * and 15).
 *
 * Demo data only. Every person here is fictional, and every issue key uses the mock `MOTADATA-` prefix. Nothing is
 * read from Jira or Pulse records. Pure JavaScript with no Vue import, so `node --test` loads it as is.
 *
 * Membership, ownership and contribution are separate:
 * - a membership `{podId, employeeId}` says who belongs to a POD; there is no percentage allocation
 * - an item's `owningPod` is the mock value of the proposed Jira field "Owning POD"; a POD owns the items whose
 *   value equals its `owningPodValue` (ignoring case), and items no active POD claims are Unmapped work
 * - an effort entry `{itemKey, employeeId, date, hours, activity, source}` counts toward the POD owning its item,
 *   whoever logged it
 *
 * The period output carries the raw inputs of the Team utilization contract: per-person day facts and per-issue
 * hours, holidays, leave and visits, and the raw remaining, estimate, spent and story-point fields that the
 * adapter's `remainingHours` mirror (`Workload.remainingHours`) resolves. No figure is calculated here.
 */

export const ROLES = ['PMG', 'Backend', 'Frontend', 'QA'];

export const STATUSES = ['To Do', 'In Progress', 'In Review', 'In QA', 'Blocked', 'Done'];

export const ITEM_TYPES = ['Story', 'Task', 'Bug'];

export const SEVERITIES = ['Critical', 'High', 'Medium', 'Low'];

export const PRIORITIES = ['Highest', 'High', 'Medium', 'Low'];

/** The single Jira project every mock item belongs to (design decision 5). */
export const PROJECT = 'MOTADATA';

/** An "Owning POD" value that no seeded POD claims, so its items are Unmapped work. */
export const UNCLAIMED_OWNING_POD = 'Synthetics';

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

/** The live sprint's demo date is its 6th working day, so 5 working days are left (design decision 2). */
export const DEMO_DAY_INDEX = 5;

/** Mock company holidays (weekdays). The live sprint's remaining days never carry one, so scenarios hold. */
export const HOLIDAYS = [
  '2025-03-14',
  '2025-08-15',
  '2025-10-02',
  '2025-10-21',
  '2026-01-26',
  '2026-03-04',
  '2026-04-03',
  '2026-08-14',
  '2026-10-02',
  '2026-11-09',
  '2026-12-25',
];

// [id, name, role, title, level, joinedOn]. Clearly fictional names.
const EMPLOYEES = [
  ['e01', 'Aria Thornfield', 'PMG', 'Product Manager', 'L4', '2021-04-12'],
  ['e02', 'Bram Kettleworth', 'PMG', 'Product Manager', 'L3', '2022-07-04'],
  ['e03', 'Cleo Marchbank', 'PMG', 'Product Manager', 'L3', '2020-11-02'],
  ['e04', 'Dov Ashgrove', 'Backend', 'Backend Engineer', 'L2', '2023-02-13'],
  ['e05', 'Esme Quillfeather', 'Backend', 'Senior Backend Engineer', 'L3', '2021-09-06'],
  ['e06', 'Fenn Oakhollow', 'Backend', 'Senior Backend Engineer', 'L3', '2020-06-15'],
  ['e07', 'Gus Brindlecombe', 'Backend', 'Backend Engineer', 'L2', '2024-01-08'],
  ['e08', 'Hollis Wrenfield', 'Backend', 'Backend Engineer', 'L2', '2023-05-22'],
  ['e09', 'Ines Copperleaf', 'Backend', 'Senior Backend Engineer', 'L3', '2022-03-14'],
  ['e10', 'Jory Fallowmere', 'Backend', 'Backend Engineer', 'L2', '2023-10-02'],
  ['e11', 'Kit Mossgrave', 'Frontend', 'Frontend Engineer', 'L2', '2022-12-05'],
  ['e12', 'Lark Emberly', 'Frontend', 'Senior Frontend Engineer', 'L3', '2021-01-18'],
  ['e13', 'Milo Sandpiper', 'Frontend', 'Frontend Engineer', 'L2', '2023-08-07'],
  ['e14', 'Nell Frostwick', 'Frontend', 'Frontend Engineer', 'L1', '2026-08-03'],
  ['e15', 'Otto Bramblecrest', 'Frontend', 'Frontend Engineer', 'L2', '2022-09-26'],
  ['e16', 'Pia Larkspur', 'QA', 'QA Engineer', 'L2', '2022-02-07'],
  ['e17', 'Quin Harrowgate', 'QA', 'QA Engineer', 'L2', '2023-04-17'],
  ['e18', 'Rhea Tumbledown', 'QA', 'Senior QA Engineer', 'L3', '2021-06-28'],
  ['e19', 'Sol Winterbourne', 'QA', 'QA Engineer', 'L2', '2022-11-14'],
  ['e20', 'Tam Gildersleeve', 'QA', 'QA Engineer', 'L1', '2024-03-04'],
  ['e21', 'Uma Brackenridge', 'Backend', 'Backend Engineer', 'L2', '2023-01-09'],
].map(([id, name, role, title, level, joinedOn]) => ({ id, name, role, title, level, joinedOn }));

/**
 * People with an onboarding plan (Pulse reads onboarding from a training plan, `people.onboarding`): no forecast,
 * never offered for more work.
 */
export const ONBOARDING_IDS = ['e14'];

const PODS = [
  { id: 'rum', code: 'RUM', name: 'RUM / APM', leadId: 'e01', active: true, owningPodValue: 'RUM' },
  { id: 'logs', code: 'LOGS', name: 'Logs', leadId: 'e02', active: true, owningPodValue: 'Logs' },
  { id: 'net', code: 'NET', name: 'Network Monitoring', leadId: 'e03', active: true, owningPodValue: 'Network' },
];

/**
 * Seed memberships, with no allocation. Five Frontend engineers and one QA engineer are Shared; Lark Emberly (e12)
 * is in all three PODs. Uma Brackenridge (e21) belongs to no POD (Unassigned).
 */
const MEMBERSHIPS = [
  ['rum', 'e01'],
  ['rum', 'e04'],
  ['rum', 'e05'],
  ['rum', 'e10'],
  ['rum', 'e16'],
  ['rum', 'e19'],
  ['rum', 'e11'],
  ['rum', 'e12'],
  ['rum', 'e13'],
  ['rum', 'e14'],

  ['logs', 'e02'],
  ['logs', 'e06'],
  ['logs', 'e07'],
  ['logs', 'e17'],
  ['logs', 'e20'],
  ['logs', 'e11'],
  ['logs', 'e12'],
  ['logs', 'e13'],
  ['logs', 'e14'],
  ['logs', 'e15'],

  ['net', 'e03'],
  ['net', 'e08'],
  ['net', 'e09'],
  ['net', 'e18'],
  ['net', 'e19'],
  ['net', 'e12'],
  ['net', 'e15'],
].map(([podId, employeeId]) => ({ podId, employeeId }));

/** A fresh copy of the seed: { employees, pods, memberships }. Callers may mutate it. */
export function seed() {
  return structuredClone({ employees: EMPLOYEES, pods: PODS, memberships: MEMBERSHIPS });
}

/** The fictional roster. Always regenerated, never stored (design decision 12). */
export function seedEmployees() {
  return structuredClone(EMPLOYEES);
}

// ---------------------------------------------------------------------------------------------------------------
// Deterministic randomness

const SALT = 'pods-v2';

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
 * The kind and weekdays of a period key (`s:S43`, `m:2026-09`, `r:8.2`). An unknown key is treated as a sprint
 * seeded from the key, so every key has data. Holidays, leave and visits are listed separately.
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
// Behaviour profiles of the history (design decision 4)

const PROFILES = {
  rum: { completion: 0.85, load: [0.82, 0.95], blocked: [0, 1], stale: [0, 1], productionBug: 0.35 },
  logs: { completion: 0.6, load: [0.85, 1.0], blocked: [2, 4], stale: [3, 5], productionBug: 0.5 },
  net: { completion: 0.75, load: [0.55, 0.65], blocked: [0, 1], stale: [0, 1], productionBug: 0.25 },
};

/*
 * Generator-internal weights: where each person's mock history falls, per bucket (a POD id or `unmapped`). They are
 * NOT allocation: they are never exported, never stored and never read by a metric. They only decide which items
 * the generated effort lands on. Every member weighs their PODs equally; a few extra weights create non-member
 * effort (decision 15, scenario 8) and Unmapped work.
 */
const UNMAPPED_WEIGHT = 0.06;
const EXTRA_WEIGHTS = {
  e06: { net: 0.2 },
  e21: { unmapped: 0.6, rum: 0.2, logs: 0.2 },
};

// Shared Frontend engineers carry more than a day's focus (history load factor, not allocation).
const SHARED_LOAD = [1.1, 1.3];
const UNASSIGNED_LOAD = [0.7, 0.9];

// Generated hours are relative to the 6 h focus day of the Pulse rules.
const FOCUS_HOURS = 6;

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

// The share of effort entries read from a work interval (time in progress) rather than a worklog.
const IN_PROGRESS_SHARE = 0.25;

const SUBJECTS = {
  rum: ['session replay', 'trace sampling', 'span waterfall', 'browser agent', 'service map', 'error grouping', 'Apdex widget', 'RUM beacon'],
  logs: ['log pipeline', 'search query parser', 'retention policy', 'ingest throttling', 'saved searches', 'field extraction', 'archive restore', 'live tail'],
  net: ['NetFlow collector', 'SNMP polling', 'topology view', 'interface alerts', 'device discovery', 'bandwidth chart', 'path analysis', 'syslog relay'],
  unmapped: ['synthetic checks', 'license report', 'installer', 'shared UI kit', 'docs portal'],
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

/** Statuses where the next step is someone else's: the remaining hours resolve to 0 (`Workload.waitsOnOthers`). */
const WAITING_STATUSES = new Set(['In QA', 'Blocked']);

function openStatus(rnd) {
  return rnd.weighted([
    ['To Do', 3],
    ['In Progress', 4],
    ['In Review', 2],
    ['In QA', 2],
  ]);
}

/** Phase stints `[{phase, days}]` in order (the input `PhaseDwell` reads); the last one of an open item is current. */
function stintsOf(phaseDays, status) {
  const order = status === 'Blocked' ? ['dev', 'review', 'qa', 'blocked'] : ['dev', 'blocked', 'review', 'qa'];

  return order.filter((phase) => phaseDays[phase] > 0).map((phase) => ({ phase, days: phaseDays[phase] }));
}

/** Whether anything is known to resolve remaining hours from (the mirror counts an item without any as 0). */
function estimatedOf(item) {
  return item.remainingHours != null || item.estimateHours != null || (item.storyPoints ?? 0) > 0;
}

function finishItem(item) {
  item.waiting = WAITING_STATUSES.has(item.status);
  item.statusName = item.status;
  item.stints = stintsOf(item.phaseDays, item.status);
  item.estimated = estimatedOf(item);

  return item;
}

function bucketOwningPod(bucket) {
  if (bucket === 'unmapped') {
    return null;
  }

  return PODS.find((p) => p.id === bucket)?.owningPodValue ?? null;
}

/**
 * The history items of one bucket (a POD id or `unmapped`). `doneOnly` gives only Done items: the live sprint's open
 * work is the scenario set (decision 15), so generated open items would change its figures.
 */
function generateItems(rnd, bucket, ctx) {
  const { dayCount, workingDays, assignees, nextKey, doneOnly } = ctx;
  const profile = PROFILES[bucket] ?? PROFILES.net;
  const count = bucket === 'unmapped' ? Math.max(2, Math.round(dayCount * 0.3)) : Math.round(dayCount * 1.6 + rnd.int(0, 4));
  const blockedCount = doneOnly ? 0 : rnd.int(...profile.blocked);
  const staleCount = doneOnly ? 0 : rnd.int(...profile.stale);
  const items = [];

  for (let i = 0; i < count; i += 1) {
    const type = rnd.weighted([
      ['Story', 45],
      ['Task', 35],
      ['Bug', 20],
    ]);
    const committed = rnd.chance(0.85);
    const done = doneOnly || (committed ? rnd.chance(profile.completion) : rnd.chance(0.2));
    const status = done ? 'Done' : openStatus(rnd);
    const unestimated = !done && rnd.chance(0.08);
    const storyPoints = type === 'Story' && !unestimated ? rnd.pick([1, 2, 3, 5, 8]) : null;
    const estimateHours = unestimated ? null : type === 'Story' ? storyPoints * 4 : rnd.pick([2, 4, 6, 8, 12]);
    const spentHours = estimateHours == null ? 0 : Math.round(estimateHours * rnd.between(0.1, done ? 1.2 : 0.8) * 2) / 2;
    // Jira's remaining estimate is set on about half of the open items; the others resolve from estimate − spent
    const remainingHours = done ? 0 : !unestimated && rnd.chance(0.5) ? Math.round(estimateHours * rnd.between(0.2, 0.9) * 2) / 2 : null;
    const phaseDays = {
      dev: done || status !== 'To Do' ? rnd.int(1, 5) : 0,
      review: done || status === 'In Review' || status === 'In QA' ? rnd.int(0, 3) : 0,
      qa: done || status === 'In QA' ? rnd.int(0, 3) : 0,
      blocked: 0,
    };
    const production = type === 'Bug' && rnd.chance(profile.productionBug);
    const owningPod = bucket === 'unmapped' ? rnd.pick([null, UNCLAIMED_OWNING_POD]) : bucketOwningPod(bucket);

    items.push({
      key: nextKey(),
      project: PROJECT,
      owningPod,
      type,
      title: `${rnd.pick(VERBS[type])} ${rnd.pick(SUBJECTS[bucket])}`,
      status,
      committed,
      storyPoints,
      estimateHours,
      spentHours,
      remainingHours,
      assigneeId: assignees.length ? rnd.pick(assignees) : null,
      dueDate: rnd.pick(workingDays),
      priority: rnd.weighted([
        ['Highest', 1],
        ['High', 3],
        ['Medium', 5],
        ['Low', 2],
      ]),
      phaseDays,
      idleDays: done ? 0 : rnd.weighted([
        [0, 5],
        [1, 3],
        [2, 2],
      ]),
      blocked: false,
      blockedReason: null,
      environment: production ? 'Production' : null,
      severity: type === 'Bug' ? rnd.weighted([
        ['Critical', 1],
        ['High', 3],
        ['Medium', 4],
        ['Low', 2],
      ]) : null,
    });
  }

  // Blocked and stale work follow the POD's profile: chosen among the open items.
  const open = items.filter((it) => it.status !== 'Done');

  for (const it of open.slice(0, blockedCount)) {
    it.status = 'Blocked';
    it.blocked = true;
    it.blockedReason = rnd.pick(BLOCKED_REASONS);
    it.phaseDays.blocked = rnd.int(2, 6);
    it.committed = true;
  }

  for (const it of open.slice(blockedCount, blockedCount + staleCount)) {
    if (it.status === 'To Do' || it.status === 'In QA') {
      it.status = 'In Progress';
      it.phaseDays.dev = Math.max(it.phaseDays.dev, 1);
      it.phaseDays.qa = 0;
    }

    it.idleDays = rnd.int(3, 8);
  }

  // Keep at least one review or QA wait of 2+ days in each POD, so Phase bottlenecks has something to show.
  if (!doneOnly && bucket !== 'unmapped') {
    const waiting = open.find((it) => (it.status === 'In Review' && it.phaseDays.review >= 2) || (it.status === 'In QA' && it.phaseDays.qa >= 2));

    if (!waiting) {
      const candidate = open.slice(blockedCount + staleCount).find((it) => it.status !== 'Blocked') ?? open.find((it) => it.status !== 'Blocked');

      if (candidate) {
        candidate.status = 'In Review';
        candidate.phaseDays.dev = Math.max(candidate.phaseDays.dev, 1);
        candidate.phaseDays.review = rnd.int(2, 5);
        candidate.phaseDays.qa = 0;
      }
    }
  }

  return items.map(finishItem);
}

/**
 * The items of one bucket in a sprint that has not started (design decision 7, upcoming tickets): all To Do, nothing
 * logged, some still unassigned. Its own function and PRNG stream, so history and the live sprint are unchanged.
 */
function plannedItems(rnd, bucket, ctx) {
  const { workingDays, assignees, nextKey } = ctx;
  const count = bucket === 'unmapped' ? 2 : rnd.int(10, 14);
  const items = [];

  for (let i = 0; i < count; i += 1) {
    const type = rnd.weighted([
      ['Story', 45],
      ['Task', 35],
      ['Bug', 20],
    ]);
    const unestimated = rnd.chance(0.08);
    const storyPoints = type === 'Story' && !unestimated ? rnd.pick([1, 2, 3, 5, 8]) : null;
    const estimateHours = unestimated ? null : type === 'Story' ? storyPoints * 4 : rnd.pick([2, 4, 6, 8, 12]);

    items.push({
      key: nextKey(),
      project: PROJECT,
      owningPod: bucket === 'unmapped' ? rnd.pick([null, UNCLAIMED_OWNING_POD]) : bucketOwningPod(bucket),
      type,
      title: `${rnd.pick(VERBS[type])} ${rnd.pick(SUBJECTS[bucket])}`,
      status: 'To Do',
      committed: true,
      storyPoints,
      estimateHours,
      spentHours: 0,
      remainingHours: null,
      assigneeId: assignees.length && !rnd.chance(0.2) ? rnd.pick(assignees) : null,
      dueDate: rnd.pick(workingDays),
      priority: rnd.weighted([
        ['Highest', 1],
        ['High', 3],
        ['Medium', 5],
        ['Low', 2],
      ]),
      phaseDays: { dev: 0, review: 0, qa: 0, blocked: 0 },
      idleDays: 0,
      blocked: false,
      blockedReason: null,
      environment: null,
      severity: type === 'Bug' ? rnd.pick(['High', 'Medium', 'Low']) : null,
    });
  }

  return items.map(finishItem);
}

// ---------------------------------------------------------------------------------------------------------------
// The live sprint (decision 15): one set of facts, 5 working days left after the demo date

/*
 * The open work of the live sprint, by person. Every figure of decision 15 follows from these raw fields once the
 * adapter's mirrors resolve them (30 h = 5 days × 6 h focus):
 *  1. e04 RUM, 6 h (20%): Best capacity fit for the 12 h RUM ticket (→ 60%, 12 h free)
 *  2. e05 "Employee A", 10 h (33%), high logged history; e10 "Employee B", 21 h (70%), low logged history
 *  3. e12 Shared in all three PODs: RUM 6 h + Logs 18 h + NET 12 h = 36 h (120%, Over)
 *  4. e16 QA, 7.5 h (25%), offered for an implementation ticket
 *  5. the 12 h RUM ticket, with e04, e05 and e16 free for more work
 *  6. the 36 h Logs ticket: e07 has nothing remaining (30 h left) and would still reach 120%
 *  7. unassigned RUM (128 h) and Logs (100 h) hours above their members' free hours; an organization shortfall
 *  8. e06 (Logs) logs history effort on Network items (EXTRA_WEIGHTS)
 *  9. an unestimated unassigned NET ticket, and e16's unestimated open issue
 * 10. e17 on leave for 2 of the 5 days left: 3 days, 18 h, 9 h remaining (50%)
 * 11. e14 onboarding (ONBOARDING_IDS); e13 with an overdue issue, 9 h (30%)
 * 12. e12 above 100% with a To Do issue, and e04 free in RUM: the per-POD rebalance suggestion
 * (Scenario 13, a due-date clash, was dropped in task 10.3: the `ActionCenter.forecast` mirror cannot show one below
 *  100%. e09's 12 h (40%) and the 10 h NET ticket due the same day stay as ordinary data.)
 *
 * `[pod, assignee, status, hours, dueDay, extra]`: `pod` is a POD id, `unmapped` (no value) or `unclaimed`;
 * `hours` is Jira's remaining estimate (null with `extra.estimate` / `extra.spent`, or nothing for unestimated);
 * `dueDay` is a working-day index of the sprint.
 */
const LIVE_WORK = [
  ['rum', 'e01', 'In Progress', null, 9, { estimate: 24, spent: 4.5 }],
  ['rum', 'e04', 'In Progress', 6, 8],
  ['rum', 'e05', 'In Progress', 6, 7],
  ['rum', 'e05', 'To Do', 4, 9],
  ['rum', 'e10', 'In Progress', 13, 8],
  ['rum', 'e10', 'In Review', 8, 9, { review: 1 }],
  ['rum', 'e16', 'In Progress', 7.5, 8],
  ['rum', 'e16', 'To Do', null, 9, { unestimated: true }],
  ['rum', 'e19', 'In Progress', 9, 8],
  ['net', 'e19', 'In Progress', 13.5, 9],
  ['rum', 'e11', 'In Progress', 12, 8],
  ['logs', 'e11', 'In Review', 12, 9, { review: 1 }],
  ['rum', 'e12', 'To Do', 6, 9],
  ['logs', 'e12', 'In Progress', 18, 8],
  ['net', 'e12', 'In Progress', 12, 9],
  ['rum', 'e13', 'In Progress', 3, 8],
  ['logs', 'e13', 'In Progress', 6, 3],
  ['rum', 'e14', 'In Progress', 4, 9],

  ['logs', 'e02', 'In Progress', 18, 9, { idle: 3 }],
  ['logs', 'e06', 'In Progress', 15, 8, { idle: 4 }],
  ['logs', 'e06', 'To Do', 6, 9],
  ['logs', 'e06', 'Blocked', 5, 9, { blocked: 3 }],
  ['logs', 'e17', 'In Progress', 9, 9],
  ['logs', 'e17', 'In QA', 6, 7, { qa: 5 }],
  ['logs', 'e20', 'In Progress', 13.5, 8],
  ['logs', 'e20', 'In Review', 12, 9, { review: 3 }],
  ['logs', 'e20', 'Blocked', 4, 8, { blocked: 4 }],
  ['logs', 'e15', 'In Review', 15, 8, { review: 2 }],
  ['net', 'e15', 'In Progress', 12, 9],

  ['net', 'e03', 'In Progress', 18, 9],
  ['net', 'e08', 'In Progress', 16, 8],
  ['net', 'e08', 'To Do', 8, 9],
  ['net', 'e08', 'In QA', 5, 8, { qa: 4 }],
  ['net', 'e09', 'In Progress', 12, 6],
  ['net', 'e18', 'In Progress', 15, 9],

  ['unmapped', 'e21', 'In Progress', 9, 9],
  ['unclaimed', 'e21', 'In Progress', 6, 8],

  ['rum', null, 'To Do', 12, 9, { priority: 'High', type: 'Story' }],
  ['rum', null, 'To Do', 16, 9],
  ['rum', null, 'To Do', 24, 9],
  ['rum', null, 'To Do', 32, 9],
  ['rum', null, 'To Do', 44, 9],
  ['logs', null, 'To Do', 36, 9, { priority: 'High', type: 'Story' }],
  ['logs', null, 'To Do', 30, 9],
  ['logs', null, 'To Do', 24, 9],
  ['logs', null, 'To Do', 10, 8],
  ['net', null, 'To Do', 10, 6, { priority: 'High' }],
  ['net', null, 'To Do', 8, 9],
  ['net', null, 'To Do', null, 9, { unestimated: true }],
  ['unmapped', null, 'To Do', 12, 9],
  ['unclaimed', null, 'To Do', 6, 9],
];

/** Two leave days in the remaining sprint (scenario 10), as working-day indexes. */
const LIVE_LEAVE = [
  ['e17', 7],
  ['e17', 8],
];

/** Logged history of the live sprint's first five days (scenario 2): worklog hours per day, all on own items. */
const LIVE_HISTORY = {
  // 80, 88, 100, 102 and 90% of the 6 h focus day
  e05: [4.8, 5.3, 6, 6.1, 5.4],
  // 12, 11, 9, 10 and 12%
  e10: [0.7, 0.65, 0.55, 0.6, 0.7],
};

function liveOwningPod(pod) {
  if (pod === 'unmapped') {
    return null;
  }

  if (pod === 'unclaimed') {
    return UNCLAIMED_OWNING_POD;
  }

  return bucketOwningPod(pod);
}

function liveItems(rnd, workingDays, nextKey) {
  return LIVE_WORK.map(([pod, assigneeId, status, hours, dueDay, extra = {}]) => {
    const subjects = SUBJECTS[pod === 'unclaimed' ? 'unmapped' : pod];
    const type = extra.type ?? (assigneeId ? rnd.pick(['Story', 'Task', 'Task', 'Bug']) : rnd.pick(['Story', 'Task']));
    const unestimated = extra.unestimated === true;
    const phaseDays = {
      dev: status === 'To Do' ? 0 : rnd.int(1, 3),
      review: extra.review ?? 0,
      qa: extra.qa ?? 0,
      blocked: extra.blocked ?? 0,
    };

    return finishItem({
      key: nextKey(),
      project: PROJECT,
      owningPod: liveOwningPod(pod),
      type,
      title: `${rnd.pick(VERBS[type])} ${rnd.pick(subjects)}`,
      status,
      committed: true,
      storyPoints: null,
      estimateHours: unestimated ? null : extra.estimate ?? null,
      spentHours: extra.spent ?? 0,
      remainingHours: unestimated ? null : hours,
      assigneeId,
      dueDate: workingDays[dueDay],
      priority: extra.priority ?? 'Medium',
      phaseDays,
      idleDays: extra.idle ?? 0,
      blocked: status === 'Blocked',
      blockedReason: status === 'Blocked' ? rnd.pick(BLOCKED_REASONS) : null,
      environment: type === 'Bug' && rnd.chance(0.4) ? 'Production' : null,
      severity: type === 'Bug' ? rnd.pick(['High', 'Medium', 'Low']) : null,
    });
  });
}

// ---------------------------------------------------------------------------------------------------------------
// Period generator

function weightsOf(employeeId) {
  const weights = {};

  for (const m of MEMBERSHIPS) {
    if (m.employeeId === employeeId) {
      weights[m.podId] = 1;
    }
  }

  const memberships = Object.keys(weights).length;

  for (const [bucket, w] of Object.entries(EXTRA_WEIGHTS[employeeId] ?? {})) {
    weights[bucket] = (weights[bucket] ?? 0) + w * Math.max(memberships, 1);
  }

  if (memberships) {
    weights.unmapped = (weights.unmapped ?? 0) + UNMAPPED_WEIGHT * memberships;
  }

  return Object.entries(weights);
}

function loadOf(employeeId) {
  const pods = MEMBERSHIPS.filter((m) => m.employeeId === employeeId).map((m) => m.podId);

  if (!pods.length) {
    return UNASSIGNED_LOAD;
  }

  return pods.length > 1 ? SHARED_LOAD : PROFILES[pods[0]].load;
}

/** Per-person day facts `{date, hours, intervalHours, intervalLoad, note}` (the input of `dayUtilization`). */
function dayFacts(employees, workingDays, effort, notes) {
  const out = {};

  for (const e of employees) {
    const byDate = new Map(workingDays.map((date) => [date, { date, hours: 0, intervalHours: 0, intervalLoad: 0, note: notes(e, date) }]));

    for (const x of effort) {
      if (x.employeeId === e.id) {
        const fact = byDate.get(x.date);
        fact.hours += x.hours;

        if (x.source === 'in_progress') {
          fact.intervalHours += x.hours;
          // one issue in progress at a time, so the summed load equals the merged hours
          fact.intervalLoad += x.hours;
        }
      }
    }

    out[e.id] = [...byDate.values()];
  }

  return out;
}

/** Per-person issue hours `{key, hours, inProgressHours, worklogHours, days}` (the period breakdown's issues). */
function issueHoursOf(employees, effort) {
  const out = {};

  for (const e of employees) {
    const byKey = new Map();

    for (const x of effort) {
      if (x.employeeId !== e.id) {
        continue;
      }

      const row = byKey.get(x.itemKey) ?? { key: x.itemKey, hours: 0, inProgressHours: 0, worklogHours: 0, dates: new Set() };
      row.hours += x.hours;
      row[x.source === 'in_progress' ? 'inProgressHours' : 'worklogHours'] += x.hours;
      row.dates.add(x.date);
      byKey.set(x.itemKey, row);
    }

    out[e.id] = [...byKey.values()]
      .map(({ dates, ...row }) => ({ ...row, days: dates.size }))
      .sort((a, b) => a.key.localeCompare(b.key));
  }

  return out;
}

/**
 * The mock data of one period (design decisions 2, 4 and 15):
 * `{ periodKey, kind, workingDays, demoDate, holidays, leave, visits, items, effort, days, issueHours }`.
 * - `workingDays` are the period's weekdays; `holidays` lists those that are company holidays
 * - `leave` and `visits` are `[{employeeId, date}]`
 * - an effort entry is `{ itemKey, employeeId, date, hours, activity, source: 'worklog' | 'in_progress' }`
 * - `days[employeeId]` are the day facts and `issueHours[employeeId]` the per-issue hours built from the effort
 *
 * With `options.active` (the sprint `/periods` marks active) the sprint is the live sprint: `demoDate` is its 6th
 * working day and stands in for today, effort is logged only before it, and its open work is the scenario set of
 * decision 15. With `options.planned` (a sprint that has not started) every item is To Do, some unassigned, and nothing
 * is logged; leave and visits may fall on any of its days. Otherwise `demoDate` is null and the whole period is history.
 *
 * The same key and options always give the same data. Effort is generated for every person of the roster, whatever
 * the edited memberships, so it stays tied to items when a member is removed.
 *
 * @param {string} periodKey `s:S43`, `m:2026-09` or `r:8.2`
 * @param {Array} employees the roster (`seedEmployees()`)
 * @param {{ sprintCount?: number, active?: boolean, planned?: boolean }} options
 */
export function generatePeriod(periodKey, employees, options = {}) {
  const { kind, workingDays } = periodDays(periodKey, options);
  const roster = employees ?? [];
  const active = options.active === true && kind === 'sprint';
  const planned = !active && options.planned === true && kind === 'sprint';
  const demoDate = active ? workingDays[DEMO_DAY_INDEX] : null;
  const isHistory = (date) => !active || date < demoDate;
  const historyDays = workingDays.filter(isHistory);
  const holidaySet = new Set(HOLIDAYS.filter((d) => workingDays.includes(d) && isHistory(d)));
  const holidays = [...holidaySet];
  const openDays = historyDays.filter((d) => !holidaySet.has(d));

  // Leave and visits: about a third of people take 1–2 days of leave, a few have a customer visit. In the live
  // sprint they fall only before the demo date, except the scripted leave of scenario 10.
  const absenceRnd = makeRandom(periodKey, 'absence');
  const absent = new Set();
  const leave = [];
  const visits = [];
  const add = (list, employeeId, date) => {
    const k = `${employeeId}|${date}`;

    if (date && !absent.has(k) && openDays.includes(date)) {
      absent.add(k);
      list.push({ employeeId, date });
    }
  };

  for (const e of roster) {
    // the scripted history of scenario 2 has no absence
    if (active && LIVE_HISTORY[e.id]) {
      continue;
    }

    if (absenceRnd.chance(0.33) && openDays.length) {
      const days = absenceRnd.int(1, 2);
      const start = absenceRnd.int(0, Math.max(openDays.length - days, 0));

      for (let d = 0; d < days; d += 1) {
        add(leave, e.id, openDays[start + d]);
      }
    }

    if (absenceRnd.chance(0.12) && openDays.length) {
      add(visits, e.id, absenceRnd.pick(openDays));
    }
  }

  if (active) {
    for (const [employeeId, index] of LIVE_LEAVE) {
      if (roster.some((e) => e.id === employeeId)) {
        absent.add(`${employeeId}|${workingDays[index]}`);
        leave.push({ employeeId, date: workingDays[index] });
      }
    }
  }

  const byDateThenId = (a, b) => a.date.localeCompare(b.date) || a.employeeId.localeCompare(b.employeeId);
  leave.sort(byDateThenId);
  visits.sort(byDateThenId);

  // Items: one key sequence per period, all in the MOTADATA project.
  const keyBase = 1000 + (hash(`keys:${periodKey}`) % 800) * 10;
  let keySeq = 0;
  const nextKey = () => {
    keySeq += 1;
    return `${PROJECT}-${keyBase + keySeq}`;
  };

  const employeesById = Object.fromEntries(roster.map((e) => [e.id, e]));
  const assigneesOf = (bucket) => {
    const ids = bucket === 'unmapped' ? roster.map((e) => e.id) : MEMBERSHIPS.filter((m) => m.podId === bucket).map((m) => m.employeeId);

    return ids.filter((id) => employeesById[id] && employeesById[id].role !== 'PMG');
  };

  const buckets = [...PODS.map((p) => p.id), 'unmapped'];
  const itemsByBucket = {};

  for (const bucket of buckets) {
    if (planned) {
      itemsByBucket[bucket] = plannedItems(makeRandom(periodKey, `planned:${bucket}`), bucket, {
        workingDays,
        assignees: assigneesOf(bucket),
        nextKey,
      });
      continue;
    }

    itemsByBucket[bucket] = generateItems(makeRandom(periodKey, `items:${bucket}`), bucket, {
      dayCount: historyDays.length,
      workingDays,
      assignees: assigneesOf(bucket),
      nextKey,
      doneOnly: active,
    });
  }

  if (active) {
    const live = liveItems(makeRandom(periodKey, 'live'), workingDays, nextKey);
    const owner = new Map(PODS.map((p) => [p.owningPodValue, p.id]));

    for (const it of live) {
      itemsByBucket[owner.get(it.owningPod) ?? 'unmapped'].push(it);
    }
  }

  const items = buckets.flatMap((b) => itemsByBucket[b]);

  // Effort: per person, per open history day they were present, booked on an item of a bucket drawn from the
  // generator-internal weights. Scenario 2's logged history is scripted.
  const effortRnd = makeRandom(periodKey, 'effort');
  const effort = [];

  for (const e of roster) {
    const weights = weightsOf(e.id).filter(([bucket]) => itemsByBucket[bucket]?.length);

    // a sprint that has not started has nothing logged
    if (planned || !weights.length) {
      continue;
    }

    const factor = effortRnd.between(...loadOf(e.id));
    const scripted = active ? LIVE_HISTORY[e.id] : null;

    for (const date of openDays) {
      if (absent.has(`${e.id}|${date}`) || date < e.joinedOn) {
        continue;
      }

      const bucket = effortRnd.weighted(weights);
      const pool = itemsByBucket[bucket];
      const own = pool.filter((it) => it.assigneeId === e.id);
      const item = own.length && effortRnd.chance(0.7) ? effortRnd.pick(own) : effortRnd.pick(pool);
      const hours = Math.round(FOCUS_HOURS * factor * effortRnd.between(0.7, 1.3) * 2) / 2;

      if (scripted) {
        const mine = items.find((it) => it.assigneeId === e.id && it.status !== 'Done');
        effort.push({ itemKey: (mine ?? item).key, employeeId: e.id, date, hours: scripted[workingDays.indexOf(date)] });
      } else if (hours > 0) {
        effort.push({ itemKey: item.key, employeeId: e.id, date, hours });
      }
    }
  }

  // Activity and source: drawn after the effort, each from its own stream, so items, dates and hours do not depend
  // on them.
  const activityRnd = makeRandom(periodKey, 'activity');
  const sourceRnd = makeRandom(periodKey, 'source');
  const itemsByKey = Object.fromEntries(items.map((it) => [it.key, it]));

  for (const entry of effort) {
    const tendency = ACTIVITY_TENDENCY[employeesById[entry.employeeId].role] ?? ACTIVITY_TENDENCY.Backend;
    const onBug = itemsByKey[entry.itemKey].type === 'Bug';

    entry.activity = onBug && activityRnd.chance(BUG_SUPPORT_SHARE) ? 'support' : activityRnd.weighted(tendency);
  }

  for (const entry of effort) {
    const scripted = active && LIVE_HISTORY[entry.employeeId];
    entry.source = !scripted && sourceRnd.chance(IN_PROGRESS_SHARE) ? 'in_progress' : 'worklog';
  }

  const leaveSet = new Set(leave.map((l) => `${l.employeeId}|${l.date}`));
  const visitSet = new Set(visits.map((v) => `${v.employeeId}|${v.date}`));
  const notes = (e, date) => {
    if (date < e.joinedOn) {
      return 'prejoin';
    }

    if (holidaySet.has(date)) {
      return 'holiday';
    }

    if (leaveSet.has(`${e.id}|${date}`)) {
      return 'leave';
    }

    return visitSet.has(`${e.id}|${date}`) ? 'visit' : null;
  };

  return {
    periodKey,
    kind,
    workingDays,
    demoDate,
    holidays,
    leave,
    visits,
    items,
    effort,
    days: dayFacts(roster, workingDays, effort, notes),
    issueHours: issueHoursOf(roster, effort),
  };
}
