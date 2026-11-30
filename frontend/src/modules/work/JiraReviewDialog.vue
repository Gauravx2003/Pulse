<template>
  <PlModal :open="!!item" :title="title" @close="emit('cancel')">
    <p class="pl-caption">{{ subject }}</p>

    <PlField
      v-if="decision === 'legit'"
      v-model="note"
      type="textarea"
      label="Note (optional)"
      :maxlength="NOTE_MAX"
      :hint="`Why this is legit · at most ${NOTE_MAX} characters`"
    />

    <label v-else class="nudge">
      <input v-model="nudge" type="checkbox" :disabled="!item?.issueKey" />
      Nudge {{ item?.personName || 'the assignee' }} for the reason
      <span v-if="!item?.issueKey" class="pl-caption">(a run of WIP days has no single issue to nudge about)</span>
    </label>

    <PlFormError v-if="error" :message="error" />

    <template #actions>
      <button type="button" class="pl-btn" @click="emit('cancel')">Cancel</button>
      <button type="button" class="pl-btn pl-btn-primary" :disabled="busy" @click="submit">{{ confirmLabel }}</button>
    </template>
  </PlModal>
</template>

<script setup>
// The review of one Jira violation or push (change jira-hygiene-and-slippage, design.md decisions 6 and 8): Mark
// legit with an optional note, or Keep flagged with an optional nudge. Used by the Jira violations card, the issue
// drawer and the Action center. POST /work/jira-violations/:id/review; a refused nudge leaves the review saved and
// is shown in the toast; a stale version (409) asks to reload.
import { computed, ref, watch } from 'vue';
import { api } from '@/api/client.js';
import { PlField, PlFormError, PlModal, showToast } from '@/ui/index.js';

const NOTE_MAX = 500;

const props = defineProps({
  // { id, version, label, issueKey?, personName? }; null closes the dialog
  item: { type: Object, default: null },
  decision: { type: String, default: 'legit', validator: (d) => d === 'legit' || d === 'flagged' },
});

const emit = defineEmits(['done', 'cancel']);

const note = ref('');
const nudge = ref(false);
const busy = ref(false);
const error = ref('');

watch(
  () => [props.item, props.decision],
  () => {
    note.value = '';
    nudge.value = false;
    error.value = '';
  },
);

const title = computed(() => (props.decision === 'legit' ? 'Mark legit' : 'Keep flagged'));
const confirmLabel = computed(() => (props.decision === 'legit' ? 'Mark legit' : nudge.value ? 'Keep flagged and nudge' : 'Keep flagged'));
const subject = computed(() => [props.item?.label, props.item?.issueKey].filter(Boolean).join(' · '));

async function submit() {
  busy.value = true;
  error.value = '';

  const body = { decision: props.decision, version: props.item.version };

  if (props.decision === 'legit' && note.value.trim()) {
    body.note = note.value.trim();
  }

  if (props.decision === 'flagged' && nudge.value) {
    body.nudge = true;
  }

  try {
    const result = await api.post(`/work/jira-violations/${encodeURIComponent(props.item.id)}/review`, body, { quiet: true });

    showToast(toast(result));

    emit('done', result);
  } catch (e) {
    error.value = e.status === 409 ? 'Someone else reviewed this item since you opened it. Reload to see their decision.' : e.message || 'The review could not be saved.';
  } finally {
    busy.value = false;
  }
}

function toast(result) {
  const what = props.decision === 'legit' ? 'Marked legit' : 'Kept flagged';
  const n = result?.nudge;

  if (!n) {
    return `${what} · ${subject.value}`;
  }

  return n.sent ? `${what} · nudge sent about ${props.item.issueKey}` : `${what} · the nudge was not sent: ${n.message}`;
}
</script>

<style scoped>
.nudge {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--space-2);
}
</style>
