/**
 * POD utilization prototype: the mock adapter of `GET /utilization/team` (change pod-utilization-prototype, design
 * decisions 2 and 3).
 *
 * For any period key, `teamFor` returns the object the endpoint returns for it, for the whole mock roster:
 * - the active sprint: the live layout (`people`, `heatmap` with forecast cells, `unassigned`, `staleIssues`, live
 *   `kpis`), with podMock's fixed demo date standing in for today
 * - a sprint that has not started: People's planned layout (planned load, no logged cells)
 * - any other period: the closed layout (period rows with their breakdown, logged cells; a release shows utilization
 *   by sprint instead of a daily heatmap)
 *
 * Every figure comes from a mirror of a named Java function, ported line for line with its source in the comment, over
 * podMock's raw facts. POD views filter these rows by membership and never recalculate them, so a person has one
 * forecast in every view (decision 3).
 *
 * `internal` is not part of the contract: it holds the per-person rows and live issues the server keeps inside
 * `TeamFormulas` (the inputs of `liveKpis`, `closedKpis` and `rebalance`), and the mock period the response was built
 * from. Only podMetrics reads it.
 *
 * Demo data only. Pure JavaScript with no Vue import, so `node --test` loads it as is. Production replaces this module
 * with the endpoint.
 */
import { HOLIDAYS, ONBOARDING_IDS, generatePeriod, seedEmployees } from './podMock.js';

/**
 * The default rules in force (`RuleCatalogue` defaults): `focus` and `dayHours` hours, the band edges `under`,
 * `healthy` and `over`, `staleDays`, `notStartedPct`, and the phase wait limits in working days.
 */
export const RULES = Object.freeze({
  focus: 6,
  dayHours: 8,
  under: 60,
  healthy: 85,
  over: 120,
  staleDays: 2,
  notStartedPct: 40,
  reviewWaitAlertDays: 2,
  qaWaitAlertDays: 2,
});

/** `Workload.NO_CAPACITY`: the utilization of a person with no working day left. */
export const NO_CAPACITY = 999;

/** `WorkIntervals.MAX_DAY_LOAD_PCT`: a day never reads above this. */
export const MAX_DAY_LOAD_PCT = 200;

/** `TeamViews.STALE_SHARE_ALERT`: stale share of open work above which the KPI alerts. */
export const STALE_SHARE_ALERT = 0.3;

/** `WorkThresholds.STALE_ITEMS`: stale issues of one person from which the Action center raises a Medium item. */
export const STALE_ITEMS = 2;

/** `WorkThresholds.PHASE_WAIT_HIGH`: a phase wait past this many times its limit is High. */
export const PHASE_WAIT_HIGH = 2;

/** `PhaseDwell.STALLED_LIMIT`: stalled issues listed at most. */
export const STALLED_LIMIT = 5;

/** `WorkThresholds.FORECAST_FIT_TONES`: sprint fit meter, neutral at 100, accent from 80, else danger. */
export const FORECAST_FIT_TONES = Object.freeze([{ min: 100, tone: '' }, { min: 80, tone: 'accent' }, { tone: 'danger' }]);

/** `CoreThresholds.NEW_JOINER_MONTHS`. */
export const NEW_JOINER_MONTHS = 3;

/** `WorkIntervals.windowHours` with the default working window, 10:00 to 18:00. */
const WINDOW_HOURS = 8;

/** `TeamViews.STALE_SIGNALS`: the flags that make an open issue count in the Stale issues KPI. */
const STALE_SIGNALS = ['Stale', 'Overdue', 'Not started'];

/** `SprintMetrics.ISSUES` and `POINTS`. */
const ISSUES = 'issues';
const POINTS = 'points';

/** `CALIBRATION_SPRINTS`: closed sprints `hoursPerPoint` calibrates over. */
const CALIBRATION_SPRINTS = 3;

const DAY_MS = 86400000;

// ---------------------------------------------------------------------------------------------------------------
// Small helpers, as their Java counterparts behave

/** `TeamViews.number`: a number field, else 0. */
function number(row, key) {
  const v = row?.[key];
  return typeof v === 'number' && Number.isFinite(v) ? v : 0;
}

/** `Workload.number`: a number field, or null. */
function numberOrNull(row, key) {
  const v = row?.[key];

  if (v == null) {
    return null;
  }

  const n = Number(v);
  return Number.isFinite(n) ? n : null;
}

function orZero(value) {
  return value ?? 0;
}

/** `TeamViews.round2`. */
function round2(value) {
  return Math.round(value * 100) / 100;
}

/** `Num.round(value, 1)`. */
function round1(value) {
  return Math.round(value * 10) / 10;
}

function addDays(date, n) {
  return new Date(Date.parse(`${date}T00:00:00Z`) + n * DAY_MS).toISOString().slice(0, 10);
}

function isWeekday(date) {
  const d = new Date(`${date}T00:00:00Z`).getUTCDay();
  return d !== 0 && d !== 6;
}

const HOLIDAY_SET = new Set(HOLIDAYS);

/** The company calendar: a weekday that is not a company holiday. */
function companyWorking(date) {
  return isWeekday(date) && !HOLIDAY_SET.has(date);
}

/** `Workload.count`: working days from `from` to `to`, both included. */
export function count(from, to, working) {
  let n = 0;

  for (let day = from; day <= to; day = addDays(day, 1)) {
    if (working(day)) {
      n += 1;
    }
  }

  return n;
}

/** `Appraisal.monthsBetween`: whole months from one date to another. */
function monthsBetween(from, to) {
  const [fy, fm, fd] = from.split('-').map(Number);
  const [ty, tm, td] = to.split('-').map(Number);
  const months = (ty - fy) * 12 + (tm - fm);

  return td < fd ? months - 1 : months;
}

/** `CoreThresholds.tone`: the first band whose `min` the value reaches, else the band without one. */
export function tone(value, bands) {
  if (value == null) {
    return '';
  }

  for (const band of bands) {
    if (band.min == null || value >= band.min) {
      return band.tone;
    }
  }

  return '';
}

// ---------------------------------------------------------------------------------------------------------------
// Workload

/**
 * `Workload.band`: `[tone, label]` of a utilization %: Under below `under`, Healthy below `healthy`, At capacity up
 * to 100, Over up to `over`, then Critical.
 */
export function band(utilization, rules = RULES) {
  if (utilization < (rules.under ?? 60)) {
    return ['info', 'Under'];
  }

  if (utilization < (rules.healthy ?? 85)) {
    return ['ok', 'Healthy'];
  }

  if (utilization <= 100) {
    return ['accent', 'At capacity'];
  }

  if (utilization <= (rules.over ?? 120)) {
    return ['warn', 'Over'];
  }

  return ['danger', 'Critical'];
}

/** `PhaseDwell.isQa`: the Jira status name is a QA status ("in qa"), ignoring case. */
function isQa(name) {
  return name != null && String(name).trim().toLowerCase() === 'in qa';
}

/** `Workload.inQa`. */
function inQa(issue) {
  return issue.status !== 'Done' && isQa(issue.statusName);
}

/** `Workload.waitsOnOthers`: in QA, or in a tool status that waits (such as Blocked). */
export function waitsOnOthers(issue) {
  return inQa(issue) || issue.waiting === true;
}

/** `Workload.owesDevWork`: To Do or In Progress, not waiting on someone else. */
function owesDevWork(issue) {
  return (issue.status === 'To Do' || issue.status === 'In Progress') && !waitsOnOthers(issue);
}

/** `Workload.overdue`: the due date has passed, never for a Done issue or one that waits on someone else. */
export function overdue(issue, today) {
  if (issue.status === 'Done' || waitsOnOthers(issue)) {
    return false;
  }

  return issue.dueOn != null && issue.dueOn < today;
}

/** `Workload.stalable`: In Progress or In Review and not waiting; never an In Review issue with a recorded review stint. */
function stalable(issue) {
  if (String(issue.issueType ?? '').trim().toLowerCase() === 'epic' || inQa(issue)) {
    return false;
  }

  if (issue.status === 'In Review' && issue.phase?.current?.phase === 'review') {
    return false;
  }

  return (issue.status === 'In Progress' || issue.status === 'In Review') && issue.waiting !== true;
}

/**
 * `Workload.remainingHours`: 0 for an issue waiting on others; else the Jira remaining estimate, else estimate − spent
 * (never below 0), else story points × hours per point (once calibrated), else 0. The mock has no Dev windows, so the
 * Dev-window fallback never applies.
 */
export function remainingHours(issue, hoursPerPoint) {
  if (waitsOnOthers(issue)) {
    return 0;
  }

  const remaining = numberOrNull(issue, 'remainingHours');

  if (remaining != null) {
    return remaining;
  }

  const estimate = numberOrNull(issue, 'estimateHours');

  if (estimate != null) {
    return Math.max(0, estimate - orZero(numberOrNull(issue, 'spentHours')));
  }

  const points = numberOrNull(issue, 'storyPoints');
  const perPoint = hoursPerPoint ?? 0;

  if (points != null && points > 0 && perPoint > 0) {
    return points * perPoint;
  }

  return 0;
}

/**
 * `WorkloadFormulas.hoursPerPoint`: hours spent per story point over a person's done issues with points (of the last 3
 * closed sprints), or null without any.
 */
export function hoursPerPoint(issues) {
  let spent = 0;
  let points = 0;

  for (const issue of issues) {
    if (issue.status === 'Done' && (issue.storyPoints ?? 0) > 0) {
      spent += orZero(numberOrNull(issue, 'spentHours'));
      points += issue.storyPoints;
    }
  }

  return points === 0 ? null : spent / points;
}

/** `Workload.sprintElapsedPct`: working days of the sprint before today, as % of all its working days. */
export function sprintElapsedPct(start, workEnd, today, working = companyWorking) {
  const all = count(start, workEnd, working);
  const past = count(start, today, working) - 1;

  return all === 0 ? 0 : Math.round((past * 100) / all);
}

/**
 * `Workload.flags`, the signals that feed a figure here: Overdue, Stale (idle above `staleDays`), the phase bottleneck
 * flag, and Not started (a To Do issue once the sprint is past `notStartedPct`). Estimate +50% and Low logged time feed
 * no POD figure and are left out. The mock records each issue's idle working days directly (`idleDays`), where Pulse
 * counts them from the last activity (`Workload.idleDays`).
 */
export function flags(issue, today, rules = RULES, elapsedPct = 0) {
  const out = [];

  if (issue.status === 'Done') {
    return out;
  }

  const idle = issue.idleDays ?? 0;

  if (overdue(issue, today)) {
    out.push(['danger', 'Overdue']);
  }

  if (stalable(issue) && idle > (rules.staleDays ?? 2)) {
    out.push(['accent', 'Stale']);
  }

  if (issue.phase?.bottleneck) {
    out.push(['warn', issue.phase.bottleneck.flag]);
  }

  if (issue.status === 'To Do' && issue.waiting !== true && elapsedPct > (rules.notStartedPct ?? 40)) {
    out.push(['accent', 'Not started']);
  }

  return out;
}

/** `Workload.hasFlag`. */
export function hasFlag(issue, label) {
  return (issue.flags ?? []).some((f) => f[1] === label);
}

/**
 * `Workload.live`: the live sprint of one person. `cap` is the person's working days from today to the sprint's last
 * working day, `work` the remaining hours ÷ `focus`, `util` round(`work` ÷ `cap` × 100), or `NO_CAPACITY` when `cap`
 * is 0. Stale here means any of Stale, Overdue or Not started, never for an issue that waits on someone else.
 *
 * @param {{ today: string, sprintWorkEnd: string, working: (date: string) => boolean }} window
 */
export function liveMetrics(issues, window, rules = RULES, hoursPerPointValue = null) {
  const open = [];
  const done = [];
  const stale = [];
  const late = [];
  let remaining = 0;
  let points = 0;
  let oldest = 0;

  for (const issue of issues) {
    points += orZero(numberOrNull(issue, 'storyPoints'));

    if (issue.status === 'Done') {
      done.push(issue.key);
      continue;
    }

    open.push(issue.key);
    remaining += remainingHours(issue, hoursPerPointValue);

    if (owesDevWork(issue) && overdue(issue, window.today)) {
      late.push(issue.key);
    }

    const signal = !waitsOnOthers(issue) && (issue.flags ?? []).some((f) => STALE_SIGNALS.includes(f[1]));

    if (signal) {
      stale.push(issue.key);
      oldest = Math.max(oldest, issue.idleDays ?? 0);
    }
  }

  const work = remaining / (rules.focus ?? 6);
  const capacity = count(window.today, window.sprintWorkEnd, window.working);
  const utilization = capacity === 0 ? NO_CAPACITY : Math.round((work / capacity) * 100);

  return {
    open,
    rem: remaining,
    work,
    cap: capacity,
    util: utilization,
    band: band(utilization, rules),
    stale,
    overdue: late,
    sp: points,
    done,
    oldest,
  };
}

/**
 * `Workload.planned`: the planned load of a sprint that has not started: the remaining hours of the person's open
 * issues at `focus` hours a day, over the person's working days of the sprint's window (`from` to `workEnd`).
 */
export function plannedMetrics(issues, from, workEnd, working, rules = RULES, hoursPerPointValue = null) {
  const open = [];
  let remaining = 0;

  for (const issue of issues) {
    if (issue.status !== 'Done') {
      open.push(issue.key);
      remaining += remainingHours(issue, hoursPerPointValue);
    }
  }

  const work = remaining / (rules.focus ?? 6);
  const capacity = count(from, workEnd, working);
  const utilization = capacity === 0 ? NO_CAPACITY : Math.round((work / capacity) * 100);

  return { open, rem: remaining, work, cap: capacity, util: utilization, band: band(utilization, rules) };
}

// ---------------------------------------------------------------------------------------------------------------
// PhaseDwell

/**
 * `PhaseDwell.dwell`, from the mock's phase stints: the time in each phase, and the current stint of an open issue
 * (the last stint, when it is the phase of its status). Days are working days of the 8 h window.
 */
export function dwellOf(item) {
  const stints = item.stints ?? [];
  const phases = {};

  for (const s of stints) {
    const hours = (phases[s.phase]?.hours ?? 0) + s.days * WINDOW_HOURS;
    phases[s.phase] = { hours: round2(hours), days: round1(hours / WINDOW_HOURS) };
  }

  const statusPhase = { 'In Progress': 'dev', 'In Review': 'review', 'In QA': 'qa', Blocked: 'blocked' }[item.status];
  const last = stints[stints.length - 1];
  const current =
    item.status !== 'Done' && last && last.phase === statusPhase
      ? { phase: last.phase, hours: round2(last.days * WINDOW_HOURS), days: round1(last.days) }
      : null;

  return { hasHistory: stints.length > 0, phases, current };
}

/**
 * `PhaseDwell.bottleneck`: Review wait when the current stint is in review for more than `reviewWaitAlertDays`
 * working days, QA wait when in QA for more than `qaWaitAlertDays`; High past `PHASE_WAIT_HIGH` times the limit.
 */
export function bottleneck(dwell, status, dormant = false, rules = RULES) {
  if (!dwell || dormant || status === 'Done') {
    return null;
  }

  const current = dwell.current;

  if (!current) {
    return null;
  }

  let flag;
  let threshold;

  if (current.phase === 'review') {
    flag = 'Review wait';
    threshold = rules.reviewWaitAlertDays ?? 2;
  } else if (current.phase === 'qa') {
    flag = 'QA wait';
    threshold = rules.qaWaitAlertDays ?? 2;
  } else {
    return null;
  }

  const limit = threshold * WINDOW_HOURS;
  const hours = current.hours ?? 0;

  if (limit <= 0 || hours <= limit) {
    return null;
  }

  return { flag, days: current.days, threshold, severity: hours > PHASE_WAIT_HIGH * limit ? 'High' : 'Medium' };
}

/**
 * `PhaseDwell.averages`: the mean time per phase over the issues done in a period (those whose history reached a
 * status with no phase). `{n, phases: {dev, review, qa, blocked: {hours, days}}}`, `phases` empty when `n` is 0.
 */
export function phaseAverages(dwells) {
  const averaged = ['dev', 'review', 'qa', 'blocked'];
  const sums = averaged.map(() => 0);
  let n = 0;

  for (const dwell of dwells) {
    if (!dwell || !dwell.hasHistory || dwell.current != null) {
      continue;
    }

    n += 1;
    averaged.forEach((phase, i) => {
      sums[i] += dwell.phases?.[phase]?.hours ?? 0;
    });
  }

  const phases = {};

  if (n > 0) {
    averaged.forEach((phase, i) => {
      const hours = sums[i] / n;
      phases[phase] = { hours: round2(hours), days: round1(hours / WINDOW_HOURS) };
    });
  }

  return { n, phases };
}

/**
 * `PhaseDwell.stalled`: the open issues with a phase bottleneck right now, longest current wait first, at most
 * `STALLED_LIMIT`: `{items: [{key, summary, assigneeId, assignee, phase, flag, days, threshold, severity}], total}`.
 *
 * @param {Array} open issues (`issueOf`), each with `phase`
 * @param {Map<string, string>} names person id to name
 */
export function stalled(open, names) {
  const flagged = open.filter((i) => i.phase?.bottleneck && i.phase?.current);

  flagged.sort((a, b) => b.phase.current.hours - a.phase.current.hours || String(a.key).localeCompare(String(b.key)));

  return {
    items: flagged.slice(0, STALLED_LIMIT).map((issue) => ({
      key: issue.key,
      summary: issue.summary,
      assigneeId: issue.assigneeId ?? null,
      assignee: issue.assigneeId == null ? null : names.get(issue.assigneeId) ?? null,
      phase: issue.phase.current.phase,
      flag: issue.phase.bottleneck.flag,
      days: issue.phase.bottleneck.days,
      threshold: issue.phase.bottleneck.threshold,
      severity: issue.phase.bottleneck.severity,
    })),
    total: flagged.length,
  };
}

/**
 * The `PhaseBottlenecksCard` payload over some period items: `PhaseDwell.averages` of the done ones and
 * `PhaseDwell.stalled` of the open ones, `{period: {short}, averages, stalled}`.
 *
 * @param {Map<string, string>} names person id to name
 */
export function bottleneckCard(items, today, names, periodShort = '', rules = RULES) {
  const open = items.filter((it) => it.status !== 'Done').map((it) => issueOf(it, today, rules));

  return {
    period: { short: periodShort },
    averages: phaseAverages(items.filter((it) => it.status === 'Done').map(dwellOf)),
    stalled: stalled(open, names),
  };
}

// ---------------------------------------------------------------------------------------------------------------
// The mock item as the issue the Java code reads

/**
 * A podMock item as a live issue row (`work.liveIssues` / `issues_with_assignee` fields): `summary`, `dueOn`,
 * `issueType`, its `phase` (`{current, bottleneck}`) and its `flags` at `today`. The mock's raw remaining, estimate,
 * spent and story-point fields are kept as they are, so `remainingHours` resolves them.
 */
export function issueOf(item, today, rules = RULES, elapsedPct = 0) {
  const dwell = dwellOf(item);
  const issue = {
    key: item.key,
    summary: item.title,
    status: item.status,
    statusName: item.statusName ?? item.status,
    waiting: item.waiting === true,
    issueType: item.type,
    storyPoints: item.storyPoints ?? null,
    estimateHours: item.estimateHours ?? null,
    spentHours: item.spentHours ?? 0,
    remainingHours: item.remainingHours ?? null,
    dueOn: item.dueDate ?? null,
    idleDays: item.idleDays ?? 0,
    assigneeId: item.assigneeId ?? null,
    estimated: item.estimated !== false,
    phase: { current: dwell.current, bottleneck: bottleneck(dwell, item.status, false, rules) },
  };

  issue.flags = flags(issue, today, rules, elapsedPct);

  return issue;
}

// ---------------------------------------------------------------------------------------------------------------
// TeamViews: cells, forecast and breakdowns

/**
 * `TeamViews.dayUtilization`: worklog hours count against `focus` hours, the part in `intervalHours` (time in progress)
 * against `dayHours`, read as `intervalLoad`. Never above `MAX_DAY_LOAD_PCT`.
 */
export function dayUtilization(day, rules = RULES) {
  const focus = rules.focus ?? 6;
  const dayHours = rules.dayHours ?? 8;
  const hours = number(day, 'hours');
  const fromIntervals = Math.min(number(day, 'intervalHours'), hours);
  const load = typeof day.intervalLoad === 'number' ? Math.max(day.intervalLoad, fromIntervals) : fromIntervals;

  return Math.min(MAX_DAY_LOAD_PCT, Math.round(((hours - fromIntervals) / focus + load / dayHours) * 100));
}

/**
 * `TeamViews.heatmapRow`: one row over the active sprint's working days: "—" before joining, then Leave, Visit and
 * Training (onboarding) cells with no value, else `dayUtilization` before today and the live utilization from today,
 * each with its band.
 *
 * @param {Array} load days `{date, today, note: 'Leave' | 'Visit' | null, kind: 'logged' | 'planned', hours, ...}`
 */
export function heatmapRow(load, joinedOn, onboarding, util, rules = RULES) {
  return load.map((day) => {
    const cell = { date: day.date, today: day.today === true };

    if (joinedOn != null && day.date < joinedOn) {
      return { ...cell, kind: 'prejoin', label: '—' };
    }

    if (day.note === 'Leave') {
      return { ...cell, kind: 'leave', label: 'Leave' };
    }

    if (day.note != null) {
      return { ...cell, kind: 'visit', label: 'Visit' };
    }

    if (onboarding) {
      return { ...cell, kind: 'training', label: 'Training' };
    }

    const past = day.kind === 'logged';
    const value = past ? dayUtilization(day, rules) : util == null ? 0 : util;

    return { ...cell, kind: past ? 'logged' : 'planned', value, band: band(value, rules) };
  });
}

/**
 * `TeamViews.periodHeatmapRow`: one row of a closed sprint or a month: the person's day facts on working days up to
 * today, "—" before joining, Leave and Visit with no value, else `dayUtilization` with its band.
 */
export function periodHeatmapRow(facts, today, rules = RULES) {
  const cells = [];

  for (const day of facts) {
    if (!day.weekday || day.holiday || day.date > today) {
      continue;
    }

    const cell = { date: day.date, today: day.date === today };

    if (day.beforeJoining) {
      cells.push({ ...cell, kind: 'prejoin', label: '—' });
    } else if (day.leave) {
      cells.push({ ...cell, kind: 'leave', label: 'Leave' });
    } else if (day.visit) {
      cells.push({ ...cell, kind: 'visit', label: 'Visit' });
    } else {
      const value = dayUtilization(day, rules);
      cells.push({ ...cell, kind: 'logged', value, band: band(value, rules) });
    }
  }

  return cells;
}

/**
 * `TeamViews.withDayBreakdown`: each logged cell with the calculation behind it (`inProgressHours` over `dayHours`,
 * `worklogHours` over `focus`, the uncapped %, whether the cap cut it, and the day's issues). Other cells as they are.
 */
export function withDayBreakdown(cells, days, issuesByDay, rules = RULES) {
  const byDate = new Map((days ?? []).map((d) => [d.date, d]));
  const focus = rules.focus ?? 6;
  const dayHours = rules.dayHours ?? 8;

  return cells.map((cell) => {
    const day = byDate.get(cell.date);

    if (cell.kind !== 'logged' || !day) {
      return cell;
    }

    const hours = number(day, 'hours');
    const fromIntervals = Math.min(number(day, 'intervalHours'), hours);
    const load = typeof day.intervalLoad === 'number' ? Math.max(day.intervalLoad, fromIntervals) : fromIntervals;
    const worklog = hours - fromIntervals;
    const issues = issuesByDay?.[cell.date] ?? [];
    let listed = 0;

    for (const issue of issues) {
      if (issue.source === 'in_progress' && !issue.subTask) {
        listed += number(issue, 'hoursCounted');
      }
    }

    const inProgress = Math.max(load, listed);
    const raw = (worklog / focus + inProgress / dayHours) * 100;

    return {
      ...cell,
      breakdown: {
        inProgressHours: round2(inProgress),
        worklogHours: round2(worklog),
        dayHours,
        focus,
        uncappedPct: Math.round(raw),
        capped: Math.round(raw) > MAX_DAY_LOAD_PCT,
        issues,
      },
    };
  });
}

/** `TeamViews.heatmapAverage`: the rounded mean of a row's logged cells, or null without one. */
export function heatmapAverage(cells) {
  let total = 0;
  let n = 0;

  for (const cell of cells) {
    if (cell.kind === 'logged' && typeof cell.value === 'number') {
      total += cell.value;
      n += 1;
    }
  }

  return n === 0 ? null : Math.round(total / n);
}

/**
 * `TeamViews.forecast`: remaining hours of the open issues over the capacity left (`capacityDays` × `focus`), so `util`
 * is `liveMetrics`'. Issues most remaining first; `excluded` the days of the window the person does not work.
 *
 * @param {object} metrics `liveMetrics`
 * @param {Array} items the person's live issues, each with its resolved `remainingHours`
 * @param {Array} excluded `[{date, reason}]`
 */
export function forecastOf(metrics, items, excluded, rules = RULES) {
  const focus = rules.focus ?? 6;
  const open = (items ?? [])
    .filter((issue) => issue.status !== 'Done')
    .map((issue) => ({
      key: issue.key,
      summary: issue.summary,
      status: issue.status,
      statusName: issue.statusName,
      remainingHours: round2(number(issue, 'remainingHours')),
      dueDate: issue.dueOn ?? null,
      ...(issue.simulated ? { simulated: true } : {}),
    }));

  open.sort((a, b) => b.remainingHours - a.remainingHours || String(a.key).localeCompare(String(b.key)));

  const capacity = metrics.cap ?? 0;

  return {
    remainingHours: round2(number(metrics, 'rem')),
    capacityDays: capacity,
    focus,
    capacityHoursLeft: round2(capacity * focus),
    util: metrics.util,
    issues: open,
    excluded: excluded ?? [],
  };
}

/**
 * `PeriodWork.stats`: a person's period figures from their day facts: `work` the working days up to today (not a
 * holiday, leave day or day before joining), `logged` the hours of those days, and `cover` = logged ÷ (work × dayHours).
 */
export function periodStats(facts, today, rules = RULES) {
  const dayHours = rules.dayHours ?? 8;
  let work = 0;
  let workAll = 0;
  let logged = 0;
  let leave = 0;

  for (const day of facts) {
    const past = day.date <= today;
    const beforeJoining = past && day.beforeJoining === true;
    const counted = past && !beforeJoining && !day.holiday;
    const open = counted && !day.leave;
    const hours = open ? number(day, 'hours') : 0;

    if (day.weekday && !day.holiday && !day.leave && !day.beforeJoining) {
      workAll += 1;

      if (past) {
        work += 1;
      }
    }

    if (counted && day.leave) {
      leave += 1;
    }

    logged += hours;
  }

  return {
    work,
    workAll,
    logged,
    leave,
    daysWorked: logged / dayHours,
    cover: work === 0 ? 0 : Math.round((logged / (work * dayHours)) * 100),
  };
}

/** The gap between a day's listed and counted hours that is only the rounding of its lines (`ROUNDING_GAP`). */
const ROUNDING_GAP = 0.05;

/**
 * `TeamViews.periodBreakdown`: the calculation behind a person's period utilization (logged ÷ working days × dayHours)
 * and the issues behind its hours, most first. The issues' hours, minus `cappedHours`, plus `otherHours`, are
 * `current.loggedHours`.
 *
 * @param {{logged: number, work: number, cover?: number}} stats the figures shown
 */
export function periodBreakdown(stats, facts, dayIssues, today, rules = RULES) {
  const dayHours = rules.dayHours ?? 8;
  const logged = number(stats, 'logged');
  const work = Math.trunc(number(stats, 'work'));
  const out = {
    loggedHours: round2(logged),
    workDays: work,
    dayHours,
    capacityHours: round2(work * dayHours),
    utilization:
      typeof stats.cover === 'number' ? Math.round(stats.cover) : work === 0 ? 0 : Math.round((logged / (work * dayHours)) * 100),
  };

  if (!facts || !facts.length) {
    return { ...out, current: null, changed: false, issues: [], cappedHours: 0, otherHours: 0 };
  }

  const now = periodStats(facts, today, rules);
  const byKey = new Map();
  let capped = 0;
  let other = 0;

  for (const day of facts) {
    const counted = day.date <= today && !day.beforeJoining && !day.holiday && !day.leave;

    if (!counted) {
      continue;
    }

    let listed = 0;

    for (const issue of dayIssues?.[day.date] ?? []) {
      const inProgress = issue.source === 'in_progress';

      if (inProgress && issue.subTask) {
        continue;
      }

      const hours = number(issue, 'hoursCounted');
      listed += hours;

      const key = String(issue.key);

      if (!byKey.has(key)) {
        byKey.set(key, {
          key: issue.key,
          summary: issue.summary,
          status: issue.status,
          statusName: issue.statusName,
          hours: 0,
          inProgressHours: 0,
          worklogHours: 0,
          days: [],
        });
      }

      const sum = byKey.get(key);
      sum.hours += hours;
      sum[inProgress ? 'inProgressHours' : 'worklogHours'] += hours;

      if (!sum.days.includes(day.date)) {
        sum.days.push(day.date);
      }
    }

    const dayCounted = number(day, 'hours');

    if (Math.abs(listed - dayCounted) >= ROUNDING_GAP) {
      capped += Math.max(0, listed - dayCounted);
      other += Math.max(0, dayCounted - listed);
    }
  }

  const issues = [...byKey.values()]
    .filter((issue) => round2(issue.hours) !== 0)
    .map((issue) => ({
      ...issue,
      hours: round2(issue.hours),
      inProgressHours: round2(issue.inProgressHours),
      worklogHours: round2(issue.worklogHours),
    }))
    .sort((a, b) => b.hours - a.hours || String(a.key).localeCompare(String(b.key)));

  return {
    ...out,
    current: {
      loggedHours: round2(now.logged),
      workDays: now.work,
      capacityHours: round2(now.work * dayHours),
      utilization: now.cover,
    },
    changed: Math.abs(round2(now.logged) - round2(logged)) >= 0.01 || now.work !== work,
    issues,
    cappedHours: round2(capped),
    otherHours: round2(other),
  };
}

// ---------------------------------------------------------------------------------------------------------------
// SprintMetrics and the team aggregations

/**
 * `SprintMetrics.of`, the commitment part: committed and done in story points, or in issues when no points are
 * committed (also with none), the commitment %, and the carried-over keys.
 */
export function sprintMetrics(issues, periodWork = {}) {
  let committed = 0;
  let donePoints = 0;
  let doneCount = 0;
  const carry = [];

  for (const issue of issues) {
    const points = orZero(numberOrNull(issue, 'storyPoints'));
    committed += points;

    if (issue.status === 'Done') {
      doneCount += 1;
      donePoints += points;
    }

    if (issue.carriedOver === true) {
      carry.push(issue.key);
    }
  }

  const byIssues = committed === 0;
  const com = byIssues ? issues.length : committed;
  const dsp = byIssues ? doneCount : donePoints;

  return {
    com,
    dsp,
    commit: com === 0 ? null : Math.round((dsp / com) * 100),
    unit: byIssues ? ISSUES : POINTS,
    comSp: committed,
    dspSp: donePoints,
    issues: issues.length,
    doneIssues: doneCount,
    withDeadline: 0,
    onTime: 0,
    carry,
    logged: periodWork.logged ?? null,
    work: periodWork.work ?? null,
    cover: periodWork.cover ?? null,
  };
}

/** `TeamViews.byUtilization`: highest utilization first, then by name. */
export function byUtilization(rows) {
  return [...rows].sort((a, b) => number(b, 'util') - number(a, 'util') || String(a.name ?? '').localeCompare(String(b.name ?? '')));
}

function brief(row) {
  return { id: row.id, name: row.name, utilization: Math.round(number(row, 'util')) };
}

/**
 * `TeamViews.liveKpis`: team utilization = Σ work ÷ Σ cap; Overloaded above 100%; Under-utilized below `under`, never
 * onboarding; the stale share of open issues (plus `unassignedOpen`) and its alert above `STALE_SHARE_ALERT`.
 *
 * @param {Array} rows `{id, name, util, work, cap, open, stale, onboarding}` per person
 */
export function liveKpis(rows, rules = RULES, unassignedOpen = 0) {
  const under = rules.under ?? 60;
  let work = 0;
  let capacity = 0;
  let stale = 0;
  let open = unassignedOpen;
  let onboarding = 0;
  const overloaded = [];
  const low = [];

  for (const row of byUtilization(rows)) {
    work += number(row, 'work');
    capacity += number(row, 'cap');
    stale += row.stale ?? 0;
    open += row.open ?? 0;

    const joiner = row.onboarding === true;

    if (joiner) {
      onboarding += 1;
    }

    if (number(row, 'util') > 100) {
      overloaded.push(brief(row));
    }

    if (number(row, 'util') < under && !joiner) {
      low.push(brief(row));
    }
  }

  const team = capacity > 0 ? Math.round((work / capacity) * 100) : null;

  return {
    people: rows.length,
    onboarding,
    utilization: team,
    band: team == null ? null : band(team, rules),
    overloaded,
    underUtilized: low,
    countable: rows.length - onboarding,
    stale,
    open,
    staleShare: open > 0 ? Math.round((stale * 100) / open) : null,
    staleAlert: open > 0 && stale / open > STALE_SHARE_ALERT,
  };
}

/**
 * `TeamViews.closedKpis`: team utilization = Σ logged ÷ (Σ working days × `dayHours`); the commitment in story points
 * while anyone's issues have some, else in issues; carried over; over 100% and under `under` (never a new joiner).
 *
 * @param {Array} rows `{id, name, logged, work, comSp, dspSp, issuesCommitted, doneIssues, unit, com, dsp, carry, util, newJoiner}`
 */
export function closedKpis(rows, rules = RULES) {
  const under = rules.under ?? 60;
  const dayHours = rules.dayHours ?? 8;
  let logged = 0;
  let work = 0;
  let committed = 0;
  let done = 0;
  let committedIssues = 0;
  let doneIssues = 0;
  let carried = 0;
  const over = [];
  const low = [];

  for (const row of byUtilization(rows)) {
    logged += number(row, 'logged');
    work += number(row, 'work');

    const issueRow = row.unit === ISSUES;
    committed += 'comSp' in row ? number(row, 'comSp') : issueRow ? 0 : number(row, 'com');
    done += 'dspSp' in row ? number(row, 'dspSp') : issueRow ? 0 : number(row, 'dsp');
    committedIssues += 'issuesCommitted' in row ? number(row, 'issuesCommitted') : issueRow ? number(row, 'com') : 0;
    doneIssues += 'doneIssues' in row ? number(row, 'doneIssues') : issueRow ? number(row, 'dsp') : 0;
    carried += row.carry ?? 0;

    if (number(row, 'util') > 100) {
      over.push(brief(row));
    }

    if (number(row, 'util') < under && !row.newJoiner) {
      low.push(brief(row));
    }
  }

  const team = work > 0 ? Math.round((logged / (work * dayHours)) * 100) : 0;
  const byIssues = committed === 0;

  if (byIssues) {
    committed = committedIssues;
    done = doneIssues;
  }

  return {
    people: rows.length,
    utilization: team,
    band: band(team, rules),
    storyPointsDone: done,
    committed,
    commitment: committed > 0 ? Math.round((done / committed) * 100) : null,
    unit: byIssues ? ISSUES : POINTS,
    carriedOver: carried,
    over,
    under: low,
  };
}

/**
 * `TeamViews.plannedKpis`: the team's planned load of a sprint that has not started: Σ planned work ÷ Σ capacity of
 * the people with some, its band, and the open issues plus `unassignedOpen`.
 *
 * @param {Array} rows `{planWork, cap, open}` per person (days)
 */
export function plannedKpis(rows, rules = RULES, unassignedOpen = 0) {
  let work = 0;
  let capacity = 0;
  let open = unassignedOpen;

  for (const row of rows) {
    work += number(row, 'planWork');
    capacity += number(row, 'cap');
    open += row.open ?? 0;
  }

  const team = capacity > 0 ? Math.round((work / capacity) * 100) : null;

  return {
    planned: true,
    utilization: team,
    band: team == null ? null : band(team, rules),
    planWork: work,
    capacity,
    open,
    unassignedOpen,
  };
}

/**
 * `TeamViews.unassigned`: the sprint's issues that count for no person, by key: open count, story points, remaining
 * hours of the open ones (`remainingHours` without a points calibration) and the items.
 */
export function unassigned(issues) {
  let open = 0;
  let points = 0;
  let remaining = 0;
  const items = [];

  for (const issue of [...issues].sort((a, b) => String(a.key ?? '').localeCompare(String(b.key ?? '')))) {
    const done = issue.status === 'Done';
    const hours = done ? 0 : remainingHours(issue, 0);

    if (!done) {
      open += 1;
      remaining += hours;
    }

    points += number(issue, 'storyPoints');
    items.push({
      key: issue.key,
      summary: issue.summary,
      status: issue.status,
      statusName: issue.statusName,
      waiting: issue.waiting === true,
      storyPoints: issue.storyPoints ?? null,
      remainingHours: hours,
      htmlUrl: null,
    });
  }

  return { open, storyPoints: points, remainingHours: remaining, items };
}

/**
 * `TeamViews.staleIssues`: the open issues of one person that the Stale issues KPI counts, with the labels among
 * Stale, Overdue and Not started that made them count.
 */
export function staleIssues(person, staleKeys, issues) {
  return issues
    .filter((issue) => staleKeys.includes(issue.key))
    .map((issue) => ({
      key: issue.key,
      summary: issue.summary,
      status: issue.status,
      statusName: issue.statusName,
      waiting: issue.waiting === true,
      assigneeId: person.id,
      assignee: person.name,
      idleDays: issue.idleDays ?? null,
      flags: (issue.flags ?? []).map((f) => f[1]).filter((label) => STALE_SIGNALS.includes(label)),
      htmlUrl: null,
    }));
}

/** `TeamViews.byIdle`: stale issues idle longest first, then by key. */
export function byIdle(issues) {
  return [...issues].sort((a, b) => (b.idleDays ?? 0) - (a.idleDays ?? 0) || String(a.key).localeCompare(String(b.key)));
}

/**
 * `TeamViews.sprintUtilization`: one sprint on the "by sprint" chart: the average of the people's live utilization
 * for the active sprint (a forecast), else hours logged ÷ (working days × `dayHours`).
 */
export function sprintUtilization(live, liveUtilizations, logged, work, rules = RULES) {
  if (live) {
    return liveUtilizations.length ? Math.round(liveUtilizations.reduce((s, v) => s + v, 0) / liveUtilizations.length) : 0;
  }

  return work > 0 ? Math.round((logged / (work * (rules.dayHours ?? 8))) * 100) : 0;
}

// ---------------------------------------------------------------------------------------------------------------
// From podMock's period to the contract

const periodCache = new Map();

/** A generated period, cached by key and options (generation is deterministic). Read only. */
function periodOf(periodKey, roster, options) {
  const k = `${periodKey}|${options.active === true}|${options.planned === true}|${options.sprintCount ?? ''}|${roster.map((e) => e.id).join(',')}`;

  if (!periodCache.has(k)) {
    if (periodCache.size > 40) {
      periodCache.clear();
    }

    periodCache.set(k, generatePeriod(periodKey, roster, options));
  }

  return periodCache.get(k);
}

/** podMock's day facts as `dayFacts` rows (`PeriodWork.stats` and `periodHeatmapRow` read these flags). */
function factsOf(days) {
  return (days ?? []).map((d) => ({
    date: d.date,
    weekday: isWeekday(d.date),
    holiday: d.note === 'holiday',
    leave: d.note === 'leave',
    visit: d.note === 'visit',
    beforeJoining: d.note === 'prejoin',
    hours: d.hours,
    intervalHours: d.intervalHours,
    intervalLoad: d.intervalLoad,
  }));
}

/**
 * `TeamViews.dayIssues` of one person: the issues behind each day's hours, `{date: [{key, summary, status, statusName,
 * hoursCounted, source, subTask}]}`, largest first.
 */
function dayIssuesOf(period, employeeId, itemsByKey) {
  const byDay = new Map();

  for (const x of period.effort ?? []) {
    if (x.employeeId !== employeeId || !(x.hours > 0)) {
      continue;
    }

    const item = itemsByKey.get(x.itemKey) ?? {};

    if (!byDay.has(x.date)) {
      byDay.set(x.date, []);
    }

    byDay.get(x.date).push({
      key: x.itemKey,
      summary: item.title ?? null,
      status: item.status ?? null,
      statusName: item.statusName ?? item.status ?? null,
      hoursCounted: round2(x.hours),
      source: x.source === 'in_progress' ? 'in_progress' : 'worklog',
      subTask: false,
    });
  }

  const out = {};

  for (const date of [...byDay.keys()].sort()) {
    out[date] = byDay.get(date).sort((a, b) => b.hoursCounted - a.hoursCounted || String(a.key).localeCompare(String(b.key)));
  }

  return out;
}

/** The previous `CALIBRATION_SPRINTS` sprint keys of a sprint key (`s:S43` → `s:S42`, `s:S41`, `s:S40`). */
function calibrationKeys(periodKey) {
  const match = /^s:(\D*)(\d+)$/.exec(String(periodKey));

  if (!match) {
    return [];
  }

  const n = Number(match[2]);
  const keys = [];

  for (let i = 1; i <= CALIBRATION_SPRINTS && n - i > 0; i += 1) {
    keys.push(`s:${match[1]}${n - i}`);
  }

  return keys;
}

/** Each person's `hoursPerPoint` over their done issues of the last 3 closed sprints. */
function hoursPerPointByPerson(periodKey, roster) {
  const done = calibrationKeys(periodKey).flatMap((k) => periodOf(k, roster, {}).items.filter((it) => it.status === 'Done'));
  const out = {};

  for (const e of roster) {
    out[e.id] = hoursPerPoint(done.filter((it) => it.assigneeId === e.id));
  }

  return out;
}

/**
 * The period rows of a closed period (or of the live sprint up to the demo date): for each person, the closed people
 * row (`TeamFormulas`, with `SprintMetrics.of` over their committed items and `PeriodWork.stats`), and the table row
 * with its `breakdown`. The mock's uncommitted items are scope outside the commitment and stay out of it.
 */
function periodRowsOf(period, roster, today, rules, { closed }) {
  const itemsByKey = new Map(period.items.map((it) => [it.key, it]));
  const rows = [];
  const table = new Map();
  const heat = new Map();

  for (const e of roster) {
    const facts = factsOf(period.days?.[e.id]);
    const dayIssues = dayIssuesOf(period, e.id, itemsByKey);
    const stats = periodStats(facts, today, rules);
    const mine = period.items.filter((it) => it.assigneeId === e.id && it.committed);
    const m = sprintMetrics(
      mine.map((it) => ({ key: it.key, status: it.status, storyPoints: it.storyPoints, carriedOver: closed && it.status !== 'Done' })),
      stats,
    );
    const util = stats.cover;
    const newJoiner = e.joinedOn != null && monthsBetween(e.joinedOn, today) < NEW_JOINER_MONTHS;
    const row = {
      id: e.id,
      name: e.name,
      title: e.title,
      level: e.level,
      issues: m.issues,
      issuesDone: m.doneIssues,
      com: m.com,
      dsp: m.dsp,
      commit: m.commit,
      unit: m.unit,
      comSp: m.comSp,
      dspSp: m.dspSp,
      issuesCommitted: m.issues,
      doneIssues: m.doneIssues,
      carry: m.carry.length,
      logged: stats.logged,
      work: stats.work,
      util,
      newJoiner,
    };

    rows.push(row);
    table.set(e.id, {
      id: e.id,
      name: e.name,
      title: e.title,
      level: e.level,
      issuesDone: m.doneIssues,
      issues: m.issues,
      storyPointsDone: m.dsp,
      committed: m.com,
      commitment: m.commit,
      unit: m.unit,
      onTime: m.onTime,
      withDeadline: m.withDeadline,
      carriedOver: m.carry.length,
      logged: stats.logged,
      utilization: Math.round(util),
      band: band(Math.round(util), rules),
      newJoiner,
      breakdown: periodBreakdown({ logged: stats.logged, work: stats.work, cover: util }, facts, dayIssues, today, rules),
    });

    const cells = withDayBreakdown(periodHeatmapRow(facts, today, rules), facts, dayIssues, rules);
    heat.set(e.id, { id: e.id, name: e.name, cells, now: Math.round(util), avg: heatmapAverage(cells), onboarding: false });
  }

  return { rows, table, heat };
}

/** The live sprint: the live layout, with the simulated assignments applied (decision 8). */
function liveTeam(period, roster, assignments, rules) {
  const today = period.demoDate;
  const workingDays = period.workingDays.filter(companyWorking);
  const sprintStart = workingDays[0];
  const sprintWorkEnd = workingDays[workingDays.length - 1];
  const elapsedPct = sprintElapsedPct(sprintStart, sprintWorkEnd, today);
  const perPoint = hoursPerPointByPerson(period.periodKey, roster);
  const itemsByKey = new Map(period.items.map((it) => [it.key, it]));
  const rosterIds = new Set(roster.map((e) => e.id));
  const leave = new Set((period.leave ?? []).map((l) => `${l.employeeId}|${l.date}`));
  const visits = new Set((period.visits ?? []).map((v) => `${v.employeeId}|${v.date}`));

  // live issues by person, and the issues that count for no person
  const issuesByPerson = new Map(roster.map((e) => [e.id, []]));
  let loose = [];

  for (const item of period.items) {
    const issue = issueOf(item, today, rules, elapsedPct);

    if (item.assigneeId && issuesByPerson.has(item.assigneeId)) {
      issuesByPerson.get(item.assigneeId).push(issue);
    } else if (!item.assigneeId) {
      loose.push(issue);
    }
  }

  const applied = applyAssignments(loose, issuesByPerson, assignments, rosterIds, today, rules, elapsedPct);
  loose = applied.loose;

  const rows = [];
  const tableById = new Map();
  const heatById = new Map();
  const liveIssues = {};
  const toDo = {};
  const stale = [];

  for (const e of roster) {
    const issues = issuesByPerson.get(e.id);
    const working = (d) => companyWorking(d) && !leave.has(`${e.id}|${d}`) && !visits.has(`${e.id}|${d}`);
    const metrics = liveMetrics(issues, { today, sprintWorkEnd, working }, rules, perPoint[e.id]);
    const onboarding = ONBOARDING_IDS.includes(e.id);
    const items = issues.map((issue) => ({ ...issue, remainingHours: remainingHours(issue, perPoint[e.id]) }));
    const staleFlagged = items.filter((issue) => hasFlag(issue, 'Stale')).length;
    const factsByDate = new Map((period.days?.[e.id] ?? []).map((d) => [d.date, d]));
    const load = workingDays.map((date) => {
      const fact = factsByDate.get(date) ?? { hours: 0, intervalHours: 0, intervalLoad: 0, note: null };
      const note = fact.note === 'leave' ? 'Leave' : fact.note === 'visit' ? 'Visit' : null;

      return {
        date,
        today: date === today,
        note,
        kind: date < today ? 'logged' : 'planned',
        hours: fact.hours,
        intervalHours: fact.intervalHours,
        intervalLoad: fact.intervalLoad,
      };
    });
    const util = Math.round(metrics.util);
    const cells = withDayBreakdown(heatmapRow(load, e.joinedOn, onboarding, util, rules), load, dayIssuesOf(period, e.id, itemsByKey), rules);
    const excluded = workingDays
      .filter((d) => d >= today && !working(d))
      .map((d) => ({ date: d, reason: leave.has(`${e.id}|${d}`) ? 'leave' : visits.has(`${e.id}|${d}`) ? 'visit' : 'holiday' }));
    const forecast = onboarding ? null : forecastOf(metrics, items, excluded, rules);

    rows.push({
      id: e.id,
      name: e.name,
      title: e.title,
      level: e.level,
      util: metrics.util,
      work: metrics.work,
      cap: metrics.cap,
      rem: metrics.rem,
      band: metrics.band,
      open: metrics.open.length,
      stale: metrics.stale.length,
      overdue: metrics.overdue.length,
      staleFlagged,
      onboarding,
    });
    tableById.set(e.id, {
      id: e.id,
      name: e.name,
      title: e.title,
      level: e.level,
      open: metrics.open.length,
      stale: staleFlagged,
      overdue: metrics.overdue.length,
      work: metrics.work,
      capacity: metrics.cap,
      utilization: metrics.util,
      band: metrics.band,
      onboarding,
      forecast,
      dailyUpdates: null,
      discipline: null,
      index: null,
    });
    heatById.set(e.id, { id: e.id, name: e.name, cells, now: onboarding ? null : util, onboarding, forecast });
    liveIssues[e.id] = items;
    toDo[e.id] = items
      .filter((issue) => issue.status === 'To Do')
      .map((issue) => ({ key: issue.key, summary: issue.summary, remainingHours: issue.remainingHours, htmlUrl: null }));
    stale.push(...staleIssues(e, metrics.stale, items));
  }

  const sorted = byUtilization(rows);
  const looseView = unassigned(loose);
  const history = periodRowsOf(period, roster, today, rules, { closed: false });

  return {
    sprint: period.periodKey,
    live: true,
    planned: false,
    demoDate: today,
    kpis: liveKpis(rows, rules, looseView.open),
    unassigned: looseView,
    staleIssues: { items: byIdle(stale) },
    suggestion: rebalance(rows, toDo, anyone, rules),
    heatmap: {
      days: workingDays,
      today,
      rows: sorted.map((r) => heatById.get(r.id)),
    },
    people: sorted.map((r) => tableById.get(r.id)),
    internal: {
      period,
      today,
      layout: 'live',
      loadRows: rows,
      liveIssues,
      looseIssues: loose,
      toDo,
      applied: applied.applied,
      // the live sprint's history up to the demo date, in the closed layout (People shows no period rows for the
      // live sprint; the POD effort of decision 6 reads these)
      periodRows: history.rows,
      periodPeople: roster.map((e) => history.table.get(e.id)),
    },
  };
}

/** A sprint that has not started: People's planned layout. */
function plannedTeam(period, roster, assignments, rules) {
  const workingDays = period.workingDays.filter(companyWorking);
  const from = workingDays[0];
  const workEnd = workingDays[workingDays.length - 1];
  const today = addDays(from, -1);
  const perPoint = hoursPerPointByPerson(period.periodKey, roster);
  const rosterIds = new Set(roster.map((e) => e.id));
  const leave = new Set((period.leave ?? []).map((l) => `${l.employeeId}|${l.date}`));
  const visits = new Set((period.visits ?? []).map((v) => `${v.employeeId}|${v.date}`));
  const issuesByPerson = new Map(roster.map((e) => [e.id, []]));
  let loose = [];

  for (const item of period.items) {
    const issue = issueOf(item, today, rules, 0);

    if (item.assigneeId && issuesByPerson.has(item.assigneeId)) {
      issuesByPerson.get(item.assigneeId).push(issue);
    } else if (!item.assigneeId) {
      loose.push(issue);
    }
  }

  const applied = applyAssignments(loose, issuesByPerson, assignments, rosterIds, today, rules, 0);
  loose = applied.loose;

  const closed = periodRowsOf(period, roster, today, rules, { closed: false });
  const rows = [];
  const loadRows = [];
  const liveIssues = {};
  const toDo = {};

  for (const e of roster) {
    const issues = issuesByPerson.get(e.id);
    const working = (d) => companyWorking(d) && !leave.has(`${e.id}|${d}`) && !visits.has(`${e.id}|${d}`);
    const load = plannedMetrics(issues, from, workEnd, working, rules, perPoint[e.id]);
    const base = closed.rows.find((r) => r.id === e.id);
    const items = issues.map((issue) => ({ ...issue, remainingHours: remainingHours(issue, perPoint[e.id]) }));

    rows.push({ ...base, util: load.util, open: load.open.length, planWork: load.work, cap: load.cap });
    loadRows.push({
      id: e.id,
      name: e.name,
      title: e.title,
      level: e.level,
      util: load.util,
      work: load.work,
      cap: load.cap,
      rem: load.rem,
      band: load.band,
      open: load.open.length,
      stale: 0,
      overdue: 0,
      staleFlagged: 0,
      onboarding: false,
    });
    liveIssues[e.id] = items;
    toDo[e.id] = items
      .filter((issue) => issue.status === 'To Do')
      .map((issue) => ({ key: issue.key, summary: issue.summary, remainingHours: issue.remainingHours, htmlUrl: null }));
  }

  const looseView = unassigned(loose);
  const sorted = byUtilization(rows);

  return {
    live: false,
    planned: true,
    kpis: { ...closedKpis(rows, rules), ...plannedKpis(rows, rules, looseView.open) },
    unassigned: looseView,
    // a planned sprint's rows carry no breakdown (nothing is logged yet)
    people: sorted.map((r) => {
      const row = { ...closed.table.get(r.id) };
      delete row.breakdown;
      return { ...row, utilization: Math.round(r.util), band: band(Math.round(r.util), rules), open: r.open, work: r.planWork, capacity: r.cap };
    }),
    release: null,
    sprints: [],
    heatmap: { days: [], today, rows: sorted.map((r) => ({ ...closed.heat.get(r.id), now: Math.round(r.util) })) },
    internal: {
      period,
      today,
      layout: 'planned',
      loadRows,
      liveIssues,
      looseIssues: loose,
      toDo,
      applied: applied.applied,
      periodRows: closed.rows,
      periodPeople: roster.map((e) => closed.table.get(e.id)),
    },
  };
}

/** A closed sprint, a month or a release: the closed layout. */
function closedTeam(period, roster, rules, options) {
  const workingDays = period.workingDays;
  const today = workingDays[workingDays.length - 1];
  const closed = periodRowsOf(period, roster, today, rules, { closed: true });
  const daily = period.kind !== 'release';
  const sorted = byUtilization(closed.rows);

  return {
    live: false,
    planned: false,
    kpis: closedKpis(closed.rows, rules),
    unassigned: null,
    people: sorted.map((r) => closed.table.get(r.id)),
    release: null,
    sprints: period.kind === 'release' ? utilizationBySprint(options.sprints ?? [], roster, rules, options) : [],
    heatmap: daily
      ? { days: workingDays.filter(companyWorking), today, rows: sorted.map((r) => closed.heat.get(r.id)) }
      : null,
    internal: {
      period,
      today,
      layout: 'closed',
      loadRows: [],
      liveIssues: {},
      looseIssues: [],
      toDo: {},
      applied: [],
      // the simulated assignments a release's live sprint applies (its utilization by sprint), for POD views
      assignments: options.assignments ?? [],
      periodRows: closed.rows,
      periodPeople: roster.map((e) => closed.table.get(e.id)),
    },
  };
}

/**
 * `TeamFormulas.sprintChart`: team utilization by sprint, oldest first: the active sprint as the average live
 * utilization (a forecast), the others as hours logged ÷ (working days × `dayHours`), each over the whole roster.
 *
 * @param {Array} sprints `[{key, short}]` of the release
 */
export function utilizationBySprint(sprints, roster, rules = RULES, options = {}) {
  return sprints.map((sprint) => {
    const live = sprint.key === options.activeSprint;
    const liveUtils = [];
    let logged = 0;
    let work = 0;

    if (live) {
      const team = liveTeam(periodOf(sprint.key, roster, { active: true }), roster, options.assignments ?? [], rules);
      team.internal.loadRows.forEach((r) => liveUtils.push(r.util ?? 0));
    } else {
      const period = periodOf(sprint.key, roster, {});
      const today = period.workingDays[period.workingDays.length - 1];

      for (const e of roster) {
        const stats = periodStats(factsOf(period.days?.[e.id]), today, rules);
        logged += stats.logged;
        work += stats.work;
      }
    }

    const util = sprintUtilization(live, liveUtils, logged, work, rules);

    return { period: sprint.key, short: sprint.short ?? sprint.key, live, utilization: util, band: band(util, rules) };
  });
}

// ---------------------------------------------------------------------------------------------------------------
// Simulated assignments (decision 8)

/**
 * Applies simulated assignments in order: each adds `{key, summary, status: 'To Do', remainingHours: hours}` (with the
 * ticket's due date) to the person's live issues and takes the ticket out of the issues that count for no person. An
 * assignment whose ticket is not unassigned in this period, or whose person is unknown, is skipped. Nothing else
 * changes: logged days, effort and period figures are built from the mock period, not from these issues.
 */
function applyAssignments(loose, issuesByPerson, assignments, rosterIds, today, rules, elapsedPct) {
  const remaining = [...loose];
  const applied = [];

  for (const a of assignments ?? []) {
    const at = remaining.findIndex((issue) => issue.key === a?.itemKey);
    const hours = Number(a?.hours);

    if (at < 0 || !rosterIds.has(a.employeeId) || !Number.isFinite(hours) || hours <= 0) {
      continue;
    }

    const [ticket] = remaining.splice(at, 1);
    const issue = {
      key: ticket.key,
      summary: ticket.summary,
      status: 'To Do',
      statusName: 'To Do',
      waiting: false,
      issueType: ticket.issueType,
      storyPoints: null,
      estimateHours: null,
      spentHours: 0,
      remainingHours: hours,
      dueOn: ticket.dueOn,
      idleDays: 0,
      assigneeId: a.employeeId,
      estimated: true,
      simulated: true,
      phase: { current: null, bottleneck: null },
    };

    issue.flags = flags(issue, today, rules, elapsedPct);
    issuesByPerson.get(a.employeeId).push(issue);
    applied.push({ itemKey: ticket.key, employeeId: a.employeeId, hours });
  }

  return { loose: remaining, applied };
}

// ---------------------------------------------------------------------------------------------------------------
// Sprint fit, rebalance and Best capacity fit (decision 7)

/**
 * `ActionCenter.forecast`: one person's sprint fit: open issues fill the focus hours left in due-date order (no due
 * date last); what does not fit is likely to carry over. `{remaining, capacity, fits, pct, tone, carry: [{key, rem}]}`.
 * Carry-over appears only once the remaining work exceeds the capacity left, so `pct` drops below 100 exactly when the
 * forecast goes above 100%.
 *
 * @param {{cap: number, rem: number, openIssues: Array<{key: string, rem: number, due: string|null}>}} live
 */
export function sprintFit(live, focus = RULES.focus) {
  const capacity = (live.cap ?? 0) * focus;
  const remaining = live.rem ?? 0;
  const open = [...(live.openIssues ?? [])].sort((a, b) => String(a.due ?? '9').localeCompare(String(b.due ?? '9')));
  const carry = [];
  let filled = 0;

  for (const issue of open) {
    const rem = issue.rem ?? 0;
    filled += rem;

    if (filled > capacity) {
      carry.push({ key: issue.key, rem });
    }
  }

  const pct = remaining > 0 ? Math.min(100, Math.round((capacity / remaining) * 100)) : 100;

  return { remaining, capacity, fits: Math.min(remaining, capacity), pct, tone: tone(pct, FORECAST_FIT_TONES), carry };
}

/** The match of `rebalance` without `skillsMatch` (decision 7): anyone may take anyone's work. */
function anyone() {
  return true;
}

function hoursText(hours) {
  return String(Math.round(hours * 10) / 10);
}

/**
 * `TeamViews.rebalance`: the most loaded person above 100% who has a To Do issue, their biggest To Do issue by remaining
 * hours, and the first person below `under`, by utilization from the top, who is not onboarding, has capacity left and
 * no overdue issue, and whom `match` allows. New levels move the issue's hours at `focus` hours a day. Null when nobody
 * fits. Advisory: nothing is assigned.
 *
 * @param {Array} rows `{id, name, util, work, cap, onboarding, overdue}` per person
 * @param {Object<string, Array>} toDo person id to `[{key, summary, remainingHours}]`
 */
export function rebalance(rows, toDo, match = anyone, rules = RULES) {
  const under = rules.under ?? 60;
  const focus = rules.focus ?? 6;
  const sorted = byUtilization(rows);

  for (const from of sorted) {
    if (number(from, 'util') <= 100 || number(from, 'cap') <= 0) {
      continue;
    }

    const issues = [...(toDo[from.id] ?? [])];

    if (!issues.length) {
      continue;
    }

    issues.sort((a, b) => number(b, 'remainingHours') - number(a, 'remainingHours') || String(a.key ?? '').localeCompare(String(b.key ?? '')));

    const issue = issues[0];
    const hours = number(issue, 'remainingHours');

    for (const to of sorted) {
      const candidate =
        number(to, 'util') < under && !to.onboarding && number(to, 'cap') > 0 && number(to, 'overdue') === 0 && to.id !== from.id;

      if (!candidate || !match(from, to)) {
        continue;
      }

      const fromAfter = Math.round(((number(from, 'work') - hours / focus) / number(from, 'cap')) * 100);
      const toAfter = Math.round(((number(to, 'work') + hours / focus) / number(to, 'cap')) * 100);
      const fromNow = Math.round(number(from, 'util'));
      const toNow = Math.round(number(to, 'util'));

      return {
        issue: { key: issue.key, summary: issue.summary, hours, htmlUrl: null },
        from: { id: from.id, name: from.name, utilization: fromNow, after: fromAfter },
        to: { id: to.id, name: to.name, utilization: toNow, after: toAfter },
        text: `Move ${issue.key} (${hoursText(hours)} h) from ${from.name} (${fromNow}%) to ${to.name} (${toNow}%). New levels ≈ ${fromAfter}% and ${toAfter}%.`,
      };
    }
  }

  return null;
}

/** The per-POD rebalance suggestion (decision 7): `rebalance` over the live rows of the POD's members, without skills. */
export function podRebalance(team, memberIds, rules = RULES) {
  if (team?.internal?.layout !== 'live') {
    return null;
  }

  const ids = new Set(memberIds);

  return rebalance(team.internal.loadRows.filter((r) => ids.has(r.id)), team.internal.toDo, anyone, rules);
}

/**
 * A person's free focus hours in the live (or planned) sprint: capacity left (`cap` × `focus`) − remaining hours, as
 * the rebalance projection reads them. Negative when the person is above 100%.
 */
export function freeHours(row, rules = RULES) {
  return round2(number(row, 'cap') * (rules.focus ?? 6) - number(row, 'rem'));
}

/** Why a person is not free for more work: the rebalance target rule, failed parts in this order. */
export const NOT_FREE_REASONS = Object.freeze({
  onboarding: 'On an onboarding plan',
  noCapacity: 'No working day left in the sprint',
  overdue: 'Finish overdue work first',
  busy: 'Forecast at or above 60%',
});

/** The options shown when no free member stays at or under 100% after the ticket (decision 7). */
export const NO_FIT_OPTIONS = Object.freeze([
  'Reprioritise existing work',
  'Split the ticket',
  'Move it to a later sprint',
  'Include other people',
]);

/** "N open issues without an estimate count as 0 h — this forecast may be understated", or null with none. */
export function unestimatedNote(n) {
  if (!n) {
    return null;
  }

  return n === 1
    ? '1 open issue without an estimate counts as 0 h — this forecast may be understated'
    : `${n} open issues without an estimate count as 0 h — this forecast may be understated`;
}

/**
 * Best capacity fit for an unassigned ticket (decision 7): advisory, about capacity only. RM or the POD lead decides.
 *
 * - candidates: the POD's members (`memberIds`), or everyone with `includeAll`; role is never read
 * - free for more work: the `rebalance` target rule (forecast below `under`, not onboarding, capacity left, no overdue
 *   issue); the others are listed apart with their reasons, and may still be simulated
 * - projection: rebalance's `toAfter` = round((work + hours ÷ focus) ÷ cap × 100); free hours = capacity left −
 *   remaining hours, and that minus the ticket's hours after
 * - sprint fit after: `sprintFit` over the member's open issues plus the ticket
 * - order of the free members: most free hours after the ticket, then lower forecast, then name
 * - labels: the first free member at `healthy` or less after whose sprint fit stays 100% is `best`; other free members
 *   at 100% or less `available`; free members above that `exceed`; the rest `notFree`
 *
 * A ticket with no estimate needs `hours` from RM before any projection is shown. In a planned sprint the planned
 * layout's rows are used (`Workload.planned`). A closed period has no capacity fit.
 *
 * @param {object} team `teamFor` response of the live or planned sprint (simulated assignments already applied)
 * @param {string} itemKey an unassigned ticket of the period
 * @param {number|null} hours the hours to try; null takes the ticket's remaining hours when it has an estimate
 * @param {string|null} podId the owning POD the candidates come from (echoed back)
 * @param {{ includeAll?: boolean, memberIds?: string[], rules?: object }} options
 */
export function capacityFit(team, itemKey, hours, podId, { includeAll = false, memberIds = [], rules = RULES } = {}) {
  const layout = team?.internal?.layout;

  if (layout !== 'live' && layout !== 'planned') {
    return { podId, layout, available: false, ticket: null, free: [], notFree: [], best: null, noFit: false };
  }

  const focus = rules.focus ?? 6;
  const under = rules.under ?? 60;
  const healthy = rules.healthy ?? 85;
  const items = new Map(team.internal.period.items.map((it) => [it.key, it]));
  const loose = team.internal.looseIssues.find((issue) => issue.key === itemKey);
  const item = items.get(itemKey);

  if (!loose || !item) {
    return { podId, layout, available: true, ticket: null, free: [], notFree: [], best: null, noFit: false };
  }

  const estimated = item.estimated !== false;
  const ticket = {
    key: item.key,
    summary: item.title,
    owningPod: item.owningPod ?? null,
    priority: item.priority ?? null,
    dueDate: item.dueDate ?? null,
    type: item.type,
    remainingHours: remainingHours(loose, 0),
    estimated,
    note: estimated ? null : 'No estimate: the forecast would count this ticket as 0 h. Enter the hours to try.',
  };
  const tried = hours == null || hours === '' ? (estimated ? ticket.remainingHours : null) : Number(hours);
  const requiresHours = !(Number.isFinite(tried) && tried > 0);
  const ids = includeAll ? null : new Set(memberIds);
  const heat = new Map((team.heatmap?.rows ?? []).map((r) => [r.id, r]));

  const candidates = team.internal.loadRows
    .filter((row) => !ids || ids.has(row.id))
    .map((row) => {
      const reasons = [];

      if (row.onboarding) {
        reasons.push('onboarding');
      }

      if (number(row, 'cap') <= 0) {
        reasons.push('noCapacity');
      }

      if (number(row, 'overdue') > 0) {
        reasons.push('overdue');
      }

      if (number(row, 'util') >= under) {
        reasons.push('busy');
      }

      const capacityHoursLeft = round2(number(row, 'cap') * focus);
      const rem = round2(number(row, 'rem'));
      const open = (team.internal.liveIssues[row.id] ?? []).filter((issue) => issue.status !== 'Done');
      const unestimatedCount = open.filter((issue) => items.get(issue.key)?.estimated === false && !issue.simulated).length;
      const now = { util: row.util, band: row.band, freeHours: freeHours(row, rules), remainingHours: rem };
      let after = null;
      let fit = null;

      if (!requiresHours) {
        const util = number(row, 'cap') > 0 ? Math.round(((number(row, 'work') + tried / focus) / number(row, 'cap')) * 100) : NO_CAPACITY;

        after = { util, band: band(util, rules), freeHours: round2(now.freeHours - tried), remainingHours: round2(rem + tried) };
        fit = sprintFit(
          {
            cap: number(row, 'cap'),
            rem: rem + tried,
            openIssues: [...open.map((issue) => ({ key: issue.key, rem: issue.remainingHours, due: issue.dueOn ?? null })), { key: ticket.key, rem: tried, due: ticket.dueDate }],
          },
          focus,
        );
      }

      const heatRow = heat.get(row.id) ?? null;

      return {
        id: row.id,
        name: row.name,
        free: reasons.length === 0,
        reasons: reasons.map((code) => ({ code, label: NOT_FREE_REASONS[code] })),
        now,
        after,
        fit,
        capacityHoursLeft,
        cells: heatRow?.cells ?? [],
        forecast: heatRow?.forecast ?? null,
        excluded: heatRow?.forecast?.excluded ?? [],
        openIssues: open.map((issue) => ({
          key: issue.key,
          summary: issue.summary,
          status: issue.status,
          remainingHours: issue.remainingHours,
          dueDate: issue.dueOn ?? null,
          owningPod: items.get(issue.key)?.owningPod ?? null,
          estimated: items.get(issue.key)?.estimated !== false || issue.simulated === true,
          simulated: issue.simulated === true,
        })),
        unestimatedNote: unestimatedNote(unestimatedCount),
        line: after
          ? `${hoursText(capacityHoursLeft)} h capacity left · ${hoursText(rem)} h remaining · +${hoursText(tried)} h → ${hoursText(after.remainingHours)} h, ${after.util}% · ${hoursText(after.freeHours)} h free`
          : `${hoursText(capacityHoursLeft)} h capacity left · ${hoursText(rem)} h remaining · ${hoursText(now.freeHours)} h free`,
        label: reasons.length ? 'notFree' : null,
      };
    });

  const freeHoursAfter = (c) => (c.after ? c.after.freeHours : c.now.freeHours);
  const free = candidates
    .filter((c) => c.free)
    .sort((a, b) => freeHoursAfter(b) - freeHoursAfter(a) || number(a.now, 'util') - number(b.now, 'util') || String(a.name).localeCompare(String(b.name)));
  const notFree = candidates.filter((c) => !c.free).sort((a, b) => String(a.name).localeCompare(String(b.name)));
  let best = null;

  if (!requiresHours) {
    for (const c of free) {
      if (!best && c.after.util <= healthy && c.fit.pct === 100) {
        c.label = 'best';
        best = c.id;
      } else {
        c.label = c.after.util <= 100 ? 'available' : 'exceed';
      }
    }
  }

  return {
    podId,
    layout,
    available: true,
    ticket,
    hours: requiresHours ? null : tried,
    requiresHours,
    includeAll,
    free,
    notFree,
    best,
    noFit: !requiresHours && free.every((c) => c.after.util > 100),
    options: NO_FIT_OPTIONS,
  };
}

// ---------------------------------------------------------------------------------------------------------------
// The endpoint

/**
 * The `GET /utilization/team` response for a period key, over the whole mock roster (decisions 2 and 3), with the
 * simulated assignments applied to the live (or planned) issues.
 *
 * @param {string} periodKey `s:S43`, `m:2026-09`, `r:8.2`
 * @param {Array<{itemKey: string, employeeId: string, hours: number}>} assignments simulated assignments, in order
 * @param {{ activeSprint?: string, planned?: boolean, sprintCount?: number, sprints?: Array<{key: string, short?: string}>,
 *   employees?: Array, rules?: object, periodShort?: string }} options `activeSprint` and `planned` as GET /periods
 *   marks them; `sprints` the release's sprints; `periodShort` the label the bottleneck card shows
 */
export function teamFor(periodKey, assignments = [], options = {}) {
  const roster = options.employees ?? seedEmployees();
  const rules = options.rules ?? RULES;
  const isSprint = String(periodKey).startsWith('s:');
  const live = isSprint && periodKey === options.activeSprint;
  const planned = isSprint && !live && options.planned === true;

  let team;

  if (live) {
    team = liveTeam(periodOf(periodKey, roster, { active: true }), roster, assignments, rules);
  } else if (planned) {
    team = plannedTeam(periodOf(periodKey, roster, { planned: true }), roster, assignments, rules);
  } else {
    team = closedTeam(periodOf(periodKey, roster, { sprintCount: options.sprintCount }), roster, rules, { ...options, assignments });
  }

  const names = new Map(roster.map((e) => [e.id, e.name]));
  team.bottlenecks = bottleneckCard(team.internal.period.items, team.internal.today, names, options.periodShort ?? '', rules);

  return team;
}
