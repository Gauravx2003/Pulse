<script setup>
// Capacity fit for an unassigned ticket (change pod-utilization-prototype, task 11.5, design decisions 7 and 8; spec
// work/pod-utilization "Best capacity fit", "Members not free for more work", "No capacity fit", "Recommendations are
// advisory" and "Assignment simulation"). The ticket's facts and the hours to try (required without an estimate); the
// owning POD's members (or everyone) split by Team utilization's rebalance rule, the free ones in free-capacity order
// with their projection and sprint fit, the others with their reason; Simulate → confirm → toast; and the log of
// simulated assignments with Undo and Reset. Every figure comes from `capacityFit` over the Team utilization rows.
// Suggestions only: RM or the POD lead decides, and nothing reaches Jira.
import { computed, ref, watch } from 'vue';
import { Badge } from '@/kit/index.js';
import { heatClass } from '@/kit/tones.js';
import { PlAlert, PlConfirm, PlDrawer, PlField, showToast } from '@/ui/index.js';
import { formatDate } from '@/ui/format.js';
import { band, hours, num } from '../../work/presentation.js';
import { dayTip, excludedNote, forecastTip } from '../heatmapPresentation.js';
import { memberIds, owningPodOf } from './podMetrics.js';
import { podState, resetAssignments, simulateAssignment, undoAssignment } from './podStore.js';
import { capacityFit } from './podTeamAdapter.js';

const props = defineProps({
  /** The ticket key; null keeps the drawer closed. */
  itemKey: { type: String, default: null },
  /** `{ pods, memberships, employees, team }` (podMetrics) */
  model: { type: Object, default: null },
});

const emit = defineEmits(['close']);

const LABELS = {
  best: { text: 'Best capacity fit', tone: 'ok' },
  available: { text: 'Available for assignment', tone: 'info' },
  exceed: { text: 'Would exceed capacity', tone: 'warn' },
  notFree: { text: 'Not free for more work', tone: '' },
};

const items = computed(() => new Map((props.model?.team?.internal?.period?.items ?? []).map((it) => [it.key, it])));

const employees = computed(() => new Map((props.model?.employees ?? []).map((e) => [e.id, e])));

const item = computed(() => (props.itemKey ? (items.value.get(props.itemKey) ?? null) : null));

const pod = computed(() => (item.value && props.model ? owningPodOf(props.model, item.value) : null));

// the simulated assignment of this ticket, once confirmed (it then leaves the unassigned list)
const assigned = computed(() => podState.assignments.find((a) => a.itemKey === props.itemKey) ?? null);

const hoursInput = ref('');

// Unmapped work has no POD to take members from, so it starts with everyone
const includeAll = ref(false);

watch(
  () => props.itemKey,
  () => {
    const it = item.value;

    // the ticket's remaining hours as the contract resolves them (`unassigned.items`)
    const loose = (props.model?.team?.unassigned?.items ?? []).find((i) => i.key === props.itemKey);

    hoursInput.value = it && it.estimated !== false && loose?.remainingHours > 0 ? String(loose.remainingHours) : '';
    includeAll.value = !!it && !pod.value;
  },
  { immediate: true },
);

const fit = computed(() => {
  if (!props.model || !item.value || assigned.value) {
    return null;
  }

  const ids = pod.value ? memberIds(props.model, pod.value.id) : [];
  const tried = String(hoursInput.value).trim() === '' ? '' : Number(hoursInput.value);

  return capacityFit(props.model.team, props.itemKey, tried === '' && item.value.estimated === false ? null : tried, pod.value?.id ?? null, {
    includeAll: includeAll.value,
    memberIds: ids,
  });
});

const open = computed(() => !!item.value && !!props.model && (!!fit.value?.ticket || !!assigned.value));

const ticket = computed(() => fit.value?.ticket ?? null);

const hoursError = computed(() => {
  if (!fit.value?.ticket || !fit.value.requiresHours) {
    return '';
  }

  return ticket.value.estimated ? 'Enter hours above 0.' : 'This ticket has no estimate: enter the hours to try.';
});

/** People's cell tooltip lines for a candidate's heatmap cell. */
function cellTitle(cell, forecast) {
  if (cell.label) {
    return cell.label;
  }

  if (cell.kind === 'logged' && cell.breakdown) {
    return dayTip(cell).join('\n');
  }

  return cell.kind === 'planned' && forecast ? forecastTip(cell, forecast).join('\n') : `${num(cell.value, 0)}%`;
}

function view(c) {
  const e = employees.value.get(c.id);
  const now = band(c.now.band);
  const after = c.after ? band(c.after.band) : null;

  return {
    ...c,
    role: e?.role ?? '',
    labelView: LABELS[c.label] ?? null,
    nowBand: now,
    afterBand: after,
    cellsView: c.cells.map((cell) => ({
      text: cell.label ?? `${num(cell.value, 0)}%`,
      cls: cell.label ? 'u0' : heatClass(band(cell.band).tone),
      title: cellTitle(cell, c.forecast),
    })),
    excludedText: c.forecast ? excludedNote(c.forecast) : '',
    issues: c.openIssues.map((i) => ({ ...i, pod: podName(i.owningPod) })),
  };
}

function podName(value) {
  if (!value || !props.model) {
    return 'Unmapped';
  }

  return owningPodOf(props.model, { owningPod: value })?.name ?? 'Unmapped';
}

const free = computed(() => (fit.value?.free ?? []).map(view));

const notFree = computed(() => (fit.value?.notFree ?? []).map(view));

// ---- simulate → confirm

const pending = ref(null);

const confirmMessage = computed(() => {
  const c = pending.value;

  if (!c || !c.after) {
    return '';
  }

  return `Simulate ${ticket.value.key} (${hours(fit.value.hours)}) for ${c.name}? Forecast ${num(c.now.util, 0)}% (${c.nowBand.label}) → ${num(c.after.util, 0)}% (${c.afterBand.label}); free ${hours(c.now.freeHours)} → ${hours(c.after.freeHours)}. A simulation only: nothing changes in Jira.`;
});

function simulate(c) {
  if (fit.value?.requiresHours) {
    return;
  }

  pending.value = c;
}

function confirmSimulate() {
  const c = pending.value;
  const result = simulateAssignment({ itemKey: ticket.value.key, employeeId: c.id, hours: fit.value.hours });

  pending.value = null;

  if (result.ok) {
    showToast(`Simulated: ${result.assignment.itemKey} for ${c.name}, forecast ${num(c.now.util, 0)}% → ${num(c.after.util, 0)}%. Nothing changed in Jira.`);
  }
}

// ---- assignment log

const log = computed(() =>
  podState.assignments.map((a) => {
    const it = items.value.get(a.itemKey);

    return {
      ...a,
      title: it?.title ?? '',
      person: employees.value.get(a.employeeId)?.name ?? a.employeeId,
      pod: it ? podName(it.owningPod) : '—',
      current: a.itemKey === props.itemKey,
    };
  }),
);

function undo(key) {
  if (undoAssignment(key)) {
    showToast(`Undone: ${key} is unassigned again.`);
  }
}

const resetOpen = ref(false);

function confirmReset() {
  resetAssignments();
  resetOpen.value = false;
  showToast('Every simulated assignment is removed.');
}

const facts = computed(() => {
  const it = item.value;

  return it
    ? {
        pod: pod.value?.name ?? 'Unmapped',
        priority: it.priority ?? '—',
        due: it.dueDate ? formatDate(it.dueDate) : '—',
        estimated: it.estimated !== false,
        remaining: ticket.value ? ticket.value.remainingHours : (assigned.value?.hours ?? null),
      }
    : null;
});

const title = computed(() => (item.value ? `${item.value.key} · ${item.value.title}` : ''));
</script>

<template>
  <PlDrawer :open="open" :title="title" :eyebrow="`${assigned ? 'Simulated assignment' : 'Unassigned ticket'} · Demo`" wide @close="emit('close')">
    <!-- one block child: the drawer body is a scrolling flex column, which would shrink the scroll areas inside -->
    <div v-if="open" class="assign-body">
      <dl class="facts">
        <div>
          <dt class="pl-eyebrow">Owning POD</dt>
          <dd>{{ facts.pod }}</dd>
        </div>
        <div>
          <dt class="pl-eyebrow">Priority</dt>
          <dd>{{ facts.priority }}</dd>
        </div>
        <div>
          <dt class="pl-eyebrow">Due</dt>
          <dd>{{ facts.due }}</dd>
        </div>
        <div>
          <dt class="pl-eyebrow">Remaining</dt>
          <dd>
            <Badge v-if="!facts.estimated" text="No estimate" tone="accent" />
            <span v-else class="pl-mono">{{ hours(facts.remaining) }}</span>
          </dd>
        </div>
      </dl>

      <template v-if="assigned">
        <PlAlert badge="Simulated">
          Simulated for {{ employees.get(assigned.employeeId)?.name }} with {{ hours(assigned.hours) }}. Their forecast in every POD
          includes it. Undo it to see the capacity fit again.
          <template #action>
            <button type="button" class="pl-btn pl-btn-sm" @click="undo(assigned.itemKey)">Undo</button>
          </template>
        </PlAlert>
      </template>

      <template v-else-if="fit">
        <p v-if="ticket.note" class="pl-note">{{ ticket.note }}</p>
        <div class="controls">
          <PlField
            v-model="hoursInput"
            type="number"
            label="Hours to try"
            :required="!ticket.estimated"
            :hint="ticket.estimated ? 'The ticket’s remaining hours; change them to compare' : 'Required: the ticket has no estimate'"
            :error="hoursError"
          />
          <label class="toggle">
            <input v-model="includeAll" type="checkbox" role="switch" class="pl-switch" :disabled="!pod" />
            <span>Include other people{{ pod ? '' : ' (Unmapped: everyone)' }}</span>
          </label>
        </div>

        <h3 class="pl-h3">Capacity fit — suggestions only. RM or the POD lead decides.</h3>
        <p class="pl-caption">
          Free for more work: forecast below 60%, not onboarding, capacity left and no overdue issue (Team utilization’s rebalance
          rule). Ordered by free hours after the ticket, then lower forecast, then name. Role, history and ticket counts are not
          used.
        </p>

        <PlAlert v-if="fit.noFit" badge="No capacity fit" tone="danger">
          No member has enough capacity left in the sprint for {{ hours(fit.hours) }}: everyone free would go above 100%. Options:
          {{ fit.options.join(' · ') }}.
        </PlAlert>

        <p v-if="!free.length" class="pl-caption">Nobody here is free for more work.</p>
        <ol class="candidates" aria-label="Free for more work">
          <li v-for="c in free" :key="c.id" class="candidate" :data-label="c.label ?? ''">
            <div class="cand-head">
              <strong>{{ c.name }}</strong>
              <span class="pl-caption">{{ c.role }}</span>
              <Badge v-if="c.labelView" :text="c.labelView.text" :tone="c.labelView.tone" />
              <button type="button" class="pl-btn pl-btn-sm simulate" :disabled="fit.requiresHours" @click="simulate(c)">
                Simulate<span class="pl-sr-only"> for {{ c.name }}</span>
              </button>
            </div>
            <div class="cells" :aria-label="`${c.name}'s daily utilization and forecast`">
              <span v-for="(cell, i) in c.cellsView" :key="i" :class="['pl-heat-cell', cell.cls]" :title="cell.title">{{ cell.text }}</span>
            </div>
            <dl class="figures">
              <div>
                <dt class="pl-eyebrow">Forecast</dt>
                <dd>
                  <Badge :text="`${num(c.now.util, 0)}%`" :tone="c.nowBand.tone" />
                  <template v-if="c.after"> → <Badge :text="`${num(c.after.util, 0)}% · ${c.afterBand.label}`" :tone="c.afterBand.tone" /></template>
                </dd>
              </div>
              <div>
                <dt class="pl-eyebrow">Free</dt>
                <dd class="pl-mono">{{ hours(c.now.freeHours) }}<template v-if="c.after"> → {{ hours(c.after.freeHours) }}</template></dd>
              </div>
              <div v-if="c.fit">
                <dt class="pl-eyebrow">Sprint fit after</dt>
                <dd>
                  <Badge :text="`${num(c.fit.pct, 0)}% fits`" :tone="c.fit.tone || 'ok'" />
                  <span v-if="c.fit.carry.length" class="pl-caption"> · carries over {{ c.fit.carry.map((x) => x.key).join(', ') }}</span>
                </dd>
              </div>
            </dl>
            <p class="pl-caption pl-mono line">{{ c.line }}</p>
            <p v-if="c.excludedText" class="pl-caption">{{ c.excludedText }}.</p>
            <p v-if="c.unestimatedNote" class="pl-caption">{{ c.unestimatedNote }}</p>
            <details v-if="c.issues.length">
              <summary class="pl-caption">{{ c.issues.length }} open issue{{ c.issues.length === 1 ? '' : 's' }}</summary>
              <ul class="issues">
                <li v-for="i in c.issues" :key="i.key">
                  <span class="pl-key">{{ i.key }}</span> {{ i.pod }} · {{ i.estimated ? hours(i.remainingHours) : 'no estimate' }}
                  <Badge v-if="i.simulated" text="Simulated" tone="accent" />
                </li>
              </ul>
            </details>
          </li>
        </ol>

        <h3 v-if="notFree.length" class="pl-h3">Not free for more work</h3>
        <ul v-if="notFree.length" class="candidates" aria-label="Not free for more work">
          <li v-for="c in notFree" :key="c.id" class="candidate is-muted">
            <div class="cand-head">
              <strong>{{ c.name }}</strong>
              <span class="pl-caption">{{ c.role }}</span>
              <Badge v-for="r in c.reasons" :key="r.code" :text="r.label" />
              <button type="button" class="pl-btn pl-btn-sm simulate" :disabled="fit.requiresHours" @click="simulate(c)">
                Simulate<span class="pl-sr-only"> for {{ c.name }}</span>
              </button>
            </div>
            <p class="pl-caption pl-mono line">Forecast {{ num(c.now.util, 0) }}% · {{ hours(c.now.freeHours) }} free now · {{ c.line }}</p>
          </li>
        </ul>
        <p class="pl-caption">RM may still simulate anyone listed: the suggestion is about capacity only.</p>
      </template>

      <h3 class="pl-h3">Simulated assignments</h3>
      <p v-if="!log.length" class="pl-caption">None yet. A simulation changes forecasts here only, never Jira.</p>
      <ul v-else class="log" aria-label="Simulated assignments">
        <li v-for="a in log" :key="a.itemKey">
          <Badge text="Simulated" tone="accent" />
          <span class="pl-key">{{ a.itemKey }}</span>
          <span>{{ a.title }} · {{ a.pod }} → {{ a.person }} · {{ hours(a.hours) }}</span>
          <button type="button" class="pl-btn pl-btn-sm" @click="undo(a.itemKey)">Undo<span class="pl-sr-only"> {{ a.itemKey }}</span></button>
        </li>
      </ul>
      <div v-if="log.length">
        <button type="button" class="pl-btn pl-btn-sm" @click="resetOpen = true">Reset assignments</button>
      </div>
    </div>
  </PlDrawer>

  <PlConfirm
    :open="!!pending"
    title="Simulate assignment"
    :message="confirmMessage"
    confirm-label="Simulate"
    @confirm="confirmSimulate"
    @cancel="pending = null"
  />
  <PlConfirm
    :open="resetOpen"
    title="Reset assignments"
    message="Remove every simulated assignment? The tickets return to the unassigned lists and forecasts go back to Team utilization's figures."
    confirm-label="Reset"
    @confirm="confirmReset"
    @cancel="resetOpen = false"
  />
</template>

<style scoped>
.assign-body {
  display: grid;
  gap: var(--space-3);
  min-width: 0;
}

.assign-body > * {
  min-width: 0;
  margin: 0;
}

.facts {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(140px, 1fr));
  gap: var(--space-3);
}

.facts dd,
.figures dd {
  margin: var(--space-1) 0 0;
}

.controls {
  display: flex;
  flex-wrap: wrap;
  align-items: flex-end;
  gap: var(--space-4);
}

.controls > .pl-field {
  flex: 0 1 240px;
}

.toggle {
  display: inline-flex;
  align-items: center;
  gap: var(--space-2);
  margin-bottom: var(--space-2);
}

h3.pl-h3:not(:first-child) {
  margin-top: var(--space-3);
}

.candidates,
.log,
.issues {
  display: grid;
  gap: var(--space-3);
  margin: 0;
  padding: 0;
  list-style: none;
}

.candidate {
  display: grid;
  gap: var(--space-2);
  padding: var(--space-3);
  border: 1px solid var(--border);
  border-radius: var(--radius-md);
  min-width: 0;
}

.candidate[data-label='best'] {
  border-color: var(--ok, var(--border));
  box-shadow: inset 3px 0 0 var(--ok, var(--border));
}

.candidate.is-muted {
  background: var(--surface-sunken);
}

.cand-head {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--space-2);
}

.simulate {
  margin-left: auto;
}

.cells {
  display: grid;
  grid-template-columns: repeat(10, minmax(40px, 1fr));
  gap: 4px;
  overflow-x: auto;
}

.figures {
  display: flex;
  flex-wrap: wrap;
  gap: var(--space-5);
  margin: 0;
}

.line,
.candidate p {
  margin: 0;
}

.issues {
  gap: var(--space-1);
  margin-top: var(--space-1);
}

.log li {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--space-2);
}
</style>
