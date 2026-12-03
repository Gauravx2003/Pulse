<template>
  <PlModal :open="open" title="Assign reviewers" size="lg" @close="emit('close')">
    <p v-if="isAdmin" class="pl-caption">
      Pick departments, the people to review in them and everyone who should give them feedback. Each reviewer is
      asked about each subject. Groups are derived: the subject is Self, their manager is Manager, the same
      department is Peers, others are Cross-department.
    </p>
    <p v-else class="pl-caption">
      Pick people from your team and the teammates who should review them. You are added as the manager reviewer of
      every subject. Groups are derived: the subject is Self, you are Manager, teammates are Peers.
    </p>

    <fieldset v-if="isAdmin" class="rv-pick rv-departments">
      <legend class="pl-field-label">Departments · {{ departments.length ? `${departments.length} selected` : 'all' }}</legend>
      <div class="rv-pick-bar">
        <label v-for="d in options.departments" :key="d" class="rv-check rv-chip">
          <input v-model="departments" type="checkbox" :value="d" />
          {{ d }}
        </label>
        <button v-if="departments.length" type="button" class="pl-btn pl-btn-sm" @click="departments.splice(0)">All departments</button>
      </div>
    </fieldset>

    <div class="rv-pick-grid">
      <fieldset class="rv-pick">
        <legend class="pl-field-label">Subjects<span class="req" aria-hidden="true">*</span> · {{ subjectIds.length }} selected</legend>
        <input v-model="subjectFilter" class="pl-input" type="search" placeholder="Filter by name" aria-label="Filter subjects" />
        <div class="rv-pick-bar">
          <button type="button" class="pl-btn pl-btn-sm" @click="selectAll(subjectIds, shownSubjects)">Select shown</button>
          <button type="button" class="pl-btn pl-btn-sm" @click="subjectIds.splice(0)">Clear</button>
        </div>
        <ul class="rv-pick-list" aria-label="Subjects">
          <li v-for="p in shownSubjects" :key="p.id">
            <label class="rv-check">
              <input v-model="subjectIds" type="checkbox" :value="p.id" />
              {{ p.name }}<span v-if="isAdmin && p.department" class="pl-caption"> · {{ p.department }}</span><span
                v-if="isAdmin && p.isManager"
                class="pl-caption"
              > · manager</span>
            </label>
          </li>
          <li v-if="!shownSubjects.length" class="pl-caption">{{ isAdmin ? 'Nobody matches.' : 'Nobody in your team matches.' }}</li>
        </ul>
      </fieldset>

      <fieldset class="rv-pick">
        <legend class="pl-field-label">Reviewers · {{ reviewerIds.length }} selected</legend>
        <input
          v-model="reviewerFilter"
          class="pl-input"
          type="search"
          :placeholder="isAdmin ? 'Filter by name or department' : 'Filter by name'"
          aria-label="Filter reviewers"
        />
        <div class="rv-pick-bar">
          <button type="button" class="pl-btn pl-btn-sm" @click="selectAll(reviewerIds, shownReviewers)">Select shown</button>
          <button type="button" class="pl-btn pl-btn-sm" @click="reviewerIds.splice(0)">Clear</button>
        </div>
        <ul class="rv-pick-list" aria-label="Reviewers">
          <li v-for="u in shownReviewers" :key="u.id">
            <label class="rv-check">
              <input v-model="reviewerIds" type="checkbox" :value="u.id" />
              {{ u.name }}<span v-if="isAdmin && u.department" class="pl-caption"> · {{ u.department }}</span>
            </label>
          </li>
          <li v-if="!shownReviewers.length" class="pl-caption">Nobody matches.</li>
        </ul>
      </fieldset>
    </div>

    <label class="rv-check">
      <input v-model="includeSelf" type="checkbox" />
      Ask each subject for a self review
    </label>
    <template v-if="isAdmin">
      <label class="rv-check">
        <input v-model="includeManager" type="checkbox" />
        Ask each subject's manager
      </label>
      <label class="rv-check">
        <input v-model="reviewManagers" type="checkbox" />
        Add me as a reviewer of the managers of these departments
      </label>
      <p v-if="reviewManagers" class="pl-caption">
        {{ managersToReview.length ? `You will review ${managersToReview.join(', ')}.` : 'Pick subjects to see their departments’ managers.' }}
        You only review managers: you are never paired with the other subjects, and a manager you already review is not
        asked again.
      </p>
    </template>

    <p class="pl-caption" aria-live="polite">{{ summary }}</p>
    <PlFormError v-if="error" :message="error" />

    <template #actions>
      <button type="button" class="pl-btn" @click="emit('close')">Cancel</button>
      <button type="button" class="pl-btn pl-btn-primary" :disabled="busy" @click="submit">Assign</button>
    </template>
  </PlModal>
</template>

<script setup>
// Assign reviewers for a 360° cycle (task 20.3): several subjects and several reviewers in one go. The
// server pairs every reviewer with every subject and enforces the rules shown here: a manager assigns
// within their own team and is always each subject's manager reviewer; an Admin picks across departments,
// may ask each subject's manager and may add themself as reviewer of the departments' managers (Admins
// review managers only). A subject reviews themself only when the self review is ticked.
import { computed, ref, watch } from 'vue';
import { PlFormError, PlModal } from '@/ui/index.js';

const props = defineProps({
  open: { type: Boolean, default: false },
  /**
   * GET /reviews/360/assign-options: { mode: 'manager' | 'admin', subjects: [{ id, name, department?, userId?,
   * managerId?, managerName?, isManager? }], reviewers: [{ id, name, department? }], departments: [name] }
   */
  options: { type: Object, default: () => ({ mode: 'manager', subjects: [], reviewers: [], departments: [] }) },
  /** the signed-in user's id: never listed among the managers they would review */
  meId: { type: String, default: '' },
  /** async ({ subjectIds, reviewerIds, includeSelf, includeManager, reviewManagers }) => void; throws an ApiError to show it */
  save: { type: Function, required: true },
});

const emit = defineEmits(['close', 'saved']);

const isAdmin = computed(() => props.options?.mode === 'admin');

const subjectIds = ref([]);
const reviewerIds = ref([]);
const departments = ref([]);
const subjectFilter = ref('');
const reviewerFilter = ref('');
const includeSelf = ref(false);
const includeManager = ref(true);
const reviewManagers = ref(false);
const error = ref('');
const busy = ref(false);

watch(
  () => props.open,
  (open) => {
    if (open) {
      subjectIds.value = [];
      reviewerIds.value = [];
      departments.value = [];
      subjectFilter.value = '';
      reviewerFilter.value = '';
      includeSelf.value = false;
      includeManager.value = true;
      reviewManagers.value = false;
      error.value = '';
    }
  },
  { immediate: true },
);

const norm = (s) => (s ?? '').trim().toLowerCase();

function matches(row, filter, withDepartment) {
  const f = norm(filter);

  return !f || norm(`${row.name ?? ''} ${withDepartment ? row.department ?? '' : ''}`).includes(f);
}

const inDepartments = (p) => !departments.value.length || departments.value.some((d) => norm(d) === norm(p.department));

const shownSubjects = computed(() =>
  (props.options?.subjects ?? []).filter((p) => (!isAdmin.value || inDepartments(p)) && matches(p, subjectFilter.value, false)),
);

const shownReviewers = computed(() => (props.options?.reviewers ?? []).filter((u) => matches(u, reviewerFilter.value, isAdmin.value)));

// Dropping a department drops its picked subjects too, so nobody hidden is assigned by surprise.
watch(departments, () => {
  const visible = new Set((props.options?.subjects ?? []).filter(inDepartments).map((p) => p.id));
  subjectIds.value = subjectIds.value.filter((id) => visible.has(id));
});

/** The line managers of everyone in the picked subjects' departments, as the server works them out. */
const managersToReview = computed(() => {
  const all = props.options?.subjects ?? [];
  const picked = new Set(subjectIds.value);
  const depts = new Set(all.filter((p) => picked.has(p.id) && p.department).map((p) => norm(p.department)));
  const names = new Map();

  for (const p of all) {
    if (depts.has(norm(p.department)) && p.managerId && p.managerId !== props.meId) {
      names.set(p.managerId, p.managerName ?? 'their manager');
    }
  }

  return [...names.values()].sort((a, b) => a.localeCompare(b));
});

function selectAll(target, rows) {
  for (const r of rows) {
    if (!target.includes(r.id)) {
      target.push(r.id);
    }
  }
}

const summary = computed(() => {
  const s = subjectIds.value.length;

  if (!s) {
    return 'Pick at least one subject.';
  }

  const parts = [];

  if (reviewerIds.value.length) {
    parts.push(`${reviewerIds.value.length} reviewer${reviewerIds.value.length === 1 ? '' : 's'} each`);
  }

  if (includeSelf.value) {
    parts.push('a self review');
  }

  if (!isAdmin.value) {
    parts.push('you as manager');
  } else if (includeManager.value) {
    parts.push('a manager review');
  }

  if (isAdmin.value && reviewManagers.value && managersToReview.value.length) {
    parts.push(`you review ${managersToReview.value.length} manager${managersToReview.value.length === 1 ? '' : 's'}`);
  }

  return parts.length
    ? `${s} subject${s === 1 ? '' : 's'}: ${parts.join(', ')}.`
    : 'Pick reviewers, or ask for self or manager reviews.';
});

async function submit() {
  error.value = '';

  if (!subjectIds.value.length) {
    error.value = 'Pick at least one subject.';
    return;
  }

  if (isAdmin.value && !reviewerIds.value.length && !includeSelf.value && !includeManager.value && !reviewManagers.value) {
    error.value = 'Pick reviewers, or ask for self or manager reviews.';
    return;
  }

  busy.value = true;

  try {
    await props.save({
      subjectIds: [...subjectIds.value],
      reviewerIds: [...reviewerIds.value],
      includeSelf: includeSelf.value,
      includeManager: isAdmin.value ? includeManager.value : true,
      ...(isAdmin.value ? { reviewManagers: reviewManagers.value } : {}),
    });

    emit('saved');
  } catch (e) {
    error.value = e.message || 'Could not assign.';
  } finally {
    busy.value = false;
  }
}
</script>
