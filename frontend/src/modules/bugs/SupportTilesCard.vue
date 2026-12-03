<template>
  <PlCard :title="title" :subtitle="subtitle">
    <div class="filters">
      <PlTabs :model-value="modelValue" :tabs="tabs" label="Tickets behind the Support tiles" @update:model-value="emit('update:modelValue', $event)" />
    </div>
    <p v-if="!shown.length" class="pl-caption">{{ EMPTY[modelValue] }}</p>
    <ul class="rows">
      <li v-for="t in shown" :key="t.key" class="row-item">
        <div class="text">
          <div class="line">
            <Badge v-if="t.priority" :text="t.priority" :tone="SEVERITY_TONES[t.priority] ?? ''" />
            <a v-if="t.htmlUrl" class="pl-key" :href="t.htmlUrl" target="_blank" rel="noopener noreferrer">{{ t.key }}</a>
            <span v-else class="pl-key">{{ t.key }}</span>
          </div>
          <div>{{ t.title }}</div>
          <div class="pl-caption">{{ caption(t) }}</div>
        </div>
        <div class="actions">
          <template v-if="modelValue === 'hours'">
            <span class="pl-mono">{{ val(t.hours) ? hours(t.hours) : '0 h' }}</span>
            <span class="pl-caption">{{ SOURCES[t.hoursSource] ?? 'No time logged' }}</span>
          </template>
          <Badge v-else-if="modelValue === 'resolved'" :text="`Resolved ${formatDate(t.resolvedOn ?? t.openedOn)}`" tone="ok" />
          <Badge v-else-if="modelValue === 'waiting'" :text="waitingLabel(t)" />
          <Badge v-else text="Open" tone="info" />
        </div>
      </li>
    </ul>
    <p v-if="modelValue === 'hours' && shown.length" class="pl-caption total">
      Total {{ hours(totalHours) }}: Jira logged time, else the Dev window (Start and End Time), on working days only.
    </p>
  </PlCard>
</template>

<script setup>
import { computed } from 'vue';
import { Badge } from '@/kit/index.js';
import { formatDate } from '@/ui/format.js';
import { PlCard, PlTabs } from '@/ui/index.js';
import { hours, val } from '../work/presentation.js';

/**
 * The tickets behind the four Support tiles (replaces the Support queue): Active (open, not waiting on the customer),
 * Waiting on customer, Resolved in the period and Support hours (the tickets opened in the period, each with its hours
 * and where they come from). Each ticket carries `tiles` from the server (BugStats.tiles), the same rules the tiles
 * count, so a list always matches its tile. `withPerson` names the person (the Team tab). `modelValue` is the tab:
 * active, waiting, resolved or hours.
 */
const props = defineProps({
  tickets: { type: Array, default: () => [] },
  modelValue: { type: String, default: 'active' },
  period: { type: String, default: '' },
  withPerson: { type: Boolean, default: false },
});

const emit = defineEmits(['update:modelValue']);

const SEVERITY_TONES = { Critical: 'danger', Highest: 'danger', High: 'danger', Medium: 'accent', Low: '' };

const SOURCES = { logged: 'Jira logged time', devWindow: 'Dev window' };

const EMPTY = {
  active: 'No active tickets.',
  waiting: 'No tickets waiting on the customer.',
  resolved: 'No tickets resolved in this period.',
  hours: 'No tickets opened in this period.',
};

const title = 'Behind the numbers';

const subtitle = computed(() => `The tickets each tile counts · click a tile to open its list · ${props.period}`);

const counted = (key) => props.tickets.filter((t) => t.tiles?.[key]);

const shown = computed(() => {
  const list = counted(props.modelValue);

  // the hours list, most hours first; the others, newest first as the server sends them
  return props.modelValue === 'hours' ? [...list].sort((a, b) => (val(b.hours) ?? 0) - (val(a.hours) ?? 0)) : list;
});

const totalHours = computed(() => counted('hours').reduce((sum, t) => sum + (Number(val(t.hours)) || 0), 0));

const tabs = computed(() => [
  { key: 'active', label: 'Active', count: counted('active').length },
  { key: 'waiting', label: 'Waiting on customer', count: counted('waiting').length },
  { key: 'resolved', label: 'Resolved', count: counted('resolved').length },
  { key: 'hours', label: `Hours · ${hours(totalHours.value)}` },
]);

function caption(t) {
  return [props.withPerson ? val(t.person) : null, val(t.customer), `opened ${formatDate(t.openedOn)}`].filter(Boolean).join(' · ');
}

/** The badge of a ticket parked in a Waiting status: Jira's Waiting is the customer's turn. */
function waitingLabel(t) {
  const name = val(t.statusName);

  return !name || /^waiting$/i.test(name) ? 'Waiting on customer' : name;
}
</script>

<style scoped>
.filters {
  display: flex;
  margin-bottom: var(--space-3);
  overflow-x: auto;
}

.rows {
  list-style: none;
  margin: 0;
  padding: 0;
  display: grid;
  gap: var(--space-2);
}

.row-item {
  display: flex;
  flex-wrap: wrap;
  justify-content: space-between;
  gap: var(--space-2);
  padding: var(--space-3);
  border: 1px solid var(--border);
  border-radius: var(--radius-md);
}

.text {
  display: grid;
  gap: var(--space-1);
  flex: 1 1 260px;
  min-width: 0;
  overflow-wrap: anywhere;
}

.line {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--space-2);
}

.actions {
  display: grid;
  justify-items: end;
  align-content: start;
  gap: var(--space-1);
  white-space: nowrap;
}

.total {
  margin: var(--space-3) 0 0;
}
</style>
