<script setup>
// PR detail (reference 7.3 "PR detail modal"): source, number, repo, status, title; author, dates, size,
// first review, work item; "PR standard · n%" with Pass / Fail / Pending and the reason of each failure;
// each reviewer with their vote and every comment with its class, status and a "Try: …" rewrite; the
// rubber-stamp flag; the link to TFS or GitHub. A draft is listed and never scored; an approximate size is the
// file count, with the reason; a check that does not apply (a build with no build policy) shows N/A and why.
// Change tfs-build-attribution-and-pr-cleanup (task 6.2): the release pill and target branch; the comments hidden, with
// one line per repo, while review signals are off for the PR's repo, and "No review comments" for an empty list; the
// build section (PrBuildSection) for a failed build or an attributed build check. Task 6.5: `section: 'build'` (the
// Action center's dispute item, a Build health row) scrolls to the build section once the detail is read.
import { computed, nextTick, ref, watch } from 'vue';
import { api } from '@/api/client.js';
import { Badge } from '@/kit/index.js';
import { formatDate } from '@/ui/format.js';
import { PlAlert, PlLoading, PlModal } from '@/ui/index.js';
import { num, val } from '../work/presentation.js';
import PrBuildSection from './PrBuildSection.vue';
import ReleasePill from './ReleasePill.vue';
import { APPROXIMATE_REASON, classTone, naReason, signalsOff, signalsOffText, sizeText, STATE_LABELS, STATE_TONES, toolTone } from './presentation.js';

const props = defineProps({
  prId: { type: String, default: null },
  /** `build` opens the detail at its build section. */
  section: { type: String, default: null },
});

const emit = defineEmits(['close', 'changed']);

const data = ref(null);
const error = ref('');

const draft = computed(() => Boolean(data.value?.pr?.isDraft));
const size = computed(() => sizeText(data.value?.pr));

/** "120 lines changed in 4 files" ("140 files changed" when approximate). */
const sizeLine = computed(() => {
  const pr = data.value?.pr ?? {};

  if (size.value.approximate) {
    return `${size.value.text} changed`;
  }

  const files = Number(pr.filesChanged ?? 0);

  return `${size.value.text} changed in ${num(files, 0)} ${files === 1 ? 'file' : 'files'}`;
});

/** TFS lines are Pulse's own count, so they are labelled as such. */
const sizeNote = computed(() => (!size.value.approximate && data.value?.pr?.tool === 'TFS' ? 'Pulse count' : ''));

/** "185.5 h (7.7 days)" from the PR's opening to its first review; "No review yet" without one. */
const firstReview = computed(() => {
  const h = val(data.value?.pr?.firstReviewHours);

  if (h === null || h === undefined || Number.isNaN(Number(h))) {
    return 'No review yet';
  }

  return Number(h) >= 24 ? `${num(h)} h (${num(Number(h) / 24)} days)` : `${num(h)} h`;
});

/** The repos of this PR whose review signals are off: their comments are hidden, with one line each. */
const offRepos = computed(() => signalsOff(data.value?.reviewSignals));
const commentsShown = computed(() => !offRepos.value.length);
const commentCount = computed(() => (data.value?.reviews ?? []).reduce((n, r) => n + (r.comments?.length ?? 0), 0));

const buildCheck = computed(() => (data.value?.checks ?? []).find((c) => c.k === 'build') ?? null);

/** The build section shows for a failed build, and for a build check with an attribution (e.g. Not run before merge). */
const showBuild = computed(() => data.value?.pr?.buildState === 'failed' || Boolean(val(buildCheck.value?.attribution)));

watch(
  () => props.prId,
  async (id) => {
    data.value = null;
    error.value = '';

    if (!id) {
      return;
    }

    await load(id);
  },
  { immediate: true },
);

async function load(id) {
  try {
    const body = await api.get(`/pull_requests/prs/${id}`);

    if (id === props.prId) {
      const first = !data.value;

      data.value = body;

      if (first && props.section === 'build') {
        await nextTick();
        document.getElementById('pr-build')?.scrollIntoView({ block: 'start' });
      }
    }
  } catch (e) {
    if (id === props.prId) {
      error.value = e.status === 404 ? 'This pull request was not found.' : e.message || 'The pull request could not be loaded.';
    }
  }
}

/** A dispute or decision changed the build check: the detail's checks and score are read again, and the list. */
async function buildChanged() {
  if (props.prId) {
    await load(props.prId);
  }

  emit('changed');
}
</script>

<template>
  <PlModal :open="!!prId" size="lg" :title="data ? `${data.pr.number} · ${data.pr.title}` : 'Pull request'" @close="emit('close')">
    <PlAlert v-if="error" badge="Error" tone="danger">{{ error }}</PlAlert>
    <PlLoading v-else-if="!data" />
    <div v-else class="detail">
      <div class="line">
        <Badge :text="data.pr.tool" :tone="toolTone(data.pr.tool)" />
        <span class="pl-mono">{{ data.pr.number }}</span>
        <Badge :text="data.pr.status" :tone="data.pr.status === 'Completed' ? 'ok' : data.pr.status === 'Active' ? 'info' : ''" />
        <Badge v-if="draft" text="Draft" />
        <Badge v-if="data.rubberStamp" text="Rubber-stamp" tone="accent" />
        <ReleasePill :pr="data.pr" />
      </div>
      <dl class="facts" data-test="pr-facts">
        <div>
          <dt>Author</dt>
          <dd :class="{ none: !val(data.pr.authorName) }">{{ val(data.pr.authorName) ?? 'Unlinked account' }}</dd>
        </div>
        <div v-if="val(data.pr.repo)">
          <dt>Repo</dt>
          <dd class="pl-mono" data-test="pr-repo">{{ val(data.pr.repo) }}</dd>
        </div>
        <div v-if="val(data.pr.targetBranch)">
          <dt>Target branch</dt>
          <dd class="pl-mono" data-test="target-branch">{{ data.pr.targetBranch }}</dd>
        </div>
        <div>
          <dt>Created</dt>
          <dd>{{ formatDate(val(data.pr.openedAt)) }}</dd>
        </div>
        <div>
          <dt>Merged</dt>
          <dd :class="{ none: !val(data.pr.mergedAt) }">{{ val(data.pr.mergedAt) ? formatDate(val(data.pr.mergedAt)) : 'Not merged' }}</dd>
        </div>
        <div>
          <dt>Size</dt>
          <dd data-test="pr-size">
            {{ sizeLine }}<template v-if="size.approximate"> <Badge text="Approximate" tone="accent" /></template>
            <span v-if="sizeNote" class="note">{{ sizeNote }}</span>
          </dd>
        </div>
        <div>
          <dt>First review</dt>
          <dd :class="{ none: val(data.pr.firstReviewHours) === null }">{{ firstReview }}</dd>
        </div>
        <div>
          <dt>Work item</dt>
          <dd :class="val(data.pr.workItemKey) ? 'pl-mono' : 'none'">{{ val(data.pr.workItemKey) ?? 'None linked' }}</dd>
        </div>
        <div v-if="val(data.pr.release)">
          <dt>Release</dt>
          <dd class="pl-mono">{{ data.pr.release }}</dd>
        </div>
      </dl>
      <div v-if="size.approximate" class="pl-caption" data-test="size-approximate-reason">Size approximate: {{ APPROXIMATE_REASON }}</div>
      <div v-if="val(data.suggestedTitle)" class="pl-caption">Try: <span class="pl-mono">{{ data.suggestedTitle }}</span></div>

      <section aria-labelledby="pr-standard">
        <h3 id="pr-standard" class="pl-h3">
          PR standard · {{ draft || val(data.score) === null ? 'not scored' : `${Math.round(val(data.score) * 100)}%` }}
        </h3>
        <p v-if="draft" class="pl-caption">A draft is not scored, and counts in no PR standard, comment or rubber-stamp figure until it is published.</p>
        <ul class="list">
          <li v-for="c in data.checks" :key="c.k" class="line">
            <Badge :text="STATE_LABELS[c.state]" :tone="STATE_TONES[c.state]" />
            <span>{{ c.l }}</span>
            <span v-if="(c.state === 'fail' || c.state === 'advisory') && val(c.why)" class="pl-caption">— {{ c.why }}</span>
            <span v-else-if="c.state === 'na'" class="pl-caption">— {{ naReason(c) }}</span>
          </li>
        </ul>
      </section>

      <PrBuildSection
        v-if="showBuild"
        :pr-id="prId"
        :check="buildCheck"
        :build-state="data.pr.buildState ?? null"
        @changed="buildChanged"
      />

      <section aria-labelledby="pr-reviews">
        <h3 id="pr-reviews" class="pl-h3">Reviewers and comments</h3>
        <p v-for="s in offRepos" :key="s.repo" class="pl-caption" data-test="review-signals-off">{{ signalsOffText(s) }}</p>
        <p v-if="!data.reviews.length" class="pl-caption">No reviews yet.</p>
        <p v-else-if="commentsShown && !commentCount" class="pl-caption" data-test="no-review-comments">No review comments</p>
        <ul class="list">
          <li v-for="r in data.reviews" :key="r.reviewerId" class="review">
            <div class="line"><b>{{ val(r.reviewerName) ?? '—' }}</b><Badge :text="val(r.vote) ?? 'No vote'" :tone="String(val(r.vote)).startsWith('Approved') ? 'ok' : ''" /></div>
            <template v-if="commentsShown">
              <div v-for="(c, i) in r.comments" :key="i" class="comment">
                <div class="line">
                  <Badge :text="c.class" :tone="classTone(c.class)" />
                  <span class="pl-caption">{{ c.isResolved ? 'Resolved' : 'Open' }}</span>
                </div>
                <div>{{ c.body }}</div>
                <div v-if="val(c.rewrite)" class="pl-caption">Try: {{ c.rewrite }}</div>
              </div>
            </template>
          </li>
        </ul>
      </section>
    </div>
    <template #actions>
      <a v-if="data && val(data.pr.url)" class="pl-btn" :href="data.pr.url" target="_blank" rel="noopener noreferrer">
        Open in {{ data.pr.tool }}
      </a>
      <button type="button" class="pl-btn pl-btn-primary" @click="emit('close')">Close</button>
    </template>
  </PlModal>
</template>

<style scoped>
.detail {
  display: grid;
  gap: var(--space-3);
}

.line {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--space-2);
}

.facts {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(150px, 1fr));
  gap: var(--space-3) var(--space-4);
  margin: 0;
  padding: var(--space-3);
  border: 1px solid var(--border);
  border-radius: var(--radius-md);
  background: var(--surface-sunken);
}

.facts dt {
  font-size: 0.75rem;
  color: var(--ink-muted);
}

.facts dd {
  margin: 2px 0 0;
  font-weight: 500;
  color: var(--ink);
  overflow-wrap: anywhere;
}

.facts dd.none {
  font-weight: 400;
  color: var(--ink-muted);
}

.facts .note {
  display: block;
  font-size: 0.75rem;
  font-weight: 400;
  color: var(--ink-muted);
}

.list {
  list-style: none;
  margin: var(--space-2) 0 0;
  padding: 0;
  display: grid;
  gap: var(--space-2);
}

.review {
  display: grid;
  gap: var(--space-2);
  padding: var(--space-2) 0;
  border-top: 1px solid var(--border);
}

.comment {
  display: grid;
  gap: var(--space-1);
  padding-left: var(--space-3);
  overflow-wrap: anywhere;
}
</style>
