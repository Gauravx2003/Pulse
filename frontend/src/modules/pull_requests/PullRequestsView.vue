<script setup>
// Pull requests (reference 7.3 "Screen detail — Pull requests", spec work/pull-requests): signals for
// 1:1s, not a ranking. Managers get Team and Person tabs, an Employee the Person tab only; the period is
// a sprint, a month or All (the dropdown is hidden for All and the PRs are grouped by month). Team: KPIs,
// people, the period table, checks across the team, the comment mix and the PRs merged below the
// standard. Person: KPIs, the pass share per check, the comments they wrote with rewrites, the period
// table, their PRs with a dot per check and the reviews they gave. Every number and class is the
// server's (GET /pull_requests/team and /people/:id). Change tfs-build-attribution-and-pr-cleanup (task 6.1): every
// PR row carries the release pill (release, else target branch), and the Person tab's PR list filters by it
// (`?release=`; the figures stay the whole period's). Task 6.3: while review signals are off for a repo, the Team and
// Person tabs show one line per such repo, and while every repo is off the comment classes, mix and rubber-stamps are
// hidden. Task 6.4: the Build health tab (BuildHealthTab), for everyone who opens this page. Task 6.5: `?pr=<id>`
// (with `section=build`) opens the PR detail, at its build section, as the Action center's dispute item does.
import { computed, nextTick, ref, watch } from 'vue';
import { useRoute, useRouter } from 'vue-router';
import { api } from '@/api/client.js';
import { Badge, StatTile } from '@/kit/index.js';
import { setPerson, usePersonSelectorWhen } from '@/shell/person.js';
import { can } from '@/shell/session.js';
import { useSharedPeriod } from '@/shell/period.js';
import { formatDate } from '@/ui/format.js';
import { PlAlert, PlCard, PlKpiRow, PlLoading, PlPageHeader, PlPeriodControl, PlTable, PlTabs } from '@/ui/index.js';
import { identityCaption, num, pct, val } from '../work/presentation.js';
import { useViewedPerson } from '../work/useViewedPerson.js';
import BuildHealthTab from './BuildHealthTab.vue';
import CheckDots from './CheckDots.vue';
import PrDetailModal from './PrDetailModal.vue';
import PrSource from './PrSource.vue';
import PrStandardModal from './PrStandardModal.vue';
import ReleasePill from './ReleasePill.vue';
import { APPROXIMATE_REASON, approvals, classTone, COMMENT_CLASSES, notEnoughText, periodRange, signalsSummary, sizeText } from './presentation.js';

const TEAM_COLUMNS = [
  { key: 'name', label: 'Person' },
  { key: 'prs', label: 'PRs', num: true },
  { key: 'comp', label: 'PR standard', num: true },
  { key: 'merged', label: 'Merged', num: true },
  { key: 'firstReview', label: '1st review', num: true },
  { key: 'reviews', label: 'Reviews', num: true },
  { key: 'stdPct', label: 'Comments OK', num: true },
  { key: 'stamps', label: 'Rubber-stamp', num: true },
];

/** A period table's Period column sorts by the server's order of the periods, not by the label's text. */
const PERIOD_COLUMN = { key: 'short', label: 'Period', sortBy: 'order' };

const TEAM_HISTORY = [
  PERIOD_COLUMN,
  { key: 'prs', label: 'PRs', num: true },
  { key: 'merged', label: 'Merged', num: true },
  { key: 'comp', label: 'PR standard', num: true },
  { key: 'titles', label: 'Titles OK', num: true },
  { key: 'comments', label: 'Comments', num: true },
];

const PERSON_HISTORY = [
  PERIOD_COLUMN,
  { key: 'prs', label: 'PRs', num: true },
  { key: 'merged', label: 'Merged', num: true },
  { key: 'comp', label: 'PR standard', num: true },
  { key: 'titles', label: 'Titles OK', num: true },
  { key: 'size', label: 'Median size', num: true },
  { key: 'reviews', label: 'Reviews', num: true },
];

const PR_COLUMNS = [
  { key: 'pr', label: 'PR' },
  { key: 'repo', label: 'Repo' },
  { key: 'title', label: 'Title' },
  { key: 'created', label: 'Created', sortBy: 'createdAt' },
  { key: 'lines', label: 'Size', num: true, sortBy: 'size' },
  { key: 'approvals', label: 'Approvals', num: true },
  { key: 'status', label: 'Status' },
  { key: 'checks', label: 'Standard checks', num: true, sortBy: 'passed' },
];

const REVIEW_COLUMNS = [
  { key: 'pr', label: 'PR' },
  { key: 'repo', label: 'Repo' },
  { key: 'title', label: 'Title' },
  { key: 'vote', label: 'Vote' },
  { key: 'comments', label: 'Comments', num: true },
];

const BUILD_HEALTH = 'build-health';

const MANAGER_TABS = [
  { key: 'team', label: 'Team' },
  { key: 'person', label: 'Person' },
  { key: BUILD_HEALTH, label: 'Build health' },
];

const EMPLOYEE_TABS = [
  { key: 'person', label: 'Person' },
  { key: BUILD_HEALTH, label: 'Build health' },
];

/** The People table's columns of the comment mix and rubber-stamps, hidden while every repo's review signals are off. */
const SIGNAL_COLUMNS = new Set(['stdPct', 'stamps']);

const route = useRoute();
const router = useRouter();
const { id: personId } = useViewedPerson();
const { key: sharedKey, periods, kinds } = useSharedPeriod(['sprint', 'month']);

const manager = computed(() => can('team.view', 'all.view'));
const tabs = computed(() => (manager.value ? MANAGER_TABS : EMPLOYEE_TABS));

const tab = computed({
  get() {
    if (route.query.tab === BUILD_HEALTH) {
      return BUILD_HEALTH;
    }

    return manager.value && route.query.tab !== 'person' ? 'team' : 'person';
  },
  set(value) {
    router.replace({ query: { ...route.query, tab: value } });
  },
});

// The top-bar person selector shows on the Person tab only: Team and the other tabs are not one person's.
usePersonSelectorWhen(() => tab.value === 'person');

const buildHealth = computed(() => tab.value === BUILD_HEALTH);

// All is this screen's own choice: the shared period carries to other screens, All does not.
const all = ref(false);
const periodKey = computed(() => (all.value ? 'all' : sharedKey.value));

/** Build health reads the chosen sprint or month as dates; All is not offered there. */
const buildRange = computed(() => periodRange(periods.value, sharedKey.value));

const buildPeriodLabel = computed(() => {
  const lists = [...(periods.value?.sprints ?? []), ...(periods.value?.months ?? [])];

  return lists.find((p) => p.key === sharedKey.value)?.short ?? '';
});

const team = ref(null);
const person = ref(null);
const error = ref('');
const detailId = ref(null);
const detailSection = ref(null);

/** The person Build health opens on (the Person tab's Build / pipeline check), cleared once applied. */
const buildFocus = ref(null);

/** "Prit's" for the Build / pipeline link, "their" without a name. */
const personFirst = computed(() => {
  const first = person.value?.person?.name?.split(' ')[0];

  return first ? `${first}'s` : 'their';
});

/** The Build / pipeline check of the Person tab: Build health, on this person's failed PR builds of the period. */
function openBuilds() {
  buildFocus.value = { id: personId.value, name: person.value?.person?.name ?? null };
  tab.value = BUILD_HEALTH;
}

/** Bumped when a build decision changes, so the Build health tab reads its figures again. */
const buildRevision = ref(0);

function changed() {
  buildRevision.value += 1;
  load();
}
const standardOpen = ref(false);

/** The Person tab's release filter: a pill of the period ('' lists every PR). */
const release = ref('');

/**
 * The person's PRs the figures are over: the server's own count (`stats.mine`), which leaves out drafts and Abandoned
 * PRs as the Team tab's PRs column does. The PR list still shows those, and the release filter does not change it.
 */
const periodPrCount = computed(() => (val(person.value?.stats)?.mine ?? []).length);

let request = 0;

// another person or period has other pills, so the filter starts over
watch([personId, periodKey], () => {
  release.value = '';
  prQuery.value = '';
  checkFilter.value = '';
});

watch([tab, personId, periodKey, release], load, { immediate: true });

async function load() {
  if (buildHealth.value || !periodKey.value || (tab.value === 'person' && !personId.value)) {
    return;
  }

  const mine = ++request;

  error.value = '';

  try {
    const body =
      tab.value === 'team'
        ? await api.get('/pull_requests/team', { query: { period: periodKey.value } })
        : await api.get(`/pull_requests/people/${personId.value}`, { query: { period: periodKey.value, release: release.value || null } });

    if (mine === request) {
      if (tab.value === 'team') {
        team.value = body;
      } else {
        person.value = body;
      }
    }
  } catch (e) {
    if (mine === request) {
      error.value = e.message || 'Pull requests could not be loaded.';
    }
  }
}

const current = computed(() => (buildHealth.value ? null : tab.value === 'team' ? team.value : person.value));
const standard = computed(() => current.value?.standard ?? null);
const target = computed(() => standard.value?.target ?? 85);
const periodLabel = computed(() => (all.value ? 'All' : current.value?.period?.short ?? ''));

const title = computed(() => {
  if (buildHealth.value) {
    return 'Pull requests · Build health';
  }

  if (tab.value === 'team') {
    return `Pull requests · ${team.value?.team ? `${team.value.team} team` : 'Team'}`;
  }

  return person.value?.person?.name ?? 'Pull requests';
});

const caption = computed(() =>
  buildHealth.value
    ? `Failed PR builds by cause, and nightly regressions on the shared branches · ${buildPeriodLabel.value}`
    : tab.value === 'team'
    ? `From Microsoft TFS (Azure DevOps Server) and GitHub · checked against the PR standard and the review comment standard · ${periodLabel.value}`
    : identityCaption(person.value?.person),
);

const historyTitle = computed(() => (sharedKey.value?.startsWith('s:') && !all.value ? 'Sprint by sprint' : 'Month by month'));

function compTone(value) {
  const v = val(value);

  return v === null ? '' : v >= target.value ? 'ok' : 'accent';
}

// ------------------------------------------------------------------ team

const teamStats = computed(() => val(team.value?.stats) ?? {});

const teamRows = computed(() =>
  (team.value?.people ?? []).map((p) => ({
    id: p.id,
    name: p.name,
    prs: num(p.prs, 0),
    comp: pct(p.comp),
    merged: num(p.merged, 0),
    firstReview: val(p.firstReview) !== null ? `${num(p.firstReview)} h` : '—',
    reviews: num(p.reviews, 0),
    stdPct: notEnoughText(p.commentSample) || pct(p.stdPct),
    stamps: notEnoughText(p.stampSample) || num(p.stamps, 0),
  })),
);

const teamHistory = computed(() =>
  (team.value?.history ?? []).map((h, i) => ({
    order: i,
    period: h.period,
    short: h.short,
    prs: num(h.prs, 0),
    merged: num(h.merged, 0),
    comp: pct(h.comp),
    titles: pct(h.titlePct),
    comments: num(h.comments, 0),
  })),
);

const checkBars = computed(() =>
  (val(teamStats.value.checks) ?? []).map((c) => ({ key: c.k, label: c.l, passed: c.p, judged: c.n, width: c.n ? `${(c.p / c.n) * 100}%` : '0%' })),
);

function mix(classes) {
  const counts = val(classes) ?? {};
  const total = Object.values(counts).reduce((a, n) => a + n, 0);

  return COMMENT_CLASSES.map((c) => ({ ...c, count: counts[c.key] ?? 0, width: total ? `${((counts[c.key] ?? 0) / total) * 100}%` : '0%' }));
}

const teamMix = computed(() => mix(teamStats.value.commentClasses));

/** The team's repos whose review signals are off, and whether every repo is. */
const teamSignals = computed(() => signalsSummary(team.value?.reviewSignals));

const teamColumns = computed(() => (teamSignals.value.allOff ? TEAM_COLUMNS.filter((c) => !SIGNAL_COLUMNS.has(c.key)) : TEAM_COLUMNS));

const belowRows = computed(() =>
  (team.value?.belowStandard ?? []).map((d) => ({
    ...source(d.pr),
    id: d.id,
    title: d.pr.title,
    release: d.pr.release,
    targetBranch: d.pr.targetBranch,
    created: formatDate(val(d.pr.openedAt)),
    createdAt: timestamp(d.pr.openedAt),
    passed: passedChecks(d.checks, d.pr.isDraft),
    approvals: approvals(d),
    status: d.pr.status,
    checks: d.checks,
  })),
);

// ------------------------------------------------------------------ detail

/** A PR row's sort key for its Created column: the opening time in ms, or null. */
function timestamp(value) {
  const ms = Date.parse(val(value) ?? '');

  return Number.isFinite(ms) ? ms : null;
}

/** A PR row's sort key for its checks: how many it passes; none for a draft, which is not scored. */
function passedChecks(checks, draft) {
  return draft || !Array.isArray(checks) ? null : checks.filter((c) => c.state === 'pass').length;
}

/** The PR searches of the Team and Person tabs: a PR matches on its number, repo, title, release or target branch. */
const belowQuery = ref('');
const prQuery = ref('');

/**
 * The Person tab's check filter: a standard check's key ('' for none) and whether its PRs that failed or passed it are
 * listed. A draft is never scored, so it is left out while a check is chosen; a pending or N/A check is neither.
 */
const checkFilter = ref('');
const checkResult = ref('fail');

function checkMatches(row) {
  if (!checkFilter.value) {
    return true;
  }

  return !row.draft && (row.checks ?? []).some((c) => c.k === checkFilter.value && c.state === checkResult.value);
}

function matches(row, query) {
  const q = query.trim().toLowerCase().replace(/^[#!]/, '');

  return !q || [row.pr, row.repo, row.title, row.release, row.targetBranch].some((v) => v !== null && v !== undefined && String(v).toLowerCase().includes(q));
}

const belowShown = computed(() => belowRows.value.filter((row) => matches(row, belowQuery.value)));

/** Opens a PR's detail; `section: 'build'` scrolls to its build section. */
function openDetail(id, section = null) {
  detailSection.value = section;
  detailId.value = id;
}

// `?pr=<id>&section=build` (the Action center's dispute item) opens the detail at once
watch(
  () => route.query.pr,
  (id) => {
    if (typeof id === 'string' && id) {
      openDetail(id, route.query.section === 'build' ? 'build' : null);
    }
  },
  { immediate: true },
);

function closeDetail() {
  detailId.value = null;
  detailSection.value = null;

  if (route.query.pr || route.query.section) {
    const rest = { ...route.query };

    delete rest.pr;
    delete rest.section;
    router.replace({ query: rest });
  }
}

function openPerson(row) {
  setPerson(row.id);
  tab.value = 'person';
}

// ------------------------------------------------------------------ person

const stats = computed(() => val(person.value?.stats) ?? {});
const view = computed(() => val(person.value?.view) ?? {});
const personMix = computed(() => mix(view.value.comments?.classes));
const rewrites = computed(() => (view.value.comments?.items ?? []).filter((c) => val(c.rewrite)).slice(0, 6));

/** The repos of the person's PRs and reviews, so the notice lists only those (every repo when the rows carry none). */
const personRepos = computed(() => new Set([...(view.value.prs ?? []), ...(view.value.reviews ?? [])].map((r) => r.repo).filter(Boolean)));

const personSignals = computed(() => signalsSummary(person.value?.reviewSignals, personRepos.value));

/**
 * The PR, source and size cells of a PR row: number, tool badge and deep link, Draft, and the size ("approximate"
 * when it is the file count).
 */
function source(p) {
  const size = sizeText(p);

  return {
    pr: p.number,
    tool: p.tool,
    repo: val(p.repo) ?? '—',
    url: val(p.url),
    draft: Boolean(p.isDraft),
    lines: size.text,
    size: Number(p.sizeApproximate ? p.filesChanged : p.linesChanged) || 0,
    approximate: size.approximate,
  };
}

function prRow(p) {
  return {
    ...source(p),
    id: p.id,
    title: p.title,
    release: p.release,
    targetBranch: p.targetBranch,
    suggested: val(p.suggestedTitle),
    created: formatDate(val(p.openedAt)),
    createdAt: timestamp(p.openedAt),
    passed: passedChecks(p.checks, p.isDraft),
    approvals: num(p.approvals, 0),
    status: p.status,
    checks: p.checks,
  };
}

const prGroups = computed(() => {
  const groups =
    all.value && person.value?.groups
      ? person.value.groups.map((g) => ({ label: g.month, rows: g.prs.map(prRow) }))
      : [{ label: '', rows: (view.value.prs ?? []).map(prRow) }];

  if (!prQuery.value.trim() && !checkFilter.value) {
    return groups;
  }

  return groups
    .map((g) => ({ ...g, rows: g.rows.filter((row) => matches(row, prQuery.value) && checkMatches(row)) }))
    .filter((g) => g.rows.length);
});

/** The checks the filter offers: those of the Standard checks card, in its order. */
const checkOptions = computed(() => (view.value.checkShare ?? []).map((c) => ({ key: c.k, label: c.l })));

/** "No pull requests failed “Linked work item” and match “abc”." when the filters leave nothing. */
const prFilterEmpty = computed(() => {
  const parts = [];

  if (checkFilter.value) {
    const label = checkOptions.value.find((c) => c.key === checkFilter.value)?.label ?? checkFilter.value;

    parts.push(`${checkResult.value === 'fail' ? 'failed' : 'passed'} “${label}”`);
  }

  if (prQuery.value.trim()) {
    parts.push(`match “${prQuery.value.trim()}”`);
  }

  return `No pull requests ${parts.join(' and ')}.`;
});

/** The Pull requests card, scrolled to when a check of the Standard checks card is clicked. */
const prsCard = ref(null);

/** A click on a check of the Standard checks card: list the PRs that failed it, and scroll to them. */
async function showCheck(key) {
  checkFilter.value = key;
  checkResult.value = 'fail';
  await nextTick();

  const smooth = !window.matchMedia?.('(prefers-reduced-motion: reduce)').matches;

  (prsCard.value?.$el ?? prsCard.value)?.scrollIntoView?.({ behavior: smooth ? 'smooth' : 'auto', block: 'start' });
}


const personHistory = computed(() =>
  (person.value?.history ?? []).map((h, i) => ({
    order: i,
    period: h.period,
    short: h.short,
    prs: num(h.prs, 0),
    merged: num(h.merged, 0),
    comp: pct(h.comp),
    titles: num(h.titles, 0),
    size: num(h.size, 0),
    reviews: num(h.reviews, 0),
  })),
);

const reviewRows = computed(() =>
  (view.value.reviews ?? []).map((r) => ({ id: r.id, pr: `${r.number} · ${r.tool}`, repo: val(r.repo) ?? '—', title: r.title, vote: r.vote ?? '—', comments: num(r.comments, 0) })),
);

const prCount = computed(() => (view.value.prs ?? []).length);

/** The release filter's options: the period's distinct pills, from the server. */
const releaseOptions = computed(() => (Array.isArray(person.value?.releases) ? person.value.releases : []));

/** "Not enough data (3 of 10 comments)" in place of the comment mix, "… reviews" in place of the rubber-stamps. */
const commentShort = computed(() => notEnoughText(stats.value.commentSample));
const stampShort = computed(() => notEnoughText(stats.value.stampSample));
</script>

<template>
  <div class="pl-page">
    <PlPageHeader :eyebrow="tab === 'team' ? 'Manager view' : 'Pull requests'" :title="title" :caption="caption">
      <template #actions>
        <PlTabs v-model="tab" :tabs="tabs" label="Pull requests view" />
        <PlPeriodControl v-if="!all || buildHealth" v-model="sharedKey" :kinds="kinds" :periods="periods" />
        <button v-if="!buildHealth" type="button" class="pl-btn pl-btn-sm" :aria-pressed="all" @click="all = !all">{{ all ? 'Back to periods' : 'All' }}</button>
        <button type="button" class="pl-btn pl-btn-sm" @click="standardOpen = true">PR standard</button>
      </template>
    </PlPageHeader>

    <PlAlert v-if="error" badge="Error" tone="danger">
      {{ error }}
      <template #action>
        <button type="button" class="pl-btn pl-btn-sm" @click="load">Retry</button>
      </template>
    </PlAlert>

    <PlLoading v-if="!buildHealth && !current && !error" />

    <!-- team -->
    <template v-if="tab === 'team' && team">
      <PlKpiRow :columns="teamSignals.allOff ? 3 : 5" label="Team pull requests">
        <StatTile eyebrow="PRs raised" :value="num(teamStats.prs, 0)" :foot="`${num(teamStats.merged, 0)} merged`" />
        <StatTile
          eyebrow="PR standard"
          :value="num(teamStats.comp, 0)"
          unit="%"
          :foot="`Target ${target}%`"
          :badge="val(teamStats.comp) !== null ? (teamStats.comp >= target ? 'On target' : 'Below target') : ''"
          :badge-tone="compTone(teamStats.comp)"
        />
        <StatTile eyebrow="Title standard" :value="num(teamStats.titlePct, 0)" unit="%" :foot="`${num(teamStats.titles, 0)} of ${num(teamStats.prs, 0)} titles`" />
        <template v-if="!teamSignals.allOff">
          <StatTile eyebrow="Review comments" :value="num(teamStats.stdPct, 0)" unit="%" :foot="`to standard · ${num(teamStats.comments, 0)} comments`" />
          <StatTile eyebrow="Rubber-stamp approvals" :value="num(teamStats.stamps, 0)" foot="Big PRs, no comments" />
        </template>
      </PlKpiRow>

      <PlCard :title="`People · ${periodLabel}`" subtitle="Signals for 1:1s, not a ranking · click a column to sort, a person to open them">
        <PlTable :columns="teamColumns" :rows="teamRows" row-key="id" label="People and their pull requests" sortable clickable empty-text="No pull requests in this period." @row-click="openPerson" />
      </PlCard>

      <PlCard :title="historyTitle">
        <PlTable :columns="TEAM_HISTORY" :rows="teamHistory" row-key="period" label="Team pull requests by period" sortable empty-text="No periods yet." />
      </PlCard>

      <div class="pl-grid two">
        <PlCard title="Checks across the team" subtitle="Which parts of the standard are missed most" :empty="!checkBars.length" empty-text="No PRs judged yet.">
          <ul class="bars">
            <li v-for="c in checkBars" :key="c.key">
              <span>{{ c.label }}</span>
              <span class="pl-meter" aria-hidden="true"><span class="pl-meter-fill" :style="{ width: c.width }" /></span>
              <span class="pl-mono">{{ c.passed }} / {{ c.judged }}</span>
            </li>
          </ul>
        </PlCard>

        <PlCard
          title="Review comments across the team"
          :subtitle="teamSignals.someOff && !teamSignals.allOff ? 'Repos with review signals on' : ''"
          :empty="!teamSignals.someOff && !teamMix.some((c) => c.count)"
          empty-text="No review comments yet."
        >
          <template v-if="!teamSignals.allOff">
            <p v-if="!teamMix.some((c) => c.count)" class="pl-caption">No review comments yet.</p>
            <template v-else>
              <div class="stack" role="img" :aria-label="teamMix.map((c) => `${c.key} ${c.count}`).join(', ')">
                <span v-for="c in teamMix" :key="c.key" :style="{ width: c.width, background: c.color }" />
              </div>
              <ul class="legend">
                <li v-for="c in teamMix" :key="c.key"><Badge :text="c.key" :tone="c.tone" /><span class="pl-mono">{{ c.count }}</span></li>
              </ul>
            </template>
          </template>
          <ul v-if="teamSignals.someOff" class="signals" aria-label="Repos with review signals off">
            <li v-for="s in teamSignals.off" :key="s.repo" data-test="review-signals-off"><span class="pl-mono">{{ s.repo }}</span> · {{ s.text }}</li>
          </ul>
        </PlCard>
      </div>

      <PlCard title="Merged without meeting the standard" subtitle="Lowest first · click a column to sort, a PR for its checks" :empty="!belowRows.length" empty-text="Every merged PR met the standard.">
        <template #actions>
          <input v-model="belowQuery" class="pl-input is-sm search" type="search" placeholder="Search PR, repo, title or release" aria-label="Search PRs merged below the standard" data-test="below-search" />
        </template>
        <PlTable
          :columns="PR_COLUMNS"
          :rows="belowShown"
          row-key="id"
          label="PRs merged below the standard"
          sortable
          clickable
          :empty-text="`No PRs match “${belowQuery.trim()}”.`"
          @row-click="openDetail($event.id)"
        >
          <template #cell-title="{ row }">
            <div>{{ row.title }} <ReleasePill :pr="row" /></div>
          </template>
          <template #cell-pr="{ row }"><PrSource :row="row" /></template>
          <template #cell-lines="{ row }">
            <span class="pl-mono">{{ row.lines }}</span>
            <Badge v-if="row.approximate" text="Approximate" tone="accent" :title="APPROXIMATE_REASON" />
          </template>
          <template #cell-checks="{ row }">
            <span v-if="row.draft" class="pl-caption">Not scored · draft</span>
            <CheckDots v-else :checks="row.checks" />
          </template>
        </PlTable>
      </PlCard>
    </template>

    <!-- person -->
    <template v-if="tab === 'person' && person">
      <PlKpiRow :columns="5" label="Pull requests of the person">
        <StatTile eyebrow="PRs raised" :value="num(periodPrCount, 0)" :foot="`${num(stats.merged, 0)} merged · ${num(stats.active, 0)} in review`" />
        <StatTile
          eyebrow="PR standard"
          :value="num(stats.comp, 0)"
          unit="%"
          :foot="`Target ${target}%`"
          :badge="val(stats.comp) !== null ? (stats.comp >= target ? 'On target' : 'Below target') : ''"
          :badge-tone="compTone(stats.comp)"
        />
        <StatTile eyebrow="Title standard" :value="num(stats.title, 0)" :unit="`/ ${num(periodPrCount, 0)}`" :foot="`${num(periodPrCount - (val(stats.title) ?? 0), 0)} to fix`" />
        <StatTile eyebrow="Median size" :value="num(stats.size, 0)" unit="lines" :foot="`${num(stats.big, 0)} over ${num(standard?.maxLines, 0)}`" />
        <StatTile
          eyebrow="Review comments"
          :value="num((val(stats.cm) ?? []).length, 0)"
          :foot="`on ${num((val(stats.rv) ?? []).length, 0)} PRs · ${personSignals.allOff ? 'review signals off' : stampShort ? `rubber-stamps: ${stampShort}` : `${num(stats.stamps, 0)} rubber-stamps`}`"
        />
      </PlKpiRow>

      <div class="pl-grid two">
        <PlCard :title="`Standard checks · ${periodLabel}`" subtitle="Share of their PRs passing each check · in-review checks are left out · click a check to list the PRs that failed it" :empty="!(view.checkShare ?? []).length" empty-text="No PRs in this period.">
          <ul class="bars">
            <li v-for="c in view.checkShare ?? []" :key="c.k">
              <button
                v-if="c.k === 'build'"
                type="button"
                class="check-link"
                data-test="check-build-link"
                :title="`See ${personFirst} PR builds in Build health`"
                @click="openBuilds"
              >
                {{ c.l }} <span aria-hidden="true">→</span><span class="pl-sr-only">: see {{ personFirst }} failed PR builds in Build health</span>
              </button>
              <button
                v-else
                type="button"
                class="check-link"
                data-test="check-filter-link"
                :title="`List the PRs that failed “${c.l}”`"
                @click="showCheck(c.k)"
              >
                {{ c.l }}<span class="pl-sr-only">: list the PRs that failed it</span>
              </button>
              <span class="pl-meter" aria-hidden="true"><span class="pl-meter-fill" :style="{ width: `${val(c.pct) ?? 0}%` }" /></span>
              <span class="pl-mono">{{ pct(c.pct) }}</span>
            </li>
          </ul>
        </PlCard>

        <PlCard
          :title="`Review comments ${person.person?.name?.split(' ')[0] ?? ''} wrote`"
          :subtitle="personSignals.someOff && !personSignals.allOff ? 'Repos with review signals on' : ''"
          :empty="!personSignals.someOff && !personMix.some((c) => c.count)"
          empty-text="No review comments in this period."
        >
          <template #actions>
            <button type="button" class="pl-btn pl-btn-sm" @click="standardOpen = true">Comment standard</button>
          </template>
          <template v-if="!personSignals.allOff">
            <p v-if="commentShort" class="pl-caption" data-test="comment-mix-short">{{ commentShort }}</p>
            <p v-else-if="!personMix.some((c) => c.count)" class="pl-caption">No review comments in this period.</p>
            <ul v-else class="legend">
              <li v-for="c in personMix" :key="c.key"><Badge :text="c.key" :tone="c.tone" /><span class="pl-mono">{{ c.count }}</span></li>
            </ul>
          </template>
          <ul v-if="personSignals.someOff" class="signals" aria-label="Repos with review signals off">
            <li v-for="s in personSignals.off" :key="s.repo" data-test="review-signals-off"><span class="pl-mono">{{ s.repo }}</span> · {{ s.text }}</li>
          </ul>
          <div v-if="rewrites.length && !personSignals.allOff" class="rewrites">
            <div class="pl-eyebrow">Rewrite to the standard</div>
            <div v-for="(c, i) in rewrites" :key="i" class="rewrite">
              <div><Badge :text="c.class" :tone="classTone(c.class)" /> <span class="pl-mono">{{ c.number }}</span> “{{ c.body }}”</div>
              <div class="pl-caption">Try: {{ c.rewrite }}</div>
            </div>
          </div>
        </PlCard>
      </div>

      <PlCard v-if="!all" :title="historyTitle">
        <PlTable :columns="PERSON_HISTORY" :rows="personHistory" row-key="period" label="Pull requests by period" sortable empty-text="No periods yet." />
      </PlCard>

      <PlCard
        ref="prsCard"
        class="prs-card"
        data-test="person-prs"
        :title="`Pull requests · ${periodLabel}`"
        subtitle="Click a column to sort, a PR for its checks, reviewers and comments"
        :empty="!prCount"
        :empty-text="release ? `No pull requests for ${release} in this period.` : 'No pull requests in this period.'"
      >
        <template #actions>
          <input v-model="prQuery" class="pl-input is-sm search" type="search" placeholder="Search PR, repo, title or release" aria-label="Search pull requests" data-test="pr-search" />
          <select v-if="releaseOptions.length || release" v-model="release" class="pl-input is-sm" aria-label="Release" data-test="release-filter">
            <option value="">All releases</option>
            <option v-for="r in releaseOptions" :key="r" :value="r">→ {{ r }}</option>
          </select>
          <select v-if="checkOptions.length" v-model="checkFilter" class="pl-input is-sm" aria-label="Standard check" data-test="check-filter">
            <option value="">All checks</option>
            <option v-for="c in checkOptions" :key="c.key" :value="c.key">{{ c.label }}</option>
          </select>
          <select v-if="checkFilter" v-model="checkResult" class="pl-input is-sm" aria-label="Check result" data-test="check-result">
            <option value="fail">Failed</option>
            <option value="pass">Passed</option>
          </select>
        </template>
        <p v-if="!prGroups.length" class="pl-caption" data-test="pr-search-empty">{{ prFilterEmpty }}</p>
        <div v-for="g in prGroups" :key="g.label" class="group">
          <div v-if="g.label" class="pl-eyebrow">{{ g.label }}</div>
          <PlTable :columns="PR_COLUMNS" :rows="g.rows" row-key="id" :label="`Pull requests ${g.label}`" sortable clickable @row-click="openDetail($event.id)">
            <template #cell-title="{ row }">
              <div>{{ row.title }} <ReleasePill :pr="row" /></div>
              <div v-if="row.suggested" class="pl-caption">Try: <span class="pl-mono">{{ row.suggested }}</span></div>
            </template>
            <template #cell-pr="{ row }"><PrSource :row="row" /></template>
            <template #cell-lines="{ row }">
              <span class="pl-mono">{{ row.lines }}</span>
              <Badge v-if="row.approximate" text="Approximate" tone="accent" :title="APPROXIMATE_REASON" />
            </template>
            <template #cell-checks="{ row }">
              <span v-if="row.draft" class="pl-caption">Not scored · draft</span>
              <CheckDots v-else :checks="row.checks" />
            </template>
          </PlTable>
        </div>
      </PlCard>

      <PlCard :title="`Reviews given · ${periodLabel}`" subtitle="Counts toward Collaboration" :empty="!reviewRows.length" empty-text="No reviews given in this period.">
        <PlTable :columns="REVIEW_COLUMNS" :rows="reviewRows" row-key="id" label="Reviews given" sortable clickable @row-click="openDetail($event.id)" />
      </PlCard>
    </template>

    <!-- build health -->
    <BuildHealthTab
      v-if="buildHealth"
      :range="buildRange"
      :period-label="buildPeriodLabel"
      :revision="buildRevision"
      :focus="buildFocus"
      @open-pr="openDetail($event, 'build')"
      @focused="buildFocus = null"
    />

    <PrDetailModal :pr-id="detailId" :section="detailSection" @close="closeDetail" @changed="changed" />
    <PrStandardModal :open="standardOpen" :standard="standard" @close="standardOpen = false" />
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

.bars,
.legend {
  list-style: none;
  margin: 0;
  padding: 0;
  display: grid;
  gap: var(--space-2);
}

.bars li {
  display: grid;
  grid-template-columns: minmax(0, 1.4fr) minmax(0, 1fr) auto;
  align-items: center;
  gap: var(--space-2);
}

.prs-card {
  /* clear of the sticky page header when scrolled to */
  scroll-margin-top: var(--space-6, 24px);
}

.check-link {
  justify-self: start;
  padding: 0;
  border: 0;
  background: none;
  font: inherit;
  text-align: left;
  color: var(--accent-ink);
  cursor: pointer;
}

.check-link:hover,
.check-link:focus-visible {
  text-decoration: underline;
}

.legend li {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: var(--space-2);
}

.stack {
  display: flex;
  height: 16px;
  border-radius: var(--radius-sm);
  overflow: hidden;
  background: var(--surface-sunken);
  margin-bottom: var(--space-3);
}

.signals {
  list-style: none;
  margin: var(--space-2) 0 0;
  padding: 0;
  display: grid;
  gap: var(--space-1);
  color: var(--ink-muted);
  font-size: 0.8125rem;
  overflow-wrap: anywhere;
}

.rewrites {
  display: grid;
  gap: var(--space-2);
  margin-top: var(--space-3);
}

.rewrite {
  overflow-wrap: anywhere;
}

.search {
  width: 220px;
  max-width: 100%;
}

.group {
  display: grid;
  gap: var(--space-2);
  margin-bottom: var(--space-3);
}
</style>
