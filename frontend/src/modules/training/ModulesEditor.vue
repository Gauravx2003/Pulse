<template>
  <fieldset class="tr-modules-editor">
    <legend class="pl-field-label">{{ label }}</legend>
    <div v-if="rows.length" class="tr-modules-table" role="table" :aria-label="label">
      <div class="tr-modules-row tr-modules-head" role="row">
        <span role="columnheader">Week</span>
        <span role="columnheader">Type</span>
        <span role="columnheader">Hours</span>
        <span role="columnheader">Title</span>
        <span role="columnheader">Link</span>
        <span role="columnheader"><span class="pl-sr-only">Actions</span></span>
      </div>
      <div v-for="(row, i) in rows" :key="row.key" class="tr-modules-row" role="row">
        <select v-model.number="row.week" class="pl-input" :aria-label="`Module ${i + 1} week`">
          <option v-for="w in weekOptions(row.week)" :key="w" :value="w">{{ w }}</option>
        </select>
        <select v-model="row.type" class="pl-input" :aria-label="`Module ${i + 1} type`">
          <option v-for="t in MODULE_TYPES" :key="t" :value="t">{{ t }}</option>
        </select>
        <input v-model="row.hours" class="pl-input" type="number" min="0" step="0.5" :aria-label="`Module ${i + 1} hours`" />
        <input v-model="row.title" class="pl-input" type="text" maxlength="200" placeholder="Title" :aria-label="`Module ${i + 1} title`" />
        <input v-model="row.link" class="pl-input" type="url" maxlength="500" placeholder="https://… (optional)" :aria-label="`Module ${i + 1} link`" />
        <span class="tr-row-actions">
          <button type="button" class="pl-btn pl-btn-sm" :disabled="i === 0" :aria-label="`Move module ${i + 1} up`" @click="move(i, -1)">↑</button>
          <button type="button" class="pl-btn pl-btn-sm" :disabled="i === rows.length - 1" :aria-label="`Move module ${i + 1} down`" @click="move(i, 1)">↓</button>
          <button type="button" class="pl-btn pl-btn-sm" :aria-label="`Remove module ${i + 1}`" @click="rows.splice(i, 1)">✕</button>
        </span>
      </div>
    </div>
    <p v-else class="pl-caption">No modules yet.</p>
    <div class="tr-modules-foot">
      <button type="button" class="pl-btn pl-btn-sm" @click="add">+ Add module</button>
      <span class="pl-caption">{{ rows.length }} {{ rows.length === 1 ? 'module' : 'modules' }} · {{ totalHours }} h</span>
    </div>
    <p v-if="error" class="pl-field-error">{{ error }}</p>
  </fieldset>
</template>

<script setup>
// Plan modules as editable rows (week, type, hours, title, link) instead of a pipe-separated textarea.
// v-model is the array of rows; each row keeps the module's id so an edit keeps the trainees' progress.
import { computed } from 'vue';
import { MODULE_TYPES } from './presentation.js';

/** [{ id?, key, week, type, hours, title, link }] */
const rows = defineModel({ type: Array, required: true });

const props = defineProps({
  label: { type: String, default: 'Modules' },
  /** The plan's length; the week choice runs 1 to weeks. */
  weeks: { type: Number, default: 1 },
  error: { type: String, default: '' },
});

let next = 0;

function weekOptions(current) {
  const n = Math.max(1, props.weeks || 1);
  const list = Array.from({ length: n }, (_, i) => i + 1);

  // A week beyond the plan stays visible so the server's "is in week N" error makes sense.
  return current > n ? [...list, current] : list;
}

function add() {
  const last = rows.value[rows.value.length - 1];

  rows.value.push({ key: `new${next++}`, week: last?.week ?? 1, type: 'Course', hours: '', title: '', link: '' });
}

function move(i, step) {
  const [row] = rows.value.splice(i, 1);

  rows.value.splice(i + step, 0, row);
}

const totalHours = computed(() => rows.value.reduce((s, r) => s + (Number(r.hours) || 0), 0));
</script>
