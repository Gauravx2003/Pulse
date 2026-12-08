<script setup>
// Road map (reference 9.2 "Screen detail — Road map", spec growth/roadmap): an identity header with Add
// milestone; the milestone timeline (agreed in 1:1s: the employee proposes, the manager confirms) beside
// promotion readiness (target and criteria Met / Open, from the calc service); and the skills matrix
// rated by the manager (current, needed for the next level, gap). Everything comes from
// GET /roadmap/people/:id, which also says who may propose and confirm; a person the user may not see
// gets the no-access card. `?person=<id>` opens a given person's road map (links from other screens).
// Change roadmap-milestone-completion adds the milestone actions (Update, Request done, Mark done,
// Confirm done / Send back) and the skills form (Rate skill, Edit, Remove), shown from the server's
// `can` flags, never from the role; `?milestone=<id>` (notification links) scrolls to and highlights a
// milestone; a 409 on any write reloads the road map with a notice. The Readiness card has Set target, or
// Edit and Clear once a target exists (`can.setTarget`); a saved target reloads so readiness reflects it.
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue';
import { useRoute } from 'vue-router';
import { api } from '@/api/client.js';
import { Badge } from '@/kit/index.js';
import { loadPeriods } from '@/shell/period.js';
import { loadPeople, people } from '@/shell/person.js';
import NoAccess from '@/shell/NoAccess.vue';
import { formatDateWithYear } from '@/ui/format.js';
import { PlAlert, PlCard, PlConfirm, PlLoading, PlPageHeader, PlTable, showToast } from '@/ui/index.js';
import { quarterLabel, quarterOf, quartersAround } from '../okrs/presentation.js';
import { useViewedPerson } from '../work/useViewedPerson.js';
import AddMilestoneModal from './AddMilestoneModal.vue';
import DecideDoneModal from './DecideDoneModal.vue';
import MilestoneUpdateModal from './MilestoneUpdateModal.vue';
import PromotionTargetModal from './PromotionTargetModal.vue';
import RateSkillModal from './RateSkillModal.vue';
import RequestDoneModal from './RequestDoneModal.vue';
import { CONFLICT_TEXT, milestoneActions, milestoneBadge, targetActions, targetLine } from './presentation.js';

const SKILL_COLUMNS = [
  { key: 'skill', label: 'Skill' },
  { key: 'current', label: 'Current' },
  { key: 'needed', label: 'Needed for next level' },
  { key: 'gap', label: 'Gap' },
];

const ACTION_COLUMN = { key: 'actions', label: 'Actions' };

/** How long a milestone opened from a link stays highlighted. */
const HIGHLIGHT_MS = 4000;

const STAGE_DOT = { done: 'is-done', now: 'is-now', next: '' };
const STAGE_TONE = { done: 'ok', now: 'brand', next: '' };

const route = useRoute();
const { id: viewedId, selfId } = useViewedPerson();

const personId = computed(() => (typeof route.query.person === 'string' && route.query.person) || viewedId.value);

const data = ref(null);
const error = ref('');
const noAccess = ref(false);
const adding = ref(false);
const confirming = ref(null);
const today = ref(null);

/** The milestone a modal is open on: Update, Request done, Review done request. */
const updating = ref(null);
const requesting = ref(null);
const deciding = ref(null);
const marking = ref(null);

/** Rate skill: open, with the row being edited or null for a new skill. */
const rating = ref({ open: false, skill: null });
const removing = ref(null);
const removeBusy = ref(false);

/** Promotion target: the modal is open, the Clear confirm is open, Clear is running. */
const settingTarget = ref(false);
const clearingTarget = ref(false);
const clearBusy = ref(false);

/** The milestone highlighted from `?milestone=`. */
const highlighted = ref(null);

onMounted(async () => {
  loadPeople().catch((e) => console.error('GET /people failed', e));

  try {
    today.value = (await loadPeriods()).today;
  } catch (e) {
    console.error('GET /periods failed', e);
  }
});

let request = 0;

watch(personId, load, { immediate: true });

async function load() {
  if (!personId.value) {
    return;
  }

  const mine = ++request;

  error.value = '';
  noAccess.value = false;

  try {
    const body = await api.get(`/roadmap/people/${encodeURIComponent(personId.value)}`, { quiet: true });

    if (mine === request) {
      data.value = body;
    }
  } catch (e) {
    if (mine !== request) {
      return;
    }

    data.value = null;

    if (e.status === 403 || e.status === 404) {
      noAccess.value = true;
    } else {
      error.value = e.message || 'The road map could not be loaded.';
    }
  }
}

const person = computed(() => (people.value ?? []).find((p) => p.id === personId.value) ?? null);
const self = computed(() => !!personId.value && personId.value === selfId.value);

const title = computed(() => person.value?.name ?? (self.value ? 'My road map' : 'Road map'));
const caption = computed(() => [person.value?.title, person.value?.department].filter(Boolean).join(' · '));

const can = computed(() => data.value?.can ?? {});
const skillColumns = computed(() => (can.value.rate ? [...SKILL_COLUMNS, ACTION_COLUMN] : SKILL_COLUMNS));
const milestones = computed(() => data.value?.milestones ?? []);

/** The readiness payload, or null when the calc service has nothing for this person. */
const readiness = computed(() => {
  const r = data.value?.readiness;

  return r && !r.notApplicable ? r : null;
});

/**
 * The stored promotion target `{level, title, on, epicKey, version}`, or null. A server that does not
 * send `promotionTarget` yet falls back to the target inside readiness (read-only: no version).
 */
const promotionTarget = computed(() => {
  if (data.value && 'promotionTarget' in data.value) {
    return data.value.promotionTarget ?? null;
  }

  const t = readiness.value?.target;

  return t && !t.notApplicable ? { level: t.level, title: t.title, on: t.targetOn } : null;
});

const track = computed(() => (promotionTarget.value?.title ? `${promotionTarget.value.title} track` : 'Current track'));
const targetText = computed(() => targetLine(promotionTarget.value));
const targetButtons = computed(() => targetActions(promotionTarget.value, can.value));

const criteria = computed(() => readiness.value?.criteria ?? []);

const skills = computed(() => data.value?.skills?.items ?? []);

/** The "When" the Add milestone form suggests: the quarter after today's. */
const nextQuarter = computed(() => (today.value ? quarterLabel(quartersAround(quarterOf(today.value), 0, 1)[0]) : ''));

function proposed(m) {
  return m.status === 'proposed';
}

function badgeText(m) {
  return milestoneBadge(m);
}

function badgeTone(m) {
  return proposed(m) ? 'info' : STAGE_TONE[m.stage] ?? '';
}

function actions(m) {
  return milestoneActions(m, can.value);
}

function progressOf(m) {
  return typeof m.progress === 'number' ? Math.min(Math.max(m.progress, 0), 100) : null;
}

async function confirm(m) {
  confirming.value = m.id;

  try {
    await api.post(`/roadmap/milestones/${m.id}/confirm`, { version: m.version }, { quiet: true });

    showToast('Milestone confirmed');

    await load();
  } catch (e) {
    if (e.status === 409) {
      await conflict();
    } else {
      showToast(e.message || 'The milestone could not be confirmed.');
    }
  } finally {
    confirming.value = null;
  }
}

/** A write found the data changed since it was read: close the forms, say so and reload. */
async function conflict() {
  updating.value = null;
  requesting.value = null;
  deciding.value = null;

  showToast(CONFLICT_TEXT);

  await load();
}

/** A milestone modal saved: close it and reload the road map. */
function milestoneSaved() {
  updating.value = null;
  requesting.value = null;
  deciding.value = null;
  load();
}

async function markDone(m) {
  marking.value = m.id;

  try {
    await api.post(`/roadmap/milestones/${m.id}/complete`, { version: m.version }, { quiet: true });

    showToast('Milestone marked done');

    await load();
  } catch (e) {
    if (e.status === 409) {
      await conflict();
    } else {
      showToast(e.message || 'The milestone could not be marked done.');
    }
  } finally {
    marking.value = null;
  }
}

/** Who completed a Done milestone and when, or ''. */
function completedText(m) {
  if (m.stage !== 'done' || !m.completedAt) {
    return '';
  }

  return `Marked as DONE on ${formatDateWithYear(m.completedAt)}${m.completedByName ? ` by ${m.completedByName}` : ''}`;
}

// ------------------------------------------------------------------ ?milestone= highlight

const wantedMilestone = computed(() => (typeof route.query.milestone === 'string' && route.query.milestone) || null);

let highlightTimer = null;

/** The milestone last scrolled to, so a reload after a write does not scroll again. */
let shown = null;

watch(
  [wantedMilestone, data],
  async ([id, body]) => {
    if (!id || id === shown || !(body?.milestones ?? []).some((m) => m.id === id)) {
      return;
    }

    shown = id;

    await nextTick();

    document.getElementById(`milestone-${id}`)?.scrollIntoView?.({ behavior: 'smooth', block: 'center' });

    highlighted.value = id;

    clearTimeout(highlightTimer);

    highlightTimer = setTimeout(() => {
      highlighted.value = null;
    }, HIGHLIGHT_MS);
  },
  { immediate: true },
);

onBeforeUnmount(() => clearTimeout(highlightTimer));

// ------------------------------------------------------------------ skills form

function openRate(skill = null) {
  rating.value = { open: true, skill };
}

/** The saved rating, with its gap, replaces its row or joins the table. */
function rated(saved) {
  rating.value = { open: false, skill: null };

  const box = data.value?.skills;

  if (!box || !saved?.id) {
    load();
    return;
  }

  const i = box.items.findIndex((s) => s.id === saved.id);

  box.items = i < 0 ? [...box.items, saved] : box.items.map((s, n) => (n === i ? saved : s));
  box.empty = !box.items.length;
}

async function removeSkill() {
  const skill = removing.value;

  removeBusy.value = true;

  try {
    await api.delete(`/roadmap/people/${encodeURIComponent(personId.value)}/skills/${skill.id}`, { quiet: true });

    showToast(`${skill.skill} removed`);

    const box = data.value?.skills;

    if (box) {
      box.items = box.items.filter((s) => s.id !== skill.id);
      box.empty = !box.items.length;
    }

    removing.value = null;
  } catch (e) {
    showToast(e.message || 'The skill could not be removed.');
  } finally {
    removeBusy.value = false;
  }
}

function saved() {
  adding.value = false;
  load();
}

// ------------------------------------------------------------------ promotion target

function targetSaved() {
  settingTarget.value = false;
  load();
}

async function targetConflict() {
  settingTarget.value = false;

  await conflict();
}

async function clearTarget() {
  clearBusy.value = true;

  try {
    await api.delete(`/roadmap/people/${encodeURIComponent(personId.value)}/promotion-target`, { quiet: true });

    showToast('Promotion target cleared');

    clearingTarget.value = false;

    await load();
  } catch (e) {
    showToast(e.message || 'The promotion target could not be cleared.');
  } finally {
    clearBusy.value = false;
  }
}
</script>

<template>
  <NoAccess v-if="noAccess" />
  <div v-else class="pl-page">
    <PlPageHeader eyebrow="Road map" :title="title" :caption="caption">
      <template #actions>
        <button v-if="can.propose" type="button" class="pl-btn pl-btn-primary" @click="adding = true">Add milestone</button>
      </template>
    </PlPageHeader>

    <PlAlert v-if="error" badge="Error" tone="danger">
      {{ error }}
      <template #action>
        <button type="button" class="pl-btn pl-btn-sm" @click="load">Retry</button>
      </template>
    </PlAlert>

    <PlLoading v-if="!data && !error" />

    <template v-if="data">
      <div class="pl-grid g21">
        <PlCard
          title="Road map"
          subtitle="Agreed in 1:1s · employee proposes, manager confirms"
          :empty="!milestones.length"
          empty-text="No milestones yet. Propose the first one in your next 1:1."
        >
          <template #actions>
            <Badge :text="track" tone="brand" />
          </template>
          <ol class="pl-road">
            <li v-for="m in milestones" :id="`milestone-${m.id}`" :key="m.id" :class="['pl-road-item', { 'is-highlighted': highlighted === m.id }]">
              <span :class="['pl-road-dot', STAGE_DOT[m.stage]]" aria-hidden="true"></span>
              <div class="body">
                <div class="pl-h3">{{ m.title }}</div>
                <div class="pl-caption">{{ [m.when, m.value].filter(Boolean).join(' · ') }}</div>
                <div v-if="progressOf(m) !== null" class="pl-road-prog" role="img" :aria-label="`${m.title}: ${progressOf(m)}%`">
                  <i :style="{ width: `${progressOf(m)}%` }"></i>
                </div>
                <div v-if="progressOf(m) !== null && m.stage !== 'done'" class="pl-caption">{{ progressOf(m) }}%</div>
                <div v-if="completedText(m)" class="pl-caption">{{ completedText(m) }}</div>
                <div v-if="m.doneRequest && m.stage !== 'done'" class="request">
                  <Badge :text="`Done requested · ${formatDateWithYear(m.doneRequest.at)}`" tone="warn" />
                  <p v-if="m.doneRequest.note" class="pl-caption quote">“{{ m.doneRequest.note }}”</p>
                </div>
                <div v-if="m.sentBack && !m.doneRequest && m.stage !== 'done'" class="pl-note sent-back" role="note">
                  <strong>Sent back</strong>
                  <span class="pl-caption"> · {{ formatDateWithYear(m.sentBack.at) }}<template v-if="m.sentBack.byName"> by {{ m.sentBack.byName }}</template></span>
                  <div>{{ m.sentBack.reason }}</div>
                </div>
              </div>
              <div class="side">
                <Badge :text="badgeText(m)" :tone="badgeTone(m)" />
                <button
                  v-if="actions(m).confirm"
                  type="button"
                  class="pl-btn pl-btn-sm"
                  :disabled="confirming === m.id"
                  :aria-label="`Confirm: ${m.title}`"
                  @click="confirm(m)"
                >Confirm</button>
                <button
                  v-if="actions(m).decide"
                  type="button"
                  class="pl-btn pl-btn-sm pl-btn-primary"
                  :aria-label="`Review done request: ${m.title}`"
                  @click="deciding = m"
                >Review</button>
                <button
                  v-if="actions(m).update"
                  type="button"
                  class="pl-btn pl-btn-sm"
                  :aria-label="`Update: ${m.title}`"
                  @click="updating = m"
                >Update</button>
                <button
                  v-if="actions(m).requestDone"
                  type="button"
                  class="pl-btn pl-btn-sm"
                  :aria-label="`Request done: ${m.title}`"
                  @click="requesting = m"
                >Request done</button>
                <button
                  v-if="actions(m).markDone"
                  type="button"
                  class="pl-btn pl-btn-sm"
                  :disabled="marking === m.id"
                  :aria-label="`Mark done: ${m.title}`"
                  @click="markDone(m)"
                >Mark done</button>
              </div>
            </li>
          </ol>
        </PlCard>

        <PlCard title="Promotion readiness" :empty="!readiness && !promotionTarget" empty-text="No promotion target set yet.">
          <template v-if="targetButtons.set || targetButtons.edit" #actions>
            <button v-if="targetButtons.set" type="button" class="pl-btn pl-btn-sm" @click="settingTarget = true">Set target</button>
            <span v-else class="row-actions">
              <button type="button" class="pl-btn pl-btn-sm" aria-label="Edit promotion target" @click="settingTarget = true">Edit</button>
              <button type="button" class="pl-btn pl-btn-sm pl-btn-danger" aria-label="Clear promotion target" @click="clearingTarget = true">Clear</button>
            </span>
          </template>
          <div class="pl-eyebrow">Target</div>
          <div class="pl-h3 target">{{ targetText || 'No target level set' }}</div>
          <ul class="criteria">
            <li v-for="c in criteria" :key="c.key" class="criterion">
              <Badge :text="c.status" :tone="c.met ? 'ok' : ''" />
              <div>
                <div>{{ c.label }}</div>
                <div v-if="c.detail" class="pl-caption">{{ c.detail }}</div>
              </div>
            </li>
          </ul>
        </PlCard>
      </div>

      <PlCard title="Skills matrix" subtitle="Rated by manager against the level guide" :empty="!skills.length" empty-text="No skills matrix yet for this role.">
        <template v-if="can.rate" #actions>
          <button type="button" class="pl-btn pl-btn-sm" @click="openRate()">Rate skill</button>
        </template>
        <PlTable :columns="skillColumns" :rows="skills" row-key="id" label="Skills matrix">
          <template #cell-current="{ row }">
            <span class="pl-dots" role="img" :aria-label="`Current ${row.current} of 5`"><i v-for="d in 5" :key="d" :class="{ on: d <= row.current }"></i></span>
          </template>
          <template #cell-needed="{ row }">
            <span class="pl-dots" role="img" :aria-label="`Needed ${row.needed} of 5`"><i v-for="d in 5" :key="d" :class="{ on: d <= row.needed }"></i></span>
          </template>
          <template #cell-gap="{ row }">
            <Badge :text="row.gap" :tone="row.gap === 'Ready' ? 'ok' : 'accent'" />
          </template>
          <template #cell-actions="{ row }">
            <span class="row-actions">
              <button type="button" class="pl-btn pl-btn-sm" :aria-label="`Edit ${row.skill}`" @click="openRate(row)">Edit</button>
              <button type="button" class="pl-btn pl-btn-sm pl-btn-danger" :aria-label="`Remove ${row.skill}`" @click="removing = row">Remove</button>
            </span>
          </template>
        </PlTable>
      </PlCard>
    </template>

    <AddMilestoneModal :open="adding" :person-id="personId ?? ''" :default-when="nextQuarter" @close="adding = false" @saved="saved" />
    <MilestoneUpdateModal
      :open="!!updating"
      :milestone="updating"
      :full="!!can.complete"
      @close="updating = null"
      @saved="milestoneSaved"
      @conflict="conflict"
    />
    <RequestDoneModal :open="!!requesting" :milestone="requesting" @close="requesting = null" @saved="milestoneSaved" @conflict="conflict" />
    <DecideDoneModal :open="!!deciding" :milestone="deciding" @close="deciding = null" @saved="milestoneSaved" @conflict="conflict" />
    <RateSkillModal
      :open="rating.open"
      :person-id="personId ?? ''"
      :skill="rating.skill"
      @close="rating = { open: false, skill: null }"
      @saved="rated"
    />
    <PromotionTargetModal
      :open="settingTarget"
      :person-id="personId ?? ''"
      :target="promotionTarget"
      :today="today ?? ''"
      @close="settingTarget = false"
      @saved="targetSaved"
      @conflict="targetConflict"
    />
    <PlConfirm
      :open="clearingTarget"
      title="Clear promotion target"
      message="Clear the promotion target? Readiness shows no target until a new one is set."
      confirm-label="Clear"
      :busy="clearBusy"
      @cancel="clearingTarget = false"
      @confirm="clearTarget"
    />
    <PlConfirm
      :open="!!removing"
      title="Remove skill"
      :message="`Remove ${removing?.skill ?? 'this skill'} from the skills matrix? Its rating is deleted.`"
      confirm-label="Remove"
      :busy="removeBusy"
      @cancel="removing = null"
      @confirm="removeSkill"
    />
  </div>
</template>

<style scoped>
.g21 {
  grid-template-columns: minmax(0, 2fr) minmax(0, 1fr);
  align-items: start;
}

@media (max-width: 900px) {
  .g21 {
    grid-template-columns: minmax(0, 1fr);
  }
}

.pl-road {
  list-style: none;
  margin: 0;
  padding: 0;
}

.body {
  min-width: 0;
  overflow-wrap: anywhere;
}

.side {
  display: flex;
  flex-direction: column;
  align-items: flex-end;
  gap: var(--space-2);
}

.pl-road-item.is-highlighted {
  border-radius: var(--radius-md);
  background: var(--surface-sunken);
  box-shadow: 0 0 0 2px var(--focus);
  transition: background 0.3s, box-shadow 0.3s;
}

.request {
  display: grid;
  justify-items: start;
  gap: var(--space-1);
  margin-top: var(--space-2);
}

.quote {
  margin: 0;
  white-space: pre-line;
}

.sent-back {
  margin-top: var(--space-2);
  border-left: 3px solid var(--warn);
  white-space: pre-line;
}

.row-actions {
  display: inline-flex;
  gap: var(--space-2);
}

.target {
  margin: var(--space-1) 0 var(--space-3);
}

.criteria {
  list-style: none;
  margin: 0;
  padding: 0;
  display: grid;
  gap: var(--space-2);
}

.criterion {
  display: grid;
  grid-template-columns: auto minmax(0, 1fr);
  gap: var(--space-2);
  align-items: start;
}
</style>
