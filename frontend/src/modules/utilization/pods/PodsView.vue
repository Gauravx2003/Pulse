<script setup>
// PODs view of Team utilization (change pod-utilization-prototype, tasks 3.2 and 11.1, design decisions 2, 8 and 11):
// the demo notice, the Overview / Shared resources sub-tabs (?tab=shared), a POD's detail (?pod=<id>, an unknown id
// falls back to the overview), Manage PODs and Reset demo data. It builds the Team utilization response once per
// period (`teamFor`, with the simulated assignments) and passes it down, so every view reads the same rows. Nothing
// here calls the API.
//
// TRANSITION (until 12.1): PodSharedResources still reads the first prototype's `legacyModel`
// (`{ pods, memberships, employees, period }`); 12.1 moves it to `model`.
import { computed, ref } from 'vue';
import { useRoute, useRouter } from 'vue-router';
import { kindOf, PlAlert, PlConfirm, PlLoading, PlTabs, showToast } from '@/ui/index.js';
import { setSharedPeriod } from '@/shell/period.js';
import { generatePeriod, seedEmployees } from './podMock.js';
import { podState, resetDemo } from './podStore.js';
import { teamFor } from './podTeamAdapter.js';
import PodAssignDrawer from './PodAssignDrawer.vue';
import PodDetail from './PodDetail.vue';
import PodManageDialog from './PodManageDialog.vue';
import PodOverview from './PodOverview.vue';
import PodSharedResources from './PodSharedResources.vue';

const props = defineProps({
  /** The shared period key (`s:S43`, `m:2026-09`, `r:8.2`); null until GET /periods has loaded. */
  periodKey: { type: String, default: null },
  /** GET /periods: { sprints, months, releases, activeSprint, ... } */
  periods: { type: Object, default: null },
});

const SUB_TABS = [
  { key: 'overview', label: 'Overview' },
  { key: 'shared', label: 'Shared resources' },
];

const route = useRoute();
const router = useRouter();

const employees = seedEmployees();

const periodItem = computed(() => {
  const list = props.periods?.[`${kindOf(props.periodKey)}s`] ?? [];

  return list.find((p) => p.key === props.periodKey) ?? null;
});

const periodLabel = computed(() => periodItem.value?.label ?? props.periodKey ?? '');

const sprintLabels = computed(() => new Map((props.periods?.sprints ?? []).map((p) => [p.key, p.short ?? p.label ?? p.key])));

const activeSprint = computed(() => props.periods?.activeSprint ?? null);

const liveLabel = computed(() => (activeSprint.value ? (sprintLabels.value.get(activeSprint.value) ?? '') : ''));

// the Team utilization response for the period, built once and shared by every view (design decision 2): the live
// layout for the active sprint, the planned layout for a sprint not started, the closed layout otherwise
const team = computed(() => {
  if (!props.periodKey) {
    return null;
  }

  const sprints = (periodItem.value?.sprints ?? []).map((k) => ({ key: String(k), short: sprintLabels.value.get(String(k)) ?? String(k) }));

  return teamFor(props.periodKey, podState.assignments, {
    activeSprint: activeSprint.value,
    planned: periodItem.value?.planned === true,
    sprintCount: sprints.length || undefined,
    sprints,
    periodShort: periodLabel.value,
  });
});

const model = computed(() =>
  team.value ? { pods: podState.pods, memberships: podState.memberships, employees, team: team.value } : null,
);

// transition: the first prototype’s period, until 12.1 moves Shared resources to `model`
const legacyModel = computed(() =>
  props.periodKey
    ? {
        pods: podState.pods,
        memberships: podState.memberships,
        employees,
        period: generatePeriod(props.periodKey, employees, { sprintCount: periodItem.value?.sprints?.length }),
      }
    : null,
);

const pod = computed(() => podState.pods.find((p) => p.id === route.query.pod) ?? null);

const tab = computed({
  get: () => (route.query.tab === 'shared' ? 'shared' : 'overview'),
  set: (value) => router.push({ query: { view: 'pods', ...(value === 'shared' ? { tab: 'shared' } : {}) } }),
});

function openPod(id) {
  router.push({ query: { view: 'pods', pod: id } });
}

function backToPods() {
  router.push({ query: { view: 'pods' } });
}

function openLive() {
  if (activeSprint.value) {
    setSharedPeriod(activeSprint.value);
  }
}

// the ticket whose capacity fit is open (Unassigned work on the overview or a detail)
const assignKey = ref(null);

const manageOpen = ref(false);
const resetOpen = ref(false);

function confirmReset() {
  resetDemo();
  resetOpen.value = false;
  showToast('Demo data reset: the three seeded PODs and their members are back.');
}
</script>

<template>
  <PlAlert badge="Demo data">
    Illustrative mock data for the POD model: the people, work items and hours are fictional, not drawn from Jira or Pulse
    records. Utilization and forecasts are Team utilization’s own figures for the same people. POD changes and simulated
    assignments are kept in this browser only.
  </PlAlert>

  <PlLoading v-if="!model" />

  <template v-else>
    <div class="pods-bar">
      <PlTabs v-if="!pod" v-model="tab" :tabs="SUB_TABS" label="PODs section" />
      <span v-else />
      <div class="pods-actions">
        <button type="button" class="pl-btn pl-btn-sm" @click="manageOpen = true">Manage PODs</button>
        <button type="button" class="pl-btn pl-btn-sm" @click="resetOpen = true">Reset demo data</button>
      </div>
    </div>

    <PodDetail
      v-if="pod"
      :model="model"
      :pod="pod"
      :period-label="periodLabel"
      :live-label="liveLabel"
      @back="backToPods"
      @assign="assignKey = $event"
      @live="openLive"
    />
    <PodSharedResources v-else-if="tab === 'shared'" :model="legacyModel" />
    <PodOverview
      v-else
      :model="model"
      :period-label="periodLabel"
      :live-label="liveLabel"
      @open="openPod"
      @assign="assignKey = $event"
      @live="openLive"
    />
  </template>

  <PodAssignDrawer :item-key="assignKey" :model="model" @close="assignKey = null" />
  <PodManageDialog :open="manageOpen" :model="model" :pod-id="pod?.id ?? null" @close="manageOpen = false" />
  <PlConfirm
    :open="resetOpen"
    title="Reset demo data"
    message="Restore the three seeded PODs and their members? Every POD change and simulated assignment made in this browser is lost."
    confirm-label="Reset"
    @confirm="confirmReset"
    @cancel="resetOpen = false"
  />
</template>

<style scoped>
.pods-bar {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-2);
}

.pods-actions {
  display: inline-flex;
  flex-wrap: wrap;
  gap: var(--space-2);
}
</style>
