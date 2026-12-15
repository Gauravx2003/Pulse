<script setup>
// Phase bottlenecks card (change phase-dwell-time-tracker task 3.2, spec work/team-utilization "Phase bottlenecks
// card"): the average working days per phase of the issues done in the period that have status history, and the
// open issues stalled longest in review or QA now. Every number comes from `phaseBottlenecks` of
// GET /utilization/team; a stalled row opens the Issue drawer. Colours are the design-system tone tokens of the
// drawer's phase bar.
import { computed } from 'vue';
import { Badge } from '@/kit/index.js';
import { PlCard, PlTable } from '@/ui/index.js';
import { initials, num, val } from '../work/presentation.js';

const props = defineProps({
  /** `phaseBottlenecks` of GET /utilization/team: { period: { short }, averages: { n, phases }, stalled: { items, total } } */
  card: { type: Object, required: true },
});

const emit = defineEmits(['open']);

const PHASES = [
  { key: 'dev', label: 'Dev' },
  { key: 'review', label: 'Review' },
  { key: 'qa', label: 'QA' },
  { key: 'blocked', label: 'Blocked' },
];

const PHASE_NAMES = { dev: 'Dev', review: 'Review', qa: 'QA', blocked: 'Blocked' };

const COLUMNS = [
  { key: 'key', label: 'Key' },
  { key: 'assignee', label: 'Assignee' },
  { key: 'phase', label: 'Phase' },
  { key: 'days', label: 'Waiting', num: true },
];

const n = computed(() => val(props.card.averages?.n) ?? 0);

// Blocked shows only when there is any, as on the drawer's bar
const averages = computed(() => {
  const phases = props.card.averages?.phases ?? {};
  const rows = PHASES.map((p) => ({ ...p, days: val(phases[p.key]?.days) ?? 0 })).filter((p) => p.key !== 'blocked' || p.days > 0);
  const longest = Math.max(...rows.map((r) => r.days), 0);

  return rows.map((r) => ({ ...r, width: longest > 0 ? `${(r.days / longest) * 100}%` : '0%' }));
});

const averagesLabel = computed(() =>
  `Average working days per issue done, over ${n.value} ${n.value === 1 ? 'issue' : 'issues'}: ${averages.value
    .map((a) => `${a.label} ${num(a.days)} days`)
    .join(', ')}`,
);

const stalledRows = computed(() =>
  (props.card.stalled?.items ?? []).map((i) => ({
    key: i.key,
    summary: val(i.summary) ?? '',
    assignee: val(i.assignee) ?? '—',
    initials: initials(val(i.assignee) ?? ''),
    phase: PHASE_NAMES[i.phase] ?? i.phase,
    flag: i.flag,
    days: `${num(i.days)} d`,
    tone: i.severity === 'High' ? 'danger' : 'warn',
  })),
);

const more = computed(() => Math.max((val(props.card.stalled?.total) ?? 0) - stalledRows.value.length, 0));
</script>

<template>
  <PlCard
    :title="`Phase bottlenecks · ${card.period?.short ?? ''}`"
    subtitle="Working days per phase of the issues done · issues waiting on review or QA now"
  >
    <!-- optional, for the PODs prototype's Demo badge; People passes none, so its card is unchanged -->
    <template v-if="$slots.actions" #actions><slot name="actions" /></template>
    <h3 class="pl-eyebrow">Average time per phase</h3>
    <p v-if="!n" class="pl-caption">No status history in this period</p>
    <template v-else>
      <div class="averages" role="img" :aria-label="averagesLabel">
        <div v-for="a in averages" :key="a.key" class="avg-row" aria-hidden="true">
          <span class="avg-label">{{ a.label }}</span>
          <span class="track"><span class="fill" :class="`is-${a.key}`" :style="{ width: a.width }" /></span>
          <span class="avg-value">{{ num(a.days) }} d</span>
        </div>
      </div>
      <p class="pl-caption">Based on {{ num(n, 0) }} {{ n === 1 ? 'issue' : 'issues' }} done with status history</p>
    </template>

    <h3 class="pl-eyebrow stalled-title">Stalled now</h3>
    <PlTable
      :columns="COLUMNS"
      :rows="stalledRows"
      row-key="key"
      label="Issues stalled in review or QA"
      clickable
      empty-text="No issue is waiting on review or QA."
      @row-click="emit('open', $event.key)"
    >
      <template #cell-key="{ row }">
        <span class="pl-key">{{ row.key }}</span>
      </template>
      <template #cell-assignee="{ row }">
        <span class="who"><span class="pl-avatar" aria-hidden="true">{{ row.initials }}</span>{{ row.assignee }}</span>
      </template>
      <template #cell-phase="{ row }">
        <Badge :text="row.flag" :tone="row.tone" />
      </template>
    </PlTable>
    <p v-if="more" class="pl-caption">+{{ more }} more</p>
  </PlCard>
</template>

<style scoped>
.averages {
  display: grid;
  gap: var(--space-2);
  margin-bottom: var(--space-2);
}

.avg-row {
  display: grid;
  grid-template-columns: 64px minmax(0, 1fr) 56px;
  align-items: center;
  gap: var(--space-2);
}

.avg-value {
  text-align: right;
  font-variant-numeric: tabular-nums;
}

.track {
  display: block;
  height: 8px;
  border-radius: var(--radius-sm);
  background: var(--surface-sunken);
  overflow: hidden;
}

.fill {
  display: block;
  height: 100%;
  border-radius: inherit;
}

.fill.is-dev {
  background: var(--brand);
}

.fill.is-review {
  background: var(--info);
}

.fill.is-qa {
  background: var(--warn);
}

.fill.is-blocked {
  background: var(--border-strong);
}

.stalled-title {
  margin-top: var(--space-4);
}

.who {
  display: inline-flex;
  align-items: center;
  gap: var(--space-2);
  white-space: nowrap;
}
</style>
