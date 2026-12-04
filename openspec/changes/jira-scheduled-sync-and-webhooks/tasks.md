# Tasks: scheduled live sync and Jira webhooks

Coding rules are those of `pulse-v2-live-connectors` design decision 0:
- `JsonObject` / `JsonArray` only, with no POJOs, DTOs or records
- SQL only in `BaseRepository` subclasses
- nothing blocking the event loop (`executeBlocking` for HMAC and secret decryption)
- `ctx.fail` to the central `FailureHandler`
- still only two verticle classes
- Allman braces

**Order:**
- Phase A (groups 1–3) ships and is useful alone.
- Phase B (groups 4–7) builds on it.
- Track 1 owns every group except 5 and 7.2, which are Track 3's.
- Track 1 lands 1.1 and 4.1 first as the day-1 contract (design decision 8).

## 1. Trigger and full read in the sync path (Track 1)

- [x] 1.1 Add migration `V191__live_sync_triggers_and_webhooks.sql` in `backend/src/main/resources/db/migrations/` (additive):
  - `sync_log.trigger`: default `manual`, with a check on `manual|hourly|nightly|webhook`
  - `integration_connections` columns: `webhook_secret_ciphertext`, `webhook_secret_iv`, `webhook_secret_last4`, `webhook_last_event_at`
  - table `webhook_events`: `UNIQUE (tool, event_id)`, an index on `(tool, received_at DESC)`, and no body column

  Verify: `MigrationRunnerTest` and `check-migration-versions.sh` pass, and existing `sync_log` rows read `manual`.
- [x] 1.2 Extend `SyncLogRepository.start` and `LiveSyncService.run`:
  - add a `trigger` argument and a `full` flag
  - `full` calls `fetchPages(ctx, null, sink)` and still passes the stored cursor as `from` to `SyncStateRepository.succeed` (design decision 1)
  - Sync now passes `manual, false`

  Verify:
  - The existing `LiveSyncService` and contract tests pass unchanged.
  - New tests show a `full` run reads from no cursor, ends with the new greatest cursor, and leaves the cursor unchanged on failure.
  - The sync log row carries the trigger.
- [x] 1.3 Add `LiveSyncDriver.sync(tool, trigger, full)` in `platform/live`:
  - the sync mode and trigger table
  - `live.autoSync`
  - 409 `sync_running` mapped to `skipped`, and `not_connected` to `not_connected`
  - outcomes resolved as `JsonObject`

  Verify: unit tests cover every cell of the design decision 1 table, `live.autoSync=false`, a locked tool and a disconnected tool.
- [x] 1.4 Return `trigger` in `GET /api/v1/integrations/sync-log` and show it in the sync log table of `IntegrationsView.vue`.

  Verify:
  - `IntegrationsRoutesTest` asserts the field.
  - The admin-screens Playwright spec sees "Manual" on a Sync now row.

## 2. Hourly poll and nightly reconcile jobs (Track 1)

- [x] 2.1 Register `live.hourly-poll` (`5 * * * *`) and `live.nightly-reconcile` (`0 1 * * *`, full) in `PlatformJobs`:
  - each runs the driver sequentially over the connected live tools
  - each resolves `{tools: [{tool, outcome, total, syncLogId}]}`
  - each fails only on its own errors (design decision 2)

  Verify: a `JobRunner` test with a mock Jira (the contract test mock server) shows:
  - an hourly run ingests from the cursor and writes a `sync_log` row with trigger `hourly`
  - a nightly run re-reads all issues with no duplicates and writes trigger `nightly`
  - a Jira 401 leaves the job run `succeeded`, with Jira `failed` in its counts and the tile `sync_failed`
  - a `nightly`-mode tool is `not_due` in the hourly run
  - seeded tools are never listed
- [x] 2.2 Overlap and Action center:
  - an hourly run during a held Jira lock reports Jira `skipped` and leaves `sync_state` untouched
  - a failed scheduled sync yields exactly one High Action center item (the tile item, no job item)

  Verify: tests in `IntegrationHealthProviderTest` and the driver tests.
- [x] 2.3 Configuration and docs:
  - `live.autoSync` (default true), and `jobs.schedules.live.*` overrides, in the config reference
  - a "Sync modes" section in `docs/live-connectors.md`: what each mode does and when the jobs run
  - in `docs/demo.md`, "set `live.autoSync=false` to freeze numbers"

  Verify: the documented config keys exist in code, which `grep` confirms.

## 3. Sync mode on the Integrations screen (Track 1)

- [x] 3.1 Replace the "stored setting" wording in `SettingsModal.vue` and `presentation.js` with what each mode does for a live tool. Seeded tools keep a note that their mode is stored only.

  Verify:
  - The admin-screens Playwright spec checks the help text for Jira and for Slack.
  - `npm run lint` and the unit tests pass.

## 4. Webhook platform (Track 1)

- [x] 4.1 Add the `WebhookCapable` interface (`webhookEvent(headers, body)`, `signatureHeader()`) in `platform/live`, plus a `WebhookEventRepository` (insert-or-duplicate, last event time, 30-day purge hook).

  Verify: repository tests show that a duplicate `(tool, event_id)` returns `duplicate` and that the purge removes rows older than 30 days.
- [x] 4.2 Add the webhook secret service and routes:
  - generate and regenerate 32 random bytes with `SecretBox`
  - `POST /api/v1/integrations/:tool/webhook-secret`, Admin only and recorded in the credential activity log, answering `{url, last4}` once from `http.publicBaseUrl`
  - a `webhook` block on the tile detail with no full URL

  Verify:
  - route tests cover Admin vs non-Admin (403), a missing `PULSE_SECRET_KEY` refusal, the URL shown once, and the audit row
  - the secret never appears in the JSON of later GETs
- [x] 4.3 Add the public route `POST /api/v1/webhooks/:tool/:token`:
  - mounted before the session guard in `HttpServerVerticle`
  - the per-IP `RateLimiter` (`webhooks`, 120/min) and a 2 MB streaming body cap
  - 404 for a tool that is not webhook-capable
  - the HMAC-SHA256 check when the connector's signature header is present, otherwise the constant-time token check, both in `executeBlocking`
  - 401 on failure, with no logging of the body and the token redacted from access logs
  - record the event as `queued`, `ignored` or `duplicate` per the driver's mode rule, update the last event time, and publish `live.sync.requested` when `queued`

  Verify: route tests with a fake `WebhookCapable` connector cover:
  - wrong token, bad signature, valid token, valid signature
  - a duplicate delivery
  - the `hourly` mode giving `ignored`, and `live.autoSync=false` giving `ignored`
  - 429 after the limit, 413 over the cap
  - no event row for a refused request
- [x] 4.4 Debounce in `SchedulerVerticle`:
  - consume `live.sync.requested`
  - one timer per tool (`live.webhookDebounceMs`, default 30 s)
  - one follow-up run if requested during a run
  - then `driver.sync(tool, "webhook", false)`

  Verify:
  - a test publishes 20 requests from two HTTP-verticle contexts within the window and observes exactly one `sync_log` row with trigger `webhook`
  - a request during a running sync causes exactly one follow-up run
- [x] 4.5 Add `webhook_events` to the retention purge in `PlatformJobs` (30 days).

  Verify: the retention purge test covers it.

## 5. Jira webhook capability (Track 3)

- [x] 5.1 `JiraConnector implements WebhookCapable`:
  - **event id:** the `X-Atlassian-Webhook-Identifier` header, otherwise the SHA-256 of `webhookEvent|timestamp|issue.id|changelog.id|worklog.id|comment.id`
  - **type:** `webhookEvent`
  - **signature header:** `X-Hub-Signature`
  - no fetch or mapping change

  Verify: `JiraConnectorTest` cases built from sanitized webhook fixtures in `live-fixtures/jira-webhooks/` (issue updated, worklog created, comment created, sprint started, issue deleted) yield stable ids. The same delivery yields the same id, and two different changes yield different ids.
- [ ] 5.2 Record one real webhook delivery from the internal Jira into a fixture, sanitized: no real names, emails, hours or hosts. Note the Jira version and whether `X-Hub-Signature` was sent in `docs/live-connectors.md`.

  Verify: the fixture parses in 5.1's test, and the doc line answers design.md's first open question.

## 6. Webhook settings on the Integrations screen (Track 1)

- [ ] 6.1 Add the `SettingsModal.vue` webhook panel for tools whose tile reports `webhook.supported`:
  - Generate / Regenerate
  - a copy-once URL
  - masked last 4 characters
  - "last event N min ago" / "no events yet"
  - the "Register in Jira" note with a runbook link
  - hidden from non-Admins

  Verify: the admin-screens Playwright spec covers generate, copy-once and the masked view on reopen. A seeded tile shows no panel.
- [ ] 6.2 Add a "Jira webhooks" runbook in `docs/live-connectors.md`:
  - set `http.publicBaseUrl`
  - generate the secret
  - register it in Jira (Administration → System → WebHooks; events: issue created/updated/deleted, worklog, comment, sprint started/closed; optional JQL `project in (...)`)
  - what "last event" means
  - how to rotate

  Verify: a dry run of the steps against the internal Jira by the doc's author is noted in the PR.

## 7. End-to-end checks

- [ ] 7.1 (Track 1) Run a backend integration test: mock Jira plus a real webhook POST leads to the event recorded, a debounced sync, the changed issue visible in `GET /api/v1/work/items`, and the tile "synced just now".

  Verify: the test passes with `PULSE_REQUIRE_DB` set.
- [ ] 7.2 (Track 3) Run a Playwright live flow `frontend/e2e/live-flows/jira-webhook.spec.js`: connect Jira to the mock server, generate the webhook secret, POST a fixture event to the URL, and see the Work items screen show the change and the sync log show "Webhook".

  Verify: the spec passes in CI.
- [ ] 7.3 (Track 1) Run a manual live smoke test against the internal Jira:
  - register the webhook and edit a test issue; the change appears in Pulse within about a minute
  - disable the webhook in Jira, edit again; the next hourly poll picks it up
  - record the outcome, without live data, in the PR

  Verify: a PR comment with timings.

## Workflow follow-up

- At archive, update the Purpose line of `openspec/specs/platform/jobs-scheduler/spec.md` ("no inbound webhooks") by hand. Deltas do not carry Purpose.
- Archive after both phases are accepted. If Phase B is delayed, archive Phase A by splitting the change rather than leaving it open.
