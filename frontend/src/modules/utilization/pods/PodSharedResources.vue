<script setup>
// Shared resources across PODs (change pod-utilization-prototype, task 5.1, spec work/pod-utilization "Shared
// resources"): everyone who sits in more than one POD, with their planned share, allocated hours, actual hours and
// variance in each POD, their total planned share and overall utilization. Overallocated means more than 100%
// planned; Overloaded means overall utilization above 100%. Every figure comes from podMetrics.sharedResources;
// this component only formats them. The default order is by name, never by utilization (design decision 9).
import { computed } from 'vue';
import { Badge, UtilizationMeter } from '@/kit/index.js';
import { PlCard, PlTable } from '@/ui/index.js';
import { hours, pct } from '../../work/presentation.js';
import { bandOf, sharedResources } from './podMetricsLegacy.js';

const props = defineProps({
  /** `{ pods, memberships, employees, period }` (podMetrics) */
  model: { type: Object, required: true },
});

const shared = computed(() => sharedResources(props.model));

// one column per POD that has a shared member, by POD name
const podColumns = computed(() => {
  const seen = new Map();

  for (const row of shared.value) {
    for (const p of row.pods) {
      seen.set(p.podId, p.name);
    }
  }

  return [...seen].map(([id, name]) => ({ id, name })).sort((a, b) => a.name.localeCompare(b.name));
});

const columns = computed(() => [
  // the role sits under the name, so the table fits a laptop-width card
  { key: 'name', label: 'Employee' },
  ...podColumns.value.map((p) => ({ key: `pod_${p.id}`, label: p.name, sortBy: `actual_${p.id}` })),
  { key: 'plannedText', label: 'Total planned', num: true, sortBy: 'totalAllocation' },
  { key: 'utilizationText', label: 'Overall utilization', sortBy: 'utilization' },
]);

/** Signed hours: "+6 h", "−11 h", "0 h". */
function signedHours(value) {
  if (value == null) {
    return '—';
  }

  if (value > 0) {
    return `+${hours(value)}`;
  }

  return value < 0 ? `−${hours(-value)}` : hours(0);
}

const rows = computed(() =>
  shared.value.map((r) => {
    const perPod = {};

    for (const p of r.pods) {
      perPod[`pod_${p.podId}`] = {
        planned: `${p.allocation}%`,
        allocated: hours(p.allocatedHours),
        actual: hours(p.actualHours),
        variance: signedHours(p.variance),
        varianceTone: p.variance > 0 ? 'over' : p.variance < 0 ? 'under' : '',
      };
      perPod[`actual_${p.podId}`] = p.actualHours;
    }

    return {
      ...r,
      ...perPod,
      id: r.employeeId,
      plannedText: `${r.totalAllocation}%`,
      utilizationText: pct(r.utilization),
      meter: r.utilization == null ? null : { value: Math.round(r.utilization), tone: bandOf(r.utilization).tone },
    };
  }),
);
</script>

<template>
  <PlCard
    title="Shared resources"
    subtitle="People in more than one POD: planned share and hours against the effort they gave each POD · sorted by name"
  >
    <template #actions><Badge text="Demo" tone="accent" /></template>
    <PlTable
      :columns="columns"
      :rows="rows"
      row-key="id"
      label="Shared resources across PODs"
      sortable
      empty-text="Nobody sits in more than one POD."
    >
      <template #cell-name="{ row }">
        <span class="who">
          <span class="pl-avatar" aria-hidden="true">{{ row.initials }}</span>
          <span class="stack tight">
            <span>{{ row.name }}</span>
            <span class="pl-caption">{{ row.role }}</span>
          </span>
        </span>
      </template>

      <template v-for="p in podColumns" :key="p.id" #[`cell-pod_${p.id}`]="{ row }">
        <span v-if="row[`pod_${p.id}`]" class="pod-cell" :data-pod="p.id">
          <span class="nowrap">
            <span class="pl-mono">{{ row[`pod_${p.id}`].planned }}</span>
            <span class="pl-caption"> · {{ row[`pod_${p.id}`].allocated }} plan</span>
          </span>
          <span class="nowrap">
            <span class="pl-mono">{{ row[`pod_${p.id}`].actual }}</span>
            <span class="pl-caption"> actual</span>
          </span>
          <span class="nowrap">
            <span class="pl-mono variance" :class="row[`pod_${p.id}`].varianceTone">{{ row[`pod_${p.id}`].variance }}</span>
            <span class="pl-caption"> vs plan</span>
          </span>
        </span>
        <span v-else class="pl-caption">—</span>
      </template>

      <template #cell-plannedText="{ row }">
        <span class="stack end">
          <span class="pl-mono">{{ row.plannedText }}</span>
          <Badge v-if="row.overallocated" text="Overallocated" tone="danger" />
        </span>
      </template>

      <template #cell-utilizationText="{ row }">
        <span class="stack">
          <span v-if="row.meter" class="meter-cell">
            <UtilizationMeter :label="`${row.name} overall utilization`" :value="row.meter.value" :band="row.meter.tone" />
          </span>
          <span v-else class="pl-caption">—</span>
          <Badge v-if="row.overloaded" text="Overloaded" tone="warn" />
        </span>
      </template>
    </PlTable>
  </PlCard>
</template>

<style scoped>
.who {
  display: inline-flex;
  align-items: center;
  gap: var(--space-2);
  white-space: nowrap;
}

.nowrap {
  white-space: nowrap;
}

.pod-cell {
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.variance.over {
  color: var(--warn-ink);
}

.variance.under {
  color: var(--ink-muted);
}

/* a flag sits under its figure, so the table fits a laptop-width card */
.stack {
  display: inline-flex;
  flex-direction: column;
  align-items: flex-start;
  gap: var(--space-1);
}

.stack.end {
  align-items: flex-end;
}

.stack.tight {
  gap: 0;
}

.meter-cell {
  display: block;
  min-width: 100px;
}

/* the meter's own label repeats the row's person, so it stays for screen readers only */
.meter-cell :deep(.pl-meter-row) {
  position: relative;
  grid-template-columns: minmax(60px, 1fr) 44px;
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
