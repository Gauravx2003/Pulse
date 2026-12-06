<template>
  <div class="pl-page">
    <PlPageHeader eyebrow="My profile" :title="me?.user?.name ?? 'My profile'" :caption="caption" />

    <PlCard title="E-mail aliases" subtitle="Other addresses your commits and activity come from, such as a personal Git e-mail">
      <PlAlert v-if="loadError" badge="Error" tone="danger">
        {{ loadError }}
        <template #action>
          <button type="button" class="pl-btn pl-btn-sm" @click="load">Retry</button>
        </template>
      </PlAlert>
      <PlLoading v-else-if="loading" />

      <template v-else>
        <p v-if="!hasProfile" class="pl-caption" data-test="no-profile">
          Your account has no performance profile, so there is nothing to add an alias to.
        </p>

        <template v-else>
          <p v-if="!items.length" class="pl-caption">No aliases or proposals yet.</p>
          <ul v-else class="list" aria-label="Your e-mail aliases and proposals">
            <li v-for="a in items" :key="a.id" class="item">
              <div class="line">
                <span class="pl-mono">{{ a.email }}</span>
                <Badge :text="aliasStatus(a.status).text" :tone="aliasStatus(a.status).tone" />
              </div>
              <div class="pl-caption">{{ statusLine(a) }}</div>
            </li>
          </ul>

          <form class="propose" novalidate @submit.prevent="propose">
            <h3 class="pl-h3">Propose an e-mail alias</h3>
            <p class="pl-caption">
              For example the e-mail your Git commits use. HR approves or rejects it, and you get a notification. Until it is approved it counts for nothing; once
              approved, your commits and activity under it count from the next read.
            </p>
            <div class="fields">
              <PlField v-model="email" label="E-mail address" type="email" autocomplete="off" :maxlength="254" :error="errors.email" />
              <PlField v-model="reason" label="Why (optional)" :maxlength="500" :error="errors.reason" />
              <button type="submit" class="pl-btn pl-btn-primary" :disabled="busy">{{ busy ? 'Sending…' : 'Propose alias' }}</button>
            </div>
            <PlFormError :message="formError" />
          </form>
        </template>
      </template>
    </PlCard>
  </div>
</template>

<script setup>
// My profile (change tfs-live-connector 8.3, spec admin/integrations-connectors "Alias proposals"): the signed-in
// user's name and work e-mail, their e-mail aliases and proposals (GET /users/me/aliases), and "Propose an e-mail
// alias" (POST /users/me/aliases) for their own account only. HR decides in Users → Edit user. Open to every signed-in
// user; the alias notifications link here.
import { computed, reactive, ref } from 'vue';
import { ApiError, api } from '@/api/client.js';
import { Badge } from '@/kit/index.js';
import { session } from '@/shell/session.js';
import { formatDate } from '@/ui/format.js';
import { PlAlert, PlCard, PlField, PlFormError, PlLoading, PlPageHeader, showToast } from '@/ui/index.js';
import { aliasStatus, looksLikeEmail } from './presentation.js';

const me = computed(() => session.me);
const hasProfile = computed(() => Boolean(me.value?.user?.personId));
const caption = computed(() => [me.value?.user?.email, me.value?.role].filter(Boolean).join(' · '));

const items = ref([]);
const loading = ref(false);
const loadError = ref('');
const busy = ref(false);
const formError = ref('');
const errors = reactive({});
const email = ref('');
const reason = ref('');

/** "Waiting for HR since 2 Dec", "Approved by … on 3 Dec", "Rejected by … on 3 Dec · reason". */
function statusLine(a) {
  const on = (value) => (value ? ` on ${formatDate(value)}` : '');
  const why = a.reason ? ` · “${a.reason}”` : '';

  if (a.status === 'proposed') {
    return `Waiting for HR${a.createdAt ? ` since ${formatDate(a.createdAt)}` : ''}`;
  }

  if (a.status === 'approved') {
    return `Approved by ${a.decidedByName ?? 'HR'}${on(a.decidedAt)} · counts for you`;
  }

  return `Rejected by ${a.decidedByName ?? 'HR'}${on(a.decidedAt)}${why}`;
}

async function load() {
  loading.value = true;
  loadError.value = '';

  try {
    items.value = (await api.get('/users/me/aliases')).items ?? [];
  } catch (e) {
    loadError.value = e.message || 'Your aliases could not be loaded.';
  } finally {
    loading.value = false;
  }
}

async function propose() {
  formError.value = '';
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

  busy.value = true;

  try {
    await api.post('/users/me/aliases', body, { quiet: true });
    email.value = '';
    reason.value = '';
    showToast(`Proposal sent to HR · ${address}`);
    await load();
  } catch (e) {
    if (e instanceof ApiError && (e.field === 'email' || e.field === 'reason')) {
      errors[e.field] = e.message;
    } else {
      formError.value = e.message;
    }
  } finally {
    busy.value = false;
  }
}

load();
</script>

<style scoped>
.list {
  list-style: none;
  margin: 0 0 var(--space-4);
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

.line {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--space-2);
}

.propose {
  display: grid;
  gap: var(--space-2);
}

.propose h3,
.propose p {
  margin: 0;
}

.fields {
  display: grid;
  grid-template-columns: minmax(0, 1.2fr) minmax(0, 1fr) auto;
  gap: var(--space-2);
  align-items: end;
}

@media (max-width: 720px) {
  .fields {
    grid-template-columns: minmax(0, 1fr);
  }
}
</style>
