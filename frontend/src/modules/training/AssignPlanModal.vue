<template>
  <PlModal :open="open" title="Assign training plan" @close="emit('close')">
    <PlField v-model="v.personId" type="select" label="Person" required :options="personOptions" :error="errors.personId ?? ''" />
    <PlField v-model="v.planId" type="select" label="Plan" required :options="planOptions" :error="errors.planIds ?? errors.planId ?? ''" />

    <div v-if="plan" class="tr-summary" role="group" aria-label="From the plan">
      <span>{{ plan.weeks }} {{ plan.weeks === 1 ? 'week' : 'weeks' }}</span>
      <span>{{ hours }} h total · {{ weeklyHours }} h/wk</span>
      <Badge v-if="heavy" :text="`Over ${limit} h/wk`" tone="warn" />
      <span>{{ plan.cadence }} check-ins</span>
      <span>{{ plan.checkpoints?.length ? `Checkpoints day ${plan.checkpoints.join(', ')}` : 'No checkpoints' }}</span>
      <span>Pass mark {{ plan.passMark ?? 70 }}%</span>
    </div>

    <PlField v-model="v.mentorId" type="select" label="Mentor" required :options="mentorOptions" :error="errors.mentorId ?? ''" />
    <PlField v-model="v.startOn" type="date" label="Start date" required :error="errors.startOn ?? ''" />

    <div v-if="schedule" class="tr-summary" role="group" aria-label="Schedule">
      <span>Training ends <b>{{ formatDateWithYear(schedule.endOn) }}</b></span>
      <span>
        Assessment due <b>{{ formatDateWithYear(schedule.assessmentDueOn) }}</b>
        ({{ schedule.assessmentWindowDays }} working {{ schedule.assessmentWindowDays === 1 ? 'day' : 'days' }} after)
      </span>
    </div>

    <PlField v-model="v.meetingFrequency" type="select" label="Mentor meetings" :options="MEETINGS" :error="errors.meetingFrequency ?? ''" />

    <details class="tr-customize" :open="customizeOpen" @toggle="customizeOpen = $event.target.open">
      <summary>Customize schedule (optional)</summary>
      <PlField
        v-model="v.cadence"
        type="select"
        label="Check-in cadence"
        :options="CADENCES"
        :placeholder="plan ? `From the plan (${plan.cadence})` : 'From the plan'"
        :error="errors.cadence ?? ''"
      />
      <PlField
        v-model="v.assessmentWindowDays"
        type="number"
        label="Assessment window (working days)"
        :placeholder="`Default ${DEFAULT_WINDOW}`"
        hint="Working days after the training period to hold the assessment."
        :error="errors.assessmentWindowDays ?? ''"
      />
    </details>

    <PlFormError v-if="error" :message="error" />
    <template #actions>
      <button type="button" class="pl-btn" @click="emit('close')">Cancel</button>
      <button type="button" class="pl-btn pl-btn-primary" :disabled="busy" @click="submit">Assign</button>
    </template>
  </PlModal>
</template>

<script setup>
// Assign training plan: only what differs per assignment (person, plan, mentor, start, mentor meetings).
// The plan's own settings show read-only once it is picked; the end and the assessment due day come
// from GET /training/schedule (plan length, working days after it, holidays skipped). Cadence and the
// assessment window can be overridden under "Customize schedule", or later with Edit assignment.
import { computed, reactive, ref, watch } from 'vue';
import { api } from '@/api/client.js';
import { Badge } from '@/kit/index.js';
import { formatDateWithYear } from '@/ui/format.js';
import { PlField, PlFormError, PlModal } from '@/ui/index.js';

const props = defineProps({
  open: { type: Boolean, default: false },
  /** GET /training/plans items */
  plans: { type: Array, required: true },
  /** GET /training/mentor-options items: [{ id (user), personId, name, title, mentoring }] */
  people: { type: Array, required: true },
  /** { personId?, planId? } to start from (the onboarding suggestion) */
  initial: { type: Object, default: () => ({}) },
});

const emit = defineEmits(['close', 'saved']);

const DEFAULT_WINDOW = 3;
const CADENCES = ['Daily', 'Weekly', 'Monthly'].map((c) => ({ value: c, label: c }));
const MEETINGS = ['Daily', 'Twice a week', 'Weekly'].map((c) => ({ value: c, label: c }));

const v = reactive({});
const errors = reactive({});
const error = ref('');
const busy = ref(false);
const customizeOpen = ref(false);
const schedule = ref(null);

function today() {
  const d = new Date();

  return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}`;
}

function reset() {
  Object.assign(v, {
    personId: props.initial.personId ?? '',
    planId: props.initial.planId ?? '',
    mentorId: '',
    startOn: today(),
    meetingFrequency: 'Weekly',
    cadence: '',
    assessmentWindowDays: '',
  });

  for (const k of Object.keys(errors)) {
    delete errors[k];
  }

  error.value = '';
  customizeOpen.value = false;
  schedule.value = null;
}

watch(
  () => props.open,
  (open) => {
    if (open) {
      reset();
    }
  },
  { immediate: true },
);

const personOptions = computed(() => props.people.map((o) => ({ value: o.personId, label: o.name })));
const planOptions = computed(() => props.plans.map((p) => ({ value: p.id, label: `${p.name} · ${p.weeks} weeks` })));
const mentorOptions = computed(() =>
  props.people
    .filter((o) => o.personId !== v.personId)
    .map((o) => ({
      value: o.id,
      label: `${o.name}${o.title ? ` · ${o.title}` : ''} · ${o.mentoring} active ${o.mentoring === 1 ? 'trainee' : 'trainees'}`,
    })),
);

const plan = computed(() => props.plans.find((p) => p.id === v.planId) ?? null);
const hours = computed(() => (plan.value?.modules ?? []).reduce((s, m) => s + (Number(m.hours) || 0), 0));
const weeklyHours = computed(() => schedule.value?.weeklyHours ?? Math.round((hours.value / Math.max(1, plan.value?.weeks ?? 1)) * 10) / 10);
const limit = computed(() => schedule.value?.weeklyHoursLimit ?? 16);
const heavy = computed(() => schedule.value?.heavy ?? weeklyHours.value > limit.value);

// The end and assessment due day for the picked plan, start and window; a late answer for an earlier
// choice is dropped.
let asked = 0;

watch(
  () => [props.open, v.planId, v.startOn, v.assessmentWindowDays],
  async ([open, planId, startOn, window]) => {
    const n = ++asked;
    const days = String(window ?? '').trim();

    if (!open || !planId || !startOn || (days && !(Number(days) >= 1 && Number(days) <= 30))) {
      schedule.value = null;

      return;
    }

    try {
      const s = await api.get('/training/schedule', { query: { planId, startOn, assessmentWindowDays: days || undefined }, quiet: true });

      if (n === asked) {
        schedule.value = s;
      }
    } catch {
      if (n === asked) {
        schedule.value = null;
      }
    }
  },
);

async function submit() {
  busy.value = true;
  error.value = '';

  for (const k of Object.keys(errors)) {
    delete errors[k];
  }

  const days = String(v.assessmentWindowDays ?? '').trim();
  const missing = { personId: 'Choose the person.', planIds: 'Choose the plan.', mentorId: 'Choose the mentor.', startOn: 'Choose the start date.' };

  for (const [key, message] of Object.entries(missing)) {
    if (!v[key === 'planIds' ? 'planId' : key]) {
      errors[key] = message;
    }
  }

  if (Object.keys(errors).length) {
    busy.value = false;

    return;
  }

  try {
    const result = await api.post(
      '/training/assignments',
      {
        personIds: [v.personId],
        planIds: [v.planId],
        mentorId: v.mentorId,
        startOn: v.startOn,
        meetingFrequency: v.meetingFrequency,
        // left out, the assignment takes the plan's cadence and the default window
        ...(v.cadence ? { cadence: v.cadence } : {}),
        ...(days ? { assessmentWindowDays: Number(days) } : {}),
      },
      { quiet: true },
    );

    emit('saved', result);
  } catch (e) {
    if (e.field) {
      errors[e.field] = e.message;

      if (e.field === 'cadence' || e.field === 'assessmentWindowDays') {
        customizeOpen.value = true;
      }
    } else {
      error.value = e.message || 'Could not assign the plan.';
    }
  } finally {
    busy.value = false;
  }
}
</script>
