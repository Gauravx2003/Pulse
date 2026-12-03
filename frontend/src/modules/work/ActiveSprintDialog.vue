<template>
  <PlModal :open="open" title="Set active sprint" @close="emit('close')">
    <p class="pl-caption">
      For teams that never start sprints in Jira: the sprint chosen here is the active sprint everywhere in Pulse (Sprint
      forecast, live utilization, the daily heatmap and the Stale, Not started and Overdue signals). A sync keeps these
      dates until Jira gives the sprint dates of its own.
    </p>

    <p v-if="override" class="pl-caption current">
      Now: <b>{{ sprintLabel(override) }}</b>, {{ formatDate(override.manualStartsOn) }} – {{ formatDate(override.manualEndsOn) }}
      <template v-if="override.updatedBy"> · set by {{ override.updatedBy }}</template>
      <template v-if="override.updatedAt">, {{ formatDateTime(override.updatedAt) }}</template>
    </p>

    <form v-if="sprints.length" class="pl-form" @submit.prevent="save">
      <PlField v-model="key" label="Sprint" type="select" required :options="options" />
      <div class="dates">
        <PlField v-model="startsOn" label="Start date" type="date" required />
        <PlField v-model="endsOn" label="End date" type="date" required hint="The last working day" />
      </div>
    </form>
    <p v-else-if="loaded" class="pl-caption">No sprint has been synced from Jira yet.</p>

    <PlFormError v-if="error" :message="error" />

    <template #actions>
      <button v-if="override" type="button" class="pl-btn" :disabled="busy" @click="clear">Clear override</button>
      <button type="button" class="pl-btn" @click="emit('close')">Cancel</button>
      <button type="button" class="pl-btn pl-btn-primary" :disabled="busy || !key || !startsOn || !endsOn" @click="save">
        Set active
      </button>
    </template>
  </PlModal>
</template>

<script setup>
// The active sprint set in Pulse (change jira-future-sprints, "Active sprint override"), for team.view and
// integrations.manage: Team utilization's "Set active sprint" and the Jira configuration open it. GET /work/sprints
// lists the synced sprints with the default window (today, ten working days); PUT /work/sprints/:key/active sets one
// (clearing the one set before) and DELETE /work/sprints/active clears it. Either reloads the period list, so every
// screen opens on the new active sprint.
import { computed, ref, watch } from 'vue';
import { api } from '@/api/client.js';
import { reloadPeriods } from '@/shell/period.js';
import { formatDate, formatDateTime } from '@/ui/format.js';
import { PlField, PlFormError, PlModal, showToast } from '@/ui/index.js';

const props = defineProps({
  open: { type: Boolean, default: false },
});

const emit = defineEmits(['close', 'changed']);

const sprints = ref([]);
const override = ref(null);
const key = ref('');
const startsOn = ref('');
const endsOn = ref('');
const busy = ref(false);
const error = ref('');
const loaded = ref(false);

watch(
  () => props.open,
  (open) => {
    if (open) {
      load();
    }
  },
  { immediate: true },
);

function sprintLabel(s) {
  return s.name ? `${s.name} (${s.key})` : `Sprint ${s.number} (${s.key})`;
}

function stateText(s) {
  if (s.manual) {
    return 'active in Pulse';
  }

  if (s.startsOn) {
    return `${formatDate(s.startsOn)} – ${formatDate(s.endsOn)}${s.state ? ` · ${s.state}` : ''}`;
  }

  return s.state === 'future' ? 'planned, no dates' : 'no dates';
}

// open and planned sprints first; closed ones stay selectable below them
const options = computed(() =>
  [...sprints.value]
    .sort((a, b) => (a.state === 'closed') - (b.state === 'closed'))
    .map((s) => ({ value: s.key, label: `${sprintLabel(s)} · ${stateText(s)}` })),
);

function present(value) {
  return value && !(typeof value === 'object' && value.notApplicable === true) ? value : null;
}

async function load() {
  error.value = '';
  loaded.value = false;

  try {
    const body = await api.get('/work/sprints');

    sprints.value = body.sprints ?? [];
    override.value = present(body.override);

    const current = override.value;
    const active = body.active ? body.active.replace(/^s:/, '') : '';

    key.value = current?.key ?? (sprints.value.some((s) => s.key === active) ? active : '');
    startsOn.value = current?.manualStartsOn ?? body.defaults?.startsOn ?? '';
    endsOn.value = current?.manualEndsOn ?? body.defaults?.endsOn ?? '';
  } catch (e) {
    error.value = e.message || 'The sprints could not be loaded.';
  } finally {
    loaded.value = true;
  }
}

async function done(message) {
  await reloadPeriods().catch(() => {});
  showToast(message);
  emit('changed');
  emit('close');
}

async function save() {
  busy.value = true;
  error.value = '';

  try {
    await api.put(`/work/sprints/${encodeURIComponent(key.value)}/active`, { startsOn: startsOn.value, endsOn: endsOn.value });

    const chosen = sprints.value.find((s) => s.key === key.value);

    await done(`${chosen ? sprintLabel(chosen) : key.value} is the active sprint, ${formatDate(startsOn.value)} – ${formatDate(endsOn.value)}.`);
  } catch (e) {
    error.value = e.message || 'The active sprint could not be set.';
  } finally {
    busy.value = false;
  }
}

async function clear() {
  busy.value = true;
  error.value = '';

  try {
    await api.delete('/work/sprints/active');
    await done('The active sprint set in Pulse is cleared.');
  } catch (e) {
    error.value = e.message || 'The active sprint could not be cleared.';
  } finally {
    busy.value = false;
  }
}
</script>

<style scoped>
.current {
  margin-bottom: var(--space-3);
}

.dates {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(160px, 1fr));
  gap: var(--space-3);
}
</style>
