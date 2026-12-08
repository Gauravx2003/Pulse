<script setup>
// What the unplanned hours of a period without a sprint (a month, quarter or release) are: the Jira issues the
// fallback counted (work.effort's unplannedFallback.issues), each with why it counts, its hours and Open in Jira.
// These are not extra-mile items: nothing to confirm, no points.
import { Badge } from '@/kit/index.js';
import { num } from '../work/presentation.js';

const props = defineProps({
  /** `[{key, reason, hours, issueType, title, url}]` */
  issues: { type: Array, required: true },
  /** The period's short label, e.g. "Oct 2026". */
  period: { type: String, default: '' },
});

const REASONS = {
  reactive: { label: 'Reactive work', tone: 'warn' },
  takeover: { label: 'Took over', tone: 'brand' },
};

function reason(issue) {
  return REASONS[issue.reason] ?? { label: issue.reason, tone: '' };
}

/** "Bug created in Oct 2026" or "Taken over while In Progress or In Review". */
function why(issue) {
  if (issue.reason === 'takeover') {
    return 'Taken over while In Progress or In Review · hours from that day on';
  }

  return `${issue.issueType ?? 'Issue'} created in ${props.period || 'this period'}`;
}
</script>

<template>
  <ul class="issues" aria-label="Issues counted as unplanned">
    <li v-for="issue in issues" :key="issue.key" class="issue" data-test="unplanned-issue">
      <span class="main">
        <span class="line">
          <Badge :text="reason(issue).label" :tone="reason(issue).tone" />
          <span class="pl-key">{{ issue.key }}</span>
        </span>
        <span v-if="issue.title && issue.title !== issue.key" class="title">{{ issue.title }}</span>
        <span class="pl-caption">{{ why(issue) }}</span>
      </span>
      <span class="side">
        <span class="pl-mono hours">{{ num(issue.hours) }} h</span>
        <a v-if="issue.url" class="pl-btn pl-btn-sm" :href="issue.url" target="_blank" rel="noopener noreferrer">
          Open in Jira<span class="pl-sr-only"> {{ issue.key }}, opens in a new tab</span>
        </a>
      </span>
    </li>
  </ul>
</template>

<style scoped>
.issues {
  list-style: none;
  margin: 0;
  padding: 0;
  display: grid;
  gap: var(--space-2);
}

.issue {
  display: flex;
  flex-wrap: wrap;
  justify-content: space-between;
  gap: var(--space-2);
  padding: var(--space-3);
  border: 1px solid var(--border);
  border-radius: var(--radius-md);
}

.main {
  display: grid;
  gap: var(--space-1);
  flex: 1 1 260px;
  min-width: 0;
}

.line,
.side {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--space-2);
}

.title {
  overflow-wrap: anywhere;
}

.hours {
  font-weight: 600;
}
</style>
