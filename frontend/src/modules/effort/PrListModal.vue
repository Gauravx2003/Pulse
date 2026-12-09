<script setup>
// The PRs behind a "Where the time went" count (spec work/effort-extra-mile): the untracked PRs merged
// with no Jira key, or the reviews the person gave on teammates' PRs. Each row: the PR number (a link
// when the tool gave a URL), its title, and when it was merged, or who wrote it and when it was opened.
import { computed } from 'vue';
import { formatDate } from '@/ui/format.js';
import { PlModal } from '@/ui/index.js';

const props = defineProps({
  /** `untracked` or `reviews`; null closes the modal. */
  kind: { type: String, default: null },
  prs: { type: Array, default: () => [] },
  period: { type: String, default: '' },
});

const emit = defineEmits(['close']);

const title = computed(() =>
  props.kind === 'reviews' ? `Reviews for others · ${props.period}` : `Untracked PRs (no Jira key) · ${props.period}`,
);

const caption = computed(() =>
  props.kind === 'reviews'
    ? 'Reviews on PRs teammates authored and opened in the period. No hours are logged against them.'
    : 'Merged in the period with no Jira key in branch, title or commits, so no Jira hours count them.',
);

function detail(pr) {
  if (props.kind === 'reviews') {
    return [pr.author ? `by ${pr.author}` : '', pr.opened ? `opened ${formatDate(pr.opened)}` : '', pr.vote ?? ''].filter(Boolean).join(' · ');
  }

  return [pr.merged ? `merged ${formatDate(pr.merged)}` : '', pr.tool ?? '', pr.repo ?? ''].filter(Boolean).join(' · ');
}
</script>

<template>
  <PlModal :open="!!kind" :title="title" size="lg" @close="emit('close')">
    <p class="pl-caption">{{ caption }}</p>
    <ul class="prs" :aria-label="title" data-test="pr-list">
      <li v-for="(pr, i) in prs" :key="`${pr.number}-${i}`">
        <a v-if="pr.url" class="pl-mono num" :href="pr.url" target="_blank" rel="noopener noreferrer">
          {{ pr.number }}<span class="pl-sr-only">, opens in a new tab</span>
        </a>
        <span v-else class="pl-mono num">{{ pr.number }}</span>
        <span class="what">
          <span>{{ pr.title }}</span>
          <span class="pl-caption">{{ detail(pr) }}</span>
        </span>
      </li>
    </ul>
    <template #actions>
      <button type="button" class="pl-btn" @click="emit('close')">Close</button>
    </template>
  </PlModal>
</template>

<style scoped>
p {
  margin: 0 0 var(--space-3);
}

.prs {
  list-style: none;
  margin: 0;
  padding: 0;
  display: grid;
  gap: var(--space-2);
}

.prs li {
  display: grid;
  grid-template-columns: 72px minmax(0, 1fr);
  gap: var(--space-2);
  align-items: baseline;
  padding-bottom: var(--space-2);
  border-bottom: 1px solid var(--border);
}

.prs li:last-child {
  border-bottom: 0;
}

.what {
  display: grid;
  gap: 2px;
  overflow-wrap: anywhere;
}
</style>
