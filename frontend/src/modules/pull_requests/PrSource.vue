<script setup>
// The PR cell of a PR row (change tfs-live-connector 8.2): its number, a badge naming the source tool, Draft for
// a draft, and the link that opens it in the tool in a new tab. The link does not open the row's detail.
import { Badge } from '@/kit/index.js';
import { toolTone } from './presentation.js';

defineProps({
  /** `{pr, tool, url, draft}` */
  row: { type: Object, required: true },
});
</script>

<template>
  <span class="source">
    <span class="pl-mono">{{ row.pr }}</span>
    <Badge v-if="row.tool" :text="row.tool" :tone="toolTone(row.tool)" />
    <Badge v-if="row.draft" text="Draft" />
    <a
      v-if="row.url"
      class="open"
      :href="row.url"
      target="_blank"
      rel="noopener noreferrer"
      :aria-label="`Open ${row.pr} in ${row.tool ?? 'the tool'} (new tab)`"
      @click.stop
      @keydown.stop
    >
      Open in {{ row.tool ?? 'tool' }}
    </a>
  </span>
</template>

<style scoped>
.source {
  display: inline-flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--space-1) var(--space-2);
}

.open {
  font-size: 13px;
  white-space: nowrap;
}
</style>
