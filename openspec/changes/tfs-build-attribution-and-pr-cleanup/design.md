# Design

## Context

See proposal.md (Why) for the probe results this design rests on. The current state it builds on:
- **`tfs-live-connector`** (not yet archived) syncs PRs every 15 minutes. `TfsReader` reads each PR's detail, threads, iterations and `_apis/policy/evaluations` (`6.0-preview`). `TfsMapper.buildState` reduces all enabled `Build` evaluations to `passed`, `failed`, `pending` or `na`, and treats a blocking and an optional policy the same way.
- **What a policy evaluation's `context` holds:** `buildId`, `buildDefinitionId`, `buildDefinitionName`, `buildStartedUtc`, `isExpired`, `buildIsNotCurrent`, `buildAfterMerge`, `wasAutoRequeued` and `buildOutputPreview` (`jobName`, `taskName`, `errors[{message, lineNumber}]`). `configuration.isBlocking` says whether the policy blocks completion.
- **Server 2020 at `api-version=6.0` answers:**
  - `_apis/build/builds` (`reasonFilter`, `minTime`, `queryOrder`, `statusFilter`)
  - `_apis/build/builds/{id}`
  - `_apis/build/builds/{id}/timeline` (an empty body when the build has none)
  - `_apis/test/runs?buildUri=` and `_apis/test/runs/{id}/results?outcomes=Failed`

  `_apis/build/changes?fromBuildId&toBuildId` needs `6.0-preview`. A deleted build answers 404.
- **Signals in the timeline:**
  - A test failure shows as a failed `Publish Test Results` task with the error "There are one or more test failures detected in result files".
  - An agent timeout shows as a `canceled` Job with "ran longer than the maximum time of N minutes".
  - A person's cancel shows as "The build was canceled by <name>" or a `canceled` result.
  - Other failures show "Build failed." or a non-zero exit code on custom-named tasks.
- **Rows are written through `IngestService`:** batches of `{entity, records}` keyed by `(source, external_id)`. `IngestService.REF` links a record to another ingested row by external id. `LiveContext.lookup(entity, externalIds)` reads stored rows' columns (task 2.2 of tfs-live-connector).
- **`PrStandard`** (`backend/calc/work/`) judges the build check from `build_passed` and `build_state`. The comment mix and rubber-stamp come from `pr_comments` and `pr_reviews`, gated today only by `prMinSample`. `RuleCatalogue` holds `prDesc` as a boolean, `prDescHeadings`, `prTitle` and `prMinSample`. `PrViews.titleRewrite` builds the suggested title in conventional-commit form.
- **Action center:** modules contribute items through `ActionProvider` (`key()`, `actionsFor(user, ctx)`), as `JiraHygieneActionProvider` and `RubberStampActionProvider` do. Managers see their reports' items; all.view holders see everyone's.
- **Live data for checking without VPN:** `pulse_live` holds 198 synced TFS PRs in 3 repos, with 160 approvals and 11 human comments. That is enough to check every PR-page rule in this change. Build capture can't be checked against the live server until VPN is available, so it is built against fixtures.
- **Migration numbers:** work migrations reach V399, the top of the 100–399 range that `check-migration-versions.sh` allows. `MigrationRunner` applies a pending version lower than one already applied, with a warning.

## Goals / Non-Goals

**Goals:**
- Capture every PR build's failure evidence within one sync (15 minutes) of the build finishing, long before retention deletes it.
- One deterministic, tested classifier for the failure category, shared by PR builds and nightly regressions.
- Keep the PR build check's inputs inside the connector and calc. No new background job.
- Every PR-page rule is checkable offline on `pulse_live`, and all build capture on fixtures.

**Non-Goals:**
- Reading manual builds, release pipelines or test plans.
- Back-filling builds that are already deleted, beyond what their policy preview says.
- Statistical flakiness (failure rate over N runs). Flaky means "failed on a commit the same definition also built green".

## Decisions

### 1. Data model: `build_runs` plus child tables, with disputes kept apart

Migration `V389__build_runs.sql` (work, additive; V389 is the free number in the work live range x89–x99, which the Phase 1 migration test relies on):
- **`build_runs`**: one row per build, keyed by `(source, external_id = tfs|{buildId})`. It has:
  - definition id and name, `reason` (`pullRequest`, `schedule`, `individualCI`, `batchedCI`), branch, commit, `result`, start and finish times
  - `category` (`test`, `build_script`, `infra`, `canceled`, `unknown`, null while not failed). The UI labels are Test, Build/script, Infra/timeout, Canceled and No evidence.
  - `preview` (jsonb, the policy preview), and `detail_captured` (whether the timeline and tests were read)
  - `requested_for_account_id`, a URL, and a nullable `pull_request_id` (via `IngestService.REF` to the PR's external id)
  - `policy_blocking`, `evaluation_status`, `evaluation_stale` (expired or not current)
- **`build_failed_steps`**: build, record type (`Stage`, `Job`, `Task`), name, result, and up to 5 error messages, each truncated to 500 characters.
- **`build_test_failures`**: build, test run name, `automated_test_name`, `error_message` (truncated to 1,000 characters). Capped at 200 per build, with a `tests_truncated` flag on the build.
- **`build_disputes`**: app-owned, not ingested, keyed by the build's `external_id` so a decision survives resyncs. One row per build holds:
  - raised by and the reason (null when a manager decided without a dispute)
  - state: `open`, `kept` or `removed`
  - `removed_as` (`infra`, `canceled`, `flaky`) when removed
  - decided by and when, and the decision reason
- **`pull_requests.build_state` is not changed.** "Not run before merge" is derived in calc from `pending` on a `Completed` PR, because a merged PR's build can never finish. Widening V399's check isn't possible: on a fresh database V389 runs before V399 creates the column and its check, V399 can't be edited once applied, and no work number above V399 is free.
- **Views** resolve `requested_for_account_id` through `external_accounts`, as V399 does for PRs.

*Alternatives:*
- **Columns on `pull_requests`:** fails because a PR can have several builds and nightly builds have no PR.
- **Storing the raw timeline:** large (dozens of records per build), mostly succeeded steps, and only the failed records are ever shown.

### 2. Capture at sync time, once per build

For each PR the reader already handles, every enabled `Build` evaluation with a `buildId` yields a `build_runs` record from the evaluation alone (preview, blocking, stale). Then:
- **Stored row already complete:** when `LiveContext.lookup("build_runs", ids)` shows the row with `detail_captured = true` and a final result, nothing more is read.
- **Otherwise:** `GET builds/{id}`.
  - On **404**, the row keeps the preview only (`detail_captured = false`, final).
  - On a **finished failed build**: `GET builds/{id}/timeline`, `GET test/runs?buildUri=`, and for each run with `totalTests > passedTests`, `GET test/runs/{id}/results?outcomes=Failed&$top=200`. Then `detail_captured = true`.
  - A **running** build is read again at the next sync.

**Nightly and CI builds:** `GET build/builds?reasonFilter=schedule,individualCI,batchedCI&statusFilter=completed&minTime={since − 24 h}&queryOrder=finishTimeAscending`. The answer is filtered to the `buildHealthBranches` Rules list (default `master, main, dev`, matched against `refs/heads/<name>`) before any detail is read, and failed ones then get the same detail. A Rules change applies from the next sync. Builds already stored for a branch that was later removed from the list stay stored and are hidden.
- **Window:** a full read uses `fullReadDays`. The 24-hour overlap is harmless, because ingest is idempotent and complete rows are skipped.
- **Cost:** about 15 nightly builds a day, mostly failed, so about 45 extra GETs a day plus about 3 per failed PR build.

*Alternatives:*
- **A separate nightly job:** a second schedule and cursor for no gain, since the 15-minute sync already runs.
- **Webhooks (`build.complete`):** out of scope, as in tfs-live-connector.

### 3. Classifier: ordered rules over result plus error text

`BuildFailureClassifier` (pure, in the connector) takes the build result, the failed records with their messages, the test-run counts and the preview. The first match wins:
1. **`infra`:** a message matches (case-insensitive) `ran longer than the maximum time`, `lost communication with the server`, `agent .* (offline|disconnected|was removed)`, `no space left on device` or `could not find a pool`.
2. **`canceled`:** the result is `canceled`, a Job is `canceled` with no `infra` match, or a message matches `was canceled by`.
3. **`test`:** a message matches `test failures detected`, or a linked test run has `totalTests > passedTests`.
4. **`build_script`:** any failed record has an error.
5. **`unknown`:** none of these, which in practice means the build was deleted before any timeline, test run or preview error was captured.

The preview's errors count as messages, so a deleted build still classifies from its preview. The patterns are constants with a fixture test per pattern, taken from the probed messages. They are not Rules values, because a wrong pattern changes fairness, and that needs a code review rather than a settings edit. The integration check (tasks group 9) reports the category mix so the patterns can be tuned. Until it runs, the fixtures are the only evidence for the patterns.

### 4. Build check: blocking policies, attributable categories, disputes

- **Mapping (`TfsMapper.buildState`):** evaluations of `isBlocking` policies decide the state. Optional ones are used only when no blocking Build policy exists. A completed PR whose deciding evaluation is still `queued` or `running` keeps `pending`. `PrStandard` reads `pending` on a `Completed` PR as `not_run` (decision 1).
- **Judging (`PrStandard`):** for `failed`, take the latest deciding failed build. A manager decision applies first: `kept` fails the check, and `removed` gives N/A with the `removed_as` reason. Without a decision:
  - `test` and `build_script` fail the check. This is an **own PR break**.
  - `infra`, `canceled` and `unknown` give N/A with a reason ("Infra/timeout (agent timeout)", "Canceled", "No evidence: build deleted before capture")
  - `not_run` (`pending` on a `Completed` PR) gives N/A "Not run before merge" and adds the PR to merged-without-standard
- **Attribution badge:** the check result carries `attribution`: `own_break`, `infra`, `canceled`, `no_evidence`, `not_run`, `disputed` (an open dispute on an own break, which still counts until decided), `kept` or `removed`. The PR detail and Build health render it as is.
- **Why `unknown` is N/A:** with sync-time capture, `unknown` only remains for builds deleted before this change shipped. Blaming an author with no evidence is worse than leaving a real failure out for a few weeks. A manager who knows it was real can **Keep** it.

*Alternative:* counting `unknown`, open to dispute. Rejected by the user on 2026-12-05: the author would carry the burden of disproving a failure nobody can see.

### 5. Nightly regressions are computed, never attributed

The Build health tab has two sections:
- **Own PR breaks:** PR builds in the period, counted and excluded, by category. It lists the top failing tests, and each break links to its PR, visible as the PR is.
- **Nightly regressions:** `build_runs` with `reason` in (`schedule`, `individualCI`, `batchedCI`) on the `buildHealthBranches`, grouped by definition and branch:
- the last green run
- the red streak (consecutive failed runs up to the latest)
- the latest run's failed tests
- the new failures (in this run, not in the previous run)
- the flaky tests: failed on a commit that the same definition also built green

For a red run whose commit differs from the previous run's, the API adds, as context only:
- the commit range: `_apis/git/repositories/{repo}/commits` between the two commits, read on demand and cached per pair
- the PRs whose `merged_at` falls between the two runs' start times on that branch

Nothing in nightly regressions is written to a person's figures. The commit-range read uses `git/commits`, which tfs-live-connector already calls. The `build/changes` endpoint (`6.0-preview`) is not used, so the skipped `builds/{id}/changes` probe is not needed for this design. The integration check confirms the commit range on one real red run.

*Alternative:* naming the commit authors. Rejected for now (probe: 49 of 54 new failures were on unchanged commits, and the 5 with new commits had no PR merged in the range).

### 6. Dispute / Keep / Remove reuse the override pattern

The pattern follows the Discipline override (`culture-values`) and the audit log:
- **Dispute:** `POST /api/v1/pull-requests/{id}/build-disputes`, by the author only (their direct manager decides, so a manager's dispute would land on themselves), only on an own PR break (`test` or `build_script`, no decision yet). The state becomes `open`.
- **Keep / Remove:** `POST /api/v1/pull-requests/{id}/build-decision` with `{decision: keep | remove, removed_as?, reason}`, by the author's direct manager (team.view) or an all.view holder, never on their own PR (422). It works with or without an open dispute:
  - **Keep** on an own break or an open dispute confirms that it counts. Keep on `No evidence` counts it as an own break.
  - **Remove** needs `removed_as` (`infra`, `canceled` or `flaky`).
  - A later call replaces the decision, and each replacement is audited.
- **Validation:** the reason is required (10 or more characters).
- **Audit:** every call is audited with the before and after state.
- **Notifications:** an open dispute shows on the PR detail, and the deciding manager gets an Action center item (decision 8).

### 7. Review signals, description modes, title rewrite, release

- **`prReviewSignals`** (`auto | on | off`, default `auto`) and **`prReviewSignalsMinPrs`** (default 5):
  - In `auto`, signals are on for a repo in a period when at least `prReviewSignalsMinPrs` of the repo's PRs opened in the period have one or more human review comments. Human means the comments the connector already keeps, so system and bot thread comments are excluded.
  - PRs are counted rather than comments. On `pulse_live`, one repo has 9 comments but on only 2 of its 82 PRs. A comment count would turn it on and flag 58 of its 59 large approvals as rubber-stamps. Counting PRs keeps all 3 repos off today.
  - `PullRequestService` computes `signalsOn` per repo after loading the period's PRs, as it does for the release.
  - `PrStandard` and the comment-mix and rubber-stamp feeds (Collaboration, appraisal evidence, achievements, the rubber-stamp Action center item) use only PRs from repos with signals on.
  - Team, Person and PR detail payloads carry `reviewSignals: [{repo, on, humanComments, prsWithComments}]` so the UI can show the one-line notice per repo that is off.
  - `on` and `off` force the result for every repo.
- **Description check per tool:** `prDesc` (GitHub) and the new `prDescTfs` are each `required | advisory | off`. `prDesc` defaults to `required` (a stored `true` reads as `required` and `false` as `off`). `prDescTfs` defaults to `off`. `PrStandard` picks the key by the PR's `tool`.
- **`PrViews.titleRewrite`** builds `{Product} {release} | {KEY} | {Area} | {summary}`:
  - **Product:** the leading word of the title when one is present
  - **Release:** the PR's release (see `prReleasePattern` below)
  - **KEY:** the PR's work item, else `<KEY>`
  - **Area and summary:** the remaining parts
- **The `prTitle` default** changes its second branch from `.+\|.+\|.+` (two separators) to `.+\|.+` (one or more):
  - The lookahead still requires a Jira key anywhere, so an untagged title fails.
  - On `pulse_live` this passes all 138 titles with a key (up from 135) and fails the 60 without one.
  - A stored custom `prTitle` is kept. Only the default changes.
- **Product in the rewrite:** the title's leading word when it has one. Otherwise it is the most common leading product among the period's passing titles in the same repo, else `<Product>`. The release falls back to `<ver>`. For example, `PIPLINE UPDATES` → `ObserveOps <ver> | <KEY> | PIPLINE UPDATES`.
- **`prReleasePattern`** (default `\b\d+\.\d+\.\d+\b`): the release is computed in `PullRequestService` after loading a period's PRs (about 200 a month), and the `release` filter applies there, so a Rules change re-applies without a backfill. Every PR row carries `release` and `target_branch`. The pill shows `release ?? target_branch`, so no row is left without a pill.

### 8. Action center: few, high-signal build items

A new `BuildHealthActionProvider` (work module) raises:
- **Build dispute awaiting your decision:** Medium, for the author's direct manager. all.view holders see every open dispute. The action opens the PR Detail Modal at the build section, with Keep and Remove in place. Key: `work.build-dispute:<build external id>`.
- **Repeated own PR breaks:** Low, for the manager, when a report has 3 or more counted own PR breaks (`test` or `build_script`, not removed) among PRs opened in the last 14 days. Key: `work.build-breaks:<person>`.
- **Nightly regression:** Medium, for all.view holders only, with no person. It is raised when a definition on a `buildHealthBranches` branch has been red for 3 or more consecutive runs and its latest run has at least one test that has failed since its last green run. Key: `work.nightly:<definition>:<branch>`.
- **Test results unreadable:** Low, for Admins, while the last connection test or sync reported the Test Management (Read) warning. Key: `work.build-tests-scope:<connection>`.

The existing `RubberStampActionProvider` raises items only for PRs in repos with review signals on. The thresholds (3 breaks, 14 days, 3 runs) are constants with tests, not Rules values, to keep the list quiet. They can be promoted to Rules if the team asks.

*Alternative:* an item for every own PR break. Rejected because it is too noisy: PR builds re-run, and a single break is already visible on the PR.

### 9. Verification without the live server

- **PR cleanup:** checked on `pulse_live` (198 TFS PRs). Expected figures:
  - titles: 138 pass and 60 fail
  - review signals: off in all 3 repos
  - rubber-stamps shown: 0
  - description check: off
  - every row has a pill: release from the title on 134, target branch on 64

  Only aggregate counts are recorded.
- **Build capture:** checked on anonymized fixtures recreated from the 2026-12-04 probe's shapes and messages: a timeout, a cancel, a test failure with failed results, a build/script failure, a 404, an empty timeline, and a nightly green-then-red pair on one commit.
- **Live:** the integration check (tasks group 9) runs once on VPN, before Build health is announced. It includes the deferred commit-range check.

## Risks / Trade-offs

- **[Error texts change with a server update or a new task]** → The classifier falls through to `build_script` (counted, disputable). A per-pattern fixture test and the integration check's category mix catch drift.
- **[Error messages may carry a person's name ("canceled by …") or file paths]** → They are visible only where the PR or the Pull requests page is, truncated, and never exported to other modules. Fixtures stay anonymized.
- **[Retention shorter than one sync interval for some build]** → Not observed (10 or more days). The preview is still stored.
- **[`unknown` as N/A leaves real failures of already-deleted builds out of the score]** → It affects only builds from before the ship date. A manager can Keep one. The Build health summary shows the No evidence count.
- **[Fixtures don't match the live server's current shapes]** → They are taken from the probe one day earlier. The integration check runs before Build health is announced.
- **[Auto review signals flip on and off near the threshold between periods]** → The notice states the counts, and Admins can force `on` or `off`.
- **[Hiding review signals hides a real problem if the team starts commenting]** → `auto` turns signals on by itself once 5 PRs in a repo get comments.
- **[A V389 migration below the applied V399]** → The runner applies it with a warning. `check-migration-versions.sh` stays green, since the number is free and inside the range.

## Migration Plan

1. Deploy V389: additive tables and views only. Rollback: drop the new views and tables (no data depends on them yet).
2. Deploy the connector and calc changes. The first sync after deploy captures evidence for PR builds that still exist and previews for deleted ones. Nightly builds are read back `fullReadDays`.
3. **Rules:** new keys take their defaults: review signals `auto` (5 PRs), `prDescTfs` off, the release pattern, the shared branches and the new `prTitle` default. Existing stored values are kept.
4. Check the PR cleanup on `pulse_live` (tasks group 8), which is possible without VPN.
5. Run the integration check (tasks group 9) locally against the real server, on VPN, before announcing Build health.

## Implementation notes (group 3)

- **Task 3.1 (rule shapes):** Rules gained a `choice` field type (`options` on the field) for `prReviewSignals`, `prDesc` and `prDescTfs`; the Rules screen renders it as a select. A stored `prDesc` boolean and a `prTitle` still equal to S101's pattern (`RuleCatalogue.PR_TITLE_PREVIOUS`) are read as today's values in `RuleCatalogue.withDefaults`, rather than by a new seed, so no rule version is added and a pattern an Admin saved is kept. `buildHealthBranches` and `prReleasePattern` sit on the PR standard card.
- **Task 3.2 (build check):** each PR row carries `build`, its latest deciding failed build from `build_runs` (blocking policies first) with the category, an agent-timeout flag, the decision from `build_disputes` and the failed tests. A seed row (no `buildState`) keeps the prototype's rule on `buildPassed`, with no attribution, so the oracle tests hold; no seed-dependent value moved (`Track2SeedTest`, `DisciplineTest` and the oracle tests are unchanged). "Not run before merge" sets `belowStandard` on the check, which puts the PR in the Team tab's merged-below-standard list. Two expectations of `PrStandardTest` moved, with the reason in the test: a bare `failed` with no captured build is now N/A, and the rewrite follows the team convention.
- **Task 3.3 (review signals):** computed in calc, not in `PullRequestService`: a cached formula `work.prRepos {period}` reads the period's PRs of every author and returns the signals per repo and each repo's product. `work.prStats`, `work.prTeam` and `work.prPersonView` take the repos that are off, so every feed of `work.prStats` (Collaboration, appraisal evidence, achievements, the rubber-stamp Action center item) is gated without changes of its own. The PR detail reads the month it was opened in. `PullRequestService` adds `reviewSignals` to the Person and Team bodies; the detail carries it from the formula. A rule set without `prReviewSignals` (the prototype's) reads `on`, and `PrototypeRules` pins `on` and the description check on every tool for the oracle tests.
- **Task 3.5 (title rewrite):** the team-convention rewrite is used while the title rule accepts a team title (the shipped default); under the prototype's conventional rule the conventional rewrite stays. A seeded suggestion that meets the standard still wins.
- **Task 3.6 (release):** rows carry `release` and `targetBranch` (camelCase, as every other row field). `?release=` on `GET /pull_requests/people/:id` filters the list by the pill (release, else target branch); the figures stay the period's. The body carries `releases`, the period's distinct pills, for the filter's options.
- **Open point, review signals on small repos:** in `auto`, a repo with fewer PRs in the period than `prReviewSignalsMinPrs` can never turn on, even when every PR is commented. On the demo seed most repos have 3 to 7 PRs a month (fewer a sprint), so the comment mix and rubber-stamps are hidden there. The rule was kept as specified; two `pull-requests.spec.js` cases now expect the hidden comment mix, and task 6.3 adds the per-repo notice.

## Implementation notes (group 4)

- **Paths:** the routes live under the pull requests module's mount, `/api/v1/pull_requests` (underscore, as every module id), so the spec's `/pull-requests/{id}/build`, `/build-disputes`, `/build-decision` and `/build-health` are `GET /api/v1/pull_requests/prs/:id/build`, `POST .../prs/:id/build-disputes`, `POST .../prs/:id/build-decision`, `GET .../build-health?from&to` and `GET .../build-health/:definition/:branch/runs/:id` (a branch with `/` is URL-encoded).
- **Task 4.1 (evidence):** the build check comes from `work.prDetail`, so the PR, its evidence and Build health never disagree. The evidence is the deciding build (the latest rejected one when the build failed, else the latest of any result) with its failed steps (flat, Stage then Job then Task, each with its `parent`), failed tests, preview and the decision with who raised and decided it. The tool link is returned only for a build that was read (it has a result); a build deleted before capture is `previewOnly` with the label "No evidence". The matched message (`evidence`) re-applies the classifier's infra, cancel and test patterns to the stored messages; `BuildFailureClassifier` is package-private in the connector and modules never import connectors, so the few patterns are duplicated in `BuildService` (a change to one needs the other).
- **403, not 404:** a user who can see neither the author nor reviewed the PR gets 403 `no_access`, as task 4.1 asks, and a PR that does not exist gets the same 403 so the answer never tells whether it exists (the contract matrix's rule). The PR detail route keeps its 404.
- **Task 4.2 (decisions):** Dispute is open to the author and their current direct manager (`reporting_lines`); all.view alone does not dispute. Keep / Remove: the direct manager or all.view; one's own PR is refused through the platform's separation-of-duties action `build.decided` (422 `self_action_refused`, with a "refused" audit entry). Audit events `build.disputed` and `build.decided` carry the build id and the state and attribution before and after. A second dispute is 409 `already_decided`; a dispute on anything but an own break is 422 `not_own_break`. The decision is keyed by the build's source and external id, so a resync of the build row keeps it. After a write the `work.pullRequests` topic is invalidated.
- **Task 4.3 (Build health):** a cached formula `work.buildHealth {from, to}` returns every author's failed-build rows (`BuildHealth.breaks`, each with its author and reviewers) and the nightly regressions; `BuildService` keeps the rows the user may see (all for all.view, else their own, their reports' and the PRs they reviewed) and summarizes them with `BuildHealth.ownBreaks`. Nightly runs are read 90 days before the period for the last green run and flaky marks; no person column is read. Calc nulls reach the client as `{"notApplicable": true}` (e.g. `lastGreen` for a definition never green, `noGreenSince` when a run was green in the period).
- **Commit range:** modules never import connectors, so the on-demand read goes through a new platform hook: `LiveConnector.query(ctx, name, params)` (unsupported by default) and `LiveQueryService` (`ctx.liveQueries()`), which builds the guarded context from the stored connection and caches answers per tool, name and params. `TfsConnector` answers `commitRange {repositoryId, fromCommit, toCommit}` with one `git/commits` GET, first lines only and no author, at most 100 commits. When TFS is not connected or the read fails, the run detail still answers, with `commitRange` null and `rangeUnavailable: true`; the PRs merged into the branch between the two runs' start times come from Pulse's own table, without authors.

## Implementation notes (group 5)

- **Task 5.1 (`BuildHealthActionProvider`, work module):** one provider key `work.build-health`, with per-item keys `work.build-dispute:<build external id>`, `work.build-breaks:<person>`, `work.nightly:<definition>:<branch>` and `work.build-tests-scope:<tool>`. Every item is computed on read, so it clears as soon as its condition ends.
  - Disputes come from `build_disputes` in state `open`: for the author's current direct manager (`reporting_lines`), all of them for all.view, never one's own PR. The action opens the PR detail at its build section (`target.prId`, `target.section = build`).
  - Repeated breaks and nightly regressions read `work.buildHealth` for the last 14 days (today included), so they count exactly what the build check and Build health count: infra, canceled, No evidence and removed failures never count. Breaks are raised for the user's reports (`Reports.of`, everyone for all.view, as the rubber-stamp item).
  - Nightly: red streak of 3 or more with at least one failing test in the latest run (every failing test of a red run has failed since the last green run); all.view only, with no person.
  - Test results unreadable: for `integrations.manage` (Admins), while the connected TFS connection's stored test warnings (V198 `test_warnings`) hold `tfs_test_results_unreadable` and no failed test was synced after the connection was last saved. A sync's own unreadable count is not persisted, so "a later sync reads test results" is read as "a sync stored a failed test"; a period with no failed tests keeps the item until the next connection test.
  - The thresholds (3 breaks, 14 days, 3 runs) are constants in the provider.
- **Task 5.2 (rubber-stamp gating):** no provider change was needed: since task 3.3, `work.prStats` leaves out the reviews of repos whose signals are off, and the item reads it. A unit test pins the gating.

## Implementation notes (group 6)

- **Task 6.1 (pill and filter):** `ReleasePill.vue` shows `→ release ?? targetBranch` in the title cell of the Person tab's PR list and of the Team tab's "Merged without meeting the standard". The release filter is a select on the Person tab's PR card, with the body's `releases` as options; it sends `?release=` and starts over when the person or period changes. Since the list is filtered on the server and the figures are not, the "PRs raised" and "Title standard" tiles keep the period's unfiltered PR count. The Team tab has no filter: its endpoint takes none and the list there is the merged-below-standard PRs only.
- **Task 6.2 (detail):** the build section is `PrBuildSection.vue`. It shows for a failed build (it reads `GET .../prs/:id/build`) and for a build check with an attribution but no failed build (`not_run`, no call). Dispute, Keep and Remove use the shared `FormModal`. The 10-character reason is checked in the client too, under the field. After a write, the section and the detail are read again, and the list reloads. While review signals are off for the PR's repo, reviewers and votes stay, and the comments are replaced by the one-line notice. Checks in `advisory` state (task 3.4) now render as "Advisory" with their reason.
- **N/A reasons on list dots:** `PrViews` rows now carry `why` on an N/A or advisory dot. Without it, the dot's accessible name fell back to "No build policy on the target branch" for every N/A, including Infra/timeout and Not run before merge.
- **E2E:** the component cases patch the answers. The dispute/remove flow inserts a fresh TFS PR for Priya (new id each run, merged June 2026), so no cached calc result is stale and no other suite's period changes. It patches only the PR lists to reach it, and deletes its rows afterwards.
- **Task 6.3 (review signals per repo):** the Team and Person bodies' `reviewSignals` drive the tabs. While every repo is off, the comment and rubber-stamp tiles, the People table's "Comments OK" and "Rubber-stamp" columns, the comment mix and the rewrites are hidden. While some repos are on, the figures show with "Repos with review signals on", since the server already leaves out the repos that are off. Either way, each repo that is off gets the line `<repo> · Review signals off for this repo: …`. On the Person tab only the repos of the person's PRs and reviews get a line. The "by period" history tables (Sprint by sprint, Month by month) have no "Comments OK" or "Rubber-stamp" column (removed as unnecessary there). The Rules preview adds the shared build branches; the review signals mode with its minimum, the description modes per tool and the release pattern were already there (task 3.1).
- **Task 6.4 (Build health tab):** `BuildHealthTab.vue`, the third tab (`?tab=build-health`). It is open to Employees too, who now see the Person and Build health tabs. It reads the chosen sprint or month as `from`/`to`; All is not offered there. Breaks and failing-test links open the PR detail at its build section, and a decision made there reloads the tab. A nightly row opens its latest run in a modal: failed tests marked New failure or Flaky, "more not shown" when truncated, the new failures, the definition's flaky tests and a "Context, not attribution" section. That section holds the commit range and merged PRs, or the reason there are none (same commit, first run, green run, or range unavailable). No person field is rendered in the nightly section.
- **Passed PR builds on Build health (follow-up):** `work.buildHealth` adds `passed`, the PRs whose build check passed (`BuildHealth.passed`, drafts and N/A left out), in the breaks' row shape with `attribution: "passed"`. `BuildService` keeps them as it keeps breaks (own, reports', reviewed; all for all.view) and returns `passedBuilds {passed, judged, builds}`, judged being passed plus counted breaks; `people` rows gain `passed` (judged = passed + own breaks). The tab adds a Passed PR builds KPI (count, pass rate of judged), a Passed column and the pass rate beside Judged PR builds, and Failed / Passed / All chips on the PR builds table (title Failed, Passed or Judged PR builds; a person filters every chip). Nightly regressions show "n green · m failing" by each definition's latest run (canceled and partial runs are neither) with All / Failing / Green chips.
- **Blocking threads off for TFS (follow-up):** the team leaves no review threads on TFS PRs, so "Blocking threads resolved before merge" always passed and inflated PR standard %. A new rule `prThreadsTfs` (boolean, default off) decides the check for TFS PRs; `prThreads` (now labelled "(GitHub)") keeps deciding it for every other tool, as `prDesc` / `prDescTfs` do for the description (`RuleCatalogue.threadsOn`). A rule set without the key reads off for TFS; `PrototypeRules` pins it on so the oracle tests keep the prototype's standard. With it off, a TFS PR is judged on Title, Linked work item, Size, Approvals and Build passed only, and the check leaves the PR detail and the Standard checks card. The PR standard modal labels it "· GitHub only" when it applies to one tool. On Rules, `prThreads` hides with GitHub unused and `prThreadsTfs` with review comments unused (shown again with "Show unused module rules").
- **Spaced Jira keys (follow-up):** a key may be written with spaces around its hyphen (`ABC - 10647`). `TfsMapper.ISSUE_KEY` matches `[A-Z][A-Z0-9]+[ \t]*-[ \t]*\d+` and stores the key normalized (`ABC-10647`); spaces and tabs only, so a heading followed by a `- 3 items` bullet is never a key. `PrViews.JIRA_KEY` drops a spaced key from the rewrite's areas. The `prTitle` default takes `\s*-\s*` in both key positions; the default it replaces (`RuleCatalogue.PR_TITLE_STRICT_KEY`) reads as the new one, like `PR_TITLE_PREVIOUS`. Before this, a title with a spaced key fell through to the description, so such a PR was linked to an unrelated key in its description. Stored keys change at the next sync, which re-reads completed PRs.
- **People · Build health (follow-up to 6.4):** a card between the summary cards and Failed PR builds, one row per author the user may see (themselves and their reports; everyone for all.view; reviewing a PR does not list its author), most own breaks first. `work.buildHealth` now reads every PR of the period, not only failed ones, and adds `judged` per author (`BuildHealth.judged`: build check passed or failed, so N/A, pending and drafts are not judged, as "Clean PR builds"); `BuildHealth.people` gives own breaks (split test / build), judged builds, excluded failures and open disputes. A row filters Failed PR builds to that person, counted and excluded, with a "Person: <name> ×" pill to reset; the filter starts over when the period changes.
- **Task 6.5 (Action center):** the items already rendered `source` as a badge. The test-results item now uses the source "Build health" too, instead of "Integrations", so all four build items carry it (`BuildHealthActionProviderTest` pins it). `targets.js` passes a target's `prId` and `section` as `?pr=&section=`. Pull requests opens that PR's detail and scrolls to its build section (`PrDetailModal` `section` prop), and closing the detail drops both from the address.
