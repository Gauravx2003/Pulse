<template>
  <section class="aliases" aria-labelledby="aliases-title" data-test="aliases-panel">
    <h3 id="aliases-title" class="pl-h3">E-mail aliases</h3>
    <p class="pl-caption">
      Other addresses {{ name }} works under, such as a personal Git e-mail. Commits and activity under an approved alias
      count for them from the next read. An address belongs to one person only.
    </p>

    <PlAlert v-if="loadError" badge="Error" tone="danger">
      {{ loadError }}
      <template #action>
        <button type="button" class="pl-btn pl-btn-sm" @click="load">Retry</button>
      </template>
    </PlAlert>
    <PlLoading v-else-if="loading" />

    <template v-else>
      <div v-if="pending.length" class="group">
        <div class="pl-eyebrow">Pending proposals ({{ pending.length }})</div>
        <ul class="list" aria-label="Pending alias proposals">
          <li v-for="a in pending" :key="a.id" class="item">
            <div class="line">
              <span class="pl-mono">{{ a.email }}</span>
              <Badge :text="aliasStatus(a.status).text" :tone="aliasStatus(a.status).tone" />
            </div>
            <div class="pl-caption">
              Proposed by {{ a.proposedByName ?? '—' }}<template v-if="a.createdAt"> on {{ formatDate(a.createdAt) }}</template>
              <template v-if="a.reason"> · “{{ a.reason }}”</template>
            </div>
            <div v-if="rejecting === a.id" class="inline-form">
              <PlField v-model="rejectReason" :label="`Reason for rejecting ${a.email} (optional)`" :maxlength="500" />
              <span class="actions">
                <button type="button" class="pl-btn pl-btn-sm pl-btn-danger" :disabled="busy" @click="decide(a, 'reject')">Reject proposal</button>
                <button type="button" class="pl-btn pl-btn-sm" :disabled="busy" @click="rejecting = ''">Cancel</button>
              </span>
            </div>
            <span v-else class="actions">
              <button type="button" class="pl-btn pl-btn-sm pl-btn-primary" :disabled="busy" :aria-label="`Approve ${a.email}`" @click="decide(a, 'approve')">
                Approve
              </button>
              <button type="button" class="pl-btn pl-btn-sm" :disabled="busy" :aria-label="`Reject ${a.email}`" @click="startReject(a)">Reject</button>
            </span>
          </li>
        </ul>
      </div>

      <div class="group">
        <div class="pl-eyebrow">Aliases</div>
        <p v-if="!approved.length" class="pl-caption">No aliases yet.</p>
        <ul v-else class="list" aria-label="Approved aliases">
          <li v-for="a in approved" :key="a.id" class="item">
            <div class="line">
              <span class="pl-mono">{{ a.email }}</span>
              <Badge :text="aliasStatus(a.status).text" :tone="aliasStatus(a.status).tone" />
            </div>
            <div class="pl-caption">
              {{ a.proposedBy && a.proposedBy !== a.decidedBy ? `Proposed by ${a.proposedByName ?? '—'}, approved` : 'Added' }}
              by {{ a.decidedByName ?? '—' }}<template v-if="a.decidedAt"> on {{ formatDate(a.decidedAt) }}</template>
              <template v-if="a.reason"> · “{{ a.reason }}”</template>
            </div>
            <div v-if="removing === a.id" class="inline-form">
              <span class="pl-caption">Accounts this alias linked are unlinked. Links set by hand in Integrations stay.</span>
              <span class="actions">
                <button type="button" class="pl-btn pl-btn-sm pl-btn-danger" :disabled="busy" @click="remove(a)">Remove alias</button>
                <button type="button" class="pl-btn pl-btn-sm" :disabled="busy" @click="removing = ''">Cancel</button>
              </span>
            </div>
            <span v-else class="actions">
              <button type="button" class="pl-btn pl-btn-sm" :disabled="busy" :aria-label="`Remove ${a.email}`" @click="removing = a.id">Remove</button>
            </span>
          </li>
        </ul>
      </div>

      <div v-if="rejected.length" class="group">
        <div class="pl-eyebrow">Rejected</div>
        <ul class="list" aria-label="Rejected alias proposals">
          <li v-for="a in rejected" :key="a.id" class="item">
            <div class="line">
              <span class="pl-mono">{{ a.email }}</span>
              <Badge :text="aliasStatus(a.status).text" :tone="aliasStatus(a.status).tone" />
            </div>
            <div class="pl-caption">
              By {{ a.decidedByName ?? '—' }}<template v-if="a.decidedAt"> on {{ formatDate(a.decidedAt) }}</template>
              <template v-if="a.reason"> · “{{ a.reason }}”</template>
            </div>
          </li>
        </ul>
      </div>

      <form class="add" novalidate @submit.prevent="add">
        <PlField v-model="email" label="Add an alias" type="email" autocomplete="off" :maxlength="254" :error="errors.email" />
        <PlField v-model="reason" label="Reason (optional)" :maxlength="500" :error="errors.reason" />
        <span class="add-actions"><button type="submit" class="pl-btn pl-btn-sm" :disabled="busy">Add alias</button></span>
      </form>
      <PlFormError :message="formError" />
    </template>
  </section>
</template>

<script setup>
// E-mail aliases of one person for HR (change tfs-live-connector 8.3, spec admin/integrations-connectors "E-mail
// aliases" and "Alias proposals"), in the Edit user modal for users.all holders. Lists the aliases and proposals of
// GET /users/people/:id/aliases, adds and removes aliases, and approves or rejects pending proposals. Each action
// saves at once, apart from the user form's Save. The server decides who may act: a proposer cannot decide their own
// proposal (403), and an address already used by someone else is refused (409).
import { computed, reactive, ref, watch } from 'vue';
import { ApiError, api } from '@/api/client.js';
import { Badge } from '@/kit/index.js';
import { formatDate } from '@/ui/format.js';
import { PlAlert, PlField, PlFormError, PlLoading, showToast } from '@/ui/index.js';
import { aliasStatus, looksLikeEmail } from './presentation.js';

const props = defineProps({
  personId: { type: String, required: true },
  /** the person's name, for the captions */
  name: { type: String, default: 'this person' },
});

const items = ref([]);
const loading = ref(false);
const loadError = ref('');
const busy = ref(false);
const formError = ref('');
const errors = reactive({});
const email = ref('');
const reason = ref('');
/** the alias id whose Remove or Reject is waiting for confirmation */
const removing = ref('');
const rejecting = ref('');
const rejectReason = ref('');

const pending = computed(() => items.value.filter((a) => a.status === 'proposed'));
const approved = computed(() => items.value.filter((a) => a.status === 'approved'));
const rejected = computed(() => items.value.filter((a) => a.status === 'rejected'));

const base = computed(() => `/users/people/${encodeURIComponent(props.personId)}/aliases`);

async function load() {
  loading.value = true;
  loadError.value = '';

  try {
    items.value = (await api.get(base.value)).items ?? [];
  } catch (e) {
    loadError.value = e.message || 'The aliases could not be loaded.';
  } finally {
    loading.value = false;
  }
}

watch(
  () => props.personId,
  () => {
    removing.value = '';
    rejecting.value = '';
    email.value = '';
    reason.value = '';
    formError.value = '';
    load();
  },
  { immediate: true },
);

/** Runs one action: the error of a failed one shows under the panel, and the list is read again either way. */
async function act(run) {
  formError.value = '';
  busy.value = true;

  try {
    await run();

    return true;
  } catch (e) {
    if (e instanceof ApiError && e.field && e.field in { email: 1, reason: 1 }) {
      errors[e.field] = e.message;
    } else {
      formError.value = e.message;
    }

    return false;
  } finally {
    busy.value = false;
    await load();
  }
}

async function add() {
  delete errors.email;
  delete errors.reason;

  if (!looksLikeEmail(email.value)) {
    errors.email = 'Enter one e-mail address.';

    return;
  }

  const address = email.value.trim();
  const body = { email: address };

  if (reason.value.trim()) {
    body.reason = reason.value.trim();
  }

  const ok = await act(() => api.post(base.value, body, { quiet: true }));

  if (ok) {
    email.value = '';
    reason.value = '';
    showToast(`Alias added · ${address}`);
  }
}

async function remove(a) {
  const ok = await act(() => api.delete(`${base.value}/${encodeURIComponent(a.id)}`, { quiet: true }));

  if (ok) {
    removing.value = '';
    showToast(`Alias removed · ${a.email}`);
  }
}

function startReject(a) {
  rejecting.value = a.id;
  rejectReason.value = '';
}

async function decide(a, decision) {
  const body = { decision };

  if (decision === 'reject' && rejectReason.value.trim()) {
    body.reason = rejectReason.value.trim();
  }

  const ok = await act(() => api.put(`/users/aliases/${encodeURIComponent(a.id)}/decision`, body, { quiet: true }));

  if (ok) {
    rejecting.value = '';
    showToast(`${decision === 'approve' ? 'Alias approved' : 'Proposal rejected'} · ${a.email}`);
  }
}
</script>

<style scoped>
.aliases {
  display: grid;
  gap: var(--space-3);
  margin-top: var(--space-4);
  padding-top: var(--space-4);
  border-top: 1px solid var(--border);
}

.aliases h3,
.aliases p {
  margin: 0;
}

.group {
  display: grid;
  gap: var(--space-2);
}

.list {
  list-style: none;
  margin: 0;
  padding: 0;
  display: grid;
  gap: var(--space-2);
}

.item {
  display: grid;
  gap: var(--space-1);
  padding: var(--space-2) 0;
  border-top: 1px solid var(--border);
  overflow-wrap: anywhere;
}

.line,
.actions {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--space-2);
}

.inline-form {
  display: grid;
  gap: var(--space-2);
}

.add {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: var(--space-2);
  align-items: start;
}

.add-actions {
  grid-column: 1 / -1;
}

@media (max-width: 640px) {
  .add {
    grid-template-columns: minmax(0, 1fr);
  }
}
</style>
