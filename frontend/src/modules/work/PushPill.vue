<script setup>
// The End date pushed pill of an issue in a workload breakdown (the Team utilization day breakdown, Daily load), with
// Mark legit and Keep flagged for a manager of the person (the server's canReview: team.view for a report, all.view for
// anyone, never one's own). A decision answers every push of the issue at once and updates the Discipline violation
// right away; the parent puts the new summary on the issue's other days.
import { computed, ref } from 'vue';
import { Badge } from '@/kit/index.js';
import { can } from '@/shell/session.js';
import { showToast } from '@/ui/index.js';
import { pushText, pushTitle, pushTone, reviewPush } from './push.js';

const props = defineProps({
  push: { type: Object, required: true },
  issueKey: { type: String, default: '' },
});

const emit = defineEmits(['reviewed']);

const busy = ref('');

const reviewer = computed(() => !!props.push.canReview && can('team.view', 'all.view'));

async function decide(decision) {
  busy.value = decision;

  try {
    const push = await reviewPush(props.push, decision);

    emit('reviewed', push);
    showToast(`${decision === 'legit' ? 'Marked legit' : 'Flagged'} · End date pushed · ${props.issueKey}`);
  } catch (e) {
    if (e.push) {
      emit('reviewed', e.push);
    }

    showToast(
      e.status === 409
        ? `Someone else reviewed ${props.issueKey} since this page loaded. Reload to see their decision.`
        : e.message || 'The review could not be saved.',
    );
  } finally {
    busy.value = '';
  }
}
</script>

<template>
  <span class="push" @click.stop @keydown.enter.stop>
    <Badge :text="pushText(push)" :tone="pushTone(push)" :title="pushTitle(push)" />
    <template v-if="reviewer">
      <button
        type="button"
        class="pl-btn pl-btn-sm"
        :disabled="!!busy || push.state === 'legit'"
        :aria-label="`Mark the End date pushes of ${issueKey} legit`"
        @click="decide('legit')"
      >
        ✓ Legit
      </button>
      <button
        type="button"
        class="pl-btn pl-btn-sm"
        :disabled="!!busy || push.state === 'flagged'"
        :aria-label="`Flag the End date pushes of ${issueKey}`"
        @click="decide('flagged')"
      >
        ⚑ Flag
      </button>
    </template>
  </span>
</template>

<style scoped>
.push {
  display: inline-flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--space-2);
}
</style>
