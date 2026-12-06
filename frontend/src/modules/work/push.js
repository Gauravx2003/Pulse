// End date pushed in the workload breakdowns: the issues behind a day of the Team utilization heatmap and of Daily
// load carry `push` (the server's summary of the issue's End date pushed violations, ignored pushes left out) and the
// day its `pushedHours`. Every hour still counts toward the day: the split only says how much sits on pushed issues.
import { api } from '@/api/client.js';
import { num } from './presentation.js';

const STATE_TONES = { open: 'accent', flagged: 'danger', legit: 'ok' };
const STATE_WORDS = { open: '', flagged: 'flagged', legit: 'legit' };

/** `End date pushed · 2× · late, silent · flagged`. */
export function pushText(push) {
  const marks = [push.late ? 'late' : '', push.silent ? 'silent' : ''].filter(Boolean).join(', ');

  return ['End date pushed', `${push.pushCount}×`, marks, STATE_WORDS[push.state]].filter(Boolean).join(' · ');
}

export function pushTone(push) {
  return STATE_TONES[push?.state] ?? 'accent';
}

/** The pill's tooltip: how many pushes stand in each review state. */
export function pushTitle(push) {
  const c = push.counts ?? {};
  const parts = [['open', 'open'], ['flagged', 'flagged'], ['legit', 'legit']]
    .filter(([k]) => c[k] > 0)
    .map(([k, word]) => `${c[k]} ${word}`);

  return `${push.pushCount} End date ${push.pushCount === 1 ? 'push' : 'pushes'} on this issue: ${parts.join(', ')}`;
}

/** `12 h total · 6 h from end-date pushed tickets`, or null when no pushed issue adds to the day. */
export function pushedSplit(total, pushed) {
  return pushed > 0 ? `${num(total)} h total · ${num(pushed)} h from end-date pushed tickets` : null;
}

/**
 * Reviews every push of the issue not already in `decision` (POST /work/jira-violations/:id/review, one per push) and
 * resolves to the new summary. A push saved before a failure stays saved; the error is thrown with `push` set to the
 * summary as it stands, so the row can show what went through.
 */
export async function reviewPush(push, decision) {
  const violations = push.violations.map((v) => ({ ...v }));

  try {
    for (const v of violations) {
      if (v.reviewStatus === decision) {
        continue;
      }

      const result = await api.post(`/work/jira-violations/${encodeURIComponent(v.id)}/review`, { decision, version: v.version }, { quiet: true });

      v.reviewStatus = result.violation?.reviewStatus ?? decision;
      v.version = result.violation?.version ?? v.version + 1;
    }
  } catch (e) {
    e.push = summarize(push, violations);

    throw e;
  }

  return summarize(push, violations);
}

function summarize(push, violations) {
  const counts = { open: 0, flagged: 0, legit: 0 };

  violations.forEach((v) => {
    counts[v.reviewStatus] = (counts[v.reviewStatus] ?? 0) + 1;
  });

  const state = counts.open > 0 ? 'open' : counts.flagged > 0 ? 'flagged' : 'legit';

  return { ...push, violations, counts, state };
}

/** Puts `push` on every line of `lists` (arrays of issue lines) that is the issue `issueId`, so all its days agree. */
export function patchPushes(lists, issueId, push) {
  lists.forEach((lines) =>
    (lines ?? []).forEach((line) => {
      if (line.issueId === issueId && line.push) {
        line.push = push;
      }
    }),
  );
}
