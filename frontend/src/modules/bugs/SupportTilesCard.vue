<template>
  <PlCard :title="title" :subtitle="subtitle">
    <div class="filters">
      <PlTabs :model-value="modelValue" :tabs="tabs" :label="personal ? 'Filter support tickets' : 'Tickets behind the Support tiles'" @update:model-value="emit('update:modelValue', $event)" />
    </div>
    <p v-if="!shown.length" class="pl-caption">{{ EMPTY[modelValue] }}</p>
    <ul class="rows">
      <li v-for="t in pageRows" :key="t.key" class="row-item">
        <div class="text">
          <div class="line">
            <Badge v-if="t.priority" :text="t.priority" :tone="SEVERITY_TONES[t.priority] ?? ''" />
            <a v-if="t.htmlUrl" class="pl-key" :href="t.htmlUrl" target="_blank" rel="noopener noreferrer">{{ t.key }}</a>
            <span v-else class="pl-key">{{ t.key }}</span>
            <Badge v-if="personal" :text="selfPicked(t) ? 'Self-picked' : 'Assigned'" :tone="selfPicked(t) ? 'ok' : ''" />
          </div>
          <div>{{ t.title }}</div>
          <div class="pl-caption">{{ caption(t) }}</div>
        </div>
        <div class="actions">
          <template v-if="modelValue === 'hours'">
            <span class="pl-mono">{{ val(t.hours) ? hours(t.hours) : '0 h' }}</span>
            <span class="pl-caption">{{ SOURCES[t.hoursSource] ?? 'No time logged' }}</span>
          </template>
          <template v-else-if="t.status === 'Resolved' || modelValue === 'resolved'">
            <Badge :text="`Resolved ${formatDate(t.resolvedOn ?? t.openedOn)}`" tone="ok" />
            <span v-if="personal && val(t.hours)" class="pl-mono">{{ hours(t.hours) }}</span>
            <Badge v-if="personal" :text="csat(t.csat)" tone="brand" />
          </template>
          <template v-else>
            <Badge v-if="t.waiting || modelValue === 'waiting'" :text="waitingLabel(t)" />
            <button v-if="canResolve" type="button" class="pl-btn pl-btn-sm pl-btn-primary" @click="emit('resolve', t)">Resolve</button>
            <Badge v-else-if="!(t.waiting || modelValue === 'waiting')" text="Open" tone="info" />
          </template>
        </div>
      </li>
    </ul>
    <p v-if="modelValue === 'hours' && shown.length" class="pl-caption total">
      Total {{ hours(totalHours) }}: Jira logged time, else the Dev window (Start and End Time), on working days only.
    </p>
    <div v-if="pages > 1" class="pager">
      <span class="pl-caption">{{ shown.length }} tickets · page {{ page }} of {{ pages }}</span>
      <button type="button" class="pl-btn pl-btn-sm" aria-label="Previous page" :disabled="page <= 1" @click="page -= 1">Previous</button>
      <button type="button" class="pl-btn pl-btn-sm" aria-label="Next page" :disabled="page >= pages" @click="page += 1">Next</button>
    </div>
  </PlCard>
</template>

<script setup>
import { computed, ref, watch } from 'vue';
import { Badge } from '@/kit/index.js';
import { formatDate } from '@/ui/format.js';
import { PlCard, PlTabs } from '@/ui/index.js';
import { hours, num, val } from '../work/presentation.js';

/**
 * The tickets behind the four Support tiles: Active (open, not waiting on the customer), Waiting on customer, Resolved
 * in the period and Support hours (the tickets opened in the period, each with its hours and where they come from).
 * Each ticket carries `tiles` from the server (BugStats.tiles), the same rules the tiles count, so a list always
 * matches its tile. `withPerson` names the person (the Team tab). `modelValue` is the tab.
 *
 * `personal` (the Person tab) makes it the person's one support card, in place of the former "Support tickets taken":
 * an All tab with every ticket they took, whenever resolved; a Self-picked or Assigned badge; who asked for it; CSAT
 * and hours on a resolved ticket; and, with `canResolve` (their own view), Resolve on an open one, emitted as
 * `resolve`. Long lists come in pages of PER_PAGE.
 */
const props = defineProps({
  tickets: { type: Array, default: () => [] },
  modelValue: { type: String, default: 'active' },
  period: { type: String, default: '' },
  withPerson: { type: Boolean, default: false },
  personal: { type: Boolean, default: false },
  canResolve: { type: Boolean, default: false },
});

const emit = defineEmits(['update:modelValue', 'resolve']);

const PER_PAGE = 8;

const SEVERITY_TONES = { Critical: 'danger', Highest: 'danger', High: 'danger', Medium: 'accent', Low: '' };

const SOURCES = { logged: 'Jira logged time', devWindow: 'Dev window' };

const EMPTY = {
  active: 'No active tickets.',
  waiting: 'No tickets waiting on the customer.',
  resolved: 'No tickets resolved in this period.',
  hours: 'No tickets opened in this period.',
  all: 'No support tickets taken.',
};

const title = computed(() => (props.personal ? 'Support tickets' : 'Behind the numbers'));

const subtitle = computed(() =>
  props.personal
    ? `The tickets each tile counts, and All they took · click a tile to open its list · ${props.period}`
    : `The tickets each tile counts · click a tile to open its list · ${props.period}`,
);

const counted = (key) => (key === 'all' ? props.tickets : props.tickets.filter((t) => t.tiles?.[key]));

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
  ...(props.personal ? [{ key: 'all', label: 'All', count: props.tickets.length }] : []),
]);

const page = ref(1);
const pages = computed(() => Math.max(1, Math.ceil(shown.value.length / PER_PAGE)));
const pageRows = computed(() => shown.value.slice((page.value - 1) * PER_PAGE, page.value * PER_PAGE));

// back to the first page on another tab; a ticket resolved in place can empty the last page
watch(() => props.modelValue, () => {
  page.value = 1;
});

watch(pages, (n) => {
  if (page.value > n) {
    page.value = n;
  }
});

function selfPicked(t) {
  return t.selfPicked === true || /^Self-picked/.test(val(t.howTaken) ?? '');
}

function csat(value) {
  const v = val(value);

  return `CSAT ${v ? num(v, 1) : '—'} / 5`;
}

function caption(t) {
  const how = val(t.howTaken);

  // "Assigned by X" and "Requested by X" name someone; a bare "Assigned" or "Self-picked" repeats the badge
  const asked = props.personal && how && / by /.test(how) ? how : null;

  return [props.withPerson ? val(t.person) : null, val(t.customer), asked, `opened ${formatDate(t.openedOn)}`].filter(Boolean).join(' · ');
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

.pager {
  display: flex;
  flex-wrap: wrap;
  gap: var(--space-2);
  align-items: center;
  justify-content: flex-end;
  margin-top: var(--space-3);
}
</style>
