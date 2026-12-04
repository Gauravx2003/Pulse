/** Period keys of spec platform/period-calendar: s:S43, m:2026-09, r:8.2, q:Q3, all. */
export const KIND_LABELS = { sprint: 'Sprint', month: 'Month', release: 'Release' };

const PREFIX = { s: 'sprint', m: 'month', r: 'release', q: 'quarter' };

export function kindOf(key) {
  if (typeof key !== 'string' || !key) {
    return null;
  }

  if (key === 'all') {
    return 'all';
  }

  return PREFIX[key.split(':')[0]] ?? null;
}

/**
 * The period a kind opens on: the active sprint, the current month or the live release, else the
 * newest one. Lists from GET /periods are newest first, except releases: the live ones come first, the
 * soonest due first, so a release opens on the first live one. When no sprint is active (today is after the
 * last sprint), the server sends `activeSprint: { notApplicable: true }` instead of a key.
 */
export function defaultKey(periods, kind) {
  if (!periods) {
    return null;
  }

  if (kind === 'sprint' && typeof periods.activeSprint === 'string' && periods.activeSprint) {
    return periods.activeSprint;
  }

  const list = periods[`${kind}s`] ?? [];
  const live = list.filter((p) => p.live);

  if (kind === 'release') {
    return (live[0] ?? list[0])?.key ?? null;
  }

  return (live.length ? live[live.length - 1] : list[0])?.key ?? null;
}

/**
 * The default of the first kind in {@code kinds} that has any period: a screen offering sprints opens on
 * the month while no sprint exists yet (a new database before its first Jira sync), instead of waiting.
 */
export function defaultKeyOf(periods, kinds) {
  for (const kind of kinds) {
    const key = defaultKey(periods, kind);

    if (key) {
      return key;
    }
  }

  return null;
}

/** True when {@code key} names a period of the given kinds that exists in {@code periods}. */
export function isKnown(periods, key, kinds) {
  const kind = kindOf(key);

  if (!periods || !kinds.includes(kind)) {
    return false;
  }

  return (periods[`${kind}s`] ?? []).some((p) => p.key === key);
}

/**
 * A release card's sprints as one line, by name (change jira-sprint-names): the server's `sprintNames`
 * ({key, name}, the calendar's label: the Jira name, else "Sprint N"), each falling back to its key without
 * `s:` when the name is missing, and to the plain `sprints` keys for a card without names. '—' for none.
 */
export function releaseSprints(release) {
  const named = Array.isArray(release?.sprintNames) ? release.sprintNames : null;
  const shown = named
    ? named.map((s) => s.name || String(s.key ?? '').replace(/^s:/, ''))
    : (release?.sprints ?? []).map((k) => String(k).replace(/^s:/, ''));

  return shown.filter(Boolean).join(', ') || '—';
}

/**
 * A release card's title: "Release 10.0.3" when the name is the key (a Jira version), else "NMS 8.3 · release 8.3".
 */
export function releaseTitle(release) {
  const key = String(release?.key ?? '');
  const name = String(release?.name ?? '').trim();

  return !name || name === key ? `Release ${key}` : `${name} · release ${key}`;
}

/** A server value, null for a missing one: the server sends a missing date as `{ notApplicable: true }`, never null. */
function present(value) {
  return value && typeof value === 'object' && value.notApplicable === true ? null : (value ?? null);
}

/**
 * The day a release ends: its Jira release date, else the last day of its window (the end of its sprints, work V397),
 * the same end the period dropdown shows. Null when neither is known.
 */
export function releaseEnd(release) {
  return present(release?.releaseDate) ?? present(release?.to);
}

/** A release card's dates: "15 Nov – 20 Dec", from the start of its window to {@link releaseEnd}. */
export function releaseRange(release, formatDate) {
  return `${formatDate(present(release?.from))} – ${formatDate(releaseEnd(release))}`;
}

/**
 * A release card's status chip: Released; Ended on the last day of its window for a release Jira never marked
 * released whose window is over; else Due on its release date (or the end of its sprints) with the working days left.
 */
export function releaseState(release, formatDate, num) {
  const end = releaseEnd(release);

  if (release?.status === 'Released') {
    const on = present(release.releaseDate);

    return { text: on ? `Released ${formatDate(on)}` : 'Released', tone: 'ok' };
  }

  if (release?.ended) {
    return { text: `Ended ${formatDate(end)}`, tone: '' };
  }

  return { text: `Due ${formatDate(end)} · ${num(release?.workingDaysLeft, 0)} working days left`, tone: 'brand' };
}
