<script setup>
// POD overview (change pod-utilization-prototype, task 11.1, spec work/pod-utilization "POD overview"): the minimum
// for the demo flow. A few KPIs, the POD comparison without FTE, capacity or utilization columns, the people
// available for more work (forecast below 60%, by name) and the unassigned tickets, each opening its capacity fit.
// Every figure comes from podMetrics over the Team utilization rows (`teamFor`); this component only formats them.
// Task 12.3 completes the KPIs and adds the Attention column.
import { computed } from 'vue';
import { Badge, StatTile } from '@/kit/index.js';
import { PlCard, PlKpiRow, PlTable } from '@/ui/index.js';
import { formatDate } from '@/ui/format.js';
import { band, delivered, hours, num, pct } from '../../work/presentation.js';
import { availableForMore, effortByOwner, headcount, podList, podRow, unassignedWork } from './podMetrics.js';

const props = defineProps({
  /** `{ pods, memberships, employees, team }` (podMetrics) */
  model: { type: Object, required: true },
  periodLabel: { type: String, default: '' },
  /** The live sprint's label, for the note outside it. */
  liveLabel: { type: String, default: '' },
});

const emit = defineEmits(['open', 'assign', 'live']);

const COLUMNS = [
  { key: 'name', label: 'POD' },
  { key: 'dedicated', label: 'Dedicated', num: true },
  { key: 'shared', label: 'Shared', num: true },
  { key: 'attributedText', label: 'Attributed effort', num: true, sortBy: 'attributed' },
  { key: 'deliveryText', label: 'Committed / completed', num: true, sortBy: 'committed' },
  { key: 'commitmentText', label: 'Completion', num: true, sortBy: 'commitment' },
  { key: 'remainingText', label: 'Remaining', num: true, sortBy: 'remainingHours' },
  { key: 'unassignedText', label: 'Unassigned', num: true, sortBy: 'unassignedHours' },
  { key: 'blocked', label: 'Blocked', num: true },
  { key: 'productionBugs', label: 'Production bugs', num: true },
];

const AVAILABLE_COLUMNS = [
  { key: 'name', label: 'Person' },
  { key: 'role', label: 'Role' },
  { key: 'podsText', label: 'PODs' },
  { key: 'forecast', label: 'Forecast', sortBy: 'utilization' },
  { key: 'freeText', label: 'Free', num: true, sortBy: 'freeHours' },
];

const UNASSIGNED_COLUMNS = [
  { key: 'key', label: 'Key' },
  { key: 'summary', label: 'Summary' },
  { key: 'pod', label: 'Owning POD' },
  { key: 'priority', label: 'Priority' },
  { key: 'dueText', label: 'Due', sortBy: 'dueDate' },
  { key: 'remaining', label: 'Remaining', num: true, sortBy: 'remainingHours' },
];

const people = computed(() => headcount(props.model));

const attributed = computed(() => {
  const e = effortByOwner(props.model);
  return Object.values(e.pods).reduce((s, h) => s + h, 0);
});

const available = computed(() => availableForMore(props.model));

const tickets = computed(() => unassignedWork(props.model));

const live = computed(() => available.value !== null);

const rows = computed(() =>
  podList(props.model).map((p) => {
    const r = podRow(props.model, p.podId);

    return {
      ...r,
      id: r.podId,
      attributedText: hours(r.attributed),
      deliveryText: `${delivered(r.committed, r)} / ${delivered(r.done, r)}`,
      commitmentText: pct(r.commitment),
      remainingText: hours(r.remainingHours),
      unassignedText: r.unassignedHours == null ? '—' : `${hours(r.unassignedHours)} · ${r.unassignedCount}`,
    };
  }),
);

const availableRows = computed(() =>
  (available.value ?? []).map((p) => ({
    ...p,
    id: p.employeeId,
    podsText: p.pods.length ? p.pods.map((x) => x.name).join(' · ') : 'No POD',
    freeText: hours(p.freeHours),
    tone: band(p.band).tone,
    bandLabel: band(p.band).label,
  })),
);

const ticketRows = computed(() =>
  (tickets.value ?? []).map((t) => ({
    ...t,
    pod: t.podName ?? 'Unmapped',
    dueText: t.dueDate ? formatDate(t.dueDate) : '—',
    remaining: t.estimated ? hours(t.remainingHours) : 'No estimate',
  })),
);
</script>

<template>
  <PlKpiRow :columns="4" label="PODs this period">
    <StatTile eyebrow="Active PODs" :value="num(people.activePods, 0)" :foot="`of ${model.pods.length} configured`" badge="Demo" badge-tone="accent" />
    <StatTile
      eyebrow="Unique members"
      :value="num(people.uniqueMembers, 0)"
      :foot="`${num(people.dedicated, 0)} dedicated · ${num(people.shared, 0)} shared · each person once`"
      badge="Demo"
      badge-tone="accent"
    />
    <StatTile eyebrow="Attributed effort" :value="num(attributed)" unit="h" foot="hours on items the PODs own" badge="Demo" badge-tone="accent" />
    <StatTile
      eyebrow="Available for more work"
      :value="live ? num(available.length, 0) : '—'"
      :foot="live ? 'forecast below 60% · live sprint' : 'live sprint only'"
      badge="Demo"
      badge-tone="accent"
    />
    <StatTile
      eyebrow="Unassigned items"
      :value="tickets ? num(tickets.length, 0) : '—'"
      :foot="tickets ? `${hours(tickets.reduce((s, t) => s + t.remainingHours, 0))} remaining` : 'live or planned sprint only'"
      badge="Demo"
      badge-tone="accent"
    />
  </PlKpiRow>

  <PlCard title="POD comparison" :subtitle="`${periodLabel} · sorted by POD name · click a POD to open it`">
    <template #actions><Badge text="Demo" tone="accent" /></template>
    <PlTable
      :columns="COLUMNS"
      :rows="rows"
      row-key="id"
      label="PODs"
      sortable
      clickable
      empty-text="No POD is configured. Use Manage PODs to add one."
      @row-click="emit('open', $event.id)"
    >
      <template #cell-name="{ row }">
        <span class="pod-name">
          {{ row.name }}
          <Badge v-if="!row.active" text="Inactive" />
        </span>
      </template>
    </PlTable>
    <p class="pl-caption">
      Effort, completion and remaining work describe the POD’s items. They are not a utilization of the POD: utilization
      belongs to people, and a Shared person has one forecast across every POD.
    </p>
  </PlCard>

  <p v-if="!live" class="pl-note live-note">
    Forecast and capacity fit are shown for the live sprint<template v-if="liveLabel"> ({{ liveLabel }})</template>.
    <button v-if="liveLabel" type="button" class="pl-btn pl-btn-sm" @click="emit('live')">Open {{ liveLabel }}</button>
  </p>

  <div v-if="live || tickets" class="pod-grid">
    <PlCard v-if="live" title="Available for more work" subtitle="Forecast below 60%, not onboarding · sorted by name · free capacity, not performance">
      <template #actions><Badge text="Demo" tone="accent" /></template>
      <PlTable
        :columns="AVAILABLE_COLUMNS"
        :rows="availableRows"
        row-key="id"
        label="People available for more work"
        sortable
        empty-text="Nobody's forecast is below 60%."
      >
        <template #cell-name="{ row }"><span class="nowrap">{{ row.name }}</span></template>
        <template #cell-forecast="{ row }">
          <Badge :text="`${num(row.utilization, 0)}% · ${row.bandLabel}`" :tone="row.tone" />
        </template>
      </PlTable>
    </PlCard>

    <PlCard v-if="tickets" title="Unassigned work" subtitle="Open tickets with no assignee · click a ticket for its capacity fit">
      <template #actions><Badge text="Demo" tone="accent" /></template>
      <PlTable
        :columns="UNASSIGNED_COLUMNS"
        :rows="ticketRows"
        row-key="key"
        label="Unassigned work"
        sortable
        clickable
        empty-text="Every open ticket has an assignee."
        @row-click="emit('assign', $event.key)"
      >
        <template #cell-key="{ row }"><span class="pl-key nowrap">{{ row.key }}</span></template>
        <template #cell-remaining="{ row }">
          <Badge v-if="!row.estimated" text="No estimate" tone="accent" />
          <span v-else class="pl-mono">{{ row.remaining }}</span>
        </template>
      </PlTable>
    </PlCard>
  </div>
</template>

<style scoped>
.pod-name,
.nowrap {
  display: inline-flex;
  align-items: center;
  gap: var(--space-2);
  white-space: nowrap;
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

.live-note {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--space-3);
}
</style>
