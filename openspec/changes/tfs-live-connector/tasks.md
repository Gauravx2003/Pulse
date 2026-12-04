# Tasks: TFS live connector

**Coding rules:** every task that adds a handler, service or repository follows the Vert.x & Java Coding Standards in `openspec/changes/pulse-v1-baseline/design.md` (Decision 1):
- `JsonObject` / `JsonArray` only, with no POJOs, DTOs or records
- SQL only in `BaseRepository` subclasses
- nothing blocking the event loop (the line diff and PEM loading run in `executeBlocking`)
- `ctx.fail` to the central `FailureHandler`
- still only two verticle classes
- Allman braces

**Privacy:** fixtures, docs, task notes and commit messages use only anonymized data: Person A–D, `ABC-123` keys, `tfs.example.local`, invented GUIDs. No real names, e-mails, hosts or issue keys from the live server.

## 1. Schema

- [x] 1.1 Add platform migration `V196__person_email_aliases.sql` (additive):
  - table `person_email_aliases`: `citext` e-mail unique, status `proposed|approved|rejected`, `proposed_by`, `decided_by`, `decided_at`, `reason`
  - `external_accounts.linked_by_alias boolean NOT NULL DEFAULT false`

  Verify: `MigrationRunnerTest` and `check-migration-versions.sh` pass.
- [x] 1.2 Add work migration `V399__tfs_pull_requests.sql` (renumber if another migration takes the number first):
  - **`pull_requests`:** `is_draft`, `size_approximate`, `build_state` (check `passed|failed|pending|na`), `author_account_id`, `source_branch`, `target_branch`, `description_headings text[]`, `size_commit_id`
  - **account columns:** `pr_reviews.reviewer_account_id`, `pr_comments.author_account_id`, `commit_days.account_id`
  - **views:** `pull_requests_with_people`, `pr_reviews_with_people`, `pr_comments_with_people` and `commit_days_with_people`, resolving through `external_accounts` (design decision 2)

  Verify:
  - The migration tests pass.
  - A DB test shows a seed row keeps its person, and a live row with a linked account resolves to the linked person.

## 2. Platform: TLS trust, read lookup and the 15-minute mode

- [x] 2.1 Add `live.tls.trust.<tool>` to `LiveConfig`, and build `GuardedHttp`'s `WebClientOptions` with `PemTrustOptions` (default CAs plus the PEM, loaded in `executeBlocking`).
  - `verifyHost` stays on.
  - Map `SSLHandshakeException` to `LiveHttpException` code `tls_untrusted`.

  Verify, with a test server using a self-signed certificate:
  - it passes with the PEM configured
  - it fails with `tls_untrusted` without the PEM
  - it fails with the PEM configured but a host name the certificate does not list
- [x] 2.2 Add the read-only `LiveContext.lookup(entity, externalIds)` helper, returning stored rows' selected columns (design decision 3).

  Verify: a unit test reads `size_commit_id` for given external ids, and an unknown id returns nothing.
- [x] 2.3 Add the `quarter_hourly` sync mode:
  - `SyncModeRepository` and Settings text
  - the `live.quarter-hourly-poll` `JobSpec` (`*/15 * * * *`)
  - the hourly job skipping tools in that mode

  Verify: `LiveSyncDriverTest` covers the new mode for every trigger, and `PlatformJobs` lists the job.

## 3. TFS connector: config, auth, test

- [x] 3.1 Create `backend/modules/connectors/tfs/TfsConnector` and register it in `ConnectorsModule`:
  - `configSchema` (collection URL, project, repositories, a one-time backfill days field)
  - `secretSpec` (PAT)
  - `allowedOrigins` from the collection URL with its path prefix
  - Basic auth with an empty user name
  - `api-version=6.0` on every URL

  Verify:
  - A contract test shows the authorization header shape.
  - The token appears in no log or response.
  - `api-version=6.0` is on every recorded request.
- [x] 3.2 Implement `testConnection` (`connectionData` plus repositories). It returns the account, server version and repository list, and says the token needs Code (Read) when the repositories call fails.

  Verify: fixture tests for pass, 401, and repositories 403.
- [x] 3.3 Build anonymized fixtures under `backend/src/test/resources/live-fixtures/tfs/` (`routes.json` plus bodies), from the documented response shapes:
  - repositories
  - a PR list with active, completed, abandoned and draft PRs
  - PR detail
  - threads (system and human)
  - iterations and changes
  - policy evaluations (none, rejected, approved, queued)
  - commits including merge commits
  - pushes
  - identities
  - item contents

  Verify: grep the fixture folder for the real domain and host and get no hits.

## 4. TFS connector: mapping

- [x] 4.1 Implement `TfsMapper` for PRs (design decision 2):
  - status and draft
  - work-item key order: title, then description, then branch
  - `build_state` from `Build` evaluations
  - description headings
  - source and target branch, URL
  - external ids

  Verify: unit tests for each `build_state` row, the key-order cases, and a draft.
- [x] 4.2 Map reviewers and threads:
  - drop `isContainer` reviewers
  - the vote table
  - `reviewed_at` from `VoteUpdate`
  - human comments only
  - blocking-thread state
  - `first_review_hours`

  Verify: unit tests for a group reviewer (no row), system-only threads (no comments), and each vote value.
- [x] 4.3 Map commits to commit days:
  - drop messages starting `Merge` / `Merged PR`
  - group by e-mail and company-zone author date
  - keys from messages plus branch names from pushes

  Verify: unit tests for merge exclusion, the time-zone day boundary, and a key that appears only in the branch.
- [x] 4.4 Map identities to `tfs` accounts (GUID, `uniqueName`, `Mail`) and commit e-mails to `tfs-git` accounts, through `ExternalAccountService`.

  Verify: a DB test shows an identity whose `Mail` matches a work e-mail is linked on first sight, and an unknown one is listed unmatched.

## 5. TFS connector: reading and sizing

- [ ] 5.1 Implement `fetchPages`:
  - incremental: PRs since the cursor plus active PRs; commits and pushes from cursor-1d
  - full read bounded by `tfs.fullReadDays`, or the one-time backfill
  - full reads list ids first, then emit oldest first, with a cursor per page for V195 resume
  - batched identities
  - a 500 ms pause between PRs

  Verify: contract tests through the fixture server for the first sync, a second sync with no changes (no row changes), and a resumed full read.
- [ ] 5.2 Implement `PrSizer` (design decision 3):
  - a 100-file cap leads to `size_approximate`
  - binary, folder and large-file skips
  - base and head item fetches
  - an in-house Myers line diff in `executeBlocking`, with per-file bounds
  - a cache keyed on `lastMergeSourceCommit` through `LiveContext.lookup`

  Verify: unit tests on known file pairs (add, delete, edit, binary), the cap, and a second sync on an unchanged commit making no item calls.

## 6. PR standard and Rules

- [x] 6.1 Update `RuleCatalogue`:
  - the new `prTitle` default
  - `prMinAppr` 1
  - `prDescHeadings` (list, default `["summary|problem"]`) replacing the fixed template text
  - `prMinSample` (0–50, default 10)

  Verify: the Rules API returns the new defaults, and the Preview standard shows them.
- [x] 6.2 Update `PrStandard` and `PrFormulas`:
  - read the `*_with_people` views
  - description check from headings, with the seed-boolean fallback
  - `build_state = na` shows N/A
  - drafts excluded from figures
  - approximate size fails the size check and counts as big
  - minimum sample: comments for the comment mix, reviews for rubber-stamp
  - the `KEY | title` rewrite suggestion

  Verify:
  - `PrStandard` tests for each spec scenario in `work/pull-requests`: team title passes, Problem heading, N/A build, draft published, very large PR, few comments, silent approver, few reviews.
- [x] 6.3 Update seed-dependent tests (for example `Track2SeedTest` and `DisciplineTest`) for the new defaults, and record in the test why each expected value moved.

  Verify: `mvn test` with `DB_PASSWORD` and `PULSE_REQUIRE_DB=1` is green.
- [x] 6.4 Update `RubberStampActionProvider` so it counts only reviewers above the review minimum.

  Verify: a unit test with one reviewer under and one over the minimum.

## 7. E-mail aliases

- [ ] 7.1 Add the alias repository and service:
  - add and remove (`users.all`)
  - employee proposal for self only (403 otherwise)
  - decision by a `users.all` holder who is not the proposer
  - approval links matching unlinked `external_accounts` rows with `linked_by_alias`
  - reject or remove unlinks only those rows
  - audit and notification
  - the `erasePersonalData` hook

  Verify, with DB tests:
  - approval links past commit days, which then count from the next read
  - an alias already used by someone else returns 409
  - a self-proposal for someone else returns 403
  - removing an alias keeps a link an Admin set by hand
- [ ] 7.2 Update `ExternalAccountRepository` so first-seen matching checks work e-mail or an approved alias.

  Verify: a DB test shows a `tfs-git` account under an approved alias is linked on first sight.
- [ ] 7.3 Mount the routes (`/people/:id/aliases`, `/me/aliases`, `/aliases/:id/decision`) behind the existing policy guards. Failures go through `ctx.fail`.

  Verify: route tests for the status codes in 7.1, and the contract test lists the routes.

## 8. Frontend

- [ ] 8.1 Make the Integrations TFS tile live, with the generic form, Test, Save, Sync now and the 15-minute sync mode text. Show "Certificate not trusted" with the runbook link on `tls_untrusted`.

  Verify, in the running app against the fixture server: connect, test, sync, and the tile shows "synced just now".
- [ ] 8.2 Update the PR views:
  - TFS badge and "Open in TFS" link
  - Draft badge
  - N/A build dot
  - "approximate" size with its reason
  - "Not enough data (n of m comments|reviews)"

  Verify: component tests for each state, plus a screen check on the Team and Person tabs.
- [ ] 8.3 Add the alias screens:
  - an admin panel on the person page (list, add, remove, pending proposals with approve or reject)
  - "Propose an e-mail alias" on My profile

  Verify: component tests, plus a screen check as Admin and as Employee.

## 9. Docs

- [ ] 9.1 Add a TFS section to `docs/live-connectors.md` covering:
  - PAT scopes (Code, Build, Identity, Project and Team: Read)
  - fetching the server certificate and checking its SHA-256 fingerprint
  - setting `live.tls.trust.tfs`
  - backfill
  - the 15-minute mode
  - the alias workflow
  - what N/A build and "approximate" mean

  Verify: a follow-through of the runbook against the fixture server succeeds as written.

## 10. Integration check

- [ ] 10.1 Against the real server, locally only:
  - connect, run a 30-day backfill, and review the sync log counts
  - spot-check 5 PRs against the TFS UI (status, reviewers, build state, work-item key, size within ±10% or marked approximate)
  - confirm commit days for one person with an alias

  Record only aggregate counts in the task note.

## Workflow follow-up

- Archive the change after review. `admin/integrations-connectors` has six other unarchived changes. Archive them in order and check that this change's ADDED requirements merge cleanly.
