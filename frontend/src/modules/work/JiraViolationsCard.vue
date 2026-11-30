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
      <div class="chips" role="group" aria-label="Filter by rule">
        <button
          v-for="c in ruleChips"
          :key="c.key"
          type="button"
          class="pl-btn pl-btn-sm"
          :aria-pressed="rule === c.key"
          :class="{ 'pl-btn-primary': rule === c.key }"
          @click="rule = c.key"
        >{{ c.label }} <span class="pl-mono">{{ c.count }}</span></button>
      </div>
      <div class="chips" role="group" aria-label="Filter by state">
        <button
          v-for="c in stateChips"
          :key="c.key"
          type="button"
          class="pl-btn pl-btn-sm"
          :aria-pressed="state === c.key"
          :class="{ 'pl-btn-primary': state === c.key }"
          @click="state = c.key"
        >{{ c.label }} <span class="pl-mono">{{ c.count }}</span></button>
      </div>

      <p v-if="!rows.length" class="pl-caption">No violation matches these filters.</p>
      <ul v-else class="rows" aria-label="Jira violations">
        <li v-for="row in rows" :key="row.id" class="row">
          <div class="head">
            <Badge :text="row.label || ruleLabel(row.rule)" tone="brand" />
            <button v-if="row.issueKey" type="button" class="key-link pl-key" :aria-label="`Open ${row.issueKey}`" @click="drawerKey = row.issueKey">{{ row.issueKey }}</button>
            <span class="pl-caption">{{ formatDate(row.day) }}</span>
            <Badge :text="stateLabel(row.state)" :tone="stateTone(row.state)" />
          </div>
          <div>{{ detailLine(row) }}</div>
          <div v-if="row.state === 'ignored'" class="pl-caption">Ignored · {{ ignoredText(row.ignoredReason) }}: counts toward nothing</div>
          <div v-else-if="row.reviewStatus !== 'open'" class="pl-caption">
            {{ stateLabel(row.reviewStatus) }} by {{ row.reviewer ?? '—' }} · {{ formatDate(row.reviewedAt) }}<template v-if="row.reviewNote">: “{{ row.reviewNote }}”</template>
          </div>
          <div v-if="row.canReview && row.state !== 'ignored'" class="actions">
            <button type="button" class="pl-btn pl-btn-sm" @click="openReview(row, 'legit')">Mark legit</button>
            <button type="button" class="pl-btn pl-btn-sm" @click="openReview(row, 'flagged')">Keep flagged</button>
          </div>
        </li>
      </ul>
      <p class="pl-caption">
        The assignee at the time of each change, from Jira's assignee history (the current assignee when there is none).
        Bulk updates and year typos are listed as ignored.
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
import { PlAlert, PlCard } from '@/ui/index.js';
import IssueDrawer from './IssueDrawer.vue';
import JiraReviewDialog from './JiraReviewDialog.vue';
import { detailLine, ignoredText, RULES, ruleLabel, STATES, stateLabel, stateTone } from './hygiene.js';

const props = defineProps({
  personId: { type: String, default: null },
  personName: { type: String, default: '' },
});

const route = useRoute();

const data = ref(null);
const loading = ref(false);
const error = ref('');
const rule = ref('all');
const state = ref('all');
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

const stateChips = computed(() => {
  const counts = data.value?.counts ?? {};
  const scoped = rule.value === 'all' ? counts : { [rule.value]: counts[rule.value] };

  return [
    { key: 'all', label: 'All states', count: countOf(scoped, allStates) },
    ...STATES.map(([key, label]) => ({ key, label, count: countOf(scoped, [key]) })),
  ];
});

const rows = computed(() =>
  items.value.filter((i) => (rule.value === 'all' || i.rule === rule.value) && (state.value === 'all' || i.state === state.value)),
);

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
.chips {
  display: flex;
  flex-wrap: wrap;
  gap: var(--space-2);
  margin-bottom: var(--space-2);
}

.rows {
  list-style: none;
  margin: var(--space-2) 0;
  padding: 0;
  display: grid;
  gap: var(--space-3);
}

.row {
  display: grid;
  gap: var(--space-1);
  overflow-wrap: anywhere;
}

.key-link {
  border: 0;
  background: none;
  padding: 0;
  cursor: pointer;
  text-decoration: underline;
}

.head,
.actions {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--space-2);
}
</style>
