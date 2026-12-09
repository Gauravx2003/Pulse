<script setup>
// Work items (reference 7.2 "Screen detail — Work items", spec work/work-items). The live sprint shows
// four KPIs, the issue list with filter chips and counts, search, Nudge on Slack, and the daily
// load; a closed sprint, month or release shows the history KPIs, the release card, the sprints of the
// period and the issue list with its own filters. A row opens the issue drawer. The server filters and
// searches (GET /work/people/:id/work-items) and gives the default order; a click on a column header sorts in the page. Once live Jira rows exist (task 25.2), each row
// shows its source (Seed / Jira), a Jira row links to the issue in Jira, and a source filter appears.
// The Open issues view (change jira-open-issue-flags, ?view=open) lists every issue of the person that is not
// Done, in any sprint or none, with Overdue, Stale and Dormant; it does not follow the period picker.
// An Action center row about several issues opens it with ?keys=A,B: only those issues are listed, until Show all.
// Each past day of Daily load lists the issues behind its hours; an issue whose End date was pushed shows the End date
// pushed pill, with Mark legit and Flag for a manager of the person, and the day names the hours on pushed issues.
import { computed, ref, watch } from 'vue';
import { useRoute, useRouter } from 'vue-router';
import { api } from '@/api/client.js';
import { Badge, StatTile } from '@/kit/index.js';
import { statusTone } from '@/kit/tones.js';
import { can } from '@/shell/session.js';
import { useSharedPeriod } from '@/shell/period.js';
import { formatDate } from '@/ui/format.js';
import { PlAlert, PlCard, PlKpiRow, PlLoading, PlPageHeader, PlPeriodControl, PlTable, PlTabs, releaseRange, releaseSprints, releaseState, releaseTitle, showToast } from '@/ui/index.js';
import IssueDrawer from './IssueDrawer.vue';
import PushPill from './PushPill.vue';
import { patchPushes, pushedSplit } from './push.js';
import {
  HISTORY_FILTERS,
  LIVE_FILTERS,
  OPEN_FILTERS,
  SOURCES,
  VIEWS,
  band,
  breakdownFigures,
  delivered,
  deliveryUnit,
  estimateHours,
  flags,
  hours,
  idleText,
  identityCaption,
  loggedHours,
  num,
  pct,
  sourceBadge,
  sprintRowLabel,
  statusLabel,
  statusPillTone,
  statusTitle,
  toolUrl,
  val,
} from './presentation.js';
import { useViewedPerson } from './useViewedPerson.js';

// the live sprint's list sorts by column in the page: the key by project then number, Due by its date (soonest
// first), Last activity by the working days idle (longest first), Signals by how many (most first)
const LIVE_COLUMNS = [
  { key: 'key', label: 'Key', sortBy: 'keyOrder' },
  { key: 'summary', label: 'Summary' },
  { key: 'status', label: 'Status' },
  { key: 'remaining', label: 'Remaining', num: true },
  { key: 'due', label: 'Due', sortBy: 'dueAt' },
  { key: 'last', label: 'Last activity', num: true, sortBy: 'idleDays' },
  { key: 'signals', label: 'Signals', num: true, sortBy: 'signalCount' },
];

// the open view adds the sprint: its issues come from any sprint, or none
const OPEN_COLUMNS = [...LIVE_COLUMNS.slice(0, 3), { key: 'sprint', label: 'Sprint' }, ...LIVE_COLUMNS.slice(3)];

// the Issues card sorts by column in the page: the key by project then number (ABC-99 before ABC-100), the estimate
// by its hours, Resolved by its date
const HISTORY_COLUMNS = [
  { key: 'key', label: 'Key', sortBy: 'keyOrder' },
  { key: 'summary', label: 'Summary' },
  { key: 'type', label: 'Type' },
  { key: 'sprint', label: 'Sprint' },
  { key: 'release', label: 'Release' },
  { key: 'status', label: 'Status' },
  { key: 'estimate', label: 'Estimate → Logged', num: true, sortBy: 'estimateHours' },
  { key: 'cycle', label: 'Cycle', num: true },
  { key: 'resolved', label: 'Resolved', num: true, sortBy: 'resolvedAt' },
];

/** "ABC-123" as a sort key that orders by project, then by number: "abc-0000000123". */
function keyOrder(key) {
  const m = /^(.*?)(\d+)$/.exec(String(key ?? ''));

  return m ? `${m[1].toLowerCase()}${m[2].padStart(10, '0')}` : String(key ?? '').toLowerCase();
}

const SPRINT_COLUMNS = [
  { key: 'sprint', label: 'Sprint' },
  { key: 'issues', label: 'Issues', num: true },
  { key: 'committed', label: 'Committed', num: true },
  { key: 'done', label: 'Done', num: true },
  { key: 'commitment', label: 'Commitment', num: true },
  { key: 'carried', label: 'Carried', num: true },
  { key: 'hours', label: 'Hours', num: true },
  { key: 'utilization', label: 'Utilization', num: true },
];

const { id: personId } = useViewedPerson();
const { key: periodKey, periods, kinds } = useSharedPeriod(['sprint', 'month', 'release']);
const route = useRoute();
const router = useRouter();

const view = computed({
  get() {
    return route.query.view === 'open' ? 'open' : 'period';
  },
  set(value) {
    // the issues an Action center row named belong to the open view: leaving it drops them
    router.replace({ query: { ...route.query, view: value === 'open' ? 'open' : undefined, keys: undefined } });
  },
});

const openView = computed(() => view.value === 'open');

// ?keys=A,B from an Action center row: the open view lists only these issues
const onlyKeys = computed(() => (openView.value && typeof route.query.keys === 'string' && route.query.keys ? route.query.keys : null));
const onlyCount = computed(() => (onlyKeys.value ? onlyKeys.value.split(',').filter(Boolean).length : 0));

function showAll() {
  router.replace({ query: { ...route.query, keys: undefined } });
}

const data = ref(null);
const loading = ref(false);
const error = ref('');
const filter = ref('all');
const source = ref('all');
const query = ref('');

/** The Issues card's issue type filter ('' for every type); the page filters the loaded rows. */
const typeFilter = ref('');
const drawerKey = ref(null);
const nudging = ref(false);

// an Action center item opens an issue's drawer with ?id=KEY (change jira-hygiene-and-slippage), a notification
// (nudge, violation review) with ?issue=KEY
watch(
  () => route.query.id || route.query.issue,
  (key) => {
    if (typeof key === 'string' && key) {
      drawerKey.value = key;
    }
  },
  { immediate: true },
);

let request = 0;
let typing = null;

watch([personId, periodKey, view, onlyKeys], (now, before) => {
  // the open view does not follow the period picker
  if (before && openView.value && now[0] === before[0] && now[2] === before[2] && now[3] === before[3]) {
    return;
  }

  filter.value = 'all';
  source.value = 'all';
  typeFilter.value = '';
  load();
}, { immediate: true });

watch([filter, source], load);

watch(query, () => {
  clearTimeout(typing);
  typing = setTimeout(load, 250);
});

async function load() {
  if (!personId.value || (!openView.value && !periodKey.value)) {
    return;
  }

  const mine = ++request;

  loading.value = true;
  error.value = '';

  try {
    const body = await api.get(`/work/people/${personId.value}/work-items`, {
      query: {
        view: openView.value ? 'open' : null,
        period: openView.value ? null : periodKey.value,
        filter: filter.value,
        source: source.value === 'all' ? null : source.value,
        q: query.value.trim() || null,
        keys: onlyKeys.value,
      },
    });

    if (mine === request) {
      data.value = body;
    }
  } catch (e) {
    if (mine === request) {
      error.value = e.message || 'The work items could not be loaded.';
    }
  } finally {
    if (mine === request) {
      loading.value = false;
    }
  }
}

// the shown body: 'open', 'live' or 'history', from the answer, so a list never renders in the wrong layout
const shown = computed(() => {
  if (data.value?.view === 'open') {
    return 'open';
  }

  return data.value?.live ? 'live' : 'history';
});
const live = computed(() => shown.value === 'live');
const kpis = computed(() => data.value?.kpis ?? {});
const metrics = computed(() => data.value?.metrics ?? {});
const release = computed(() => val(data.value?.release));
const closedBand = computed(() => band(data.value?.utilizationBand));

// a sprint that has not started (change jira-future-sprints): its utilization is the planned load, open work ÷
// capacity in the sprint's working days (the default two weeks for a sprint without dates), nothing logged yet
const planned = computed(() => !data.value?.live && !!data.value?.planned);
const plannedFoot = computed(() => {
  const load = val(data.value?.plannedLoad);

  return load ? `${num(load.work)} d open work vs ${num(load.capacity, 0)} d capacity` : 'Open work vs capacity';
});

// issues of a planned sprint that count for no person (no Jira assignee, or one not linked yet), so the sprint's
// issues all show somewhere; listed by key only for all.view (the server leaves the list empty for others)
const unassigned = computed(() => {
  const u = val(data.value?.unassigned);

  return planned.value && u && ((u.items ?? []).length || u.open > 0) ? u : null;
});

const unassignedRows = computed(() =>
  (unassigned.value?.items ?? []).map((i) => ({
    key: i.key,
    summary: i.summary,
    status: i.status,
    remaining: hours(i.remainingHours),
    url: toolUrl(i),
  })),
);

const UNASSIGNED_COLUMNS = [
  { key: 'key', label: 'Key' },
  { key: 'summary', label: 'Summary' },
  { key: 'status', label: 'Status' },
  { key: 'remaining', label: 'Remaining', num: true },
];
const onboarding = computed(() => !!data.value?.onboarding);

const FILTERS = { open: OPEN_FILTERS, live: LIVE_FILTERS, history: HISTORY_FILTERS };

const chips = computed(() => FILTERS[shown.value].map((f) => ({ ...f, count: data.value?.chips?.[f.key] ?? 0 })));


const openSubtitle = computed(
  () =>
    `Not done, in any sprint or none · Dormant: no activity by anyone for over ${num(data.value?.activityDays, 0)} days · click a column to sort`,
);

// the source filter and badges appear once the person has live rows; seed-only lists look as before
const showSource = computed(() => (data.value?.sources?.jira ?? 0) > 0 || source.value !== 'all');

const sourceOptions = computed(() => SOURCES.map((s) => ({ ...s, count: data.value?.sources?.[s.key] ?? 0 })));

const liveRows = computed(() =>
  (data.value?.items ?? []).map((i) => ({
    key: i.key,
    summary: i.summary,
    status: i.status,
    statusLabel: statusLabel(i),
    statusTone: statusPillTone(i, statusTone),
    statusTitle: statusTitle(i),
    remaining: hours(i.remainingHours),
    due: formatDate(val(i.dueOn)),
    dueAt: val(i.dueOn) ? Date.parse(val(i.dueOn)) || null : null,
    last: idleText(i.idleDays),
    idleDays: val(i.idleDays),
    keyOrder: keyOrder(i.key),
    flags: flags(i),
    signalCount: flags(i).length,
    dormant: !!i.dormant,
    sprint: val(i.sprintKey) ?? '—',
    source: sourceBadge(i.source),
    url: toolUrl(i),
  })),
);

const historyRows = computed(() =>
  (data.value?.items ?? []).map((i) => ({
    key: i.key,
    summary: i.summary,
    type: i.issueType,
    sprint: val(i.sprintName) ?? val(i.sprintKey) ?? '—',
    release: val(i.releaseKey) ?? '—',
    status: i.status,
    statusLabel: statusLabel(i),
    statusTone: statusPillTone(i, statusTone),
    statusTitle: statusTitle(i),
    // without Jira estimates and worklogs: planned (Start → End Time (Dev)) vs actual (Start/End Time so far)
    estimate: `${hours(estimateHours(i))} → ${hours(loggedHours(i))}`,
    estimateHours: val(estimateHours(i)),
    keyOrder: keyOrder(i.key),
    resolvedAt: val(i.resolvedOn) ? Date.parse(val(i.resolvedOn)) || null : null,
    cycle: val(i.cycle) !== null ? `${num(i.cycle, 0)} d` : '—',
    resolved: formatDate(val(i.resolvedOn)),
    carried: !!i.carriedOver,
    source: sourceBadge(i.source),
    url: toolUrl(i),
  })),
);

/** The issue types of the Issues card, most issues first, each with its count. */
const typeOptions = computed(() => {
  const counts = new Map();

  historyRows.value.forEach((row) => {
    const type = val(row.type);

    if (type) {
      counts.set(type, (counts.get(type) ?? 0) + 1);
    }
  });

  // the chosen type stays offered when a chip or search leaves none of it
  if (typeFilter.value && !counts.has(typeFilter.value)) {
    counts.set(typeFilter.value, 0);
  }

  return [...counts.entries()].sort((a, b) => b[1] - a[1] || a[0].localeCompare(b[0])).map(([type, count]) => ({ type, count }));
});

const shownHistoryRows = computed(() => (typeFilter.value ? historyRows.value.filter((row) => row.type === typeFilter.value) : historyRows.value));

// a sprint period would list only itself: the breakdown is for months and releases
const isSprintPeriod = computed(() => data.value?.period?.kind === 'sprint');

// a release's rows count only its own issues, so they add up to the release's total
const sprintsSubtitle = computed(() =>
  data.value?.period?.kind === 'release'
    ? 'Issues of this release by sprint · committed, done and hours are the whole sprint · click a sprint to open it'
    : 'Click a sprint to open it',
);

const sprintRows = computed(() =>
  (data.value?.sprints ?? []).map((s) => ({
    period: val(s.period) ?? 'none',
    sprint: sprintRowLabel(s),
    issues: num(s.issues, 0),
    // the live sprint's utilization is planned work vs capacity, not hours logged: say so
    ...breakdownFigures(s, {
      committed: delivered(s.committed, s),
      done: delivered(s.done, s),
      commitment: pct(s.commitment),
      carried: num(s.carried, 0),
      hours: hours(s.logged),
      utilization: s.live ? `${pct(s.util)} forecast` : pct(s.util),
    }),
  })),
);

const staleKeys = computed(() =>
  (data.value?.items ?? []).filter((i) => flags(i).some((f) => f.text === 'Stale' || f.text === 'Not started')).map((i) => i.key),
);

const daily = computed(() => {
  const d = data.value?.dailyLoad;
  const focus = val(d?.focus) ?? 0;

  return (val(d?.days) ?? []).map((day) => {
    const h = val(day.hours);

    return {
      date: day.date,
      label: formatDate(day.date),
      kind: day.kind,
      note: val(day.note),
      today: day.today,
      hours: h,
      // a past day's util is the heatmap's (worklogs ÷ focus + work intervals ÷ day hours); planned hours ÷ focus
      width: barWidth(val(day.util), focus && h !== null ? (h / focus) * 100 : null),
      issues: (val(day.issues) ?? []).map((i, n) => ({
        id: `${val(i.key) ?? 'none'}-${i.source ?? ''}-${n}`,
        key: val(i.key),
        issueId: val(i.issueId),
        summary: val(i.key) ? val(i.summary) ?? '' : 'Worklogs on no issue',
        hours: val(i.hoursCounted),
        subTask: !!i.subTask,
        push: val(i.push),
      })),
      split: pushedSplit(h ?? 0, val(day.pushedHours) ?? 0),
    };
  });
});

/** A review from Daily load: the issue's pill on every day reads the new state. */
function pushReviewed(issueId, push) {
  patchPushes((val(data.value?.dailyLoad?.days) ?? []).map((d) => d.issues), issueId, push);
}

/** The bar's share of the track: 100% sits on the focus mark, the track ends at 140%. */
function barWidth(util, fallback) {
  const pct = util ?? fallback;

  return pct === null ? 0 : Math.min(pct / 100, 1.4) / 1.4;
}

const focusMark = `${(1 / 1.4) * 100}%`;

function openSprint(row) {
  // the "No sprint" row of a release is no period
  if (row.period !== 'none') {
    periodKey.value = row.period;
  }
}

async function nudgeStale() {
  nudging.value = true;

  let sent = 0;

  for (const key of staleKeys.value) {
    try {
      await api.post(`/work/issues/${encodeURIComponent(key)}/nudge`, {}, { quiet: true });

      sent += 1;
    } catch (e) {
      console.warn(`Nudge for ${key} not sent: ${e.message}`);
    }
  }

  nudging.value = false;

  showToast(sent ? `Slack DM sent about ${sent} stale issue${sent === 1 ? '' : 's'}` : 'Nothing stale to nudge, or already nudged today');
}

// closing the drawer also drops ?id and ?issue, so a reload does not open it again
function closeDrawer() {
  drawerKey.value = null;

  if (route.query.id || route.query.issue) {
    router.replace({ query: { ...route.query, id: undefined, issue: undefined } });
  }
}
</script>

<template>
  <div class="pl-page">
    <PlPageHeader eyebrow="Work items" :title="data?.person?.name ?? 'Work items'" :caption="identityCaption(data?.person)">
      <template #actions>
        <Badge v-if="onboarding" text="Onboarding" tone="info" />
        <PlTabs v-model="view" :tabs="VIEWS" label="Work items view" />
        <PlPeriodControl v-if="!openView" v-model="periodKey" :kinds="kinds" :periods="periods" />
      </template>
    </PlPageHeader>

    <PlAlert v-if="error" badge="Error" tone="danger">
      {{ error }}
      <template #action>
        <button type="button" class="pl-btn pl-btn-sm" @click="load">Retry</button>
      </template>
    </PlAlert>

    <PlLoading v-if="!data && !error" />

    <template v-if="data">
      <!-- open issues, whatever the period -->
      <template v-if="shown === 'open'">
        <PlAlert v-if="onlyKeys" badge="Action center">
          Showing only the {{ onlyCount }} issue{{ onlyCount === 1 ? '' : 's' }} named in the Action center.
          <template #action>
            <button type="button" class="pl-btn pl-btn-sm" @click="showAll">Show all open issues</button>
          </template>
        </PlAlert>
        <PlCard title="Open issues" :subtitle="openSubtitle">
          <div class="controls">
            <div class="chips"><PlTabs v-model="filter" :tabs="chips" label="Filter open issues" /></div>
            <input v-model="query" class="pl-input is-sm search" type="search" placeholder="Search key or summary" aria-label="Search key or summary" />
            <select v-if="showSource" v-model="source" class="pl-input is-sm" aria-label="Source">
              <option v-for="s in sourceOptions" :key="s.key" :value="s.key">{{ s.label }} ({{ s.count }})</option>
            </select>
          </div>
          <PlTable
            :columns="OPEN_COLUMNS"
            :rows="liveRows"
            row-key="key"
            label="Open issues"
            sortable
            clickable
            :loading="loading"
            :flagged="(row) => row.flags.some((f) => f.text === 'Overdue' || f.text === 'Stale')"
            empty-text="No open issues match."
            @row-click="drawerKey = $event.key"
          >
            <template #cell-key="{ row }">
              <span class="key-cell">
                <span class="pl-key">{{ row.key }}</span>
                <Badge v-if="showSource" :text="row.source.text" :tone="row.source.tone" />
                <a v-if="row.url" class="tool-link" :href="row.url" target="_blank" rel="noopener noreferrer" @click.stop @keydown.enter.stop>
                  Open in Jira<span class="pl-sr-only"> {{ row.key }}, opens in a new tab</span>
                </a>
              </span>
            </template>
            <template #cell-status="{ row }"><Badge :text="row.statusLabel" :tone="row.statusTone ?? statusTone(row.status)" :title="row.statusTitle || undefined" /></template>
            <template #cell-signals="{ row }">
              <span class="badges">
                <Badge v-for="f in row.flags" :key="f.text" :text="f.text" :tone="f.tone" />
                <Badge v-if="row.dormant" text="Dormant" tone="" />
              </span>
            </template>
          </PlTable>
        </PlCard>
      </template>

      <!-- live sprint -->
      <template v-else-if="live">
        <PlKpiRow :columns="4" label="Live sprint">
          <StatTile
            eyebrow="Committed"
            :value="num(kpis.issues, 0)"
            unit="issues"
            :foot="deliveryUnit(kpis) === 'SP' ? `${num(kpis.committed)} SP at sprint start` : 'No story points: counted in issues'"
          />
          <StatTile
            eyebrow="Done"
            :value="num(kpis.done, deliveryUnit(kpis) === 'SP' ? 1 : 0)"
            :unit="deliveryUnit(kpis)"
            :foot="val(kpis.commitment) !== null ? `${pct(kpis.commitment)} of commitment` : 'Nothing committed'"
          />
          <StatTile
            eyebrow="Remaining"
            :value="hours(kpis.remainingHours)"
            :foot="`= ${num(kpis.workDays)} days at ${num(kpis.focus)} h/day`"
          />
          <StatTile
            eyebrow="Sprint elapsed"
            :value="num(kpis.elapsedPct, 0)"
            unit="%"
            :foot="`${num(kpis.workingDaysLeft, 0)} working days left`"
          />
        </PlKpiRow>

        <PlCard :title="data.period.short" subtitle="Synced from Jira · click a column to sort, an issue for its timeline">
          <template #actions>
            <button
              v-if="can('team.view', 'all.view')"
              type="button"
              class="pl-btn pl-btn-sm pl-btn-primary"
              :disabled="!staleKeys.length || nudging"
              @click="nudgeStale"
            >
              Nudge on Slack
            </button>
          </template>
          <div class="controls">
            <div class="chips"><PlTabs v-model="filter" :tabs="chips" label="Filter work items" /></div>
            <input v-model="query" class="pl-input is-sm search" type="search" placeholder="Search key or summary" aria-label="Search key or summary" />
            <select v-if="showSource" v-model="source" class="pl-input is-sm" aria-label="Source">
              <option v-for="s in sourceOptions" :key="s.key" :value="s.key">{{ s.label }} ({{ s.count }})</option>
            </select>
          </div>
          <PlTable
            :columns="LIVE_COLUMNS"
            :rows="liveRows"
            row-key="key"
            label="Work items of the sprint"
            sortable
            clickable
            :loading="loading"
            :flagged="(row) => row.flags.length > 0"
            empty-text="No work items match."
            @row-click="drawerKey = $event.key"
          >
            <template #cell-key="{ row }">
              <span class="key-cell">
                <span class="pl-key">{{ row.key }}</span>
                <Badge v-if="showSource" :text="row.source.text" :tone="row.source.tone" />
                <a v-if="row.url" class="tool-link" :href="row.url" target="_blank" rel="noopener noreferrer" @click.stop @keydown.enter.stop>
                  Open in Jira<span class="pl-sr-only"> {{ row.key }}, opens in a new tab</span>
                </a>
              </span>
            </template>
            <template #cell-status="{ row }"><Badge :text="row.statusLabel" :tone="row.statusTone ?? statusTone(row.status)" :title="row.statusTitle || undefined" /></template>
            <template #cell-signals="{ row }">
              <span class="badges"><Badge v-for="f in row.flags" :key="f.text" :text="f.text" :tone="f.tone" /></span>
            </template>
          </PlTable>
        </PlCard>

        <PlCard title="Daily load" subtitle="Before today: hours logged · from today: remaining hours spread over capacity" :empty="!daily.length">
          <ul class="daily" aria-label="Daily load">
            <li v-for="d in daily" :key="d.date" class="pl-meter-row">
              <span>{{ d.label }}<span v-if="d.today" class="pl-caption"> · today</span></span>
              <span v-if="d.note" class="pl-caption">{{ d.note }}</span>
              <span v-else class="pl-meter" role="img" :aria-label="`${d.label}: ${num(d.hours)} h ${d.kind}`">
                <span class="pl-meter-fill" :class="{ 'is-info': d.kind === 'planned' }" :style="{ width: `${d.width * 100}%` }" />
                <span class="pl-meter-mark" :style="{ left: focusMark }" />
              </span>
              <span class="pl-mono right">{{ d.note ? '—' : hours(d.hours) }}</span>
              <details v-if="!d.note && d.issues.length" class="day-issues">
                <summary class="pl-caption">
                  {{ d.issues.length }} {{ d.issues.length === 1 ? 'issue' : 'issues' }} behind the day<template v-if="d.split"> · {{ d.split }}</template>
                </summary>
                <ul :aria-label="`Issues behind ${d.label}`">
                  <li v-for="i in d.issues" :key="i.id" class="day-issue">
                    <button v-if="i.key" type="button" class="pl-key link" @click="drawerKey = i.key">{{ i.key }}</button>
                    <span v-else class="pl-key">—</span>
                    <span class="day-summary">
                      {{ i.summary }}<span v-if="i.subTask" class="pl-caption"> · sub-task, not added</span>
                      <PushPill v-if="i.push" :push="i.push" :issue-key="i.key ?? ''" @reviewed="pushReviewed(i.issueId, $event)" />
                    </span>
                    <span class="pl-mono right">{{ hours(i.hours) }}</span>
                  </li>
                </ul>
              </details>
            </li>
          </ul>
        </PlCard>
      </template>

      <!-- closed sprint, month or release -->
      <template v-else>
        <PlKpiRow :columns="5" :label="data.period.short">
          <StatTile
            eyebrow="Committed"
            :value="num(metrics.com, deliveryUnit(metrics) === 'SP' ? 1 : 0)"
            :unit="deliveryUnit(metrics)"
            :foot="deliveryUnit(metrics) === 'SP' ? `${num(data.sources?.all ?? data.chips?.all, 0)} issues` : 'No story points: counted in issues'"
          />
          <StatTile
            eyebrow="Done"
            :value="num(metrics.dsp, deliveryUnit(metrics) === 'SP' ? 1 : 0)"
            :unit="deliveryUnit(metrics)"
            :foot="val(metrics.commit) !== null ? `${pct(metrics.commit)} of commitment` : 'Nothing committed'"
          />
          <StatTile eyebrow="Carried over" :value="num((val(metrics.carry) ?? []).length, 0)" unit="issues" foot="To the next sprint" />
          <StatTile eyebrow="Median cycle time" :value="num(metrics.cyc)" unit="d" foot="Issues done" />
          <StatTile
            v-if="onboarding"
            eyebrow="Utilization"
            value="Training"
            :foot="`${hours(metrics.logged)} logged · not judged while onboarding`"
            badge="Onboarding"
            badge-tone="info"
          />
          <StatTile
            v-else
            :eyebrow="planned ? 'Planned load' : 'Utilization'"
            :value="num(data.utilization, 0)"
            unit="%"
            :foot="planned ? plannedFoot : `${hours(metrics.logged)} logged`"
            :badge="closedBand.label"
            :badge-tone="closedBand.tone"
          />
        </PlKpiRow>

        <PlCard v-if="release" :title="releaseTitle(release)" :subtitle="releaseRange(release, formatDate)">
          <template #actions>
            <Badge v-bind="releaseState(release, formatDate, num)" />
          </template>
          <div class="facts">
            <div><span class="pl-eyebrow">Sprints</span><b>{{ releaseSprints(release) }}</b></div>
            <div><span class="pl-eyebrow">{{ data.person?.name }} SP done</span><b class="pl-mono">{{ num(release.personDone) }}</b></div>
            <div><span class="pl-eyebrow">Team SP done</span><b class="pl-mono">{{ num(release.teamDone) }}</b></div>
            <div><span class="pl-eyebrow">Share of release</span><b class="pl-mono">{{ pct(release.share) }}</b></div>
          </div>
        </PlCard>

        <PlCard v-if="!isSprintPeriod" :title="`Sprints in ${data.period.short}`" :subtitle="sprintsSubtitle">
          <PlTable
            :columns="SPRINT_COLUMNS"
            :rows="sprintRows"
            row-key="period"
            label="Sprints in the period"
            clickable
            empty-text="No sprint in this period."
            @row-click="openSprint"
          />
        </PlCard>

        <PlCard :title="`Issues · ${data.period.short}`" subtitle="From Jira sprint history · click a column to sort, an issue for its timeline">
          <div class="controls">
            <div class="chips"><PlTabs v-model="filter" :tabs="chips" label="Filter issues" /></div>
            <input v-model="query" class="pl-input is-sm search" type="search" placeholder="Search key or summary" aria-label="Search key or summary" />
            <select v-if="showSource" v-model="source" class="pl-input is-sm" aria-label="Source">
              <option v-for="s in sourceOptions" :key="s.key" :value="s.key">{{ s.label }} ({{ s.count }})</option>
            </select>
            <select v-if="typeOptions.length || typeFilter" v-model="typeFilter" class="pl-input is-sm" aria-label="Issue type" data-test="type-filter">
              <option value="">All types</option>
              <option v-for="t in typeOptions" :key="t.type" :value="t.type">{{ t.type }} ({{ t.count }})</option>
            </select>
          </div>
          <PlTable
            :columns="HISTORY_COLUMNS"
            :rows="shownHistoryRows"
            row-key="key"
            label="Issues of the period"
            sortable
            clickable
            :loading="loading"
            :flagged="(row) => row.carried"
            :empty-text="typeFilter ? `No ${typeFilter} issues match.` : 'No issues match.'"
            @row-click="drawerKey = $event.key"
          >
            <template #cell-key="{ row }">
              <span class="key-cell">
                <span class="pl-key">{{ row.key }}</span>
                <Badge v-if="showSource" :text="row.source.text" :tone="row.source.tone" />
                <a v-if="row.url" class="tool-link" :href="row.url" target="_blank" rel="noopener noreferrer" @click.stop @keydown.enter.stop>
                  Open in Jira<span class="pl-sr-only"> {{ row.key }}, opens in a new tab</span>
                </a>
              </span>
            </template>
            <template #cell-status="{ row }"><Badge :text="row.statusLabel" :tone="row.statusTone ?? statusTone(row.status)" :title="row.statusTitle || undefined" /></template>
          </PlTable>
        </PlCard>

        <PlCard
          v-if="unassigned"
          title="Not counted for anyone"
          subtitle="Issues of the sprint with no Jira assignee, or one not linked to a person yet"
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
                <a v-if="row.url" class="tool-link" :href="row.url" target="_blank" rel="noopener noreferrer">
                  Open in Jira<span class="pl-sr-only"> {{ row.key }}, opens in a new tab</span>
                </a>
              </span>
            </template>
            <template #cell-status="{ row }"><Badge :text="row.status" :tone="statusTone(row.status)" /></template>
          </PlTable>
        </PlCard>
      </template>
    </template>

    <IssueDrawer :issue-key="drawerKey" @close="closeDrawer" @nudged="load" />
  </div>
</template>

<style scoped>
.controls {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--space-2);
  margin-bottom: var(--space-3);
}

.chips {
  max-width: 100%;
  overflow-x: auto;
}

.search {
  width: 220px;
  max-width: 100%;
}

.key-cell {
  display: inline-flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--space-1);
}

.tool-link {
  font-size: 12px;
  white-space: nowrap;
}

.badges {
  display: inline-flex;
  flex-wrap: wrap;
  gap: var(--space-1);
}

.daily {
  list-style: none;
  margin: 0;
  padding: 0;
}

.daily .pl-meter-row {
  grid-template-columns: minmax(70px, 120px) minmax(0, 1fr) 56px;
}

.day-issues {
  grid-column: 1 / -1;
}

.day-issues ul {
  list-style: none;
  margin: var(--space-1) 0 0;
  padding: 0;
}

.day-issue {
  display: grid;
  grid-template-columns: minmax(70px, 120px) minmax(0, 1fr) 56px;
  gap: var(--space-2);
  align-items: start;
  padding: var(--space-1) 0;
}

.day-summary {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--space-2);
}

.link {
  background: none;
  border: 0;
  padding: 0;
  cursor: pointer;
  text-align: left;
}

.right {
  text-align: right;
}

.facts {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(140px, 1fr));
  gap: var(--space-3);
}

.facts > div {
  display: grid;
  gap: var(--space-1);
  align-content: start;
}
</style>
