# Design

## Context

See proposal.md (Why) for the motivation and the measured fill rates. The pieces that already exist, and that this change builds on:

- **The live connector platform** (`backend/src/main/java/com/pulse/platform/live/`):
  - `LiveConnector`: `configSchema`, `secretSpec`, `allowedOrigins`, `testConnection`, `fetchPages(ctx, since, sink)` and `mappingVersion`
  - `LiveSyncService`: the lock, the sync log, page ingest, the cursor and cache invalidation
  - `LiveSyncDriver`: the manual, hourly, nightly and webhook triggers, with `sync_mode` gating
  - `GuardedHttp`: GET only, declared origins, no redirects, timeouts, a 10 MiB body cap, `verifyHost(true)`. It has no trust options yet, so it only trusts the JVM's default CAs.
- **The Jira connector** (`backend/modules/connectors/jira/`) is the pattern to copy. It stores tool account ids on rows (`assignee_account_id`, `actor_account_id`), and SQL views resolve them to people through `external_accounts` (V298).
- **`external_accounts`** (V190): `(tool, tool_account_id)` unique. When a row is first seen, it takes the person whose work e-mail matches, and an Admin can link or unlink it in Integrations.
- **PR and commit tables** (V200): `pull_requests`, `pr_reviews`, `pr_comments` and `commit_days`.
  - They hold `author_id` / `reviewer_id` / `person_id` directly, which is filled by the seed.
  - They have no account-id columns yet. The GitHub live connector (task 26.5) was never built, so nothing live writes them today.
- **`PrStandard`** (`backend/calc/work/`) judges seven checks:
  - from precomputed booleans: `has_summary`, `has_testing`, `has_risk` and `build_passed`
  - from `lines_changed`
  - from Rules: `prTitle`, `prMinAppr`, `prMaxLines`, `prDesc`, `prItem`, `prThreads` and `prCmtMin`
  - Rubber-stamp is hard-coded at more than 200 lines.
- **The target server:** Azure DevOps Server 2020, on-prem.
  - API versions 5.0–6.1 answer and 7.0 is refused. The connector pins 6.0.
  - `_apis/connectionData` and `_apis/policy/evaluations` are preview-only: a released version gets a 400 (`VssInvalidPreviewVersionException`), so those two carry `6.0-preview`. Found in the task 10.1 check against the real server.
  - HTTPS uses a self-signed certificate whose SANs list the short host name and the FQDN.
  - PR identities are domain accounts with no e-mail. `_apis/identities` returns `Mail`.
  - Build results appear only as `Build` policy evaluations, and only on PRs into `master`. `/pullrequests/{id}/statuses` is empty.

## Goals / Non-Goals

**Goals:**
- TFS becomes a live tool through the existing platform: one new connector package, with no new sync machinery.
- Each mapping decision from the exploration (proposal: Mapping decisions) is implemented exactly as agreed.
- Launch defaults produce believable PR figures. The old strict standard stays one Rules edit away.
- The coding standards bind every task: `JsonObject`/`JsonArray` only, SQL only in repositories, no blocking on the event loop, `ctx.fail` to the `FailureHandler`, Allman braces, and still two verticle classes.

**Non-Goals:**
- Any TFS write, including POST-based read APIs (decision 4).
- TFS work items, boards, test plans, or builds outside PR policies.
- A generic Git-host abstraction shared with GitHub. GitHub stays a separate future connector that reuses the account-id columns added here.

## Decisions

### 1. Connector shape and read order

`TfsConnector` lives in `backend/modules/connectors/tfs/` and is registered in `ConnectorsModule`. Its tool id is `tfs`, its source is `tfs`, and `pull_requests.tool` is `'TFS'`.
- **Config:** `collectionUrl`, `project`, `repositories` (list, empty means all).
- **Secret:** the PAT. `authModes: ["pat"]`, sent as `Authorization: Basic base64(":" + pat)`.
- **`allowedOrigins`:** exactly the origin of `collectionUrl`, with its path as `pathPrefix`, using the same `BaseUrls` rules as Jira.

`fetchPages(ctx, since, sink)` emits one page per repository, then one identities page:
1. `GET {project}/_apis/git/repositories`, filtered by config.
2. For each repository:
   - **PRs:** `GET …/pullrequests?searchCriteria.status=all&$top=100&$skip=n`, paged until a page is older than the cursor. All `active` PRs are always included.
   - **For each kept PR:**
     - threads
     - iterations, then the last iteration's changes (`$compareTo=0`)
     - `GET _apis/policy/evaluations?artifactId=vstfs:///CodeReview/CodeReviewId/{projectId}/{prId}`
     - sizing (decision 3)
   - **Commits:** `GET …/commits?searchCriteria.fromDate={cursor-1d}&$top=1000`, paged.
   - **Pushes:** `GET …/pushes?searchCriteria.fromDate=…&searchCriteria.includeRefUpdates=true`, which gives branch names for commit ids.
3. **Identities:** every identity id seen in this run is resolved through `GET _apis/identities?identityIds=a,b,c` (batches of 50). These become account entities.

**Pacing:** a 500 ms pause between PRs, the same politeness approach as Jira's page pause.

**Cursor:** the latest `creationDate`/`closedDate` seen, as an ISO instant.

**Full read** (`since == null`, including the nightly reconcile): bounded by `tfs.fullReadDays` (default 30). This is deliberately not "all history": the collection holds about 9,000 PRs, and sizing each one nightly would mean tens of thousands of calls. A first connection backfills by running Sync now with a one-time `backfillDays`, set by an Admin on the form (default 395, the 13-month retention).

**Implementation notes (tasks 5.1 and 5.2):**
- `TfsReader` does the read. PR lists page by `$top` (`$skip` steps of 100, commits 1000) until an empty page, or a page with no active PR whose every PR was created before the window.
- Commits and pushes are read from the start of the company day before the window, so a day's `commit_days` row is always built from the whole day.
- A cached PR (same head as `size_commit_id`) writes its stored size columns back, read through `LiveContext.lookup`: Postgres checks `NOT NULL` on the inserted row even when the upsert updates.
- Items are read with `includeContent=true` (JSON), as the fixtures record them, rather than `$format=octetStream`. A file TFS does not return makes the PR approximate.
- `fullReadDays` (30) and the pause (500 ms) are constructor values, not config. `backfillDays` is not yet cleared after the sync that used it: until it is, every full read (also the nightly one) uses it.
- An active PR older than the window that sits past the last paged page is not read.

*Alternative considered:* a nightly read of everything. Rejected because of the cost above. Closed PRs older than 30 days don't change.

### 2. Rows and the account-id pattern

Following the Jira pattern, rows store tool account ids, and views resolve them to people. Nothing writes `person_id` at sync time.

| Row | Account columns (new) | Other new columns |
|---|---|---|
| `pull_requests` | `author_account_id` | `is_draft`, `size_approximate`, `build_state`, `source_branch`, `target_branch`, `description_headings text[]` |
| `pr_reviews` | `reviewer_account_id` | — |
| `pr_comments` | `author_account_id` | — (system threads are never written) |
| `commit_days` | `account_id` | — |

- **`build_state`** is one of `passed | failed | pending | na`. `build_passed` is kept and derived from it for the seed and for compatibility.
- **`external_id`:**
  - `tfs|{repoId}|{prId}` for PRs
  - `tfs|{repoId}|{prId}|{reviewerId}` for reviews
  - `tfs|{repoId}|{prId}|{threadId}|{commentId}` for comments
  - `tfs|{email}|{date}` for commit days
- **Accounts:**
  - tool `tfs`: `tool_account_id` is the identity GUID, login is `uniqueName`, e-mail is `Mail`
  - tool `tfs-git`: `tool_account_id` is the lower-cased commit e-mail

  Two tool ids keep the id spaces apart: a domain account is not an e-mail.
- **Views** (`pull_requests_with_people`, and the same for reviews, comments and commit days) take `COALESCE(row.person column, external_accounts.person_id)`, as V298 does for issues. `PrFormulas` and `PeriodWork` read the views instead of the base tables. Seed rows keep working because their person columns are already set.

**Mapping rules applied in `TfsMapper`:**
- **Votes:** 10 → Approved, 5 → Approved with suggestions, 0 → No vote, -5 → Waiting for author, -10 → Rejected. `reviewed_at` is the `publishedDate` of the reviewer's last `VoteUpdate` thread.
- **Reviewers:** `isContainer` reviewers are dropped before anything is written.
- **Comments:** only `commentType == "text"`, in non-deleted threads. A thread whose `status` is `active` or `pending` and that has a comment matching the blocking rule counts as an unresolved blocking thread.
- **`first_review_hours`:** from PR creation to the earliest of a human comment or a `VoteUpdate` by someone other than the author.
- **Work item key:** the first match of `\b[A-Z][A-Z0-9]+-\d+\b` in the title, then the description, then `sourceRefName`.
- **`build_state`:**
  - There are no `Build` evaluations → `na`.
  - Any evaluation is `rejected` → `failed`.
  - All evaluations are `approved` → `passed`.
  - Otherwise (`queued`, `running`) → `pending`.
- **`description_headings`:** the markdown headings (`^#{1,6}\s+(.+)$`), trimmed and lower-cased.
- **Commit days:**
  - messages starting with `Merge` or `Merged PR` are dropped before aggregating
  - days are grouped by (e-mail, author date in the company time zone)
  - `issue_keys` is the union of keys from messages and from the branch names of the pushes that carried those commits

`mappingVersion()` starts at 1.

### 3. Sizing: our own line diff, capped

TFS Server 2020 has no line counts over GET. For each PR, `PrSizer`:
1. Takes the last iteration's change entries.
   - If there are more than **100**, it sets `lines_changed = 0`, `files_changed = n` and `size_approximate = true`, and stops.
2. Otherwise, for each changed file:
   - **Skip:** folders, binary types (by extension list and a NUL-byte check), and files over 1 MiB, each counted as 0 lines.
   - **Fetch:** `GET …/items?path=…&versionDescriptor.versionType=commit&versionDescriptor.version={sha}&$format=octetStream` at the common (merge-base) commit and at the source commit. An add or delete fetches one side only.
3. Counts added and removed lines with a Myers line diff. The diff runs in `vertx.executeBlocking`, so the event loop never does it.
   - The diff is a small in-house class (about 100 lines), so no new dependency.
   - Each file is given a time and memory bound. A file that hits the bound is counted as approximate.

An approximate PR fails the size check and counts as "big" for rubber-stamp. More than 100 files is far over 400 lines in practice, so neither check needs a file-count rule.

**Caching:** sizing reruns only when the PR's `lastMergeSourceCommit` changed since the stored row. The connector learns the stored value through an optional `LiveContext.lookup("pull_requests", externalIds)` read helper. This is the one new platform hook, and it is read-only.

*Alternatives considered:*
- File count only: rejected because it changes the spec's unit.
- The `filediffs` API: it gives line blocks, but it is a POST, and the platform is GET-only (decision 4).
- The undocumented web contribution endpoint: rejected because it can break on any server upgrade.

### 4. GET-only stays absolute

`GuardedHttp` remains GET-only. Some read APIs on Azure DevOps (`filediffs`, WIQL) are POSTs. They are not used, so the "read only through GET" rule in integrations-connectors keeps holding without exceptions.

### 5. TLS: a per-connector trust file

- **Config:** `live.tls.trust.<tool>` gives the path to a PEM file (one or more certificates). When it is set, `GuardedHttp` builds its `WebClientOptions` with `PemTrustOptions` containing the JVM default CAs plus that PEM.
- **Verification:** `setVerifyHost(true)` is unchanged, and there is no `trustAll` anywhere.
- **Error message:** an `SSLHandshakeException` maps to `LiveHttpException` code `tls_untrusted`, shown as "Certificate not trusted".
- **Where the file lives:** the PEM sits outside the repository, deployed next to the config, and the runbook shows how to fetch and verify it by fingerprint.

*Alternative considered:* importing into the JVM `cacerts`. Rejected because it is per machine and invisible to Pulse's config and tests.

### 6. Sync cadence: a 15-minute mode

- **New sync mode:** `quarter_hourly`, the default for TFS.
- **New platform job:** `live.quarter-hourly-poll` (`*/15 * * * *`) runs `LiveSyncDriver.syncConnected("quarter_hourly", false)` for tools in that mode.
- **The hourly job** skips tools in that mode.
- **Nightly reconcile** applies as for every other tool, bounded by decision 1.
- Collisions with a running sync are already skipped by the lock.

### 7. E-mail aliases

- **Table:** `person_email_aliases (id, person_id, email unique ignoring case, status proposed|approved|rejected, proposed_by, decided_by, decided_at, reason)`, in platform migration `V196`. The e-mail is a `text` column with a unique index on `lower(email)`, as `users.email` is, rather than the `citext` extension (task 1.1).
- **Matching:** `ExternalAccountRepository`'s match on first seen checks `people.email` or an approved alias.
- **Approving an alias**, in one transaction:
  - it sets `status = approved`
  - it links every existing unlinked `external_accounts` row with that e-mail, for any tool, to the person
  - it writes the audit entry and sends the notification

  So past commits count from the next read, as the spec asks.
- **Rejecting or removing** an alias unlinks only the rows that the alias linked. A link an Admin set by hand stays, tracked by a `linked_by_alias` flag on `external_accounts`.
- **Routes** (users module):
  - `GET/POST/DELETE /people/:id/aliases`: `users.all`
  - `POST /me/aliases`: any signed-in user, for their own person only, creating a `proposed` row
  - `PUT /aliases/:id/decision`: `users.all`, and the decider cannot be the proposer
  - `GET /me/aliases`: any signed-in user, their own aliases and proposals, for "My profile" (task 8.3)
  - `DELETE` takes the alias id: `/people/:id/aliases/:aliasId`

  All of them are under the users module, `/api/v1/users/…`. The audit summary names the alias id, never the address.

  Uniqueness violations return 409.

The table is separate rather than stored as `external_accounts` rows for three reasons: an alias is about a person, not a tool account; it must exist before the tool ever reports the e-mail; and it needs a proposal and approval state.

### 8. PR standard: Rules and calc

New and changed `RuleCatalogue` entries in the PR standard group:

| Key | Type | Default | Note |
|---|---|---|---|
| `prTitle` | pattern | see below | new default |
| `prMinAppr` | integer | **1** | was 2 |
| `prDescHeadings` | list | `["summary\|problem"]` | each entry is a required group; `\|` means any of. Replaces the fixed three-part template |
| `prMinSample` | integer 0–50 | **10** | 0 turns the minimum off |

Default title pattern: a Jira key anywhere, plus either the conventional shape or the pipe shape:

```
^(?=.*\b[A-Z][A-Z0-9]+-\d+\b)(?:[A-Z][A-Z0-9]+-\d+ (?:feat|fix|refactor|perf|test|docs|chore)(?:\([^)]+\))?: .{10,72}|.+\|.+\|.+)$
```

**`PrStandard` changes:**
- **Description check:** for TFS rows it uses `description_headings` against `prDescHeadings`. Seed rows have no headings array, so it falls back to the old booleans mapped as `summary`, `how it was tested` and `risk|rollback`, then checked against `prDescHeadings` like a TFS row. Under the launch default (`summary|problem` only) every seed PR with a summary passes, so seed description passes rise (112 to 157 across the team); with the old three headings saved as the rule they match the prototype again.
- **Build check:** `build_state = na` shows N/A and is left out of the score, like Pending.
- **Drafts:** `is_draft` rows are dropped before every per-person and team figure, and still listed with a Draft badge.
- **Minimum sample:** one rule, `prMinSample`, measured two ways.
  - `comment mix` returns `{state: "insufficient", count, min, unit: "comments"}` when the person wrote fewer human comments than the minimum.
  - `rubber-stamp` returns the same shape with `unit: "reviews"` when they gave fewer reviews (votes on others' PRs).
  - The team view and the rubber-stamp Action center item count only people above the relevant minimum.
- **Suggested rewrite:** when the key is missing, it proposes `KEY | <original title>`.

Seeded demo figures move with the new defaults, notably the approvals change. Seed tests that assert PR scores are updated in the same task as the defaults.

### 9. Fixtures and tests

- **Fixtures:** live-fixture routes under `backend/src/test/resources/live-fixtures/tfs/` (`routes.json` plus JSON bodies), built by hand from the response *shapes*. They use Person A–D, `ABC-123`-style keys, `tfs.example.local` and invented GUIDs. No captured response is committed.
- **Tests:**
  - mapper unit tests: votes, group reviewers, system-thread filtering, build-state table, key order, merge-commit exclusion, branch keys
  - `PrSizer` tests: cap, binary skip, add and delete files, diff correctness on known pairs
  - a connector contract test through the fixture server
  - DB tests for the views and the alias linking
  - `PrStandard` tests for N/A, draft, approximate and minimum sample

## Risks / Trade-offs

- **Sizing cost on a big first backfill** (395 days at about 27 PRs a week is roughly 1,400 PRs with about 6 files each, around 17,000 GETs) → backfill runs once, with pacing, and can resume through the existing full-read progress (V195). V195 needs pages carrying a cursor in oldest-first order, but TFS lists PRs newest first. A full read therefore first lists the PR ids in the window (cheap list calls), then processes and emits them oldest first, each page carrying its `creationDate` as the cursor. The cache (decision 3) keeps later syncs to new commits only.
- **Our line count differs slightly from what the TFS UI shows** (whitespace and rename handling) → the detail labels it "lines changed (Pulse count)". The size limit has a generous margin, and the result is a signal, not a ranking.
- **Build N/A on half of all PRs**, those into feature branches → by agreement. Build compliance only reflects PRs into `master`, and the team view says so in the check's tooltip.
- **A small team or a short sprint can leave most people under the minimum** → the threshold is a Rule (0 turns it off), and "Not enough data" always shows the count against the minimum, so a reader sees how close each person is.
- **PAT expiry or scope loss** → the existing tile states and Action center "Sync failed" path. The runbook lists the scopes: Code (Read), Build (Read), Identity (Read), Project and Team (Read).
- **The certificate is rotated on the server** → the sync fails with `tls_untrusted`. The runbook covers replacing the PEM and checking it against the fingerprint.
- **Personal e-mails are personal data** → aliases are visible only to `users.all` holders and the person. They are erased by the existing `erasePersonalData` hook and audited on every change.

## Migration Plan

1. Deploy migrations `V196` (platform) and `V399` (work, renumbered if another migration takes the number first). Both are additive, so old code ignores the new columns.
2. Deploy the code with the TFS tile still disconnected. The seed keeps serving TFS data, and the new Rules defaults apply to seed figures at once.
3. Install the PEM and set `live.tls.trust.tfs`. An Admin enters the collection URL, project and PAT, runs Test, and saves.
4. Run Sync now with the backfill window. Review unmatched accounts and add aliases.
5. **Rollback:** disconnect the tile (live rows are kept per "Disconnect keeps live data"), or revert the code. The migrations can stay.

## Open Questions

- The exact `fullReadDays` and `backfillDays` defaults can be tuned after the first live backfill.
