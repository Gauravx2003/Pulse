<script setup>
// Mock work item detail (change pod-utilization-prototype, task 4.3, spec work/pod-utilization "Item detail"):
// status, assignee, effort by contributor, phase days and the blocked reason of one mock item. Opened from the work
// item, blocked, stale and bottleneck rows of a POD. Mock keys are not Jira issues, so there is no link out.
import { computed } from 'vue';
import { Badge, statusTone } from '@/kit/index.js';
import { PlDrawer, PlTable } from '@/ui/index.js';
import { hours, num } from '../../work/presentation.js';

const props = defineProps({
  /** The item key to show; null keeps the drawer closed. */
  itemKey: { type: String, default: null },
  /** `{ pods, memberships, employees, team }` (podMetrics) */
  model: { type: Object, required: true },
});

const emit = defineEmits(['close']);

const PHASES = [
  { key: 'dev', label: 'Dev' },
  { key: 'review', label: 'Review' },
  { key: 'qa', label: 'QA' },
  { key: 'blocked', label: 'Blocked' },
];

const EFFORT_COLUMNS = [
  { key: 'name', label: 'Contributor' },
  { key: 'role', label: 'Role' },
  { key: 'member', label: 'POD member' },
  { key: 'hours', label: 'Effort', num: true },
];

const employees = computed(() => new Map(props.model.employees.map((e) => [e.id, e])));

// the mock period behind the Team utilization response
const period = computed(() => props.model.team?.internal?.period ?? { items: [], effort: [] });

const item = computed(() => (props.itemKey ? period.value.items.find((i) => i.key === props.itemKey) ?? null : null));

// the POD whose Owning POD value the item carries (ignoring case); none for Unmapped work (transition, see 12.4)
const owner = computed(() => {
  const value = String(item.value?.owningPod ?? '').trim().toLowerCase();

  return value ? props.model.pods.find((p) => p.owningPodValue.trim().toLowerCase() === value) ?? null : null;
});

const podName = computed(() => owner.value?.name ?? 'Unmapped');

const assignee = computed(() => employees.value.get(item.value?.assigneeId)?.name ?? 'Unassigned');

// effort by contributor on this item, largest first, with whether they are a member of the owning POD
const contributors = computed(() => {
  if (!item.value) {
    return [];
  }

  const members = new Set(props.model.memberships.filter((m) => m.podId === owner.value?.id).map((m) => m.employeeId));
  const byEmployee = new Map();

  for (const e of period.value.effort) {
    if (e.itemKey === item.value.key) {
      byEmployee.set(e.employeeId, (byEmployee.get(e.employeeId) ?? 0) + e.hours);
    }
  }

  return [...byEmployee]
    .map(([id, total]) => ({
      id,
      name: employees.value.get(id)?.name ?? id,
      role: employees.value.get(id)?.role ?? '',
      member: members.has(id) ? 'Yes' : 'No',
      total,
      hours: hours(total),
    }))
    .sort((a, b) => b.total - a.total || a.name.localeCompare(b.name));
});

const totalEffort = computed(() => contributors.value.reduce((s, c) => s + c.total, 0));

const phases = computed(() => PHASES.map((p) => ({ ...p, days: item.value?.phaseDays?.[p.key] ?? 0 })));
</script>

<template>
  <PlDrawer :open="!!item" :title="item?.key ?? ''" :eyebrow="`${podName} · Demo item`" @close="emit('close')">
    <template v-if="item">
      <p class="summary">{{ item.title }}</p>
      <div class="badges">
        <Badge :text="item.status" :tone="item.blocked ? 'danger' : statusTone(item.status)" />
        <Badge :text="item.type" />
        <Badge v-if="item.environment === 'Production'" :text="`Production bug · ${item.severity}`" tone="danger" />
        <Badge v-if="item.committed" text="Committed" tone="info" />
        <Badge text="Demo" tone="accent" />
      </div>

      <dl class="facts">
        <dt>Owning POD</dt>
        <dd>{{ podName }}</dd>
        <dt>Assignee</dt>
        <dd>{{ assignee }}</dd>
        <dt>Story points</dt>
        <dd class="pl-mono">{{ num(item.storyPoints, 0) }}</dd>
        <dt>Estimate</dt>
        <dd class="pl-mono">{{ hours(item.estimateHours) }}</dd>
        <dt>Remaining</dt>
        <dd class="pl-mono">{{ item.status === 'Done' ? '0 h' : hours(item.remainingHours) }}</dd>
        <dt>Idle</dt>
        <dd class="pl-mono">{{ num(item.idleDays, 0) }} d</dd>
      </dl>

      <template v-if="item.blocked">
        <h3 class="pl-eyebrow">Blocked reason</h3>
        <p>{{ item.blockedReason ?? '—' }}</p>
      </template>

      <h3 class="pl-eyebrow">Phase days</h3>
      <dl class="facts">
        <template v-for="p in phases" :key="p.key">
          <dt>{{ p.label }}</dt>
          <dd class="pl-mono">{{ num(p.days) }} d</dd>
        </template>
      </dl>

      <h3 class="pl-eyebrow">Effort by contributor · {{ hours(totalEffort) }}</h3>
      <PlTable
        :columns="EFFORT_COLUMNS"
        :rows="contributors"
        row-key="id"
        :label="`Effort on ${item.key} by contributor`"
        empty-text="Nobody logged effort on this item in the period."
      />
      <p class="pl-caption">Mock item: the key is not a Jira issue, so there is no link out.</p>
    </template>
  </PlDrawer>
</template>

<style scoped>
.summary {
  margin: 0;
}

.badges {
  display: flex;
  flex-wrap: wrap;
  gap: var(--space-2);
}

.facts {
  display: grid;
  grid-template-columns: max-content 1fr;
  gap: var(--space-1) var(--space-4);
  margin: 0;
}

.facts dt {
  color: var(--ink-muted);
}

.facts dd {
  margin: 0;
}
</style>
