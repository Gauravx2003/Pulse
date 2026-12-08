/**
 * Road map presentation rules (change roadmap-milestone-completion, design decision 6): which milestone
 * actions show, given the server's `can` flags and the milestone's state, and the form checks the
 * modals run before they send. The server checks everything again; these only spare a round trip.
 */

/** The notice after a 409: the road map is reloaded. */
export const CONFLICT_TEXT = 'This changed since you opened it. Review and try again.';

/** Shortest send-back reason the server accepts. */
export const MIN_REASON = 10;

/** Longest status note and Done request note the server accepts. */
export const MAX_NOTE = 40;
export const MAX_REQUEST_NOTE = 500;

/** Level guide labels for the skills matrix: current is 0–5, needed is 1–5. */
export const LEVEL_LABELS = ['Not yet', 'Aware', 'Working', 'Practitioner', 'Advanced', 'Expert'];

/** Status note suggestions for the Update form; any short text is allowed. */
export const NOTE_SUGGESTIONS = ['On track', 'At risk', 'Blocked', 'Ahead'];

function open(m) {
  return !!m && m.status === 'confirmed' && m.stage !== 'done';
}

/**
 * The actions to show on one milestone row. `can` is the road map's `can` object: `update` (person or
 * manager), `requestDone` (the person), `complete` (the manager, never on their own road map).
 */
export function milestoneActions(m, can = {}) {
  const pending = open(m) && !!m.doneRequest;

  return {
    confirm: m?.status === 'proposed' && !!can.confirm,
    update: open(m) && !!can.update,
    requestDone: open(m) && !pending && !!can.requestDone,
    markDone: open(m) && !pending && !!can.complete,
    decide: pending && !!can.complete,
  };
}

/** Field errors of the Update form; `full` is the manager's form (stage next/now and note too). */
export function updateErrors(form, full) {
  const e = {};
  const raw = form.progressPct;
  const pct = Number(raw);

  if (raw === '' || raw == null || !Number.isInteger(pct) || pct < 0 || pct > 100) {
    e.progressPct = 'Enter a whole number from 0 to 100.';
  }

  if (full && (form.note ?? '').trim().length > MAX_NOTE) {
    e.note = `Keep the note to ${MAX_NOTE} characters.`;
  }

  if (!full && form.stage && form.stage !== 'now') {
    e.stage = 'Only your manager can move a milestone back to Up next.';
  }

  return e;
}

/** Field error of the Done request note, or ''. */
export function requestNoteError(note) {
  return (note ?? '').trim().length > MAX_REQUEST_NOTE ? `Keep the note to ${MAX_REQUEST_NOTE} characters.` : '';
}

/** Field error of the send-back reason, or ''. */
export function reasonError(reason) {
  const n = (reason ?? '').trim().length;

  return n < MIN_REASON ? `Give a reason of at least ${MIN_REASON} characters (${n} so far).` : '';
}

/** Field errors of the Rate skill form. */
export function rateErrors(form) {
  const e = {};

  if (!(form.skill ?? '').trim()) {
    e.skill = 'Name the skill.';
  } else if (form.skill.trim().length > 80) {
    e.skill = 'Keep the skill name to 80 characters.';
  }

  if (!Number.isInteger(form.current) || form.current < 0 || form.current > 5) {
    e.current = 'Pick the current level.';
  }

  if (!Number.isInteger(form.needed) || form.needed < 1 || form.needed > 5) {
    e.needed = 'Pick the level needed.';
  }

  return e;
}

/** Promotion target levels the server accepts. */
export const TARGET_LEVELS = ['L1', 'L2', 'L3', 'L4', 'L5'];

/** A Jira issue key, as the cross-team epic is recorded. */
export const EPIC_KEY = /^[A-Z][A-Z0-9]+-\d+$/;

const MONTHS = ['Jan', 'Feb', 'Mar', 'Apr', 'May', 'Jun', 'Jul', 'Aug', 'Sep', 'Oct', 'Nov', 'Dec'];

/** "Apr 2027" from "2027-04" or "2027-04-01", or ''. */
export function monthLabel(date) {
  const m = /^(\d{4})-(\d{2})/.exec(date ?? '');

  return m ? `${MONTHS[Number(m[2]) - 1]} ${m[1]}` : '';
}

/** The Readiness card's target line, "L3 · Senior Engineer · Apr 2027", or '' with no target. */
export function targetLine(t) {
  if (!t) {
    return '';
  }

  return [t.level, t.title, monthLabel(t.on ?? t.targetOn)].filter(Boolean).join(' · ');
}

/** The Readiness card's actions: Set target with no target, otherwise Edit and Clear. */
export function targetActions(target, can = {}) {
  const allowed = !!can.setTarget;

  return { set: allowed && !target, edit: allowed && !!target, clear: allowed && !!target };
}

/** The earliest month a target may name: the month before `today` ("YYYY-MM-DD"), as "YYYY-MM". */
export function earliestTargetMonth(today) {
  const m = /^(\d{4})-(\d{2})/.exec(today ?? '');

  if (!m) {
    return '';
  }

  const year = Number(m[1]);
  const month = Number(m[2]);

  return month === 1 ? `${year - 1}-12` : `${year}-${String(month - 1).padStart(2, '0')}`;
}

/** Field errors of the promotion target form; `today` ("YYYY-MM-DD") enables the past-month check. */
export function targetErrors(form, today) {
  const e = {};
  const on = (form.targetOn ?? '').trim();
  const epic = (form.crossTeamEpicKey ?? '').trim();
  const earliest = earliestTargetMonth(today);

  if (!TARGET_LEVELS.includes(form.targetLevel)) {
    e.targetLevel = 'Pick a level from L1 to L5.';
  }

  if (!(form.targetTitle ?? '').trim()) {
    e.targetTitle = 'Name the target role.';
  }

  if (!/^\d{4}-(0[1-9]|1[0-2])$/.test(on)) {
    e.targetOn = 'Pick the target month.';
  } else if (earliest && on < earliest) {
    e.targetOn = `Pick ${monthLabel(earliest)} or later.`;
  }

  if (epic && !EPIC_KEY.test(epic)) {
    e.crossTeamEpicKey = 'Use a Jira key such as PLAT-1234.';
  }

  return e;
}

const STAGE_TEXT = { done: 'Done', now: 'In progress', next: 'Planned' };

/** Notes that only name a stage (set when the milestone was added); the current stage wins over them. */
const STAGE_WORDS = new Set(['Proposed', 'Planned', 'In progress', 'Done']);

/**
 * The badge on a milestone row: Proposed until confirmed, Done once done, otherwise the status note
 * ("On track", "At risk") or, when the note is empty or only a stage word, the stage.
 */
export function milestoneBadge(m) {
  if (m?.status === 'proposed') {
    return 'Proposed';
  }

  if (m?.stage === 'done') {
    return 'Done';
  }

  return m?.note && !STAGE_WORDS.has(m.note) ? m.note : STAGE_TEXT[m?.stage] ?? '';
}
