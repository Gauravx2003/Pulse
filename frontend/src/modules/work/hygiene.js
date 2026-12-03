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

/** "late, silent", "late", "silent", or "commented" for an on-time push with a same-day comment. */
export function pushMarks(push) {
  const marks = [push?.late ? 'late' : '', push?.silent ? 'silent' : ''].filter(Boolean);

  if (!marks.length && push?.comment) {
    marks.push('commented');
  }

  return marks.join(', ');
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

/**
 * The one-line summary of a violation row: `2 Oct → 30 Nov · push 4 · late, silent` for a push (its comment goes in
 * the row's tooltip), `peak 4 in progress` for a WIP run (its keys follow as links), the status move for the workflow rules.
 */
export function compactLine(row) {
  const d = row?.detail ?? {};

  if (row?.rule === 'end_push') {
    const marks = pushMarks(d);

    return [`${formatDate(d.from)} → ${formatDate(d.to)}`, `push ${d.pushNo ?? 1}`, marks].filter(Boolean).join(' · ');
  }

  if (row?.rule === 'wip_excess') {
    return `peak ${d.peak ?? '—'} in progress`;
  }

  return detailLine(row);
}

/** How many issue keys a WIP row shows before `+N more`. */
export const WIP_KEYS_SHOWN = 3;

/** The keys a WIP row lists (the first three) and how many more it held: `{ shown: [...], more: n }`. */
export function wipKeys(row) {
  const keys = row?.rule === 'wip_excess' ? (row.detail?.keys ?? []) : [];

  return { shown: keys.slice(0, WIP_KEYS_SHOWN), more: Math.max(0, keys.length - WIP_KEYS_SHOWN) };
}

/** The date a row shows: the day, or `2 Nov – 25 Nov` for a WIP run over several days. */
export function rowDate(row) {
  const d = row?.detail ?? {};

  if (row?.rule === 'wip_excess' && d.firstDay && d.lastDay && d.firstDay !== d.lastDay) {
    return `${formatDate(d.firstDay)} – ${formatDate(d.lastDay)}`;
  }

  return formatDate(row?.day);
}

export function truncate(text, max) {
  return text && text.length > max ? `${text.slice(0, max - 1)}…` : text;
}
