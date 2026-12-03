<template>
  <PlModal :open="open" :title="`Invite link for ${invite?.name ?? 'the user'}`" @close="emit('close')">
    <p>
      Email is not sent yet, so send this link to <b>{{ invite?.name }}</b>
      <span v-if="invite?.email" class="pl-mono email">({{ invite.email }})</span> yourself, for example on Slack.
      Opening it, they choose their own password and are signed in.
    </p>
    <div class="link-row">
      <input
        ref="field"
        class="pl-input pl-mono link"
        type="text"
        readonly
        :value="invite?.link ?? ''"
        aria-label="Set-password link"
        @focus="$event.target.select()"
      />
      <button type="button" class="pl-btn pl-btn-primary" @click="copy">{{ copied ? 'Copied' : 'Copy link' }}</button>
    </div>
    <p class="pl-caption">
      The link works once and only for this user. It expires in 7 days; a new invite link replaces it. Don't open it
      yourself while signed in: it would sign you in as them.
    </p>
    <template #actions>
      <button type="button" class="pl-btn" @click="emit('close')">Done</button>
    </template>
  </PlModal>
</template>

<script setup>
// The set-password link of a user just added or re-invited (inviteLink in the answer of POST /users/items and
// POST /users/items/:id/invite), shown while no email is delivered so the adder can pass it on by hand.
import { ref, watch } from 'vue';
import { PlModal, showToast } from '@/ui/index.js';

const props = defineProps({
  open: { type: Boolean, default: false },
  /** { name, email, link } */
  invite: { type: Object, default: null },
});

const emit = defineEmits(['close']);

const field = ref(null);
const copied = ref(false);

watch(
  () => props.open,
  () => {
    copied.value = false;
  },
);

async function copy() {
  const link = props.invite?.link ?? '';

  try {
    await navigator.clipboard.writeText(link);
  } catch {
    // no clipboard access (http, permissions): select the text so Ctrl+C copies it
    field.value?.focus();
    field.value?.select();
    showToast('Press Ctrl+C to copy the selected link');

    return;
  }

  copied.value = true;
  showToast('Invite link copied');
}
</script>

<style scoped>
.link-row {
  display: flex;
  gap: var(--space-2);
  margin: var(--space-3) 0 var(--space-2);
}

.link {
  flex: 1;
  min-width: 0;
  font-size: 12px;
}

.email {
  font-size: 13px;
}

@media (max-width: 640px) {
  .link-row {
    flex-direction: column;
  }
}
</style>
