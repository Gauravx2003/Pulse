/** Presentation of the Integrations screen: tile tones and labels. No rule lives here. */
export const STATE_TONES = { connected: 'ok', token_expiring: 'accent', sync_failed: 'danger', not_connected: '' };

export const ACTION_LABELS = { settings: 'Settings', fix: 'Fix', connect: 'Connect' };

export const SYNC_MODE_LABELS = {
  webhooks_hourly: 'Webhooks + hourly',
  hourly: 'Hourly poll only',
  nightly: 'Nightly only',
  quarter_hourly: 'Every 15 minutes',
};

/** What each sync mode does for a live tool (change jira-scheduled-sync-and-webhooks, design decision 1). */
export const SYNC_MODE_HELP = {
  webhooks_hourly:
    'Webhook events sync it within about a minute, once its webhook is registered. An hourly poll at minute 5 picks up anything missed, and a full re-read runs nightly at 01:00.',
  hourly: 'An hourly poll at minute 5, and a full re-read nightly at 01:00. Webhook events are ignored.',
  nightly: 'A full re-read nightly at 01:00 only. Use Sync now for anything sooner.',
  quarter_hourly:
    'A poll every 15 minutes, and a full re-read nightly at 01:00. Webhook events are ignored. For a tool that sends no webhooks, such as TFS.',
};

/**
 * Help text under the sync mode. A live tool syncs on its own as its mode says (only once it is
 * connected live, which is when the scheduled jobs list it); a seeded tool's mode is stored only.
 */
export function syncModeHelp(mode, { liveConnector = false, live = false } = {}) {
  if (!liveConnector) {
    return 'Stored only: this tool is read from the demo data, so no scheduled job or webhook syncs it. Sync now re-reads the demo data.';
  }

  const what = SYNC_MODE_HELP[mode] ?? '';

  return live ? `${what} Sync now always works.` : `${what} Applies once the tool is connected with live credentials.`;
}

/** What started a sync, as the sync log shows it; rows written before triggers existed are Sync now. */
export const TRIGGER_LABELS = {
  manual: 'Manual',
  hourly: 'Hourly poll',
  nightly: 'Nightly reconcile',
  webhook: 'Webhook',
  quarter_hourly: '15-minute poll',
};

export function triggerLabel(trigger) {
  return TRIGGER_LABELS[trigger] ?? TRIGGER_LABELS.manual;
}

/**
 * Failure codes that read better as words, on a failed test and a "Sync failed · code" tile (change
 * tfs-live-connector 8.1). Any other code is shown as it is.
 */
export const FAILURE_LABELS = {
  tls_untrusted: 'Certificate not trusted',
};

/** Where to read how to fix a failure code; only codes with a runbook section are listed. */
export const FAILURE_RUNBOOKS = {
  tls_untrusted: 'docs/live-connectors.md → “TFS: trusting the server certificate”',
};

export function failureLabel(code) {
  return FAILURE_LABELS[code] ?? (code == null ? '' : String(code));
}

export function failureRunbook(code) {
  return FAILURE_RUNBOOKS[code] ?? '';
}

/** The failure code of a tile's "Sync failed · code" status, or '' for any other state. */
export function tileFailureCode(tile) {
  if (tile?.state !== 'sync_failed') {
    return '';
  }

  const status = String(tile.status ?? '');
  const at = status.indexOf(' · ');

  return at < 0 ? '' : status.slice(at + 3).trim();
}

/** A tile's status text, with a known failure code replaced by its words. */
export function tileStatusText(tile) {
  const code = tileFailureCode(tile);

  return code && FAILURE_LABELS[code] ? `Sync failed · ${FAILURE_LABELS[code]}` : (tile?.status ?? '');
}

/** Jira boards offered by the board picker (reference 11.3). */
export const JIRA_BOARDS = ['PLAT', 'NET', 'UI'];

/** HTML input type for a catalogue field type; secrets are password inputs. */
export function inputType(fieldType) {
  return { secret: 'password', url: 'url', email: 'email', textarea: 'textarea' }[fieldType] ?? 'text';
}

/**
 * Where to register a tool's webhook (change jira-scheduled-sync-and-webhooks 6.1); the full steps are in
 * the runbook below. A tool without a note gets the generic text.
 */
export const WEBHOOK_REGISTER_NOTES = {
  jira:
    'Register in Jira: Administration → System → WebHooks. Events: issue created, updated and deleted; worklog; comment; sprint started and closed. Optionally limit it with JQL, for example project in (…).',
};

export const WEBHOOK_RUNBOOK = 'docs/live-connectors.md → “Jira webhooks”';

export function webhookRegisterNote(toolId, toolName) {
  return WEBHOOK_REGISTER_NOTES[toolId] ?? `Register this URL as a webhook in ${toolName ?? 'the tool'}.`;
}

/** "Last event 5 min ago" / "No events yet" for the webhook's last authentic event. */
export function lastEventText(lastEventAt, now = Date.now()) {
  if (!lastEventAt) {
    return 'No events yet';
  }

  const minutes = Math.max(0, Math.floor((now - new Date(lastEventAt).getTime()) / 60_000));

  if (minutes < 1) {
    return 'Last event just now';
  }

  if (minutes < 60) {
    return `Last event ${minutes} min ago`;
  }

  const hours = Math.floor(minutes / 60);

  if (hours < 24) {
    return `Last event ${hours} h ago`;
  }

  const days = Math.floor(hours / 24);

  return `Last event ${days} ${days === 1 ? 'day' : 'days'} ago`;
}
