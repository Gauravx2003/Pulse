<script setup>
// Request Done (change roadmap-milestone-completion, design decision 2): the person asks their manager
// to mark a confirmed milestone Done, with an optional note. POST /roadmap/milestones/:id/request-done;
// the manager is notified and the milestone shows "Done requested" until they decide.
import { ref, watch } from 'vue';
import { api } from '@/api/client.js';
import { PlField, PlFormError, PlModal, showToast } from '@/ui/index.js';
import { MAX_REQUEST_NOTE, requestNoteError } from './presentation.js';

const props = defineProps({
  open: { type: Boolean, default: false },
  milestone: { type: Object, default: null },
});

const emit = defineEmits(['close', 'saved', 'conflict']);

const note = ref('');
const error = ref('');
const formError = ref('');
const saving = ref(false);

watch(
  () => props.open,
  (open) => {
    if (open) {
      note.value = '';
      error.value = '';
      formError.value = '';
    }
  },
);

async function send() {
  error.value = requestNoteError(note.value);

  if (error.value) {
    return;
  }

  saving.value = true;
  formError.value = '';

  try {
    const text = note.value.trim();

    await api.post(`/roadmap/milestones/${props.milestone.id}/request-done`, { version: props.milestone.version, ...(text ? { note: text } : {}) }, { quiet: true });

    showToast('Done requested — your manager will review it');

    emit('saved');
  } catch (e) {
    if (e.status === 409) {
      emit('conflict');
    } else if (e.field === 'note') {
      error.value = e.message;
    } else {
      formError.value = e.message || 'Done could not be requested.';
    }
  } finally {
    saving.value = false;
  }
}
</script>

<template>
  <PlModal :open="open" title="Request done" @close="emit('close')">
    <form class="form" @submit.prevent="send">
      <PlFormError v-if="formError" :message="formError" />
      <p class="pl-caption">{{ milestone?.title }}</p>
      <PlField
        v-model="note"
        type="textarea"
        label="Note for your manager"
        :maxlength="MAX_REQUEST_NOTE"
        placeholder="What was delivered, and where to see it"
        :hint="`Optional · ${note.length}/${MAX_REQUEST_NOTE}`"
        :error="error"
      />
    </form>
    <template #actions>
      <button type="button" class="pl-btn" @click="emit('close')">Cancel</button>
      <button type="button" class="pl-btn pl-btn-primary" :disabled="saving" @click="send">Request done</button>
    </template>
  </PlModal>
</template>

<style scoped>
.form {
  display: grid;
  gap: var(--space-3);
}
</style>
