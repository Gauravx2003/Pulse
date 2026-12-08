<script setup>
// Bugs & support (spec work/bugs-support, change bugs-support-live-redesign): bugs by assignee, never by who wrote
// the code. Managers get Team and Person tabs, an Employee the Person tab only; both split into a Bugs and a Support
// sub-tab so engineering bugs and customer tickets never share a table. Bugs: KPIs, people, the period table and the
// open bugs nobody has (Pick up, Mark resolved). Support: KPIs, people, the period table, tickets taken (Resolve) and
// the tickets behind each KPI tile (a tile click opens its list; this replaced the support queue, which never held
// tickets here); a ticket in Jira's Waiting status waits on the customer. Every rule is the server's
// (GET /bugs/team and /bugs/people/:id and the task 12.1 actions).
import { computed, nextTick, ref, watch } from 'vue';
import { useRoute, useRouter } from 'vue-router';
import { api } from '@/api/client.js';
import { Badge, StatTile } from '@/kit/index.js';
import { setPerson } from '@/shell/person.js';
import { can } from '@/shell/session.js';
import { useSharedPeriod } from '@/shell/period.js';
import { formatDate } from '@/ui/format.js';
import { PlAlert, PlCard, PlKpiRow, PlLoading, PlPageHeader, PlPeriodControl, PlTable, PlTabs, showToast } from '@/ui/index.js';
import { hours, identityCaption, num, val } from '../work/presentation.js';
import { useViewedPerson } from '../work/useViewedPerson.js';
import ResolveTicketModal from './ResolveTicketModal.vue';
import SupportTilesCard from './SupportTilesCard.vue';

const BUG_PEOPLE_COLUMNS = [
  { key: 'name', label: 'Person' },
  { key: 'open', label: 'Open bugs', num: true },
  { key: 'high', label: 'High', num: true },
  { key: 'resolved', label: 'Resolved · quarter', num: true },
  { key: 'prod', label: 'In production', num: true },
  { key: 'reopened', label: 'Reopened', num: true },
  { key: 'selfPicked', label: 'Self-picked', num: true },
];

const SUPPORT_PEOPLE_COLUMNS = [
  { key: 'name', label: 'Person' },
  { key: 'active', label: 'Active', num: true },
  { key: 'waiting', label: 'Waiting', num: true },
  { key: 'resolved', label: 'Resolved', num: true },
  { key: 'hours', label: 'Support hours', num: true },
];

const BUG_HISTORY_COLUMNS = [
  { key: 'short', label: 'Period' },
  { key: 'created', label: 'Created', num: true },
  { key: 'high', label: 'High', num: true },
  { key: 'prod', label: 'In production', num: true },
  { key: 'resolved', label: 'Resolved', num: true },
  { key: 'selfPicked', label: 'Self-picked', num: true },
];

const SUPPORT_HISTORY_COLUMNS = [
  { key: 'short', label: 'Period' },
  { key: 'tickets', label: 'Opened', num: true },
  { key: 'ticketsResolved', label: 'Resolved', num: true },
  { key: 'hours', label: 'Support hours', num: true },
];

const TABS = [
  { key: 'team', label: 'Team' },
  { key: 'person', label: 'Person' },
];

const VIEWS = [
  { key: 'bugs', label: 'Bugs' },
  { key: 'support', label: 'Support' },
];

const SEVERITY_TONES = { Critical: 'danger', Highest: 'danger', High: 'danger', Medium: 'accent', Low: '' };

const route = useRoute();
const router = useRouter();
const { id: personId, selfId } = useViewedPerson();
const { key: periodKey, periods, kinds } = useSharedPeriod(['sprint', 'month']);

const manager = computed(() => can('team.view', 'all.view'));

const tab = computed({
  get() {
    return manager.value && route.query.tab !== 'person' ? 'team' : 'person';
  },
  set(value) {
    router.replace({ query: { ...route.query, tab: value } });
  },
});

// the Bugs or Support sub-tab: switching it reloads nothing, both come in one answer
const view = computed({
  get() {
    return route.query.view === 'support' ? 'support' : 'bugs';
  },
  set(value) {
    router.replace({ query: { ...route.query, view: value } });
  },
});

const team = ref(null);
const person = ref(null);
const error = ref('');
const busy = ref('');
const resolving = ref(null);

let request = 0;

watch([tab, personId, periodKey], load, { immediate: true });

async function load() {
  if (!periodKey.value || (tab.value === 'person' && !personId.value)) {
    return;
  }

  const mine = ++request;

  error.value = '';

  try {
    const query = { query: { period: periodKey.value } };

    const body = tab.value === 'team' ? await api.get('/bugs/team', query) : await api.get(`/bugs/people/${personId.value}`, query);

    if (mine === request) {
      if (tab.value === 'team') {
        team.value = body;
      } else {
        person.value = body;
      }
    }
  } catch (e) {
    if (mine === request) {
      error.value = e.message || 'Bugs & support could not be loaded.';
    }
  }
}

const current = computed(() => (tab.value === 'team' ? team.value : person.value));
const self = computed(() => !!personId.value && personId.value === selfId.value);
const support = computed(() => view.value === 'support');

const title = computed(() => {
  if (tab.value === 'team') {
    return `Bugs & support · ${team.value?.team ? `${team.value.team} team` : 'Team'}`;
  }

  return person.value?.person?.name ?? 'Bugs & support';
});

const caption = computed(() => {
  if (tab.value === 'person') {
    return identityCaption(person.value?.person);
  }

  return support.value ? 'Customer support tickets by person, waiting on the customer and the queue' : 'Open bugs by assignee, self-picked fixes and the unassigned pool';
});

const historyTitle = computed(() => {
  const by = periodKey.value?.startsWith('s:') ? 'sprint' : 'month';

  return support.value ? `Support by ${by}` : `Bugs by ${by}`;
});

const historyRows = computed(() =>
  (val(current.value?.history) ?? []).map((r) => ({
    period: r.period,
    short: r.short,
    created: num(r.created, 0),
    high: num(r.high, 0),
    prod: num(r.prod, 0),
    resolved: num(r.resolved, 0),
    selfPicked: num(r.selfPicked, 0),
    tickets: num(r.tickets, 0),
    ticketsResolved: num(r.ticketsResolved, 0),
    hours: hours(r.hours),
  })),
);

// ------------------------------------------------------------------ team

const teamKpis = computed(() => team.value?.kpis ?? {});

const peopleRows = computed(() =>
  (team.value?.people ?? []).map((p) => ({
    id: p.id,
    name: p.name,
    open: num(p.stats?.open, 0),
    high: num(p.stats?.high, 0),
    resolved: support.value ? num(p.stats?.supResolvedP, 0) : num(p.stats?.resolved, 0),
    prod: num(p.stats?.prod, 0),
    reopened: num(p.stats?.reopened, 0),
    selfPicked: num(p.stats?.selfPicked, 0),
    active: num(p.stats?.supActive, 0),
    waiting: num(p.stats?.supWaiting, 0),
    hours: hours(p.stats?.supH),
  })),
);

function openPerson(row) {
  setPerson(row.id);
  tab.value = 'person';
}

// ------------------------------------------------------------------ person

const stats = computed(() => val(person.value?.stats) ?? {});

const tickets = computed(() => val(person.value?.tickets) ?? []);

// the tickets behind the Support tiles: which tile's list is open (active, waiting, resolved, hours); a tile opens its own
const tileList = ref('active');
const tilesCard = ref(null);

async function openTileList(key) {
  tileList.value = key;
  await nextTick();
  tilesCard.value?.$el?.scrollIntoView?.({ behavior: 'smooth', block: 'start' });
}

// Support tickets taken: a status filter (Open, Waiting on customer, Resolved) and pages of TICKETS_PER_PAGE
const TICKETS_PER_PAGE = 6;

const TICKET_FILTERS = {
  all: () => true,
  open: (t) => t.status !== 'Resolved' && !t.waiting,
  waiting: (t) => t.status !== 'Resolved' && !!t.waiting,
  resolved: (t) => t.status === 'Resolved',
};

const ticketFilter = ref('all');
const ticketPage = ref(1);

const ticketTabs = computed(() =>
  [
    { key: 'all', label: 'All' },
    { key: 'open', label: 'Open' },
    { key: 'waiting', label: 'Waiting' },
    { key: 'resolved', label: 'Resolved' },
  ].map((f) => ({ ...f, count: tickets.value.filter(TICKET_FILTERS[f.key]).length })),
);

const shownTickets = computed(() => tickets.value.filter(TICKET_FILTERS[ticketFilter.value]));
const ticketPages = computed(() => Math.max(1, Math.ceil(shownTickets.value.length / TICKETS_PER_PAGE)));
const pageTickets = computed(() => shownTickets.value.slice((ticketPage.value - 1) * TICKETS_PER_PAGE, ticketPage.value * TICKETS_PER_PAGE));

// back to the first page on another filter or person; a ticket resolved in place can empty the last page
watch([ticketFilter, personId], () => {
  ticketPage.value = 1;
});

watch(ticketPages, (n) => {
  if (ticketPage.value > n) {
    ticketPage.value = n;
  }
});

const firstName = computed(() => (person.value?.person?.name ?? '').split(' ')[0] || 'them');

const openInProduction = computed(() => (person.value?.open ?? []).filter((b) => b.environment === 'Production').length);

// Bugs resolved: the bugs the person fixed in the chosen period, this quarter so far (what the KPI counts), or the
// quarter's reopened ones. The server sends whichever range reaches further; the tabs cut it.
const resolvedAll = computed(() => val(person.value?.resolved) ?? []);
const quarterFrom = computed(() => person.value?.quarterFrom ?? '');
const today = computed(() => periods.value?.today ?? '9999-12-31');

const periodResolved = computed(() => {
  const p = person.value?.period;

  return resolvedAll.value.filter((b) => p && val(b.resolvedOn) >= p.from && val(b.resolvedOn) <= p.to);
});

const quarterResolved = computed(() => resolvedAll.value.filter((b) => val(b.resolvedOn) >= quarterFrom.value && val(b.resolvedOn) <= today.value));
const reopenedBugs = computed(() => quarterResolved.value.filter(reopened));
const resolvedFilter = ref('period');
const resolvedList = ref(null);

const resolvedTabs = computed(() => [
  { key: 'period', label: person.value?.period?.short ?? 'Period', count: periodResolved.value.length },
  { key: 'quarter', label: 'This quarter', count: quarterResolved.value.length },
  { key: 'reopened', label: 'Reopened · quarter', count: reopenedBugs.value.length },
]);

const shownResolved = computed(() => {
  if (resolvedFilter.value === 'reopened') {
    return reopenedBugs.value;
  }

  return resolvedFilter.value === 'quarter' ? quarterResolved.value : periodResolved.value;
});

// another person or period starts on the period, or on the quarter when the period has none but the quarter does
watch([personId, () => person.value?.period?.key, resolvedAll], () => {
  resolvedFilter.value = !periodResolved.value.length && quarterResolved.value.length ? 'quarter' : 'period';
});

function reopened(bug) {
  return Number(val(bug.reopenCount) ?? 0) > 0;
}

/** From the KPI tile: the list filtered to the reopened bugs, scrolled into view. */
function showReopened() {
  resolvedFilter.value = 'reopened';
  resolvedList.value?.$el?.scrollIntoView?.({ behavior: 'smooth', block: 'start' });
}

function age(bug) {
  const from = new Date(`${bug.reportedOn}T00:00:00Z`);
  const to = val(bug.resolvedOn) ? new Date(`${val(bug.resolvedOn)}T00:00:00Z`) : new Date(`${periods.value?.today ?? bug.reportedOn}T00:00:00Z`);

  return Math.max(0, Math.round((to - from) / 86400000));
}

/** CSAT for display, or null when no customer rated it: then nothing is shown at all. */
function csat(value) {
  const v = val(value);

  return v ? `CSAT ${num(v, 1)} / 5` : null;
}

function selfPicked(ticket) {
  return ticket.selfPicked === true || /^Self-picked/.test(val(ticket.howTaken) ?? '');
}

/** The ticket card's caption: customer, who asked for it (the badge already says Assigned or Self-picked), opened. */
function ticketCaption(ticket) {
  const how = val(ticket.howTaken);
  const parts = [val(ticket.customer) ?? '—'];

  // "Assigned by X" and "Requested by X" name someone; a bare "Assigned" or "Self-picked" repeats the badge
  if (how && / by /.test(how)) {
    parts.push(how);
  }

  parts.push(`opened ${formatDate(ticket.openedOn)}`);

  return parts.join(' · ');
}

/** The badge of an open ticket parked in a Waiting status: Jira's Waiting is the customer's turn. */
function waitingLabel(ticket) {
  const name = val(ticket.statusName);

  return !name || /^waiting$/i.test(name) ? 'Waiting on customer' : name;
}

async function act(path, done, key) {
  busy.value = key;

  try {
    await api.post(path, {});

    showToast(done);

    await load();
  } catch (e) {
    console.warn(`${path} failed: ${e.message}`);
  } finally {
    busy.value = '';
  }
}

function pickUp(bug) {
  act(`/bugs/items/${encodeURIComponent(bug.key)}/pick-up`, `${bug.key} picked up — a self-picked fix once resolved`, bug.key);
}

function resolveBug(bug) {
  act(`/bugs/items/${encodeURIComponent(bug.key)}/resolve`, `${bug.key} resolved`, bug.key);
}

function saved() {
  resolving.value = null;
  load();
}
</script>

<template>
  <div class="pl-page">
    <PlPageHeader eyebrow="Bugs & support" :title="title" :caption="caption">
      <template #actions>
        <PlTabs v-if="manager" v-model="tab" :tabs="TABS" label="Bugs & support view" />
        <PlPeriodControl v-model="periodKey" :kinds="kinds" :periods="periods" />
      </template>
    </PlPageHeader>

    <div class="subtabs">
      <PlTabs v-model="view" :tabs="VIEWS" label="Bugs or support tickets" />
    </div>

    <PlAlert v-if="error" badge="Error" tone="danger">
      {{ error }}
      <template #action>
        <button type="button" class="pl-btn pl-btn-sm" @click="load">Retry</button>
      </template>
    </PlAlert>

    <PlLoading v-if="!current && !error" />

    <!-- team · bugs -->
    <template v-if="tab === 'team' && team && !support">
      <PlKpiRow :columns="4" label="Team bugs">
        <StatTile eyebrow="Open bugs" :value="num(teamKpis.openBugs, 0)" foot="Assigned to the team or to nobody" />
        <StatTile eyebrow="In production (PROD)" :value="num(teamKpis.inProduction, 0)" foot="Open bugs found in production" />
        <StatTile eyebrow="Self-picked fixes" :value="num(teamKpis.selfPicked, 0)" foot="This quarter · picked from the unassigned bugs" />
        <StatTile eyebrow="Unassigned bug pool" :value="num(teamKpis.unassigned, 0)" foot="Open bugs anyone can pick up" />
      </PlKpiRow>

      <PlCard title="People" subtitle="Open bugs by assignee · resolved bugs by fixer · click a column to sort, a person to open them">
        <PlTable :columns="BUG_PEOPLE_COLUMNS" :rows="peopleRows" row-key="id" label="Bugs by person" sortable clickable empty-text="Nobody to show." @row-click="openPerson" />
      </PlCard>

      <PlCard :title="historyTitle" subtitle="Bugs by the date they were created · fixes by the date they were resolved">
        <PlTable :columns="BUG_HISTORY_COLUMNS" :rows="historyRows" row-key="period" label="Team bugs by period" empty-text="No periods yet." />
      </PlCard>

      <PlCard title="Unassigned bugs" subtitle="Nobody has these · anyone can pick them up" :empty="!(team.unassigned ?? []).length" empty-text="Every open bug is assigned.">
        <ul class="rows">
          <li v-for="b in team.unassigned ?? []" :key="b.key" class="row-item">
            <div class="text">
              <div class="line">
                <Badge :text="b.severity" :tone="SEVERITY_TONES[b.severity] ?? ''" />
                <a v-if="b.htmlUrl" class="pl-key" :href="b.htmlUrl" target="_blank" rel="noopener noreferrer">{{ b.key }}</a>
                <span v-else class="pl-key">{{ b.key }}</span>
                <Badge :text="b.environment" :tone="b.environment === 'Production' ? 'warn' : ''" />
              </div>
              <div>{{ b.title }}</div>
              <div class="pl-caption">Found by {{ b.foundBy || '—' }} · {{ formatDate(b.reportedOn) }} · {{ age(b) }} days open</div>
            </div>
          </li>
        </ul>
      </PlCard>
    </template>

    <!-- team · support -->
    <template v-if="tab === 'team' && team && support">
      <PlKpiRow :columns="4" label="Team support">
        <StatTile eyebrow="Active support tickets" :value="num(teamKpis.supportActive, 0)" foot="Open with the team today" action="Show tickets" @select="openTileList('active')" />
        <StatTile eyebrow="Waiting on customer" :value="num(teamKpis.supportWaiting, 0)" foot="Never overdue · holds no capacity" action="Show tickets" @select="openTileList('waiting')" />
        <StatTile eyebrow="Resolved this period" :value="num(teamKpis.supportResolved, 0)" :foot="team.period.short" action="Show tickets" @select="openTileList('resolved')" />
        <StatTile eyebrow="Support hours" :value="hours(teamKpis.supportHours)" :foot="`${num(teamKpis.supportTickets, 0)} tickets opened · ${team.period.short}`" action="Show tickets" @select="openTileList('hours')" />
      </PlKpiRow>

      <PlCard title="People" subtitle="Tickets by assignee · active and waiting today · resolved and hours in the period · click a column to sort, a person to open them">
        <PlTable :columns="SUPPORT_PEOPLE_COLUMNS" :rows="peopleRows" row-key="id" label="Support by person" sortable clickable empty-text="Nobody to show." @row-click="openPerson" />
      </PlCard>

      <PlCard :title="historyTitle" subtitle="Tickets by the date they were opened · resolved by the date they were resolved">
        <PlTable :columns="SUPPORT_HISTORY_COLUMNS" :rows="historyRows" row-key="period" label="Team support by period" empty-text="No periods yet." />
      </PlCard>

      <SupportTilesCard ref="tilesCard" v-model="tileList" :tickets="team.tickets ?? []" :period="team.period.short" with-person />
    </template>

    <!-- person · bugs -->
    <template v-if="tab === 'person' && person && !support">
      <PlKpiRow :columns="4" label="Bugs">
        <StatTile
          eyebrow="Open bugs assigned"
          :value="num(stats.open, 0)"
          :badge="stats.high ? `${stats.high} high` : 'None high'"
          :badge-tone="stats.high ? 'danger' : 'ok'"
        />
        <StatTile eyebrow="Bugs resolved" :value="num(stats.resolved, 0)">
          <template #foot>
            This quarter ·
            <button v-if="stats.reopened" type="button" class="linkish" @click="showReopened">{{ num(stats.reopened, 0) }} reopened</button>
            <span v-else>none reopened</span>
          </template>
        </StatTile>
        <StatTile eyebrow="In production (PROD)" :value="num(openInProduction, 0)" :foot="`Open · ${num(stats.prod, 0)} resolved in production this quarter`" />
        <StatTile eyebrow="Self-picked fixes" :value="num(stats.selfPicked, 0)" foot="This quarter · picked from the unassigned bugs" />
      </PlKpiRow>

      <div class="pl-grid two">
        <PlCard :title="`Open bugs assigned to ${self ? 'you' : firstName}`" :empty="!person.open.length" empty-text="No open bugs assigned.">
          <ul class="rows">
            <li v-for="b in person.open" :key="b.key" class="row-item">
              <div class="text">
                <div class="line">
                  <Badge :text="b.severity" :tone="SEVERITY_TONES[b.severity] ?? ''" />
                  <a v-if="b.htmlUrl" class="pl-key" :href="b.htmlUrl" target="_blank" rel="noopener noreferrer">{{ b.key }}</a>
                  <span v-else class="pl-key">{{ b.key }}</span>
                  <Badge :text="b.environment" :tone="b.environment === 'Production' ? 'warn' : ''" />
                  <Badge v-if="b.selfPicked" text="Self-picked" tone="ok" />
                </div>
                <div>{{ b.title }}</div>
                <div class="pl-caption">Found by {{ b.foundBy || '—' }} · {{ formatDate(b.reportedOn) }} · {{ age(b) }} days open · {{ b.status }}</div>
              </div>
              <div v-if="self" class="actions">
                <button type="button" class="pl-btn pl-btn-sm pl-btn-primary" :disabled="busy === b.key" @click="resolveBug(b)">Mark resolved</button>
              </div>
            </li>
          </ul>
        </PlCard>

        <PlCard v-if="self" title="Open bugs you could pick up" subtitle="Nobody is assigned · a fix you pick up counts as self-picked" :empty="!(person.toPickUp ?? []).length" empty-text="Nothing waiting.">
          <ul class="rows">
            <li v-for="b in person.toPickUp ?? []" :key="b.key" class="row-item">
              <div class="text">
                <div class="line">
                  <Badge :text="b.severity" :tone="SEVERITY_TONES[b.severity] ?? ''" />
                  <a v-if="b.htmlUrl" class="pl-key" :href="b.htmlUrl" target="_blank" rel="noopener noreferrer">{{ b.key }}</a>
                  <span v-else class="pl-key">{{ b.key }}</span>
                  <Badge :text="b.environment" :tone="b.environment === 'Production' ? 'warn' : ''" />
                </div>
                <div>{{ b.title }}</div>
                <div class="pl-caption">{{ formatDate(b.reportedOn) }} · {{ age(b) }} days open</div>
              </div>
              <div class="actions">
                <button type="button" class="pl-btn pl-btn-sm pl-btn-primary" :disabled="busy === b.key" @click="pickUp(b)">Pick up</button>
              </div>
            </li>
          </ul>
        </PlCard>

        <PlCard v-else title="Culture credit">
          <p class="pl-note">
            Self-picked fixes credit <b>Problem Solving</b> and <b>Collaboration</b>, once a manager confirms them in Effort.
          </p>
        </PlCard>
      </div>

      <PlCard
        ref="resolvedList"
        title="Bugs resolved"
        subtitle="Fixed by them · a reopened fix came back after it was resolved"
        :empty="!resolvedAll.length"
        empty-text="No bugs resolved in this period or this quarter."
      >
        <div class="filters">
          <PlTabs v-model="resolvedFilter" :tabs="resolvedTabs" label="Filter resolved bugs" />
        </div>
        <p v-if="!shownResolved.length" class="pl-caption">
          {{ resolvedFilter === 'reopened' ? 'No fix this quarter was reopened.' : resolvedFilter === 'quarter' ? 'No bugs resolved this quarter.' : `No bugs resolved in ${person.period.short}.` }}
        </p>
        <ul class="rows">
          <li v-for="b in shownResolved" :key="b.key" class="row-item" :class="{ 'is-reopened': reopened(b) }">
            <div class="text">
              <div class="line">
                <Badge :text="b.severity" :tone="SEVERITY_TONES[b.severity] ?? ''" />
                <a v-if="b.htmlUrl" class="pl-key" :href="b.htmlUrl" target="_blank" rel="noopener noreferrer">{{ b.key }}</a>
                <span v-else class="pl-key">{{ b.key }}</span>
                <Badge :text="b.environment" :tone="b.environment === 'Production' ? 'warn' : ''" />
                <Badge v-if="reopened(b)" :text="b.reopenCount > 1 ? `Reopened ${b.reopenCount}×` : 'Reopened'" tone="danger" />
                <Badge v-if="b.selfPicked" text="Self-picked" tone="ok" />
              </div>
              <div>{{ b.title }}</div>
              <div class="pl-caption">Resolved {{ formatDate(val(b.resolvedOn)) }} · reported {{ formatDate(b.reportedOn) }} · found by {{ b.foundBy || '—' }}</div>
            </div>
          </li>
        </ul>
      </PlCard>

      <PlCard :title="historyTitle" subtitle="Bugs by the date they were created · fixes by the date they were resolved">
        <PlTable :columns="BUG_HISTORY_COLUMNS" :rows="historyRows" row-key="period" label="Bugs by period" empty-text="No periods yet." />
      </PlCard>
    </template>

    <!-- person · support -->
    <template v-if="tab === 'person' && person && support">
      <PlKpiRow :columns="4" label="Support">
        <StatTile eyebrow="Active tickets" :value="num(stats.supActive, 0)" foot="Open with them today" action="Show tickets" @select="openTileList('active')" />
        <StatTile eyebrow="Waiting on customer" :value="num(stats.supWaiting, 0)" foot="Never overdue · holds no capacity" action="Show tickets" @select="openTileList('waiting')" />
        <StatTile eyebrow="Resolved" :value="num(stats.supResolvedP, 0)" :foot="person.period.short" action="Show tickets" @select="openTileList('resolved')" />
        <StatTile
          eyebrow="Support hours"
          action="Show tickets"
          @select="openTileList('hours')"
          :value="hours(stats.supH)"
          :foot="[`${num(stats.supM, 0)} tickets opened · ${person.period.short}`, csat(stats.csat)].filter(Boolean).join(' · ')"
        />
      </PlKpiRow>

      <div class="pl-grid two">
        <PlCard title="Support tickets taken" :empty="!tickets.length" empty-text="No support tickets taken.">
          <div class="filters">
            <PlTabs v-model="ticketFilter" :tabs="ticketTabs" label="Filter support tickets by status" />
          </div>
          <p v-if="!shownTickets.length" class="pl-caption">No {{ ticketFilter === 'waiting' ? 'tickets waiting on the customer' : `${ticketFilter} tickets` }}.</p>
          <ul class="rows">
            <li v-for="t in pageTickets" :key="t.key" class="row-item">
              <div class="text">
                <div class="line">
                  <Badge v-if="t.priority" :text="t.priority" :tone="SEVERITY_TONES[t.priority] ?? ''" />
                  <a v-if="t.htmlUrl" class="pl-key" :href="t.htmlUrl" target="_blank" rel="noopener noreferrer">{{ t.key }}</a>
                  <span v-else class="pl-key">{{ t.key }}</span>
                  <Badge :text="selfPicked(t) ? 'Self-picked' : 'Assigned'" :tone="selfPicked(t) ? 'ok' : ''" />
                </div>
                <div>{{ t.title }}</div>
                <div class="pl-caption">{{ ticketCaption(t) }}</div>
              </div>
              <div class="actions">
                <template v-if="t.status === 'Resolved'">
                  <Badge text="Resolved" tone="ok" />
                  <span v-if="val(t.hours)" class="pl-mono">{{ hours(t.hours) }}</span>
                  <Badge v-if="csat(t.csat)" :text="csat(t.csat)" tone="brand" />
                </template>
                <template v-else>
                  <Badge v-if="t.waiting" :text="waitingLabel(t)" />
                  <button v-if="self" type="button" class="pl-btn pl-btn-sm pl-btn-primary" @click="resolving = t">Resolve</button>
                  <Badge v-else-if="!t.waiting" text="Open" tone="info" />
                </template>
              </div>
            </li>
          </ul>
          <div v-if="ticketPages > 1" class="pager">
            <span class="pl-caption">{{ shownTickets.length }} tickets · page {{ ticketPage }} of {{ ticketPages }}</span>
            <button type="button" class="pl-btn pl-btn-sm" aria-label="Previous page" :disabled="ticketPage <= 1" @click="ticketPage -= 1">Previous</button>
            <button type="button" class="pl-btn pl-btn-sm" aria-label="Next page" :disabled="ticketPage >= ticketPages" @click="ticketPage += 1">Next</button>
          </div>
        </PlCard>

        <SupportTilesCard ref="tilesCard" v-model="tileList" :tickets="tickets" :period="person.period.short" />
      </div>

      <PlCard :title="historyTitle" subtitle="Tickets by the date they were opened · resolved by the date they were resolved">
        <PlTable :columns="SUPPORT_HISTORY_COLUMNS" :rows="historyRows" row-key="period" label="Support by period" empty-text="No periods yet." />
      </PlCard>
    </template>

    <ResolveTicketModal :ticket="resolving" @close="resolving = null" @saved="saved" />
  </div>
</template>

<style scoped>
.pl-grid.two {
  grid-template-columns: repeat(2, minmax(0, 1fr));
}

@media (max-width: 900px) {
  .pl-grid.two {
    grid-template-columns: minmax(0, 1fr);
  }
}

.rows {
  list-style: none;
  margin: 0;
  padding: 0;
  display: grid;
  gap: var(--space-2);
}

.row-item {
  display: flex;
  flex-wrap: wrap;
  justify-content: space-between;
  gap: var(--space-2);
  padding: var(--space-3);
  border: 1px solid var(--border);
  border-radius: var(--radius-md);
}

.text {
  display: grid;
  gap: var(--space-1);
  flex: 1 1 260px;
  min-width: 0;
  overflow-wrap: anywhere;
}

.line,
.actions {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--space-2);
}

.pl-note {
  margin: 0;
}

.subtabs,
.filters {
  display: flex;
}

.filters {
  margin-bottom: var(--space-3);
  overflow-x: auto;
}

.row-item.is-reopened {
  border-color: var(--danger, var(--border));
}

.linkish {
  all: unset;
  cursor: pointer;
  color: var(--brand);
  text-decoration: underline;
  font-weight: 600;
}

.linkish:focus-visible {
  outline: 2px solid var(--focus);
  outline-offset: 2px;
}

.pager {
  display: flex;
  flex-wrap: wrap;
  gap: var(--space-2);
  align-items: center;
  justify-content: flex-end;
  margin-top: var(--space-3);
}
</style>
