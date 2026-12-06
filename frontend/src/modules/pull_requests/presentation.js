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

export const STATE_LABELS = { pass: 'Pass', fail: 'Fail', pending: 'Pending', na: 'N/A' };

export const STATE_TONES = { pass: 'ok', fail: 'danger', pending: '', na: '' };

/**
 * Why a check is N/A (change tfs-live-connector): only the build check can be, when the target branch has no
 * build policy. Build compliance therefore reflects PRs into branches with a policy (master) only.
 */
export const NA_REASONS = {
  build: 'No build policy on the target branch, so the build is not judged. Build compliance counts only PRs into branches with a build policy.',
};

/** A check's accessible name and tooltip: "Build passed: N/A — No build policy …". */
export function checkTitle(check) {
  const state = STATE_LABELS[check.state] ?? check.state;
  const reason = check.state === 'na' ? (NA_REASONS[check.k] ?? 'Does not apply to this pull request.') : '';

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
