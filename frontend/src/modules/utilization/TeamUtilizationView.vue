<script setup>
// Team utilization (reference 6.3 "Screen detail — Team utilization", spec work/team-utilization), for
// team.view and all.view (others get the no-access card from the route). The live sprint shows the
// rebalance suggestion, four KPIs, the daily heatmap and the people table; a closed sprint, month or
// release shows the history KPIs, the people of the period, team utilization by sprint and the release
// card. Every number and band comes from GET /utilization/team; a row opens that person's Overview.
// The live sprint also lists the live Jira issues that count for no person (task 25.3). A sprint that has not
// started (planned, change jira-future-sprints) uses the closed layout with each person's planned load (open work ÷
// capacity in the sprint's window) in place of logged utilization, and lists its issues that count for no person.
// Both layouts show the
// Phase bottlenecks card (change phase-dwell-time-tracker task 3.2), whose stalled rows open the Issue drawer.
// The live Stale issues KPI opens a drawer listing the issues it counts (each row opens the Issue drawer); the
// KPIs that name people show the first three and filter the People table to all of them on a click.
// Each heatmap cell explains its %: hovering shows the calculation and the top issues, clicking opens the breakdown
// drawer (the full formula and every issue; an issue opens the Issue drawer). A past day reads the hours of the issues
// in progress and the worklogs of that day; a day from today on, and Work in the live People table, the forecast:
// remaining hours of the open issues ÷ the capacity hours left. A person's name still opens their Overview.
// An issue behind a past day whose End date was pushed shows the End date pushed pill (pushes ignored as a typo or bulk
// update left out), with Mark legit and Flag for a manager of the person; the day's header splits out the hours on
// pushed issues, which still count toward the day.
// The header's People / PODs switch (change pod-utilization-prototype, design decisions 1 and 2) shows the POD
// prototype on mock data instead of the People body, which stays as it is below its v-if. The choice lives in the
// query (?view=pods) and in the session view state, so a reload and a return to the screen keep it.
import { computed, defineAsyncComponent, nextTick, ref, watch } from 'vue';
import { useRoute, useRouter } from 'vue-router';
import { api } from '@/api/client.js';
import { Badge, StatTile, TeamHeatmap, UtilizationMeter } from '@/kit/index.js';
import { statusTone } from '@/kit/tones.js';
import { setPerson } from '@/shell/person.js';
import { can } from '@/shell/session.js';
import { useSharedPeriod } from '@/shell/period.js';
import { readView, writeView } from '@/shell/viewState.js';
import { formatDate } from '@/ui/format.js';
import { kindOf, PlAlert, PlCard, PlDrawer, PlKpiRow, PlLoading, PlPageHeader, PlPeriodControl, PlTable, PlTabs, releaseSprints, releaseState, releaseTitle, showToast } from '@/ui/index.js';
import ActiveSprintDialog from '../work/ActiveSprintDialog.vue';
import IssueDrawer from '../work/IssueDrawer.vue';
import PushPill from '../work/PushPill.vue';
import { patchPushes, pushedSplit, pushText } from '../work/push.js';
import { band, delivered, deliveryUnit, hours, initials, num, pct, statusLabel, statusTitle, toolUrl, val } from '../work/presentation.js';
import PhaseBottlenecksCard from './PhaseBottlenecksCard.vue';

const LIVE_COLUMNS = [
  { key: 'person', label: 'Person' },
  { key: 'open', label: 'Open', num: true },
  { key: 'stale', label: 'Stale' },
  { key: 'overdue', label: 'Overdue' },
  { key: 'work', label: 'Work', num: true },
  { key: 'capacity', label: 'Capacity', num: true },
  { key: 'utilization', label: 'Utilization' },
  { key: 'dailyUpdates', label: 'Daily updates', num: true },
  { key: 'discipline', label: 'Discipline', num: true },
  { key: 'index', label: 'Index', num: true },
];

// a sprint that has not started: its planned load, nothing logged yet
const PLANNED_COLUMNS = [
  { key: 'person', label: 'Person' },
  { key: 'open', label: 'Open', num: true },
  { key: 'sp', label: 'Committed', num: true },
  { key: 'work', label: 'Planned work', num: true },
  { key: 'capacity', label: 'Capacity', num: true },
  { key: 'utilization', label: 'Planned load' },
];

const CLOSED_COLUMNS = [
  { key: 'person', label: 'Person' },
  { key: 'issues', label: 'Issues done', num: true },
  { key: 'sp', label: 'Done / committed', num: true },
  { key: 'commitment', label: 'Commitment', num: true },
  { key: 'carried', label: 'Carried over', num: true },
  { key: 'logged', label: 'Hours logged', num: true },
  { key: 'utilization', label: 'Period utilization' },
];

// The band names only: their limits are rules (Rules & thresholds), so the screen does not print them.
const LEGEND = [
  { band: 'info', label: 'Under' },
  { band: 'ok', label: 'Healthy' },
  { band: 'accent', label: 'At capacity' },
  { band: 'warn', label: 'Over' },
  { band: 'danger', label: 'Critical' },
  { label: 'Leave, visit, training or not joined yet' },
];

// closed periods have no Training cells: onboarding is a state of today, not of a past day
const HISTORY_LEGEND = [...LEGEND.slice(0, 5), { label: 'Leave, visit or not joined yet' }];

const router = useRouter();
const { key: periodKey, periods, kinds } = useSharedPeriod(['sprint', 'month', 'release']);

// People / PODs switch: the PODs prototype is its own chunk, so the People bundle does not grow
const PodsView = defineAsyncComponent(() => import('./pods/PodsView.vue'));
const VIEW_KEY = 'utilization.view';
const VIEW_TABS = [
  { key: 'people', label: 'People' },
  { key: 'pods', label: 'PODs' },
];
const route = useRoute();

const view = computed({
  get: () => (route.query.view === 'pods' ? 'pods' : 'people'),
  // a push, so browser Back returns to the other view; People drops the PODs sub-navigation
  set: (value) => router.push({ query: value === 'pods' ? { view: 'pods' } : {} }),
});

// returning to the screen without ?view reopens the view chosen earlier in the session
if (!route.query.view && readView(VIEW_KEY) === 'pods') {
  router.replace({ query: { ...route.query, view: 'pods' } });
}

watch(view, (value) => writeView(VIEW_KEY, value === 'pods' ? 'pods' : null), { immediate: true });

const podsTitle = computed(() => {
  const list = periods.value?.[`${kindOf(periodKey.value)}s`] ?? [];

  return `PODs · ${list.find((p) => p.key === periodKey.value)?.label ?? ''}`;
});

const data = ref(null);
const error = ref('');

let request = 0;

watch(periodKey, load, { immediate: true });

async function load() {
  if (!periodKey.value) {
    return;
  }

  const mine = ++request;

  error.value = '';

  try {
    const body = await api.get('/utilization/team', { query: { period: periodKey.value } });

    if (mine === request) {
      data.value = body;
    }
  } catch (e) {
    if (mine === request) {
      error.value = e.message || 'Team utilization could not be loaded.';
    }
  }
}

const live = computed(() => !!data.value?.live);
// a sprint that has not started: the closed layout, with planned load in place of logged utilization
const planned = computed(() => !live.value && !!data.value?.planned);
const kpis = computed(() => data.value?.kpis ?? {});
const teamBand = computed(() => band(kpis.value.band));
const suggestion = computed(() => val(data.value?.suggestion));

// a live Jira issue opens in Jira to be reassigned there (task 25.2); Pulse never writes to Jira
const suggestionUrl = computed(() => toolUrl(suggestion.value?.issue));

// live Jira issues of the sprint that count for no person (task 25.3; also for a planned sprint): in the team's
// open count, listed by key only for all.view (the server leaves the list empty for a Manager)
const unassigned = computed(() => {
  const u = val(data.value?.unassigned);

  return u && (u.open > 0 || (u.items ?? []).length) ? u : null;
});

const unassignedRows = computed(() =>
  (unassigned.value?.items ?? []).map((i) => ({
    key: i.key,
    summary: i.summary,
    status: i.status,
    statusLabel: statusLabel(i),
    statusTitle: statusTitle(i),
    sp: num(i.storyPoints),
    remaining: hours(i.remainingHours),
    url: toolUrl(i),
  })),
);

const UNASSIGNED_COLUMNS = [
  { key: 'key', label: 'Key' },
  { key: 'summary', label: 'Summary' },
  { key: 'status', label: 'Status' },
  { key: 'sp', label: 'SP', num: true },
  { key: 'remaining', label: 'Remaining', num: true },
];

const release = computed(() => val(data.value?.release));

const phaseBottlenecks = computed(() => val(data.value?.phaseBottlenecks));

const drawerKey = ref(null);

// teams that never start sprints in Jira set the running sprint here (change jira-future-sprints)
const canSetSprint = can('team.view', 'integrations.manage');
const sprintDialog = ref(false);

// the new active sprint: open it, or reload when it is already the period shown
function sprintChanged() {
  const active = periods.value?.activeSprint;

  if (active && active !== periodKey.value) {
    periodKey.value = active;
  } else {
    load();
  }
}

const title = computed(() => `${data.value?.team?.name ? `${data.value.team.name} team` : 'Team'} · ${data.value?.period?.short ?? ''}`);

const caption = computed(() => {
  if (!data.value) {
    return '';
  }

  const count = data.value.team?.people ?? 0;
  const onboarding = live.value && kpis.value.onboarding ? ` (${kpis.value.onboarding} onboarding)` : '';

  return `${data.value.period.label} · ${count} ${count === 1 ? 'person' : 'people'}${onboarding}`;
});

// the foot of a KPI that names people: the first three, then how many more the People table shows on a click
const NAMED = 3;

function names(list) {
  const people = val(list) ?? [];

  if (!people.length) {
    return 'Nobody';
  }

  const shown = people.slice(0, NAMED).map((p) => `${p.name.split(' ')[0]} ${p.utilization}%`).join(', ');

  return people.length > NAMED ? `${shown} +${people.length - NAMED} more` : shown;
}

// The People table filtered to one KPI's people: overloaded / underUtilized (live), over / under (closed period)
const FILTER_LABELS = { overloaded: 'overloaded', underUtilized: 'under-utilized', over: 'over 100%', under: 'under-used' };

const peopleFilter = ref(null);
const peopleCard = ref(null);

const filterIds = computed(() => {
  const list = peopleFilter.value ? val(kpis.value[peopleFilter.value]) ?? [] : null;

  return list ? new Set(list.map((p) => p.id)) : null;
});

function tileAction(key) {
  return (val(kpis.value[key]) ?? []).length ? 'Show in People' : '';
}

async function filterPeople(key) {
  peopleFilter.value = peopleFilter.value === key ? null : key;

  if (peopleFilter.value) {
    await nextTick();
    peopleCard.value?.$el?.scrollIntoView?.({ behavior: 'smooth', block: 'start' });
  }
}

function shownPeople(rows) {
  return filterIds.value ? rows.filter((r) => filterIds.value.has(r.id)) : rows;
}

// the open issues the Stale issues KPI counts (Stale, Overdue or Not started), idle longest first
const STALE_COLUMNS = [
  { key: 'key', label: 'Key' },
  { key: 'summary', label: 'Summary' },
  { key: 'assignee', label: 'Assignee' },
  { key: 'status', label: 'Status' },
  { key: 'idle', label: 'Idle', num: true },
  { key: 'actions', label: 'Actions' },
];

const staleOpen = ref(false);
// reopen the list when the Issue drawer opened from it closes
const staleReturn = ref(false);
const nudging = ref(null);

const staleRows = computed(() =>
  (val(data.value?.staleIssues)?.items ?? []).map((i) => ({
    key: i.key,
    summary: val(i.summary) ?? '',
    assignee: val(i.assignee) ?? '—',
    initials: initials(val(i.assignee) ?? ''),
    status: i.status,
    // the tool's own status (In QA), as on the Issue drawer; the tone follows the status Pulse counts it as
    statusLabel: statusLabel(i),
    statusTitle: statusTitle(i),
    flags: i.flags ?? [],
    idle: `${num(i.idleDays, 0)} d`,
    url: toolUrl(i),
  })),
);

const FLAG_TONES = { Stale: 'accent', Overdue: 'danger', 'Not started': 'accent' };

function openStaleIssue(key) {
  staleOpen.value = false;
  staleReturn.value = true;
  drawerKey.value = key;
}

function issueClosed() {
  drawerKey.value = null;

  if (breakdownReturn.value) {
    breakdown.value = breakdownReturn.value;
    breakdownReturn.value = null;
  }

  if (staleReturn.value) {
    staleReturn.value = false;
    staleOpen.value = true;
  }
}

async function nudge(key) {
  nudging.value = key;

  try {
    const sent = await api.post(`/work/issues/${encodeURIComponent(key)}/nudge`, {}, { quiet: true });

    showToast(`${sent.channel === 'teams' ? 'Teams' : 'Slack'} DM sent to ${sent.recipient} about ${sent.key}`);
  } catch (e) {
    showToast(e.message || 'The nudge could not be sent.');
  } finally {
    nudging.value = null;
  }
}

// a filter and an open list belong to the period they were chosen in
watch(periodKey, () => {
  peopleFilter.value = null;
  staleOpen.value = false;
  breakdown.value = null;
});

// the issues a tooltip lists before "+n more"
const TIP_ISSUES = 3;

const EXCLUDED_REASONS = { leave: 'leave', visit: 'visit', holiday: 'holiday' };

function more(list) {
  return list.length > TIP_ISSUES ? [`+${list.length - TIP_ISSUES} more`] : [];
}

// "4 h ÷ 8 h + 3 h ÷ 6 h": each source over its own hours, as the server adds them (TeamViews.dayUtilization)
function dayParts(b) {
  const inProgress = `${num(b.inProgressHours)} h / ${num(b.dayHours, 0)} h`;
  const worklog = `${num(b.worklogHours)} h logged / ${num(b.focus, 0)} h focus`;

  if (b.worklogHours > 0 && b.inProgressHours > 0) {
    return `${inProgress} + ${worklog}`;
  }

  return b.worklogHours > 0 ? worklog : inProgress;
}

function excludedNote(f) {
  const days = f?.excluded ?? [];

  if (!days.length) {
    return '';
  }

  return `Leaves out ${days.length} ${days.length === 1 ? 'day' : 'days'}: ${days
    .map((d) => `${EXCLUDED_REASONS[d.reason] ?? d.reason} ${formatDate(d.date)}`)
    .join(', ')}`;
}

function dayTip(cell) {
  const b = cell.breakdown;
  const issues = b.issues ?? [];
  const lines = [`${formatDate(cell.date)} · ${num(cell.value, 0)}% (${dayParts(b)})${b.capped ? ` · ${num(b.uncappedPct, 0)}% capped` : ''}`];

  const split = pushedSplit(b.inProgressHours + b.worklogHours, b.pushedHours);

  if (split) {
    lines.push(split);
  }

  issues
    .slice(0, TIP_ISSUES)
    .forEach((i) => lines.push(`${i.key ?? '—'} — ${num(i.hoursCounted)} h · ${statusLabel(i)}${i.push ? ` · ${pushText(i.push)}` : ''}`));

  if (!issues.length) {
    lines.push('No issue hours on this day');
  }

  return [...lines, ...more(issues)];
}

function forecastTip(cell, f) {
  const issues = f.issues ?? [];
  const lines = [
    `Forecast · ${num(cell.value, 0)}% (${num(f.remainingHours)} h remaining ÷ ${num(f.capacityHoursLeft)} h capacity left)`,
  ];

  issues.slice(0, TIP_ISSUES).forEach((i) => lines.push(`${i.key} — ${num(i.remainingHours)} h`));

  if (!issues.length) {
    lines.push('No open issues');
  }

  const note = excludedNote(f);

  return [...lines, ...more(issues), ...(note ? [note] : [])];
}

function cellTip(cell, row) {
  if (cell.label) {
    return null;
  }

  if (cell.kind === 'logged' && cell.breakdown) {
    return dayTip(cell);
  }

  return cell.kind === 'planned' && row.forecast ? forecastTip(cell, row.forecast) : null;
}

const heatmap = computed(() => {
  const h = data.value?.heatmap;

  if (!h) {
    return { days: [], rows: [] };
  }

  return {
    days: (h.days ?? []).map((d) => `${formatDate(d).split(' ')[0]}${d === h.today ? ' ●' : ''}`),
    rows: (h.rows ?? []).map((r) => ({
      id: r.id,
      name: r.name,
      initials: initials(r.name),
      cells: (r.cells ?? []).map((c) =>
        c.label ? { label: c.label } : { value: num(c.value, 0), band: band(c.band).tone, tip: cellTip(c, r) },
      ),
      // a period row: the mean of its working-day cells (the server's avg); the live sprint shows no Avg column
      avg: r.onboarding ? '—' : 'avg' in r ? (r.avg == null ? '—' : pct(r.avg)) : pct(r.now),
    })),
  };
});

// ------------------------------------------------------------ breakdown drawer

// { name, kind: 'day' | 'forecast', date, value, day | forecast } of the cell (or Work cell) clicked
const breakdown = ref(null);
// reopen the breakdown when the Issue drawer opened from it closes
const breakdownReturn = ref(null);

function openCell({ id, index }) {
  const row = (data.value?.heatmap?.rows ?? []).find((r) => r.id === id);
  const cell = row?.cells?.[index];

  if (!cell) {
    return;
  }

  if (cell.kind === 'logged' && cell.breakdown) {
    breakdown.value = { name: row.name, kind: 'day', date: cell.date, value: cell.value, day: cell.breakdown };
  } else if (cell.kind === 'planned' && row.forecast) {
    breakdown.value = { name: row.name, kind: 'forecast', value: cell.value, forecast: row.forecast };
  }
}

function openWork(id) {
  const person = (data.value?.people ?? []).find((p) => p.id === id);

  if (person?.forecast) {
    breakdown.value = { name: person.name, kind: 'forecast', value: person.forecast.util, forecast: person.forecast };
  }
}

const breakdownTitle = computed(() => {
  const b = breakdown.value;

  if (!b) {
    return '';
  }

  if (b.kind === 'period') {
    return `${data.value?.period?.short ?? 'Period'} · ${num(b.value, 0)}%`;
  }

  return b.kind === 'day' ? `${formatDate(b.date)} · ${num(b.value, 0)}%` : `Forecast · ${num(b.value, 0)}%`;
});

const breakdownFormula = computed(() => {
  const b = breakdown.value;

  if (!b) {
    return [];
  }

  if (b.kind === 'period') {
    return periodLines(b.period);
  }

  if (b.kind === 'forecast') {
    const f = b.forecast;

    return [
      `Capacity left: ${num(f.capacityDays, 0)} working ${f.capacityDays === 1 ? 'day' : 'days'} × ${num(f.focus, 0)} h focus = ${num(f.capacityHoursLeft)} h`,
      `Forecast: ${num(f.remainingHours)} h remaining ÷ ${num(f.capacityHoursLeft)} h capacity left = ${num(f.util, 0)}%`,
    ];
  }

  const d = b.day;
  const inProgress = d.dayHours ? (d.inProgressHours / d.dayHours) * 100 : 0;
  const worklog = d.focus ? (d.worklogHours / d.focus) * 100 : 0;

  return [
    `In progress: ${num(d.inProgressHours)} h ÷ ${num(d.dayHours, 0)} h working day = ${num(inProgress, 0)}%`,
    `Worklogs: ${num(d.worklogHours)} h ÷ ${num(d.focus, 0)} h focus = ${num(worklog, 0)}%`,
    // the real sum first, so the listed issues add up to the lines above; the cell shows the capped value
    `Day: ${num(inProgress, 0)}% + ${num(worklog, 0)}% = ${num(d.uncappedPct ?? b.value, 0)}%${d.capped ? ` → capped at ${num(b.value, 0)}%` : ''}`,
  ];
});

const DAY_ISSUE_COLUMNS = [
  { key: 'key', label: 'Key' },
  { key: 'summary', label: 'Summary' },
  { key: 'status', label: 'Status' },
  { key: 'source', label: 'Source' },
  { key: 'hours', label: 'Hours counted', num: true },
];

const FORECAST_ISSUE_COLUMNS = [
  { key: 'key', label: 'Key' },
  { key: 'summary', label: 'Summary' },
  { key: 'status', label: 'Status' },
  { key: 'due', label: 'Due' },
  { key: 'hours', label: 'Remaining', num: true },
];

const SOURCE_LABELS = { in_progress: 'In Progress / In Review', worklog: 'Worklog' };

const PERIOD_ISSUE_COLUMNS = [
  { key: 'key', label: 'Key' },
  { key: 'summary', label: 'Summary' },
  { key: 'status', label: 'Status' },
  { key: 'source', label: 'Source' },
  { key: 'days', label: 'Days', num: true },
  { key: 'hours', label: 'Hours', num: true },
];

const BREAKDOWN_KINDS = {
  day: { eyebrow: 'daily utilization', columns: DAY_ISSUE_COLUMNS, label: 'Issues behind the day', empty: 'No issue hours on this day.' },
  forecast: { eyebrow: 'live forecast', columns: FORECAST_ISSUE_COLUMNS, label: 'Open issues behind the forecast', empty: 'No open issues.' },
  period: { eyebrow: 'period utilization', columns: PERIOD_ISSUE_COLUMNS, label: 'Issues behind the hours logged', empty: 'No issue hours in this period.' },
};

/** Where a period issue's hours come from: its Dev window, its worklogs or both. */
function periodSource(i) {
  return [i.inProgressHours > 0 ? SOURCE_LABELS.in_progress : null, i.worklogHours > 0 ? SOURCE_LABELS.worklog : null]
    .filter(Boolean)
    .join(' + ');
}

const breakdownRows = computed(() => {
  const b = breakdown.value;

  if (!b) {
    return [];
  }

  if (b.kind === 'period') {
    return (b.period.issues ?? []).map((i, n) => ({
      id: `${val(i.key) ?? 'none'}-${n}`,
      key: val(i.key),
      // a worklog logged on no issue (seed data) has no key, summary or status
      summary: val(i.key) ? val(i.summary) ?? '' : 'Worklogs on no issue',
      status: val(i.status),
      statusLabel: statusLabel(i),
      statusTitle: statusTitle(i),
      source: periodSource(i),
      days: num(i.days?.length ?? 0, 0),
      hours: hours(i.hours),
    }));
  }

  const list = b.kind === 'day' ? b.day.issues ?? [] : b.forecast.issues ?? [];

  return list.map((i, n) => ({
    id: `${val(i.key) ?? 'none'}-${i.source ?? ''}-${n}`,
    key: val(i.key),
    summary: val(i.key) ? val(i.summary) ?? '' : 'Worklogs on no issue',
    status: val(i.status),
    statusLabel: statusLabel(i),
    statusTitle: statusTitle(i),
    source: `${SOURCE_LABELS[i.source] ?? ''}${i.subTask ? ' · sub-task, not added' : ''}`,
    due: i.dueDate ? formatDate(i.dueDate) : '—',
    hours: hours(b.kind === 'day' ? i.hoursCounted : i.remainingHours),
    issueId: i.issueId ?? null,
    push: b.kind === 'day' ? i.push ?? null : null,
  }));
});

// the day's hours split: all of them count, this names the part on End date pushed issues
const breakdownSplit = computed(() => {
  const b = breakdown.value;

  return b?.kind === 'day' ? pushedSplit(b.day.inProgressHours + b.day.worklogHours, b.day.pushedHours) : null;
});

/** A review from the breakdown: the issue's pill on every day of every row reads the new state. */
function pushReviewed(issueId, push) {
  const lists = (data.value?.heatmap?.rows ?? []).flatMap((r) => (r.cells ?? []).map((c) => c.breakdown?.issues));

  patchPushes(lists, issueId, push);
}

function openBreakdownIssue(key) {
  if (!key) {
    return;
  }

  breakdownReturn.value = breakdown.value;
  breakdown.value = null;
  drawerKey.value = key;
}

const liveRows = computed(() =>
  (data.value?.people ?? []).map((p) => ({
    id: p.id,
    person: p.name,
    initials: initials(p.name),
    open: num(p.open, 0),
    stale: val(p.stale) ?? 0,
    // To Do and In Progress issues past their due date or End Time (Dev): never suggested as free for more work
    overdue: val(p.overdue) ?? 0,
    work: `${num(p.work)} d`,
    hasForecast: !!p.forecast,
    capacity: `${num(p.capacity, 0)} d`,
    utilization: val(p.utilization) ?? 0,
    band: band(p.band),
    onboarding: !!p.onboarding,
    dailyUpdates: pct(p.dailyUpdates),
    discipline: num(p.discipline, 1),
    index: num(p.index, 2),
  })),
);

// Counted in issues, Done / committed would repeat Issues done: On-time says something else (as on the
// Employee overview: Dev done by End Time (Dev), of the done issues that had one)
const closedColumns = computed(() =>
  planned.value
    ? PLANNED_COLUMNS
    : deliveryUnit(kpis.value) === 'SP'
    ? CLOSED_COLUMNS
    : CLOSED_COLUMNS.map((c) => (c.key === 'sp' ? { key: 'onTime', label: 'On-time', num: true } : c)),
);

function onTimeCell(p) {
  const withDeadline = val(p.withDeadline) ?? 0;

  if (!withDeadline) {
    return '—';
  }

  const onTime = val(p.onTime) ?? 0;

  return `${num(onTime, 0)} / ${num(withDeadline, 0)} · ${Math.round((onTime / withDeadline) * 100)}%`;
}

const closedRows = computed(() =>
  (data.value?.people ?? []).map((p) => ({
    id: p.id,
    person: p.name,
    initials: initials(p.name),
    issues: `${num(p.issuesDone, 0)} / ${num(p.issues, 0)}`,
    sp: planned.value ? delivered(p.committed, p) : `${num(p.storyPointsDone, deliveryUnit(p) === 'SP' ? 1 : 0)} / ${delivered(p.committed, p)}`,
    onTime: onTimeCell(p),
    open: num(p.open, 0),
    work: `${num(p.work)} d`,
    capacity: `${num(p.capacity, 0)} d`,
    commitment: pct(p.commitment),
    carried: num(p.carriedOver, 0),
    logged: hours(p.logged),
    utilization: val(p.utilization) ?? 0,
    band: band(p.band),
    breakdown: p.breakdown ?? null,
    utilizationTip: p.breakdown ? periodTip(p.breakdown) : null,
  })),
);

// ------------------------------------------------------------ period utilization breakdown

/** The Period utilization formula lines: the figures shown, then today's data when it differs (a frozen sprint). */
function periodLines(b) {
  const lines = [
    `Hours logged: ${num(b.loggedHours)} h`,
    `Capacity: ${num(b.workDays, 0)} working ${b.workDays === 1 ? 'day' : 'days'} × ${num(b.dayHours, 0)} h = ${num(b.capacityHours)} h`,
    `Utilization: ${num(b.loggedHours)} h ÷ ${num(b.capacityHours)} h = ${num(b.utilization, 0)}%`,
  ];

  if (b.changed && b.current) {
    const c = b.current;

    lines.push(`Today's data: ${num(c.loggedHours)} h ÷ (${num(c.workDays, 0)} × ${num(b.dayHours, 0)} h = ${num(c.capacityHours)} h) = ${num(c.utilization, 0)}%`);
  }

  return lines;
}

function periodTip(b) {
  const lines = periodLines(b);

  if (b.changed && b.current) {
    lines.push('Frozen when the sprint closed: an Admin can recalculate closed periods in Rules & thresholds.');
  }

  const top = (b.issues ?? []).slice(0, 5).map((i) => `${i.key} · ${hours(i.hours)}`);

  if (top.length) {
    lines.push(`Issues: ${top.join(', ')}${b.issues.length > top.length ? `, +${b.issues.length - top.length} more` : ''}`);
  }

  return [...lines, 'Click for the breakdown'].join('\n');
}

function openPeriod(id) {
  const person = (data.value?.people ?? []).find((p) => p.id === id);

  if (person?.breakdown) {
    breakdown.value = { name: person.name, kind: 'period', value: person.utilization, period: person.breakdown };
  }
}

const sprints = computed(() =>
  (data.value?.sprints ?? []).map((s) => ({
    period: s.period,
    label: `${s.short}${s.live ? ' · forecast' : ''}`,
    value: val(s.utilization) ?? 0,
    tone: band(s.band).tone || 'ok',
  })),
);

function meterWidth(value) {
  return `${(Math.min(Math.max(value, 0), 140) / 140) * 100}%`;
}

function openPerson(id) {
  setPerson(id);
  router.push('/overview');
}

function reassign() {
  showToast(`Reassign ${suggestion.value.issue.key} in Jira: Pulse only suggests the move and changes nothing.`);
}
</script>

<template>
  <div class="pl-page">
    <PlPageHeader
      :eyebrow="view === 'pods' ? 'Manager view · Demo data' : 'Manager view'"
      :title="view === 'pods' ? podsTitle : title"
      :caption="view === 'pods' ? 'Cross-functional PODs: capacity, delivery and shared people' : caption"
    >
      <template #actions>
        <PlTabs v-model="view" :tabs="VIEW_TABS" label="Utilization view" />
        <button v-if="canSetSprint && view === 'people'" type="button" class="pl-btn pl-btn-sm" @click="sprintDialog = true">Set active sprint</button>
        <PlPeriodControl v-model="periodKey" :kinds="kinds" :periods="periods" />
      </template>
    </PlPageHeader>

    <PodsView v-if="view === 'pods'" :period-key="periodKey" :periods="periods" />

    <template v-else>
    <PlAlert v-if="error" badge="Error" tone="danger">
      {{ error }}
      <template #action>
        <button type="button" class="pl-btn pl-btn-sm" @click="load">Retry</button>
      </template>
    </PlAlert>

    <PlLoading v-if="!data && !error" />

    <template v-if="data">
      <!-- live sprint -->
      <template v-if="live">
        <PlAlert v-if="suggestion" badge="Suggestion" tone="accent">
          {{ suggestion.text }}
          <template #action>
            <a
              v-if="suggestionUrl"
              class="pl-btn pl-btn-sm"
              :href="suggestionUrl"
              target="_blank"
              rel="noopener noreferrer"
            >
              Reassign in Jira<span class="pl-sr-only"> (opens {{ suggestion.issue.key }} in a new tab)</span>
            </a>
            <button v-else type="button" class="pl-btn pl-btn-sm" @click="reassign">Reassign in Jira</button>
          </template>
        </PlAlert>

        <PlKpiRow :columns="4" label="Team this sprint">
          <StatTile
            eyebrow="Team utilization"
            :value="num(kpis.utilization, 0)"
            unit="%"
            foot="All work vs all capacity"
            :badge="teamBand.label"
            :badge-tone="teamBand.tone"
          />
          <StatTile
            eyebrow="Overloaded"
            :value="num((kpis.overloaded ?? []).length, 0)"
            :unit="`/ ${num(kpis.people, 0)}`"
            :foot="names(kpis.overloaded)"
            :action="tileAction('overloaded')"
            pressable
            :active="peopleFilter === 'overloaded'"
            @select="filterPeople('overloaded')"
          />
          <StatTile
            eyebrow="Under-utilized"
            :value="num((kpis.underUtilized ?? []).length, 0)"
            :unit="`/ ${num(kpis.countable, 0)}`"
            :foot="names(kpis.underUtilized)"
            :action="tileAction('underUtilized')"
            pressable
            :active="peopleFilter === 'underUtilized'"
            @select="filterPeople('underUtilized')"
          />
          <StatTile
            eyebrow="Stale issues"
            :value="num(kpis.stale, 0)"
            :unit="`/ ${num(kpis.open, 0)} open`"
            :foot="val(kpis.staleShare) !== null ? `${pct(kpis.staleShare)} of open work` : 'No open work'"
            :badge="kpis.stale ? 'Stale' : ''"
            :badge-tone="kpis.staleAlert ? 'danger' : 'accent'"
            :action="staleRows.length ? 'View list' : ''"
            @select="staleOpen = true"
          />
        </PlKpiRow>

        <div class="heat-scroll" role="region" aria-label="Daily utilization" tabindex="0">
          <TeamHeatmap
            title="Daily utilization"
            caption="Before today: issues in progress and worklogs · today onward: remaining ÷ capacity left · hover a day for its issues, click it for the breakdown"
            :days="heatmap.days"
            :rows="heatmap.rows"
            :legend="LEGEND"
            interactive-cells
            :show-avg="false"
            @select="openPerson"
            @cell="openCell"
          />
        </div>

        <PlCard ref="peopleCard" title="People" subtitle="Sorted by utilization · click Work for the issues behind it · click a person to open their overview">
          <template v-if="peopleFilter" #actions>
            <span class="filter-chip">
              <Badge :text="`${FILTER_LABELS[peopleFilter]} only`" tone="brand" />
              <button type="button" class="pl-btn pl-btn-sm" @click="peopleFilter = null">Show everyone</button>
            </span>
          </template>
          <PlTable
            :columns="LIVE_COLUMNS"
            :rows="shownPeople(liveRows)"
            row-key="id"
            label="People of the team"
            clickable
            empty-text="Nobody to show for this team."
            @row-click="openPerson($event.id)"
          >
            <template #cell-person="{ row }">
              <span class="who"><span class="pl-avatar" aria-hidden="true">{{ row.initials }}</span>{{ row.person }}</span>
            </template>
            <template #cell-stale="{ row }">
              <Badge :text="row.stale ? `${row.stale} stale` : 'Fresh'" :tone="row.stale ? 'accent' : 'ok'" />
            </template>
            <template #cell-work="{ row }">
              <button
                v-if="row.hasForecast"
                type="button"
                class="work-btn pl-mono"
                @click.stop="openWork(row.id)"
                @keydown.enter.stop
                @keydown.space.stop
              >
                {{ row.work }}<span class="pl-sr-only"> of open work for {{ row.person }}: show the issues</span>
              </button>
              <span v-else>{{ row.work }}</span>
            </template>
            <template #cell-overdue="{ row }">
              <Badge v-if="row.overdue" :text="`${row.overdue} overdue`" tone="danger" />
              <span v-else class="pl-caption">—</span>
            </template>
            <template #cell-utilization="{ row }">
              <span class="meter-cell">
                <span class="pl-meter" aria-hidden="true">
                  <span class="pl-meter-fill" :class="row.band.tone && row.band.tone !== 'ok' ? `is-${row.band.tone}` : ''" :style="{ width: meterWidth(row.utilization) }" />
                </span>
                <Badge v-if="row.onboarding" text="Onboarding" tone="info" />
                <Badge v-else :text="`${row.utilization}%`" :tone="row.band.tone" />
              </span>
            </template>
          </PlTable>
        </PlCard>

      </template>

      <!-- closed sprint, month or release -->
      <template v-else>
        <PlKpiRow :columns="5" :label="data.period.short">
          <StatTile
            :eyebrow="planned ? 'Planned load' : 'Team utilization'"
            :value="num(kpis.utilization, 0)"
            unit="%"
            :foot="planned ? `${num(kpis.planWork)} d open work vs ${num(kpis.capacity, 0)} d capacity` : 'Logged vs capacity'"
            :badge="teamBand.label"
            :badge-tone="teamBand.tone"
          />
          <StatTile
            v-if="planned"
            eyebrow="Committed"
            :value="num(kpis.committed, deliveryUnit(kpis) === 'SP' ? 1 : 0)"
            :unit="deliveryUnit(kpis)"
            foot="Planned into the sprint"
          />
          <StatTile
            v-else
            :eyebrow="deliveryUnit(kpis) === 'SP' ? 'Story points done' : 'Issues done'"
            :value="num(kpis.storyPointsDone, deliveryUnit(kpis) === 'SP' ? 1 : 0)"
            :unit="`/ ${num(kpis.committed, deliveryUnit(kpis) === 'SP' ? 1 : 0)}`"
            :foot="val(kpis.commitment) !== null ? `${pct(kpis.commitment)} of commitment` : 'Nothing committed'"
          />
          <StatTile v-if="planned" eyebrow="Open issues" :value="num(kpis.open, 0)" :foot="`${num(kpis.unassignedOpen, 0)} not counted for anyone`" />
          <StatTile v-else eyebrow="Carried over" :value="num(kpis.carriedOver, 0)" foot="issues" />
          <StatTile
            eyebrow="Over 100%"
            :value="num((kpis.over ?? []).length, 0)"
            :unit="`/ ${num(kpis.people, 0)}`"
            :foot="names(kpis.over)"
            :action="tileAction('over')"
            pressable
            :active="peopleFilter === 'over'"
            @select="filterPeople('over')"
          />
          <StatTile
            eyebrow="Under-used"
            :value="num((kpis.under ?? []).length, 0)"
            :foot="names(kpis.under)"
            :action="tileAction('under')"
            pressable
            :active="peopleFilter === 'under'"
            @select="filterPeople('under')"
          />
        </PlKpiRow>

        <!-- an addition to the prototype: the daily load of a closed sprint or a month (not a release) -->
        <div v-if="heatmap.rows.length" class="heat-scroll" role="region" aria-label="Daily utilization" tabindex="0">
          <TeamHeatmap
            title="Daily utilization"
            caption="Issues in progress and worklogs per working day · Avg: the mean of the days shown (leave, visits and days before joining left out) · hover a day for its issues, click it for the breakdown"
            :days="heatmap.days"
            :rows="heatmap.rows"
            :legend="HISTORY_LEGEND"
            interactive-cells
            @select="openPerson"
            @cell="openCell"
          />
        </div>

        <PlCard
          v-if="release"
          :title="releaseTitle(release)"
          :subtitle="`Sprints ${releaseSprints(release)} · team delivered ${num(release.teamDone)} of ${num(release.committed)} SP`"
        >
          <template #actions>
            <Badge v-bind="releaseState(release, formatDate, num)" />
          </template>
        </PlCard>

        <PlCard
          ref="peopleCard"
          :title="`People · ${data.period.short}`"
          :subtitle="planned
            ? 'Planned load: open work ÷ capacity in the sprint\'s working days · click a person to open their overview'
            : 'Period utilization: hours logged ÷ (working days × 8 h) · hover or click it for the calculation · click a person to open their overview'"
        >
          <template v-if="peopleFilter" #actions>
            <span class="filter-chip">
              <Badge :text="`${FILTER_LABELS[peopleFilter]} only`" tone="brand" />
              <button type="button" class="pl-btn pl-btn-sm" @click="peopleFilter = null">Show everyone</button>
            </span>
          </template>
          <PlTable
            :columns="closedColumns"
            :rows="shownPeople(closedRows)"
            row-key="id"
            label="People of the period"
            clickable
            empty-text="Nobody worked in this period."
            @row-click="openPerson($event.id)"
          >
            <template #cell-person="{ row }">
              <span class="who"><span class="pl-avatar" aria-hidden="true">{{ row.initials }}</span>{{ row.person }}</span>
            </template>
            <template #cell-utilization="{ row }">
              <span class="meter-cell">
                <span class="pl-meter" aria-hidden="true">
                  <span class="pl-meter-fill" :class="row.band.tone && row.band.tone !== 'ok' ? `is-${row.band.tone}` : ''" :style="{ width: meterWidth(row.utilization) }" />
                </span>
                <button
                  v-if="row.breakdown"
                  type="button"
                  class="util-btn"
                  :title="row.utilizationTip"
                  :aria-label="`${row.utilization}% period utilization of ${row.person}: show the calculation`"
                  @click.stop="openPeriod(row.id)"
                  @keydown.enter.stop
                  @keydown.space.stop
                >
                  <Badge :text="`${row.utilization}%`" :tone="row.band.tone" />
                </button>
                <Badge v-else :text="`${row.utilization}%`" :tone="row.band.tone" />
              </span>
            </template>
          </PlTable>
        </PlCard>

        <PlCard v-if="sprints.length" title="Team utilization by sprint" subtitle="Click a sprint to open it">
          <button v-for="s in sprints" :key="s.period" type="button" class="sprint-row" @click="periodKey = s.period">
            <UtilizationMeter :label="s.label" :value="s.value" :band="s.tone" />
          </button>
        </PlCard>
      </template>

      <PlCard
        v-if="unassigned && (live || planned)"
        title="Not counted for anyone"
        :subtitle="`Jira issues of the sprint with no assignee, or one not linked to a person · part of the team's ${planned ? 'planned' : 'open'} issues`"
      >
        <p class="pl-caption">
          {{ num(unassigned.open, 0) }} open · {{ num(unassigned.storyPoints) }} SP · {{ hours(unassigned.remainingHours) }}
          remaining. They count for a person once an Admin links the Jira account in Integrations.
        </p>
        <PlTable
          v-if="unassignedRows.length"
          :columns="UNASSIGNED_COLUMNS"
          :rows="unassignedRows"
          row-key="key"
          label="Issues not counted for anyone"
        >
          <template #cell-key="{ row }">
            <span class="key-cell">
              <span class="pl-key">{{ row.key }}</span>
              <a v-if="row.url" :href="row.url" target="_blank" rel="noopener noreferrer">
                Open in Jira<span class="pl-sr-only"> {{ row.key }}, opens in a new tab</span>
              </a>
            </span>
          </template>
          <template #cell-status="{ row }"><Badge :text="row.statusLabel" :tone="statusTone(row.status)" :title="row.statusTitle || undefined" /></template>
        </PlTable>
      </PlCard>

      <PhaseBottlenecksCard v-if="phaseBottlenecks" :card="phaseBottlenecks" @open="drawerKey = $event" />
    </template>

    <PlDrawer
      wide
      :open="staleOpen"
      eyebrow="Stale issues"
      :title="`${num(staleRows.length, 0)} of ${num(kpis.open, 0)} open · ${data?.period?.short ?? ''}`"
      @close="staleOpen = false"
    >
      <p class="pl-caption">
        Open issues idle past the stale threshold, overdue, or not started late in the sprint · idle longest first · click an
        issue to open it
      </p>
      <PlTable
        :columns="STALE_COLUMNS"
        :rows="staleRows"
        row-key="key"
        label="Stale issues"
        clickable
        empty-text="No stale issues."
        @row-click="openStaleIssue($event.key)"
      >
        <template #cell-key="{ row }"><span class="pl-key nowrap">{{ row.key }}</span></template>
        <template #cell-summary="{ row }">
          <span class="summary-cell">
            <span>{{ row.summary }}</span>
            <span class="flags"><Badge v-for="f in row.flags" :key="f" :text="f" :tone="FLAG_TONES[f] ?? 'accent'" /></span>
          </span>
        </template>
        <template #cell-assignee="{ row }">
          <span class="who"><span class="pl-avatar" aria-hidden="true">{{ row.initials }}</span>{{ row.assignee }}</span>
        </template>
        <template #cell-status="{ row }"><Badge :text="row.statusLabel" :tone="statusTone(row.status)" :title="row.statusTitle || undefined" /></template>
        <template #cell-actions="{ row }">
          <span class="actions-cell" @click.stop @keydown.stop>
            <a v-if="row.url" class="pl-btn pl-btn-sm" :href="row.url" target="_blank" rel="noopener noreferrer">
              Open in Jira<span class="pl-sr-only"> {{ row.key }}, opens in a new tab</span>
            </a>
            <button type="button" class="pl-btn pl-btn-sm" :disabled="nudging === row.key" @click="nudge(row.key)">
              Nudge<span class="pl-sr-only"> {{ row.assignee }} about {{ row.key }}</span>
            </button>
          </span>
        </template>
      </PlTable>
    </PlDrawer>
    <PlDrawer
      wide
      :open="!!breakdown"
      :eyebrow="breakdown ? `${breakdown.name} · ${BREAKDOWN_KINDS[breakdown.kind].eyebrow}` : ''"
      :title="breakdownTitle"
      @close="breakdown = null"
    >
      <template v-if="breakdown">
        <p v-if="breakdownSplit" class="pushed-split pl-mono">{{ breakdownSplit }}</p>
        <div class="formula" aria-label="Calculation">
          <p v-for="line in breakdownFormula" :key="line" class="pl-mono">{{ line }}</p>
        </div>
        <p v-if="breakdown.kind === 'forecast' && excludedNote(breakdown.forecast)" class="pl-caption">
          {{ excludedNote(breakdown.forecast) }}.
        </p>
        <p class="pl-caption">
          <template v-if="breakdown.kind === 'day'">
            In progress: each issue's Dev window. A window with both Start and End Time set counts its logged time,
            whatever the status; one with no End Time counts only the time the issue was In Progress or In Review, from
            its status history (Waiting, Blocked or In QA add nothing). At most 2 h a day for a Bug or Sub-task and 3 h
            for other issues; an issue with worklogs counts its worklogs instead. Sub-tasks run alongside their parent
            and are not added to the load. A day reads at most 200%.
          </template>
          <template v-else-if="breakdown.kind === 'period'">
            <template v-if="breakdown.period.changed && breakdown.period.current">
              The figures shown were frozen when the sprint closed, with the rules and Jira data of that day. Today's data
              gives {{ num(breakdown.period.current.utilization, 0) }}%, and the issues below are today's. An Admin brings the
              two in line with Recalculate closed periods in Rules &amp; thresholds.
            </template>
            Hours logged: each day's worklogs plus the Dev-window hours of the issues In Progress or In Review, as on the
            daily heatmap, over the working days of the period (leave, holidays and days before joining left out).
            <template v-if="breakdown.period.cappedHours > 0">
              {{ hours(breakdown.period.cappedHours) }} of the issues' hours fell above the 200% day cap and are not counted.
            </template>
            <template v-if="breakdown.period.otherHours > 0">
              {{ hours(breakdown.period.otherHours) }} more are on-site visit hours, not tied to an issue.
            </template>
            <template v-if="!breakdown.period.current">A release lists no issues here: open a sprint for its days.</template>
          </template>
          <template v-else>
            The open issues of the sprint, most remaining first. Done issues, and issues waiting on someone else
            (Waiting, Blocked, In QA), add nothing.
          </template>
          Click an issue to open it.
        </p>
        <PlTable
          :columns="BREAKDOWN_KINDS[breakdown.kind].columns"
          :rows="breakdownRows"
          row-key="id"
          :label="BREAKDOWN_KINDS[breakdown.kind].label"
          clickable
          :empty-text="BREAKDOWN_KINDS[breakdown.kind].empty"
          @row-click="openBreakdownIssue($event.key)"
        >
          <template #cell-key="{ row }"><span class="pl-key nowrap">{{ row.key ?? '—' }}</span></template>
          <template #cell-summary="{ row }">
            <span class="summary">
              {{ row.summary }}
              <PushPill v-if="row.push" :push="row.push" :issue-key="row.key ?? ''" @reviewed="pushReviewed(row.issueId, $event)" />
            </span>
          </template>
          <template #cell-status="{ row }">
            <Badge v-if="row.status" :text="row.statusLabel" :tone="statusTone(row.status)" :title="row.statusTitle || undefined" />
          </template>
        </PlTable>
      </template>
    </PlDrawer>
    <IssueDrawer :issue-key="drawerKey" @close="issueClosed" />
    <ActiveSprintDialog v-if="canSetSprint" :open="sprintDialog" @close="sprintDialog = false" @changed="sprintChanged" />
    </template>
  </div>
</template>

<style scoped>
.key-cell {
  display: inline-flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--space-1);
}

.filter-chip {
  display: inline-flex;
  align-items: center;
  gap: var(--space-2);
}

.summary-cell {
  display: grid;
  gap: var(--space-1);
  min-width: 200px;
}

.nowrap {
  white-space: nowrap;
}

.actions-cell {
  display: inline-flex;
  align-items: center;
  gap: var(--space-1);
  white-space: nowrap;
}

.flags {
  display: inline-flex;
  flex-wrap: wrap;
  gap: var(--space-1);
}

.pushed-split {
  margin: 0 0 var(--space-2);
  font-weight: 600;
}

.summary {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: var(--space-1);
}

.formula {
  display: grid;
  gap: var(--space-1);
  margin-bottom: var(--space-3);
  padding: var(--space-3);
  border-radius: var(--radius-md);
  background: var(--surface-sunken);
}

.formula p {
  margin: 0;
}

.util-btn {
  display: inline-flex;
  padding: 0;
  border: 0;
  background: none;
  font: inherit;
  color: inherit;
  cursor: pointer;
  border-radius: var(--radius-sm);
}

.util-btn:focus-visible {
  outline: 2px solid var(--focus);
  outline-offset: 2px;
}

.work-btn {
  padding: 0;
  border: 0;
  background: none;
  color: var(--brand);
  font: inherit;
  text-decoration: underline dotted;
  cursor: pointer;
}

.work-btn:focus-visible {
  outline: 2px solid var(--focus);
  outline-offset: 2px;
}

.heat-scroll {
  max-width: 100%;
  overflow-x: auto;
}

.heat-scroll :deep(.rows) {
  min-width: 860px;
}

.who {
  display: inline-flex;
  align-items: center;
  gap: var(--space-2);
  white-space: nowrap;
}

.meter-cell {
  display: inline-grid;
  grid-template-columns: 120px auto;
  align-items: center;
  gap: var(--space-2);
}

.sprint-row {
  display: block;
  width: 100%;
  padding: 0;
  border: 0;
  background: none;
  text-align: left;
  cursor: pointer;
  font: inherit;
  color: inherit;
}
</style>
