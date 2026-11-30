// Display helpers of the Jira hygiene screens (change jira-hygiene-and-slippage): the Jira violations card, the issue
// drawer and the Action center share them, so a rule, a state and a push read the same everywhere.
import { formatDate } from '@/ui/format.js';

/** The rules in the order of the section's filters, with the names the server also uses. */
export const RULES = [
  ['end_push', 'End date pushed'],
  ['start_missing', 'Missing Start Time'],
  ['end_missing', 'Missing End Time'],
  ['todo_done', 'To Do → Done'],
  ['reopened', 'Reopened'],
  ['qa_send_back', 'QA send-back'],
  ['blocked_no_comment', 'Blocked/Waiting without a comment'],
  ['wip_excess', 'WIP over the limit'],
];

/** The review states of the section's filters. */
export const STATES = [
  ['open', 'Open', 'accent'],
  ['flagged', 'Flagged', 'danger'],
  ['legit', 'Legit', 'ok'],
  ['ignored', 'Ignored', ''],
];

const IGNORED = { typo: 'typo correction', burst: 'bulk update' };

export function ruleLabel(rule) {
  return RULES.find(([r]) => r === rule)?.[1] ?? rule;
}

export function stateLabel(state) {
  return STATES.find(([s]) => s === state)?.[1] ?? state;
}

export function stateTone(state) {
  return STATES.find(([s]) => s === state)?.[2] ?? '';
}

export function ignoredText(reason) {
  return IGNORED[reason] ?? reason;
}

/** "late, silent", "late", "silent" or "" for a push. */
export function pushMarks(push) {
  return [push?.late ? 'late' : '', push?.silent ? 'silent' : ''].filter(Boolean).join(', ');
}

/**
 * The detail line of a violation: `Original → New · push n · late/silent · "comment"` for a push, the status move for
 * the workflow rules, and the days, peak and issues of a WIP run.
 */
export function detailLine(row) {
  const d = row?.detail ?? {};

  if (row?.rule === 'end_push') {
    const parts = [`${formatDate(d.from)} → ${formatDate(d.to)}`, `push ${d.pushNo ?? 1}`];
    const marks = pushMarks(d);

    if (marks) {
      parts.push(marks);
    }

    if (d.comment) {
      parts.push(`“${truncate(d.comment, 120)}”`);
    }

    return parts.join(' · ');
  }

  if (row?.rule === 'wip_excess') {
    const days = d.firstDay === d.lastDay ? formatDate(d.firstDay) : `${formatDate(d.firstDay)} – ${formatDate(d.lastDay)}`;

    return `${days} · peak ${d.peak ?? '—'} in progress · ${(d.keys ?? []).join(', ')}`;
  }

  return d.from || d.to ? `${d.from ?? '—'} → ${d.to ?? '—'}` : '';
}

export function truncate(text, max) {
  return text && text.length > max ? `${text.slice(0, max - 1)}…` : text;
}
