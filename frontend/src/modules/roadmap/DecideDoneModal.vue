<script setup>
// Decide a Done request (change roadmap-milestone-completion, design decision 2): the manager confirms
// Done (POST /roadmap/milestones/:id/complete) or sends it back with a reason of at least 10 characters
// (POST …/send-back), counted live. The person's request note shows above. A 409 goes to the parent.
import { computed, ref, watch } from 'vue';
import { api } from '@/api/client.js';
import { formatDateWithYear } from '@/ui/format.js';
import { PlField, PlFormError, PlModal, showToast } from '@/ui/index.js';
import { MIN_REASON, reasonError } from './presentation.js';

const props = defineProps({
  open: { type: Boolean, default: false },
  milestone: { type: Object, default: null },
});

const emit = defineEmits(['close', 'saved', 'conflict']);

const reason = ref('');
const error = ref('');
const formError = ref('');
const busy = ref('');

const request = computed(() => props.milestone?.doneRequest ?? null);
const count = computed(() => reason.value.trim().length);

watch(
  () => props.open,
  (open) => {
    if (open) {
      reason.value = '';
      error.value = '';
      formError.value = '';
    }
  },
);

async function post(action, body, toast) {
  busy.value = action;
  formError.value = '';

  try {
    await api.post(`/roadmap/milestones/${props.milestone.id}/${action}`, { version: props.milestone.version, ...body }, { quiet: true });

    showToast(toast);

    emit('saved');
  } catch (e) {
    if (e.status === 409) {
      emit('conflict');
    } else if (e.field === 'reason') {
      error.value = e.message;
    } else {
      formError.value = e.message || 'The request could not be decided.';
    }
  } finally {
    busy.value = '';
  }
}

function confirmDone() {
  post('complete', {}, 'Milestone marked done');
}

function sendBack() {
  error.value = reasonError(reason.value);

  if (!error.value) {
    post('send-back', { reason: reason.value.trim() }, 'Sent back with your reason');
  }
}
</script>

<template>
  <PlModal :open="open" title="Review done request" @close="emit('close')">
    <form class="form" @submit.prevent="sendBack">
      <PlFormError v-if="formError" :message="formError" />
      <div>
        <div class="pl-h3">{{ milestone?.title }}</div>
        <div v-if="request" class="pl-caption">
          Requested {{ formatDateWithYear(request.at) }}<template v-if="request.byName"> by {{ request.byName }}</template>
        </div>
      </div>
      <p v-if="request?.note" class="pl-note">{{ request.note }}</p>
      <PlField
        v-model="reason"
        type="textarea"
        label="Reason to send back"
        :maxlength="500"
        placeholder="What is still missing"
        :hint="count < MIN_REASON ? `Needed only to send back · ${count}/${MIN_REASON} characters minimum` : `${count} characters`"
        :error="error"
      />
    </form>
    <template #actions>
      <button type="button" class="pl-btn" @click="emit('close')">Cancel</button>
      <button type="button" class="pl-btn" :disabled="!!busy" @click="sendBack">Send back</button>
      <button type="button" class="pl-btn pl-btn-primary" :disabled="!!busy" @click="confirmDone">Confirm done</button>
    </template>
  </PlModal>
</template>

<style scoped>
.form {
  display: grid;
  gap: var(--space-3);
}
</style>
