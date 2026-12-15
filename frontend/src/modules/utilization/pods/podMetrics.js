/**
 * POD utilization prototype: POD figures as aggregations of the Team utilization rows (change
 * pod-utilization-prototype, design decision 6). No Vue import, so `node --test` loads it as is.
 *
 * Every function takes one `model`: `{ pods, memberships, employees, team }`, where `team` is the adapter response
 * (`podTeamAdapter.teamFor`) for the selected period. This module calculates no capacity, utilization, stale,
 * bottleneck or band figure of its own: it selects people's rows from `team` and passes them to the existing
 * aggregations (`closedKpis`, `liveKpis`, `sprintMetrics`, `bottleneckCard`), or groups their per-issue hours
 * (`breakdown.issues[].hours`) by the owning POD of each issue. There is no FTE and no POD utilization percentage.
 *
 * Ownership (decision 5): a POD owns the items whose Owning POD value equals its `owningPodValue`, ignoring case and
 * surrounding spaces. Items no active POD claims are Unmapped work.
 *
 * The only new calculations are the effort distribution and the contribution matrix (Pulse has no activity type).
 */
import { ROLES, STATUSES, WORK_TYPES } from './podMock.js';
import { bottleneckCard, closedKpis, freeHours, issueOf, liveKpis, sprintMetrics, utilizationBySprint } from './podTeamAdapter.js';
import { classify } from './podStore.js';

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

function round2(value) {
  return Math.round(value * 100) / 100;
}

function sum(list, fn = (x) => x) {
  return list.reduce((s, x) => s + (Number(fn(x)) || 0), 0);
}

function byName(a, b) {
  return String(a.name).localeCompare(String(b.name));
}

// ---------------------------------------------------------------------------------------------------------------
// The model's parts

function period(model) {
  return model.team?.internal?.period ?? { items: [], effort: [] };
}

/** The closed people rows (`closedKpis` input) of the period, by person id. */
function periodRows(model) {
  return new Map((model.team?.internal?.periodRows ?? []).map((r) => [r.id, r]));
}

/** The period table rows, with their `breakdown`, by person id. */
function periodPeople(model) {
  return new Map((model.team?.internal?.periodPeople ?? []).filter(Boolean).map((r) => [r.id, r]));
}

/** The live (or planned) load rows (`liveKpis` / `rebalance` input), by person id. */
function loadRows(model) {
  return new Map((model.team?.internal?.loadRows ?? []).map((r) => [r.id, r]));
}

function employeeMap(model) {
  return new Map((model.employees ?? []).map((e) => [e.id, e]));
}

function activePods(model) {
  return (model.pods ?? []).filter((p) => p.active !== false);
}

function ownerKey(value) {
  const v = value == null ? '' : String(value).trim().toLowerCase();
  return v || null;
}

/** The active POD owning an item, or null for Unmapped work. */
export function owningPodOf(model, item) {
  const owner = ownerKey(item?.owningPod);

  if (!owner) {
    return null;
  }

  return activePods(model).find((p) => ownerKey(p.owningPodValue) === owner) ?? null;
}

/** The items a POD owns (its Owning POD value), in the period. */
export function podItems(model, podId) {
  const pod = (model.pods ?? []).find((p) => p.id === podId);
  const owner = ownerKey(pod?.owningPodValue);

  return owner ? period(model).items.filter((it) => ownerKey(it.owningPod) === owner) : [];
}

/** The items no active POD claims. */
export function unmappedItems(model) {
  return period(model).items.filter((it) => !owningPodOf(model, it));
}

/** The person ids of a POD's members. */
export function memberIds(model, podId) {
  return (model.memberships ?? []).filter((m) => m.podId === podId).map((m) => m.employeeId);
}

function classOf(model, employeeId) {
  return classify(employeeId, model).kind;
}

// ---------------------------------------------------------------------------------------------------------------
// Headcount and classification

/**
 * Active PODs and the unique people in them (each counted once), split into Dedicated and Shared, plus the people in
 * no active POD (Unassigned).
 */
export function headcount(model) {
  const counts = { Dedicated: 0, Shared: 0, Unassigned: 0 };

  for (const e of model.employees ?? []) {
    counts[classOf(model, e.id)] += 1;
  }

  return {
    activePods: activePods(model).length,
    uniqueMembers: counts.Dedicated + counts.Shared,
    dedicated: counts.Dedicated,
    shared: counts.Shared,
    unassigned: counts.Unassigned,
  };
}

// ---------------------------------------------------------------------------------------------------------------
// Effort: the period breakdown's per-issue hours, grouped by owning POD

const ISSUE_HOURS = new WeakMap();

/** Every person's `breakdown.issues[]` as `{ employeeId, key, hours }`, cached per response. */
function issueHours(model) {
  const team = model.team;

  if (team && ISSUE_HOURS.has(team)) {
    return ISSUE_HOURS.get(team);
  }

  const out = [];

  for (const row of periodPeople(model).values()) {
    for (const issue of row.breakdown?.issues ?? []) {
      out.push({ employeeId: row.id, key: issue.key, hours: issue.hours });
    }
  }

  if (team) {
    ISSUE_HOURS.set(team, out);
  }

  return out;
}

function ownersByKey(model) {
  const owners = new Map();

  for (const it of period(model).items) {
    owners.set(it.key, owningPodOf(model, it)?.id ?? null);
  }

  return owners;
}

/**
 * Effort by owning POD: `{ pods: { [podId]: hours }, unmapped, total }`. Σ pods + unmapped = total = Σ of every
 * person's `breakdown.issues[].hours`.
 */
export function effortByOwner(model) {
  const owners = ownersByKey(model);
  const pods = Object.fromEntries(activePods(model).map((p) => [p.id, 0]));
  let unmapped = 0;
  let total = 0;

  for (const x of issueHours(model)) {
    const podId = owners.get(x.key) ?? null;
    total += x.hours;

    if (podId) {
      pods[podId] += x.hours;
    } else {
      unmapped += x.hours;
    }
  }

  return {
    pods: Object.fromEntries(Object.entries(pods).map(([k, v]) => [k, round2(v)])),
    unmapped: round2(unmapped),
    total: round2(total),
  };
}

/**
 * A POD's attributed effort (the hours on its items, whoever logged them), split by the contributor: Dedicated members,
 * Shared members, and non-members. Also the Dedicated members' hours elsewhere (other PODs and Unmapped work).
 * `byPerson` maps each contributor to their hours here and elsewhere.
 */
export function podEffort(model, podId) {
  const owners = ownersByKey(model);
  const members = new Set(memberIds(model, podId));
  const classes = new Map((model.employees ?? []).map((e) => [e.id, classOf(model, e.id)]));
  const byPerson = new Map();
  let attributed = 0;
  let dedicated = 0;
  let shared = 0;
  let nonMember = 0;
  let dedicatedElsewhere = 0;

  for (const x of issueHours(model)) {
    const here = owners.get(x.key) === podId;
    const member = members.has(x.employeeId);
    const kind = member ? classes.get(x.employeeId) : null;
    const person = byPerson.get(x.employeeId) ?? { employeeId: x.employeeId, here: 0, elsewhere: 0 };

    person[here ? 'here' : 'elsewhere'] += x.hours;
    byPerson.set(x.employeeId, person);

    if (here) {
      attributed += x.hours;

      if (kind === 'Dedicated') {
        dedicated += x.hours;
      } else if (kind === 'Shared') {
        shared += x.hours;
      } else {
        // not a member, or a member only through an inactive POD
        nonMember += x.hours;
      }
    } else if (member && kind === 'Dedicated') {
      dedicatedElsewhere += x.hours;
    }
  }

  return {
    podId,
    attributed: round2(attributed),
    dedicated: round2(dedicated),
    shared: round2(shared),
    nonMember: round2(nonMember),
    dedicatedElsewhere: round2(dedicatedElsewhere),
    byPerson: new Map([...byPerson].map(([id, p]) => [id, { ...p, here: round2(p.here), elsewhere: round2(p.elsewhere) }])),
  };
}

// ---------------------------------------------------------------------------------------------------------------
// Capacity: Team utilization's period capacity and team utilization over chosen rows, each person once

/** `closedKpis` over some people's period rows, with their Σ `breakdown.capacityHours` and Σ logged hours. */
function capacityOf(model, ids) {
  const rows = periodRows(model);
  const people = periodPeople(model);
  const chosen = ids.filter((id) => rows.has(id));
  const kpis = closedKpis(chosen.map((id) => rows.get(id)));

  return {
    people: chosen.length,
    capacityHours: round2(sum(chosen, (id) => people.get(id)?.breakdown?.capacityHours)),
    loggedHours: round2(sum(chosen, (id) => rows.get(id).logged)),
    utilization: chosen.length ? kpis.utilization : null,
  };
}

/**
 * Capacity accounting (decision 6), each person counted once:
 * - `organization`: everyone on the roster
 * - `pods[podId].dedicated`: the POD's Dedicated members, with `closedKpis` team utilization (across all their work),
 *   and `homeShare`, the share of dedicated capacity used by the POD's own items (a separate figure)
 * - `pool`: every Shared person, once
 * - `unassigned`: the people in no active POD
 *
 * Σ dedicated capacity over PODs + pool + unassigned = organization.
 */
export function capacity(model) {
  const roster = (model.employees ?? []).map((e) => e.id);
  const byClass = { Dedicated: [], Shared: [], Unassigned: [] };

  for (const id of roster) {
    byClass[classOf(model, id)].push(id);
  }

  const pods = {};

  for (const pod of activePods(model)) {
    const ids = memberIds(model, pod.id).filter((id) => classOf(model, id) === 'Dedicated');
    const dedicated = capacityOf(model, ids);
    const effort = podEffort(model, pod.id);
    const homeShare = percent(effort.dedicated, dedicated.capacityHours);

    pods[pod.id] = {
      dedicated: {
        ...dedicated,
        homeEffort: effort.dedicated,
        elsewhereEffort: effort.dedicatedElsewhere,
        homeShare: homeShare == null ? null : Math.round(homeShare),
      },
    };
  }

  const pool = capacityOf(model, byClass.Shared);
  const poolEffort = sum(issueHours(model).filter((x) => byClass.Shared.includes(x.employeeId)), (x) => x.hours);

  return {
    organization: capacityOf(model, roster),
    pods,
    pool: { ...pool, effortHours: round2(poolEffort) },
    unassigned: capacityOf(model, byClass.Unassigned),
  };
}

// ---------------------------------------------------------------------------------------------------------------
// Live load of members (never a POD utilization)

/**
 * `liveKpis` over the live rows of a POD's members: their load across all their work (overloaded, under-utilized,
 * stale share). Null outside the live sprint.
 */
export function memberLoad(model, podId) {
  if (model.team?.internal?.layout !== 'live') {
    return null;
  }

  const rows = loadRows(model);

  return liveKpis(memberIds(model, podId).filter((id) => rows.has(id)).map((id) => rows.get(id)));
}

/**
 * A POD's open work in the live (or planned) sprint: remaining hours of its assigned open issues (each person's
 * resolved `remainingHours`, simulated assignments included), its unassigned tickets and their hours (the contract's
 * `unassigned`), and the open items without an estimate. Null in a closed period.
 */
export function podOpenWork(model, podId) {
  const layout = model.team?.internal?.layout;

  if (layout !== 'live' && layout !== 'planned') {
    return null;
  }

  const owned = new Set(podItems(model, podId).map((it) => it.key));
  const items = new Map(period(model).items.map((it) => [it.key, it]));
  const assigned = Object.values(model.team.internal.liveIssues ?? {})
    .flat()
    .filter((issue) => owned.has(issue.key) && issue.status !== 'Done');
  const loose = (model.team.unassigned?.items ?? []).filter((issue) => owned.has(issue.key) && issue.status !== 'Done');
  const unestimated = [...assigned, ...loose].filter((issue) => items.get(issue.key)?.estimated === false && !issue.simulated);

  return {
    remainingHours: round2(sum(assigned, (i) => i.remainingHours)),
    unassignedHours: round2(sum(loose, (i) => i.remainingHours)),
    unassigned: loose.map((issue) => ({ ...issue, estimated: items.get(issue.key)?.estimated !== false })),
    unestimated: unestimated.length,
  };
}

// ---------------------------------------------------------------------------------------------------------------
// Delivery, status, stale and blocked, bottlenecks, quality

/**
 * Delivery by Pulse's commitment definition (`SprintMetrics.of`) over the committed items: done ÷ committed in story
 * points, or in issues when none are committed in points (`unit`), and carried over (closed periods). `commitment` is
 * null with nothing committed. With `podId` null, over every active POD's items.
 */
export function delivery(model, podId = null) {
  const items = podId ? podItems(model, podId) : period(model).items.filter((it) => owningPodOf(model, it));
  const closed = model.team?.internal?.layout === 'closed';
  const m = sprintMetrics(
    items
      .filter((it) => it.committed)
      .map((it) => ({ key: it.key, status: it.status, storyPoints: it.storyPoints, carriedOver: closed && it.status !== 'Done' })),
  );

  return { committed: m.com, done: m.dsp, commitment: m.commit, unit: m.unit, carriedOver: m.carry.length, issues: m.issues };
}

/** Items per status, in workflow order: `[{ status, count, share }]` (share in percent, null with no items). */
export function statusDistribution(model, podId) {
  const items = podItems(model, podId);

  return STATUSES.map((status) => {
    const count = items.filter((i) => i.status === status).length;
    return { status, count, share: percent(count, items.length) };
  });
}

/** The POD's items as the adapter's issues at the response's today (with Pulse's flags). */
function podIssues(model, podId) {
  const today = model.team?.internal?.today;
  return podItems(model, podId).map((it) => ({ item: it, issue: issueOf(it, today) }));
}

/**
 * Blocked, stale and overdue items of a POD, by Pulse's rules (`Workload.flags`: Stale after `staleDays` idle days,
 * Overdue past the due date), longest waiting first.
 */
export function staleBlocked(model, podId) {
  const employees = employeeMap(model);
  const row = ({ item, issue }) => ({
    key: item.key,
    title: item.title,
    status: item.status,
    assignee: employees.get(item.assigneeId)?.name ?? null,
    blockedReason: item.blockedReason,
    blockedDays: item.phaseDays?.blocked ?? 0,
    idleDays: issue.idleDays,
    flags: issue.flags.map((f) => f[1]),
  });
  const issues = podIssues(model, podId);
  const has = (label) => ({ issue }) => issue.flags.some((f) => f[1] === label);

  return {
    blocked: issues
      .filter(({ item }) => item.blocked)
      .sort((a, b) => (b.item.phaseDays?.blocked ?? 0) - (a.item.phaseDays?.blocked ?? 0) || a.item.key.localeCompare(b.item.key))
      .map(row),
    stale: issues.filter(has('Stale')).sort((a, b) => b.issue.idleDays - a.issue.idleDays || a.item.key.localeCompare(b.item.key)).map(row),
    overdue: issues.filter(has('Overdue')).sort((a, b) => a.item.key.localeCompare(b.item.key)).map(row),
  };
}

/** The POD's `PhaseBottlenecksCard` payload: `PhaseDwell.averages` and `PhaseDwell.stalled` over its items. */
export function bottlenecks(model, podId, periodShort = '') {
  const names = new Map((model.employees ?? []).map((e) => [e.id, e.name]));
  return bottleneckCard(podItems(model, podId), model.team?.internal?.today, names, periodShort);
}

/** Bugs of a POD: totals, production bugs (`BugStats.isProduction`: environment Production), open and by severity. */
export function quality(model, podId) {
  const employees = employeeMap(model);
  const bugs = podItems(model, podId).filter((i) => i.type === 'Bug');
  const production = bugs.filter((i) => i.environment === 'Production');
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
      assignee: employees.get(i.assigneeId)?.name ?? null,
    })),
  };
}

// ---------------------------------------------------------------------------------------------------------------
// Effort distribution and contribution matrix (the only new calculations)

const WORK_TYPE_KEYS = new Set(WORK_TYPES.map((w) => w.key));

/** The work type of an effort entry; an entry without a known one counts as Other Activities, so totals reconcile. */
function activityOf(entry) {
  return WORK_TYPE_KEYS.has(entry.activity) ? entry.activity : 'other';
}

/** The effort entries on a POD's items (the entries behind its per-issue hours). */
function podEntries(model, podId) {
  const owned = new Set(podItems(model, podId).map((it) => it.key));
  return (period(model).effort ?? []).filter((e) => owned.has(e.itemKey));
}

/**
 * POD effort distribution (decisions 6 and 10): hours on the POD's items by work type, and each type's share of its
 * attributed effort. A share of effort, never a utilization. `{ total, types: [{ key, label, hours, share }] }`;
 * shares are null with no effort.
 */
export function effortDistribution(model, podId) {
  const entries = podEntries(model, podId);
  const total = sum(entries, (e) => e.hours);

  return {
    total: round2(total),
    types: WORK_TYPES.map((w) => {
      const hours = sum(
        entries.filter((e) => activityOf(e) === w.key),
        (e) => e.hours,
      );

      return { key: w.key, label: w.label, hours: round2(hours), share: percent(hours, total) };
    }),
  };
}

/**
 * Cross-functional contribution: hours on the POD's items by the contributor's primary role (rows) and work type
 * (columns), with totals. Non-members count under their role. Aggregated by role only.
 * `{ workTypes, rows: [{ role, cells: { [type]: hours }, total }], totals: { [type]: hours }, total }`.
 */
export function contributionMatrix(model, podId) {
  const employees = employeeMap(model);
  const entries = podEntries(model, podId);
  const roleOf = (e) => employees.get(e.employeeId)?.role;

  const rows = ROLES.map((role) => {
    const mine = entries.filter((e) => roleOf(e) === role);
    const cells = Object.fromEntries(WORK_TYPES.map((w) => [w.key, round2(sum(mine.filter((e) => activityOf(e) === w.key), (e) => e.hours))]));

    return { role, cells, total: round2(sum(mine, (e) => e.hours)) };
  });

  return {
    workTypes: WORK_TYPES.map((w) => ({ key: w.key, label: w.label })),
    rows,
    totals: Object.fromEntries(effortDistribution(model, podId).types.map((t) => [t.key, t.hours])),
    total: round2(sum(entries, (e) => e.hours)),
  };
}

/** Every POD, sorted by name, with its id, name, code and whether it is active (the comparison's rows). */
export function podList(model) {
  return (model.pods ?? []).map((p) => ({ podId: p.id, name: p.name, code: p.code, active: p.active !== false })).sort(byName);
}

// ---------------------------------------------------------------------------------------------------------------
// Overview (task 11.1)

function layoutOf(model) {
  return model.team?.internal?.layout ?? null;
}

/** The active PODs a person belongs to, by name. */
function podsOf(model, employeeId) {
  const ids = new Set((model.memberships ?? []).filter((m) => m.employeeId === employeeId).map((m) => m.podId));
  return activePods(model).filter((p) => ids.has(p.id)).sort(byName);
}

/**
 * People available for more work in the live sprint: `liveKpis.underUtilized` over everyone's rows (forecast below
 * `under`, never onboarding), sorted by name, each with role, PODs, forecast, band and free hours. Null outside the
 * live sprint.
 */
export function availableForMore(model) {
  if (layoutOf(model) !== 'live') {
    return null;
  }

  const rows = loadRows(model);
  const employees = employeeMap(model);

  return liveKpis([...rows.values()])
    .underUtilized.map((b) => {
      const row = rows.get(b.id);
      const e = employees.get(b.id);

      return {
        employeeId: b.id,
        name: b.name,
        role: e?.role ?? null,
        pods: podsOf(model, b.id).map((p) => ({ podId: p.id, name: p.name })),
        kind: classOf(model, b.id),
        utilization: b.utilization,
        band: row.band,
        freeHours: freeHours(row),
      };
    })
    .sort(byName);
}

/**
 * The unassigned open tickets of the live or planned sprint (the contract's `unassigned`), each with its owning POD
 * (null for Unmapped work), priority, due date, remaining hours and whether it has an estimate, by key. Null in a
 * closed period.
 */
export function unassignedWork(model) {
  const layout = layoutOf(model);

  if (layout !== 'live' && layout !== 'planned') {
    return null;
  }

  const items = new Map(period(model).items.map((it) => [it.key, it]));

  return (model.team.unassigned?.items ?? [])
    .filter((issue) => issue.status !== 'Done')
    .map((issue) => {
      const item = items.get(issue.key);
      const pod = owningPodOf(model, item);

      return {
        key: issue.key,
        summary: issue.summary ?? item?.title ?? '',
        status: issue.status,
        podId: pod?.id ?? null,
        podName: pod?.name ?? null,
        owningPod: item?.owningPod ?? null,
        priority: item?.priority ?? null,
        dueDate: item?.dueDate ?? null,
        remainingHours: issue.remainingHours,
        estimated: item?.estimated !== false,
      };
    })
    .sort((a, b) => a.key.localeCompare(b.key, undefined, { numeric: true }));
}

/**
 * One POD's comparison row (the overview's minimum for the demo flow): Dedicated and Shared members, attributed
 * effort, delivery, and in the live or planned sprint its remaining, unassigned and unestimated work (null otherwise),
 * blocked items and production bugs. No capacity, FTE or utilization.
 */
export function podRow(model, podId) {
  const pod = (model.pods ?? []).find((p) => p.id === podId);
  const ids = memberIds(model, podId);
  const d = delivery(model, podId);
  const open = podOpenWork(model, podId);
  const q = quality(model, podId);

  return {
    podId,
    name: pod?.name ?? podId,
    code: pod?.code ?? '',
    active: pod?.active !== false,
    members: ids.length,
    dedicated: ids.filter((id) => classOf(model, id) === 'Dedicated').length,
    shared: ids.filter((id) => classOf(model, id) === 'Shared').length,
    attributed: podEffort(model, podId).attributed,
    committed: d.committed,
    done: d.done,
    commitment: d.commitment,
    unit: d.unit,
    remainingHours: open?.remainingHours ?? null,
    unassignedHours: open?.unassignedHours ?? null,
    unassignedCount: open?.unassigned.length ?? null,
    unestimated: open?.unestimated ?? null,
    blocked: staleBlocked(model, podId).blocked.length,
    productionBugs: q.productionBugs,
  };
}

// ---------------------------------------------------------------------------------------------------------------
// POD detail: member utilization and forecast (task 11.3)

/** The members of a POD, then the non-members who logged effort on its items (contributors), as person ids. */
function detailIds(model, podId) {
  const members = memberIds(model, podId);
  const inPod = new Set(members);
  const contributors = [...podEffort(model, podId).byPerson.values()].filter((p) => p.here > 0 && !inPod.has(p.employeeId)).map((p) => p.employeeId);

  return { members, contributors };
}

/**
 * The member table of a POD's detail: each member, then each non-member contributor (`contributor: true`), sorted by
 * name. Each row carries the person's Team utilization table row as it is (`person`: live, planned or closed layout),
 * their free hours in the live or planned sprint (null otherwise), their classification, and their period effort on
 * this POD's items and elsewhere. Nothing here is a POD utilization.
 */
export function memberTable(model, podId) {
  const { members, contributors } = detailIds(model, podId);
  const employees = employeeMap(model);
  const people = new Map((model.team?.people ?? []).map((p) => [p.id, p]));
  const rows = loadRows(model);
  const effort = podEffort(model, podId).byPerson;
  const layout = layoutOf(model);

  return [...members.map((id) => [id, false]), ...contributors.map((id) => [id, true])]
    .map(([id, contributor]) => {
      const e = employees.get(id);
      const load = rows.get(id);

      return {
        employeeId: id,
        name: e?.name ?? id,
        role: e?.role ?? null,
        kind: classOf(model, id),
        contributor,
        effortHere: effort.get(id)?.here ?? 0,
        effortElsewhere: effort.get(id)?.elsewhere ?? 0,
        person: people.get(id) ?? null,
        freeHours: (layout === 'live' || layout === 'planned') && load && !load.onboarding ? freeHours(load) : null,
      };
    })
    .sort(byName);
}

/**
 * The heatmap rows (`team.heatmap.rows`, as People shows them) of a POD's members and contributors, sorted by name,
 * never by utilization. Null for a release, which shows utilization by sprint instead.
 */
export function memberHeatmap(model, podId) {
  const heatmap = model.team?.heatmap;

  if (!heatmap) {
    return null;
  }

  const { members, contributors } = detailIds(model, podId);
  const ids = new Set([...members, ...contributors]);

  return { days: heatmap.days, today: heatmap.today, rows: heatmap.rows.filter((r) => ids.has(r.id)).sort(byName) };
}

/**
 * A release's utilization by sprint over a POD's members (`WorkViews` utilization by sprint with the members as the
 * team): their load across all their work, as People shows a release, never the POD's own utilization. Empty outside a
 * release.
 */
export function membersBySprint(model, podId) {
  const sprints = model.team?.sprints ?? [];

  if (!sprints.length) {
    return [];
  }

  const ids = new Set(memberIds(model, podId));
  const roster = (model.employees ?? []).filter((e) => ids.has(e.id));

  if (!roster.length) {
    return [];
  }

  return utilizationBySprint(
    sprints.map((x) => ({ key: x.period, short: x.short })),
    roster,
    undefined,
    { activeSprint: sprints.find((x) => x.live)?.period ?? null, assignments: model.team?.internal?.assignments ?? [] },
  );
}

// ---------------------------------------------------------------------------------------------------------------
// Member drawer (task 11.4)

/**
 * One person's drill-down (spec "Member drill-down"), across every POD:
 * - `person`: their Team utilization table row as is, with `forecast` in the live sprint (null otherwise)
 * - `forecastIssues`: the forecast's open issues, each with its owning POD (null for Unmapped), and `byPod`: their
 *   remaining hours by owning POD (Unmapped last)
 * - `unestimated`: open issues without an estimate (counted as 0 h by the forecast)
 * - `completed`: their Done items in the period
 * - `contributionByPod`: their period issue hours by owning POD; `contributionByActivity`: their effort by work type
 *   (descriptive only)
 * - `contributedNotAssigned`: tickets they logged effort on while someone else (or no one) is the assignee
 */
export function memberDetail(model, employeeId) {
  const employees = employeeMap(model);
  const e = employees.get(employeeId);
  const person = (model.team?.people ?? []).find((p) => p.id === employeeId) ?? null;
  const forecast = person?.forecast ?? null;
  const items = new Map(period(model).items.map((it) => [it.key, it]));
  const podOf = (key) => owningPodOf(model, items.get(key)) ?? null;
  const pods = activePods(model);
  const order = (list) =>
    [...list].sort((a, b) => (a.podId === null) - (b.podId === null) || String(a.name).localeCompare(String(b.name)));

  const forecastIssues = (forecast?.issues ?? []).map((issue) => {
    const pod = podOf(issue.key);
    return { ...issue, podId: pod?.id ?? null, podName: pod?.name ?? null };
  });

  const byPodMap = new Map();

  for (const issue of forecastIssues) {
    const row = byPodMap.get(issue.podId) ?? { podId: issue.podId, name: issue.podName ?? 'Unmapped', hours: 0, issues: 0 };
    row.hours += issue.remainingHours;
    row.issues += 1;
    byPodMap.set(issue.podId, row);
  }

  const open = (model.team?.internal?.liveIssues?.[employeeId] ?? []).filter((issue) => issue.status !== 'Done');
  const unestimated = open.filter((issue) => items.get(issue.key)?.estimated === false && !issue.simulated).length;

  const completed = period(model)
    .items.filter((it) => it.assigneeId === employeeId && it.status === 'Done')
    .map((it) => ({ key: it.key, title: it.title, type: it.type, podId: podOf(it.key)?.id ?? null, podName: podOf(it.key)?.name ?? null }))
    .sort((a, b) => a.key.localeCompare(b.key, undefined, { numeric: true }));

  const hoursByPod = new Map([...pods.map((p) => [p.id, 0]), [null, 0]]);

  for (const x of issueHours(model).filter((h) => h.employeeId === employeeId)) {
    const id = podOf(x.key)?.id ?? null;
    hoursByPod.set(id, (hoursByPod.get(id) ?? 0) + x.hours);
  }

  const contributionByPod = order(
    [...hoursByPod]
      .filter(([, h]) => h > 0)
      .map(([podId, h]) => ({ podId, name: podId ? pods.find((p) => p.id === podId).name : 'Unmapped', hours: round2(h) })),
  );

  const mine = (period(model).effort ?? []).filter((x) => x.employeeId === employeeId);
  const total = sum(mine, (x) => x.hours);
  const contributionByActivity = WORK_TYPES.map((w) => {
    const h = sum(mine.filter((x) => activityOf(x) === w.key), (x) => x.hours);
    return { key: w.key, label: w.label, hours: round2(h), share: percent(h, total) };
  });

  const elsewhere = new Map();

  for (const x of mine) {
    const it = items.get(x.itemKey);

    if (it && it.assigneeId !== employeeId) {
      elsewhere.set(it.key, (elsewhere.get(it.key) ?? 0) + x.hours);
    }
  }

  const contributedNotAssigned = [...elsewhere]
    .map(([key, h]) => {
      const it = items.get(key);
      return {
        key,
        title: it.title,
        status: it.status,
        assignee: employees.get(it.assigneeId)?.name ?? null,
        podId: podOf(key)?.id ?? null,
        podName: podOf(key)?.name ?? null,
        hours: round2(h),
      };
    })
    .sort((a, b) => a.key.localeCompare(b.key, undefined, { numeric: true }));

  return {
    employeeId,
    name: e?.name ?? employeeId,
    role: e?.role ?? null,
    kind: classOf(model, employeeId),
    pods: podsOf(model, employeeId).map((p) => ({ podId: p.id, name: p.name })),
    person,
    forecast,
    forecastIssues,
    byPod: order([...byPodMap.values()].map((r) => ({ ...r, hours: round2(r.hours) }))),
    unestimated,
    completed,
    contributionByPod,
    contributionByActivity,
    effortTotal: round2(total),
    contributedNotAssigned,
  };
}
