/**
 * Presentation helpers of the work screens. They format what the backend computed; no threshold or band
 * limit lives here (bands and signals arrive as [tone, label] pairs from CalcService).
 */

/** A calculated value, or null when the backend marked it not applicable. */
export function val(value) {
  return value && typeof value === 'object' && value.notApplicable === true ? null : value ?? null;
}

/** A number for display: '—' when missing, whole numbers without decimals. */
export function num(value, digits = 1) {
  const v = val(value);

  if (v === null || v === undefined || Number.isNaN(Number(v))) {
    return '—';
  }

  const n = Number(v);

  return Number.isInteger(n) ? String(n) : n.toFixed(digits);
}

export function hours(value) {
  const n = num(value);

  return n === '—' ? n : `${n} h`;
}

export function pct(value) {
  const n = num(value, 0);

  return n === '—' ? n : `${n}%`;
}

/** [tone, label] band from the backend, as { tone, label }; tone '' when missing. */
export function band(value) {
  const b = val(value);

  return Array.isArray(b) ? { tone: b[0] ?? '', label: b[1] ?? '' } : { tone: '', label: '' };
}

/** The phase wait flags (change phase-dwell-time-tracker): their badge also shows the working days waited. */
export const WAIT_FLAGS = ['Review wait', 'QA wait'];

/**
 * The signal badges of an issue: [{ tone, text }]. A Review wait or QA wait badge reads "Review wait · 2.5 d", from the
 * issue's phase bottleneck (`phase` on list rows, `phases` in the drawer).
 */
export function flags(issue) {
  const bottleneck = val(issue?.phase ?? issue?.phases)?.bottleneck ?? null;

  return (val(issue?.flags) ?? []).map(([tone, text]) => {
    const days = WAIT_FLAGS.includes(text) && bottleneck?.flag === text ? val(bottleneck.days) : null;

    return { tone, text: days === null || days === undefined ? text : `${text} · ${Number(days).toFixed(1)} d` };
  });
}

/**
 * The segments of the drawer's phase bar (change phase-dwell-time-tracker, design.md decision 7), in order: Dev,
 * Review, QA (or QA queue and Active QA when Start Time (QA) splits it) and Blocked when there is any. Each is
 * `{ key, label, hours, days, share, current }`: `share` is its part of the bar in %, `current` marks the phase the
 * issue is in now. Empty without status history.
 */
export function phaseSegments(dwell) {
  const d = val(dwell);

  if (!d?.hasHistory) {
    return [];
  }

  const phases = d.phases ?? {};
  const split = !!(phases.qaQueue || phases.qaActive);
  const current = d.current?.phase ?? null;

  // the current QA stint is active once Start Time (QA) has passed, which shows as active QA hours
  const currentKey = current === 'qa' && split ? ((phases.qaActive?.hours ?? 0) > 0 ? 'qaActive' : 'qaQueue') : current;

  const keys = [
    ['dev', 'Dev'],
    ['review', 'Review'],
    ...(split ? [['qaQueue', 'QA queue'], ['qaActive', 'Active QA']] : [['qa', 'QA']]),
    ['blocked', 'Blocked'],
  ];

  const rows = keys
    .map(([key, label]) => ({ key, label, hours: phases[key]?.hours ?? 0, days: phases[key]?.days ?? 0, current: key === currentKey }))
    .filter((r) => r.key !== 'blocked' || r.hours > 0);

  const total = rows.reduce((sum, r) => sum + r.hours, 0);

  return rows.map((r) => ({ ...r, share: total > 0 ? (r.hours / total) * 100 : 0 }));
}

/** "Dev 16 h · 2.0 d", the legend text of one phase segment. */
export function phaseText(segment) {
  return `${segment.label} ${hours(segment.hours)} · ${Number(segment.days ?? 0).toFixed(1)} d`;
}

/** The phase bar's accessible name, spelling out every value: "Phase breakdown: Dev 16 h, 2.0 working days; …". */
export function phaseLabel(segments) {
  const parts = segments.map(
    (s) => `${s.label} ${hours(s.hours)}, ${Number(s.days ?? 0).toFixed(1)} working days${s.current ? ' (now)' : ''}`,
  );

  return `Phase breakdown: ${parts.join('; ')}`;
}

/** "3 working days ago", "Today", or '—'. */
export function idleText(days) {
  const d = val(days);

  if (d === null || d === undefined) {
    return '—';
  }

  return d === 0 ? 'Today' : `${d} working day${d === 1 ? '' : 's'} ago`;
}

/** Initials for an avatar. */
export function initials(name) {
  return String(name ?? '')
    .split(/\s+/)
    .filter(Boolean)
    .slice(0, 2)
    .map((w) => w[0].toUpperCase())
    .join('');
}

/** "Software Engineer II · Platform · L3 · Manager Rahul Nair". */
export function identityCaption(person) {
  if (!person) {
    return '';
  }

  return [person.title, person.team, person.level, person.manager ? `Manager ${person.manager}` : null]
    .filter(Boolean)
    .join(' · ');
}

export const LIVE_FILTERS = [
  { key: 'all', label: 'All' },
  { key: 'open', label: 'Open' },
  { key: 'stale', label: 'Stale / not started' },
  { key: 'overdue', label: 'Overdue' },
  { key: 'review', label: 'In review' },
  { key: 'bottlenecked', label: 'Bottlenecked' },
  { key: 'done', label: 'Done' },
];

/** Filters of the Open issues view (change jira-open-issue-flags): every open issue, whatever its sprint. */
export const OPEN_FILTERS = [
  { key: 'all', label: 'All' },
  { key: 'overdue', label: 'Overdue' },
  { key: 'stale', label: 'Stale' },
  { key: 'bottlenecked', label: 'Bottlenecked' },
  { key: 'dormant', label: 'Dormant' },
];

/** The views of Work items: the chosen period, or the person's open issues whatever the period. */
export const VIEWS = [
  { key: 'period', label: 'By period' },
  { key: 'open', label: 'Open issues' },
];

export const HISTORY_FILTERS = [
  { key: 'all', label: 'All' },
  { key: 'done', label: 'Done' },
  { key: 'carried', label: 'Carried over' },
  { key: 'bugs', label: 'Bugs' },
  { key: 'open', label: 'Open now' },
];

export const LIVE_SORTS = [
  { key: '-signals', label: 'Signals' },
  { key: 'key', label: 'Key' },
  { key: 'status', label: 'Status' },
  { key: '-sp', label: 'Story points' },
  { key: '-remaining', label: 'Remaining' },
  { key: 'due', label: 'Due date' },
  { key: 'last', label: 'Last activity' },
];

export const HISTORY_SORTS = [
  { key: '-resolved', label: 'Resolved' },
  { key: 'key', label: 'Key' },
  { key: 'status', label: 'Status' },
  { key: '-sp', label: 'Story points' },
];

/** Source filter of the work item lists (task 25.2): the server accepts only these keys. */
export const SOURCES = [
  { key: 'all', label: 'All sources' },
  { key: 'seed', label: 'Seed' },
  { key: 'jira', label: 'Jira' },
];

/**
 * The status an issue's badge shows: the tool's own status name when it has one ("In QA"), else Pulse's
 * status. The tone and every filter stay on Pulse's status.
 */
/**
 * Hours logged on an issue: Jira's time spent, or, when the team tracks no time in Jira, the issue's hours from
 * its Start/End Time (intervalHours), as everywhere else in Pulse.
 */
export function loggedHours(issue) {
  const spent = val(issue?.spentHours);

  return spent ? spent : (val(issue?.intervalHours) ?? spent);
}

/**
 * An issue's estimate: Jira's original estimate, or, without one, the working hours planned from Start Time (Dev)
 * to End Time (Dev) (plannedHours, the server's split of that window).
 */
export function estimateHours(issue) {
  const estimate = val(issue?.estimateHours);

  return estimate ? estimate : (val(issue?.plannedHours) ?? estimate);
}

/** Whether {@link estimateHours} is the Start/End Time plan rather than Jira's estimate. */
export function isPlanned(issue) {
  return !val(issue?.estimateHours) && val(issue?.plannedHours) !== null && val(issue?.plannedHours) !== undefined;
}

export function statusLabel(issue) {
  const name = val(issue?.statusName);

  return typeof name === 'string' && name.trim() ? name.trim() : issue?.status ?? '';
}

/**
 * Hover text of a status badge that shows a tool status: which Pulse status it counts as, and that it is
 * never flagged Stale while it waits on someone else. Empty when the badge shows Pulse's own status.
 */
export function statusTitle(issue) {
  const label = statusLabel(issue);

  if (!issue?.status || label.toLowerCase() === issue.status.toLowerCase()) {
    return '';
  }

  const waiting = issue.waiting ? ' · waiting on someone else, never Stale' : '';

  return `Jira status · counted as ${issue.status}${waiting}`;
}

/**
 * The unit of committed and done work: 'issues' when no issue of the sprint or period has story points (the
 * server then counts issues), else 'SP'.
 */
export function deliveryUnit(m) {
  return m?.unit === 'issues' ? 'issues' : 'SP';
}

/** Committed or done work in its unit, e.g. "12 issues" or "34 SP". */
export function delivered(value, m) {
  const unit = deliveryUnit(m);

  return `${num(value, unit === 'issues' ? 0 : 1)} ${unit}`;
}

/** Badge of an issue's source: `{ text, tone }`; a source the list does not know shows its own name. */
export function sourceBadge(source) {
  if (source === 'jira') {
    return { text: 'Jira', tone: 'info' };
  }

  if (!source || source === 'seed') {
    return { text: 'Seed', tone: '' };
  }

  return { text: source, tone: '' };
}

/**
 * The issue's link in its tool, or null. Only http(s) links are used, so a stored value can never run
 * script when clicked.
 */
export function toolUrl(issue) {
  const url = val(issue?.htmlUrl);

  return typeof url === 'string' && /^https?:\/\//i.test(url) ? url : null;
}
