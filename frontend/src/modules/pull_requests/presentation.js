/** Review comment classes (reference 7.3) and their badge tones; the class itself is the server's. */
export const COMMENT_CLASSES = [
  { key: 'Standard', tone: 'ok', color: 'var(--ok)' },
  { key: 'No label', tone: 'accent', color: 'var(--accent)' },
  { key: 'Too short', tone: 'accent', color: 'var(--warn)' },
  { key: 'Too short · no label', tone: 'danger', color: 'var(--danger)' },
];

export function classTone(name) {
  return COMMENT_CLASSES.find((c) => c.key === name)?.tone ?? '';
}

export const STATE_LABELS = { pass: 'Pass', fail: 'Fail', pending: 'Pending', na: 'N/A', advisory: 'Advisory' };

export const STATE_TONES = { pass: 'ok', fail: 'danger', pending: '', na: '', advisory: 'info' };

/**
 * Why a check is N/A (change tfs-live-connector): only the build check can be, when the target branch has no
 * build policy. Build compliance therefore reflects PRs into branches with a policy (master) only.
 */
export const NA_REASONS = {
  build: 'No build policy on the target branch, so the build is not judged. Build compliance counts only PRs into branches with a build policy.',
};

/**
 * Why a check is N/A: the server's reason when it sent one (change tfs-build-attribution-and-pr-cleanup: "Infra/timeout
 * (agent timeout)", "Not run before merge", "Removed by a manager as Flaky" …), else the no-build-policy reason.
 */
export function naReason(check) {
  const why = typeof check?.why === 'string' ? check.why.trim() : '';

  return why || NA_REASONS[check?.k] || 'Does not apply to this pull request.';
}

/** A check's accessible name and tooltip: "Build passed: N/A — No build policy …". */
export function checkTitle(check) {
  const state = STATE_LABELS[check.state] ?? check.state;
  const reason = check.state === 'na' ? naReason(check) : check.state === 'advisory' ? (check.why ?? '') : '';

  return reason ? `${check.l}: ${state} — ${reason}` : `${check.l}: ${state}`;
}

/** Badge tone of a PR's source tool. */
export function toolTone(tool) {
  return tool === 'GitHub' ? 'info' : 'brand';
}

/** Why a size is approximate: its lines could not be counted in full, so it is sized by its file count. */
export const APPROXIMATE_REASON =
  'Lines could not be counted in full (more files than Pulse counts lines for, or a file too large to compare), so the size check is judged on the number of changed files.';

/**
 * A PR's size as shown: "1234 lines", or "120 files" when approximate. `approximate` says whether to show the
 * "approximate" badge with APPROXIMATE_REASON.
 */
export function sizeText(pr) {
  const files = Number(pr?.filesChanged ?? 0);
  const lines = Number(pr?.linesChanged ?? 0);

  if (pr?.sizeApproximate) {
    return { text: `${files} ${files === 1 ? 'file' : 'files'}`, approximate: true };
  }

  return { text: `${lines} ${lines === 1 ? 'line' : 'lines'}`, approximate: false };
}

/**
 * A minimum-sample figure `{state, count, min, unit}` (comments written, reviews given) below Rules' minimum:
 * "Not enough data (3 of 10 comments)"; '' when there is enough, or no sample was sent.
 */
export function notEnoughText(sample) {
  if (!sample || sample.state !== 'insufficient') {
    return '';
  }

  return `Not enough data (${sample.count} of ${sample.min} ${sample.unit})`;
}

/** Approvals of a PR detail: reviewers whose vote starts with Approved. */
export function approvals(detail) {
  return (detail?.reviews ?? []).filter((r) => String(r.vote ?? '').startsWith('Approved')).length;
}

/** The conventional-comment labels of the comment standard (reference 7.3, Part 3). */
export const LABELS = [
  ['praise', 'Something done well'],
  ['suggestion', 'A change worth considering, with the reason'],
  ['issue', 'Something that must change, with the impact'],
  ['question', 'Something unclear and why it matters'],
  ['nitpick', 'A small change that does not block'],
  ['todo', 'A small required change'],
  ['thought', 'An idea, not a request'],
];

/**
 * The release pill of a PR (change tfs-build-attribution-and-pr-cleanup, task 6.1): its release from the title, else its
 * target branch, so every row has one; '' when the server sent neither.
 */
export function pillText(pr) {
  const release = typeof pr?.release === 'string' && pr.release ? pr.release : null;
  const branch = typeof pr?.targetBranch === 'string' && pr.targetBranch ? pr.targetBranch : null;

  return release ?? branch ?? '';
}

/**
 * The build check's attribution badge (design.md decision 4), as the server sends it: its label, tone and whether
 * the failure counts against the PR.
 */
export const ATTRIBUTIONS = {
  own_break: { label: 'Own PR break', tone: 'danger', counts: true },
  disputed: { label: 'Disputed', tone: 'warn', counts: true },
  kept: { label: 'Kept', tone: 'danger', counts: true },
  removed: { label: 'Removed', tone: 'info', counts: false },
  infra: { label: 'Infra/timeout', tone: '', counts: false },
  canceled: { label: 'Canceled', tone: '', counts: false },
  no_evidence: { label: 'No evidence', tone: '', counts: false },
  not_run: { label: 'Not run before merge', tone: 'warn', counts: false },
  passed: { label: 'Passed', tone: 'ok', counts: false },
};

/** A failed timeline record's type as shown: Stage, Job or Task. */
export function recordTypeLabel(type) {
  const t = String(type ?? '').toLowerCase();

  return t === 'stage' ? 'Stage' : t === 'job' || t === 'phase' ? 'Job' : t === 'task' ? 'Task' : type || 'Step';
}

/** What a manager may remove a failed build as (build-decision `removed_as`). */
export const REMOVED_AS = [
  { value: 'infra', label: 'Infra/timeout' },
  { value: 'canceled', label: 'Canceled' },
  { value: 'flaky', label: 'Flaky test' },
];

/** The shortest reason the dispute and decision calls accept. */
export const MIN_BUILD_REASON = 10;

/** The detail's repos whose review signals are off: `[{repo, on, humanComments, prsWithComments}]` with `on` false. */
export function signalsOff(reviewSignals) {
  return (Array.isArray(reviewSignals) ? reviewSignals : []).filter((r) => r && r.on === false);
}

/** "Review signals off for this repo: 9 human comments on 2 PRs in this period". */
export function signalsOffText(signal) {
  const comments = Number(signal?.humanComments ?? 0);
  const prs = Number(signal?.prsWithComments ?? 0);

  return `Review signals off for this repo: ${comments} human ${comments === 1 ? 'comment' : 'comments'} on ${prs} ${prs === 1 ? 'PR' : 'PRs'} in this period`;
}

/**
 * Review signals of a Team or Person body (task 6.3, spec "Review signals off"): the repos whose signals are off, each
 * with its one-line notice, and whether none is on. `repos` limits them to the repos a person's PRs and reviews are in
 * (every repo when the rows carry none). While every repo is off, the comment classes, mix and rubber-stamps are
 * hidden; while some are on, the figures are those repos' (the server leaves the others out) and the off ones get a line.
 */
export function signalsSummary(reviewSignals, repos = null) {
  const all = Array.isArray(reviewSignals) ? reviewSignals.filter((r) => r && typeof r.repo === 'string') : [];
  const scoped = repos && repos.size ? all.filter((r) => repos.has(r.repo)) : all;
  const off = scoped.filter((r) => r.on === false).map((r) => ({ ...r, text: signalsOffText(r) }));

  return { off, allOff: scoped.length > 0 && off.length === scoped.length, someOff: off.length > 0 };
}

/** A failed build's category as shown (spec work/build-health "Failure category"). */
export const CATEGORY_LABELS = {
  test: 'Test',
  build_script: 'Build/script',
  infra: 'Infra/timeout',
  canceled: 'Canceled',
  unknown: 'No evidence',
};

export function categoryLabel(category) {
  return CATEGORY_LABELS[category] ?? category ?? '—';
}

/**
 * The from and to dates of a period key (a sprint or a month of GET /periods) for GET /pull_requests/build-health;
 * null when the key names no listed period, so the server's default (the current month) applies.
 */
export function periodRange(periods, key) {
  const lists = [...(periods?.sprints ?? []), ...(periods?.months ?? [])];
  const period = lists.find((p) => p.key === key);

  return period?.from && period?.to ? { from: period.from, to: period.to } : null;
}
