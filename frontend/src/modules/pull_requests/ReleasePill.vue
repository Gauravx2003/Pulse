<script setup>
// The release pill of a PR (change tfs-build-attribution-and-pr-cleanup, task 6.1, spec "Release pill"): "→ 10.0.3"
// from the title, or "→ master" (the target branch) when the title has no version, so every row has one.
import { computed } from 'vue';
import { pillText } from './presentation.js';

const props = defineProps({
  pr: { type: Object, required: true },
});

const text = computed(() => pillText(props.pr));
const fromBranch = computed(() => !(typeof props.pr?.release === 'string' && props.pr.release));
</script>

<template>
  <span
    v-if="text"
    class="pill pl-mono"
    data-test="release-pill"
    :title="fromBranch ? `Target branch ${text} (no release in the title)` : `Release ${text}`"
  >→ {{ text }}</span>
</template>

<style scoped>
.pill {
  display: inline-block;
  padding: 0 var(--space-2);
  border: 1px solid var(--border-strong);
  border-radius: 999px;
  font-size: 0.75rem;
  line-height: 1.5;
  white-space: nowrap;
  color: var(--ink-muted);
}
</style>
