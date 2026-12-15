# Pulse High-Level Design: End-to-End Data Flow, Repository Structure, and Vert.x Architecture

This document explains the end-to-end architecture of Pulse as implemented in this repository: how data enters from external engineering tools, CSV uploads, and in-app workflows; how it flows through PostgreSQL, the calculation engine, Vert.x HTTP routes, and Vue 3 views; why the repository is structured for conflict-free parallel development; and the exact Vert.x deployment, concurrency, and EventBus design decisions.

---

## 1. System Architecture & End-to-End Data Flow (HLD)

Pulse is a modular monolith built on **Eclipse Vert.x 4.5.36** (Java 21), **PostgreSQL 16** (via reactive `vertx-pg-client` `PgPool`), and a **Vue 3** single-page application (`frontend/`). Every domain boundary passes `JsonObject` / `JsonArray` payloads rather than POJO/DTO or ORM entity classes, and all authorization, calculation, ingestion, and error rendering converge on single platform enforcement points.

### 1.1 Ingestion Sources & Write Paths

Data enters PostgreSQL through five distinct paths:

#### A. Live Jira Server / Data Center (`JiraConnector` + `JiraMapper`)
1. **Triggers (`LiveSyncDriver`):**
   - **Manual ("Sync now"):** `POST /api/v1/integrations/jira/sync` (or `/tools/jira/sync`) in `IntegrationsRoutes.liveSyncNow` -> `IntegrationsService.liveSyncNow` -> `LiveSyncService.run(connector, userId, "manual", full)`.
   - **Scheduled Poll / Reconcile:** `PlatformJobs.LIVE_HOURLY_POLL` (`5 * * * *`, incremental) and `PlatformJobs.LIVE_NIGHTLY_RECONCILE` (`0 1 * * *`, `full = true`) in `SchedulerVerticle` -> `LiveSyncDriver.syncConnected`.
   - **Webhooks (`WebhookCapable`):** Jira posts to public route `POST /api/v1/webhooks/jira/:token` (`WebhookRoutes.receive`, mounted before `SessionHandler`). `WebhookRoutes` checks rate limits (`120/min` per IP) and body size (`2 MiB`), opens the encrypted webhook secret via `WebhookSecrets.secret("jira")`, verifies constant-time HMAC-SHA256 (`sha256=<hex>`) or token match via `vertx.executeBlocking`, parses `{eventId, type}` via `JiraConnector.webhookEvent`, records `(tool, eventId)` in `webhook_events` (`WebhookEventRepository.record`), and publishes `{"tool": "jira"}` to EventBus address `WebhookRoutes.SYNC_REQUESTED` (`"live.sync.requested"`). `SchedulerVerticle` consumes it through `WebhookDebouncer` (default `30_000 ms` window), coalescing bursts into one `LiveSyncDriver.sync("jira", "webhook", false)` call.
2. **Fetch & Guarded HTTP (`LiveSyncService.read` -> `JiraConnector.fetchPages`):**
   - `LiveSyncService` acquires a DB-backed per-tool lock (`SyncStateRepository.lock("jira", STALE_LOCK_SECONDS = 900)`), opens a `sync_log` row, decrypts the credential via `ConnectionStore.secret("jira")` -> `SecretBox.open(...)` (AES-256-GCM in `executeBlocking`), and builds `GuardedHttp` (`GuardedHttp.create`, loading any custom CA PEM via `TlsTrust.load` off the event loop).
   - `JiraConnector.fetchPages` fetches Scrum board sprints (`/rest/agile/1.0/board/.../sprint` via `boardSprints`), project versions (`/rest/api/2/project/{key}/versions` via `projectVersions`), and pages `/rest/api/2/search?jql=...&maxResults=50&expand=changelog` (`PAGE_SIZE = 50`, `PAGE_PAUSE_MS = 1500`) plus `/rest/api/2/field` for custom field IDs (`field_id`).
   - `JiraMapper` normalizes each page into batches of `sprints`, `releases`, `issues`, `bugs`, `support_tickets`, `issue_events`, `worklogs`, and `issue_work_intervals`, resolving every user seen via `ctx.accounts().resolve("jira", ...)` (`SqlExternalAccountService`, populating `external_accounts` for read-time person matching).
3. **Idempotent Persistence & Post-Sync Actions:**
   - Each page invokes the `sink` callback -> `LiveSyncService.ingest` -> `IngestService.ingest(batch)` inside a single `SqlExecutor.inTransaction` per page, advancing `sync_state.full_cursor` on resumable full reads (`SyncStateRepository.progress`).
   - On completion, `LiveSyncService` advances `sync_state.cursor` (`SyncStateRepository.succeed`), calls `CalcService.publish(vertx, topics)` on `"calc.invalidate"` (`CalcService.ALL` + touched table names), and publishes `{"tool": "jira", "trigger": ...}` on `LiveSyncService.SYNC_SUCCEEDED` (`"live.sync.succeeded"`).
   - `SchedulerVerticle` consumes `SYNC_SUCCEEDED` and runs `JobSpec`s declaring `.alsoAfterSync("jira")`: `WorkModule`'s `work.jira-hygiene-refresh` (`HygieneRefresh.run()`), which reads issues/events/calendars/rules in parallel via `Future.all`, executes `JiraHygiene.detect` in `vertx.executeBlocking`, upserts `issue_slippage` & `jira_violations`, and publishes `JiraHygiene.TOPIC` (`"work.hygiene"`).

#### B. Live Microsoft TFS / Azure DevOps Server (`TfsConnector` + `TfsReader` + `TfsBuildReader`)
1. **Triggers (`LiveSyncDriver`):**
   - `TfsConnector.defaultSyncMode()` returns `LiveSyncDriver.QUARTER_HOURLY_MODE` (`"quarter_hourly"`, because TFS sends no webhooks to Pulse).
   - `PlatformJobs.LIVE_QUARTER_HOURLY_POLL` (`*/15 * * * *`) triggers `LiveSyncDriver.syncConnected("quarter_hourly", false)`, alongside `LIVE_NIGHTLY_RECONCILE` (`0 1 * * *`) and manual Sync now.
2. **Fetch & Attribution (`TfsConnector.fetchPages` -> `TfsReader` / `TfsBuildReader`):**
   - `TfsConnector.url` pins every call to `api-version=6.0` (or `6.0-preview` for `/_apis/connectionData` and `/_apis/policy/evaluations`) and sends Basic PAT auth (`base64(":" + pat)`) through `GuardedHttp`. `TfsConnector.withoutNulls` strips explicit JSON `null` members returned by TFS so Vert.x `JsonObject` defaults apply cleanly.
   - `TfsReader.read` fetches project repositories, collects PRs within the cursor/backfill window (`FULL_READ_DAYS = 90`, `MAX_BACKFILL_DAYS = 395`), and processes each PR oldest-first (`PAUSE_MS = 500`): PR detail, threads (`pr_reviews`, `pr_comments`), iterations/changes, `Build` policy evaluations, build timelines/failed tests (`TfsBuildReader`, classifying failures via `BuildFailureClassifier` into `build_runs`, `build_failed_steps`, `build_failed_tests`), and PR diff sizing (`PrSizer` + `LineDiff`, skipped if `size_commit_id` matches).
   - It then ingests repository `commit_days`, nightly/CI `build_runs` on shared branches (`TfsBuildReader.nightly`), and resolves identities/commit authors via `TfsConnector.resolveAccounts` into `external_accounts` (`tfs` and `tfs-git`).
   - Additionally, `TfsConnector.query(ctx, "commitRange", params)` serves on-demand read-only queries (`LiveQueryService` via `ModuleContext.liveQueries()`) without writing to the DB.

#### C. GitHub (Current Repository State: Seeded Live-Compatible Schema & Planned Connector)
- **Important architectural reality in this codebase:** `backend/modules/connectors/ConnectorsModule.java` currently registers **only** `JiraConnector` and `TfsConnector`, with an explicit comment: `// task 26.5 adds the GitHub connector here`. There is no `backend/modules/connectors/github/` package implemented in the repo yet.
- **How GitHub data flows today:**
  - `PullRequestSeedMappers` (`backend/modules/pull_requests/PullRequestSeedMappers.java`) registers `SeedMapper`s for `tool = "gh"` that read `seed/extracted/pull_requests.json` (`src = "GitHub"`) and emit normalized batches into `pull_requests` (`tool = 'GitHub'`), `pr_reviews`, and `pr_comments` via `SeedConnector` -> `IngestService` at startup (when `PULSE_DEMO_SEED=true`) or on seeded **Sync now** (`SyncService.run`).
  - `IntegrationCatalogue` (`backend/modules/integrations/IntegrationCatalogue.java`) loads the `"gh"` tile metadata and auth methods from `seed/extracted/integrations.json` and `integration_auth_methods.json`.
  - All platform abstractions (`ConnectorPort`, `LiveConnector`, `LiveConnectorRegistry`, `ExternalAccountService`, `V190__live_connectors.sql`) already support `github` (`tool = "gh"`, `source = "github"`) so adding `GitHubConnector` later requires changes only inside `backend/modules/connectors/github/` and `ConnectorsModule.start`.

#### D. HR CSV Uploads (`ImportsRoutes` -> `ImportService` Check → Commit → Undo Pipeline)
1. **Upload & Check (`POST /api/v1/imports/:type/check`):**
   - `BodyLimits` enforces a 5 MB upload ceiling on `multipart/form-data` and `text/csv` requests (vs. 1 MB default).
   - `ImportService.check` authorizes the user against `ImportType.permissions()`, offloads `CsvParser.parse`, `CsvValidator.validate`, and SHA-256 hashing to a worker thread via `vertx.executeBlocking(..., false)`, runs `ImportType.check(...)` (e.g., `UsersImportType` in `backend/modules/users/`, `AttendanceImportType` in `backend/modules/attendance/`, `HolidaysImportType` / `OkrsImportType` in `backend/modules/imports/types/`), and persists staging rows + a 12-row preview in `import_checks` (`ImportCheckRepository`).
2. **Commit (`POST /api/v1/imports/:type/commit`):**
   - `ImportService.commit` runs inside `sql.inTransaction`: acquires a per-type advisory lock (`ImportLogRepository.lockType(type.id())`), verifies idempotency by `checkId`, executes `ImportType.commit(...)` (updating `users`, `people`, `reporting_lines`, `attendance`, `holidays`, or `okrs`), writes `import_log` (`ImportLogRepository`) and row-level rollback snapshots to `import_before_images` (`BeforeImageRepository`), deletes the staging `import_checks` row, and writes an `import.committed` entry via `AuditService.record(tx, ...)` (plus manager notifications in `AttendanceImportType` via `NotificationService.notify(tx, ...)`).
   - On commit success, `ImportService` publishes `{"type": type.id(), "importId": ...}` to EventBus `ImportService.COMMITTED_ADDRESS` (`"pulse.imports.committed"`). The shared `CalcCache` (listening once, registered by `Main`) consumes it and invalidates `imports.<type>` (or `CalcService.ALL` for `"users"`, because user rosters and joining dates affect every person's external account links and capacity).
3. **Undo (`POST /api/v1/imports/:importId/undo`):**
   - Within 24 hours, `ImportService.undo` checks optimistic version conflicts against current target rows (`refuseOnConflicts`), restores `before_data` in reverse order, audits `import.undone`, and publishes `ImportService.UNDONE_ADDRESS` (`"pulse.imports.undone"`).

#### E. In-App Workflows (e.g., Effort Confirmation, Hygiene Review, Nudges, 360° Reviews, Appraisals)
- Example: Manager confirming an extra-mile item (`POST /api/v1/effort/items/:id/decide` -> `EffortRoutes` -> `EffortService.decide`):
  1. **Security & Validation Pipeline:** `SessionHandler` validates `pulse_session` cookie + `X-CSRF-Token` header; `PolicyService.requires("effort.confirm")` checks RBAC; `BodySchema` validates JSON fields and types; `ExpectedVersion.of` reads `version` / `If-Match`.
  2. **Visibility & Separation of Duties:** `policy.scope(user, PolicyService.DOMAIN_PERSON)` resolves visible `person_id`s; `policy.refuseSelf(user, AuditEvents.EFFORT_CONFIRM, personId, null, request)` blocks self-confirmation (`422 self_action_refused`) and writes an `outcome = 'refused'` audit row *outside* the main transaction so the refusal persists.
  3. **Atomic Write + Audit + Notification:** `ctx.sql().inTransaction(tx -> ...)` locks the row (`ExtraItemRepository.lockVisible`), runs optimistic-lock update (`BaseRepository.updateVersioned` -> `409 version_conflict` on stale `version`), records `AuditService.record(tx, ...)` in `audit_log` in the same transaction, and (for workflows with alerts, such as `HygieneService` / `NudgeService` / `AttendanceImportType` / `TrainingLifecycle`) dispatches `ctx.notifications().notify(tx, NotificationTriggers.*)` into `notifications`.
  4. **Cache Invalidation:** On transaction success, `EffortService.changed()` calls `ctx.calc().invalidate(EffortFormulas.EXTRA_ITEMS)` locally and `CalcService.publish(ctx.vertx(), EffortFormulas.EXTRA_ITEMS)` on `"calc.invalidate"` so the shared `CalcCache` (and any private cache a test builds) drops dependent `core.culture` / `work.effort*` entries.

---

### 1.2 ASCII Data-Flow Diagram — Ingestion Path

```text
+-------------------+   +-------------------+   +-------------------+   +-------------------+
|   Jira Server     |   |  Microsoft TFS /  |   |   GitHub (Seeded) |   |   HR / Admin CSV  |
| REST v2 + Agile + |   | Azure DevOps 6.0  |   | seed/extracted/   |   |  multipart / csv  |
| Webhooks          |   | REST (PRs/Builds) |   | pull_requests.json|   |  (<= 5 MiB)       |
+---------+---------+   +---------+---------+   +---------+---------+   +---------+---------+
          |                       |                       |                       |
          | GET via GuardedHttp   | GET via GuardedHttp   | SeedFiles (startup/   | POST /imports/
          | (+ WebhookRoutes)     | (15m poll / nightly)  | manual Sync now)      |   :type/check|commit
          v                       v                       v                       v
+-------------------+   +-------------------+   +-------------------+   +-------------------+
| JiraConnector     |   | TfsConnector      |   | PullRequest-      |   | ImportService     |
| + JiraMapper      |   | + TfsReader       |   |   SeedMappers     |   | (executeBlocking  |
| (page=50,         |   | + TfsBuildReader  |   | + SeedConnector   |   |  CsvParser /      |
|  1.5s pause)      |   | + TfsMapper       |   |                   |   |  CsvValidator)    |
+---------+---------+   +---------+---------+   +---------+---------+   +---------+---------+
          |                       |                       |                       |
          +-----------+-----------+-----------+-----------+                       |
                      | Normalized batch {source, entities, $ref}                 |
                      v                                                           v
          +-----------------------------------+                     +---------------------------+
          | LiveSyncService / SyncService     |                     | ImportType.commit(tx)     |
          |  - SyncStateRepository.lock()     |                     |  - advisory lockType()    |
          |  - IngestService.ingest(batch)    |                     |  - before_images + audit  |
          |    (discover cols, resolve $ref,  |                     +-------------+-------------+
          |     upsert by source+external_id) |                                   |
          +-----------------+-----------------+                                   |
                            |                                                     |
                            +---------------------+-------------------------------+
                                                  |
                                                  v
          +-----------------------------------------------------------------------------+
          | PostgreSQL 16 (via reactive PgPool 'pulse-pool', role = pulse_app)          |
          |  Ingest tables: issues, sprints, releases, issue_events, worklogs,          |
          |                 issue_work_intervals, bugs, support_tickets, pull_requests, |
          |                 pr_reviews, pr_comments, build_runs, commit_days            |
          |  Identity/State: external_accounts, sync_state, sync_log, calc_snapshots    |
          |  Read views:     issues_with_assignee, bugs_current, support_tickets_current|
          +-----------------+-----------------------------+-----------------------------+
                            |                             |
   EventBus:                |                             | EventBus:
   "live.sync.succeeded"    |                             | "calc.invalidate"
   (-> SchedulerVerticle    |                             | "pulse.imports.committed"
    runs HygieneRefresh)    v                             v
          +---------------------------------+   +---------------------------------------+
          | In-App Workflows (Routes ->     |   | CalcService.listen(vertx)             |
          | Service -> inTransaction:       |   |  - Drops cached Futures matching      |
          | updateVersioned + AuditService  |   |    changed topics / CalcService.ALL   |
          | + NotificationService)          |   +---------------------------------------+
          +---------------------------------+
```

---

### 1.3 Read Path: PostgreSQL → Calculation Engine → Vert.x HTTP Routes → Vue 3 Views

1. **Vue 3 SPA (`frontend/src/`):**
   - `frontend/src/main.js` initializes theme tokens (`tokens.css`, `bundle.css`, `base.css`), installs global API error hooks (`installApiHooks(router)` for `401`, `403`, `409`, `429`), and mounts `App.vue` with `router` (`frontend/src/router.js`).
   - `router.beforeEach` calls `loadSession()` (`GET /api/v1/me` via `src/api/client.js`), redirects unauthenticated users to `/sign-in`, and routes `/` to the role's landing page (`me.landing`).
   - `AppShell.vue` renders the side navigation from `GET /api/v1/me`, mounts `PersonSelector.vue` (`team.view` / `all.view`), `SyncStatus.vue` (`GET /api/v1/sync-status`), and `BellButton.vue`, while `src/shell/notifications.js` polls `GET /api/v1/notifications` and `GET /api/v1/notifications/badges` every `30 s` while the tab is visible and on navigation (`>= 15 s` debounce).
   - Views (e.g., `OverviewView.vue`, `WorkItemsView.vue`, `IssueDrawer.vue`) call `api.get('/work/people/' + personId + '/overview', { query: { period } })` through `src/api/client.js` (`credentials: 'same-origin'`, `X-CSRF-Token` injected on `POST`/`PUT`/`PATCH`/`DELETE`).

2. **Vert.x HTTP Pipeline (`HttpServerVerticle.buildRouter`):**
   - Requests enter `HttpServerVerticle` on `:8088` through the ordered security baseline middleware:
     1. `RequestId` (sets/echoes `X-Request-Id` and MDC key)
     2. `SecurityHeaders` (CSP, HSTS, X-Content-Type-Options, etc.)
     3. `CorsHandler` (single `appOrigin`, credentials allowed)
     4. `OriginGuard` (checks `Origin` on state-changing requests)
     5. `RateLimiter.perIp` (shared-data fixed window per IP)
     6. `AccessLog` (logs method, `:id`-sanitized path, status, size, duration, `requestId` — never query strings or PII)
     7. `BodyLimits` (`1 MB` JSON limit, `5 MB` CSV/multipart upload limit; skips `/api/v1/webhooks/` which caps at `2 MB`)
     8. `FailureHandler` (`router.route().failureHandler(...)` + `errorHandler(404/405)` rendering `{"error": {"code", "message", "requestId", ...}}`).
   - After public routes (`/health`, `ShellRoutes.mountPublic`, `WebhookRoutes.mount`) and `AuthRoutes.mount` (which installs `SessionHandler` + `RateLimiter.perUser` across `/api/v1/*`), requests dispatch to the module sub-router mounted at `/api/v1/<module.id()>/*` (e.g., `WorkRoutes` under `/api/v1/work`).

3. **Authorization & Scope Enforcement (`PolicyService` + `ScopedRepository`):**
   - Route handler executes `policy.requiresAny("self.view", "team.view", "all.view")` -> `WorkService.overview` -> `policy.requireVisible(user, personId, PolicyService.DOMAIN_PERSON)` -> `PolicyService.scope(...)`.
   - Direct reports (effective-dated `reporting_lines`) and module `VisibilityRelation`s (e.g., training mentors) are queried via `Future.all` into an immutable `Scope`. `ScopedRepository` enforces `{scope}` placeholder binding on personal SQL queries (`NullPointerException` if `scope` is missing), and unauthorized/non-existent targets both return `403 no_access` (auditing `access.refused`) so existence is never leaked.

4. **Calculation Engine & Snapshot Store (`CalcService` + `FormulaRegistry`):**
   - `WorkService.overview` fans out concurrent calls via `Future.all`: `PersonRepository.identity`, `calc.get("work.utilizationTrend", ...)`, `calc.get("work.bugStats", ...)`, `calc.get("core.index", ...)`, `calc.get("work.onboarding", ...)`, and `liveOverview` / `closedOverview`.
   - Inside `CalcService.raw(name, params, parent, liveKey)` (entries live in the application's one `CalcCache`, shared by every verticle's `CalcService`):
     - Canonicalizes `period` against `PeriodCalendar` (sprints, months, quarters, releases) and fetches the active rule set (`SnapshotStore.currentRules`).
     - Computes cache key `name|<sortedParams>|v<ruleVersion>|<today>` (with `|live:<liveKey>` during closed-period recalculation) and coalesces concurrent in-flight requests via `cache.putIfAbsent(key, fresh)` using a `Promise<Object>` so duplicate concurrent requests share one DB evaluation.
     - For periodic formulas (`Formula.periodKinds()`) on a closed sprint or quarter, `CalcService.evaluate` checks `SnapshotStore.find(sql, "period", snapshotKey)` (`calc_snapshots`). Frozen snapshots bypass live SQL and remain immune to subsequent rule edits or data changes until an Admin invokes `CalcService.recalculate` / `recalculateClosed` with an audited reason.
     - For live periods or un-frozen formulas, `Formula.compute()` runs asynchronous `SqlExecutor` queries against PostgreSQL (joining read-time person views such as `issues_with_assignee` and `bugs_current`) combined with pure Java functions in `backend/calc/{core,work,people}/`. Any nested `ctx.get(...)` calls propagate their `topics` upward (`parentTopics.addAll(used.topics())`) so invalidating a leaf topic evicts all dependent composite formulas.
     - Before returning to the route handler, `ResultGuard.guard(result)` converts `null`, `NaN`, or `Infinity` to `{"notApplicable": true}` and `-0.0` to `0`.

### 1.4 ASCII Data-Flow Diagram — Read Path

```text
+---------------------------------------------------------------------------------------+
| Vue 3 SPA (frontend/src/)                                                             |
|  AppShell.vue -> OverviewView.vue / WorkItemsView.vue -> src/api/client.js            |
|  (same-origin pulse_session cookie, X-CSRF-Token on writes, ApiError hooks 401/403..) |
+-------------------------------------------+-------------------------------------------+
                                            | GET /api/v1/work/people/:personId/overview?period=s:S43
                                            v
+---------------------------------------------------------------------------------------+
| Vert.x HttpServerVerticle (:8088)                                                     |
|  RequestId -> SecurityHeaders -> CorsHandler -> OriginGuard -> RateLimiter.perIp      |
|  -> AccessLog -> BodyLimits -> SessionHandler -> RateLimiter.perUser                  |
+-------------------------------------------+-------------------------------------------+
                                            |
                                            v
+---------------------------------------------------------------------------------------+
| Module Sub-Router (/api/v1/work/* -> WorkRoutes -> WorkService)                       |
|  1. policy.requiresAny("self.view", "team.view", "all.view")                          |
|  2. policy.requireVisible(user, personId, DOMAIN_PERSON) -> Scope                     |
|  3. Future.all([identity, work.utilizationTrend, work.bugStats, core.index,           |
|                 work.onboarding, liveOverview/closedOverview])                        |
+-------------------+-----------------------------------------------+-------------------+
                    |                                               |
                    | Direct SQL (ScopedRepository)                 | Formula Evaluation (ctx.calc().get)
                    v                                               v
+---------------------------------------+   +-------------------------------------------+
| PersonRepository / IssueRepository    |   | CalcService (ConcurrentHashMap cache)     |
| (SqlExecutor -> PgPool 'pulse-pool')  |   |  - Key: name|params|v<ruleVer>|<today>    |
|  - Binds {scope} predicate            |   |  - Closed periodic? -> SnapshotStore      |
|  - Queries read-time views            |   |    (calc_snapshots, frozen ruleVersion)   |
+-------------------+-------------------+   |  - Live? -> FormulaRegistry -> pure Java  |
                    |                       |    calc/{core,work,people} + SqlExecutor  |
                    |                       |  - ResultGuard.guard() -> no null/NaN/-0  |
                    |                       +-----------------------+-------------------+
                    |                                               |
                    +-----------------------+-----------------------+
                                            | JsonObject
                                            v
                         rc.json(payload)  /  rc.fail(err) -> FailureHandler
```

---

## 2. Codebase Structure & Merge-Conflict-Safe Design ("Why This Structure?")

Pulse was designed for three parallel engineering tracks (**Track 1** `@Gauravx2003`, **Track 2** `@ROMIL05`, **Track 3** `@Krupen08`) merging daily to `main` without touching each other's files.

### 2.1 Repository Directory Map

| Top-level / Subtree | Contents | Ownership & Role |
|---|---|---|
| `backend/src/main/java/com/pulse/` | `Main.java`, `HttpServerVerticle.java`, and `platform/` (`accounts`, `audit`, `auth`, `config`, `db`, `http`, `ingest`, `jobs`, `live`, `logging`, `module`, `nav`, `notify`, `outbox`, `policy`, `secrets`, `shell`) | **Track 1 only.** Platform kernel, Vert.x bootstrap, reactive `SqlExecutor`/`BaseRepository`, `PolicyService`, `IngestService`, `LiveSyncService`, `GuardedHttp`, `SchedulerVerticle`. |
| `backend/src/main/resources/db/` | `migrations/V100–V198` (`V100__base_schema.sql` … `V198__connection_test_warnings.sql`) and `seed/S100–S150` | **Track 1 only.** Core schema (`users`, `people`, `roles`, `audit_log`, `calc_snapshots`, `job_runs`, `sync_log`, `integration_connections`, `sync_state`, `external_accounts`, `webhook_events`). |
| `backend/modules/<id>/` | Self-contained feature modules (`users`, `rules`, `integrations`, `notifications`, `sample` [Track 1]; `work`, `utilization`, `pull_requests`, `effort`, `bugs`, `action_center`, `progress`, `okrs`, `roadmap` [Track 2]; `imports`, `attendance`, `visits`, `culture`, `reviews`, `training`, `appraisal`, `connectors` [Track 3]) | **Single-track per folder** via `.github/CODEOWNERS`. Each holds `<Name>Module.java`, `<Name>Routes.java`, `<Name>Service.java`, `<Name>Repository.java`, `migrations/`, `seed/`, and `contract.test`. |
| `backend/calc/{core,work,people}/` | `core/` (`CalcService`, `FormulaRegistry`, `SnapshotStore`, `ResultGuard`, `RuleCatalogue`, `CoreFormulas`); `work/` (`WorkFormulas`, `WorkloadFormulas`, `WorkViewFormulas`, `HygieneFormulas`, `PhaseDwell`, `PrFormulas`, `OkrFormulas`, `EffortFormulas`, `TeamFormulas`, `RoadmapFormulas`, `WorkCultureFormulas`, `ActionCenterFormulas`); `people/` (`PeopleFormulas`, `AttendanceFormulas`, `CultureDetailFormulas`, `CultureInputsFormulas`, `PeopleSignalsFormulas`, `ReviewFormulas`, `TrainingFormulas`, `VisitFormulas`) | **Split by track:** `core/` (Track 1), `work/` (Track 2), `people/` (Track 3). Maven `build-helper-maven-plugin` (`backend/pom.xml`) compiles both `backend/modules` and `backend/calc` as source roots. |
| `backend/src/test/` | `java/com/pulse/...` unit/integration tests, `ContractMatrixTest.java`, `live/testkit/AbstractLiveConnectorContractTest.java`, `resources/contracts/platform.test`, and `resources/live-fixtures/{jira,jira-e2e,tfs,tfs-builds,stub}/` | Platform & contract verification. `backend/src/test/resources/contracts/platform.test` + `backend/modules/<id>/contract.test` form the 6-role RBAC matrix (`Admin`, `Manager`, `Employee`, `Peer`, `Mentor`, `Owner`). |
| `frontend/src/` | `main.js`, `router.js`, `api/client.js`, `shell/` (`AppShell.vue`, `session.js`, `notifications.js`, `period.js`, `screens.js`), `ui/` (`Pl*` primitives), `kit/` (`Badge`, `StatTile`, `UtilizationMeter`, `tones.js`), and `modules/<id>/` | Root shell/UI kit owned by **Track 1**; each `frontend/src/modules/<id>/` owned by its respective track in `.github/CODEOWNERS`. `eslint-rules/no-hex-colors.js` enforces design tokens only. |
| `scripts/` | `check-migration-versions.sh`, `check-codeowners.sh`, `demo.sh`, `live.sh`, `replay.sh`, `jira-replay.mjs`, `tfs-replay.mjs` | **Track 1 only.** CI guards and local live/replay tooling. |
| `seed/` & `openspec/` | `seed/extract.mjs`, `seed/build-sql.mjs`, `seed/extracted/*.json`; `openspec/specs/` and `openspec/changes/` | Extracted prototype baseline JSON (packaged onto classpath by `pom.xml`) and specification/change artifacts. |

> **Note on `contracts` and migrations:** HTTP role-matrix contracts live per-module as `backend/modules/<id>/contract.test` plus `backend/src/test/resources/contracts/platform.test` (there is no top-level `/contracts` folder); API/domain specifications live under `openspec/specs/`. All SQL migrations live in `backend/src/main/resources/db/migrations/` (`V100–V198`) and `backend/modules/*/migrations/` (`V140–V399`).

---

### 2.2 Why Splitting Each Layer Eliminates Merge Conflicts

1. **Zero-Registry Self-Discovery (Modules, Connectors, Formulas, Frontend Routes):**
   - **Backend modules:** `ModuleRegistry.discover` scans the classpath (`ClasspathScan.classNames`) for `com.pulse.modules.<id>.<Name>Module implements PulseModule`. Adding a module, route, permission, audit event, job, badge provider, action provider, visibility relation, or personal-data erasure hook never edits `HttpServerVerticle.java`, `Main.java`, or a shared `Application.java`.
   - **Connectors:** `ConnectorsModule` is the sole registration point (`ctx.connectors().register(...)`); platform code (`LiveSyncService`, `LiveSyncDriver`, `WebhookRoutes`, `IntegrationsRoutes`) programs strictly against `LiveConnector` and `WebhookCapable` and never imports `jira/` or `tfs/`.
   - **Formulas:** `FormulaRegistry.discover` scans `com.pulse.calc.<id>.<Name>Formulas`. Track 1's `core/` formulas read Track 2 and Track 3 metrics through named string ports (`work.okrPillar`, `work.cultureInputs`, `people.cultureInputs`, `people.leaveDays`, `people.visitDays`, `people.reviewCycles`, `people.trainingPlans`) via `CalcContext.optional(...)` (resolving to `null` when absent). Tracks never import across `calc/work/` and `calc/people/`.
   - **Frontend modules:** `frontend/src/router.js` discovers every `src/modules/<id>/index.js` via `import.meta.glob('./modules/*/index.js', { eager: true })`, and navigation menus come dynamically from the backend (`GET /api/v1/me` -> `Navigation.of(registry)`). Tracks never edit `router.js` or `AppShell.vue`.

2. **Vertical Module Isolation (`Routes` / `Service` / `Repository`) + JSON-Only Contracts:**
   - Splitting `<Name>Routes` (HTTP path binding, `PolicyService.requires`, `BodySchema`), `<Name>Service` (domain rules, `inTransaction`, `AuditService`, `CalcService.publish`), and `<Name>Repository` (parameterized SQL extending `BaseRepository` / `ScopedRepository`) keeps changes localized inside one track's `backend/modules/<id>/` directory.
   - Using `JsonObject` / `JsonArray` instead of shared domain entity or DTO classes prevents cross-track ripple edits when columns are added. Cross-module reads go through service boundaries or read-only formula ports, never direct SQL across another track's tables.

3. **Ranged Migrations, Out-of-Order Execution, and CI Guards (`V389` & `check-migration-versions.sh`):**
   - **Track Ranges & Gaps:**
     - **Track 1:** `V100–V199`, `S100–S199` (e.g., `V100–V150` core, `V190–V198` Phase 2 live connector platform tables, `V140–V142` in `modules/integrations/migrations/`).
     - **Track 2:** `V200–V299`, `S200–S299` (e.g., `V200__work_data_layer.sql`, `V210__okrs.sql`, `V220–V221` roadmap, `V230–V288` work features, `V289–V299` live Jira/work extensions).
     - **Track 3:** `V300–V399`, `S300–S399` (e.g., `V300__imports_base.sql`, `V310` attendance, `V320` visits, `V330–V346` reviews, `V350` training, `V360` appraisal, `V370–V371` culture).
     - **Live Work Extension Sub-range (`V387–V399`):** Notice that `backend/modules/work/migrations/` also contains `V301__manual_active_sprint.sql` and `V387–V399` (including `V389__build_runs.sql` and `V390–V399`), because Track 2 exhausted `V288–V299` during Phase 2 changes (`tfs-build-attribution-and-pr-cleanup`, `bugs-support-live-redesign`, `tfs-live-connector`) while Track 3's `V387–V399` space was reserved and unused (`ConnectorsModule` Javadoc explicitly notes `V393–V399` was originally reserved).
     - **Clarification on `V489`:** There is **no `V489`** (or any `V4xx`) migration anywhere in the repository; all migrations and seeds sit strictly within `100–399`.
   - **Why `V389__build_runs.sql` is numbered `389`:** As documented directly in the header of `backend/modules/work/migrations/V389__build_runs.sql`, the work module's live range ended at `V399` (already occupied by `V399__tfs_pull_requests.sql`). Because `V390–V399` were already merged, the author picked `V389` inside the open `380s` gap and ensured `V389` depends only on `V190` (`external_accounts`) and `V200` (`pull_requests`), never on `V399` — so it succeeds both on a fresh DB (before `V390–V399`) and on an existing DB (applied out-of-order after `V399`).
   - **How `MigrationRunner` safely handles parallel track merges:**
     - `ScriptCatalog` collects SQL files from `db/migrations` and every `modules/<id>/migrations`, sorting globally by integer version (`V100` .. `V399`).
     - `MigrationRunner.apply` takes `pg_advisory_xact_lock(7270001)` inside a single transaction, checks `pulse_schema_history` checksums (failing startup if any already-applied file was edited — **forward-only**), and in `pendingScripts` **allows out-of-order versions** (`if (script.version() < highestApplied)` logs a warning `"Applying ... out of order"` instead of failing like strict Flyway defaults). That means Track 2 merging `V298` after Track 3 already merged `V370` works seamlessly on shared dev/staging databases.
   - **CI Enforcement (`scripts/check-migration-versions.sh` & `scripts/check-codeowners.sh`):**
     - `scripts/check-migration-versions.sh` runs on every push/PR in `.github/workflows/ci.yml` (`repo-checks` job). It enforces regex `^(V|S)([0-9]+)__[A-Za-z0-9_]+\.sql$`, rejects **any duplicate version number across the entire repo** (platform + all `modules/*`), locks platform scripts to `100–199`, and locks module scripts to `100–399` (per-track sub-range discipline is checked via CODEOWNERS + PR review).
     - `scripts/check-codeowners.sh` ensures every `backend/modules/*`, `frontend/src/modules/*`, and `backend/calc/{core,work,people}` folder has exactly one owner in `.github/CODEOWNERS`.

---

## 3. Vert.x Deep-Dive & RM Counter-Question Defense

### 3.1 Deployed Verticles & Topology Rationale

`com.pulse.Main.start(Vertx, JsonObject)` runs `ModuleRegistry.discover` and `DatabaseBootstrap.run` (migrations + seeds + `SeedLoader` + `AdminBootstrap`) **before** deploying any verticle, using a dedicated `PgPool` of `maxSize = 1` (`Db.migrationPool`) as the DB owner, then closes that pool (`eventually(v -> migrationPool.close())`). It then deploys **exactly two Verticle classes**:

| Verticle Class | Deployment Options in `Main.start` | Role & Responsibilities |
|---|---|---|
| `com.pulse.HttpServerVerticle` | `new DeploymentOptions().setConfig(config)` (1 instance by default; deployed via supplier `() -> new HttpServerVerticle(calcCache)`, so `setInstances(N)` works and every instance gets the shared cache) | Discovers modules (`ModuleRegistry`) and formulas (`FormulaRegistry`); opens shared app-role `PgPool` (`Db.pool`); initializes `PolicyService`, `AuthService`, `CalcService` (over the shared `CalcCache`), `JobRunner`, and `WebhookRoutes`; calls `module.start(ctx)` then mounts `module.routes(sub, ctx)` under `/api/v1/<id>`; starts HTTP server on `:8088`; runs `calc.closeEndedPeriods()` on startup and hourly (`60 min` `vertx.setPeriodic`). |
| `com.pulse.platform.jobs.SchedulerVerticle` | `new DeploymentOptions().setConfig(config).setInstances(1)` (explicit singleton) | Discovers modules and formulas; opens the same shared `PgPool` (`Db.pool`); initializes `CalcService` (over the shared `CalcCache`) and `ModuleContext`; recovers interrupted `job_runs` from prior crashes (`runner.recover()`); registers EventBus consumers on `WebhookRoutes.SYNC_REQUESTED` (`WebhookDebouncer`) and `LiveSyncService.SYNC_SUCCEEDED` (`afterSync`); ticks every `jobs.tickMs` (`15_000 ms` default) checking minute-resolution `CronSchedule`s in `Asia/Kolkata` with up to `MAX_CATCH_UP = 10` minutes recovery. |

**Why this exact 2-verticle topology was chosen (instead of 1-verticle-per-module or a single combined verticle):**
1. **Why not 1 verticle per module (21+ verticles)?** Creating 21 verticles would force cross-module communication (`PolicyService`, `CalcService`, `NotificationService`, `AuditService`) across the EventBus with JSON serialization overhead and break single-transaction boundaries (`SqlExecutor.inTransaction` requires passing a `SqlConnection` inside `Future` chains, which cannot cross EventBus messages). Instead, all 21 feature modules are plain classes mounted on one `Router` inside `HttpServerVerticle`.
2. **Why separate `SchedulerVerticle` from `HttpServerVerticle`?** Cron scheduling (`tick()`), startup crash recovery (`runner.recover()`), and `WebhookDebouncer` hold stateful in-memory coordination (`lastMinute`, per-tool `WebhookDebouncer.tools` map) that **must remain singleton (`instances = 1`)**, whereas HTTP traffic is stateless/shared-data-backed and can be scaled independently (`instances > 1` on `HttpServerVerticle`) without multiplying cron ticks or splitting webhook debounce state.

---

### 3.2 Scaling Behavior: `instances > 1` on `HttpServerVerticle` vs. `SchedulerVerticle`

> **Implementation note on `Main.java`:** Currently `Main.start` calls `vertx.deployVerticle(new HttpServerVerticle(), new DeploymentOptions().setConfig(config))`. In Vert.x, passing a verticle *object instance* restricts deployment to 1 instance (passing `setInstances(N > 1)` with an instance throws `IllegalArgumentException`). Scaling `HttpServerVerticle` to `N > 1` requires passing `HttpServerVerticle.class.getName()` (or a `Supplier<Verticle>`). Assuming that standard Vert.x multi-instance deployment:

| Dimension | `HttpServerVerticle` with `instances = N` (`N > 1`) | `SchedulerVerticle` with `instances = N` (`N > 1`) — **BROKEN / FORBIDDEN** |
|---|---|---|
| **Event Loops & Threading** | Vert.x binds each of the `N` instances to its own event-loop thread (`Vertx` defaults to `2 * CPU cores` event loops). Incoming TCP connections on `:8088` are round-robined across the `N` event loops via Vert.x shared HTTP server mechanics. | `N` separate event loops each start their own `setPeriodic(15_000)` timer and register their own EventBus consumers. |
| **Shared-Nothing State & Cross-Instance Sync** | Designed to be safe: `RateLimiter` stores counters in `vertx.sharedData().getLocalMap("pulse.rateLimits")`; `TestProofs` stores HMAC proofs atomically in `vertx.sharedData().getLocalMap("pulse.live.test-proofs")`. All instances and the scheduler share one `CalcCache` (created and listened on once by `Main`), so results and in-flight calculations are shared and each `"calc.invalidate"` / `"pulse.imports.committed/undone"` event is applied once. Only minor redundancy: `closePeriods()` runs on all `N` instances at startup/hourly (DB uniqueness in `SnapshotStore.freeze` handles races cleanly). | **Catastrophic state split:** `WebhookDebouncer` keeps `private final Map<String, JsonObject> tools = new HashMap<>()` in verticle-local memory (designed specifically for a single instance, as stated in its Javadoc). With `N` instances, each instance has isolated `armed`/`running`/`followUp` flags. |
| **`PgPool` Sizing (`Db.pool`)** | `Db.pool(vertx, config)` creates `PgPool.pool(vertx, appConnectOptions, poolOptions)` with `.setShared(true).setName("pulse-pool")` and default `maxSize = 10` (`PULSE_DB_POOL_SIZE`). All `N` HTTP verticle instances (plus `SchedulerVerticle`) share **one single pool of 10 PostgreSQL connections** instead of allocating `N * 10` connections. Under heavy `N`-instance concurrency (e.g., `N = 8` where each `WorkService.overview` fires 6 parallel queries via `Future.all`), `PULSE_DB_POOL_SIZE` should be tuned upward (within PostgreSQL `max_connections`) to avoid pool queue wait latency, while keeping `maxSize` modest so PostgreSQL CPU is not saturated. | Shares the same `pulse-pool`, but `N` concurrent `HygieneRefresh` / `JobRunner` / `LiveSyncDriver` runs spike pool demand unnecessarily. |
| **Race Conditions & Duplicate Work** | Safe: sessions live in PostgreSQL (`sessions` table), optimistic locking (`updateVersioned`) protects concurrent edits (`409 version_conflict`), and `SyncStateRepository.lock` protects manual Sync now (`409 sync_running`). | **Three severe race conditions:**<br>1. **Duplicate cron ticks:** All `N` instances fire `runner.due(m)` every minute; `job_runs_one_running` causes `N - 1` `skipped` rows per job, or double-execution if a fast job finishes before another instance's tick arrives.<br>2. **Webhook retry storm:** `WebhookRoutes` uses `eventBus().publish(SYNC_REQUESTED, ...)`, delivering every webhook to **all `N` consumers**. All `N` `WebhookDebouncer`s arm 30s timers and call `LiveSyncDriver.sync`. `SyncStateRepository.lock` lets 1 run and returns `409 sync_running` -> `LiveSyncDriver.SKIPPED` to the other `N - 1`. In `WebhookDebouncer.run`, seeing `SKIPPED` executes `else if (LiveSyncDriver.SKIPPED.equals(outcome)) arm(tool);` — **re-arming the other `N - 1` instances into repeated retry loops**.<br>3. **Duplicate `afterSync` runs:** `SYNC_SUCCEEDED` is also `publish`ed, triggering `HygieneRefresh` `N` times after every Jira sync. |

---

### 3.3 EventBus vs. Direct Async `Future` Composition (`Future.all`)

#### Where Vert.x EventBus IS Used
Pulse uses the EventBus **strictly for decoupled, asynchronous pub-sub broadcasts** (`vertx.eventBus().publish(...)`) across verticle boundaries and instances:

| Address Constant | Publisher(s) | Consumer(s) | Payload & Purpose |
|---|---|---|---|
| `CalcService.INVALIDATE_ADDRESS` (`"calc.invalidate"`) | `CalcService.publish(vertx, topics)` (called by `LiveSyncService`, `SyncService`, `HygieneRefresh`, `EffortService`, `IntegrationsRoutes.accountChanged`, `WorkModule` daily job, `RulesService`, etc.) | The application's `CalcCache`, one consumer set registered by `Main` (a test's private cache registers its own) | `{"topics": [...]}` — drops matching cached formula `Future`s (or clears the cache on `"all"` / `"rules"`) for every verticle at once. |
| `ImportService.COMMITTED_ADDRESS` (`"pulse.imports.committed"`) & `UNDONE_ADDRESS` (`"pulse.imports.undone"`) | `ImportService.commit` & `ImportService.undo` | `CalcCache.listen(vertx)` | `{"type": "<importType>", "importId": "..."}` — invalidates `imports.<type>` (or `CalcService.ALL` when `type == "users"`). |
| `WebhookRoutes.SYNC_REQUESTED` (`"live.sync.requested"`) | `WebhookRoutes.handle` (on `HttpServerVerticle`) | `SchedulerVerticle` (`WebhookDebouncer.request`) | `{"tool": "jira"}` — decouples fast HTTP webhook ingestion (`200 OK`) from debounced background sync execution in `SchedulerVerticle`. |
| `LiveSyncService.SYNC_SUCCEEDED` (`"live.sync.succeeded"`) | `LiveSyncService.locked` (from any HTTP or scheduler sync) | `SchedulerVerticle.afterSync` | `{"tool": "...", "trigger": "..."}` — triggers jobs declaring `.alsoAfterSync(tool)` (e.g., `work.jira-hygiene-refresh` after `"jira"`). |

#### Why Direct Async `Future` Composition (`compose` / `Future.all`) Was Chosen Instead of EventBus for DB & Formula Calls
For request-response service, repository, and calculation calls (`WorkService` -> `CalcService` -> `SqlExecutor`), Pulse uses direct Java method calls returning Vert.x `Future<T>` composed via `.compose(...)` and `Future.all(...)`:
1. **Transational Integrity (`SqlConnection` cannot cross EventBus):** `SqlExecutor.inTransaction(tx -> ...)` passes a live `SqlConnection`-backed `SqlExecutor` through repository calls, `AuditService.record(tx, ...)`, and `NotificationService.notify(tx, ...)`. A database connection/transaction handle cannot be serialized onto an EventBus message.
2. **Zero Serialization & Dispatch Overhead on High Fan-Out Reads:** Endpoints like `WorkService.overview` execute 6 concurrent `Future`s in `Future.all(List.of(identity, trend, bugs, index, onboarding, body))`, `WorkService.closedOverview` executes 7 `Future`s in `Future.all`, and `HygieneRefresh.run` fans out 6 parallel DB/config queries via `Future.all`. Direct `Future` composition executes in-process on the current event-loop `Context` without EventBus message-codec copying, address routing, or reply-handler allocation.
3. **In-Flight Cache Coalescing (`Promise` sharing):** `CalcService.raw` stores the calculation's `Future<Object>` in the shared `CalcCache` via `putIfAbsent`. Concurrent requests for the same formula/period/person, from any verticle, await the same underlying `Future` (handed back on each caller's own context) without duplicate DB queries. A calculation that read a topic invalidated while it ran is not kept (invalidation sequence numbers).
4. **Compile-Time & Error-Contract Guarantees:** Direct `Future<JsonObject>` / `Future<Scope>` signatures prevent missing-consumer / codec runtime failures and propagate exceptions cleanly down `.onFailure(rc::fail)` into `FailureHandler`, preserving exact `ApiException` HTTP status codes and `requestId` context.

---

### 3.4 Non-Blocking `WebClient` + `PgPool` Rules (`BlockedThreadChecker`) & Why Vert.x Fits Better Than Spring Boot

#### Preventing `BlockedThreadChecker` Warnings
Vert.x runs event-loop threads that must never block (`BlockedThreadChecker` logs stack traces if an event loop stays busy > 2s). Pulse enforces non-blocking discipline across all I/O and CPU boundaries:

1. **100% Reactive PostgreSQL (`vertx-pg-client`):** All database access uses non-blocking `PgPool` + `SqlExecutor` (`$1, $2` prepared queries with `Tuple`). There is no JDBC, no HikariCP, and no blocking JPA/Hibernate calls.
2. **Non-Blocking Outbound HTTP (`GuardedHttp` over Vert.x `WebClient`):**
   - `JiraConnector` and `TfsConnector` communicate exclusively through `GuardedHttp`, wrapping Vert.x `WebClient` with `setFollowRedirects(false)`, `CONNECT_TIMEOUT_MS = 5_000`, `READ_TIMEOUT_MS = 15_000`, and a custom non-blocking streaming `BodyCodec` (`CappedStream`) that aborts responses exceeding `MAX_BYTES = 10 MB`.
   - Page pacing (`JiraConnector.PAGE_PAUSE_MS = 1500`, `TfsConnector.PAUSE_MS = 500`) uses `vertx.setTimer(...)` rather than `Thread.sleep(...)`, keeping the event loop completely free between pages.
3. **Explicit Worker Offloading (`vertx.executeBlocking(..., false)`):** Every blocking I/O or CPU-bound step is explicitly dispatched to Vert.x's worker pool (with `ordered = false` so independent operations run concurrently):
   - **Cryptography & Auth:** `PasswordHasher.verify` / `hash` (BCrypt cost 12), `SecretBox.seal` / `open` (AES-256-GCM + key decoding), and `WebhookRoutes.authentic` (HMAC-SHA256 verification).
   - **DNS & TLS:** `GuardedHttp.address` (`InetAddress::getAllByName` DNS resolution for SSRF validation) and `TlsTrust.load` (`Files.readAllBytes` + `CertificateFactory` PEM parsing).
   - **Large JSON / CSV / Seed Parsing:** `GuardedHttp.toJson` offloads `Json.decodeValue` whenever a response body exceeds `INLINE_PARSE_BYTES = 64 KB`; `ImportService.check` offloads `CsvParser.parse`, `CsvValidator.validate`, and SHA-256; `WebhookRoutes.receive` offloads `connector.webhookEvent(...)` parsing; `SeedConnector.fetchChanges` offloads reading `seed/extracted/*.json`.
   - **Batch CPU Compute:** `HygieneRefresh.run` offloads `JiraHygiene.detect` (processing ~10,000 `issue_events`) to a worker thread; `Main.start`, `HttpServerVerticle`, `SchedulerVerticle`, and `DatabaseBootstrap` offload `ModuleRegistry.discover`, `FormulaRegistry.discover`, and `ScriptCatalog.load` classpath scans.

#### RM Defense: Why Vert.x Fits Pulse Better Than Spring Boot

1. **High Fan-Out Dashboard Concurrency Without Thread-Per-Request Exhaustion:**
   - Pulse's UI endpoints routinely fan out 5–7 concurrent database and formula queries (`Future.all` in `WorkService.overview`, `WorkService.closedWorkItems`, `EffortService.person`, `PolicyService.scope`) while `SchedulerVerticle` concurrently runs long-lived Jira/TFS pagination streams. In servlet-based Spring Boot (Tomcat + JDBC), each concurrent request and outbound call pins a heavyweight OS thread and holds a HikariCP connection while waiting on network/DB I/O. Vert.x multiplexes all HTTP connections, `PgPool` queries, and `GuardedHttp` `WebClient` streams onto a small fixed set of event-loop threads with natural async composition (`Future.all`).
2. **Minimal Runtime Footprint & Sub-Second Integration Test Startup:**
   - `backend/pom.xml` pulls in only focused dependencies (`vertx-core`, `vertx-web`, `vertx-pg-client`, `vertx-web-client`, `scram-client`, `bcrypt`, `logback`). There is no Spring IoC container, CGLIB proxy generation, Hibernate metamodel scan, or auto-configuration classpath overhead. Because Pulse's CI runs `TestApi` and `ContractMatrixTest` against real throwaway PostgreSQL schemas, fast startup directly keeps CI feedback loops fast.
3. **Built-In Platform Primitives Without Multi-Framework Glue:**
   - Vert.x natively provides the exact building blocks Pulse uses—`Router` sub-routers + `BodyHandler` streaming caps, `WebClient` with custom `BodyCodec` (`CappedStream`), shared `PgPool` across verticles, `vertx.sharedData().getLocalMap` for in-process rate limits and `TestProofs`, `vertx.setTimer` / `setPeriodic` for `WebhookDebouncer` and `SchedulerVerticle`, and `EventBus` for cross-instance `CalcService` cache invalidation—avoiding a heavier Spring WebFlux + R2DBC + Quartz + external broker stack for a modular monolith.
4. **Explicit SQL-First & JSON-First Architecture:**
   - Pulse relies heavily on PostgreSQL-specific capabilities—read-time person resolution views (`issues_with_assignee`, `bugs_current`, `support_tickets_current`), `pg_advisory_xact_lock`, `to_jsonb`, partial unique indexes (`job_runs_one_running`), and dynamic `IngestService` table introspection. Direct `SqlExecutor` + `JsonObject` avoids JPA/Hibernate entity impedance mismatch, N+1 lazy-loading bugs, and DTO boilerplate across 21 modules.
