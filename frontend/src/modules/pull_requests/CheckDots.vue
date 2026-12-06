<script setup>
// One dot per PR standard check: pass, fail, pending or N/A (both left out of the score; N/A is a dashed
// ring, e.g. a build with no build policy). Label, state and an N/A's reason are in each dot's accessible name.
import { checkTitle } from './presentation.js';

defineProps({
  checks: { type: Array, required: true },
});
</script>

<template>
  <span class="dots" role="list">
    <span
      v-for="c in checks"
      :key="c.k"
      role="listitem"
      class="dot"
      :class="`is-${c.state}`"
      :title="checkTitle(c)"
      :aria-label="checkTitle(c)"
    />
  </span>
</template>

<style scoped>
.dots {
  display: inline-flex;
  gap: 4px;
}

.dot {
  width: 10px;
  height: 10px;
  border-radius: 50%;
  background: var(--surface-sunken);
  border: 1px solid var(--border-strong);
}

.dot.is-pass {
  background: var(--ok);
  border-color: var(--ok);
}

.dot.is-fail {
  background: var(--danger);
  border-color: var(--danger);
}

.dot.is-na {
  background: transparent;
  border-style: dashed;
}
</style>
