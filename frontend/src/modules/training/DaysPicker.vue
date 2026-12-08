<template>
  <fieldset class="tr-days">
    <legend class="pl-field-label">{{ label }}</legend>
    <div v-if="model.length" class="tr-days-chips" role="group" :aria-label="`${label} picked`">
      <span v-for="d in model" :key="d" class="tr-day-chip" :class="{ 'is-out': d > maxDay }">
        Day {{ d }}
        <button type="button" class="tr-chip-x" :aria-label="`Remove day ${d}`" @click="remove(d)">×</button>
      </span>
    </div>
    <p v-else class="pl-caption">No checkpoints: the plan runs without checkpoint reviews.</p>
    <div class="tr-days-add">
      <button type="button" class="pl-btn pl-btn-sm" :disabled="weekEnds.every((d) => model.includes(d))" @click="addWeekEnds">
        Add end-of-week checkpoints
      </button>
      <input
        v-model="custom"
        class="pl-input"
        type="number"
        min="1"
        :max="maxDay"
        placeholder="Day"
        :aria-label="`${label}: another day (1 to ${maxDay})`"
        @keydown.enter.prevent="addCustom"
      />
      <button type="button" class="pl-btn pl-btn-sm" @click="addCustom">Add day</button>
    </div>
    <p v-if="shownError" class="pl-field-error">{{ shownError }}</p>
  </fieldset>
</template>

<script setup>
// Checkpoint days of a plan as removable chips: one click adds the end of every week (day 7, 14, ...),
// or add any other day of the plan. v-model is the sorted array of day numbers (1 to weeks × 7).
import { computed, ref } from 'vue';

const model = defineModel({ type: Array, required: true });

const props = defineProps({
  label: { type: String, required: true },
  /** The plan's length in weeks. */
  weeks: { type: Number, default: 1 },
  error: { type: String, default: '' },
});

const custom = ref('');
const localError = ref('');

const maxDay = computed(() => Math.max(1, props.weeks || 1) * 7);
const weekEnds = computed(() => Array.from({ length: maxDay.value / 7 }, (_, i) => (i + 1) * 7));
const shownError = computed(() => localError.value || props.error);

function set(days) {
  localError.value = '';
  model.value = [...new Set(days)].sort((a, b) => a - b);
}

function remove(day) {
  set(model.value.filter((d) => d !== day));
}

function addWeekEnds() {
  set([...model.value, ...weekEnds.value]);
}

function addCustom() {
  const day = Number(custom.value);

  if (!Number.isInteger(day) || day < 1 || day > maxDay.value) {
    localError.value = `A checkpoint is a day within the plan (1 to ${maxDay.value}).`;

    return;
  }

  set([...model.value, day]);
  custom.value = '';
}
</script>
