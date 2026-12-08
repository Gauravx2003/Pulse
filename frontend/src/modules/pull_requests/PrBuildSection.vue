<script setup>
// The build section of the PR detail (change tfs-build-attribution-and-pr-cleanup, task 6.2, specs work/pull-requests
// "PR detail" and work/build-health): the deciding build's category with the evidence it came from, the attribution
// badge, the failed stages, jobs and tasks with their errors, the failing tests ("more not shown" when truncated), the
// N/A reason, the dispute and decision so far, and the Dispute, Keep and Remove controls as the server allows them
// (GET /pull_requests/prs/:id/build carries canDispute and canDecide). A build deleted before capture shows its preview
// alone. Every value is the server's.
import { computed, ref, watch } from 'vue';
import { api } from '@/api/client.js';
import { Badge } from '@/kit/index.js';
import { formatDate } from '@/ui/format.js';
import { PlLoading, showToast } from '@/ui/index.js';
import FormModal from '../training/FormModal.vue';
import { val } from '../work/presentation.js';
import { ATTRIBUTIONS, MIN_BUILD_REASON, naReason, recordTypeLabel, REMOVED_AS } from './presentation.js';

const props = defineProps({
  prId: { type: String, required: true },
  /** The PR's build check from the detail (`k: build`), with its attribution and reason. */
  check: { type: Object, default: null },
  /** The PR's build state; the evidence is read only for a failed build. */
  buildState: { type: String, default: null },
});

const emit = defineEmits(['changed']);

const evidence = ref(null);
const loading = ref(false);
const failed = ref('');
const form = ref(null);

const failedBuild = computed(() => props.buildState === 'failed');
const attribution = computed(() => val(evidence.value?.check?.attribution) ?? val(props.check?.attribution) ?? null);
const badge = computed(() => (attribution.value ? ATTRIBUTIONS[attribution.value] ?? null : null));
const build = computed(() => val(evidence.value?.build) ?? null);
const decision = computed(() => val(evidence.value?.decision) ?? null);
const isNa = computed(() => props.check?.state === 'na' || Boolean(evidence.value?.check?.na));

const naText = computed(() => {
  const why = val(evidence.value?.check?.why);

  return naReason(why ? { k: 'build', why } : props.check ?? { k: 'build' });
});

const previewErrors = computed(() =>
  (val(build.value?.preview)?.errors ?? []).map((e) => (typeof e === 'string' ? e : e?.message)).filter(Boolean),
);

const steps = computed(() => (build.value?.failedSteps ?? []).map((s) => ({ ...s, typeLabel: recordTypeLabel(s.recordType), errors: s.errors ?? [] })));
const tests = computed(() => build.value?.failedTests ?? []);

watch(
  () => [props.prId, props.buildState],
  () => load(),
  { immediate: true },
);

async function load() {
  evidence.value = null;
  failed.value = '';

  if (!props.prId || !failedBuild.value) {
    return;
  }

  loading.value = true;

  try {
    evidence.value = await api.get(`/pull_requests/prs/${props.prId}/build`, { quiet: true });
  } catch (e) {
    failed.value = e.status === 403 ? 'The build evidence of this pull request is not visible to you.' : e.message || 'The build evidence could not be loaded.';
  } finally {
    loading.value = false;
  }
}

const REASON_HINT = `At least ${MIN_BUILD_REASON} characters.`;

function reasonField(label) {
  return { key: 'reason', label, type: 'textarea', required: true, maxlength: 1000, hint: REASON_HINT };
}

/** Rejects a short reason before the call, under the reason field, as the server would. */
function checked(values) {
  if (String(values.reason ?? '').trim().length < MIN_BUILD_REASON) {
    const e = new Error(`Give a reason of at least ${MIN_BUILD_REASON} characters.`);

    e.field = 'reason';
    throw e;
  }

  return values;
}

function disputeForm() {
  form.value = {
    title: 'Dispute this build failure',
    intro: 'The failure keeps counting until the author’s manager keeps or removes it.',
    fields: [reasonField('Why this is not an own PR break')],
    submitLabel: 'Dispute',
    save: (b) => api.post(`/pull_requests/prs/${props.prId}/build-disputes`, { reason: checked(b).reason.trim() }, { quiet: true }),
    done: 'Dispute raised · the author’s manager decides',
  };
}

function keepForm() {
  form.value = {
    title: 'Keep this build failure',
    intro: 'A kept failure counts as an own PR break, whatever its category.',
    fields: [reasonField('Why it counts')],
    submitLabel: 'Keep',
    save: (b) => api.post(`/pull_requests/prs/${props.prId}/build-decision`, { decision: 'keep', reason: checked(b).reason.trim() }, { quiet: true }),
    done: 'Build failure kept · it counts',
  };
}

function removeForm() {
  form.value = {
    title: 'Remove this build failure',
    intro: 'A removed failure does not count against the PR.',
    fields: [{ key: 'removed_as', label: 'Remove as', type: 'select', required: true, options: REMOVED_AS }, reasonField('Why it does not count')],
    initial: { removed_as: 'flaky' },
    submitLabel: 'Remove',
    save: (b) =>
      api.post(`/pull_requests/prs/${props.prId}/build-decision`, { decision: 'remove', removed_as: b.removed_as, reason: checked(b).reason.trim() }, { quiet: true }),
    done: 'Build failure removed · not counted',
  };
}

async function saved() {
  showToast(form.value?.done ?? 'Saved');
  form.value = null;
  await load();
  emit('changed');
}
</script>

<template>
  <section id="pr-build" aria-labelledby="pr-build-title" class="build" data-test="pr-build">
    <h3 id="pr-build-title" class="pl-h3">Build</h3>

    <div class="line">
      <Badge v-if="badge" :text="badge.label" :tone="badge.tone" data-test="build-attribution" />
      <span v-if="badge" class="pl-caption">{{ badge.counts ? 'counts against the PR' : 'not counted' }}</span>
      <template v-if="build?.categoryLabel">
        <span class="pl-caption">·</span>
        <span>Category <b data-test="build-category">{{ build.categoryLabel }}</b></span>
      </template>
    </div>

    <p v-if="isNa" class="pl-caption" data-test="build-na">N/A — {{ naText }}</p>

    <PlLoading v-if="loading" />
    <p v-else-if="failed" class="pl-caption">{{ failed }}</p>

    <template v-else-if="build">
      <!-- the dispute first: it is what a deciding manager opens the PR for -->
      <div v-if="decision" class="decision" :class="{ open: decision.state === 'open' }" data-test="build-decision">
        <div class="line">
          <span class="pl-eyebrow">{{ decision.state === 'open' ? 'Dispute · awaiting a decision' : 'Dispute' }}</span>
          <Badge v-if="decision.state === 'open'" text="Still counted until decided" tone="warn" />
        </div>
        <template v-if="val(decision.reason)">
          <blockquote class="reason" data-test="dispute-reason">{{ decision.reason }}</blockquote>
          <div class="pl-caption">
            Raised<template v-if="val(decision.raisedByName)"> by {{ decision.raisedByName }}</template><template v-if="val(decision.raisedAt)"> on {{ formatDate(decision.raisedAt) }}</template>
          </div>
        </template>
        <div v-else class="pl-caption">Decided without a dispute.</div>
        <div v-if="decision.state === 'kept' || decision.state === 'removed'" class="pl-caption" data-test="dispute-decision">
          {{ decision.state === 'kept' ? 'Kept' : `Removed as ${REMOVED_AS.find((r) => r.value === decision.removedAs)?.label ?? decision.removedAs}` }}<template v-if="val(decision.decidedByName)"> by {{ decision.decidedByName }}</template><template v-if="val(decision.decidedAt)"> on {{ formatDate(decision.decidedAt) }}</template><template v-if="val(decision.decisionReason)">: “{{ decision.decisionReason }}”</template>
        </div>
        <div v-if="decision.state === 'open' && evidence.canDecide" class="line">
          <button type="button" class="pl-btn pl-btn-sm" @click="keepForm">Keep</button>
          <button type="button" class="pl-btn pl-btn-sm" @click="removeForm">Remove</button>
        </div>
      </div>

      <div class="pl-caption">
        <template v-if="val(build.definitionName)">Pipeline <span class="pl-mono pipeline" data-test="build-pipeline">{{ val(build.definitionName) }}</span> · </template>build {{ build.externalId }}
        <template v-if="val(build.finishedAt) || val(build.startedAt)"> · {{ formatDate(val(build.finishedAt) ?? val(build.startedAt)) }}</template>
        <template v-if="build.policyBlocking === false"> · optional policy</template>
        <template v-if="build.stale"> · evaluation stale</template>
      </div>

      <div v-if="val(build.evidence)" class="evidence" data-test="build-evidence">
        <span class="pl-eyebrow">Why {{ build.categoryLabel }}</span>
        <div class="pl-mono msg">{{ build.evidence.message }}</div>
        <div v-if="val(build.evidence.from)" class="pl-caption">from {{ build.evidence.from === 'preview' ? 'the policy preview' : build.evidence.from }}</div>
      </div>

      <template v-if="build.previewOnly">
        <p class="pl-caption" data-test="build-preview-only">The tool deleted this build before Pulse read it, so only the policy preview was kept.</p>
        <ul v-if="previewErrors.length" class="list">
          <li v-for="(m, i) in previewErrors" :key="i" class="pl-mono msg">{{ m }}</li>
        </ul>
      </template>

      <div v-if="steps.length" data-test="build-steps">
        <div class="pl-eyebrow">Failed stages, jobs and tasks</div>
        <ul class="list">
          <li v-for="s in steps" :key="s.id ?? s.name" class="step">
            <div class="line"><Badge :text="s.typeLabel" /><span>{{ s.name }}</span></div>
            <div v-for="(m, i) in s.errors" :key="i" class="pl-mono msg">{{ m }}</div>
          </li>
        </ul>
      </div>

      <div v-if="tests.length" data-test="build-tests">
        <div class="pl-eyebrow">Failing tests · {{ tests.length }}{{ build.testsTruncated ? '+' : '' }}</div>
        <ul class="list">
          <li v-for="(t, i) in tests" :key="i" class="step">
            <div class="pl-mono">{{ t.name }}</div>
            <div v-if="val(t.message)" class="pl-mono msg">{{ t.message }}</div>
            <div v-if="val(t.run)" class="pl-caption">{{ t.run }}</div>
          </li>
        </ul>
        <p v-if="build.testsTruncated" class="pl-caption" data-test="build-tests-truncated">More failed tests than shown: only the first {{ tests.length }} are kept.</p>
      </div>

      <div v-if="evidence.canDispute || evidence.canDecide || val(build.url)" class="line actions">
        <button v-if="evidence.canDispute" type="button" class="pl-btn pl-btn-sm" @click="disputeForm">Dispute</button>
        <template v-if="evidence.canDecide && decision?.state !== 'open'">
          <button type="button" class="pl-btn pl-btn-sm" @click="keepForm">Keep</button>
          <button type="button" class="pl-btn pl-btn-sm" @click="removeForm">Remove</button>
        </template>
        <a v-if="val(build.url)" class="pl-btn pl-btn-sm" :href="build.url" target="_blank" rel="noopener noreferrer">Open build in {{ evidence.pr?.tool ?? 'the tool' }}</a>
      </div>
    </template>

    <p v-else-if="failedBuild && evidence" class="pl-caption">No failed build was captured for this pull request.</p>

    <FormModal
      v-if="form"
      :open="!!form"
      :title="form.title"
      :intro="form.intro"
      :fields="form.fields"
      :initial="form.initial ?? {}"
      :submit-label="form.submitLabel"
      :save="form.save"
      @close="form = null"
      @saved="saved"
    />
  </section>
</template>

<style scoped>
.pipeline {
  color: var(--ink);
}

.build {
  display: grid;
  gap: var(--space-2);
}

.line {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--space-2);
}

.list {
  list-style: none;
  margin: var(--space-1) 0 0;
  padding: 0;
  display: grid;
  gap: var(--space-2);
}

.step {
  display: grid;
  gap: var(--space-1);
  overflow-wrap: anywhere;
}

.msg {
  font-size: 0.8125rem;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  color: var(--ink-muted);
}

.evidence,
.decision {
  display: grid;
  gap: var(--space-2);
  padding: var(--space-3);
  border: 1px solid var(--border);
  border-left: 3px solid var(--border-strong);
  border-radius: var(--radius-md);
  background: var(--surface-sunken);
}

.decision.open {
  border-left-color: var(--warn);
  background: var(--warn-soft);
}

.reason {
  margin: 0;
  color: var(--ink);
  white-space: pre-wrap;
  overflow-wrap: anywhere;
}

.actions {
  margin-top: var(--space-1);
}
</style>
