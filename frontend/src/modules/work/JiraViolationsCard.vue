<template>
  <PlCard
    v-if="loading || error || data?.hasJira"
    id="jira-violations"
    title="Jira violations"
    :subtitle="subtitle"
    :loading="loading && !data"
  >
    <template #actions>
      <Badge v-if="data?.hasJira" :text="`${data.unexcused} unexcused`" :tone="data.unexcused ? 'accent' : 'ok'" />
    </template>

    <PlAlert v-if="error" badge="Error" tone="danger">
      {{ error }}
      <template #action>
        <button type="button" class="pl-btn pl-btn-sm" @click="load">Retry</button>
      </template>
    </PlAlert>

    <template v-if="data?.hasJira">
      <div class="toolbar">
        <div class="chips" role="group" aria-label="Filter by rule">
          <button
            v-for="c in ruleChips"
            :key="c.key"
            type="button"
            class="chip"
            :aria-pressed="rule === c.key"
            :class="{ 'is-on': rule === c.key }"
            @click="rule = c.key"
          >{{ c.label }} <span class="pl-mono">{{ c.count }}</span></button>
        </div>
        <div class="states"><PlTabs v-model="state" :tabs="stateTabs" label="Filter by state" /></div>
      </div>

      <p v-if="!rows.length" class="pl-caption empty">
        {{ state === 'unexcused' ? 'Nothing unexcused for these rules.' : 'No violation matches these filters.' }}
        <button v-if="state !== 'all'" type="button" class="link" @click="state = 'all'">Show all</button>
      </p>
      <ul v-else class="rows" aria-label="Jira violations">
        <li v-for="row in rows" :key="row.id" class="row" :class="{ 'is-ignored': row.state === 'ignored' }">
          <div class="lead">
            <Badge :text="row.label || ruleLabel(row.rule)" tone="brand" />
            <button v-if="row.issueKey" type="button" class="key-link pl-key" :aria-label="`Open ${row.issueKey}`" @click="drawerKey = row.issueKey">
              {{ row.issueKey }}
            </button>
            <span class="pl-mono date">{{ rowDate(row) }}</span>
          </div>
          <div class="summary" :title="fullText(row)">
            <span>{{ compactLine(row) }}</span>
            <template v-if="wipKeys(row).shown.length">
              <span> · </span>
              <template v-for="(key, i) in wipKeys(row).shown" :key="key">
                <span v-if="i">, </span>
                <button type="button" class="key-link pl-key" :aria-label="`Open ${key}`" @click="drawerKey = key">{{ key }}</button>
              </template>
              <span v-if="wipKeys(row).more" class="pl-caption"> +{{ wipKeys(row).more }} more</span>
            </template>
            <span v-if="note(row)" class="pl-caption"> · {{ note(row) }}</span>
          </div>
          <div class="end">
            <Badge :text="stateLabel(row.state)" :tone="stateTone(row.state)" />
            <template v-if="row.canReview && row.state !== 'ignored'">
              <button
                v-if="row.state !== 'legit'"
                type="button"
                class="pl-btn pl-btn-sm act"
                :aria-label="`Mark legit · ${what(row)}`"
                @click="openReview(row, 'legit')"
              >✓ Legit</button>
              <button
                v-if="row.state !== 'flagged'"
                type="button"
                class="pl-btn pl-btn-sm act"
                :aria-label="`Keep flagged · ${what(row)}`"
                @click="openReview(row, 'flagged')"
              >⚑ Flag</button>
            </template>
          </div>
        </li>
      </ul>
      <p class="pl-caption">
        The assignee at the time of each change, from Jira's assignee history (the current assignee when there is none).
        Bulk updates and year typos are ignored: see them under Ignored.
      </p>
    </template>

    <JiraReviewDialog :item="reviewing" :decision="decision" @cancel="reviewing = null" @done="reviewed" />
    <IssueDrawer :issue-key="drawerKey" @close="closeDrawer" />
  </PlCard>
</template>

<script setup>
// The Jira violations section (change jira-hygiene-and-slippage task 6.1, spec work/jira-hygiene "Jira violations
// section" and "Section filters and access"), on the Overview and in the Discipline panel: the person's violations
// and late or silent pushes in the hygiene window, newest first, with rule and state filters and their counts. The
// review buttons show only on rows the server marks canReview, so an employee sees their own section read-only. Hidden
// when the person has no Jira data. GET /work/people/:id/jira-violations.
import { computed, nextTick, ref, watch } from 'vue';
import { useRoute } from 'vue-router';
import { api } from '@/api/client.js';
import { Badge } from '@/kit/index.js';
import { formatDate } from '@/ui/format.js';
import { PlAlert, PlCard, PlTabs } from '@/ui/index.js';
import IssueDrawer from './IssueDrawer.vue';
import JiraReviewDialog from './JiraReviewDialog.vue';
import { compactLine, detailLine, ignoredText, rowDate, RULES, ruleLabel, STATES, stateLabel, stateTone, wipKeys } from './hygiene.js';

const props = defineProps({
  personId: { type: String, default: null },
  personName: { type: String, default: '' },
});

const route = useRoute();

const data = ref(null);
const loading = ref(false);
const error = ref('');
const rule = ref('all');
// actionable by default: Open + Flagged; Ignored (bulk updates, typos) and Legit wait behind their filters
const state = ref('unexcused');
const reviewing = ref(null);
const decision = ref('legit');
const drawerKey = ref(null);

let request = 0;

watch(() => props.personId, load, { immediate: true });

async function load() {
  if (!props.personId) {
    return;
  }

  const mine = ++request;

  loading.value = true;
  error.value = '';

  try {
    const body = await api.get(`/work/people/${encodeURIComponent(props.personId)}/jira-violations`);

    if (mine === request) {
      data.value = body;
      reveal();
    }
  } catch (e) {
    if (mine === request) {
      error.value = e.message || 'The Jira violations could not be loaded.';
    }
  } finally {
    if (mine === request) {
      loading.value = false;
    }
  }
}

// the Action center's grouped item opens the Overview with ?tab=jira-violations
async function reveal() {
  if (route.query.tab === 'jira-violations' && data.value?.hasJira) {
    await nextTick();
    document.getElementById('jira-violations')?.scrollIntoView({ block: 'start' });
  }
}

const items = computed(() => data.value?.items ?? []);

const subtitle = computed(() => {
  const w = data.value?.window;

  return w ? `Last ${w.days} days · ${formatDate(w.from)} – ${formatDate(w.to)} · reviews keep counting only what is unexcused` : 'Jira hygiene';
});

function countOf(byRule, states) {
  return Object.values(byRule ?? {}).reduce((sum, c) => sum + states.reduce((n, s) => n + (c?.[s] ?? 0), 0), 0);
}

const allStates = STATES.map(([s]) => s);

const ruleChips = computed(() => {
  const counts = data.value?.counts ?? {};

  return [
    { key: 'all', label: 'All rules', count: countOf(counts, allStates) },
    ...RULES.map(([key, label]) => ({ key, label, count: countOf({ [key]: counts[key] }, allStates) })).filter((c) => c.count > 0),
  ];
});

const UNEXCUSED = ['open', 'flagged'];

const stateTabs = computed(() => {
  const counts = data.value?.counts ?? {};
  const scoped = rule.value === 'all' ? counts : { [rule.value]: counts[rule.value] };

  return [
    { key: 'unexcused', label: 'Unexcused', count: countOf(scoped, UNEXCUSED) },
    ...STATES.map(([key, label]) => ({ key, label, count: countOf(scoped, [key]) })),
    { key: 'all', label: 'All', count: countOf(scoped, allStates) },
  ];
});

function inState(i) {
  if (state.value === 'all') {
    return true;
  }

  return state.value === 'unexcused' ? UNEXCUSED.includes(i.state) : i.state === state.value;
}

const rows = computed(() => items.value.filter((i) => (rule.value === 'all' || i.rule === rule.value) && inState(i)));

/** "End date pushed PROJ-101" for the action buttons' accessible names. */
function what(row) {
  return [row.label || ruleLabel(row.rule), row.issueKey].filter(Boolean).join(' ');
}

/** The short review or ignore note after the summary: "Legit by Rahul Nair · 24 Sep", "Ignored · typo correction". */
function note(row) {
  if (row.state === 'ignored') {
    return `Ignored · ${ignoredText(row.ignoredReason)}`;
  }

  if (row.reviewStatus && row.reviewStatus !== 'open') {
    return `${stateLabel(row.reviewStatus)} by ${row.reviewer ?? '—'} · ${formatDate(row.reviewedAt)}`;
  }

  return '';
}

/** The row's full text for its tooltip: the whole detail (with a push's comment) and the review note. */
function fullText(row) {
  return [detailLine(row), note(row), row.reviewNote ? `“${row.reviewNote}”` : ''].filter(Boolean).join(' · ');
}

function openReview(row, chosen) {
  decision.value = chosen;
  reviewing.value = { id: row.id, version: row.version, label: row.label || ruleLabel(row.rule), issueKey: row.issueKey ?? null, personName: props.personName };
}

function reviewed() {
  reviewing.value = null;
  load();
}

function closeDrawer() {
  drawerKey.value = null;
  load();
}

defineExpose({ load });
</script>

<style scoped>
/* one toolbar: rule chips on the left, the compact state filter on the right */
.toolbar {
  display: flex;
  flex-wrap: nowrap;
  align-items: flex-start;
  justify-content: space-between;
  gap: var(--space-2);
  margin-bottom: var(--space-2);
}

/* many rules fold onto a second line on the left; the state filter keeps its place on the right */
.chips {
  display: flex;
  flex-wrap: wrap;
  gap: var(--space-1);
  flex: 1 1 0;
  min-width: 0;
  padding-top: 3px;
}

.states {
  flex: 0 0 auto;
  max-width: 100%;
  overflow-x: auto;
}

.states :deep(.cnt) {
  margin-left: 4px;
}

.states :deep(.pl-tabs) {
  padding: 2px;
}

.states :deep(.pl-tab) {
  padding: 2px var(--space-2);
  font-size: 12px;
  line-height: 20px;
  white-space: nowrap;
}

.chip {
  border: 1px solid var(--border);
  background: var(--surface-raised);
  color: var(--ink);
  border-radius: 999px;
  padding: 2px var(--space-2);
  font: inherit;
  font-size: 12px;
  line-height: 20px;
  cursor: pointer;
}

.chip.is-on {
  border-color: var(--brand);
  background: var(--brand-soft);
  color: var(--brand-ink);
}

.chip .pl-mono {
  color: var(--ink-muted);
}

/* one line a violation: rule, key, date | summary | state and actions; 1px dividers. The rows share the list's
   columns (subgrid), so summaries and actions line up like a table */
.rows {
  list-style: none;
  margin: 0 0 var(--space-2);
  padding: 0;
  display: grid;
  grid-template-columns: auto minmax(0, 1fr) auto;
  column-gap: var(--space-3);
}

.row {
  grid-column: 1 / -1;
  display: grid;
  grid-template-columns: subgrid;
  align-items: center;
  gap: var(--space-3);
  min-height: 36px;
  padding: var(--space-1) 0;
  border-bottom: 1px solid var(--border);
}

.row:last-child {
  border-bottom: 0;
}

.row.is-ignored {
  color: var(--ink-muted);
}

.lead,
.end {
  display: flex;
  align-items: center;
  gap: var(--space-2);
  white-space: nowrap;
}

.end {
  justify-content: flex-end;
}

.summary {
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.date {
  color: var(--ink-muted);
  font-size: 12px;
}

.act {
  padding-inline: var(--space-2);
}

.key-link {
  border: 0;
  background: none;
  padding: 0;
  cursor: pointer;
  text-decoration: underline;
}

.empty {
  display: flex;
  align-items: center;
  gap: var(--space-2);
}

.link {
  border: 0;
  background: none;
  padding: 0;
  color: var(--brand-ink);
  text-decoration: underline;
  cursor: pointer;
  font: inherit;
}

/* narrow: three short lines a violation, rule, key and date / summary / state and actions, nothing overlapping */
@media (max-width: 640px) {
  .toolbar {
    flex-wrap: wrap;
  }

  .chips {
    flex-basis: 100%;
  }

  .rows {
    grid-template-columns: minmax(0, 1fr);
  }

  .row {
    grid-template-columns: minmax(0, 1fr);
    row-gap: var(--space-1);
    padding: var(--space-2) 0;
  }

  .lead,
  .end {
    flex-wrap: wrap;
    white-space: normal;
  }

  .end {
    justify-content: flex-start;
  }

  .summary {
    white-space: normal;
  }
}
</style>
