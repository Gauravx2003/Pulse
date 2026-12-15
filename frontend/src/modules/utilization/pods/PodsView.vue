<script setup>
// PODs view of Team utilization (change pod-utilization-prototype, task 3.2, design decisions 2, 8 and 9): the demo
// notice, the Overview / Shared resources sub-tabs (?tab=shared), a POD's detail (?pod=<id>, an unknown id falls back
// to the overview), Manage PODs and Reset demo data. Every figure comes from the mock period of the shared period key
// and the live demo configuration; nothing here calls the API.
import { computed, ref } from 'vue';
import { useRoute, useRouter } from 'vue-router';
import { kindOf, PlAlert, PlConfirm, PlLoading, PlTabs, showToast } from '@/ui/index.js';
import { generatePeriod, seedEmployees } from './podMock.js';
import { podState, resetDemo } from './podStore.js';
import PodDetail from './PodDetail.vue';
import PodManageDialog from './PodManageDialog.vue';
import PodOverview from './PodOverview.vue';
import PodSharedResources from './PodSharedResources.vue';

const props = defineProps({
  /** The shared period key (`s:S43`, `m:2026-09`, `r:8.2`); null until GET /periods has loaded. */
  periodKey: { type: String, default: null },
  /** GET /periods: { sprints, months, releases, ... } */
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

// a release has 10 working days per sprint when its sprints are known (design decision 4)
const period = computed(() =>
  props.periodKey ? generatePeriod(props.periodKey, employees, { sprintCount: periodItem.value?.sprints?.length }) : null,
);

const model = computed(() =>
  period.value ? { pods: podState.pods, memberships: podState.memberships, employees, period: period.value } : null,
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
    records. One allocation plan applies to every period. POD changes are kept in this browser only.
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

    <PodDetail v-if="pod" :model="model" :pod="pod" :period-label="periodLabel" @back="backToPods" />
    <PodSharedResources v-else-if="tab === 'shared'" :model="model" />
    <PodOverview v-else :model="model" :period-label="periodLabel" @open="openPod" />
  </template>

  <PodManageDialog :open="manageOpen" :model="model" :pod-id="pod?.id ?? null" @close="manageOpen = false" />
  <PlConfirm
    :open="resetOpen"
    title="Reset demo data"
    message="Restore the three seeded PODs and their members? Every POD and allocation change made in this browser is lost."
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
