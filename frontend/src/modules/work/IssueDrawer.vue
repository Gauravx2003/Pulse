<script setup>
// Issue drawer (reference 7.2 "Screen detail — Work items", spec work/work-items "Issue drawer" and
// "Nudge"): status, type and SP, assignee and due date, signal badges (each explaining itself in its tooltip),
// Original (or Planned) / Logged / Remaining, and the activity timeline in which bot and planning events are greyed and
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
import { activityRows } from './activity.js';
import JiraReviewDialog from './JiraReviewDialog.vue';
import {
  drawerSignals,
  estimateHours,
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

// meaningful events by default; routine field edits behind "Show all field edits (n)", same-minute repeats folded
const showAllEdits = ref(false);

watch(
  () => props.issueKey,
  (key) => {
    data.value = null;
    error.value = '';
    showAllEdits.value = false;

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

// where Logged comes from (loggedSource): Jira worklogs, or the weighted Dev window when Jira has no time spent
const LOGGED_SOURCES = {
  jira: {
    label: 'From Jira worklogs',
    title: 'Time spent logged in Jira.',
  },
  devWindow: {
    label: 'Dev window fallback (no worklogs)',
    title:
      'No time logged in Jira: estimated from Start Time (Dev) → End Time (Dev) at 2 h a working day for a Sub-task ' +
      'or Bug, 3 h for other issues; a same-day window counts its duration (0.5–6 h) or 2 h. Nothing while To Do.',
  },
};

const loggedSource = computed(() => LOGGED_SOURCES[data.value?.loggedSource] ?? null);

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

// the signal badges, each explaining itself in its tooltip (they replace the former Date & time verification rows)
const signals = computed(() => (data.value ? drawerSignals(data.value) : []));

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

const activity = computed(() =>
  activityRows(data.value?.timeline ?? [], showAllEdits.value, new Set(Object.keys(pushByEvent.value))),
);

const timeline = computed(() =>
  activity.value.rows.map((e) => {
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
        <span class="pl-caption">{{ issue.issueType }} </span>
        <Badge :text="source.text" :tone="source.tone" />
        <a v-if="url" class="pl-btn pl-btn-sm" :href="url" target="_blank" rel="noopener noreferrer">
          Open in Jira<span class="pl-sr-only"> (opens in a new tab)</span>
        </a>
      </div>
      <div class="pl-caption">
        Assignee {{ data.assignee?.name ?? '—' }} · Due {{ formatDate(val(issue.dueOn)) }} · Last activity
        {{ idleText(checks.idleDays) }}
      </div>
      <div v-if="signals.length" class="row">
        <Badge v-for="f in signals" :key="f.text" :text="f.text" :tone="f.tone" :title="f.title" />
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
          <div class="pl-stat-value" :title="loggedSource?.title">{{ hours(logged) }}</div>
          <div v-if="loggedSource" class="source" :title="loggedSource.title">{{ loggedSource.label }}</div>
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
        <p v-if="slippage.pushCount" class="pl-caption">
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

      <section aria-labelledby="activity-title">
        <div class="activity-head">
          <h3 id="activity-title" class="pl-h3">Activity (Jira + GitHub)</h3>
          <button
            v-if="activity.hidden"
            type="button"
            class="pl-btn pl-btn-sm"
            :aria-pressed="showAllEdits"
            @click="showAllEdits = !showAllEdits"
          >
            {{ showAllEdits ? 'Hide field edits' : `Show all field edits (${activity.hidden})` }}
          </button>
        </div>
        <p v-if="!timeline.length" class="pl-caption">
          {{ activity.hidden ? 'Only routine field edits so far.' : 'No activity recorded yet.' }}
        </p>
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

.tiles .source {
  margin-top: 2px;
  font-size: 11px;
  color: var(--ink-muted);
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

.activity-head {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-2);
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
