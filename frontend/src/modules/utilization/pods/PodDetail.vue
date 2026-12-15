<script setup>
// One POD's detail (change pod-utilization-prototype, tasks 4.2 and 8.3, spec work/pod-utilization "POD detail"):
// the collective summary KPIs, the POD effort distribution by work type, the cross-functional contribution matrix,
// members, the member heatmap, the status distribution, the
// filterable work items, phase bottlenecks, blocked and stale work, quality and the members shared with other PODs.
// Every figure comes from podMetrics; this component only formats them. People are listed by name, never ranked by
// utilization, and no one's mix of work types, score or target is shown (design decision 11).
import { computed, reactive, ref, watch } from 'vue';
import { Badge, StatTile, statusTone, TeamHeatmap, UtilizationMeter } from '@/kit/index.js';
import { PlCard, PlField, PlKpiRow, PlTable } from '@/ui/index.js';
import { hours, num, pct } from '../../work/presentation.js';
import BuildPie from '../../pull_requests/BuildPie.vue';
import PhaseBottlenecksCard from '../PhaseBottlenecksCard.vue';
import { ITEM_TYPES, STATUSES } from './podMock.js';
import {
  bandOf,
  bottlenecks,
  DEMO_BANDS,
  contributionMatrix,
  effortDistribution,
  heatmapRows,
  memberRows,
  podSummary,
  quality,
  STALE_DAYS,
  staleBlocked,
  statusDistribution,
} from './podMetricsLegacy.js';
import PodItemDrawer from './PodItemDrawer.vue';

const props = defineProps({
  /** `{ pods, memberships, employees, period }` (podMetrics) */
  model: { type: Object, required: true },
  pod: { type: Object, required: true },
  periodLabel: { type: String, default: '' },
});

defineEmits(['back']);

const LEGEND = [...DEMO_BANDS.map((b) => ({ band: b.tone, label: b.label })), { label: 'Leave' }];

const MEMBER_COLUMNS = [
  { key: 'name', label: 'Member' },
  { key: 'role', label: 'Role' },
  { key: 'allocationText', label: 'Allocation', num: true, sortBy: 'allocation' },
  { key: 'availableText', label: 'Available', num: true, sortBy: 'available' },
  { key: 'capacityText', label: 'Capacity', num: true, sortBy: 'capacity' },
  { key: 'effortText', label: 'Effort', num: true, sortBy: 'effort' },
  { key: 'utilization', label: 'Utilization', sortBy: 'utilization' },
  { key: 'otherPods', label: 'Other PODs', num: true },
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

const SHARED_COLUMNS = [
  { key: 'name', label: 'Member' },
  { key: 'role', label: 'Role' },
  { key: 'here', label: 'This POD', num: true },
  { key: 'others', label: 'Other PODs' },
  { key: 'totalText', label: 'Total planned', num: true, sortBy: 'total' },
];

function itemTone(status) {
  return status === 'Blocked' ? 'danger' : statusTone(status);
}

function meterOf(utilization) {
  return utilization == null ? null : { value: Math.round(utilization), tone: bandOf(utilization).tone };
}

const employees = computed(() => new Map(props.model.employees.map((e) => [e.id, e])));

const summary = computed(() => podSummary(props.model, props.pod.id));

const summaryBand = computed(() => bandOf(summary.value.utilization));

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

const members = computed(() =>
  memberRows(props.model, props.pod.id).map((m) => ({
    ...m,
    id: m.employeeId,
    allocationText: `${m.allocation}%`,
    availableText: hours(m.available),
    capacityText: hours(m.capacity),
    effortText: hours(m.effort),
    meter: meterOf(m.utilization),
  })),
);

const heatmap = computed(() => heatmapRows(props.model, props.pod.id));

const heatmapCaption = computed(() =>
  props.model.period.kind === 'release'
    ? 'Effort on this POD’s items ÷ (daily hours × allocation), one column per week · a week fully on leave reads Leave · click a member for their items'
    : 'Effort on this POD’s items ÷ (daily hours × allocation), one column per working day · click a member for their items',
);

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

// members who also sit in other PODs, with their allocation there and their total planned share
const shared = computed(() => {
  const pods = new Map(props.model.pods.map((p) => [p.id, p]));

  return members.value
    .filter((m) => m.otherPods > 0)
    .map((m) => {
      const others = props.model.memberships.filter((x) => x.employeeId === m.employeeId && x.podId !== props.pod.id);
      // transition (task 9): memberships carry no allocation; 11.3 replaces this card
      const total = m.allocation + others.reduce((s, x) => s + (x.allocation ?? 100), 0);

      return {
        id: m.employeeId,
        name: m.name,
        initials: m.initials,
        role: m.role,
        here: `${m.allocation}%`,
        others: others
          .map((x) => `${pods.get(x.podId)?.name ?? x.podId} ${x.allocation ?? 100}%`)
          .sort()
          .join(' · '),
        total,
        totalText: `${total}%`,
      };
    });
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
  props.model.period.items
    .filter((i) => String(i.owningPod ?? '').toLowerCase() === props.pod.owningPodValue.toLowerCase())
    .map((i) => ({
      ...i,
      assignee: employees.value.get(i.assigneeId)?.name ?? 'Unassigned',
      committedText: i.committed ? 'Yes' : 'No',
      remainingText: i.status === 'Done' ? '0 h' : hours(i.remainingHours),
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

function showAssignee(id) {
  clearFilters();
  filters.assignee = id;
  itemsCard.value?.$el?.scrollIntoView?.({ behavior: 'smooth', block: 'start' });
}

// ---- item drawer

const openKey = ref(null);

watch(
  () => props.pod.id,
  () => {
    clearFilters();
    openKey.value = null;
  },
);
</script>

<template>
  <div class="detail-bar">
    <button type="button" class="pl-btn pl-btn-sm" @click="$emit('back')"><span aria-hidden="true">←</span> Back to PODs</button>
    <span class="pl-caption">{{ pod.code }} · {{ periodLabel }}</span>
    <Badge v-if="pod.active === false" text="Inactive" />
  </div>

  <PlKpiRow :columns="4" :label="`${pod.name} this period`">
    <StatTile eyebrow="Members" :value="num(summary.members, 0)" :foot="`${num(summary.fte, 2)} effective FTE`" badge="Demo" badge-tone="accent" />
    <StatTile eyebrow="Allocated capacity" :value="num(summary.capacity)" unit="h" foot="available hours × allocation" badge="Demo" badge-tone="accent" />
    <StatTile
      eyebrow="Consumed effort"
      :value="num(summary.effort)"
      unit="h"
      :foot="summary.nonMemberEffort ? `${hours(summary.nonMemberEffort)} from non-members` : 'all from members'"
      badge="Demo"
      badge-tone="accent"
    />
    <StatTile
      eyebrow="Utilization"
      :value="pct(summary.utilization)"
      foot="effort ÷ capacity"
      :badge="summaryBand ? `${summaryBand.label} · Demo` : 'Demo'"
      :badge-tone="summaryBand?.tone ?? 'accent'"
    />
    <StatTile
      eyebrow="Completion"
      :value="pct(summary.completion)"
      :foot="`${num(summary.completed, 0)} of ${num(summary.committed, 0)} committed done`"
      badge="Demo"
      badge-tone="accent"
    />
    <StatTile eyebrow="Blocked" :value="num(summary.blocked, 0)" :foot="`of ${num(summary.items, 0)} items`" badge="Demo" badge-tone="accent" />
    <StatTile eyebrow="Remaining workload" :value="num(summary.remaining)" unit="h" foot="items not Done" badge="Demo" badge-tone="accent" />
    <StatTile eyebrow="Production bugs" :value="num(summary.productionBugs, 0)" :foot="`${num(bugs.openProductionBugs, 0)} still open`" badge="Demo" badge-tone="accent" />
  </PlKpiRow>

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

    <PlCard title="Work item status" :subtitle="`${num(summary.items, 0)} items owned by ${pod.name} · click a status to filter the items`">
      <template #actions><Badge text="Demo" tone="accent" /></template>
      <ul class="status-list">
        <li v-for="s in statuses" :key="s.status">
          <button type="button" class="status-btn" @click="showStatus(s.status)">
            <Badge :text="s.status" :tone="itemTone(s.status)" />
            <span class="pl-meter" aria-hidden="true"><span class="pl-meter-fill" :style="{ width: `${s.share ?? 0}%` }" /></span>
            <span class="pl-mono">{{ s.count }}</span>
            <span class="pl-mono pl-caption">{{ pct(s.share) }}</span>
            <span class="pl-sr-only">: show the {{ s.status }} items</span>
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

  <PlCard title="Members" subtitle="Sorted by name · utilization shows load against allocation, not performance">
    <template #actions><Badge text="Demo" tone="accent" /></template>
    <PlTable
      :columns="MEMBER_COLUMNS"
      :rows="members"
      row-key="id"
      :label="`Members of ${pod.name}`"
      sortable
      clickable
      empty-text="This POD has no members. Use Manage PODs to add some."
      @row-click="showAssignee($event.id)"
    >
      <template #cell-name="{ row }">
        <span class="who"><span class="pl-avatar" aria-hidden="true">{{ row.initials }}</span>{{ row.name }}</span>
      </template>
      <template #cell-utilization="{ row }">
        <span v-if="row.meter" class="meter-cell">
          <UtilizationMeter :label="`${row.name} utilization`" :value="row.meter.value" :band="row.meter.tone" />
        </span>
        <span v-else class="pl-caption">—</span>
      </template>
      <template #cell-otherPods="{ row }">
        <span class="pl-mono">{{ row.otherPods || '—' }}</span>
      </template>
    </PlTable>
    <p v-if="summary.nonMemberEffort" class="pl-caption">
      {{ hours(summary.nonMemberEffort) }} of effort on this POD’s items came from people who are not members: it counts toward the POD’s
      effort, and adds no capacity.
    </p>
  </PlCard>

  <div v-if="heatmap.rows.length" class="heat-scroll" role="region" :aria-label="`Member heatmap of ${pod.name}`" tabindex="0">
    <TeamHeatmap
      title="Member heatmap · Demo"
      :caption="heatmapCaption"
      :days="heatmap.days"
      :rows="heatmap.rows"
      :legend="LEGEND"
      @select="showAssignee"
    />
  </div>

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

    <PlCard title="Stale" :subtitle="`${stuck.stale.length} open items idle ${STALE_DAYS} days or more · longest first`">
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

  <div class="pod-grid">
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

    <PlCard title="Shared members" subtitle="Members who also plan time for other PODs · sorted by name">
      <template #actions><Badge text="Demo" tone="accent" /></template>
      <PlTable
        :columns="SHARED_COLUMNS"
        :rows="shared"
        row-key="id"
        :label="`Members of ${pod.name} shared with other PODs`"
        empty-text="No member of this POD sits in another POD."
      >
        <template #cell-name="{ row }">
          <span class="who"><span class="pl-avatar" aria-hidden="true">{{ row.initials }}</span>{{ row.name }}</span>
        </template>
        <template #cell-totalText="{ row }">
          <span class="nowrap">
            <span class="pl-mono">{{ row.totalText }}</span>
            <Badge v-if="row.total > 100" text="Overallocated" tone="danger" class="prod" />
          </span>
        </template>
      </PlTable>
    </PlCard>
  </div>

  <PodItemDrawer :item-key="openKey" :model="model" @close="openKey = null" />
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
  display: block;
  min-width: 180px;
}

/* the meter's own label repeats the row's person, so it stays for screen readers only */
.meter-cell :deep(.pl-meter-row) {
  position: relative;
  grid-template-columns: minmax(100px, 1fr) 48px;
  padding: 0;
}

.meter-cell :deep(.pl-meter-row > span:first-child) {
  position: absolute;
  width: 1px;
  height: 1px;
  overflow: hidden;
  clip: rect(0 0 0 0);
  white-space: nowrap;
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
