<template>
  <fieldset class="tr-choices">
    <legend class="pl-field-label">{{ label }}</legend>
    <div class="tr-choices-grid">
      <label v-for="o in options" :key="o" class="tr-choice">
        <input v-model="picked" type="checkbox" :value="o" />
        {{ o }}
      </label>
    </div>
    <p v-if="error" class="pl-field-error">{{ error }}</p>
  </fieldset>
</template>

<script setup>
// A set of checkboxes for a fixed list (the plan's culture values): v-model is the array picked, kept in
// the list's order.
import { computed } from 'vue';

const model = defineModel({ type: Array, required: true });

const props = defineProps({
  label: { type: String, required: true },
  options: { type: Array, required: true },
  error: { type: String, default: '' },
});

const picked = computed({
  get: () => model.value,
  set: (list) => {
    model.value = props.options.filter((o) => list.includes(o));
  },
});
</script>
