<script setup>
// One POD's detail (change pod-utilization-prototype, tasks 4.2, 8.3 and 11.3, design decisions 2, 3, 6, 7 and 11;
// spec work/pod-utilization "POD detail" and "Member utilization and forecast"). Its KPIs; Member utilization &
// forecast (People's daily heatmap rows and live table figures for its members, plus role, membership, effort here and
// elsewhere and free hours); the per-POD rebalance suggestion; its unassigned (or upcoming) tickets; the effort
// distribution and contribution matrix; status, work items, phase bottlenecks, blocked and stale work, and quality.
// Every figure comes from the Team utilization rows (`teamFor`) through podMetrics; this component only formats them.
// People are listed by name, never ranked, and no POD utilization is shown (a person has one forecast in every POD).
import { computed, reactive, ref, watch } from 'vue';
import { Badge, StatTile, statusTone, TeamHeatmap, UtilizationMeter } from '@/kit/index.js';
import { PlAlert, PlCard, PlField, PlKpiRow, PlTable } from '@/ui/index.js';
import { formatDate } from '@/ui/format.js';
import { band, hours, initials, num, pct, val } from '../../work/presentation.js';
import BuildPie from '../../pull_requests/BuildPie.vue';
import PhaseBottlenecksCard from '../PhaseBottlenecksCard.vue';
import { dayTip, forecastTip } from '../heatmapPresentation.js';
import { ITEM_TYPES, ROLES, STATUSES } from './podMock.js';
import {
  bottlenecks,
  contributionMatrix,
  effortDistribution,
  memberHeatmap,
  memberIds,
  membersBySprint,
  memberTable,
  podEffort,
  podItems,
  podOpenWork,
  podRow,
  quality,
  staleBlocked,
  statusDistribution,
} from './podMetrics.js';
import { podRebalance, RULES } from './podTeamAdapter.js';
import PodItemDrawer from './PodItemDrawer.vue';
import PodMemberDrawer from './PodMemberDrawer.vue';

const props = defineProps({
  /** `{ pods, memberships, employees, team }` (podMetrics) */
  model: { type: Object, required: true },
  pod: { type: Object, required: true },
  periodLabel: { type: String, default: '' },
  /** The live sprint's label, for the note outside it. */
  liveLabel: { type: String, default: '' },
});

const emit = defineEmits(['back', 'assign', 'live']);

// People's legend (TeamUtilizationView): the band names only, their limits are rules
const LEGEND = [
  { band: 'info', label: 'Under' },
  { band: 'ok', label: 'Healthy' },
  { band: 'accent', label: 'At capacity' },
  { band: 'warn', label: 'Over' },
  { band: 'danger', label: 'Critical' },
  { label: 'Leave, visit, training or not joined yet' },
];

const HISTORY_LEGEND = [...LEGEND.slice(0, 5), { label: 'Leave, visit or not joined yet' }];

const LIVE_MEMBER_COLUMNS = [
  { key: 'person', label: 'Member', sortBy: 'name' },
  { key: 'role', label: 'Role' },
  { key: 'membership', label: 'Membership' },
  { key: 'open', label: 'Open', num: true },
  { key: 'stale', label: 'Stale', sortBy: 'staleCount' },
  { key: 'overdue', label: 'Overdue', sortBy: 'overdueCount' },
  { key: 'work', label: 'Work', num: true, sortBy: 'workDays' },
  { key: 'capacity', label: 'Capacity', num: true, sortBy: 'capacityDays' },
  { key: 'utilization', label: 'Forecast', sortBy: 'utilizationValue' },
  { key: 'free', label: 'Free', num: true, sortBy: 'freeHours' },
  { key: 'here', label: 'Effort here', num: true, sortBy: 'effortHere' },
  { key: 'elsewhere', label: 'Effort elsewhere', num: true, sortBy: 'effortElsewhere' },
];

const ITEM_COLUMNS = [
  { key: 'key', label: 'Key' },
  { key: 'title', label: 'Title' },
  { key: 'type', label: 'Type' },
  { key: 'status', label: 'Status' },
  { key: 'assignee', label: 'Assignee' },
  { key: 'committedText', label: 'Committed' },
  { key: 'remainingText', label: 'Remaining', num: true, sortBy: 'remainingHours' },
];

const TICKET_COLUMNS = [
  { key: 'key', label: 'Key' },
  { key: 'summary', label: 'Summary' },
  { key: 'priority', label: 'Priority' },
  { key: 'dueText', label: 'Due', sortBy: 'dueDate' },
  { key: 'remaining', label: 'Remaining', num: true, sortBy: 'remainingHours' },
];

const BLOCKED_COLUMNS = [
  { key: 'key', label: 'Key' },
  { key: 'assignee', label: 'Assignee' },
  { key: 'blockedReason', label: 'Reason' },
  { key: 'blockedText', label: 'Blocked', num: true },
];

const STALE_COLUMNS = [
  { key: 'key', label: 'Key' },
  { key: 'status', label: 'Status' },
  { key: 'assignee', label: 'Assignee' },
  { key: 'idleText', label: 'Idle', num: true },
];

const BUG_COLUMNS = [
  { key: 'key', label: 'Key' },
  { key: 'severity', label: 'Severity' },
  { key: 'status', label: 'Status' },
  { key: 'assignee', label: 'Assignee' },
];

const KIND_TONES = { Dedicated: 'ok', Shared: 'brand', Unassigned: '' };

function itemTone(status) {
  return status === 'Blocked' ? 'danger' : statusTone(status);
}

// People's meter scale (TeamUtilizationView.meterWidth)
function meterWidth(value) {
  return `${(Math.min(Math.max(value, 0), 140) / 140) * 100}%`;
}

const layout = computed(() => props.model.team?.internal?.layout ?? 'closed');

const live = computed(() => layout.value === 'live');

const planned = computed(() => layout.value === 'planned');

const employees = computed(() => new Map(props.model.employees.map((e) => [e.id, e])));

// ---- KPIs

const figures = computed(() => podRow(props.model, props.pod.id));

const effort = computed(() => podEffort(props.model, props.pod.id));

const effortFoot = computed(() => {
  const e = effort.value;
  return `${hours(e.dedicated)} dedicated · ${hours(e.shared)} shared · ${hours(e.nonMember)} non-members`;
});

// ---- Member utilization & forecast

const members = computed(() => memberTable(props.model, props.pod.id));

const memberRows = computed(() =>
  members.value.map((m) => {
    const p = m.person ?? {};
    const b = band(p.band);
    const utilization = val(p.utilization);

    return {
      id: m.employeeId,
      name: m.name,
      person: m.name,
      initials: initials(m.name),
      role: m.role,
      kind: m.kind,
      contributor: m.contributor,
      membership: m.contributor ? 'Contributor' : m.kind,
      open: num(p.open, 0),
      staleCount: val(p.stale) ?? 0,
      overdueCount: val(p.overdue) ?? 0,
      workDays: val(p.work),
      capacityDays: val(p.capacity),
      work: p.work == null ? '—' : `${num(p.work)} d`,
      capacity: p.capacity == null ? '—' : `${num(p.capacity, 0)} d`,
      utilizationValue: utilization,
      band: b,
      onboarding: !!p.onboarding,
      freeHours: m.freeHours,
      free: m.freeHours == null ? '—' : hours(m.freeHours),
      effortHere: m.effortHere,
      effortElsewhere: m.effortElsewhere,
      here: hours(m.effortHere),
      elsewhere: hours(m.effortElsewhere),
    };
  }),
);

const memberColumns = computed(() => {
  if (live.value) {
    return LIVE_MEMBER_COLUMNS;
  }

  return [
    ...LIVE_MEMBER_COLUMNS.slice(0, 3),
    { key: 'utilization', label: planned.value ? 'Planned load' : 'Period utilization', sortBy: 'utilizationValue' },
    ...(planned.value ? [{ key: 'free', label: 'Free', num: true, sortBy: 'freeHours' }] : []),
    ...LIVE_MEMBER_COLUMNS.slice(-2),
  ];
});

const memberFilters = reactive({ role: '', membership: '', band: '' });

const ROLE_OPTIONS = ROLES.map((r) => ({ value: r, label: r }));
const MEMBERSHIP_OPTIONS = ['Dedicated', 'Shared', 'Contributor'].map((m) => ({ value: m, label: m }));
const BAND_OPTIONS = LEGEND.slice(0, 5).map((b) => ({ value: b.label, label: b.label }));

const memberFiltered = computed(() => !!(memberFilters.role || memberFilters.membership || memberFilters.band));

function clearMemberFilters() {
  memberFilters.role = '';
  memberFilters.membership = '';
  memberFilters.band = '';
}

const shownMembers = computed(() =>
  memberRows.value.filter(
    (m) =>
      (!memberFilters.role || m.role === memberFilters.role) &&
      (!memberFilters.membership || m.membership === memberFilters.membership) &&
      (!memberFilters.band || (!m.onboarding && m.band.label === memberFilters.band)),
  ),
);

const memberCount = computed(() => memberRows.value.filter((m) => !m.contributor).length);

// People's heatmap rows for the members and contributors, with People's tooltips (TeamUtilizationView.cellTip)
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
  const h = memberHeatmap(props.model, props.pod.id);

  if (!h || !h.days.length) {
    return null;
  }

  const contributors = new Set(members.value.filter((m) => m.contributor).map((m) => m.employeeId));

  return {
    days: h.days.map((d) => `${formatDate(d).split(' ')[0]}${live.value && d === h.today ? ' ●' : ''}`),
    rows: h.rows.map((r) => ({
      id: r.id,
      name: contributors.has(r.id) ? `${r.name} (contributor)` : r.name,
      initials: initials(r.name),
      cells: (r.cells ?? []).map((c) =>
        c.label ? { label: c.label } : { value: num(c.value, 0), band: band(c.band).tone, tip: cellTip(c, r) },
      ),
      avg: r.onboarding ? '—' : 'avg' in r ? (r.avg == null ? '—' : pct(r.avg)) : pct(r.now),
    })),
  };
});

const heatmapCaption = computed(() =>
  live.value
    ? 'People’s daily utilization for this POD’s members · before today: issues in progress and worklogs · today onward: remaining ÷ capacity left, across every POD · hover a day for its issues'
    : 'People’s daily utilization for this POD’s members · issues in progress and worklogs per working day, across every POD · hover a day for its issues',
);

const bySprint = computed(() =>
  membersBySprint(props.model, props.pod.id).map((x) => ({
    period: x.period,
    label: `${x.short}${x.live ? ' · forecast' : ''}`,
    value: val(x.utilization) ?? 0,
    tone: band(x.band).tone || 'ok',
  })),
);

// the per-POD rebalance suggestion over the members' live rows (no skills, no Jira link)
const suggestion = computed(() => podRebalance(props.model.team, memberIds(props.model, props.pod.id), RULES));

// ---- unassigned (live) or upcoming (planned sprint) tickets

const openWork = computed(() => podOpenWork(props.model, props.pod.id));

const ticketRows = computed(() => {
  const items = new Map(podItems(props.model, props.pod.id).map((it) => [it.key, it]));

  return (openWork.value?.unassigned ?? []).map((t) => {
    const it = items.get(t.key);

    return {
      ...t,
      priority: it?.priority ?? '—',
      dueDate: it?.dueDate ?? null,
      dueText: it?.dueDate ? formatDate(it.dueDate) : '—',
      remaining: t.estimated ? hours(t.remainingHours) : 'No estimate',
    };
  });
});

// ---- effort distribution and contribution matrix (kept)

// a share of the POD's effort per work type, never a utilization: no capacity is allocated per work type
const distribution = computed(() => effortDistribution(props.model, props.pod.id));

// the donut's parts in work type order: a work type keeps its colour slot whatever its hours (categorical, not bands)
const distributionSlices = computed(() =>
  distribution.value.types.map((t, i) => ({ key: t.key, label: t.label, count: t.hours, slot: i })),
);

const matrix = computed(() => contributionMatrix(props.model, props.pod.id));

const matrixColumns = computed(() => [
  { key: 'role', label: 'Primary role', sortable: false },
  ...matrix.value.workTypes.map((w) => ({ key: w.key, label: w.label, num: true, sortable: false })),
  { key: 'total', label: 'Total', num: true, sortable: false },
]);

/** Hours of a matrix cell: an empty cell reads "—", so real cross-role work stands out. */
function cellHours(value) {
  return value ? hours(value) : '—';
}

// one row per primary role, then the column totals, which are the effort distribution
const matrixRows = computed(() => [
  ...matrix.value.rows.map((r) => ({
    id: r.role,
    role: r.role,
    ...Object.fromEntries(matrix.value.workTypes.map((w) => [w.key, cellHours(r.cells[w.key])])),
    total: cellHours(r.total),
  })),
  {
    id: 'all',
    role: 'All roles',
    isTotal: true,
    ...Object.fromEntries(matrix.value.workTypes.map((w) => [w.key, cellHours(matrix.value.totals[w.key])])),
    total: hours(matrix.value.total),
  },
]);

// ---- status, bottlenecks, blocked and stale, quality

const statuses = computed(() => statusDistribution(props.model, props.pod.id));

const card = computed(() => bottlenecks(props.model, props.pod.id, `${props.periodLabel} · Demo`));

const stuck = computed(() => {
  const sb = staleBlocked(props.model, props.pod.id);

  return {
    blocked: sb.blocked.map((r) => ({ ...r, assignee: r.assignee ?? 'Unassigned', blockedText: `${num(r.blockedDays, 0)} d` })),
    stale: sb.stale.map((r) => ({ ...r, assignee: r.assignee ?? 'Unassigned', idleText: `${num(r.idleDays, 0)} d` })),
  };
});

const bugs = computed(() => {
  const q = quality(props.model, props.pod.id);

  return { ...q, items: q.items.map((i) => ({ ...i, assignee: i.assignee ?? 'Unassigned' })) };
});

// ---- work item filters

const filters = reactive({ status: '', type: '', assignee: '' });

const filtered = computed(() => !!(filters.status || filters.type || filters.assignee));

function clearFilters() {
  filters.status = '';
  filters.type = '';
  filters.assignee = '';
}

const items = computed(() =>
  podItems(props.model, props.pod.id)
    .map((i) => ({
      ...i,
      assignee: employees.value.get(i.assigneeId)?.name ?? 'Unassigned',
      committedText: i.committed ? 'Yes' : 'No',
      remainingText: i.status === 'Done' ? '0 h' : i.estimated === false ? 'No estimate' : hours(i.remainingHours),
    }))
    .sort((a, b) => a.key.localeCompare(b.key, undefined, { numeric: true })),
);

const STATUS_OPTIONS = STATUSES.map((s) => ({ value: s, label: s }));
const TYPE_OPTIONS = ITEM_TYPES.map((t) => ({ value: t, label: t }));

const assigneeOptions = computed(() =>
  [...new Set(items.value.map((i) => i.assigneeId).filter(Boolean))]
    .map((id) => ({ value: id, label: employees.value.get(id)?.name ?? id }))
    .sort((a, b) => a.label.localeCompare(b.label)),
);

const shownItems = computed(() =>
  items.value.filter(
    (i) =>
      (!filters.status || i.status === filters.status) &&
      (!filters.type || i.type === filters.type) &&
      (!filters.assignee || i.assigneeId === filters.assignee),
  ),
);

const itemsCard = ref(null);

function showStatus(status) {
  clearFilters();
  filters.status = status;
  itemsCard.value?.$el?.scrollIntoView?.({ behavior: 'smooth', block: 'start' });
}

// ---- member and item drawers

const memberId = ref(null);

// the member drawer to reopen when an item opened from it closes (one drawer at a time, as in People)
const memberReturn = ref(null);

const openKey = ref(null);

function openMember(id) {
  memberId.value = id;
}

function openMemberCell({ id }) {
  openMember(id);
}

function openItemFromMember(key) {
  memberReturn.value = memberId.value;
  memberId.value = null;
  openKey.value = key;
}

function itemClosed() {
  openKey.value = null;

  if (memberReturn.value) {
    memberId.value = memberReturn.value;
    memberReturn.value = null;
  }
}

watch(
  () => props.pod.id,
  () => {
    clearFilters();
    clearMemberFilters();
    openKey.value = null;
    memberId.value = null;
    memberReturn.value = null;
  },
);
</script>

<template>
  <div class="detail-bar">
    <button type="button" class="pl-btn pl-btn-sm" @click="emit('back')"><span aria-hidden="true">←</span> Back to PODs</button>
    <span class="pl-caption">{{ pod.code }} · {{ periodLabel }}</span>
    <Badge v-if="pod.active === false" text="Inactive" />
  </div>

  <PlKpiRow :columns="5" :label="`${pod.name} this period`">
    <StatTile eyebrow="Dedicated members" :value="num(figures.dedicated, 0)" foot="in this POD only" badge="Demo" badge-tone="accent" />
    <StatTile eyebrow="Shared members" :value="num(figures.shared, 0)" foot="also in other PODs" badge="Demo" badge-tone="accent" />
    <StatTile eyebrow="Attributed effort" :value="num(figures.attributed)" unit="h" :foot="effortFoot" badge="Demo" badge-tone="accent" />
    <StatTile
      eyebrow="Remaining work"
      :value="figures.remainingHours == null ? '—' : num(figures.remainingHours)"
      :unit="figures.remainingHours == null ? '' : 'h'"
      :foot="figures.remainingHours == null ? 'live or planned sprint only' : `assigned open issues · ${hours(figures.unassignedHours)} unassigned`"
      badge="Demo"
      badge-tone="accent"
    />
    <StatTile
      eyebrow="Unestimated"
      :value="figures.unestimated == null ? '—' : num(figures.unestimated, 0)"
      :foot="figures.unestimated == null ? 'live or planned sprint only' : 'open items counted as 0 h'"
      :badge="figures.unestimated ? 'Check' : 'Demo'"
      badge-tone="accent"
    />
  </PlKpiRow>

  <PlAlert v-if="suggestion" badge="Suggestion" tone="accent">
    {{ suggestion.text }} Advisory only: RM or the POD lead decides, and nothing changes in Jira.
  </PlAlert>

  <p v-if="!live" class="pl-note live-note">
    Forecast and capacity fit are shown for the live sprint<template v-if="liveLabel"> ({{ liveLabel }})</template>.
    <button v-if="liveLabel" type="button" class="pl-btn pl-btn-sm" @click="emit('live')">Open {{ liveLabel }}</button>
  </p>

  <section class="member-section" :aria-label="`Member utilization and forecast of ${pod.name}`">
    <h2 class="pl-h2">Member utilization &amp; forecast</h2>

    <div v-if="heatmap && heatmap.rows.length" class="heat-scroll" role="region" :aria-label="`Daily utilization of ${pod.name}’s members`" tabindex="0">
      <TeamHeatmap
        title="Daily utilization · Demo"
        :caption="heatmapCaption"
        :days="heatmap.days"
        :rows="heatmap.rows"
        :legend="live ? LEGEND : HISTORY_LEGEND"
        interactive-cells
        :show-avg="!live"
        @select="openMember"
        @cell="openMemberCell"
      />
    </div>

    <PlCard v-if="bySprint.length" title="Members’ utilization by sprint" subtitle="The members’ load across all their work, as People shows a release · not the POD’s utilization">
      <template #actions><Badge text="Demo" tone="accent" /></template>
      <div v-for="x in bySprint" :key="x.period" class="sprint-row">
        <UtilizationMeter :label="x.label" :value="x.value" :band="x.tone" />
      </div>
    </PlCard>

    <PlCard
      title="Members"
      :subtitle="`${memberCount} members, by name · ${live ? 'one forecast per person, the same in every POD' : 'their Team utilization rows'} · click a member for their forecast and contribution`"
    >
      <template #actions><Badge text="Demo" tone="accent" /></template>
      <div class="filters">
        <PlField v-model="memberFilters.role" type="select" label="Role" placeholder="All roles" :options="ROLE_OPTIONS" />
        <PlField v-model="memberFilters.membership" type="select" label="Membership" placeholder="All" :options="MEMBERSHIP_OPTIONS" />
        <PlField v-model="memberFilters.band" type="select" label="Band" placeholder="All bands" :options="BAND_OPTIONS" />
        <button type="button" class="pl-btn pl-btn-sm clear" :disabled="!memberFiltered" @click="clearMemberFilters">Clear</button>
      </div>
      <PlTable
        :columns="memberColumns"
        :rows="shownMembers"
        row-key="id"
        :label="`Members of ${pod.name}`"
        sortable
        clickable
        :empty-text="memberRows.length ? 'No member matches these filters.' : 'This POD has no members. Use Manage PODs to add some.'"
        @row-click="openMember($event.id)"
      >
        <template #cell-person="{ row }">
          <span class="who"><span class="pl-avatar" aria-hidden="true">{{ row.initials }}</span>{{ row.person }}</span>
        </template>
        <template #cell-membership="{ row }">
          <Badge v-if="row.contributor" text="Contributor" tone="info" />
          <Badge v-else :text="row.kind" :tone="KIND_TONES[row.kind]" />
        </template>
        <template #cell-stale="{ row }">
          <Badge :text="row.staleCount ? `${row.staleCount} stale` : 'Fresh'" :tone="row.staleCount ? 'accent' : 'ok'" />
        </template>
        <template #cell-overdue="{ row }">
          <Badge v-if="row.overdueCount" :text="`${row.overdueCount} overdue`" tone="danger" />
          <span v-else class="pl-caption">—</span>
        </template>
        <template #cell-utilization="{ row }">
          <span v-if="row.onboarding" class="meter-cell"><Badge text="Onboarding" tone="info" /></span>
          <span v-else-if="row.utilizationValue == null" class="pl-caption">—</span>
          <span v-else class="meter-cell">
            <span class="pl-meter" aria-hidden="true">
              <span class="pl-meter-fill" :class="row.band.tone && row.band.tone !== 'ok' ? `is-${row.band.tone}` : ''" :style="{ width: meterWidth(row.utilizationValue) }" />
            </span>
            <Badge :text="`${num(row.utilizationValue, 0)}%`" :tone="row.band.tone" />
          </span>
        </template>
      </PlTable>
      <p class="pl-caption">
        Issue counts and hours show load, not productivity or performance. Role is context only. A contributor logged effort on
        this POD’s items without being a member: their effort counts here, and they add no member.
      </p>
    </PlCard>
  </section>

  <PlCard
    v-if="openWork"
    :title="planned ? 'Upcoming unassigned work' : 'Unassigned work'"
    :subtitle="`${ticketRows.length} open tickets with no assignee · ${hours(openWork.unassignedHours)}${planned ? ' · judged on the planned load' : ''} · click a ticket for its capacity fit`"
  >
    <template #actions><Badge text="Demo" tone="accent" /></template>
    <PlTable
      :columns="TICKET_COLUMNS"
      :rows="ticketRows"
      row-key="key"
      :label="`Unassigned work of ${pod.name}`"
      sortable
      clickable
      empty-text="Every open ticket of this POD has an assignee."
      @row-click="emit('assign', $event.key)"
    >
      <template #cell-key="{ row }"><span class="pl-key nowrap">{{ row.key }}</span></template>
      <template #cell-remaining="{ row }">
        <Badge v-if="!row.estimated" text="No estimate" tone="accent" />
        <span v-else class="pl-mono">{{ row.remaining }}</span>
      </template>
    </PlTable>
  </PlCard>

  <div class="pod-grid">
    <PlCard title="POD effort distribution" :subtitle="`${hours(distribution.total)} of effort on ${pod.name}’s items, by type of work · share of effort, not utilization`">
      <template #actions><Badge text="Demo" tone="accent" /></template>
      <BuildPie
        :items="distributionSlices"
        :label="`Effort of ${pod.name} by work type`"
        unit="of effort"
        :format="hours"
        shares
        empty-text="No effort on this POD's items in this period."
      />
    </PlCard>

    <PlCard title="Work item status" :subtitle="`${items.length} items owned by ${pod.name} · click a status to filter the items`">
      <template #actions><Badge text="Demo" tone="accent" /></template>
      <ul class="status-list">
        <li v-for="x in statuses" :key="x.status">
          <button type="button" class="status-btn" @click="showStatus(x.status)">
            <Badge :text="x.status" :tone="itemTone(x.status)" />
            <span class="pl-meter" aria-hidden="true"><span class="pl-meter-fill" :style="{ width: `${x.share ?? 0}%` }" /></span>
            <span class="pl-mono">{{ x.count }}</span>
            <span class="pl-mono pl-caption">{{ pct(x.share) }}</span>
            <span class="pl-sr-only">: show the {{ x.status }} items</span>
          </button>
        </li>
      </ul>
    </PlCard>
  </div>

  <PlCard
    title="Cross-functional contribution"
    subtitle="Effort hours by contributors’ primary role and the work they did · where effort went, not a target or a score"
  >
    <template #actions><Badge text="Demo" tone="accent" /></template>
    <PlTable
      class="matrix"
      :columns="matrixColumns"
      :rows="matrixRows"
      row-key="id"
      :label="`Cross-functional contribution to ${pod.name}`"
      empty-text="No effort on this POD's items in this period."
    >
      <template #cell-role="{ row }">
        <strong v-if="row.isTotal">{{ row.role }}</strong>
        <span v-else>{{ row.role }}</span>
      </template>
    </PlTable>
    <p class="pl-caption">
      A primary role is a person’s core expertise, not a limit on their work. Effort from non-members counts under their role.
    </p>
  </PlCard>

  <PlCard ref="itemsCard" title="Work items" :subtitle="`${shownItems.length} of ${items.length} items · click an item for its detail`">
    <template #actions><Badge text="Demo" tone="accent" /></template>
    <div class="filters">
      <PlField v-model="filters.status" type="select" label="Status" placeholder="All statuses" :options="STATUS_OPTIONS" />
      <PlField v-model="filters.type" type="select" label="Type" placeholder="All types" :options="TYPE_OPTIONS" />
      <PlField v-model="filters.assignee" type="select" label="Assignee" placeholder="Everyone" :options="assigneeOptions" />
      <button type="button" class="pl-btn pl-btn-sm clear" :disabled="!filtered" @click="clearFilters">Clear</button>
    </div>
    <PlTable
      :columns="ITEM_COLUMNS"
      :rows="shownItems"
      row-key="key"
      :label="`Work items of ${pod.name}`"
      sortable
      clickable
      empty-text="No item matches these filters."
      @row-click="openKey = $event.key"
    >
      <template #cell-key="{ row }"><span class="pl-key nowrap">{{ row.key }}</span></template>
      <template #cell-status="{ row }"><Badge :text="row.status" :tone="itemTone(row.status)" /></template>
      <template #cell-type="{ row }">
        <span class="nowrap">{{ row.type }}<Badge v-if="row.environment === 'Production'" text="Prod" tone="danger" class="prod" /></span>
      </template>
    </PlTable>
  </PlCard>

  <PhaseBottlenecksCard :card="card" @open="openKey = $event">
    <template #actions><Badge text="Demo" tone="accent" /></template>
  </PhaseBottlenecksCard>

  <div class="pod-grid">
    <PlCard title="Blocked" :subtitle="`${stuck.blocked.length} blocked · longest first`">
      <template #actions><Badge text="Demo" tone="accent" /></template>
      <PlTable
        :columns="BLOCKED_COLUMNS"
        :rows="stuck.blocked"
        row-key="key"
        :label="`Blocked items of ${pod.name}`"
        clickable
        empty-text="Nothing is blocked."
        @row-click="openKey = $event.key"
      >
        <template #cell-key="{ row }"><span class="pl-key nowrap">{{ row.key }}</span></template>
      </PlTable>
    </PlCard>

    <PlCard title="Stale" :subtitle="`${stuck.stale.length} open items idle more than ${RULES.staleDays} days (Team utilization’s rule) · longest first`">
      <template #actions><Badge text="Demo" tone="accent" /></template>
      <PlTable
        :columns="STALE_COLUMNS"
        :rows="stuck.stale"
        row-key="key"
        :label="`Stale items of ${pod.name}`"
        clickable
        empty-text="No open item is stale."
        @row-click="openKey = $event.key"
      >
        <template #cell-key="{ row }"><span class="pl-key nowrap">{{ row.key }}</span></template>
        <template #cell-status="{ row }"><Badge :text="row.status" :tone="itemTone(row.status)" /></template>
      </PlTable>
    </PlCard>
  </div>

  <PlCard title="Quality" :subtitle="`${num(bugs.bugs, 0)} bugs · ${num(bugs.productionBugs, 0)} from production`">
    <template #actions><Badge text="Demo" tone="accent" /></template>
    <div class="severity">
      <span v-for="(count, severity) in bugs.bySeverity" :key="severity" class="severity-item">
        <span class="pl-eyebrow">{{ severity }}</span>
        <span class="pl-mono">{{ count }}</span>
      </span>
    </div>
    <PlTable
      :columns="BUG_COLUMNS"
      :rows="bugs.items"
      row-key="key"
      :label="`Production bugs of ${pod.name}`"
      clickable
      empty-text="No production bug in this period."
      @row-click="openKey = $event.key"
    >
      <template #cell-key="{ row }"><span class="pl-key nowrap">{{ row.key }}</span></template>
      <template #cell-status="{ row }"><Badge :text="row.status" :tone="itemTone(row.status)" /></template>
    </PlTable>
  </PlCard>

  <PodMemberDrawer :employee-id="memberId" :model="model" :pod-id="pod.id" @close="memberId = null" @item="openItemFromMember" />
  <PodItemDrawer :item-key="openKey" :model="model" @close="itemClosed" />
</template>

<style scoped>
.detail-bar {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--space-3);
}

.pod-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(min(100%, 440px), 1fr));
  gap: var(--space-4);
  min-width: 0;
}

.pod-grid > * {
  min-width: 0;
}

/* the work type names wrap in the matrix header, so the table fits a laptop-width card */
.matrix :deep(th) {
  white-space: normal;
  vertical-align: bottom;
}

.matrix :deep(td) {
  white-space: nowrap;
}

.matrix :deep(td),
.matrix :deep(th) {
  padding-left: var(--space-3);
  padding-right: var(--space-3);
}

.status-list {
  display: grid;
  gap: var(--space-1);
  margin: 0;
  padding: 0;
  list-style: none;
}

.status-btn {
  all: unset;
  box-sizing: border-box;
  display: grid;
  grid-template-columns: 120px minmax(60px, 1fr) 40px 48px;
  align-items: center;
  gap: var(--space-3);
  width: 100%;
  padding: var(--space-1) var(--space-2);
  border-radius: var(--radius-sm);
  cursor: pointer;
}

.status-btn:hover {
  background: var(--surface-sunken);
}

.status-btn:focus-visible {
  outline: 2px solid var(--focus);
  outline-offset: 2px;
}

.status-btn .pl-mono {
  text-align: right;
}

.who {
  display: inline-flex;
  align-items: center;
  gap: var(--space-2);
  white-space: nowrap;
}

.nowrap {
  white-space: nowrap;
}

.prod {
  margin-left: var(--space-2);
}

.meter-cell {
  display: flex;
  align-items: center;
  gap: var(--space-2);
  min-width: 160px;
}

.meter-cell .pl-meter {
  flex: 1 1 80px;
}

.member-section {
  display: grid;
  gap: var(--space-4);
  min-width: 0;
}

.member-section > * {
  min-width: 0;
}

.member-section > h2 {
  margin: 0;
}

.live-note {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--space-3);
}

.sprint-row {
  display: block;
  width: 100%;
}

.heat-scroll {
  max-width: 100%;
  overflow-x: auto;
}

.heat-scroll :deep(.rows) {
  min-width: 860px;
}

.filters {
  display: flex;
  flex-wrap: wrap;
  align-items: flex-end;
  gap: var(--space-3);
  margin-bottom: var(--space-3);
}

.filters > .pl-field {
  flex: 1 1 160px;
}

.clear {
  margin-bottom: var(--space-1);
}

.severity {
  display: flex;
  flex-wrap: wrap;
  gap: var(--space-4);
  margin-bottom: var(--space-3);
}

.severity-item {
  display: grid;
  gap: var(--space-1);
}
</style>
