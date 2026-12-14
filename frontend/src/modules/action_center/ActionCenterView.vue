<script setup>
// Action center (reference 6.1 "Screen detail — Action center", spec insight/action-center): the manager's
// landing page. Three KPIs (Needs you, People to watch, Team pulse); Do today (every module's items, High → Medium →
// Low, one button each opening the right screen, tab and person, plus any in-place actions an item carries; an item
// about one issue opens the issue drawer on this page); people signals (click → Progress); skills coverage; team pulse
// and team wins; the Weekly digest preview. The page loads in one request (GET /action_center/overview); a section that fails shows its own error.
import { computed, onMounted, reactive, ref, watch as watchValue } from 'vue';
import { useRouter } from 'vue-router';
import { api } from '@/api/client.js';
import { Badge, StatTile } from '@/kit/index.js';
import { heatClass } from '@/kit/tones.js';
import { loadPeriods } from '@/shell/period.js';
import { refreshNotifications } from '@/shell/notifications.js';
import { setPerson } from '@/shell/person.js';
import { formatDate } from '@/ui/format.js';
import { PlAlert, PlCard, PlKpiRow, PlPageHeader, PlTable, PlTabs, showToast } from '@/ui/index.js';
import { initials, num, val } from '../work/presentation.js';
import WinsList from '../progress/WinsList.vue';
import IssueDrawer from '../work/IssueDrawer.vue';
import JiraReviewDialog from '../work/JiraReviewDialog.vue';
import DigestModal from './DigestModal.vue';
import { openTarget } from './targets.js';

const SECTIONS = ['items', 'signals', 'coverage', 'pulse', 'wins'];

const PRIORITY_TONES = { High: 'danger', Medium: 'accent', Low: '' };

const SIGNAL_COLUMNS = [
  { key: 'name', label: 'Person' },
  { key: 'risk', label: 'Risk' },
  { key: 'signals', label: 'Signals' },
  { key: 'next', label: 'Suggested next step' },
];

const router = useRouter();

const data = reactive(Object.fromEntries(SECTIONS.map((s) => [s, null])));
const errors = reactive(Object.fromEntries(SECTIONS.map((s) => [s, ''])));
const today = ref(null);
const digestOpen = ref(false);

onMounted(() => {
  loadPeriods()
    .then((p) => {
      today.value = p.today;
    })
    .catch((e) => console.error('GET /periods failed', e));

  load();
});

// one request for the whole page (GET /action_center/overview); a section that failed carries its own
// message and the others still show
async function load() {
  SECTIONS.forEach((s) => {
    errors[s] = '';
  });

  try {
    const body = await api.get('/action_center/overview');

    SECTIONS.forEach((s) => {
      data[s] = body.sections?.[s] ?? null;
      errors[s] = body.errors?.[s] ?? '';
    });
  } catch (e) {
    SECTIONS.forEach((s) => {
      errors[s] = e.message || 'This section could not be loaded.';
    });
  }
}

const items = computed(() => data.items?.items ?? []);
const high = computed(() => items.value.filter((i) => i.priority === 'High').length);
const unavailable = computed(() => data.items?.unavailable ?? []);

// Do today: priority tabs, search, source and person filters, and pages of PAGE_SIZE, all over the loaded items
const PAGE_SIZE = 10;
const PRIORITIES = ['High', 'Medium', 'Low'];
const ALL = 'all';

const priority = ref(ALL);
const search = ref('');
const sourceFilter = ref(ALL);
const personFilter = ref(ALL);
const page = ref(1);

/** The items that pass every filter except `skip`, so each control counts what choosing it would show. */
function filtered(skip) {
  const q = search.value.trim().toLowerCase();

  return items.value.filter(
    (i) =>
      (skip === 'priority' || priority.value === ALL || i.priority === priority.value) &&
      (skip === 'source' || sourceFilter.value === ALL || i.source === sourceFilter.value) &&
      (skip === 'person' || personFilter.value === ALL || i.personName === personFilter.value) &&
      (!q || `${i.text} ${i.personName ?? ''} ${i.source ?? ''}`.toLowerCase().includes(q)),
  );
}

/** [{ key, label, count }] of the distinct values of `field`, by count then name. */
function options(list, field) {
  const counts = new Map();

  list.forEach((i) => {
    const v = i[field];

    if (v) {
      counts.set(v, (counts.get(v) ?? 0) + 1);
    }
  });

  return [...counts].sort((a, b) => b[1] - a[1] || a[0].localeCompare(b[0])).map(([key, count]) => ({ key, label: key, count }));
}

const priorityTabs = computed(() => {
  const list = filtered('priority');

  return [{ key: ALL, label: 'All', count: list.length }, ...PRIORITIES.map((p) => ({ key: p, label: p, count: list.filter((i) => i.priority === p).length }))];
});
const sourceOptions = computed(() => options(filtered('source'), 'source'));
const personOptions = computed(() => options(filtered('person'), 'personName'));

const shownItems = computed(() => filtered(null));
const pages = computed(() => Math.max(1, Math.ceil(shownItems.value.length / PAGE_SIZE)));
const pageItems = computed(() => shownItems.value.slice((page.value - 1) * PAGE_SIZE, page.value * PAGE_SIZE));
const filtering = computed(
  () => priority.value !== ALL || sourceFilter.value !== ALL || personFilter.value !== ALL || search.value.trim() !== '',
);

watchValue([priority, search, sourceFilter, personFilter], () => {
  page.value = 1;
});

// an item done in place can empty the last page
watchValue(pages, (n) => {
  if (page.value > n) {
    page.value = n;
  }
});

function clearFilters() {
  priority.value = ALL;
  search.value = '';
  sourceFilter.value = ALL;
  personFilter.value = ALL;
}

const signalRows = computed(() => data.signals?.people ?? []);
const watch = computed(() => data.signals?.watch ?? []);

// nobody answered the weekly pulse: "No low scores" would claim more than it knows
const pulseAnswered = computed(() => (data.pulse?.answered ?? 0) > 0);


const coveragePeople = computed(() => data.coverage?.people ?? []);
const coverageColumns = computed(() => [
  { key: 'area', label: 'Area' },
  ...coveragePeople.value.map((p) => ({ key: `p:${p.id}`, label: p.initials })),
  { key: 'coverage', label: 'Coverage' },
  { key: 'suggestion', label: 'Suggestion' },
]);
const coverageRows = computed(() =>
  (data.coverage?.areas ?? []).map((a) => ({
    ...a,
    ...Object.fromEntries(coveragePeople.value.map((p) => [`p:${p.id}`, a.counts?.[p.id] ?? 0])),
  })),
);

const pulseWeeks = computed(() => data.pulse?.weeks ?? []);
const lowPulse = computed(() => data.pulse?.low ?? []);
const wins = computed(() => data.wins?.items ?? []);

function firstNames(names) {
  return names.map((n) => n.split(' ')[0]).join(', ');
}

// in-place review actions of an item (change jira-hygiene-and-slippage task 6.3): Mark legit or Keep flagged / Nudge
// open the review dialog; on success the item leaves Do today
const reviewing = ref(null);
const reviewItem = ref(null);
const decision = ref('legit');

function openAction(item, action) {
  if (action.id === 'nudge') {
    nudgeItem(item, action);

    return;
  }

  if (action.id === 'confirm' || action.id === 'reject') {
    decideCandidate(item, action);

    return;
  }

  decision.value = action.id === 'flagged' ? 'flagged' : 'legit';
  reviewItem.value = item;
  reviewing.value = {
    id: action.review,
    version: action.version,
    label: item.source,
    issueKey: item.target?.id ?? null,
    personName: item.personName,
  };
}

function reviewed() {
  const done = reviewItem.value;

  reviewing.value = null;
  reviewItem.value = null;

  if (done && data.items?.items) {
    data.items = { ...data.items, items: data.items.items.filter((i) => i !== done) };
  }
}

// the Nudge of a phase bottleneck item (change phase-dwell-time-tracker task 4.1) DMs the assignee in place; on
// success the item stays in Do today, as the wait itself has not ended
const nudging = ref(null);

async function nudgeItem(item, action) {
  nudging.value = item.key;

  try {
    const sent = await api.post(`/work/issues/${encodeURIComponent(action.issue)}/nudge`, {}, { quiet: true });

    showToast(`${sent.channel === 'teams' ? 'Teams' : 'Slack'} DM sent to ${sent.recipient} about ${sent.key}`);
  } catch (e) {
    showToast(e.message || 'The nudge could not be sent.');
  } finally {
    nudging.value = null;
  }
}

// the Confirm / Reject of a Risk Appetite candidate (change risk-appetite-rm-confirmation, design.md decision 5) decides
// the extra-mile item in place; on success the item leaves Do today. A version conflict (someone decided it meanwhile)
// reloads the list.
async function decideCandidate(item, action) {
  nudging.value = item.key;

  try {
    await api.post(`/effort/items/${action.item}/${action.id}`, { version: action.version }, { quiet: true });

    showToast(action.id === 'confirm' ? `Confirmed for ${item.personName}: counts in Risk Appetite` : 'Not counted');

    if (data.items?.items) {
      data.items = { ...data.items, items: data.items.items.filter((i) => i !== item) };
    }

    refreshNotifications();
  } catch (e) {
    showToast(e.message || 'The decision could not be saved.');

    if (e.status === 409) {
      await load();
    }
  } finally {
    nudging.value = null;
  }
}

// an item about one issue (a Jira push) opens the issue drawer here, so the manager stays on the Action center;
// an item with an external link (a Risk Appetite candidate's Jira issue or TFS PR) opens it in a new tab;
// every other item opens its screen
const drawerKey = ref(null);

function openItem(item) {
  const target = item.target ?? {};

  if (target.url) {
    window.open(target.url, '_blank', 'noopener,noreferrer');

    return;
  }

  if (target.module === 'work-items' && target.id) {
    drawerKey.value = target.id;

    return;
  }

  openTarget(router, target);
}

// a review made in the drawer takes the push it reviewed out of Do today
function reviewedInDrawer(violationId) {
  if (violationId && data.items?.items) {
    data.items = { ...data.items, items: data.items.items.filter((i) => !(i.actions ?? []).some((a) => a.review === violationId)) };
  }
}

function openPerson(row) {
  if (row?.id) {
    setPerson(row.id);
    router.push('/progress');
  }
}

// meter fill class for a tone from the server ('' and ok are the default fill)
function fill(tone) {
  return tone && tone !== 'ok' ? `is-${tone}` : '';
}

function meter(value) {
  return `${Math.min(Math.max((val(value) ?? 0) / 5, 0), 1) * 100}%`;
}
</script>

<template>
  <div class="pl-page">
    <PlPageHeader
      :eyebrow="`Manager view · ${today ? formatDate(today) : ''}`"
      title="Action center"
      caption="Everything across Pulse that needs you, early warnings about people, and how the sprint and the next one look"
    >
      <template #actions>
        <button type="button" class="pl-btn" @click="digestOpen = true">Weekly digest</button>
      </template>
    </PlPageHeader>

    <PlKpiRow :columns="3" label="Action center summary">
      <StatTile
        eyebrow="Needs you"
        :value="data.items ? items.length : '—'"
        :badge="data.items ? (high ? `${high} high priority` : 'Nothing urgent') : ''"
        :badge-tone="high ? 'danger' : 'ok'"
      />
      <StatTile
        eyebrow="People to watch"
        :value="data.signals ? watch.length : '—'"
        :unit="data.signals ? `/ ${data.signals.count}` : ''"
        :foot="data.signals ? firstNames(watch) || 'Nobody at high risk' : ''"
      />
      <StatTile
        eyebrow="Team pulse"
        :value="data.pulse ? num(data.pulse.mood, 1) : '—'"
        :unit="data.pulse && val(data.pulse.mood) !== null ? '/ 5' : ''"
        :badge="!data.pulse ? '' : !pulseAnswered ? 'No answers yet' : lowPulse.length ? `${lowPulse.length} low this week` : 'No low scores'"
        :badge-tone="!pulseAnswered ? '' : lowPulse.length ? 'danger' : 'ok'"
      />
    </PlKpiRow>

    <PlCard
      title="Do today"
      subtitle="Collected from Work items, Effort, 1:1s, pulse, customer visits, training, 360°, bugs, PRs, appraisal and integrations · highest priority first"
      :loading="!data.items && !errors.items"
      :empty="!!data.items && !items.length"
      empty-text="Nothing needs you right now."
    >
      <template #actions>
        <Badge v-if="data.items" :text="`${items.length} item${items.length === 1 ? '' : 's'}`" :tone="items.length ? 'accent' : 'ok'" />
      </template>
      <PlAlert v-if="errors.items" badge="Error" tone="danger">{{ errors.items }}</PlAlert>
      <div v-if="items.length" class="controls">
        <div class="chips"><PlTabs v-model="priority" :tabs="priorityTabs" label="Filter by priority" /></div>
        <input
          v-model="search"
          class="pl-input is-sm search"
          type="search"
          placeholder="Search items or people"
          aria-label="Search Do today"
        />
        <select v-model="sourceFilter" class="pl-input is-sm" aria-label="Source">
          <option :value="ALL">All sources</option>
          <option v-for="o in sourceOptions" :key="o.key" :value="o.key">{{ o.label }} ({{ o.count }})</option>
        </select>
        <select v-model="personFilter" class="pl-input is-sm" aria-label="Person">
          <option :value="ALL">All people</option>
          <option v-for="o in personOptions" :key="o.key" :value="o.key">{{ o.label }} ({{ o.count }})</option>
        </select>
      </div>
      <p v-if="items.length && !shownItems.length" class="pl-caption no-match">
        No items match.
        <button type="button" class="pl-btn pl-btn-sm" @click="clearFilters">Clear filters</button>
      </p>
      <ul class="todo">
        <li v-for="(i, n) in pageItems" :key="`${i.key}-${(page - 1) * PAGE_SIZE + n}`" class="todo-item">
          <div class="todo-body">
            <div class="todo-head">
              <Badge :text="i.priority" :tone="PRIORITY_TONES[i.priority] ?? ''" />
              <Badge :text="i.source" tone="brand" />
              <b>{{ i.personName }}</b>
            </div>
            <div>{{ i.text }}</div>
          </div>
          <div class="todo-actions">
            <button
              type="button"
              class="pl-btn pl-btn-sm"
              :class="{ 'pl-btn-primary': i.priority === 'High' }"
              :aria-label="`${i.button}: ${i.personName} · ${i.text}`"
              @click="openItem(i)"
            >{{ i.button }}</button>
            <button
              v-for="a in i.actions ?? []"
              :key="a.id"
              type="button"
              class="pl-btn pl-btn-sm"
              :aria-label="`${a.label}: ${i.personName} · ${i.text}`"
              :disabled="nudging === i.key"
              @click="openAction(i, a)"
            >{{ a.label }}</button>
          </div>
        </li>
      </ul>
      <div v-if="shownItems.length > PAGE_SIZE || filtering" class="pager">
        <span class="pl-caption">
          {{ shownItems.length ? `${(page - 1) * PAGE_SIZE + 1}–${Math.min(page * PAGE_SIZE, shownItems.length)} of ${shownItems.length}` : '0' }}
          {{ filtering ? `· filtered from ${items.length}` : '' }}
        </span>
        <button v-if="filtering" type="button" class="pl-btn pl-btn-sm" @click="clearFilters">Clear filters</button>
        <template v-if="pages > 1">
          <button type="button" class="pl-btn pl-btn-sm" aria-label="Previous page" :disabled="page <= 1" @click="page -= 1">Previous</button>
          <span class="pl-caption">Page {{ page }} of {{ pages }}</span>
          <button type="button" class="pl-btn pl-btn-sm" aria-label="Next page" :disabled="page >= pages" @click="page += 1">Next</button>
        </template>
      </div>
      <p v-if="unavailable.length" class="pl-caption">Some sources could not be read just now: {{ unavailable.join(', ') }}.</p>
    </PlCard>

    <PlCard
      title="People signals"
      subtitle="Early warnings from workload, weekend work, unplanned share, Jira updates, 1:1 gaps, weekly pulse, index trend, recognition and training — signals for a conversation, never a rating"
      :loading="!data.signals && !errors.signals"
    >
      <PlAlert v-if="errors.signals" badge="Error" tone="danger">{{ errors.signals }}</PlAlert>
      <PlTable v-if="data.signals" :columns="SIGNAL_COLUMNS" :rows="signalRows" row-key="id" label="People signals" clickable @row-click="openPerson">
        <template #cell-name="{ row }">
          <span class="who"><span class="pl-avatar" aria-hidden="true">{{ initials(row.name) }}</span>{{ row.name }}</span>
        </template>
        <template #cell-risk="{ row }">
          <Badge :text="row.risk" :tone="row.tone" />
        </template>
        <template #cell-signals="{ row }">
          <ul v-if="row.signals.length" class="signals">
            <li v-for="(s, n) in row.signals" :key="n">
              <Badge :text="s.label" :tone="s.tone" />
              <span class="pl-caption">{{ s.reason }}</span>
            </li>
          </ul>
          <span v-else class="pl-caption">No signals</span>
        </template>
        <template #cell-next="{ row }">
          <span class="pl-caption">{{ row.next }}</span>
        </template>
      </PlTable>
    </PlCard>

    <PlCard
      title="Skills coverage"
      subtitle="PRs merged and Jira components worked per area in the last 6 months (TFS, GitHub, Jira) · pair someone on thin areas or add a training plan"
      :loading="!data.coverage && !errors.coverage"
    >
      <PlAlert v-if="errors.coverage" badge="Error" tone="danger">{{ errors.coverage }}</PlAlert>
      <template v-if="data.coverage">
        <PlTable :columns="coverageColumns" :rows="coverageRows" row-key="area" label="Skills coverage">
          <template v-for="p in coveragePeople" :key="p.id" #[`cell-p:${p.id}`]="{ row }">
            <span v-if="row[`p:${p.id}`]" class="pl-heat-cell cell" :class="heatClass(row.heat?.[p.id])" :aria-label="`${p.name}: ${row[`p:${p.id}`]}`">{{ row[`p:${p.id}`] }}</span>
            <span v-else class="pl-caption" :aria-label="`${p.name}: none`">·</span>
          </template>
          <template #cell-area="{ row }"><b>{{ row.area }}</b></template>
          <template #cell-coverage="{ row }"><Badge :text="row.coverage" :tone="row.tone" /></template>
          <template #cell-suggestion="{ row }"><span class="pl-caption">{{ row.suggestion }}</span></template>
        </PlTable>
        <p class="pl-caption">{{ coveragePeople.map((p) => `${p.initials} ${p.name}`).join(' · ') }}</p>
      </template>
    </PlCard>

    <div class="pl-grid two">
      <PlCard
        title="Team pulse · last 6 weeks"
        subtitle="Weekly check-in: mood and workload (1–5)"
        :loading="!data.pulse && !errors.pulse"
        :empty="!!data.pulse && !pulseWeeks.length"
        empty-text="No pulse check-ins yet."
      >
        <PlAlert v-if="errors.pulse" badge="Error" tone="danger">{{ errors.pulse }}</PlAlert>
        <ul class="weeks">
          <li v-for="w in pulseWeeks" :key="w.week" class="week">
            <span class="pl-caption">Week of {{ formatDate(w.week) }}</span>
            <span class="bar">
              <span class="pl-caption label">Mood</span>
              <span class="pl-meter" role="img" :aria-label="`Mood ${w.mood} of 5`">
                <span class="pl-meter-fill" :class="fill(w.moodTone)" :style="{ width: meter(w.mood) }" />
              </span>
              <span class="pl-mono">{{ num(w.mood, 1) }}</span>
            </span>
            <span class="bar">
              <span class="pl-caption label">Load</span>
              <span class="pl-meter" role="img" :aria-label="`Workload ${w.workload} of 5`">
                <span class="pl-meter-fill" :class="fill(w.workloadTone)" :style="{ width: meter(w.workload) }" />
              </span>
              <span class="pl-mono">{{ num(w.workload, 1) }}</span>
            </span>
          </li>
        </ul>
      </PlCard>

      <PlCard title="Team wins" subtitle="Visible to the whole team" :loading="!data.wins && !errors.wins">
        <PlAlert v-if="errors.wins" badge="Error" tone="danger">{{ errors.wins }}</PlAlert>
        <WinsList v-if="data.wins" :items="wins" />
      </PlCard>
    </div>

    <DigestModal :open="digestOpen" @close="digestOpen = false" />
    <JiraReviewDialog :item="reviewing" :decision="decision" @cancel="reviewing = null" @done="reviewed" />
    <IssueDrawer :issue-key="drawerKey" @close="drawerKey = null" @reviewed="reviewedInDrawer" />
  </div>
</template>

<style scoped>
.controls {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--space-2);
  margin-bottom: var(--space-3);
}

.chips {
  max-width: 100%;
  overflow-x: auto;
}

.search {
  width: 220px;
  max-width: 100%;
}

.no-match {
  display: flex;
  align-items: center;
  gap: var(--space-2);
}

.pager {
  display: flex;
  flex-wrap: wrap;
  gap: var(--space-2);
  align-items: center;
  justify-content: flex-end;
  margin-top: var(--space-3);
}

.pl-grid.two {
  grid-template-columns: repeat(2, minmax(0, 1fr));
  align-items: start;
}

@media (max-width: 900px) {
  .pl-grid.two {
    grid-template-columns: minmax(0, 1fr);
  }
}

.todo {
  list-style: none;
  margin: 0;
  padding: 0;
  display: grid;
}

.todo-item {
  display: grid;
  grid-template-columns: minmax(0, 1fr) auto;
  gap: var(--space-3);
  align-items: center;
  padding: var(--space-3) 0;
  border-bottom: 1px solid var(--border);
}

.todo-actions {
  display: flex;
  flex-wrap: wrap;
  justify-content: flex-end;
  gap: var(--space-2);
}

.todo-item:last-child {
  border-bottom: 0;
}

.todo-body {
  min-width: 0;
  overflow-wrap: anywhere;
}

.todo-head {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--space-2);
  margin-bottom: var(--space-1);
}

.who {
  display: inline-flex;
  align-items: center;
  gap: var(--space-2);
}

.signals {
  list-style: none;
  margin: 0;
  padding: 0;
  display: grid;
  gap: var(--space-1);
}

.cell {
  display: inline-grid;
  place-items: center;
  width: 34px;
  height: 22px;
}

.weeks {
  list-style: none;
  margin: 0;
  padding: 0;
  display: grid;
  gap: var(--space-2);
}

.week {
  display: grid;
  grid-template-columns: 110px minmax(0, 1fr) minmax(0, 1fr);
  gap: var(--space-3);
  align-items: center;
}

@media (max-width: 700px) {
  .week {
    grid-template-columns: minmax(0, 1fr);
  }
}

.bar {
  display: grid;
  grid-template-columns: 40px minmax(40px, 1fr) auto;
  gap: var(--space-2);
  align-items: center;
}

.label {
  white-space: nowrap;
}
</style>
