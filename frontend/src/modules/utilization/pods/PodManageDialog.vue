<script setup>
// Manage PODs (change pod-utilization-prototype, task 6.1, design decisions 7 and 8; spec work/pod-utilization "POD
// management" and "Allocation limit"). Creates and edits a POD of the demo configuration: name, code, lead, active,
// a demo Jira mapping (counted against the mock items, never re-owning them) and members with allocations. Each
// member shows their running total across PODs with this dialog's unsaved values; Save goes through `savePod`, which
// refuses while any member of this POD is above 100% and then changes nothing.
import { computed, reactive, ref, watch } from 'vue';
import { Badge } from '@/kit/index.js';
import { PlField, PlFormError, PlModal, showToast } from '@/ui/index.js';
import { seedEmployees } from './podMock.js';
import { MAX_TOTAL_ALLOCATION, allocationTotals, jiraMatches, podState, savePod } from './podStore.js';

const props = defineProps({
  open: { type: Boolean, default: false },
  /** `{ pods, memberships, employees, period }` (podMetrics), null while the period loads */
  model: { type: Object, default: null },
  /** The POD to edit first (the open detail); the first POD by name otherwise. */
  podId: { type: String, default: null },
});

const emit = defineEmits(['close']);

const NEW = '__new';

const DEFAULT_ALLOCATION = 50;

const employees = [...seedEmployees()].sort((a, b) => a.name.localeCompare(b.name));

const employeesById = Object.fromEntries(employees.map((e) => [e.id, e]));

const selected = ref(NEW);

const draft = reactive({ id: null, name: '', code: '', leadId: '', active: true, projects: [], components: [], members: [] });

const errors = ref([]);

const newProject = ref('');

const newComponent = ref('');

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
  newProject.value = '';
  newComponent.value = '';
  addMemberId.value = '';
  Object.assign(draft, {
    id: pod?.id ?? null,
    name: pod?.name ?? '',
    code: pod?.code ?? '',
    leadId: pod?.leadId ?? '',
    active: pod?.active ?? true,
    projects: [...(pod?.jira.projects ?? [])],
    components: [...(pod?.jira.components ?? [])],
    members: podState.memberships
      .filter((m) => pod && m.podId === pod.id)
      .map((m) => ({ employeeId: m.employeeId, allocation: m.allocation }))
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
// Jira mapping (demo only)

const matchCount = computed(() =>
  props.model ? jiraMatches({ projects: draft.projects, components: draft.components }, props.model.period.items) : null,
);

function addChip(list, text, upper) {
  const value = upper ? text.trim().toUpperCase() : text.trim();

  if (value && !list.includes(value)) {
    list.push(value);
  }
}

function addProject() {
  addChip(draft.projects, newProject.value, true);
  newProject.value = '';
}

function addComponent() {
  addChip(draft.components, newComponent.value, false);
  newComponent.value = '';
}

function removeChip(list, value) {
  list.splice(list.indexOf(value), 1);
}

// ---------------------------------------------------------------------------------------------------------------
// Members

const totals = computed(() => allocationTotals({ podId: draft.id, members: draft.members }));

const memberRows = computed(() =>
  draft.members.map((m) => {
    const total = totals.value[m.employeeId] ?? 0;

    return { member: m, employee: employeesById[m.employeeId], total, over: total > MAX_TOTAL_ALLOCATION };
  }),
);

const addOptions = computed(() => {
  const inPod = new Set(draft.members.map((m) => m.employeeId));

  return employees.filter((e) => !inPod.has(e.id)).map((e) => ({ value: e.id, label: `${e.name} · ${e.role}` }));
});

function addMember(employeeId) {
  if (!employeeId || draft.members.some((m) => m.employeeId === employeeId)) {
    return;
  }

  // start at the person's remaining headroom, so a new member does not push them over 100% by default
  const used = totals.value[employeeId] ?? 0;
  const headroom = MAX_TOTAL_ALLOCATION - used;

  draft.members.push({ employeeId, allocation: headroom >= 1 ? Math.min(DEFAULT_ALLOCATION, headroom) : DEFAULT_ALLOCATION });
  addMemberId.value = '';
}

function removeMember(employeeId) {
  draft.members = draft.members.filter((m) => m.employeeId !== employeeId);
}

function setAllocation(member, raw) {
  member.allocation = raw === '' ? null : Number(raw);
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
    jira: { projects: [...draft.projects], components: [...draft.components] },
  };
  const result = savePod(pod, draft.members.map((m) => ({ employeeId: m.employeeId, allocation: m.allocation })));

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

      <h3 class="pl-h3 section">Jira ownership mapping</h3>
      <div class="mapping">
        <div class="chip-field">
          <span class="pl-field-label" id="pod-jira-projects">Projects</span>
          <ul class="chips" aria-labelledby="pod-jira-projects">
            <li v-for="p in draft.projects" :key="p" class="chip">
              <span class="pl-mono">{{ p }}</span>
              <button type="button" class="chip-x" :aria-label="`Remove project ${p}`" @click="removeChip(draft.projects, p)">×</button>
            </li>
          </ul>
          <div class="chip-add">
            <input
              v-model="newProject"
              class="pl-input is-sm"
              aria-label="Add Jira project"
              placeholder="Project key"
              maxlength="12"
              @keydown.enter.prevent="addProject"
            />
            <button type="button" class="pl-btn pl-btn-sm" :disabled="!newProject.trim()" @click="addProject">Add project</button>
          </div>
        </div>
        <div class="chip-field">
          <span class="pl-field-label" id="pod-jira-components">Components</span>
          <ul class="chips" aria-labelledby="pod-jira-components">
            <li v-for="c in draft.components" :key="c" class="chip">
              <span>{{ c }}</span>
              <button type="button" class="chip-x" :aria-label="`Remove component ${c}`" @click="removeChip(draft.components, c)">×</button>
            </li>
          </ul>
          <div class="chip-add">
            <input
              v-model="newComponent"
              class="pl-input is-sm"
              aria-label="Add Jira component"
              placeholder="Component"
              maxlength="40"
              @keydown.enter.prevent="addComponent"
            />
            <button type="button" class="pl-btn pl-btn-sm" :disabled="!newComponent.trim()" @click="addComponent">Add component</button>
          </div>
        </div>
      </div>
      <p class="pl-caption" data-testid="jira-matches">
        <template v-if="matchCount === null">Mock items load with the period.</template>
        <template v-else-if="!draft.projects.length">No project mapped: no mock item matches.</template>
        <template v-else>Matches {{ matchCount }} mock item{{ matchCount === 1 ? '' : 's' }} this period.</template>
        Demo only: no item changes its owning POD.
      </p>

      <h3 class="pl-h3 section">Members</h3>
      <p v-if="!memberRows.length" class="pl-caption">No members: this POD has no capacity.</p>
      <div v-else class="pl-tbl-wrap">
        <table class="pl-table" aria-label="POD members">
          <thead>
            <tr>
              <th scope="col">Member</th>
              <th scope="col">Role</th>
              <th scope="col" class="num">Allocation</th>
              <th scope="col" class="num">Total across PODs</th>
              <th scope="col"><span class="pl-sr-only">Actions</span></th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="r in memberRows" :key="r.member.employeeId">
              <td>{{ r.employee.name }}</td>
              <td>{{ r.employee.role }}</td>
              <td class="num">
                <span class="alloc">
                  <input
                    class="pl-input is-sm alloc-input"
                    type="number"
                    min="1"
                    max="100"
                    step="1"
                    :value="r.member.allocation ?? ''"
                    :aria-label="`Allocation for ${r.employee.name}`"
                    @input="setAllocation(r.member, $event.target.value)"
                  />
                  <span aria-hidden="true">%</span>
                </span>
              </td>
              <td class="num">
                <Badge v-if="r.over" tone="danger" :text="`${r.total}%`" />
                <span v-else>{{ r.total }}%</span>
              </td>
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

.mapping {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: var(--space-3) var(--space-4);
}

@media (max-width: 560px) {
  .mapping {
    grid-template-columns: minmax(0, 1fr);
  }
}

.chip-field {
  display: flex;
  flex-direction: column;
  gap: var(--space-1);
  min-width: 0;
}

.chips {
  display: flex;
  flex-wrap: wrap;
  gap: var(--space-1);
  margin: 0;
  padding: 0;
  list-style: none;
  min-height: 24px;
}

.chip {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  border: 1px solid var(--border);
  background: var(--surface-raised);
  color: var(--ink);
  border-radius: 999px;
  padding: 2px 4px 2px var(--space-2);
  font-size: 12px;
  line-height: 20px;
}

.chip-x {
  border: 0;
  background: none;
  color: var(--ink-muted);
  font: inherit;
  line-height: 1;
  padding: 0 4px;
  cursor: pointer;
}

.chip-x:hover {
  color: var(--ink);
}

.chip-add {
  display: flex;
  flex-wrap: wrap;
  gap: var(--space-1);
}

.chip-add .pl-input {
  flex: 1 1 120px;
}

.alloc {
  display: inline-flex;
  align-items: center;
  gap: 4px;
}

.alloc-input {
  width: 72px;
  text-align: right;
}
</style>
