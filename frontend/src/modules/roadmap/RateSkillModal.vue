<script setup>
// Rate skill (change roadmap-milestone-completion, design decision 6): the manager names a skill and
// picks its current level (0–5) and the level the next role needs (1–5) on segmented controls labelled
// from the level guide. PUT /roadmap/people/:personId/skills upserts on the name, so Edit opens the same
// form with the name fixed (renaming is out of scope). The saved row, with its gap, goes to the parent.
import { computed, ref, watch } from 'vue';
import { api } from '@/api/client.js';
import { PlField, PlFormError, PlModal, showToast } from '@/ui/index.js';
import { uid } from '@/ui/dialog.js';
import { LEVEL_LABELS, rateErrors } from './presentation.js';

const props = defineProps({
  open: { type: Boolean, default: false },
  personId: { type: String, default: '' },
  /** The row being edited, or null to rate a new skill. */
  skill: { type: Object, default: null },
});

const emit = defineEmits(['close', 'saved']);

const form = ref({ skill: '', current: null, needed: null });
const errors = ref({});
const formError = ref('');
const saving = ref(false);

const editing = computed(() => !!props.skill);

const LEVELS = [
  { key: 'current', label: 'Current level', from: 0 },
  { key: 'needed', label: 'Needed for next level', from: 1 },
].map((l) => ({ ...l, id: uid('level'), levels: LEVEL_LABELS.map((text, n) => ({ n, text })).filter((x) => x.n >= l.from) }));

watch(
  () => props.open,
  (open) => {
    if (open) {
      const s = props.skill;

      form.value = s ? { skill: s.skill, current: s.current, needed: s.needed } : { skill: '', current: null, needed: null };
      errors.value = {};
      formError.value = '';
    }
  },
);

/** Arrow keys move along a segmented control, as in a native radio group. */
function onKey(event, level, n) {
  const step = { ArrowRight: 1, ArrowDown: 1, ArrowLeft: -1, ArrowUp: -1 }[event.key];

  if (!step) {
    return;
  }

  event.preventDefault();

  const ns = level.levels.map((l) => l.n);
  const next = ns[(ns.indexOf(n) + step + ns.length) % ns.length];

  form.value[level.key] = next;

  event.currentTarget.parentElement.querySelector(`[data-n="${next}"]`)?.focus();
}

function tabIndex(level, n) {
  const value = form.value[level.key];

  return value === n || (value == null && n === level.from) ? 0 : -1;
}

async function save() {
  errors.value = rateErrors(form.value);

  if (Object.keys(errors.value).length) {
    return;
  }

  saving.value = true;
  formError.value = '';

  try {
    const saved = await api.put(
      `/roadmap/people/${encodeURIComponent(props.personId)}/skills`,
      { skill: form.value.skill.trim(), current: form.value.current, needed: form.value.needed },
      { quiet: true },
    );

    showToast(editing.value ? 'Skill rating updated' : 'Skill rated');

    emit('saved', saved);
  } catch (e) {
    if (e.field === 'skill' || e.field === 'current' || e.field === 'needed') {
      errors.value = { [e.field]: e.message };
    } else {
      formError.value = e.message || 'The skill could not be rated.';
    }
  } finally {
    saving.value = false;
  }
}
</script>

<template>
  <PlModal :open="open" :title="editing ? 'Edit skill rating' : 'Rate skill'" @close="emit('close')">
    <form class="form" @submit.prevent="save">
      <PlFormError v-if="formError" :message="formError" />
      <PlField
        v-model="form.skill"
        label="Skill"
        required
        :maxlength="80"
        :disabled="editing"
        placeholder="e.g. Distributed tracing"
        :error="errors.skill"
      />
      <div v-for="level in LEVELS" :key="level.key" class="pl-field">
        <span :id="level.id" class="pl-field-label">{{ level.label }}<span class="req" aria-hidden="true">*</span></span>
        <div class="seg" role="radiogroup" :aria-labelledby="level.id" :aria-invalid="errors[level.key] ? 'true' : undefined">
          <button
            v-for="l in level.levels"
            :key="l.n"
            type="button"
            role="radio"
            :data-n="l.n"
            :aria-checked="form[level.key] === l.n ? 'true' : 'false'"
            :tabindex="tabIndex(level, l.n)"
            :class="['seg-item', { on: form[level.key] === l.n }]"
            @click="form[level.key] = l.n"
            @keydown="onKey($event, level, l.n)"
          >
            <span class="n">{{ l.n }}</span>
            <span class="t">{{ l.text }}</span>
          </button>
        </div>
        <p v-if="errors[level.key]" class="pl-field-error">{{ errors[level.key] }}</p>
      </div>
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

.seg {
  display: grid;
  grid-auto-flow: column;
  grid-auto-columns: minmax(0, 1fr);
  border: 1px solid var(--border-strong);
  border-radius: var(--radius-md);
  overflow: hidden;
}

.seg[aria-invalid='true'] {
  border-color: var(--danger);
}

.seg-item {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 2px;
  min-width: 0;
  padding: var(--space-2) 2px;
  border: 0;
  border-left: 1px solid var(--border);
  background: var(--surface-raised);
  color: var(--ink);
  font: 400 12px/16px var(--font-sans);
  cursor: pointer;
}

.seg-item:first-child {
  border-left: 0;
}

.seg-item:hover {
  background: var(--surface-sunken);
}

.seg-item.on {
  background: var(--brand);
  color: var(--on-brand);
}

.seg-item .n {
  font-weight: 600;
  font-size: 14px;
}

.seg-item .t {
  max-width: 100%;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
</style>
