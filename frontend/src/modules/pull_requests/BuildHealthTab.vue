<script setup>
// The Build health tab of the Pull requests page (change tfs-build-attribution-and-pr-cleanup, task 6.4, spec
// work/build-health "Build health summary"): GET /pull_requests/build-health?from&to for the chosen period.
// - Own PR breaks: counted breaks by category, excluded failures by reason (a pie), open disputes, counted breaks by
//   person (a pie; a slice filters Failed PR builds) and each break, linking to its PR (the server lists only the PRs
//   the user can see).
// - Passed PR builds: a KPI (passed and the pass rate of judged builds) and the Passed chip of the PR builds table.
// - The passed, counted and excluded KPIs each read " / N": N is every PR build that ran (passed + counted + excluded).
// - People · Build health: one row per author the user may see, most own breaks first, with their passed and judged PR
//   builds, excluded failures and open disputes. A row filters the PR builds table to that person ("Person: <name> ×").
// - People · Build health: Person | Build breakdown (a stacked bar of passed, own breaks and excluded with the counts) |
//   Pass % | Open disputes (only when someone has one). Sort pills order it by Pass %, Passed, Breaks, Total builds or
//   Excluded (largest first; again for smallest first); the server's order until one is picked.
// - PR builds table: Failed (default), Passed or All, with counts; the title follows the chip. Each PR shows its repo
//   and build definition, and "Multi-repo" when its Jira ticket has failed PR builds in two or more repos.
// - By PR / By Jira ticket: the second groups the shown PR builds by their Jira key, with every PR build of that ticket
//   in the period side by side (repo, PR, passed or failed, category); tickets failing in several repos come first.
// - Nightly regressions: "n green · m failing" by each definition's latest run, with All / Failing / Green chips.
// - Nightly regressions: one row per definition and shared branch (last green, red streak, failing and flaky counts).
//   A row opens its latest run (GET .../build-health/:definition/:branch/runs/:id): failed tests, new failures, flaky
//   tests and, for a red run with new commits, the commit range and the PRs merged in it, labelled "context, not
//   attribution". Nothing in this section names a person.
// Every number is the server's.
import { computed, nextTick, ref, watch } from 'vue';
import { api } from '@/api/client.js';
import { can } from '@/shell/session.js';
import { Badge, StatTile } from '@/kit/index.js';
import { formatDate } from '@/ui/format.js';
import { PlAlert, PlCard, PlKpiRow, PlLoading, PlModal, PlTable, PlTabs } from '@/ui/index.js';
import { initials, num, val } from '../work/presentation.js';
import BuildPie from './BuildPie.vue';
import { ATTRIBUTIONS, categoryLabel } from './presentation.js';

const props = defineProps({
  /** `{from, to}` of the chosen period; null asks for the server's default (the current month). */
  range: { type: Object, default: null },
  periodLabel: { type: String, default: '' },
  /** Changes when a build decision was made elsewhere on the page: the figures are read again. */
  revision: { type: Number, default: 0 },
  /**
   * `{id, name}` to open on (the Person tab's Build / pipeline check): once read, the PR builds table shows that
   * person's failed builds and scrolls into view; `focused` tells the page it was applied.
   */
  focus: { type: Object, default: null },
});

const emit = defineEmits(['open-pr', 'focused']);

/**
 * Team-level breakdowns (counted breaks by person, People · Build health) are for managers (team.view or all.view, as
 * the Team tab); an Employee, who sees their own builds only, gets the KPIs, the reasons, their PR builds and nightly.
 */
const manager = computed(() => can('team.view', 'all.view'));

const BREAK_COLUMNS = [
  { key: 'number', label: 'PR' },
  { key: 'repo', label: 'Repo' },
  { key: 'title', label: 'Title' },
  { key: 'author', label: 'Author' },
  { key: 'category', label: 'Category' },
  { key: 'attribution', label: 'Attribution' },
];

/** People · Build health's sorts: a pill per figure, each a row field (Pass % by its value, '—' last). */
const PEOPLE_SORTS = [
  { key: 'rateValue', label: 'Pass %' },
  { key: 'passed', label: 'Passed' },
  { key: 'ownBreaks', label: 'Breaks' },
  { key: 'total', label: 'Total builds' },
  { key: 'excluded', label: 'Excluded' },
];

const TICKET_COLUMNS = [
  { key: 'key', label: 'Jira ticket' },
  { key: 'repos', label: 'Repos' },
  { key: 'builds', label: 'PR builds, by repo' },
];

const NIGHTLY_COLUMNS = [
  { key: 'definition', label: 'Definition' },
  { key: 'branch', label: 'Branch' },
  { key: 'lastGreen', label: 'Last green' },
  { key: 'streak', label: 'Red streak', num: true },
  { key: 'failing', label: 'Failing', num: true },
  { key: 'flaky', label: 'Flaky', num: true },
];

/** The author of a PR whose tool account is not linked to a Pulse person. */
const UNLINKED = 'Unlinked account';

const data = ref(null);
const error = ref('');
let request = 0;

watch(() => [props.range?.from, props.range?.to, props.revision], load, { immediate: true });

// another period has other people: the person filter starts over
watch(() => [props.range?.from, props.range?.to], () => {
  personFilter.value = null;
});

async function load() {
  const mine = ++request;

  error.value = '';

  try {
    const query = props.range ? { from: props.range.from, to: props.range.to } : {};
    const body = await api.get('/pull_requests/build-health', { query });

    if (mine === request) {
      data.value = body;

      if (props.focus?.id) {
        await openOn(props.focus);
      }
    }
  } catch (e) {
    if (mine === request) {
      error.value = e.message || 'Build health could not be loaded.';
    }
  }
}

// ------------------------------------------------------------------ own PR breaks

const own = computed(() => data.value?.ownBreaks ?? null);

const byCategory = computed(() =>
  Object.entries(own.value?.byCategory ?? {})
    .filter(([, n]) => n > 0)
    .map(([category, count]) => ({ category, label: categoryLabel(category), count })),
);

const byReason = computed(() => own.value?.byReason ?? []);

const categoryFoot = computed(() => byCategory.value.map((c) => `${c.count} ${c.label}`).join(' · ') || 'None in this period');

const reasonFoot = computed(() =>
  byReason.value
    .filter((r) => r.count > 0)
    .map((r) => `${r.count} ${r.label}`)
    .join(' · ') || 'None in this period',
);

const breaks = computed(() => own.value?.breaks ?? []);

/** Excluded failures by reason for the pie, each reason on its own colour slot (the server's fixed order). */
const reasonSlices = computed(() =>
  byReason.value.map((r, i) => ({ key: r.reason, label: r.label, count: num(r.count, 0), slot: i })),
);

/** Past this many people plus one the rest fold into "Others": eight colour slots, none repeated. */
const PIE_PEOPLE = 7;

/**
 * Counted breaks by author for the pie: most first, the rest folded into "Others". A person's colour comes from their
 * place by name among the period's authors, so it does not change when a count does. A slice of a linked author
 * filters Failed PR builds to them.
 */
const personSlices = computed(() => {
  const byAuthor = new Map();

  for (const b of breaks.value) {
    if (!b.counted) {
      continue;
    }

    const id = val(b.authorId);
    const key = id ?? 'unlinked';
    const row = byAuthor.get(key) ?? { key, id, label: val(b.authorName) ?? UNLINKED, count: 0 };

    row.count += 1;
    byAuthor.set(key, row);
  }

  const byName = [...byAuthor.values()].sort((a, b) => a.label.localeCompare(b.label));

  byName.forEach((row, i) => {
    row.slot = i;
  });

  const ranked = [...byName].sort((a, b) => b.count - a.count || a.label.localeCompare(b.label));

  if (ranked.length <= PIE_PEOPLE + 1) {
    return ranked;
  }

  const rest = ranked.slice(PIE_PEOPLE);

  return [
    ...ranked.slice(0, PIE_PEOPLE).map((row, i) => ({ ...row, slot: i })),
    { key: 'others', label: `Others (${rest.length} people)`, count: rest.reduce((n, r) => n + r.count, 0), slot: PIE_PEOPLE },
  ];
});

/** A slice of counted breaks shows that person's failed PR builds. */
function pickPerson(slice) {
  buildFilter.value = 'failed';
  filterPerson({ id: slice.id, name: slice.label });
}

// ------------------------------------------------------------------ people

const people = computed(() => (Array.isArray(data.value?.people) ? data.value.people : []));

/** "1 build · 1 test": the own breaks split by category ('' when none). */
function splitText(p) {
  return [
    [count(p.buildScript), 'build'],
    [count(p.test), 'test'],
  ]
    .filter(([n]) => n > 0)
    .map(([n, w]) => `${n} ${w}`)
    .join(' · ');
}

const peopleRows = computed(() =>
  people.value.map((p) => {
    const own = count(p.ownBreaks);
    const judged = count(p.judged);
    // judged = passed + own breaks: a server without `passed` still gives the right count
    const passed = val(p.passed) === null ? Math.max(judged - own, 0) : count(p.passed);

    const excluded = count(p.excluded);

    return {
      id: p.personId,
      name: val(p.name) ?? '—',
      passed,
      ownBreaks: own,
      split: splitText(p),
      judged,
      excluded,
      // every PR build that ran: judged (passed + own breaks) and excluded failures
      total: judged + excluded,
      rate: passRate(passed, judged),
      rateValue: judged > 0 ? passed / judged : null,
      openDisputes: count(p.openDisputes),
    };
  }),
);

/** `{key, desc}` of the picked sort pill; key '' keeps the server's order (most own breaks first). */
const peopleSort = ref({ key: '', desc: true });

/** A pill sorts largest first; the active pill again reverses it. */
function sortPeople(key) {
  peopleSort.value = peopleSort.value.key === key ? { key, desc: !peopleSort.value.desc } : { key, desc: true };
}

const sortedPeople = computed(() => {
  const { key, desc } = peopleSort.value;

  if (!key) {
    return peopleRows.value;
  }

  return [...peopleRows.value].sort((a, b) => {
    const x = a[key];
    const y = b[key];

    // no value (Pass % with nothing judged) goes last either way
    if (x === null || y === null) {
      return x === y ? a.name.localeCompare(b.name) : x === null ? 1 : -1;
    }

    return (desc ? y - x : x - y) || a.name.localeCompare(b.name);
  });
});

/** Open disputes is a column only when someone in the period has one. */
const anyDisputes = computed(() => peopleRows.value.some((r) => r.openDisputes > 0));

const peopleColumns = computed(() => [
  { key: 'name', label: 'Person' },
  { key: 'breakdown', label: 'Build breakdown' },
  { key: 'rate', label: 'Pass %', num: true },
  ...(anyDisputes.value ? [{ key: 'openDisputes', label: 'Open disputes', num: true }] : []),
]);

/** The bar's segments as shares of the person's total builds (none when they have no builds). */
function segments(row) {
  const total = row.total || 1;

  return [
    { key: 'pass', n: row.passed, share: (row.passed / total) * 100 },
    { key: 'break', n: row.ownBreaks, share: (row.ownBreaks / total) * 100 },
    { key: 'excl', n: row.excluded, share: (row.excluded / total) * 100 },
  ].filter((s) => s.n > 0);
}

/** "8 passed, 2 own breaks, 1 excluded of 11 PR builds": the bar's accessible name. */
function breakdownText(row) {
  return `${row.passed} passed, ${row.ownBreaks} own ${row.ownBreaks === 1 ? 'break' : 'breaks'}, ${row.excluded} excluded of ${row.total} PR ${row.total === 1 ? 'build' : 'builds'}`;
}

/** A server count as a number for arithmetic (num() formats it for display). */
function count(value) {
  return Number(val(value)) || 0;
}

/** "90%": passed of judged (numbers), "0%" when none passed, '—' only when nothing was judged. */
function passRate(passed, judged) {
  const p = Number(passed);
  const j = Number(judged);

  return Number.isFinite(p) && Number.isFinite(j) && j > 0 ? `${Math.round((p / j) * 100)}%` : '—';
}

/** Passed PR builds over the period: `{passed, judged, builds}` (judged = passed + counted breaks). */
const passedBuilds = computed(() => data.value?.passedBuilds ?? { passed: 0, judged: 0, builds: [] });

/** Every PR build that ran in the period: passed + counted breaks + excluded failures, shown as " / N" on the KPIs. */
const totalBuilds = computed(() => count(passedBuilds.value.passed) + count(own.value?.counted) + count(own.value?.excluded));
const ofTotal = computed(() => ` / ${num(totalBuilds.value, 0)}`);

const passedFoot = computed(() => {
  const judged = count(passedBuilds.value.judged);

  return judged ? `${passRate(count(passedBuilds.value.passed), judged)} of ${num(judged, 0)} judged · infra, canceled and no-evidence runs left out` : 'No judged PR builds in this period';
});

/** The PR builds table's filter: failed builds (the default), passed ones, or both. */
const buildFilter = ref('failed');

const BUILD_TITLES = { failed: 'Failed PR builds', passed: 'Passed PR builds', all: 'Judged PR builds' };

const BUILD_SUBTITLES = {
  failed: 'Counted and excluded · click a PR for its build evidence',
  passed: 'Build check passed · click a PR for its checks',
  all: 'Passed and failed · excluded failures are marked not counted · click a PR for its build',
};

/** The person the PR builds table is filtered to: `{id, name}`, or null for everyone. */
const personFilter = ref(null);

/** The PR builds card, scrolled to when a person is picked. */
const failedCard = ref(null);

async function filterPerson(row) {
  personFilter.value = personFilter.value?.id === row.id ? null : { id: row.id, name: row.name };

  if (personFilter.value) {
    await nextTick();

    const smooth = !window.matchMedia?.('(prefers-reduced-motion: reduce)').matches;

    (failedCard.value?.$el ?? failedCard.value)?.scrollIntoView?.({ behavior: smooth ? 'smooth' : 'auto', block: 'start' });
  }
}

/** Opens the PR builds table on one person's failed builds (from the Person tab), scrolled into view. */
async function openOn(person) {
  personFilter.value = null;
  buildFilter.value = 'failed';
  buildView.value = 'pr';
  buildQuery.value = '';
  await filterPerson({ id: person.id, name: person.name ?? 'this person' });
  emit('focused');
}

/** A Jira key in a PR title ("Product 10.0.3 | ABC-712 | …"), for a server that does not send `workItemKey`. */
const KEY_IN_TITLE = /\b([A-Z][A-Z0-9]+-\d+)\b/;

/** The PR's linked Jira key: the server's, else the first key in its title; null when it has none. */
function jiraKey(b) {
  const key = val(b.workItemKey);

  if (typeof key === 'string' && key.trim()) {
    return key.trim().toUpperCase();
  }

  return KEY_IN_TITLE.exec(String(val(b.title) ?? ''))?.[1] ?? null;
}

function buildRow(b) {
  const passed = b.attribution === 'passed';

  return {
    id: b.prId,
    number: val(b.number),
    repo: val(b.repo),
    definition: val(b.definitionName),
    jira: jiraKey(b),
    title: val(b.title),
    // an author whose tool account is not linked to a person (only all.view sees those PRs)
    author: val(b.authorName) ?? UNLINKED,
    category: passed ? '—' : categoryLabel(b.category),
    attribution: b.attribution,
    counted: passed || Boolean(b.counted),
    why: val(b.why),
    dispute: val(b.dispute),
    openedAt: val(b.openedAt) ?? '',
  };
}

const mine = (b) => !personFilter.value || val(b.authorId) === personFilter.value.id;

/** The PR builds search: a build matches on its PR number, title, author, category or attribution. */
const buildQuery = ref('');

function found(row) {
  const q = buildQuery.value.trim().toLowerCase().replace(/^[#!]/, '');

  if (!q) {
    return true;
  }

  const fields = [row.number, row.repo, row.definition, row.jira, row.title, row.author, row.category, ATTRIBUTIONS[row.attribution]?.label ?? row.attribution];

  return fields.some((v) => v !== null && v !== undefined && String(v).toLowerCase().includes(q));
}

/** Newest first: the server lists each oldest first. The tab counts follow the search. */
const failedRows = computed(() => [...breaks.value].reverse().filter(mine).map(buildRow).filter(found));

const passedRows = computed(() => [...(passedBuilds.value.builds ?? [])].reverse().filter(mine).map(buildRow).filter(found));

const breakRows = computed(() => {
  if (buildFilter.value === 'passed') {
    return passedRows.value;
  }

  if (buildFilter.value === 'all') {
    return [...failedRows.value, ...passedRows.value].sort((a, b) => b.openedAt.localeCompare(a.openedAt));
  }

  return failedRows.value;
});

const buildTabs = computed(() => [
  { key: 'failed', label: 'Failed', count: failedRows.value.length },
  { key: 'passed', label: 'Passed', count: passedRows.value.length },
  { key: 'all', label: 'All', count: failedRows.value.length + passedRows.value.length },
]);

const buildTitle = computed(() => BUILD_TITLES[buildFilter.value]);

// ------------------------------------------------------------------ by Jira ticket

/** The PR builds table's view: one row per PR, or one row per Jira ticket with its PR builds across repos. */
const buildView = ref('pr');

const VIEW_TABS = [
  { key: 'pr', label: 'By PR' },
  { key: 'ticket', label: 'By Jira ticket' },
];

/**
 * Every PR build of the period the user can see, by Jira key (person filter and search left out: a ticket's PRs in
 * other repos belong beside the one shown). Each repo appears once per PR, failed builds first.
 */
const byTicket = computed(() => {
  const out = new Map();

  for (const b of [...breaks.value, ...(passedBuilds.value.builds ?? [])]) {
    const row = buildRow(b);

    if (!row.jira) {
      continue;
    }

    const list = out.get(row.jira) ?? [];

    if (!list.some((r) => r.id === row.id)) {
      list.push(row);
    }

    out.set(row.jira, list);
  }

  return out;
});

const failedBuild = (row) => row.attribution !== 'passed';

/** The repos in which a Jira ticket has a failed PR build (counted or excluded). */
function failedRepos(key) {
  return [...new Set((byTicket.value.get(key) ?? []).filter(failedBuild).map((r) => r.repo ?? '—'))];
}

/** "ABC-12 has failed PR builds in 2 repos: server, ui": the Multi-repo badge's tooltip; '' below two repos. */
function multiRepoText(key) {
  const repos = key ? failedRepos(key) : [];

  return repos.length >= 2 ? `${key} has failed PR builds in ${repos.length} repos: ${repos.join(', ')}` : '';
}

/**
 * The By Jira ticket rows: the tickets of the PR builds shown (chip, person and search), each with every PR build of
 * the ticket sorted by repo. Tickets failing in 2+ repos first, then those built in 2+ repos, then most failures.
 */
const ticketRows = computed(() => {
  const keys = [...new Set(breakRows.value.map((r) => r.jira).filter(Boolean))];

  return keys
    .map((key) => {
      const builds = [...(byTicket.value.get(key) ?? [])].sort(
        (a, b) => String(a.repo ?? '').localeCompare(String(b.repo ?? '')) || Number(failedBuild(b)) - Number(failedBuild(a)),
      );
      const repos = [...new Set(builds.map((r) => r.repo ?? '—'))];
      const failing = failedRepos(key);

      return { key, builds, repos, failing, failed: builds.filter(failedBuild).length, multi: failing.length >= 2 };
    })
    .sort(
      (a, b) =>
        Number(b.multi) - Number(a.multi) ||
        Number(b.repos.length > 1) - Number(a.repos.length > 1) ||
        b.failed - a.failed ||
        a.key.localeCompare(b.key),
    );
});

/** The shown PR builds with no Jira key, left out of By Jira ticket. */
const unlinkedCount = computed(() => breakRows.value.filter((r) => !r.jira).length);

const multiTickets = computed(() => ticketRows.value.filter((t) => t.multi).length);

const buildEmpty = computed(() => {
  const what = buildTitle.value.charAt(0).toLowerCase() + buildTitle.value.slice(1);

  if (buildQuery.value.trim()) {
    return `No ${what} match “${buildQuery.value.trim()}”${personFilter.value ? ` for ${personFilter.value.name}` : ''}.`;
  }

  return personFilter.value ? `No ${what} for ${personFilter.value.name} in this period.` : `No ${what} in this period.`;
});


// ------------------------------------------------------------------ nightly regressions

const nightly = computed(() => (Array.isArray(data.value?.nightly) ? data.value.nightly : []));

/** "No green run since 1 Dec" when none was green in the period, else the last green run's date. */
function lastGreenText(row) {
  const since = val(row.noGreenSince);
  const green = val(row.lastGreen);

  if (since && !green) {
    return `No green run since ${formatDate(since)}`;
  }

  if (since && green) {
    return `${formatDate(green.startedAt)} · no green run since ${formatDate(since)}`;
  }

  return green ? formatDate(green.startedAt) : '—';
}

/** A definition is green or failing by its latest run (canceled and partial runs are neither). */
function nightlyState(r) {
  const result = val(r.latest)?.result;

  return result === 'succeeded' ? 'green' : result === 'failed' ? 'failing' : 'other';
}

const nightlyCounts = computed(() => ({
  green: nightly.value.filter((r) => nightlyState(r) === 'green').length,
  failing: nightly.value.filter((r) => nightlyState(r) === 'failing').length,
}));

const nightlyFilter = ref('all');

const nightlyTabs = computed(() => [
  { key: 'all', label: 'All', count: nightly.value.length },
  { key: 'failing', label: 'Failing', count: nightlyCounts.value.failing },
  { key: 'green', label: 'Green', count: nightlyCounts.value.green },
]);

const nightlyRows = computed(() =>
  nightly.value.filter((r) => nightlyFilter.value === 'all' || nightlyState(r) === nightlyFilter.value).map((r) => ({
    key: `${r.definitionId}:${r.branch}`,
    row: r,
    definition: val(r.definitionName) ?? r.definitionId,
    branch: r.branch,
    lastGreen: lastGreenText(r),
    streak: num(r.redStreak, 0),
    failing: num(r.failingCount, 0),
    flaky: num(r.flakyCount, 0),
  })),
);

// ------------------------------------------------------------------ run detail

const runOf = ref(null);
const run = ref(null);
const runError = ref('');

async function openRun(item) {
  const row = item.row;
  const latest = val(row.latest);

  runOf.value = row;
  run.value = null;
  runError.value = '';

  if (!latest?.id) {
    runError.value = 'This definition has no finished run to show.';

    return;
  }

  try {
    run.value = await api.get(
      `/pull_requests/build-health/${encodeURIComponent(row.definitionId)}/${encodeURIComponent(row.branch)}/runs/${encodeURIComponent(latest.id)}`,
      { quiet: true },
    );
  } catch (e) {
    runError.value = e.message || 'The run could not be loaded.';
  }
}

function closeRun() {
  runOf.value = null;
  run.value = null;
}

const flakySet = computed(() => new Set(runOf.value?.flaky ?? []));
const newSet = computed(() => new Set(run.value?.newFailures ?? []));

const runTests = computed(() =>
  (run.value?.run?.failedTestDetail ?? []).map((t) => ({ ...t, isNew: newSet.value.has(t.name), isFlaky: flakySet.value.has(t.name) })),
);

const context = computed(() => val(run.value?.context) ?? null);
const commits = computed(() => val(context.value?.commitRange)?.commits ?? []);

const NO_RANGE = {
  same_commit: 'Same commit as the previous run: no new commits, so no commit range or pull request is shown.',
  first_run: 'First run of this definition on this branch: there is no previous run to compare with.',
  not_red: 'This run is green.',
};
</script>

<template>
  <div class="build-health">
    <PlAlert v-if="error" badge="Error" tone="danger">
      {{ error }}
      <template #action>
        <button type="button" class="pl-btn pl-btn-sm" @click="load">Retry</button>
      </template>
    </PlAlert>
    <PlLoading v-if="!data && !error" />

    <template v-if="data">
      <h2 class="pl-h2">Own PR breaks</h2>
      <PlKpiRow :columns="4" label="Own PR breaks">
        <StatTile eyebrow="Passed PR builds" :value="num(passedBuilds.passed, 0)" :unit="ofTotal" :foot="passedFoot" />
        <StatTile eyebrow="Counted breaks" :value="num(own?.counted, 0)" :unit="ofTotal" :foot="categoryFoot" />
        <StatTile eyebrow="Excluded failures" :value="num(own?.excluded, 0)" :unit="ofTotal" :foot="reasonFoot" />
        <StatTile
          eyebrow="Open disputes"
          :value="num(own?.openDisputes, 0)"
          foot="Still counted until a manager decides"
          :badge="own?.openDisputes ? 'Awaiting a decision' : ''"
          badge-tone="warn"
        />
      </PlKpiRow>

      <div class="pl-grid" :class="{ two: manager }">
        <PlCard title="Excluded, by reason" subtitle="Failed builds left out of the PR standard · hover a slice">
          <BuildPie :items="reasonSlices" label="Excluded failures by reason" unit="excluded" empty-text="No excluded failures in this period." />
        </PlCard>

        <PlCard v-if="manager" title="Counted breaks, by person" subtitle="Whose PRs the counted breaks are · click a slice to see their failed PR builds">
          <BuildPie
            :items="personSlices"
            label="Counted breaks by person"
            unit="counted"
            empty-text="No counted breaks in this period."
            @select="pickPerson"
          />
        </PlCard>
      </div>

      <PlCard
        v-if="manager"
        :title="`People · Build health · ${periodLabel}`"
        subtitle="Signals for 1:1s, not a ranking · sort by a figure · click a person to see their PR builds"
      >
        <div class="sort-pills" role="group" aria-label="Sort people by" data-test="people-sort">
          <span class="pl-caption">Sort by</span>
          <button
            v-for="o in PEOPLE_SORTS"
            :key="o.key"
            type="button"
            class="sort-pill"
            :class="{ 'is-on': peopleSort.key === o.key }"
            :aria-pressed="peopleSort.key === o.key"
            @click="sortPeople(o.key)"
          >
            {{ o.label }}<span v-if="peopleSort.key === o.key" class="arrow" :aria-label="peopleSort.desc ? 'largest first' : 'smallest first'">{{ peopleSort.desc ? ' ↓' : ' ↑' }}</span>
          </button>
        </div>
        <PlTable
          :columns="peopleColumns"
          :rows="sortedPeople"
          row-key="id"
          label="People and their PR builds"
          clickable
          empty-text="No PR builds in this period."
          @row-click="filterPerson"
        >
          <template #cell-name="{ row }">
            <span class="who" :aria-current="personFilter?.id === row.id ? 'true' : null">
              <span class="pl-avatar" aria-hidden="true">{{ initials(row.name) }}</span>{{ row.name }}
            </span>
          </template>
          <template #cell-breakdown="{ row }">
            <div class="breakdown" data-test="build-breakdown">
              <div class="bar" role="img" :aria-label="breakdownText(row)" :title="breakdownText(row)">
                <span v-for="seg in segments(row)" :key="seg.key" :class="`seg ${seg.key}`" :style="{ width: `${seg.share}%` }" />
              </div>
              <span class="counts pl-mono" data-test="breakdown-counts">
                <span :class="{ pass: row.passed > 0 }">{{ row.passed }} pass</span> ·
                <span :class="{ brk: row.ownBreaks > 0 }">{{ row.ownBreaks }} {{ row.ownBreaks === 1 ? 'break' : 'breaks' }}</span> ·
                <span>{{ row.excluded }} excl.</span>
                <span class="of"> / {{ row.total }}</span>
              </span>
              <span v-if="row.split" class="pl-caption" data-test="breakdown-split">{{ row.split }}</span>
            </div>
          </template>
          <template #cell-rate="{ row }"><span class="pl-mono" data-test="pass-rate">{{ row.rate }}</span></template>
          <template #cell-openDisputes="{ row }">
            <Badge v-if="row.openDisputes > 0" :text="String(row.openDisputes)" tone="warn" />
            <span v-else class="pl-mono">0</span>
          </template>
        </PlTable>
      </PlCard>

      <PlCard
        ref="failedCard"
        class="failed-builds"
        data-test="failed-pr-builds"
        :title="`${buildTitle} · ${periodLabel}`"
        :subtitle="BUILD_SUBTITLES[buildFilter]"
      >
        <template #actions>
          <input
            v-model="buildQuery"
            class="pl-input is-sm search"
            type="search"
            placeholder="Search PR, title, author"
            aria-label="Search PR builds"
            data-test="builds-search"
          />
          <button
            v-if="personFilter"
            type="button"
            class="filter-pill"
            data-test="person-filter"
            :aria-label="`Person: ${personFilter.name}. Show every person's PR builds`"
            @click="personFilter = null"
          >
            Person: {{ personFilter.name }} <span aria-hidden="true">×</span>
          </button>
        </template>
        <div class="chips">
          <PlTabs v-model="buildFilter" :tabs="buildTabs" label="Show PR builds" />
          <PlTabs v-model="buildView" :tabs="VIEW_TABS" label="Group PR builds" />
        </div>
        <p v-if="!breakRows.length" class="pl-caption" data-test="builds-empty">{{ buildEmpty }}</p>
        <PlTable
          v-else-if="buildView === 'pr'"
          :columns="BREAK_COLUMNS"
          :rows="breakRows"
          row-key="id"
          :label="buildTitle"
          clickable
          @row-click="emit('open-pr', $event.id)"
        >
          <template #cell-number="{ row }">
            <span class="pl-mono pr-number" data-test="pr-number">{{ row.number }}</span>
            <div v-if="row.jira" class="pl-caption pl-mono pr-number" data-test="pr-jira">{{ row.jira }}</div>
          </template>
          <template #cell-repo="{ row }">
            <div class="repo-cell">
              <Badge :text="row.repo ?? '—'" tone="info" data-test="pr-repo" />
              <Badge v-if="multiRepoText(row.jira)" text="Multi-repo" tone="warn" :title="multiRepoText(row.jira)" data-test="multi-repo" />
            </div>
            <div v-if="row.definition" class="pl-caption definition" data-test="pr-definition" :title="row.definition">{{ row.definition }}</div>
          </template>
          <template #cell-attribution="{ row }">
            <Badge
              :text="ATTRIBUTIONS[row.attribution]?.label ?? row.attribution"
              :tone="ATTRIBUTIONS[row.attribution]?.tone ?? ''"
              :title="row.why ?? ''"
            />
            <span v-if="!row.counted" class="pl-caption"> not counted</span>
            <div v-if="row.dispute" class="dispute pl-caption" data-test="dispute-reason" :title="row.dispute.reason">
              “{{ row.dispute.reason }}”<template v-if="val(row.dispute.raisedByName)"> · {{ row.dispute.raisedByName }}</template><template v-if="val(row.dispute.raisedAt)">, {{ formatDate(row.dispute.raisedAt) }}</template>
            </div>
          </template>
        </PlTable>
        <template v-else>
          <p class="pl-caption" data-test="ticket-summary">
            {{ ticketRows.length }} {{ ticketRows.length === 1 ? 'Jira ticket' : 'Jira tickets' }}<template v-if="multiTickets">
              · {{ multiTickets }} failing in more than one repo</template><template v-if="unlinkedCount">
              · {{ unlinkedCount }} {{ unlinkedCount === 1 ? 'PR build' : 'PR builds' }} with no Jira ticket left out</template>
            · every PR build of a ticket in the period is shown beside the others
          </p>
          <p v-if="!ticketRows.length" class="pl-caption" data-test="tickets-empty">None of these PR builds is linked to a Jira ticket.</p>
          <PlTable
            v-else
            :columns="TICKET_COLUMNS"
            :rows="ticketRows"
            row-key="key"
            :label="`${buildTitle} by Jira ticket`"
            :flagged="(t) => t.multi"
          >
            <template #cell-key="{ row }">
              <span class="pl-mono pr-number">{{ row.key }}</span>
              <div v-if="row.multi" class="repo-cell">
                <Badge text="Multi-repo" tone="warn" :title="multiRepoText(row.key)" data-test="multi-repo" />
              </div>
            </template>
            <template #cell-repos="{ row }">
              <span class="pl-mono">{{ row.repos.length }}</span>
              <span class="pl-caption"> · {{ row.failing.length }} failing</span>
            </template>
            <template #cell-builds="{ row }">
              <ul class="ticket-builds" :aria-label="`PR builds of ${row.key}`">
                <li v-for="b in row.builds" :key="b.id">
                  <button
                    type="button"
                    class="ticket-build"
                    :class="{ fail: b.attribution !== 'passed' }"
                    data-test="ticket-build"
                    :aria-label="`${b.repo ?? 'No repo'} ${b.number}: ${ATTRIBUTIONS[b.attribution]?.label ?? b.attribution}. Open the PR`"
                    @click="emit('open-pr', b.id)"
                  >
                    <Badge :text="b.repo ?? '—'" tone="info" />
                    <span class="pl-mono pr-number">{{ b.number }}</span>
                    <Badge
                      :text="ATTRIBUTIONS[b.attribution]?.label ?? b.attribution"
                      :tone="ATTRIBUTIONS[b.attribution]?.tone ?? ''"
                      :title="b.why ?? ''"
                    />
                    <span v-if="b.attribution !== 'passed'" class="pl-caption">{{ b.category }}{{ b.counted ? '' : ' · not counted' }}</span>
                    <span v-if="b.definition" class="pl-caption definition" :title="b.definition">{{ b.definition }}</span>
                  </button>
                </li>
              </ul>
            </template>
          </PlTable>
        </template>
      </PlCard>

      <h2 class="pl-h2">Nightly regressions</h2>
      <p class="pl-caption">
        Scheduled and CI builds on the shared branches. A nightly regression is the team's: it names no one and feeds no one's figures.
      </p>
      <PlCard
        :title="`Definitions · ${periodLabel}`"
        subtitle="Green or failing by each definition's latest run · click a row for it"
        :empty="!nightly.length"
        empty-text="No nightly or CI runs on the shared branches in this period."
      >
        <template v-if="nightly.length" #actions>
          <Badge
            data-test="nightly-summary"
            :text="`${nightlyCounts.green} green · ${nightlyCounts.failing} failing`"
            :tone="nightlyCounts.failing ? 'danger' : 'ok'"
          />
        </template>
        <div class="chips"><PlTabs v-model="nightlyFilter" :tabs="nightlyTabs" label="Show definitions" /></div>
        <p v-if="!nightlyRows.length" class="pl-caption">No {{ nightlyFilter }} definitions in this period.</p>
        <PlTable v-else :columns="NIGHTLY_COLUMNS" :rows="nightlyRows" row-key="key" label="Nightly regressions" clickable @row-click="openRun">
          <template #cell-branch="{ row }"><span class="pl-mono">{{ row.branch }}</span></template>
          <template #cell-streak="{ row }">
            <Badge v-if="Number(row.streak) > 0" :text="String(row.streak)" tone="danger" />
            <span v-else class="pl-mono">0</span>
          </template>
        </PlTable>
      </PlCard>
    </template>

    <PlModal :open="!!runOf" size="lg" :title="runOf ? `${val(runOf.definitionName) ?? runOf.definitionId} · ${runOf.branch}` : 'Run'" @close="closeRun">
      <PlAlert v-if="runError" badge="Error" tone="danger">{{ runError }}</PlAlert>
      <PlLoading v-else-if="!run" />
      <div v-else class="run" data-test="nightly-run">
        <div class="line">
          <Badge :text="run.run.result === 'failed' ? 'Red' : run.run.result === 'succeeded' ? 'Green' : run.run.result" :tone="run.run.result === 'failed' ? 'danger' : run.run.result === 'succeeded' ? 'ok' : ''" />
          <span class="pl-caption">Started {{ formatDate(run.run.startedAt) }}</span>
          <span v-if="run.run.commitId" class="pl-caption">commit <span class="pl-mono">{{ String(run.run.commitId).slice(0, 8) }}</span></span>
          <span v-if="run.run.category" class="pl-caption">· {{ categoryLabel(run.run.category) }}</span>
        </div>

        <section aria-labelledby="run-tests">
          <h3 id="run-tests" class="pl-h3">Failed tests · {{ runTests.length }}</h3>
          <p v-if="!runTests.length" class="pl-caption">No failed tests were captured for this run.</p>
          <ul class="list">
            <li v-for="t in runTests" :key="t.name" class="test">
              <div class="line">
                <span class="pl-mono">{{ t.name }}</span>
                <Badge v-if="t.isNew" text="New failure" tone="danger" />
                <Badge v-if="t.isFlaky" text="Flaky" tone="warn" />
              </div>
              <div v-if="t.message" class="pl-caption msg">{{ t.message }}</div>
            </li>
          </ul>
          <p v-if="run.run.testsTruncated" class="pl-caption">More failed tests not shown.</p>
        </section>

        <section aria-labelledby="run-new">
          <h3 id="run-new" class="pl-h3">New failures · {{ (run.newFailures ?? []).length }}</h3>
          <p class="pl-caption">
            <template v-if="(run.newFailures ?? []).length">Failed in this run, not in the previous one: <span class="pl-mono">{{ run.newFailures.join(', ') }}</span></template>
            <template v-else>No test failed here that passed in the previous run.</template>
          </p>
          <p class="pl-caption">
            Flaky on this definition:
            <template v-if="(runOf?.flaky ?? []).length"><span class="pl-mono">{{ runOf.flaky.join(', ') }}</span> (failed on a commit it also built green)</template>
            <template v-else>none</template>
          </p>
        </section>

        <section aria-labelledby="run-context" class="context" data-test="run-context">
          <h3 id="run-context" class="pl-h3">Context, not attribution</h3>
          <p class="pl-caption">What changed between the previous run and this one. Nobody is named as the cause, and no one's figures change.</p>
          <p v-if="context && NO_RANGE[context.reason]" class="pl-caption">{{ NO_RANGE[context.reason] }}</p>
          <template v-else-if="context">
            <div class="pl-eyebrow">Commit range</div>
            <p v-if="context.rangeUnavailable" class="pl-caption">The commit range can't be read right now (TFS is not connected or the read failed).</p>
            <ul v-else class="list">
              <li v-for="c in commits" :key="c.commitId" class="line">
                <span class="pl-mono">{{ String(c.commitId).slice(0, 8) }}</span><span>{{ c.message }}</span>
              </li>
            </ul>
            <p v-if="val(context.commitRange)?.truncated" class="pl-caption">More commits not shown.</p>
            <div class="pl-eyebrow">Pull requests merged into {{ runOf?.branch }} in the range</div>
            <p v-if="!(context.prs ?? []).length" class="pl-caption">None.</p>
            <ul v-else class="list">
              <li v-for="p in context.prs" :key="p.id" class="line">
                <span class="pl-mono">{{ p.number }}</span><span>{{ p.title }}</span><span class="pl-caption">merged {{ formatDate(p.mergedAt) }}</span>
              </li>
            </ul>
          </template>
        </section>
      </div>
      <template #actions>
        <a v-if="run && val(run.run.url)" class="pl-btn" :href="run.run.url" target="_blank" rel="noopener noreferrer">Open the build in TFS</a>
        <button type="button" class="pl-btn pl-btn-primary" @click="closeRun">Close</button>
      </template>
    </PlModal>
  </div>
</template>

<style scoped>
.build-health {
  display: grid;
  gap: var(--space-4);
}

.pl-grid.two {
  grid-template-columns: repeat(2, minmax(0, 1fr));
}

.who {
  display: inline-flex;
  align-items: center;
  gap: var(--space-2);
}

.who[aria-current='true'] {
  font-weight: 600;
}

/* a PR number stays on one line, however long the titles beside it ("!8592", never "!" over "8592") */
.pr-number {
  white-space: nowrap;
}

.dispute {
  /* the dispute's reason under its badge: two lines, the rest on hover and in the PR's build section */
  display: -webkit-box;
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
  overflow: hidden;
  max-width: 40ch;
  margin-top: var(--space-1);
  font-style: italic;
  white-space: normal;
}

.chips {
  display: flex;
  flex-wrap: wrap;
  justify-content: space-between;
  gap: var(--space-2);
  margin-bottom: var(--space-3);
}

.sort-pills {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--space-1);
  margin-bottom: var(--space-3);
}

.sort-pill {
  padding: 0 var(--space-2);
  border: 1px solid var(--border);
  border-radius: var(--radius-pill, 999px);
  background: var(--surface-raised);
  color: var(--ink);
  font: inherit;
  font-size: 0.75rem;
  line-height: 1.75;
  cursor: pointer;
}

.sort-pill.is-on {
  border-color: var(--brand);
  background: var(--brand-soft);
  color: var(--brand-ink);
  font-weight: 600;
}

.sort-pill:focus-visible {
  outline: 2px solid var(--focus);
  outline-offset: 1px;
}

/* the build breakdown: a bar of the person's PR builds (passed ok, own breaks danger, excluded neutral) and its counts */
.breakdown {
  display: grid;
  gap: 2px;
  min-width: 200px;
}

.bar {
  display: flex;
  height: 8px;
  max-width: 260px;
  overflow: hidden;
  border-radius: var(--radius-pill, 999px);
  background: var(--surface-sunken);
}

.seg {
  height: 100%;
}

/* a 1px surface gap between segments, so neighbouring colours never touch */
.seg + .seg {
  box-shadow: inset 1px 0 0 var(--surface-raised);
}

.seg.pass {
  background: var(--ok);
}

.seg.break {
  background: var(--danger);
}

.seg.excl {
  background: var(--border-strong);
}

.counts {
  font-size: 0.8125rem;
  color: var(--ink-muted);
  white-space: nowrap;
}

.counts .pass {
  color: var(--ok-ink);
  font-weight: 600;
}

.counts .brk {
  color: var(--danger-ink);
  font-weight: 600;
}

.repo-cell {
  display: flex;
  flex-wrap: wrap;
  gap: var(--space-1);
  align-items: center;
}

.repo-cell + .definition,
.ticket-build .definition {
  /* the build definition under its repo: one line, the rest on hover */
  display: block;
  max-width: 24ch;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.ticket-builds {
  list-style: none;
  margin: 0;
  padding: 0;
  display: grid;
  gap: var(--space-1);
}

.ticket-build {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--space-2);
  width: 100%;
  padding: 2px var(--space-2);
  border: 1px solid var(--border);
  border-left: 3px solid var(--ok);
  border-radius: var(--radius-sm);
  background: var(--surface-raised);
  color: var(--ink);
  font: inherit;
  text-align: left;
  cursor: pointer;
}

.ticket-build.fail {
  border-left-color: var(--danger);
}

.ticket-build:hover {
  background: var(--surface-sunken);
}

.ticket-build:focus-visible {
  outline: 2px solid var(--focus);
  outline-offset: 1px;
}

.search {
  width: 220px;
  max-width: 100%;
}

.failed-builds {
  /* clear of the sticky page header when scrolled to */
  scroll-margin-top: var(--space-6, 24px);
}

.filter-pill {
  display: inline-flex;
  align-items: center;
  gap: var(--space-1);
  padding: 0 var(--space-2);
  border: 1px solid var(--border-strong);
  border-radius: 999px;
  background: var(--brand-soft);
  color: var(--brand-ink);
  font: inherit;
  font-size: 0.75rem;
  line-height: 1.75;
  white-space: nowrap;
  cursor: pointer;
}

@media (max-width: 900px) {
  .pl-grid.two {
    grid-template-columns: minmax(0, 1fr);
  }
}

.list {
  list-style: none;
  margin: 0;
  padding: 0;
  display: grid;
  gap: var(--space-2);
}

.run {
  display: grid;
  gap: var(--space-3);
}

.line {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--space-2);
  overflow-wrap: anywhere;
}

.test {
  display: grid;
  gap: var(--space-1);
}

.msg {
  overflow-wrap: anywhere;
}

.context {
  display: grid;
  gap: var(--space-2);
  padding-top: var(--space-2);
  border-top: 1px solid var(--border);
}
</style>
