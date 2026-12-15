/**
 * Extra-mile item kinds (reference 7.4 table): their label and badge tone. Points and caps are the
 * backend's (rule `pts`); nothing here scores.
 */
export const KINDS = {
  midsprint: { label: 'Added mid-sprint', tone: 'accent' },
  incident: { label: 'Incident / hotfix', tone: 'danger' },
  takeover: { label: 'Took over', tone: 'brand' },
  help: { label: "Helped on another's issue", tone: 'ok' },
  untracked: { label: 'Untracked useful work', tone: 'info' },
  reviews: { label: 'Reviews for others', tone: 'ok' },
  support: { label: 'Extra support ticket', tone: 'info' },
  proactivefix: { label: "Fixed someone else's bug", tone: 'ok' },
  visit: { label: 'Customer visit', tone: 'brand' },
  risk: { label: 'Early risk / POC', tone: 'accent' },
};

export function kind(key) {
  return KINDS[key] ?? { label: key, tone: '' };
}

/**
 * The signal of a Risk Appetite candidate (kind `risk`, change risk-appetite-rm-confirmation): which of the three
 * Risk Appetite parameters it counts in once the manager confirms it.
 */
export const RISK_SIGNALS = {
  blocker: { label: 'Raised early', parameter: 'Early risks & blockers raised' },
  poc: { label: 'POC / spike', parameter: 'POCs, spikes & R&D tasks delivered' },
  refactor: { label: 'Refactor / perf PR', parameter: 'Core refactoring / perf PRs' },
};

/**
 * The label of an item's link (its `url`): "Open PR" when the ref is a pull request ("PR !8524", a refactor / perf
 * Risk Appetite candidate), otherwise "Open in Jira".
 */
export function linkLabel(item) {
  return /^PR\s/.test(item?.ref ?? '') ? 'Open PR' : 'Open in Jira';
}

/** An item's kind label, with the signal for a Risk Appetite candidate: "Early risk / POC · Raised early". */
export function kindLabel(item) {
  const base = kind(item?.kind).label;
  const signal = item?.kind === 'risk' ? RISK_SIGNALS[item.signal]?.label : null;

  return signal ? `${base} · ${signal}` : base;
}

export const STATES = {
  pending: { label: 'Awaiting manager', tone: 'accent' },
  confirmed: { label: 'Confirmed', tone: 'ok' },
  rejected: { label: 'Not counted', tone: '' },
};

export function state(item) {
  if (item.state === 'pending' && !item.isDone) {
    return { label: 'Waiting for Done', tone: 'info' };
  }

  return STATES[item.state] ?? { label: item.state, tone: '' };
}

/**
 * An item's giver as a caption: "Given by Asha Verma · teammate", or the bare "Self-added" /
 * "Self-picked" / "Self-initiated" when nobody else gave it (never "Given by <themself>").
 */
export function givenBy(requestedBy) {
  const by = String(requestedBy ?? '').trim();

  if (!by) {
    return '';
  }

  return by.startsWith('Self-') ? by : `Given by ${by}`;
}
