/**
 * The Issue drawer's activity timeline without the noise: Jira records every field edit (Fix Version, labels,
 * Workflow, Link, Attachment …), often 50+ rows a ticket. Meaningful events show by default; routine field edits
 * wait behind "Show all field edits (n)", and identical edits in the same minute fold into one row (×n).
 */

/** Field edits that always show: the End Time pushes the slippage badges explain. */
const KEPT_FIELDS = new Set(['End Time (Dev)', 'End Time (QA)']);

/**
 * Whether an event is a routine field edit, hidden by default: any field change except End Time (Dev) and End Time
 * (QA), and sprint moves. Status changes, comments, assignee changes, commits, pull requests, worklogs and the
 * creation always show.
 */
export function isRoutineEdit(event, pinned = null) {
  // a changelog item the slippage counts as an End Time push always shows, whatever its field label
  if (pinned && event.externalId && pinned.has(event.externalId)) {
    return false;
  }

  if (event.kind === 'sprint_change') {
    return true;
  }

  return event.kind === 'field_change' && !KEPT_FIELDS.has(event.field);
}

/** The minute of an ISO timestamp ("2026-11-19T10:39"), or the whole value when it is not one. */
function minuteOf(at) {
  return typeof at === 'string' ? at.slice(0, 16) : String(at);
}

/**
 * The rows the timeline shows, in the order given (newest first from the server), and how many routine edits are
 * hidden. With {@code showAll}, routine edits show too, and identical ones (same field, same person, same minute)
 * fold into the first, with {@code count} and the text `Field "Fix Version" edited (×2)`.
 *
 * @param {Array<{id, kind, field?, occurredAt, actorName?, summary?}>} events
 * @param {boolean} showAll
 * @param {Set<string>} [pinned] external ids of events that always show (the End Time pushes)
 * @returns {{ rows: Array<object>, hidden: number }} rows are the events (copied) with `count`
 */
export function activityRows(events, showAll, pinned = null) {
  const list = events ?? [];
  const routine = (e) => isRoutineEdit(e, pinned);
  const hidden = list.filter(routine).length;

  if (!showAll) {
    return { rows: list.filter((e) => !routine(e)).map((e) => ({ ...e, count: 1 })), hidden };
  }

  const rows = [];
  const groups = new Map();

  for (const e of list) {
    if (!routine(e)) {
      rows.push({ ...e, count: 1 });

      continue;
    }

    const key = [minuteOf(e.occurredAt), e.kind, e.field ?? '', e.actorName ?? e.actorId ?? ''].join('|');
    const first = groups.get(key);

    if (first) {
      first.count += 1;
      first.summary = `Field “${first.field ?? 'Sprint'}” edited (×${first.count})`;

      continue;
    }

    const row = { ...e, count: 1 };

    groups.set(key, row);
    rows.push(row);
  }

  return { rows, hidden };
}
