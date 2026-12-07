<script setup>
// Promotion target (change roadmap-milestone-completion, design decisions 2 and 6): the manager sets or
// edits the person's target level (L1–L5), title, month and an optional cross-team epic key, checked
// inline as a Jira key. PUT /roadmap/people/:personId/promotion-target upserts; an edit sends the
// version it read, and a 409 goes to the parent, which reloads. Clear is a confirm dialog on the card.
import { computed, ref, watch } from 'vue';
import { api } from '@/api/client.js';
import { PlField, PlFormError, PlModal, showToast } from '@/ui/index.js';
import { EPIC_KEY, TARGET_LEVELS, earliestTargetMonth, monthLabel, targetErrors } from './presentation.js';

const props = defineProps({
  open: { type: Boolean, default: false },
  personId: { type: String, default: '' },
  /** The current target `{level, title, on, epicKey, version}`, or null to set a new one. */
  target: { type: Object, default: null },
  /** Today, "YYYY-MM-DD", for the earliest month allowed; '' skips that check here. */
  today: { type: String, default: '' },
});

const emit = defineEmits(['close', 'saved', 'conflict']);

const FIELDS = ['targetLevel', 'targetTitle', 'targetOn', 'crossTeamEpicKey'];

const form = ref({ targetLevel: '', targetTitle: '', targetOn: '', crossTeamEpicKey: '' });
const errors = ref({});
const formError = ref('');
const saving = ref(false);

const editing = computed(() => !!props.target);
const levelOptions = TARGET_LEVELS.map((l) => ({ value: l, label: l }));
const earliest = computed(() => earliestTargetMonth(props.today));

watch(
  () => props.open,
  (open) => {
    if (open) {
      const t = props.target;

      form.value = t
        ? { targetLevel: t.level ?? '', targetTitle: t.title ?? '', targetOn: (t.on ?? '').slice(0, 7), crossTeamEpicKey: t.epicKey ?? '' }
        : { targetLevel: '', targetTitle: '', targetOn: '', crossTeamEpicKey: '' };
      errors.value = {};
      formError.value = '';
    }
  },
);

/** The epic key is checked as it is typed; save upper-cases it, so case is not an error here. */
const epicError = computed(() => {
  const key = form.value.crossTeamEpicKey.trim().toUpperCase();

  return key && !EPIC_KEY.test(key) ? 'Use a Jira key such as PLAT-1234.' : '';
});

async function save() {
  form.value.crossTeamEpicKey = form.value.crossTeamEpicKey.trim().toUpperCase();
  errors.value = targetErrors(form.value, props.today);

  if (Object.keys(errors.value).length) {
    return;
  }

  saving.value = true;
  formError.value = '';

  const f = form.value;
  const body = {
    targetLevel: f.targetLevel,
    targetTitle: f.targetTitle.trim(),
    targetOn: f.targetOn,
    ...(f.crossTeamEpicKey ? { crossTeamEpicKey: f.crossTeamEpicKey } : {}),
    ...(editing.value ? { version: props.target.version } : {}),
  };

  try {
    await api.put(`/roadmap/people/${encodeURIComponent(props.personId)}/promotion-target`, body, { quiet: true });

    showToast(editing.value ? 'Promotion target updated' : 'Promotion target set');

    emit('saved');
  } catch (e) {
    if (e.status === 409) {
      emit('conflict');
    } else if (FIELDS.includes(e.field)) {
      errors.value = { [e.field]: e.message };
    } else {
      formError.value = e.message || 'The promotion target could not be saved.';
    }
  } finally {
    saving.value = false;
  }
}
</script>

<template>
  <PlModal :open="open" :title="editing ? 'Edit promotion target' : 'Set promotion target'" @close="emit('close')">
    <form class="form" @submit.prevent="save">
      <PlFormError v-if="formError" :message="formError" />
      <PlField v-model="form.targetLevel" type="select" label="Target level" required :options="levelOptions" :error="errors.targetLevel" />
      <PlField v-model="form.targetTitle" label="Target title" required placeholder="e.g. Senior Engineer" :error="errors.targetTitle" />
      <PlField
        v-model="form.targetOn"
        type="month"
        label="Target month"
        required
        :hint="earliest ? `${monthLabel(earliest)} or later` : ''"
        :error="errors.targetOn"
      />
      <PlField
        v-model="form.crossTeamEpicKey"
        label="Cross-team epic"
        :maxlength="40"
        placeholder="e.g. PLAT-1234"
        hint="Optional · the Jira key of a cross-team epic they led"
        :error="errors.crossTeamEpicKey || epicError"
      />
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
</style>
