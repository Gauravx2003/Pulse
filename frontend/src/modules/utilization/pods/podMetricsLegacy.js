/**
 * TEMPORARY (change pod-utilization-prototype, tasks 10.1 → 11–12): the first prototype's allocation-era metrics,
 * moved here unchanged when 10.1 rewrote podMetrics.js over the Team utilization adapter. Only the views that groups
 * 11 and 12 rewrite still import it (PodOverview, PodDetail, PodSharedResources); those groups delete this file.
 * Nothing new may import it.
 */
/**
 * POD utilization prototype: every derived figure, as pure functions (change pod-utilization-prototype, design
 * decisions 5 and 6). No Vue import, so `node --test` loads it as is.
 *
 * Every function takes one `model`: `{ pods, memberships, employees, period }`, where `period` is the result of
 * `generatePeriod`. Utilization is always a total ÷ a total, never a mean of percentages, and every ratio goes
 * through `ratio`, which gives `null` for a zero denominator (the UI shows `—`).
 *
 * TRANSITION (tasks 9 → 10.1): the revised mock has no allocation and no item `podId`. Until 10.1 rewrites this
 * module over the adapter rows, an item belongs to the POD whose `owningPodValue` equals its `owningPod` (ignoring
 * case), and a membership without an allocation counts as 100% (`allocationOf`).
 */
import { BAND_TONES } from '../../../kit/tones.js';
import { ROLES, STATUSES, WORK_TYPES } from './podMock.js';

/** An open item idle this many days or more is stale (demo constant). */
export const STALE_DAYS = 3;

/** An open item waiting this many days or more in Review or QA is a phase bottleneck (demo constant). */
export const WAIT_DAYS = 2;

/** Stalled rows shown on the bottleneck card; the rest are counted as "+N more". */
const STALLED_LIMIT = 5;

/**
 * Demo utilization bands, in percent. EXCEPTION to baseline design decision 5 (no band limit in the UI): allowed
 * only because the prototype has no backend. They mirror the default rules of work/team-utilization and the edges
 * of `Workload.band` (under < 60, healthy < 85, at capacity ≤ 100, over ≤ 120, critical above). Production
 * replaces this constant with the CalcService bands.
 */
export const DEMO_BANDS = [
  { key: 'under', label: 'Under', below: 60, tone: BAND_TONES[0] },
  { key: 'healthy', label: 'Healthy', below: 85, tone: BAND_TONES[1] },
  { key: 'capacity', label: 'At capacity', upTo: 100, tone: BAND_TONES[2] },
  { key: 'over', label: 'Over', upTo: 120, tone: BAND_TONES[3] },
  { key: 'critical', label: 'Critical', tone: BAND_TONES[4] },
];

/** The demo band of a utilization percent, or null for no value. */
export function bandOf(percent) {
  if (percent == null || Number.isNaN(Number(percent))) {
    return null;
  }

  const v = Number(percent);

  return DEMO_BANDS.find((b) => (b.below != null ? v < b.below : b.upTo != null ? v <= b.upTo : true));
}

/** n ÷ d, or null when d is 0 (or either is missing). */
export function ratio(n, d) {
  if (n == null || d == null || !Number(d)) {
    return null;
  }

  return Number(n) / Number(d);
}

/** n ÷ d as a percent, or null. */
export function percent(n, d) {
  const r = ratio(n, d);
  return r == null ? null : r * 100;
}

function round(value, digits = 2) {
  const f = 10 ** digits;
  return Math.round(value * f) / f;
}

function sum(list, fn = (x) => x) {
  return list.reduce((s, x) => s + (Number(fn(x)) || 0), 0);
}

function byName(a, b) {
  return String(a.name).localeCompare(String(b.name));
}

function initials(name) {
  return String(name ?? '')
    .split(/\s+/)
    .filter(Boolean)
    .slice(0, 2)
    .map((w) => w[0].toUpperCase())
    .join('');
}

/** Transition only (removed in 10.1): the revised memberships carry no allocation, so each counts in full. */
function allocationOf(membership) {
  return membership?.allocation ?? 100;
}

function ownerKey(value) {
  return value == null ? null : String(value).trim().toLowerCase();
}

// ---------------------------------------------------------------------------------------------------------------
// Indexes of a period, cached per period object (the period is regenerated only when its key changes)

const INDEXES = new WeakMap();

function index(period) {
  let idx = INDEXES.get(period);

  if (idx) {
    return idx;
  }

  // grouped by the item's Owning POD value (lower case); a POD reads the group of its own value
  const itemsByKey = new Map();
  const itemsByOwner = new Map();

  for (const it of period.items ?? []) {
    itemsByKey.set(it.key, it);

    const owner = ownerKey(it.owningPod);

    if (!itemsByOwner.has(owner)) {
      itemsByOwner.set(owner, []);
    }

    itemsByOwner.get(owner).push(it);
  }

  const effortByOwner = new Map();
  const effortByEmployee = new Map();

  for (const e of period.effort ?? []) {
    const item = itemsByKey.get(e.itemKey);

    if (item) {
      const owner = ownerKey(item.owningPod);

      if (!effortByOwner.has(owner)) {
        effortByOwner.set(owner, []);
      }

      effortByOwner.get(owner).push(e);
    }

    if (!effortByEmployee.has(e.employeeId)) {
      effortByEmployee.set(e.employeeId, []);
    }

    effortByEmployee.get(e.employeeId).push(e);
  }

  const workingSet = new Set(period.workingDays ?? []);
  const leave = new Set();

  for (const l of period.leave ?? []) {
    if (workingSet.has(l.date)) {
      leave.add(`${l.employeeId}|${l.date}`);
    }
  }

  idx = { itemsByKey, itemsByOwner, effortByOwner, effortByEmployee, leave };
  INDEXES.set(period, idx);
  return idx;
}

function employeeMap(model) {
  return new Map((model.employees ?? []).map((e) => [e.id, e]));
}

function membersOf(model, podId) {
  return (model.memberships ?? []).filter((m) => m.podId === podId);
}

function ownerOf(model, podId) {
  return ownerKey((model.pods ?? []).find((p) => p.id === podId)?.owningPodValue);
}

function podItems(model, podId) {
  const owner = ownerOf(model, podId);
  return owner ? index(model.period).itemsByOwner.get(owner) ?? [] : [];
}

function podEffort(model, podId) {
  const owner = ownerOf(model, podId);
  return owner ? index(model.period).effortByOwner.get(owner) ?? [] : [];
}

function isProductionBug(item) {
  return item.type === 'Bug' && item.environment === 'Production';
}

function activePods(model) {
  return (model.pods ?? []).filter((p) => p.active !== false);
}

function onLeave(model, employeeId, date) {
  return index(model.period).leave.has(`${employeeId}|${date}`);
}

// ---------------------------------------------------------------------------------------------------------------
// Capacity

/** Available hours of an employee in the period: (working days − leave days) × daily hours. */
export function availableHours(employee, period) {
  if (!employee) {
    return 0;
  }

  const leave = index(period).leave;
  const days = (period.workingDays ?? []).filter((d) => !leave.has(`${employee.id}|${d}`)).length;

  return days * (employee.dailyHours ?? 8);
}

function memberCapacity(employee, allocation = 100, period) {
  return availableHours(employee, period) * (allocation / 100);
}

// ---------------------------------------------------------------------------------------------------------------
// POD summary and overview

/**
 * The figures of one POD: capacity, FTE, effort (member and non-member), utilization, committed, completed,
 * completion, blocked, remaining and production bugs.
 */
export function podSummary(model, podId) {
  const pod = (model.pods ?? []).find((p) => p.id === podId);
  const employees = employeeMap(model);
  const members = membersOf(model, podId);
  const memberIds = new Set(members.map((m) => m.employeeId));
  const capacity = sum(members, (m) => memberCapacity(employees.get(m.employeeId), allocationOf(m), model.period));
  const fte = sum(members, (m) => allocationOf(m) / 100);
  const effortEntries = podEffort(model, podId);
  const effort = sum(effortEntries, (e) => e.hours);
  const nonMemberEffort = sum(
    effortEntries.filter((e) => !memberIds.has(e.employeeId)),
    (e) => e.hours,
  );
  const items = podItems(model, podId);
  const committedItems = items.filter((i) => i.committed);
  const completed = committedItems.filter((i) => i.status === 'Done').length;

  return {
    podId,
    name: pod?.name ?? podId,
    code: pod?.code ?? '',
    active: pod ? pod.active !== false : false,
    members: members.length,
    fte: round(fte),
    capacity: round(capacity),
    effort: round(effort),
    memberEffort: round(effort - nonMemberEffort),
    nonMemberEffort: round(nonMemberEffort),
    utilization: percent(effort, capacity),
    items: items.length,
    committed: committedItems.length,
    completed,
    completion: percent(completed, committedItems.length),
    blocked: items.filter((i) => i.blocked).length,
    remaining: round(sum(items.filter((i) => i.status !== 'Done'), (i) => i.remainingHours)),
    productionBugs: items.filter(isProductionBug).length,
  };
}

/** Summaries of every POD (active and inactive), sorted by name. */
export function podSummaries(model) {
  return (model.pods ?? []).map((p) => podSummary(model, p.id)).sort(byName);
}

/**
 * The overview KPIs over the active PODs: active PODs, unique members, FTE, capacity, effort, overall utilization
 * (Σ effort ÷ Σ capacity) and completion (Σ completed ÷ Σ committed).
 */
export function overview(model) {
  const pods = activePods(model);
  const summaries = pods.map((p) => podSummary(model, p.id));
  const activeIds = new Set(pods.map((p) => p.id));
  const unique = new Set((model.memberships ?? []).filter((m) => activeIds.has(m.podId)).map((m) => m.employeeId));
  const capacity = sum(summaries, (s) => s.capacity);
  const effort = sum(summaries, (s) => s.effort);
  const committed = sum(summaries, (s) => s.committed);
  const completed = sum(summaries, (s) => s.completed);

  return {
    activePods: pods.length,
    uniqueMembers: unique.size,
    fte: round(sum(summaries, (s) => s.fte)),
    capacity: round(capacity),
    effort: round(effort),
    utilization: percent(effort, capacity),
    committed,
    completed,
    completion: percent(completed, committed),
  };
}

// ---------------------------------------------------------------------------------------------------------------
// POD detail

/**
 * Capacity, effort and utilization per function (PMG, Backend, Frontend, QA). Capacity is grouped by the member's
 * role, effort by the contributor's role (members and non-members alike).
 */
const WORK_TYPE_KEYS = new Set(WORK_TYPES.map((w) => w.key));

/** The work type of an effort entry; an entry without a known one counts as Other Activities, so totals reconcile. */
function activityOf(entry) {
  return WORK_TYPE_KEYS.has(entry.activity) ? entry.activity : 'other';
}

/**
 * POD effort distribution (design decisions 5 and 11): hours on the POD's items by work type, and each type's share
 * of the POD's consumed effort. A share of effort, never a utilization: no capacity is allocated per work type.
 * Returns `{ total, types: [{ key, label, hours, share }] }`; shares are null when the POD has no effort.
 */
export function effortDistribution(model, podId) {
  const entries = podEffort(model, podId);
  const total = sum(entries, (e) => e.hours);

  return {
    total: round(total),
    types: WORK_TYPES.map((w) => {
      const hours = sum(
        entries.filter((e) => activityOf(e) === w.key),
        (e) => e.hours,
      );

      return { key: w.key, label: w.label, hours: round(hours), share: percent(hours, total) };
    }),
  };
}

/**
 * Cross-functional contribution (design decision 11): effort hours on the POD's items by the contributor's primary
 * role (rows) and work type (columns), with row and column totals. Non-members count under their role. Aggregated
 * by role only: no individual's mix of work types is exposed.
 * Returns `{ workTypes, rows: [{ role, cells: { [type]: hours }, total }], totals: { [type]: hours }, total }`.
 */
export function contributionMatrix(model, podId) {
  const employees = employeeMap(model);
  const entries = podEffort(model, podId);
  const cell = (role, type) =>
    sum(
      entries.filter((e) => employees.get(e.employeeId)?.role === role && activityOf(e) === type),
      (e) => e.hours,
    );

  const rows = ROLES.map((role) => {
    const cells = Object.fromEntries(WORK_TYPES.map((w) => [w.key, round(cell(role, w.key))]));

    return {
      role,
      cells,
      total: round(sum(
        entries.filter((e) => employees.get(e.employeeId)?.role === role),
        (e) => e.hours,
      )),
    };
  });

  return {
    workTypes: WORK_TYPES.map((w) => ({ key: w.key, label: w.label })),
    rows,
    totals: Object.fromEntries(effortDistribution(model, podId).types.map((t) => [t.key, t.hours])),
    total: round(sum(entries, (e) => e.hours)),
  };
}

/** The POD's members, sorted by name: allocation, available hours, capacity, effort, utilization and other PODs. */
export function memberRows(model, podId) {
  const employees = employeeMap(model);
  const effortEntries = podEffort(model, podId);

  return membersOf(model, podId)
    .map((m) => {
      const e = employees.get(m.employeeId);
      const available = availableHours(e, model.period);
      const capacity = available * (allocationOf(m) / 100);
      const effort = sum(
        effortEntries.filter((x) => x.employeeId === m.employeeId),
        (x) => x.hours,
      );

      return {
        employeeId: m.employeeId,
        name: e?.name ?? m.employeeId,
        initials: initials(e?.name),
        role: e?.role ?? '',
        allocation: allocationOf(m),
        available: round(available),
        capacity: round(capacity),
        effort: round(effort),
        utilization: percent(effort, capacity),
        otherPods: (model.memberships ?? []).filter((x) => x.employeeId === m.employeeId && x.podId !== podId).length,
      };
    })
    .sort(byName);
}

const WEEKDAY = ['Sun', 'Mon', 'Tue', 'Wed', 'Thu', 'Fri', 'Sat'];

function dayLabel(date) {
  const d = new Date(`${date}T00:00:00Z`);
  return `${WEEKDAY[d.getUTCDay()]} ${d.getUTCDate()}`;
}

/** ISO week number of a date (YYYY-MM-DD). */
function isoWeek(date) {
  const d = new Date(`${date}T00:00:00Z`);
  const day = d.getUTCDay() || 7;
  d.setUTCDate(d.getUTCDate() + 4 - day);
  const yearStart = Date.UTC(d.getUTCFullYear(), 0, 1);

  return { year: d.getUTCFullYear(), week: Math.ceil(((d - yearStart) / 86400000 + 1) / 7) };
}

function cellOf(effort, capacity) {
  const value = percent(effort, capacity);
  const shown = value == null ? 0 : Math.round(value);

  return { value: shown, band: bandOf(shown)?.tone ?? '' };
}

/**
 * The member heatmap of a POD, in the `TeamHeatmap` shape: `{ days, dates, rows }`. A cell is the day's effort on
 * the POD's items ÷ (daily hours × allocation), or `{ label: 'Leave' }`. A release groups the days by ISO week
 * (a week of leave only reads Leave). `avg` is the member's total effort ÷ total capacity over the columns.
 */
export function heatmapRows(model, podId) {
  const employees = employeeMap(model);
  const workingDays = model.period.workingDays ?? [];
  const weekly = model.period.kind === 'release';
  const effortEntries = podEffort(model, podId);

  // Columns: one per day, or one per ISO week for a release.
  const columns = [];

  if (weekly) {
    const byWeek = new Map();

    for (const date of workingDays) {
      const { year, week } = isoWeek(date);
      const k = `${year}-W${week}`;

      if (!byWeek.has(k)) {
        byWeek.set(k, { label: `Wk ${week}`, dates: [] });
        columns.push(byWeek.get(k));
      }

      byWeek.get(k).dates.push(date);
    }
  } else {
    for (const date of workingDays) {
      columns.push({ label: dayLabel(date), dates: [date] });
    }
  }

  const rows = membersOf(model, podId)
    .map((m) => {
      const e = employees.get(m.employeeId);
      const daily = (e?.dailyHours ?? 8) * (allocationOf(m) / 100);
      const hoursByDate = new Map();

      for (const x of effortEntries) {
        if (x.employeeId === m.employeeId) {
          hoursByDate.set(x.date, (hoursByDate.get(x.date) ?? 0) + x.hours);
        }
      }

      let totalEffort = 0;
      let totalCapacity = 0;

      const cells = columns.map((col) => {
        const present = col.dates.filter((d) => !onLeave(model, m.employeeId, d));

        if (!present.length) {
          return { label: 'Leave' };
        }

        const effort = sum(present, (d) => hoursByDate.get(d) ?? 0);
        const capacity = daily * present.length;
        totalEffort += effort;
        totalCapacity += capacity;

        return cellOf(effort, capacity);
      });

      const avg = percent(totalEffort, totalCapacity);

      return {
        id: m.employeeId,
        name: e?.name ?? m.employeeId,
        initials: initials(e?.name),
        cells,
        avg: avg == null ? null : Math.round(avg),
      };
    })
    .sort(byName);

  return { days: columns.map((c) => c.label), dates: columns.map((c) => c.dates), rows };
}

/** Items per status, in workflow order: `[{ status, count, share }]` (share in percent, null with no items). */
export function statusDistribution(model, podId) {
  const items = podItems(model, podId);

  return STATUSES.map((status) => {
    const count = items.filter((i) => i.status === status).length;
    return { status, count, share: percent(count, items.length) };
  });
}

function assigneeName(employees, id) {
  return employees.get(id)?.name ?? null;
}

/**
 * The POD's phase bottlenecks in the `PhaseBottlenecksCard` shape: average phase days over its Done items, and
 * the open items waiting `WAIT_DAYS` or more in Review or QA, longest first.
 */
export function bottlenecks(model, podId, periodShort = '') {
  const employees = employeeMap(model);
  const items = podItems(model, podId);
  const done = items.filter((i) => i.status === 'Done');
  const avg = (phase) => (done.length ? round(sum(done, (i) => i.phaseDays?.[phase]) / done.length, 1) : 0);

  const stalled = items
    .filter((i) => i.status !== 'Done')
    .map((i) => {
      if (i.status === 'In Review' && (i.phaseDays?.review ?? 0) >= WAIT_DAYS) {
        return { item: i, phase: 'review', flag: 'Review wait', days: i.phaseDays.review };
      }

      if (i.status === 'In QA' && (i.phaseDays?.qa ?? 0) >= WAIT_DAYS) {
        return { item: i, phase: 'qa', flag: 'QA wait', days: i.phaseDays.qa };
      }

      return null;
    })
    .filter(Boolean)
    .sort((a, b) => b.days - a.days || a.item.key.localeCompare(b.item.key));

  return {
    period: { short: periodShort },
    averages: {
      n: done.length,
      phases: {
        dev: { days: avg('dev') },
        review: { days: avg('review') },
        qa: { days: avg('qa') },
        blocked: { days: avg('blocked') },
      },
    },
    stalled: {
      items: stalled.slice(0, STALLED_LIMIT).map((s) => ({
        key: s.item.key,
        summary: s.item.title,
        assignee: assigneeName(employees, s.item.assigneeId),
        phase: s.phase,
        flag: s.flag,
        days: s.days,
        severity: s.days >= WAIT_DAYS * 2 ? 'High' : 'Medium',
      })),
      total: stalled.length,
    },
  };
}

/** Blocked items and stale items (open, idle `STALE_DAYS` or more) of a POD, longest waiting first. */
export function staleBlocked(model, podId) {
  const employees = employeeMap(model);
  const items = podItems(model, podId);
  const row = (i) => ({
    key: i.key,
    title: i.title,
    status: i.status,
    assignee: assigneeName(employees, i.assigneeId),
    blockedReason: i.blockedReason,
    blockedDays: i.phaseDays?.blocked ?? 0,
    idleDays: i.idleDays,
  });

  return {
    blocked: items
      .filter((i) => i.blocked)
      .sort((a, b) => (b.phaseDays?.blocked ?? 0) - (a.phaseDays?.blocked ?? 0) || a.key.localeCompare(b.key))
      .map(row),
    stale: items
      .filter((i) => i.status !== 'Done' && i.idleDays >= STALE_DAYS)
      .sort((a, b) => b.idleDays - a.idleDays || a.key.localeCompare(b.key))
      .map(row),
  };
}

/** Bugs of a POD: totals, production bugs (open and by severity) and the production bug list. */
export function quality(model, podId) {
  const employees = employeeMap(model);
  const bugs = podItems(model, podId).filter((i) => i.type === 'Bug');
  const production = bugs.filter(isProductionBug);
  const bySeverity = {};

  for (const s of ['Critical', 'High', 'Medium', 'Low']) {
    bySeverity[s] = production.filter((i) => i.severity === s).length;
  }

  return {
    bugs: bugs.length,
    productionBugs: production.length,
    openProductionBugs: production.filter((i) => i.status !== 'Done').length,
    bySeverity,
    items: production.map((i) => ({
      key: i.key,
      title: i.title,
      status: i.status,
      severity: i.severity,
      assignee: assigneeName(employees, i.assigneeId),
    })),
  };
}

/**
 * Everyone in more than one POD, sorted by name. Per POD: planned %, allocated hours, actual hours on its items,
 * variance (actual − allocated) and the actual share of available hours. Overall: total planned %, all effort ÷
 * available hours, Overallocated (planned above 100%) and Overloaded (utilization above 100%).
 */
export function sharedResources(model) {
  const employees = employeeMap(model);
  const pods = new Map((model.pods ?? []).map((p) => [p.id, p]));
  const byEmployee = new Map();

  for (const m of model.memberships ?? []) {
    if (!byEmployee.has(m.employeeId)) {
      byEmployee.set(m.employeeId, []);
    }

    byEmployee.get(m.employeeId).push(m);
  }

  const idx = index(model.period);
  const rows = [];

  for (const [employeeId, memberships] of byEmployee) {
    if (memberships.length < 2) {
      continue;
    }

    const e = employees.get(employeeId);
    const available = availableHours(e, model.period);
    const entries = idx.effortByEmployee.get(employeeId) ?? [];
    const totalEffort = sum(entries, (x) => x.hours);
    const totalAllocation = sum(memberships, allocationOf);
    const utilization = percent(totalEffort, available);

    rows.push({
      employeeId,
      name: e?.name ?? employeeId,
      initials: initials(e?.name),
      role: e?.role ?? '',
      available: round(available),
      pods: memberships
        .map((m) => {
          const allocated = available * (allocationOf(m) / 100);
          const owner = ownerOf(model, m.podId);
          const actual = sum(
            entries.filter((x) => owner && ownerKey(idx.itemsByKey.get(x.itemKey)?.owningPod) === owner),
            (x) => x.hours,
          );

          return {
            podId: m.podId,
            code: pods.get(m.podId)?.code ?? '',
            name: pods.get(m.podId)?.name ?? m.podId,
            allocation: allocationOf(m),
            allocatedHours: round(allocated),
            actualHours: round(actual),
            variance: round(actual - allocated),
            actualShare: percent(actual, available),
          };
        })
        .sort(byName),
      totalAllocation,
      effort: round(totalEffort),
      utilization,
      overallocated: totalAllocation > 100,
      overloaded: utilization != null && utilization > 100,
    });
  }

  return rows.sort(byName);
}
