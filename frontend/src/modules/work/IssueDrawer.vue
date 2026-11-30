<script setup>
// Issue drawer (reference 7.2 "Screen detail — Work items", spec work/work-items "Issue drawer" and
// "Nudge"): status, type and SP, assignee and due date, signal badges, Original (or Planned) / Logged / Remaining,
// the date and time checks, and the activity timeline in which bot and planning events are greyed and
// not counted. Nudge on Slack is for managers on a stale or not-started issue; the server rate-limits it.
// The issue's source shows as a badge, and a live Jira issue links to Jira in a new tab (task 25.2). A Jira issue
// with End Time (Dev) history shows its slippage, each push badged late, silent or ignored in the timeline, and its
// Jira violations with the review buttons where the server allows them (change jira-hygiene-and-slippage).
// The Phase breakdown bar shows the working hours and days in Dev, Review and QA (queue and active QA when Start Time
// (QA) splits it) and Blocked, from the issue's status history (change phase-dwell-time-tracker, design.md decision 7).
import { computed, ref, watch } from 'vue';
import { api } from '@/api/client.js';
import { Badge } from '@/kit/index.js';
import { statusTone } from '@/kit/tones.js';
import { can } from '@/shell/session.js';
import { formatDate, formatDateTime } from '@/ui/format.js';
import { PlAlert, PlDrawer, PlLoading, showToast } from '@/ui/index.js';
import { detailLine, ignoredText, pushMarks, ruleLabel, stateLabel, stateTone } from './hygiene.js';
import JiraReviewDialog from './JiraReviewDialog.vue';
import {
  estimateHours,
  flags,
  hours,
  idleText,
  isPlanned,
  loggedHours,
  num,
  phaseLabel,
  phaseSegments,
  phaseText,
  sourceBadge,
  statusLabel,
  statusTitle,
  toolUrl,
  val,
} from './presentation.js';

const props = defineProps({
  issueKey: { type: String, default: null },
});

const emit = defineEmits(['close', 'nudged', 'reviewed']);

const data = ref(null);
const loading = ref(false);
const error = ref('');
const nudging = ref(false);

watch(
  () => props.issueKey,
  (key) => {
    data.value = null;
    error.value = '';

    if (key) {
      load(key);
    }
  },
  { immediate: true },
);

async function load(key) {
  loading.value = true;

  try {
    data.value = await api.get(`/work/issues/${encodeURIComponent(key)}`);
  } catch (e) {
    error.value = e.status === 404 ? 'This issue was not found.' : e.message || 'The issue could not be loaded.';
  } finally {
    loading.value = false;
  }
}

const issue = computed(() => data.value?.issue ?? null);

// time spent, or the Start/End Time hours the server worked out when Jira tracks none
const logged = computed(() => val(data.value?.loggedHours) ?? loggedHours(issue.value));

// Jira's original estimate, or the planned Start → End Time (Dev) hours without one
const withPlan = computed(() => ({ ...(issue.value ?? {}), plannedHours: data.value?.plannedHours }));
const estimate = computed(() => estimateHours(withPlan.value));
const planned = computed(() => isPlanned(withPlan.value));
const checks = computed(() => data.value?.checks ?? {});
const nudge = computed(() => data.value?.nudge ?? null);
const source = computed(() => sourceBadge(issue.value?.source));
const url = computed(() => toolUrl(issue.value));

// Phase breakdown (change phase-dwell-time-tracker): no bar without status history
const phases = computed(() => val(data.value?.phases) ?? null);
const segments = computed(() => phaseSegments(phases.value));
const phaseHours = computed(() => segments.value.reduce((sum, s) => sum + s.hours, 0));

const checkRows = computed(() => {
  const c = checks.value;

  if (!data.value) {
    return [];
  }

  const rows = [
    {
      label: 'Idle working days',
      value: `${num(c.idleDays, 0)} d`,
      ok: !c.stale,
      text: `Stale after more than ${num(c.staleAfter, 0)} working days without assignee activity.`,
    },
  ];

  if (val(c.loggedShare) !== null) {
    rows.push({
      label: 'Logged vs elapsed',
      value: `${Math.round(val(c.loggedShare) * 100)}%`,
      ok: !c.lowLogged,
      text: `${hours(logged.value)} logged against ${hours(c.expectedHours)} expected at 75% of focus for ${num(
        c.workingDaysInProgress,
        0,
      )} working days in progress.${c.lowLogged ? ' Low logged time.' : ''}`,
    });
  }

  if (val(c.estimateDrift) !== null) {
    rows.push({
      label: 'Estimate drift',
      value: `× ${num(c.estimateDrift, 2)}`,
      ok: !c.estimateGrew,
      text: c.estimateGrew ? 'The estimate grew by half or more since the issue started.' : 'The estimate is where it started.',
    });
  }

  rows.push({
    label: 'Longer than estimated',
    value: c.longerThanEstimate ? 'Yes' : 'No',
    ok: !c.longerThanEstimate,
    text: 'In progress for more than twice the estimate in working days.',
  });

  if (val(c.daysLeft) !== null) {
    rows.push({
      label: 'Days of work left',
      value: `${num(c.daysLeft)} d`,
      ok: null,
      text: 'Remaining hours at the focus hours of a working day.',
    });
  }

  return rows;
});

// End Time (Dev) slippage and the issue's Jira violations (change jira-hygiene-and-slippage task 6.2)
const slippage = computed(() => val(data.value?.slippage) ?? null);
const violations = computed(() => data.value?.violations ?? []);

// each push by the changelog item it came from, to badge it in the timeline
const pushByEvent = computed(() => Object.fromEntries((slippage.value?.pushes ?? []).map((p) => [p.externalId, p])));

function pushBadge(push) {
  if (push.ignoredReason) {
    return { text: `Ignored · ${ignoredText(push.ignoredReason)}`, tone: '' };
  }

  const marks = pushMarks(push);

  return { text: `Push ${push.pushNo}${marks ? ` · ${marks}` : ''}`, tone: push.late && push.silent ? 'danger' : marks ? 'accent' : 'ok' };
}

const timeline = computed(() =>
  (data.value?.timeline ?? []).map((e) => {
    const push = e.externalId ? pushByEvent.value[e.externalId] : null;

    return {
      id: e.id,
      when: formatDateTime(e.occurredAt),
      who: e.actorName ?? '—',
      text: e.summary || e.kind,
      counted: e.counted,
      bot: e.isBot,
      push: push ? { ...pushBadge(push), line: `${formatDate(push.from)} → ${formatDate(push.to)}`, comment: push.comment } : null,
    };
  }),
);

const reviewing = ref(null);
const decision = ref('legit');

function openReview(v, chosen) {
  decision.value = chosen;
  reviewing.value = { id: v.id, version: v.version, label: v.label || ruleLabel(v.rule), issueKey: props.issueKey, personName: data.value?.assignee?.name ?? '' };
}

async function reviewed() {
  const id = reviewing.value?.id ?? null;

  reviewing.value = null;

  emit('reviewed', id);

  await load(props.issueKey);
}

const canNudge = computed(() => can('team.view', 'all.view'));

const nudgeBlocked = computed(() => {
  const n = nudge.value;

  if (!n || !n.enabled) {
    return 'Nudges are turned off in Rules & thresholds.';
  }

  if (!n.nudgeable) {
    return 'Only stale, not-started or bottlenecked issues can be nudged.';
  }

  if (!n.channel) {
    return 'Connect Slack or Teams to send nudges.';
  }

  if (val(n.retryAfter)) {
    return 'You nudged this issue recently.';
  }

  return '';
});

async function sendNudge() {
  nudging.value = true;

  try {
    const sent = await api.post(`/work/issues/${encodeURIComponent(props.issueKey)}/nudge`, {}, { quiet: true });

    showToast(`${sent.channel === 'teams' ? 'Teams' : 'Slack'} DM sent to ${sent.recipient} about ${sent.key}`);

    emit('nudged', sent);

    await load(props.issueKey);
  } catch (e) {
    showToast(e.message || 'The nudge could not be sent.');
  } finally {
    nudging.value = false;
  }
}
</script>

<template>
  <PlDrawer :open="!!issueKey" :eyebrow="issueKey ?? ''" :title="issue?.summary ?? 'Issue'" @close="emit('close')">
    <PlLoading v-if="loading" />
    <PlAlert v-else-if="error" badge="Error" tone="danger">{{ error }}</PlAlert>
    <div v-else-if="issue" class="drawer">
      <div class="row">
        <Badge :text="statusLabel(issue)" :tone="statusTone(issue.status)" :title="statusTitle(issue) || undefined" />
        <span class="pl-caption">{{ issue.issueType }} · {{ num(issue.storyPoints) }} SP</span>
        <Badge :text="source.text" :tone="source.tone" />
        <a v-if="url" class="pl-btn pl-btn-sm" :href="url" target="_blank" rel="noopener noreferrer">
          Open in Jira<span class="pl-sr-only"> (opens in a new tab)</span>
        </a>
      </div>
      <div class="pl-caption">
        Assignee {{ data.assignee?.name ?? '—' }} · Due {{ formatDate(val(issue.dueOn)) }} · Last activity
        {{ idleText(checks.idleDays) }}
      </div>
      <div v-if="flags(data).length" class="row">
        <Badge v-for="f in flags(data)" :key="f.text" :text="f.text" :tone="f.tone" />
      </div>

      <div class="tiles">
        <div class="pl-stat">
          <div class="pl-eyebrow">{{ planned ? 'Planned' : 'Original' }}</div>
          <div class="pl-stat-value" :title="planned ? 'Working hours from Start Time (Dev) to End Time (Dev)' : undefined">
            {{ hours(estimate) }}
          </div>
        </div>
        <div class="pl-stat">
          <div class="pl-eyebrow">Logged</div>
          <div class="pl-stat-value">{{ hours(logged) }}</div>
        </div>
        <div class="pl-stat">
          <div class="pl-eyebrow">Remaining</div>
          <div class="pl-stat-value">{{ hours(data.remainingHours) }}</div>
        </div>
      </div>

      <section v-if="slippage" aria-labelledby="slippage-title">
        <h3 id="slippage-title" class="pl-h3">End Time (Dev) slippage</h3>
        <div class="tiles four">
          <div class="pl-stat">
            <div class="pl-eyebrow">Original</div>
            <div class="pl-stat-value">{{ formatDate(slippage.originalDevEnd) }}</div>
          </div>
          <div class="pl-stat">
            <div class="pl-eyebrow">Current</div>
            <div class="pl-stat-value">{{ formatDate(slippage.currentDevEnd) }}</div>
          </div>
          <div class="pl-stat">
            <div class="pl-eyebrow">Pushes</div>
            <div class="pl-stat-value">{{ num(slippage.pushCount, 0) }}</div>
          </div>
          <div class="pl-stat">
            <div class="pl-eyebrow">Days pushed</div>
            <div class="pl-stat-value">{{ num(slippage.daysPushed, 0) }} d</div>
          </div>
        </div>
        <p class="pl-caption">
          {{ num(slippage.latePushCount, 0) }} late · {{ num(slippage.silentPushCount, 0) }} silent · {{ num(slippage.ignoredPushCount, 0) }} ignored
        </p>
      </section>

      <section v-if="violations.length" aria-labelledby="violations-title">
        <h3 id="violations-title" class="pl-h3">Jira violations</h3>
        <ul class="checks">
          <li v-for="v in violations" :key="v.id">
            <div class="row">
              <Badge :text="v.label || ruleLabel(v.rule)" tone="brand" />
              <span class="pl-caption">{{ formatDate(v.day) }}</span>
              <Badge :text="stateLabel(v.state)" :tone="stateTone(v.state)" />
            </div>
            <div>{{ detailLine(v) }}</div>
            <div v-if="v.reviewStatus && v.reviewStatus !== 'open'" class="pl-caption">
              {{ stateLabel(v.reviewStatus) }} by {{ v.reviewer ?? '—' }}<template v-if="v.reviewNote">: “{{ v.reviewNote }}”</template>
            </div>
            <div v-if="v.canReview && v.state !== 'ignored'" class="actions">
              <button type="button" class="pl-btn pl-btn-sm" @click="openReview(v, 'legit')">Mark legit</button>
              <button type="button" class="pl-btn pl-btn-sm" @click="openReview(v, 'flagged')">Keep flagged</button>
            </div>
          </li>
        </ul>
      </section>

      <section aria-labelledby="phases-title">
        <h3 id="phases-title" class="pl-h3">Phase breakdown</h3>
        <p v-if="!phases?.hasHistory" class="pl-caption">No status history</p>
        <p v-else-if="!phaseHours" class="pl-caption">No working time in Dev, Review or QA yet.</p>
        <template v-else>
          <div class="phase-bar" role="img" :aria-label="phaseLabel(segments)">
            <span
              v-for="s in segments.filter((x) => x.hours > 0)"
              :key="s.key"
              class="phase-seg"
              :class="[s.key, { now: s.current }]"
              :style="{ flexGrow: s.share }"
              :data-phase="s.key"
            />
          </div>
          <ul class="phase-legend">
            <li v-for="s in segments" :key="s.key" :data-phase="s.key">
              <span class="swatch" :class="s.key" aria-hidden="true" />
              <span>{{ phaseText(s) }}</span>
              <Badge v-if="s.current" text="now" tone="info" />
            </li>
          </ul>
        </template>
      </section>

      <section aria-labelledby="checks-title">
        <h3 id="checks-title" class="pl-h3">Date &amp; time verification</h3>
        <ul class="checks">
          <li v-for="row in checkRows" :key="row.label">
            <div class="row">
              <b>{{ row.label }}</b>
              <span class="pl-mono">{{ row.value }}</span>
              <Badge
                :text="row.ok === null ? 'Info' : row.ok ? 'OK' : 'Check'"
                :tone="row.ok === null ? '' : row.ok ? 'ok' : 'accent'"
              />
            </div>
            <div class="pl-caption">{{ row.text }}</div>
          </li>
        </ul>
      </section>

      <section aria-labelledby="activity-title">
        <h3 id="activity-title" class="pl-h3">Activity (Jira + GitHub)</h3>
        <p v-if="!timeline.length" class="pl-caption">No activity recorded yet.</p>
        <ul v-else class="timeline">
          <li v-for="e in timeline" :key="e.id" :class="{ muted: !e.counted }">
            <div class="row">
              <span class="pl-caption">{{ e.when }}</span>
              <b>{{ e.who }}</b>
              <Badge v-if="e.bot" text="Bot" tone="" />
            </div>
            <div>{{ e.text }}</div>
            <div v-if="e.push" class="row push">
              <Badge :text="e.push.text" :tone="e.push.tone" />
              <span class="pl-mono">{{ e.push.line }}</span>
              <span v-if="e.push.comment" class="pl-caption">Reason: “{{ e.push.comment }}”</span>
            </div>
            <div v-if="!e.counted" class="pl-caption">Not counted as activity</div>
          </li>
        </ul>
      </section>

      <div v-if="canNudge" class="actions">
        <button type="button" class="pl-btn pl-btn-primary" :disabled="!!nudgeBlocked || nudging" @click="sendNudge">
          Nudge on {{ nudge?.channel === 'teams' ? 'Teams' : 'Slack' }}
        </button>
        <span v-if="nudgeBlocked" class="pl-caption">{{ nudgeBlocked }}</span>
      </div>
    </div>
    <JiraReviewDialog :item="reviewing" :decision="decision" @cancel="reviewing = null" @done="reviewed" />
  </PlDrawer>
</template>

<style scoped>
.drawer {
  display: grid;
  gap: var(--space-4);
}

.row {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--space-2);
}

.tiles {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: var(--space-2);
}

.tiles.four {
  grid-template-columns: repeat(4, minmax(0, 1fr));
}

@media (max-width: 480px) {
  .tiles.four {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}

.phase-bar {
  display: flex;
  height: 14px;
  margin-top: var(--space-2);
  border-radius: var(--radius-sm);
  overflow: hidden;
  background: var(--surface-sunken);
}

.phase-seg {
  flex-basis: 0;
  min-width: 3px;
}

.phase-seg.now {
  box-shadow: inset 0 0 0 2px var(--ink);
}

.phase-legend {
  list-style: none;
  margin: var(--space-2) 0 0;
  padding: 0;
  display: flex;
  flex-wrap: wrap;
  gap: var(--space-2) var(--space-4);
}

.phase-legend li {
  display: flex;
  align-items: center;
  gap: var(--space-1);
}

.swatch {
  width: 10px;
  height: 10px;
  border-radius: 2px;
}

.dev {
  background: var(--brand);
}

.review {
  background: var(--info);
}

.qa,
.qaActive {
  background: var(--warn);
}

.qaQueue {
  background: var(--warn-soft);
  box-shadow: inset 0 0 0 1px var(--warn);
}

.blocked {
  background: var(--border-strong);
}

.timeline .push {
  opacity: 1;
}

.tiles .pl-stat-value {
  font-size: 20px;
  line-height: 24px;
}

.checks,
.timeline {
  list-style: none;
  margin: var(--space-2) 0 0;
  padding: 0;
  display: grid;
  gap: var(--space-3);
}

.timeline .muted {
  opacity: 0.55;
}

.actions {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--space-2);
}
</style>
