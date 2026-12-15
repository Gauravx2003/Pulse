<script setup>
// POD overview (change pod-utilization-prototype, task 4.1, spec work/pod-utilization "POD overview"): seven KPIs
// over the active PODs and the sortable POD comparison. Every figure comes from podMetrics (`overview`,
// `podSummaries`); this component only formats them. The default order is by POD name, never by utilization.
import { computed } from 'vue';
import { Badge, StatTile, UtilizationMeter } from '@/kit/index.js';
import { PlCard, PlKpiRow, PlTable } from '@/ui/index.js';
import { hours, num, pct } from '../../work/presentation.js';
import { bandOf, overview, podSummaries } from './podMetricsLegacy.js';

const props = defineProps({
  /** `{ pods, memberships, employees, period }` (podMetrics) */
  model: { type: Object, required: true },
  periodLabel: { type: String, default: '' },
});

const emit = defineEmits(['open']);

const COLUMNS = [
  { key: 'name', label: 'POD' },
  { key: 'members', label: 'Members', num: true },
  { key: 'fte', label: 'Effective FTE', num: true },
  { key: 'capacityText', label: 'Capacity', num: true, sortBy: 'capacity' },
  { key: 'effortText', label: 'Effort', num: true, sortBy: 'effort' },
  { key: 'utilization', label: 'Utilization', sortBy: 'utilization' },
  { key: 'delivery', label: 'Committed / completed', num: true, sortBy: 'committed' },
  { key: 'completionText', label: 'Completion', num: true, sortBy: 'completion' },
  { key: 'blocked', label: 'Blocked', num: true },
  { key: 'remainingText', label: 'Remaining', num: true, sortBy: 'remaining' },
  { key: 'productionBugs', label: 'Production bugs', num: true },
];

const kpis = computed(() => overview(props.model));

const utilizationBand = computed(() => bandOf(kpis.value.utilization));

const rows = computed(() =>
  podSummaries(props.model).map((s) => ({
    ...s,
    id: s.podId,
    fte: num(s.fte, 2),
    capacityText: hours(s.capacity),
    effortText: hours(s.effort),
    delivery: `${s.committed} / ${s.completed}`,
    completionText: pct(s.completion),
    remainingText: hours(s.remaining),
    meter: s.utilization == null ? null : { value: Math.round(s.utilization), tone: bandOf(s.utilization).tone },
  })),
);
</script>

<template>
  <PlKpiRow :columns="4" label="PODs this period">
    <StatTile eyebrow="Active PODs" :value="num(kpis.activePods, 0)" :foot="`of ${model.pods.length} configured`" badge="Demo" badge-tone="accent" />
    <StatTile eyebrow="Unique members" :value="num(kpis.uniqueMembers, 0)" foot="each person counted once" badge="Demo" badge-tone="accent" />
    <StatTile eyebrow="Effective FTE" :value="num(kpis.fte, 2)" foot="Σ allocation shares" badge="Demo" badge-tone="accent" />
    <StatTile eyebrow="Allocated capacity" :value="num(kpis.capacity)" unit="h" foot="available hours × allocation" badge="Demo" badge-tone="accent" />
    <StatTile eyebrow="Consumed effort" :value="num(kpis.effort)" unit="h" foot="on items the PODs own" badge="Demo" badge-tone="accent" />
    <StatTile
      eyebrow="Overall utilization"
      :value="pct(kpis.utilization)"
      foot="Σ effort ÷ Σ capacity"
      :badge="utilizationBand ? `${utilizationBand.label} · Demo` : 'Demo'"
      :badge-tone="utilizationBand?.tone ?? 'accent'"
    />
    <StatTile
      eyebrow="Delivery completion"
      :value="pct(kpis.completion)"
      :foot="`${num(kpis.completed, 0)} of ${num(kpis.committed, 0)} committed done`"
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
      <template #cell-utilization="{ row }">
        <span v-if="row.meter" class="meter-cell">
          <UtilizationMeter :label="`${row.name} utilization`" :value="row.meter.value" :band="row.meter.tone" />
        </span>
        <span v-else class="pl-caption">—</span>
      </template>
    </PlTable>
  </PlCard>
</template>

<style scoped>
.pod-name {
  display: inline-flex;
  align-items: center;
  gap: var(--space-2);
  white-space: nowrap;
}

.meter-cell {
  display: block;
  min-width: 180px;
}

/* the meter's own label repeats the row's POD, so it stays for screen readers only */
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
</style>
