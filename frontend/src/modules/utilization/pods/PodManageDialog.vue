<script setup>
// Manage PODs (change pod-utilization-prototype, design decisions 5 and 13; spec work/pod-utilization "Owning POD
// mapping"). Creates and edits a POD of the demo configuration: name, code, lead, active, its Owning POD value
// (counted against the mock items, never re-owning them) and members. There is no percentage allocation. Save goes
// through `savePod`, which refuses an invalid POD and then changes nothing.
//
// TRANSITION (task 9): the allocation inputs and Jira project/component chips are gone with the revised store; task
// 11.2 completes this dialog (read-only project, Proposed Jira field note, membership classification).
import { computed, reactive, ref, watch } from 'vue';
import { PlField, PlFormError, PlModal, showToast } from '@/ui/index.js';
import { seedEmployees } from './podMock.js';
import { jqlPreview, ownershipMatches, podState, savePod } from './podStore.js';

const props = defineProps({
  open: { type: Boolean, default: false },
  /** `{ pods, memberships, employees, period }` (podMetrics), null while the period loads */
  model: { type: Object, default: null },
  /** The POD to edit first (the open detail); the first POD by name otherwise. */
  podId: { type: String, default: null },
});

const emit = defineEmits(['close']);

const NEW = '__new';

const employees = [...seedEmployees()].sort((a, b) => a.name.localeCompare(b.name));

const employeesById = Object.fromEntries(employees.map((e) => [e.id, e]));

const selected = ref(NEW);

const draft = reactive({ id: null, name: '', code: '', leadId: '', active: true, owningPodValue: '', members: [] });

const errors = ref([]);

const addMemberId = ref('');

const podsByName = computed(() => [...podState.pods].sort((a, b) => a.name.localeCompare(b.name)));

const podOptions = computed(() => [
  ...podsByName.value.map((p) => ({ value: p.id, label: p.active ? p.name : `${p.name} (inactive)` })),
  { value: NEW, label: 'New POD' },
]);

const leadOptions = employees.map((e) => ({ value: e.id, label: `${e.name} · ${e.role}` }));

const isNew = computed(() => selected.value === NEW);

function load(podId) {
  const pod = podState.pods.find((p) => p.id === podId) ?? null;

  errors.value = [];
  addMemberId.value = '';
  Object.assign(draft, {
    id: pod?.id ?? null,
    name: pod?.name ?? '',
    code: pod?.code ?? '',
    leadId: pod?.leadId ?? '',
    active: pod?.active ?? true,
    owningPodValue: pod?.owningPodValue ?? '',
    members: podState.memberships
      .filter((m) => pod && m.podId === pod.id)
      .map((m) => ({ employeeId: m.employeeId }))
      .sort((a, b) => employeesById[a.employeeId].name.localeCompare(employeesById[b.employeeId].name)),
  });
}

watch(
  () => props.open,
  (open) => {
    if (open) {
      const start = podState.pods.some((p) => p.id === props.podId) ? props.podId : (podsByName.value[0]?.id ?? NEW);

      selected.value = start;
      load(start);
    }
  },
  { immediate: true },
);

function pick(value) {
  selected.value = value || NEW;
  load(selected.value === NEW ? null : selected.value);
}

// ---------------------------------------------------------------------------------------------------------------
// Owning POD mapping (demo only)

const matchCount = computed(() => (props.model ? ownershipMatches(draft.owningPodValue, props.model.period.items).length : null));

const jql = computed(() => jqlPreview(draft.owningPodValue));

// ---------------------------------------------------------------------------------------------------------------
// Members

const memberRows = computed(() => draft.members.map((m) => ({ member: m, employee: employeesById[m.employeeId] })));

const addOptions = computed(() => {
  const inPod = new Set(draft.members.map((m) => m.employeeId));

  return employees.filter((e) => !inPod.has(e.id)).map((e) => ({ value: e.id, label: `${e.name} · ${e.role}` }));
});

function addMember(employeeId) {
  if (!employeeId || draft.members.some((m) => m.employeeId === employeeId)) {
    return;
  }

  draft.members.push({ employeeId });
  addMemberId.value = '';
}

function removeMember(employeeId) {
  draft.members = draft.members.filter((m) => m.employeeId !== employeeId);
}

// ---------------------------------------------------------------------------------------------------------------
// Save

function save() {
  const pod = {
    id: draft.id ?? undefined,
    name: draft.name,
    code: draft.code.trim().toUpperCase(),
    leadId: draft.leadId || null,
    active: draft.active,
    owningPodValue: draft.owningPodValue,
  };
  const result = savePod(pod, draft.members.map((m) => ({ employeeId: m.employeeId })));

  if (!result.ok) {
    errors.value = result.errors;

    return;
  }

  showToast(`${isNew.value ? 'POD created' : 'Saved'} · ${pod.name.trim()}`);
  emit('close');
}
</script>

<template>
  <PlModal :open="open" title="Manage PODs" size="lg" @close="emit('close')">
    <form class="pl-form" novalidate @submit.prevent="save">
      <p class="pl-note">
        Demo data: changes apply to every POD figure at once and are kept in this browser only. Reset demo data restores the
        seed.
      </p>

      <div class="pl-form-grid">
        <PlField :model-value="selected" label="POD" type="select" required :options="podOptions" @update:model-value="pick" />
      </div>

      <h3 class="pl-h3 section">{{ isNew ? 'New POD' : 'Details' }}</h3>
      <div class="pl-form-grid">
        <PlField v-model="draft.name" label="Name" required :maxlength="60" autocomplete="off" />
        <PlField v-model="draft.code" label="Code" required :maxlength="8" autocomplete="off" hint="2–8 uppercase letters" />
        <PlField v-model="draft.leadId" label="Lead" type="select" required :options="leadOptions" />
      </div>
      <label class="active-toggle">
        <input v-model="draft.active" type="checkbox" role="switch" class="pl-switch" />
        <span>Active</span>
      </label>

      <h3 class="pl-h3 section">Owning POD mapping</h3>
      <div class="pl-form-grid">
        <PlField v-model="draft.owningPodValue" label="Owning POD value" required :maxlength="40" autocomplete="off" hint="Unique, ignoring case" />
      </div>
      <p class="pl-caption pl-mono" data-testid="pod-jql">{{ jql }}</p>
      <p class="pl-caption" data-testid="jira-matches">
        <template v-if="matchCount === null">Mock items load with the period.</template>
        <template v-else>Matches {{ matchCount }} mock item{{ matchCount === 1 ? '' : 's' }} this period.</template>
        Demo only: no item changes its owning POD.
      </p>

      <h3 class="pl-h3 section">Members</h3>
      <p v-if="!memberRows.length" class="pl-caption">No members yet.</p>
      <div v-else class="pl-tbl-wrap">
        <table class="pl-table" aria-label="POD members">
          <thead>
            <tr>
              <th scope="col">Member</th>
              <th scope="col">Role</th>
              <th scope="col"><span class="pl-sr-only">Actions</span></th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="r in memberRows" :key="r.member.employeeId">
              <td>{{ r.employee.name }}</td>
              <td>{{ r.employee.role }}</td>
              <td class="num">
                <button type="button" class="pl-btn pl-btn-sm" :aria-label="`Remove ${r.employee.name}`" @click="removeMember(r.member.employeeId)">
                  Remove
                </button>
              </td>
            </tr>
          </tbody>
        </table>
      </div>
      <div class="pl-form-grid">
        <PlField
          :model-value="addMemberId"
          label="Add member"
          type="select"
          placeholder="Choose a person…"
          :options="addOptions"
          @update:model-value="addMember"
        />
      </div>

      <PlFormError v-for="e in errors" :key="e" :message="e" />
    </form>
    <template #actions>
      <button type="button" class="pl-btn" @click="emit('close')">Cancel</button>
      <button type="button" class="pl-btn pl-btn-primary" @click="save">{{ isNew ? 'Create POD' : 'Save' }}</button>
    </template>
  </PlModal>
</template>

<style scoped>
.section {
  margin: var(--space-2) 0 0;
}

.active-toggle {
  display: inline-flex;
  align-items: center;
  gap: var(--space-2);
}
</style>
