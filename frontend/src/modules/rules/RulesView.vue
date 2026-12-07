<template>
  <div class="pl-page">
    <PlPageHeader eyebrow="Settings" title="Rules & thresholds" caption="Changes apply instantly across every screen.">
      <template #actions>
        <!-- Holiday calendar import (task 16.4): the CSV pipeline's upload, open to rules.manage holders. -->
        <RouterLink class="pl-btn" :to="{ path: '/imports', query: { type: 'holidays' } }">Import holiday calendar</RouterLink>
        <button type="button" class="pl-btn" :disabled="loading || !groups.length" @click="askReset">Reset defaults</button>
        <button v-if="isAdmin" type="button" class="pl-btn" @click="askRecalculate">Recalculate closed periods</button>
      </template>
    </PlPageHeader>

    <PlAlert v-if="loadError" badge="Error" tone="danger">
      {{ loadError }}
      <template #action>
        <button type="button" class="pl-btn pl-btn-sm" @click="load">Retry</button>
      </template>
    </PlAlert>

    <PlCard v-if="loading" title="Rules" loading />

    <template v-else>
      <div class="rule-cards">
        <PlCard v-for="view in mainCards" :key="view.key" :title="view.title" :subtitle="changedLine(view.group)">
          <template v-if="view.group.totalOf || view.group.key === 'pr_standard'" #actions>
            <Badge
              v-if="view.group.totalOf"
              :text="`Total ${formatTotal(view.group.total)}%`"
              :tone="isHundred(view.group.total) ? 'ok' : 'danger'"
            />
            <button v-if="view.group.key === 'pr_standard'" type="button" class="pl-btn pl-btn-sm" @click="previewOpen = true">
              Preview standard
            </button>
          </template>
          <PlAlert v-if="view.group.key === 'index_weights' && !isHundred(view.group.total)" badge="Check">
            Weights total {{ formatTotal(view.group.total) }}%, not 100%. The index is normalized until they do.
          </PlAlert>
          <RuleRow
            v-for="field in view.fields"
            :key="`${field.path}:${revision}`"
            :field="field"
            :disabled="saving.has(view.group.key)"
            :error="errors[field.path] ?? ''"
            @save="(value) => save(view.group, field, value)"
          />
        </PlCard>
      </div>

      <details v-if="advancedCards.length" class="advanced" data-test="advanced-rules">
        <summary class="pl-h2">Advanced &amp; formula bands</summary>
        <p class="pl-caption">
          Bands and weights inside the formulas. They rarely change; every value stays in force while this section is closed.
        </p>
        <div class="rule-cards">
          <PlCard v-for="view in advancedCards" :key="view.key" :title="view.title" :subtitle="changedLine(view.group)">
            <template v-if="view.group.totalOf && view.whole" #actions>
              <Badge :text="`Total ${formatTotal(view.group.total)}%`" :tone="isHundred(view.group.total) ? 'ok' : 'danger'" />
            </template>
            <RuleRow
              v-for="field in view.fields"
              :key="`${field.path}:${revision}`"
              :field="field"
              :disabled="saving.has(view.group.key)"
              :error="errors[field.path] ?? ''"
              @save="(value) => save(view.group, field, value)"
            />
          </PlCard>
        </div>
      </details>

      <div v-if="hiddenRules.length || showUnused" class="unused" data-test="unused-rules">
        <label class="unused-toggle pl-caption">
          <input v-model="showUnused" type="checkbox" role="switch" class="pl-switch" />
          <span>Show unused module rules</span>
        </label>
        <details v-if="hiddenRules.length" class="pl-caption">
          <summary>{{ hiddenRules.length }} rule{{ hiddenRules.length === 1 ? '' : 's' }} hidden: not used by this workspace</summary>
          <ul class="unused-list">
            <li v-for="h in hiddenRules" :key="h.label">{{ h.label }}: {{ h.reason }}</li>
          </ul>
        </details>
      </div>
    </template>

    <PlConfirm
      :open="resetOpen"
      title="Reset to defaults?"
      :message="resetMessage"
      confirm-label="Reset defaults"
      :busy="resetBusy"
      @cancel="resetOpen = false"
      @confirm="reset"
    />

    <PlModal :open="recalcOpen" title="Recalculate closed periods?" @close="recalcOpen = false">
      <p>{{ recalcMessage }}</p>
      <p class="pl-caption">
        Use this after the data behind closed periods changed, for example a Jira re-sync with a new mapping. The old
        numbers stay in each period's history and every change is recorded in the audit log.
      </p>
      <PlField
        v-model="recalcReason"
        type="textarea"
        label="Reason"
        placeholder="Jira mapping v5: finish dates and issue counts re-read"
        :maxlength="500"
        :hint="`At least 10 characters; kept in the audit log.`"
        :error="recalcError"
      />
      <template #actions>
        <button type="button" class="pl-btn" :disabled="recalcBusy" @click="recalcOpen = false">Cancel</button>
        <button
          type="button"
          class="pl-btn pl-btn-primary"
          :disabled="recalcBusy || recalcReason.trim().length < 10 || !recalcCounts"
          @click="recalculate"
        >
          {{ recalcBusy ? 'Recalculating…' : 'Recalculate' }}
        </button>
      </template>
    </PlModal>

    <PlModal :open="previewOpen" title="Pull request standard" size="lg" @close="previewOpen = false">
      <ul class="checks">
        <li v-for="check in prChecks" :key="check.label">
          <Badge :text="check.on ? 'On' : 'Off'" :tone="check.on ? 'ok' : ''" />
          <span>{{ check.label }}</span>
        </li>
      </ul>
      <PlField v-model="sampleTitle" label="Try a PR title" placeholder="Product 10.0.3 | PLAT-142 | Search | Export times out on long windows" />
      <p class="pl-caption" role="status">
        <template v-if="!sampleTitle">Type a title to check it against the title pattern.</template>
        <template v-else-if="titleOk === null">The title pattern can't be checked in this browser.</template>
        <template v-else-if="titleOk">Matches the title pattern.</template>
        <template v-else>Does not match the title pattern.</template>
      </p>
      <template #actions>
        <button type="button" class="pl-btn" @click="previewOpen = false">Close</button>
      </template>
    </PlModal>
  </div>
</template>

<script setup>
// Rules & thresholds (reference 11.4 "Screen detail — Rules & thresholds"; spec platform/rules-
// thresholds). Every card and its ranges come from GET /rules/groups; each change is saved at once
// (PUT /rules/groups/:group with the rules version) and the server validates ranges, the safe regex
// and weight totals. Appraisal standards are edited on the Appraisal screen, so they are left out here.
import { computed, onMounted, reactive, ref } from 'vue';
import { ApiError, api } from '@/api/client.js';
import { Badge } from '@/kit/index.js';
import { can } from '@/shell/session.js';
import { formatDateTime } from '@/ui/format.js';
import { PlAlert, PlCard, PlConfirm, PlField, PlModal, PlPageHeader, showToast } from '@/ui/index.js';
import RuleRow from './RuleRow.vue';

/** Set in Appraisal by appraisal.approve holders (reference 11.4). */
const ELSEWHERE = new Set(['appraisal_standards']);

/** The operational cards, first and in this order; the other main cards follow in the server's order. */
const OPERATIONAL = ['staleness_capacity', 'utilization_bands', 'jira_hygiene', 'pr_standard', 'attendance_leave'];

/** Whole cards of formula bands and weights, under "Advanced & formula bands" (collapsed). */
const ADVANCED_GROUPS = ['quality_bands', 'discipline_bands', 'culture_weights'];

/** Fields of main cards that go to the advanced section, as a card of their own titled `<card> · <suffix>`. */
const ADVANCED_FIELDS = {
  jira_hygiene: { suffix: 'bulk updates', paths: ['hygiene.burstSeconds', 'hygiene.burstIssues'] },
  effort_points: { suffix: 'culture bonus', paths: ['bonusPerPoint', 'bonusCap', 'monthCap'] },
};

/**
 * Rules of features the workspace does not use (GET /rules/usage), hidden until "Show unused module rules"
 * is on. Only the controls are hidden: the values and defaults stay in force.
 */
const UNUSED_FIELDS = {
  prDesc: 'githubPrs',
  prReviewSignals: 'reviewComments',
  prReviewSignalsMinPrs: 'reviewComments',
  prMinSample: 'reviewComments',
  prCmtMin: 'reviewComments',
  prThreads: 'githubPrs',
  prThreadsTfs: 'reviewComments',
  nudge: 'slack',
  unplannedAlert: 'worklogs',
  'pts.untracked': 'untrackedWork',
  'pts.proactivefix': 'proactiveFix',
};

/** The PR card's title while GitHub is not used: its rules then apply to TFS alone. */
const PR_TITLE_TFS = 'Pull request standard (TFS)';

const UNUSED_GROUPS = { customer_visits: 'visits', training: 'training' };

const groups = ref([]);
const version = ref(null);
const usage = ref(null);
const showUnused = ref(false);
const loading = ref(true);
const loadError = ref('');
const saving = reactive(new Set());
const errors = reactive({});
const revision = ref(0);

// Recalculate closed periods (POST /rules/closed-periods/recalculate): rules.manage holders only
const isAdmin = computed(() => can('rules.manage'));
const recalcOpen = ref(false);
const recalcCounts = ref(null);
const recalcReason = ref('');
const recalcError = ref('');
const recalcBusy = ref(false);

const recalcMessage = computed(() => {
  const c = recalcCounts.value;

  if (!c) {
    return 'Counting the frozen periods…';
  }

  const n = (c.sprints ?? 0) + (c.quarters ?? 0);

  if (!n) {
    return 'No closed period is frozen yet: there is nothing to recalculate.';
  }

  return `${c.sprints} closed sprint${c.sprints === 1 ? '' : 's'} and ${c.quarters} quarter${c.quarters === 1 ? '' : 's'} `
    + "will be recomputed from today's data and rules, replacing the numbers frozen when they closed.";
});

const resetOpen = ref(false);
const resetPreview = ref(null);
const resetBusy = ref(false);

const previewOpen = ref(false);
const sampleTitle = ref('');

const resetMessage = computed(() => {
  const n = resetPreview.value?.changes;

  if (n === undefined) {
    return 'Checking what would change…';
  }

  if (n === 0) {
    return 'Every rule already has its default value.';
  }

  return `${n} rule${n === 1 ? '' : 's'} will go back to the defaults of section 12. The change is recorded in the audit log.`;
});

const prGroup = computed(() => groups.value.find((g) => g.key === 'pr_standard'));

function prValue(path) {
  return prGroup.value?.fields.find((f) => f.path === path)?.value;
}

/** A description check mode; a rule saved before the modes is a switch (true = required). */
function descMode(value, fallback) {
  if (value === true) return 'required';
  if (value === false) return 'off';

  return value ?? fallback;
}

/** The review signals mode in words. */
function reviewSignalsLabel(mode, minPrs) {
  if (mode === 'on') return 'Review signals on for every repo';
  if (mode === 'off') return 'Review signals off for every repo';

  return `Review signals per repo: on once ${minPrs ?? '—'} PRs in the period have a human review comment`;
}

/** The shared build branches as one line: "master, main, dev"; '—' for none. */
function sharedBranches(list) {
  const names = (Array.isArray(list) ? list : []).map((b) => String(b).trim()).filter(Boolean);

  return names.length ? names.join(', ') : '—';
}

/** "summary|problem" -> "Summary / problem", as the server words a missing heading (PrStandard.headingLabel). */
function headingLabel(entry) {
  const label = String(entry)
    .split('|')
    .map((h) => h.trim())
    .filter(Boolean)
    .join(' / ');

  return label.charAt(0).toUpperCase() + label.slice(1);
}

const prChecks = computed(() => {
  const headings = prValue('prDescHeadings') ?? [];
  const approvals = prValue('prMinAppr');
  const sample = prValue('prMinSample');

  return [
    { label: 'Title matches the pattern', on: Boolean(prValue('prTitle')) },
    { label: 'Linked work item', on: Boolean(prValue('prItem')) },
    {
      label: `${headings.length ? `Description headings: ${headings.map(headingLabel).join(' · ')}` : 'Description headings'}`
        + ` · GitHub ${descMode(prValue('prDesc'), 'required')} · TFS ${descMode(prValue('prDescTfs'), 'off')}`,
      on: descMode(prValue('prDesc'), 'required') !== 'off' || descMode(prValue('prDescTfs'), 'off') !== 'off',
    },
    {
      label: `Blocking threads resolved before merge · GitHub ${prValue('prThreads') === false ? 'off' : 'on'} · TFS ${prValue('prThreadsTfs') === true ? 'on' : 'off'}`,
      on: (!unusedReason('githubPrs') && prValue('prThreads') !== false) || prValue('prThreadsTfs') === true,
    },
    { label: `At most ${prValue('prMaxLines') ?? '—'} lines changed`, on: true },
    { label: `At least ${approvals ?? '—'} approval${approvals === 1 ? '' : 's'}`, on: true },
    { label: `First review within ${prValue('prSla') ?? '—'} h`, on: true },
    {
      label: `Not enough data below ${sample ?? '—'} comments written (comment mix) or reviews given (rubber-stamp)`,
      on: Number(sample) > 0,
    },
    {
      label: reviewSignalsLabel(prValue('prReviewSignals'), prValue('prReviewSignalsMinPrs')),
      on: prValue('prReviewSignals') !== 'off',
    },
    { label: `Release from the title: ${prValue('prReleasePattern') ?? '—'}, else the target branch`, on: true },
    { label: `Shared build branches (Build health): ${sharedBranches(prValue('buildHealthBranches'))}`, on: true },
  ];
});

/** The server validated the pattern as a safe regex; null when this browser cannot compile it. */
const titleOk = computed(() => {
  try {
    return new RegExp(prValue('prTitle') ?? '').test(sampleTitle.value);
  } catch {
    return null;
  }
});

/** The reason a feature is unused; null while it is used or its use is unknown (nothing is hidden then). */
function unusedReason(feature) {
  const f = usage.value?.features?.[feature];

  return f && f.used === false ? (f.reason ?? 'Not used') : null;
}

/** Whether some tool's description check counts or advises: GitHub's only while GitHub is used. */
const descriptionOn = computed(() => (!unusedReason('githubPrs') && descMode(prValue('prDesc'), 'required') !== 'off')
  || descMode(prValue('prDescTfs'), 'off') !== 'off');

/**
 * Why a rule is hidden, or null: its feature is unused, or (description check) the rule is off. The TFS
 * description check shows again once it is required or advisory, and the headings with any description check.
 */
function fieldReason(field) {
  if (field.path === 'prDescTfs' && descMode(field.value, 'off') === 'off') {
    return 'Off for TFS pull requests';
  }

  if (field.path === 'prDescHeadings' && !descriptionOn.value) {
    return 'The description check is off';
  }

  return unusedReason(UNUSED_FIELDS[field.path]);
}

function hiddenField(field) {
  return !showUnused.value && Boolean(fieldReason(field));
}

function hiddenGroup(group) {
  return !showUnused.value && Boolean(unusedReason(UNUSED_GROUPS[group.key]));
}

/** What is hidden as unused, with why: one line per card or rule. */
const hiddenRules = computed(() => {
  const out = [];

  for (const group of groups.value) {
    const groupReason = unusedReason(UNUSED_GROUPS[group.key]);

    if (groupReason) {
      out.push({ label: group.label, reason: groupReason });
      continue;
    }

    for (const field of group.fields ?? []) {
      const reason = fieldReason(field);

      if (reason) {
        out.push({ label: field.label, reason });
      }
    }
  }

  return showUnused.value ? [] : out;
});

const mainCards = computed(() => {
  const rank = (g) => (OPERATIONAL.includes(g.key) ? OPERATIONAL.indexOf(g.key) : OPERATIONAL.length);

  return groups.value
    .filter((g) => !ADVANCED_GROUPS.includes(g.key) && !hiddenGroup(g))
    .map((g, i) => ({ g, i }))
    .sort((a, b) => rank(a.g) - rank(b.g) || a.i - b.i)
    .map(({ g }) => {
      const moved = ADVANCED_FIELDS[g.key]?.paths ?? [];

      return {
        key: g.key,
        title: g.key === 'pr_standard' && unusedReason('githubPrs') ? PR_TITLE_TFS : g.label,
        group: g,
        fields: (g.fields ?? []).filter((f) => !moved.includes(f.path) && !hiddenField(f)),
      };
    })
    .filter((view) => view.fields.length);
});

const advancedCards = computed(() => {
  const out = [];

  for (const g of groups.value) {
    if (ADVANCED_GROUPS.includes(g.key)) {
      out.push({ key: g.key, title: g.label, group: g, fields: g.fields ?? [], whole: true });
    }
  }

  for (const [key, part] of Object.entries(ADVANCED_FIELDS)) {
    const g = groups.value.find((group) => group.key === key);
    const fields = (g?.fields ?? []).filter((f) => part.paths.includes(f.path));

    if (g && fields.length && !hiddenGroup(g)) {
      out.push({ key: `${key}:advanced`, title: `${g.label} · ${part.suffix}`, group: g, fields, whole: false });
    }
  }

  return out;
});

function isHundred(total) {
  return Math.abs(Number(total) - 100) < 1e-9;
}

function formatTotal(total) {
  const n = Number(total);

  return Number.isFinite(n) ? String(Math.round(n * 10) / 10) : '—';
}

function changedLine(group) {
  const last = group.lastChanged;

  return last ? `Last changed by ${last.actor?.name ?? 'system'} · ${formatDateTime(last.at)}` : 'Defaults of section 12';
}

async function load() {
  loading.value = true;
  loadError.value = '';

  try {
    const [res, used] = await Promise.all([
      api.get('/rules/groups'),
      // what is unused only tucks rules away: without it every rule shows
      api.get('/rules/usage', { quiet: true }).catch(() => null),
    ]);

    version.value = res.version;
    usage.value = used;
    groups.value = (res.groups ?? []).filter((g) => !ELSEWHERE.has(g.key));
  } catch (e) {
    loadError.value = e.message;
  } finally {
    loading.value = false;
  }
}

async function save(group, field, value) {
  delete errors[field.path];
  saving.add(group.key);

  try {
    const view = await api.put(
      `/rules/groups/${group.key}`,
      { values: { [field.path]: value }, version: version.value },
      { quiet: true },
    );

    version.value = view.version ?? version.value;

    const i = groups.value.findIndex((g) => g.key === group.key);

    if (i >= 0) {
      groups.value[i] = { ...view, key: view.key ?? group.key };
    }

    showToast(`${field.label} · saved`);
  } catch (e) {
    if (e instanceof ApiError && e.status === 409) {
      showToast('Someone else changed the rules. The latest values are shown.');
      await load();
    } else {
      errors[field.path] = e.message;
      // remount the rows so each control shows its stored value again
      revision.value += 1;
    }
  } finally {
    saving.delete(group.key);
  }
}

async function askRecalculate() {
  recalcCounts.value = null;
  recalcReason.value = '';
  recalcError.value = '';
  recalcOpen.value = true;

  try {
    recalcCounts.value = await api.get('/rules/closed-periods');
  } catch {
    recalcOpen.value = false;
  }
}

async function recalculate() {
  recalcBusy.value = true;
  recalcError.value = '';

  try {
    const res = await api.post('/rules/closed-periods/recalculate', { reason: recalcReason.value.trim() });
    const skipped = res.skipped?.length ? ` · ${res.skipped.length} skipped` : '';

    showToast(`Recalculated ${res.recalculated} closed period${res.recalculated === 1 ? '' : 's'}${skipped}`);
    recalcOpen.value = false;
  } catch (e) {
    if (e instanceof ApiError && e.field === 'reason') {
      recalcError.value = e.message;
    }
  } finally {
    recalcBusy.value = false;
  }
}

async function askReset() {
  resetPreview.value = null;
  resetOpen.value = true;

  try {
    resetPreview.value = await api.get('/rules/reset');
  } catch {
    resetOpen.value = false;
  }
}

async function reset() {
  resetBusy.value = true;

  try {
    const res = await api.post('/rules/reset', { version: resetPreview.value?.version ?? version.value });

    showToast(res.changes ? `Defaults restored · ${res.changes} rule${res.changes === 1 ? '' : 's'} changed` : 'Already at defaults');
    resetOpen.value = false;
    await load();
  } catch {
    // the API client showed the error
  } finally {
    resetBusy.value = false;
  }
}

onMounted(load);
</script>

<style scoped>
.unused {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: var(--space-1);
  margin-top: var(--space-6);
  padding-top: var(--space-3);
  border-top: 1px solid var(--border);
}

.unused-toggle {
  display: inline-flex;
  align-items: center;
  gap: var(--space-2);
}

.unused summary {
  cursor: pointer;
}

.unused-list {
  margin: var(--space-1) 0 0;
  padding-left: var(--space-4);
}

.advanced {
  margin-top: var(--space-6);
}

.advanced > summary {
  cursor: pointer;
  margin-bottom: var(--space-2);
}

.advanced > .pl-caption {
  margin: 0 0 var(--space-4);
}

/* masonry columns: each card sits right under the one above it, so a short card leaves no gap beside a tall one */
.rule-cards {
  column-width: 460px;
  column-gap: var(--space-4);
}

.rule-cards > .pl-card {
  break-inside: avoid;
  margin-bottom: var(--space-4);
}

.checks {
  list-style: none;
  margin: 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: var(--space-2);
}

.checks li {
  display: flex;
  align-items: center;
  gap: var(--space-2);
}
</style>
