<script setup>
// Update a confirmed milestone (change roadmap-milestone-completion, design decision 2): PATCH
// /roadmap/milestones/:id with the stage, progress and status note. The manager (`full`) sets any of
// them; the person sets progress and may move the milestone to In progress, never back to Up next.
// Done is not a stage here: it has its own actions. A 409 goes to the parent, which reloads.
import { computed, ref, watch } from 'vue';
import { api } from '@/api/client.js';
import { PlField, PlFormError, PlModal, showToast } from '@/ui/index.js';
import { MAX_NOTE, NOTE_SUGGESTIONS, updateErrors } from './presentation.js';

const props = defineProps({
  open: { type: Boolean, default: false },
  /** The milestone being updated, or null. */
  milestone: { type: Object, default: null },
  /** The manager's form: stage both ways and the status note. */
  full: { type: Boolean, default: false },
});

const emit = defineEmits(['close', 'saved', 'conflict']);

const form = ref({ stage: 'next', progressPct: '', note: '' });
const errors = ref({});
const formError = ref('');
const saving = ref(false);

const stageOptions = computed(() => {
  const now = { value: 'now', label: 'In progress' };

  return props.full || props.milestone?.stage === 'next' ? [{ value: 'next', label: 'Up next' }, now] : [now];
});

const noteOptions = NOTE_SUGGESTIONS.map((n) => ({ value: n, label: n }));

watch(
  () => props.open,
  (open) => {
    if (open && props.milestone) {
      const m = props.milestone;

      form.value = { stage: m.stage === 'now' ? 'now' : 'next', progressPct: m.progress ?? 0, note: m.note ?? '' };
      errors.value = {};
      formError.value = '';
    }
  },
);

/** The body: only what changed, with the version the form was opened on. */
function body() {
  const m = props.milestone;
  const out = { version: m.version };
  const pct = Number(form.value.progressPct);

  if (form.value.stage !== m.stage) {
    out.stage = form.value.stage;
  }

  if (pct !== (m.progress ?? null)) {
    out.progressPct = pct;
  }

  if (props.full && form.value.note.trim() !== (m.note ?? '')) {
    out.note = form.value.note.trim();
  }

  return out;
}

async function save() {
  const sentStage = form.value.stage !== props.milestone.stage ? form.value.stage : null;

  errors.value = updateErrors({ ...form.value, stage: sentStage }, props.full);

  if (Object.keys(errors.value).length) {
    return;
  }

  const payload = body();

  if (Object.keys(payload).length === 1) {
    emit('close');
    return;
  }

  saving.value = true;
  formError.value = '';

  try {
    await api.patch(`/roadmap/milestones/${props.milestone.id}`, payload, { quiet: true });

    showToast('Milestone updated');

    emit('saved');
  } catch (e) {
    if (e.status === 409) {
      emit('conflict');
    } else if (e.field === 'stage' || e.field === 'progressPct' || e.field === 'note') {
      errors.value = { [e.field]: e.message };
    } else {
      formError.value = e.message || 'The milestone could not be updated.';
    }
  } finally {
    saving.value = false;
  }
}
</script>

<template>
  <PlModal :open="open" title="Update milestone" @close="emit('close')">
    <form class="form" @submit.prevent="save">
      <PlFormError v-if="formError" :message="formError" />
      <p class="pl-caption">{{ milestone?.title }}</p>
      <PlField v-model="form.stage" type="select" label="Stage" required :options="stageOptions" :error="errors.stage" />
      <PlField
        v-model="form.progressPct"
        type="number"
        label="Progress (%)"
        required
        :hint="full ? '0 to 100.' : '0 to 100. Only your manager can mark it Done.'"
        :error="errors.progressPct"
      />
      <template v-if="full">
        <PlField v-model="form.note" label="Status note" :maxlength="MAX_NOTE" placeholder="e.g. On track" :error="errors.note" />
        <div class="chips" role="group" aria-label="Note suggestions">
          <button v-for="o in noteOptions" :key="o.value" type="button" class="pl-btn pl-btn-sm" @click="form.note = o.value">{{ o.label }}</button>
        </div>
      </template>
    </form>
    <template #actions>
      <button type="button" class="pl-btn" @click="emit('close')">Cancel</button>
      <button type="button" class="pl-btn pl-btn-primary" :disabled="saving" @click="save">Save</button>
    </template>
  </PlModal>
</template>

<style scoped>
.form {
  display: grid;
  gap: var(--space-3);
}

.chips {
  display: flex;
  flex-wrap: wrap;
  gap: var(--space-2);
}
</style>
