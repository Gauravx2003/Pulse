# Design

## Context

See proposal.md (Why) for the motivation. The pieces that already exist, and that this change builds on:

- **`LiveSyncService.run(connector, triggeredBy)`** (`backend/src/main/java/com/pulse/platform/live/`). This is the whole Sync now run, and it knows no tool:
  - a per-tool lock in `sync_state` (409 `sync_running` when held; a stale lock is reclaimed after 15 min, and each page refreshes the lock)
  - a `sync_log` entry
  - pages ingested through `IngestService`, one transaction each
  - the cursor advanced only on success
  - the CalcService invalidation
  - a failed run *resolves* with a `failed` log row and sets the tile to `sync_failed`; it only fails for 409 or an unexpected error
- **The scheduler** (`platform/jobs`):
  - Modules declare `JobSpec`s (five-field cron, company time zone, overridable through `jobs.schedules.<name>`).
  - `SchedulerVerticle` is the single instance that ticks them.
  - `JobRunner` writes `job_runs`, skips overlapping runs, and retries a *failed* run with backoff (3 attempts).
  - A run that fails after its retries becomes a High Action center item through `IntegrationHealthProvider`.
- **The sync mode.** `integration_settings.sync_mode` holds `webhooks_hourly` (default), `hourly` or `nightly`. It is saved and shown in Settings, but nothing reads it yet.
- **The Jira connector.** `JiraConnector.fetchPages(ctx, since, sink)`:
  - With `since == null` it reads every issue of the configured projects.
  - Otherwise it reads from one minute before the cursor.
  - 50 issues per page with a 1.5 s pause between pages; a full read of the internal instance takes minutes.
  - The cursor is the greatest `updated` value seen.
- **Public routes.** `ShellRoutes.mountPublic` shows how a route is mounted before the session guard. `RateLimiter.perIp(...)` already exists.
- **Target Jira.** The internal **Jira Server / Data Center** at `http://172.16.10.6:8080`, on the same LAN as Pulse. Webhooks therefore need no public internet URL. Jira only has to reach Pulse's LAN address.

## Goals / Non-Goals

**Goals:**
- Live data stays fresh with no Admin click:
  - within a minute or two of a Jira change when webhooks work
  - within an hour when they don't
  - fully consistent after the nightly run
- The sync path stays as it is. Every trigger goes through `LiveSyncService`, so locking, the cursor, partial-failure handling, the sync log and cache invalidation behave the same as Sync now.
- The webhook receiver is generic. GitHub, TFS or Slack can later add webhooks by implementing one optional connector capability, with no platform change.
- The coding standards from pulse-v2-live-connectors design.md decision 0 bind every task: `JsonObject`/`JsonArray` only, SQL only in `BaseRepository` subclasses, no blocking on the event loop, `ctx.fail` to the `FailureHandler`, Allman braces, and still only two verticle classes.

**Non-Goals:**
- Processing webhook payloads into rows (decision 4).
- Removing deleted Jira issues.
- Registering webhooks in Jira through its API.
- Webhook support for any connector but Jira.

## Decisions

### 1. One driver for every trigger

The platform gets a `LiveSyncDriver` service (in `platform/live`). Its single entry point is `sync(tool, trigger, full)`, where `trigger` is `manual | hourly | nightly | webhook`:

1. Looks up the `LiveConnector` in the registry.
2. For automatic triggers only:
   - It checks the `live.autoSync` config (default `true`).
   - It reads `sync_mode` and decides whether this trigger applies to the mode (table below).
   - If either check fails, it resolves `{tool, outcome: "not_due"}` and starts no run.
3. Calls `LiveSyncService.run(connector, triggeredBy, trigger, full)`.
4. Maps a 409 `sync_running` to `{outcome: "skipped"}` and a 409 `not_connected` to `{outcome: "not_connected"}`. Any other failure propagates.

| Trigger | `webhooks_hourly` | `hourly` | `nightly` |
|---|---|---|---|
| `webhook` | runs | ignored | ignored |
| `hourly` | runs | runs | not due |
| `nightly` (full) | runs | runs | runs |
| `manual` | runs | runs | runs |

**Changes to `LiveSyncService.run`:**
- **Trigger.** It takes a `trigger` and writes it to `sync_log.trigger`. Sync now passes `manual`, so Sync now behaves exactly as before.
- **Full read.** It takes a `full` flag. With `full` it calls `fetchPages(ctx, null, sink)` but still passes the *stored* cursor as the `from` of `SyncStateRepository.succeed`. The compare-and-set therefore still guards against a concurrent cursor change, and the cursor becomes the full read's greatest `updated`. A full read sees every issue, so that value is never older than the stored one.

*Alternative rejected:* clearing the cursor before the nightly run, as the "reset cursor" admin action does. A failed nightly run would then leave no cursor, and the next hourly poll would turn into a second full read.

### 2. Two platform jobs that iterate over connected live tools

`PlatformJobs` registers two jobs:
- `live.hourly-poll`: cron `5 * * * *`. Minute 5 keeps it off the top of the hour, where the digest and other jobs fire.
- `live.nightly-reconcile`: cron `0 1 * * *`, before the 02:30 retention purge.

**How a run works**
- Each run lists the connected live tools and calls the driver **sequentially**, one tool after another. Running them sequentially keeps the load on Jira and the database predictable.
- It resolves `{tools: [{tool, outcome, total, syncLogId}]}` into the `job_runs` counts.

**The job fails only when the job itself breaks** (the registry lookup or a database error), never because a tool's sync failed. Reasons:
- A failed tool sync already makes the tile `sync_failed`, which is a High Action center item. Failing the job as well would add a second item for the same failure (spec "Scheduled sync failures surface once").
- `JobRunner` would also retry within minutes. That is pointless for a 401, and the next hourly run is the natural retry anyway.

**Overlap**
- `JobRunner`'s one-running-row rule stops two hourly runs from overlapping.
- The per-tool lock stops an hourly poll from colliding with a running nightly read or a Sync now. The colliding tool is reported `skipped`.

*Alternative rejected:* one job per tool, registered by each connector. That puts scheduling in connector code and multiplies `job_runs` rows. The tool list is data (connected tools), not code.

### 3. Webhook endpoint: generic route, connector-specific checks

**Route.** `POST /api/v1/webhooks/:tool/:token`, mounted in `HttpServerVerticle` before `AuthRoutes` (the session guard), the way `ShellRoutes.mountPublic` is. In front of the handler, in this order:
1. `RateLimiter.perIp(vertx, "webhooks", 120, 60, trustProxy)`.
2. A body handler capped at 2 MB.

**Optional connector capability** (a new interface in `platform/live`, implemented by `JiraConnector`):

```java
public interface WebhookCapable
{
    /** {eventId, type} for an authentic request body; type is the tool's event name. */
    JsonObject webhookEvent(JsonObject headers, Buffer body);

    /** Header carrying an HMAC-SHA256 signature of the body, or null when the tool sends none. */
    String signatureHeader();
}
```

**Handler steps**
1. If the tool is not registered, or is not `WebhookCapable`: 404.
2. Load the tool's webhook secret.
   - It is generated by Pulse (32 random bytes, base64url).
   - It is stored with `SecretBox` in new `integration_connections` columns: `webhook_secret_ciphertext`, `webhook_secret_iv`, `webhook_secret_last4`, `webhook_last_event_at`.
   - No secret, or one that cannot be decrypted: 401.
3. Verify the request (spec "Webhook authenticity"):
   - **If the signature header is present:** recompute `sha256=HMAC(secret, rawBody)` and compare in constant time. A mismatch is 401, even when the token is right.
   - **Otherwise:** compare the path token with the secret in constant time.
   - Decryption and HMAC run in `executeBlocking`.
4. Call `webhookEvent` (in `executeBlocking`; the payload is parsed only after the request is authenticated):
   - **Jira `eventId`:** the `X-Atlassian-Webhook-Identifier` header when present. Otherwise the SHA-256 of `webhookEvent | timestamp | issue.id | changelog.id | worklog.id | comment.id`; Jira Server does not always send an identifier header.
   - **Jira `type`:** the `webhookEvent` field.
5. Insert into `webhook_events (tool, event_id, type, received_at, handling)`, unique on `(tool, event_id)`.
   - If the insert conflicts: `duplicate`, answer 200.
   - Otherwise set `handling` from the driver's mode rule: `queued` when this tool's mode and `live.autoSync` allow webhooks, `ignored` otherwise.
6. Update `webhook_last_event_at`. For `queued`, publish `live.sync.requested {tool}` on the event bus.
7. Answer 200 with `{handling}`.

**Logging.** The body is never logged. The URL token is redacted from access logs, the same way as `Authorization`.

### 4. An event triggers a pull. It is never processed as data.

A webhook only *requests* a sync, and the sync reads from Jira through `GuardedHttp`, exactly as Sync now does. Reasons:
- **One mapping path.** `JiraMapper` and `IngestService` stay the only path, so webhook data and polled data can never disagree.
- **A forged request can't inject rows.** Even with a stolen token, the worst case is extra reads from Jira, which the debounce and the rate limit bound.
- **Incomplete payloads don't matter.** Jira Server payloads vary by version and event type, and worklog and comment events don't carry the full issue.

*Cost:* each burst of events re-reads the issues updated since the cursor. That is a few pages, not a full read.

*Alternative rejected:* fetching only the issue named in the event (`GET /rest/api/2/issue/{key}`). It needs a second fetch path in the connector, and sprint and worklog events don't name one issue.

### 5. Debounce in the scheduler verticle through the event bus

**What the scheduler does with `live.sync.requested`**
- `SchedulerVerticle` (one instance) consumes `live.sync.requested`.
- Per tool it keeps one timer of `live.webhookDebounceMs` (default 30 s). The first request starts the timer; later requests within the window are absorbed. This is verticle-local state in the single scheduler instance, so it does not break the "no mutable per-instance state" rule for HTTP verticles.
- When the timer fires, it calls `driver.sync(tool, "webhook", false)`, which writes `sync_log` with trigger `webhook`.

**When a request arrives during a run**
- If a request arrives while that tool's run is in progress, one follow-up run is flagged.
- The flagged run starts after the current run ends, so a change made during a run is picked up promptly.

**Restarts.** A request lost in a restart is harmless: its `webhook_events` row is still there, and the next hourly poll covers it.

*Alternatives rejected:*
- **Running the sync in the HTTP handler.** It would hold the request open for minutes, run on whichever HTTP instance received it, and let a burst start parallel attempts.
- **A per-minute "drain" job.** It would write 1,440 `job_runs` rows a day and add up to a minute of latency.

### 6. Migration V191 (platform range V190–V199, additive)

- **`sync_log`:** adds `trigger text NOT NULL DEFAULT 'manual' CHECK (trigger IN ('manual','hourly','nightly','webhook'))`. Existing rows read as `manual`, which is true.
- **`integration_connections`:** adds the four webhook columns of decision 3.
- **New table `webhook_events`:**
  - Columns: `id uuid`, `tool`, `event_id`, `type`, `received_at`, `handling` (`queued|ignored|duplicate`). There is no body column.
  - Constraints: `UNIQUE (tool, event_id)`, plus an index on `(tool, received_at DESC)`.
- **Retention:** the existing `PlatformJobs` purge deletes `webhook_events` older than 30 days. The rows hold no personal data, only ids and types.

### 7. Integrations API and screen

**Routes**
- `POST /api/v1/integrations/:tool/webhook-secret` (Admin, audited in the credential activity log):
  - generates a new secret or replaces the existing one
  - answers once with `{url, last4}`, where `url = <public base URL>/api/v1/webhooks/<tool>/<token>`
- `GET /api/v1/integrations/:tool` (the tile detail): adds `webhook: {supported, configured, last4, lastEventAt, url: null}`.
  - The full URL is never returned again.
  - The base URL comes from a new config value, `http.publicBaseUrl`, because Pulse cannot know which LAN address Jira can reach.

**Screen**
- `SettingsModal.vue` shows the webhook panel only when the tool reports `supported`:
  - Generate / Regenerate
  - a copy-once URL
  - masked last 4 characters
  - "last event N min ago"
  - a short "Register in Jira: Administration → System → WebHooks, events: issue created/updated/deleted, worklog, comment, sprint" note with a link to the runbook
- The sync mode help text changes from "stored setting" to what each mode does for live tools.

### 8. Ownership across tracks (same split as pulse-v2-live-connectors decision 9)

| Track | Owns in this change |
|---|---|
| 1 | `backend/src/` platform: driver, `LiveSyncService` trigger and full read, jobs, webhook route, `webhook_events`, V191, scheduler debounce. Integrations backend and frontend. Docs. |
| 3 | `JiraConnector implements WebhookCapable` (event id, type, signature header) with fixtures, and the end-to-end Playwright flow. |
| 2 | Nothing new; it reviews that `trigger` and `full` don't change figures. |

**Contract freeze, day 1:** Track 1 lands the `WebhookCapable` interface and the V191 columns first.

## Risks / Trade-offs

- **[Automatic syncs change demo numbers mid-demo]** → `live.autoSync=false` freezes them; `docs/demo.md` says so.
- **[The nightly full read is long (minutes) and loads Jira]**
  - → It runs at 01:00, with the existing page size and pause.
  - → Each page refreshes the lock, so the 15 min stale-lock rule doesn't reclaim it mid-run.
  - → A Sync now during it gets 409 as usual.
- **[The Jira Server version may not support webhook secrets (no `X-Hub-Signature`)]**
  - → The URL token alone authenticates. It travels in clear over `http` on the LAN, like the Basic auth password already does.
  - → Decision 4 bounds the damage of a leaked token to extra reads.
  - → Regenerate rotates it.
- **[Jira cannot reach Pulse]** (firewall, or Pulse on a laptop with a changing IP) → Webhooks silently never arrive. "Last event N min ago" makes this visible, and the hourly poll keeps data at most an hour old.
- **[Stale webhook URL after Pulse moves host]** → `http.publicBaseUrl` plus regenerating gives a new URL. The runbook covers re-registering it in Jira.
- **[A burst of webhooks during a nightly read]** → The debounced run waits for the lock (it is skipped and then re-requested, per decision 5) and reads only from the new cursor.
- **[Deleted Jira issues stay in Pulse]** → Accepted and unchanged from today. It is listed in the proposal's out of scope.

## Migration Plan

1. Deploy V191. It is additive, and existing `sync_log` rows default to `manual`.
2. The jobs start automatically for connected tools. For the demo environment, set `live.autoSync=false` before deploying if numbers must stay fixed.
3. Set `http.publicBaseUrl` to the LAN URL Jira can reach. An Admin generates the Jira webhook secret, and a Jira administrator registers the URL in Jira.
4. **Rollback:** redeploy the previous build. The new columns and table go unused, and the Jira webhook can be disabled in Jira.

At archive, also update the Purpose of `openspec/specs/platform/jobs-scheduler/spec.md`, which still says "no inbound webhooks". Purpose lines are not carried by deltas.

## Open Questions

- Which Jira Server / Data Center version does the internal instance run, and does it send `X-Hub-Signature` when a webhook secret is set? This doesn't change the design: decision 3 handles both cases.
- Who on the Jira side has administrator rights to register the webhook, and on which LAN address will Pulse run for the demo?
- Should GitHub (after its connector lands) get webhooks next with the same capability? That would be a separate change.
