<template>
  <PlCard
    v-if="visible"
    title="Pending Risk Appetite candidates"
    subtitle="Detected from Jira and TFS · they count in Risk Appetite only once the manager confirms them"
    :loading="loading"
  >
    <PlAlert v-if="error" badge="Error" tone="danger">{{ error }}</PlAlert>
    <PlEmpty v-else-if="!pending.length" text="Nothing waiting for the manager this quarter." />
    <div v-for="item in pending" :key="item.id" class="cv-evidence" :data-candidate="item.ref">
      <div class="cv-row">
        <span>
          <Badge :text="signal(item).label" tone="accent" />
          <b> {{ item.ref }}</b> · {{ item.title }}
        </span>
        <span class="pl-caption">{{ formatDate(item.occurredOn) }}</span>
      </div>
      <p class="pl-caption">{{ item.detectionNote }} · counts in “{{ signal(item).parameter }}”</p>
      <div v-if="canConfirm" class="cv-row cv-actions">
        <a
          v-if="item.url"
          class="pl-btn pl-btn-sm"
          :href="item.url"
          target="_blank"
          rel="noopener noreferrer"
          data-test="candidate-link"
        >{{ linkLabel(item) }}<span class="pl-sr-only"> {{ item.ref }}, opens in a new tab</span></a>
        <button
          type="button"
          class="pl-btn pl-btn-sm"
          :disabled="busy === item.id"
          :aria-label="`Reject ${item.ref}`"
          @click="decide(item, 'reject')"
        >✕ Reject</button>
        <button
          type="button"
          class="pl-btn pl-btn-sm pl-btn-primary"
          :disabled="busy === item.id"
          :aria-label="`Confirm ${item.ref}`"
          @click="decide(item, 'confirm')"
        >✓ Confirm</button>
      </div>
      <div v-else class="cv-row cv-actions">
        <a
          v-if="item.url"
          class="pl-btn pl-btn-sm"
          :href="item.url"
          target="_blank"
          rel="noopener noreferrer"
          data-test="candidate-link"
        >{{ linkLabel(item) }}<span class="pl-sr-only"> {{ item.ref }}, opens in a new tab</span></a>
        <Badge text="Awaiting manager" tone="accent" />
      </div>
    </div>
  </PlCard>
</template>

<script setup>
// The Risk Appetite candidates waiting for the manager (change risk-appetite-rm-confirmation, spec culture/culture-values
// "Pending Risk Appetite candidates in the value detail"): read from the person's effort items of the culture quarter
// (GET /effort/people/:id?period=), decided with the effort confirm and reject endpoints. Confirm and Reject show only
// when the effort endpoint says the viewer may decide (effort.confirm, never on their own items); a viewer who cannot
// see the person's effort sees no card.
import { computed, ref, watch } from 'vue';
import { api } from '@/api/client.js';
import { Badge } from '@/kit/index.js';
import { refreshNotifications } from '@/shell/notifications.js';
import { formatDate } from '@/ui/format.js';
import { PlAlert, PlCard, PlEmpty, showToast } from '@/ui/index.js';
import { linkLabel, RISK_SIGNALS } from '../effort/presentation.js';

const props = defineProps({
  personId: { type: String, default: '' },
  period: { type: String, default: '' },
});

const emit = defineEmits(['decided']);

const items = ref([]);
const canConfirm = ref(false);
const visible = ref(false);
const loading = ref(false);
const error = ref('');
const busy = ref('');

const pending = computed(() => items.value.filter((i) => i.kind === 'risk' && i.state === 'pending'));

function signal(item) {
  return RISK_SIGNALS[item.signal] ?? { label: item.signal ?? 'Candidate', parameter: 'Risk Appetite' };
}

async function load() {
  if (!props.personId || !props.period) {
    visible.value = false;

    return;
  }

  loading.value = true;
  error.value = '';

  try {
    const body = await api.get(`/effort/people/${props.personId}`, { query: { period: props.period }, quiet: true });

    items.value = body.effort?.items ?? [];
    canConfirm.value = !!body.canConfirm;
    visible.value = true;
  } catch (e) {
    // no access to the person's effort: the card stays hidden; anything else is shown
    visible.value = e.status !== 403 && e.status !== 404;
    error.value = visible.value ? e.message || 'Could not load the candidates.' : '';
  } finally {
    loading.value = false;
  }
}

async function decide(item, decision) {
  busy.value = item.id;

  try {
    await api.post(`/effort/items/${item.id}/${decision}`, { version: item.version }, { quiet: true });

    showToast(decision === 'confirm' ? `Confirmed ${item.ref}: counts in Risk Appetite` : `${item.ref} not counted`);

    refreshNotifications();

    await load();

    emit('decided');
  } catch (e) {
    showToast(e.message || 'The decision could not be saved.');

    if (e.status === 409) {
      await load();
    }
  } finally {
    busy.value = '';
  }
}

watch(() => [props.personId, props.period], load, { immediate: true });
</script>
