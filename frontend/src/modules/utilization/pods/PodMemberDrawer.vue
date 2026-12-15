<script setup>
// One person's drill-down from a POD (change pod-utilization-prototype, task 11.4, design decisions 3 and 11; spec
// work/pod-utilization "Member drill-down"). People's forecast breakdown (the same formula lines and issue columns,
// from heatmapPresentation.js), each open issue's owning POD, the excluded days and the unestimated note; then their
// completed items, their contribution by POD and by activity (descriptive), and the tickets they contributed to without
// being the assignee, listed apart. One person, one forecast: the drawer reads the same in every POD.
import { computed } from 'vue';
import { Badge, statusTone } from '@/kit/index.js';
import { PlDrawer, PlTable } from '@/ui/index.js';
import { formatDate } from '@/ui/format.js';
import { band, hours, num, pct, statusLabel, statusTitle, val } from '../../work/presentation.js';
import { excludedNote, FORECAST_ISSUE_COLUMNS, forecastLines } from '../heatmapPresentation.js';
import { memberDetail } from './podMetrics.js';
import { unestimatedNote } from './podTeamAdapter.js';

const props = defineProps({
  /** The person to show; null keeps the drawer closed. */
  employeeId: { type: String, default: null },
  /** `{ pods, memberships, employees, team }` (podMetrics) */
  model: { type: Object, default: null },
  /** The POD the drawer was opened from, to mark its rows. */
  podId: { type: String, default: null },
});

const emit = defineEmits(['close', 'item']);

// People's forecast issue columns, plus the owning POD of each issue
const ISSUE_COLUMNS = [...FORECAST_ISSUE_COLUMNS.slice(0, 1), { key: 'pod', label: 'Owning POD' }, ...FORECAST_ISSUE_COLUMNS.slice(1)];

const BY_POD_COLUMNS = [
  { key: 'name', label: 'Owning POD' },
  { key: 'issues', label: 'Issues', num: true },
  { key: 'hoursText', label: 'Remaining', num: true },
];

const COMPLETED_COLUMNS = [
  { key: 'key', label: 'Key' },
  { key: 'title', label: 'Title' },
  { key: 'type', label: 'Type' },
  { key: 'pod', label: 'Owning POD' },
];

const CONTRIBUTION_COLUMNS = [
  { key: 'name', label: 'Owning POD' },
  { key: 'hoursText', label: 'Issue hours', num: true },
];

const ACTIVITY_COLUMNS = [
  { key: 'label', label: 'Work type' },
  { key: 'hoursText', label: 'Effort', num: true },
  { key: 'shareText', label: 'Share of effort', num: true },
];

const CONTRIBUTED_COLUMNS = [
  { key: 'key', label: 'Key' },
  { key: 'title', label: 'Title' },
  { key: 'status', label: 'Status' },
  { key: 'assignee', label: 'Assignee' },
  { key: 'pod', label: 'Owning POD' },
  { key: 'hoursText', label: 'Their effort', num: true },
];

const detail = computed(() => (props.employeeId && props.model ? memberDetail(props.model, props.employeeId) : null));

const forecast = computed(() => detail.value?.forecast ?? null);

const title = computed(() => {
  const d = detail.value;

  if (!d) {
    return '';
  }

  return forecast.value ? `${d.name} · Forecast · ${num(forecast.value.util, 0)}%` : d.name;
});

const eyebrow = computed(() => {
  const d = detail.value;

  if (!d) {
    return '';
  }

  const pods = d.pods.length ? d.pods.map((p) => p.name).join(' · ') : 'No POD';

  return `${d.role ?? ''} · ${d.kind} · ${pods} · Demo`;
});

const personBand = computed(() => band(detail.value?.person?.band));

const issueRows = computed(() =>
  (detail.value?.forecastIssues ?? []).map((i, n) => ({
    id: `${i.key}-${n}`,
    key: i.key,
    summary: i.summary ?? '',
    pod: i.podName ?? 'Unmapped',
    here: i.podId === props.podId,
    simulated: !!i.simulated,
    status: val(i.status),
    statusLabel: statusLabel(i),
    statusTitle: statusTitle(i),
    due: i.dueDate ? formatDate(i.dueDate) : '—',
    hours: hours(i.remainingHours),
  })),
);

const byPodRows = computed(() => (detail.value?.byPod ?? []).map((r) => ({ ...r, id: r.podId ?? 'unmapped', hoursText: hours(r.hours) })));

const completedRows = computed(() => (detail.value?.completed ?? []).map((r) => ({ ...r, pod: r.podName ?? 'Unmapped' })));

const contributionRows = computed(() =>
  (detail.value?.contributionByPod ?? []).map((r) => ({ ...r, id: r.podId ?? 'unmapped', hoursText: hours(r.hours) })),
);

const activityRows = computed(() =>
  (detail.value?.contributionByActivity ?? []).map((r) => ({ ...r, id: r.key, hoursText: hours(r.hours), shareText: pct(r.share) })),
);

const contributedRows = computed(() =>
  (detail.value?.contributedNotAssigned ?? []).map((r) => ({ ...r, assignee: r.assignee ?? 'Unassigned', pod: r.podName ?? 'Unmapped', hoursText: hours(r.hours) })),
);

const note = computed(() => (detail.value?.unestimated ? unestimatedNote(detail.value.unestimated) : ''));
</script>

<template>
  <PlDrawer wide :open="!!detail" :eyebrow="eyebrow" :title="title" @close="emit('close')">
    <!-- one block child: the drawer body is a scrolling flex column, which would shrink each table's scroll area -->
    <div v-if="detail" class="member-body">
      <h3 class="pl-h3">Live forecast</h3>
      <template v-if="forecast">
        <div class="formula" aria-label="Calculation">
          <p v-for="line in forecastLines(forecast)" :key="line" class="pl-mono">{{ line }}</p>
        </div>
        <p class="badges">
          <Badge v-if="personBand.label" :text="personBand.label" :tone="personBand.tone" />
          <Badge v-if="detail.kind === 'Shared'" text="One forecast across every POD" tone="brand" />
        </p>
        <p v-if="excludedNote(forecast)" class="pl-caption">{{ excludedNote(forecast) }}.</p>
        <p v-if="note" class="pl-caption unestimated" data-testid="unestimated-note">{{ note }}</p>
        <p class="pl-caption">
          The open issues of the sprint, most remaining first, in every POD. Done issues, and issues waiting on someone else
          (Waiting, Blocked, In QA), add nothing. Click an issue to open it.
        </p>
        <PlTable
          :columns="ISSUE_COLUMNS"
          :rows="issueRows"
          row-key="id"
          label="Open issues behind the forecast"
          clickable
          empty-text="No open issues."
          @row-click="emit('item', $event.key)"
        >
          <template #cell-key="{ row }"><span class="pl-key nowrap">{{ row.key }}</span></template>
          <template #cell-pod="{ row }">
            <span class="nowrap">
              {{ row.pod }}
              <Badge v-if="row.simulated" text="Simulated" tone="accent" />
            </span>
          </template>
          <template #cell-status="{ row }">
            <Badge v-if="row.status" :text="row.statusLabel" :tone="statusTone(row.status)" :title="row.statusTitle || undefined" />
          </template>
        </PlTable>
        <PlTable
          :columns="BY_POD_COLUMNS"
          :rows="byPodRows"
          row-key="id"
          label="Remaining hours by owning POD"
          empty-text="No open issues."
        />
      </template>
      <p v-else-if="detail.person?.onboarding" class="pl-caption">On an onboarding plan: no forecast, as in People.</p>
      <p v-else class="pl-caption">The forecast is shown for the live sprint only.</p>

      <h3 class="pl-h3">Contribution this period</h3>
      <p class="pl-caption">Where their logged hours went. A description of the work, not a target or a score.</p>
      <div class="pair">
        <PlTable
          :columns="CONTRIBUTION_COLUMNS"
          :rows="contributionRows"
          row-key="id"
          label="Contribution by owning POD"
          empty-text="No issue hours in this period."
        />
        <PlTable
          :columns="ACTIVITY_COLUMNS"
          :rows="activityRows"
          row-key="id"
          label="Contribution by work type"
          empty-text="No effort in this period."
        />
      </div>

      <h3 class="pl-h3">Contributed, not assigned</h3>
      <p class="pl-caption">Tickets they logged effort on while someone else, or no one, is the assignee. Not counted as their open issues.</p>
      <PlTable
        :columns="CONTRIBUTED_COLUMNS"
        :rows="contributedRows"
        row-key="key"
        label="Contributed to without being the assignee"
        clickable
        empty-text="None in this period."
        @row-click="emit('item', $event.key)"
      >
        <template #cell-key="{ row }"><span class="pl-key nowrap">{{ row.key }}</span></template>
        <template #cell-status="{ row }"><Badge :text="row.status" :tone="statusTone(row.status)" /></template>
      </PlTable>

      <h3 class="pl-h3">Completed this period</h3>
      <PlTable
        :columns="COMPLETED_COLUMNS"
        :rows="completedRows"
        row-key="key"
        label="Completed items"
        clickable
        empty-text="No item completed in this period."
        @row-click="emit('item', $event.key)"
      >
        <template #cell-key="{ row }"><span class="pl-key nowrap">{{ row.key }}</span></template>
      </PlTable>
    </div>
  </PlDrawer>
</template>

<style scoped>
.member-body {
  display: grid;
  gap: var(--space-3);
  min-width: 0;
}

.member-body > * {
  min-width: 0;
  margin: 0;
}

.formula {
  display: grid;
  gap: var(--space-1);
  padding: var(--space-3);
  border-radius: var(--radius-md);
  background: var(--surface-sunken);
}

.formula p {
  margin: 0;
}

.badges {
  display: flex;
  flex-wrap: wrap;
  gap: var(--space-2);
}

.pair {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(min(100%, 260px), 1fr));
  gap: var(--space-3);
}

.pair > * {
  min-width: 0;
}

.nowrap {
  display: inline-flex;
  align-items: center;
  gap: var(--space-2);
  white-space: nowrap;
}

h3.pl-h3:not(:first-child) {
  margin-top: var(--space-3);
}
</style>
