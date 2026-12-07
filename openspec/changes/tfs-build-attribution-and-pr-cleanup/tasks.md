# Tasks

Every task that adds a handler, service or repository follows the Vert.x & Java Coding Standards in
`openspec/changes/pulse-v1-baseline/design.md` (Decision 1). This change builds on `tfs-live-connector`.
Groups 1 to 8 need no VPN. Group 9 needs the live TFS server.

## 1. Schema

- [x] 1.1 Add work migration `V389__build_runs.sql` (additive, design decision 1):
  - `build_runs`, `build_failed_steps` and `build_test_failures`, as ingest tables (`source`, `external_id`, `synced_at`), with `tests_truncated` on `build_runs`
  - `build_disputes` (app-owned: state `open | kept | removed`, `removed_as`, raised and decided by, reasons)
  - no change to `pull_requests.build_state`: "Not run before merge" is `pending` on a `Completed` PR, judged in calc (design decision 1)
  - views resolving `requested_for_account_id`

  Verify: `scripts/check-migration-versions.sh` passes; a migration test applies V389 on a fresh DB (where it runs before V399) and on a DB where V399 is already applied (out of order); and ingesting a sample batch into each new table succeeds.

## 2. Connector: build evidence (fixtures only)

- [x] 2.1 Add the pure `BuildFailureClassifier` (design decision 3).
  - Ordered rules: `infra`, `canceled`, `test`, `build_script`, `unknown`.
  - Inputs: result, failed records with messages, test-run counts, preview.

  Verify: one unit test per pattern and per ordering case, using messages anonymized from the 2026-12-04 probe:
  - a 120-minute agent timeout is `infra` even though the Job is canceled
  - a person's cancel is `canceled`
  - "test failures detected" is `test`
  - "Build failed." is `build_script`
  - an empty preview with no build is `unknown`
- [x] 2.2 Map Build policy evaluations to `build_runs` records (build id, definition, blocking, stale or expired, preview, PR reference). Change `TfsMapper.buildState` to use blocking policies first and to keep `pending` for a completed PR whose deciding build never finished, which calc reads as `not_run` (design decisions 1 and 4).

  Verify: mapper tests cover:
  - blocking approved with optional queued → `passed`
  - blocking queued on a completed PR → `pending` (judged `not_run` by task 3.2)
  - optional only → judged as before
  - `TfsMapperPrTest` updated, with the reason recorded for each moved expectation
- [x] 2.3 In `TfsReader`, capture build detail once per build (design decision 2):
  - lookup of stored `build_runs`
  - `GET builds/{id}`, where 404 keeps the preview
  - timeline (an empty body counts as no records)
  - test runs by `buildUri`, and failed results (`automatedTestName`, `errorMessage`) capped at 200 with `tests_truncated`
  - the error messages truncated

  Verify: `TfsSyncTest` with new anonymized fixtures:
  - a failed PR build captured with its stage and task and 2 failed tests
  - a deleted build (404) stored from its preview
  - 450 failed results stored as 200 with `tests_truncated`
  - a second sync makes no build calls for a complete row
  - every request is a GET with the pinned API version
- [x] 2.4 Read scheduled and CI builds since `cursor − 24 h` (a full read uses `fullReadDays`). Filter them to `buildHealthBranches` before any detail read, then read the same detail for failed ones (design decision 2).

  Verify: a fixture test with 4 builds:
  - the nightly green-then-red pair on `master` on the same commit is stored with the red run's failed test
  - a manual build is not stored
  - a scheduled build on a feature branch is not stored and gets no detail call
  - re-reading the overlap changes nothing (ingest counts unchanged)
- [x] 2.5 Connection test and PAT checklist:
  - the test probes `test/runs`, and a 401 there passes with the Test Management (Read) warning, recorded on the connection for task 5.1
  - the form help and `requiredScopes` list the five Read scopes

  Verify: `TfsConnectorTest` cases for the warning and the help text; `IntegrationsRoutesTest` shows the warning in the test answer.

## 3. Calc and Rules

- [x] 3.1 `RuleCatalogue`:
  - `prReviewSignals` (`auto | on | off`, default `auto`) and `prReviewSignalsMinPrs` (default 5)
  - `prDesc` as `required | advisory | off` for GitHub (default required; a stored `true` reads as required, `false` as off), and the new `prDescTfs` (default off)
  - the new `prTitle` default (design decision 7)
  - `prReleasePattern` (default `\b\d+\.\d+\.\d+\b`, validated as a regex)
  - `buildHealthBranches` (list, default `master, main, dev`)
  - Rules screen fields with help text

  Verify: `RuleCatalogueTest` for the defaults, the boolean read-back, an invalid pattern refused with 422, and a stored custom `prTitle` kept; the Rules screen renders the new fields (component test).
- [x] 3.2 `PrStandard` build check (design decision 4):
  - the manager decision first: `kept` fails and `removed` gives N/A with `removed_as`
  - then the category: `test` and `build_script` fail (own break); `infra`, `canceled` and `unknown` give N/A with a reason
  - `not_run` (`pending` on a `Completed` PR) gives N/A "Not run before merge" and merged-without-standard
  - the result carries `attribution` and, on a fail, the failed tests

  Verify: unit tests for each category, an open dispute (still counts, `disputed`), kept `unknown`, removed `test`, and `not_run`; seed-dependent tests (`Track2SeedTest`, `DisciplineTest`) updated, with the reason recorded for each moved value.
- [x] 3.3 Review signals per repo (design decision 7): `PullRequestService` computes `signalsOn` per repo for the period (auto, on, off). `PrStandard`, the comment mix and the rubber-stamp feeds (Collaboration, appraisal evidence, achievements) use only PRs from repos with signals on. Payloads carry `reviewSignals: [{repo, on, humanComments, prsWithComments}]`.

  Verify: unit tests:
  - auto with 9 comments on 2 PRs → off, with no rubber-stamp for a silent 350-line approval and no feed value
  - auto with 5 commented PRs → on, as today, subject to `prMinSample`
  - forced on and off
  - two repos in one Team view, one on and one off
- [x] 3.4 Description modes per tool: `PrStandard` reads `prDescTfs` for TFS PRs and `prDesc` for GitHub. Advisory shows the result and the headings found and is not counted; required is scored as today; off hides the check.

  Verify: unit tests for the three modes on each tool, including the TFS default off and "Advisory: no Summary or Problem heading".
- [x] 3.5 Title rewrite in the team convention (`PrViews.titleRewrite`): the product comes from the title, else the repo's most common product among the period's passing titles, else `<Product>`; then `<ver>` and `<KEY>` placeholders (design decision 7).

  Verify: `PrViewsTest`:
  - the spec's variant and single-`|` titles pass
  - `PIPLINE UPDATES` and `Unity chages` fail, and the first is rewritten as `ObserveOps <ver> | <KEY> | PIPLINE UPDATES` given ObserveOps titles in the repo
  - a keyless team title is rewritten with `<KEY>`, or with the key from the description or branch
  - conventional titles still pass
- [x] 3.6 Release: compute each PR's release from the title with `prReleasePattern` (the target branch as fallback) in `PullRequestService`, return `release` and `target_branch` on every row, and add the `release` filter to the PR list endpoint.

  Verify: service tests for a release from the title, the branch fallback and filtering; changing the Rules pattern changes the release without a resync.

## 4. API: build evidence, decisions, build health

- [x] 4.1 `GET /api/v1/pull-requests/{id}/build`: the deciding build, category, attribution, failed steps (stage, job, task, errors), failed tests, decision state and a tool link while the build exists. Visibility as the PR.

  Verify: route tests: the author and their manager get 200, a peer Employee gets 403, and a deleted build returns preview-only evidence marked "No evidence" or with the preview's errors.
- [x] 4.2 Dispute, Keep and Remove (design decision 6):
  - **Dispute:** `POST /api/v1/pull-requests/{id}/build-disputes`, by the author or their direct manager, only on an own break, reason of 10 or more characters.
  - **Keep or Remove:** `POST /api/v1/pull-requests/{id}/build-decision` `{decision, removed_as?, reason}`, by the direct manager or all.view, never on their own PR (422). Remove needs `removed_as`.
  - All calls are audited.

  Verify: route tests for each permission case, the 422 on their own PR, Remove without `removed_as` (422), Keep on `unknown`, a replaced decision, the audit entries, and a resync keeping the decision.
- [x] 4.3 `GET /api/v1/build-health?from&to`:
  - own PR breaks: counted by category, excluded by reason, open disputes, top failing tests, each listed only when the user can see the PR
  - nightly regressions per definition and shared branch: last green, red streak, latest failed tests, new failures, flaky tests

  `GET /api/v1/build-health/{definition}/{branch}/runs/{id}` returns a red run's commit range and the PRs merged in it (on-demand `git/commits` read, cached per pair).

  Verify: route tests on fixture data:
  - same-commit red marks the test flaky and lists no PRs
  - a never-green definition shows "no green run since"
  - no person field appears in a nightly regressions response
  - an Employee sees only their own PRs among the breaks
  - every user who can open Pull requests gets 200

## 5. Action center

- [x] 5.1 Add `BuildHealthActionProvider` (work module, design decision 8) with the four triggers and their keys: dispute awaiting decision (Medium, direct manager and all.view), repeated own PR breaks (3 in 14 days, Low, manager), nightly regression (red streak of 3 or more with a new failing test, Medium, all.view only, no person) and test results unreadable (Low, Admins). Register it in the work module.

  Verify: provider unit tests for each trigger and threshold edge (2 breaks and 3 breaks; 2 red runs and 3), timeouts raising nothing, a removed break not counting, a nightly item hidden from a Manager without all.view, and an item clearing once its condition ends.
- [x] 5.2 Gate `RubberStampActionProvider` on review signals per repo.

  Verify: unit test: with signals off for the repo, no item; with them on, the item as today.

## 6. Frontend

- [x] 6.1 PR list:
  - the release pill on every row (`→ 10.0.3`, or `→ master` as fallback)
  - the release filter

  Verify: component tests, plus `frontend/e2e/pull-requests.spec.js` cases for the pill and the filter.
- [x] 6.2 PR Detail Modal:
  - the target branch
  - the comment panel hidden while review signals are off for the repo, and "No review comments" for an empty list
  - the build section: category, attribution badge, failed stages, jobs and tasks with errors, failing tests (with "more not shown" when truncated), N/A reasons, and the Dispute, Keep and Remove controls by permission

  Verify: component tests for each badge state, and an e2e flow: dispute as the author (badge Disputed), remove as the manager as flaky (check turns N/A, badge Removed).
- [x] 6.3 Review signals per repo on the Team and Person tabs: hide the comment classes, mix and rubber-stamp for repos with signals off and show the one-line notice per repo. On the Rules screen, show the review signals mode and minimum, the description modes per tool, the release pattern and the shared branches.

  Verify: component tests for off, on and mixed repos, and a screen check as Admin and as Manager.
- [x] 6.4 Build health tab on the Pull requests page:
  - the own PR breaks summary (counted by category, excluded by reason, disputes, top failing tests)
  - the nightly regression rows (last green, streak, failing count, flaky count)
  - a run detail with failed tests, new failures, and the commit range and merged PRs labelled "context, not attribution"

  Verify: component tests, and a screen check as Manager and as Employee.
- [x] 6.5 Action center: render the build items with the source badge "Build health". The dispute item opens the PR Detail Modal at the build section.

  Verify: component test for each item type, and the dispute item's action.

## 7. Docs

- [ ] 7.1 `docs/live-connectors.md`, in the TFS section:
  - the PAT scopes with Test Management (Read)
  - what is captured and when, and the shared branches
  - the failure categories with example messages
  - own PR breaks vs nightly regressions, and why nightly breaks are not attributed
  - Dispute / Keep / Remove and who decides
  - the Action center build items

  Verify: a follow-through of the runbook against the fixture server succeeds as written.

## 8. Offline check on pulse_live (no VPN)

- [x] 8.1 With the backend on `pulse_live` (198 TFS PRs), check the PR cleanup against design decision 9:
  - titles: 138 pass and 60 fail
  - review signals: off in all 3 repos, with 0 rubber-stamps shown and no rubber-stamp Action center items
  - TFS description check: off
  - a pill on every row: release on 134, target branch on 64
  - the comment panel hidden in the PR Detail Modal

  Record only aggregate counts in the task note. No names, repos or real keys.

  Done 2026-12-06 on a throwaway local copy of `pulse_live`, so the live DB itself was never changed. The copy applied V198 and V389, and the backend and screens ran from this branch. All figures match:
  - **Coverage:** 124 of the 198 PRs show in a person's view (authored or reviewed). The other 74 have authors who match no person.
  - **Titles:** with the effective pattern from `/standard` (the stored S101 pattern read as the new default), 138 of 198 pass and 60 fail. The API's title verdict agrees with the pattern on all 104 visible rows that carry the check.
  - **Review signals:** off in all 3 repos, at 2, 0 and 2 PRs with comments (minimum 5). Team and person stamps are 0. The Action center has 150 items, none of them `pull_requests.rubber-stamp`, and no provider is unavailable.
  - **Description:** the modes are TFS `off` and GitHub `required`. No row carries a `desc` check.
  - **Pills:** of 198, 134 take the release from the title and 64 the target branch, and none is left without a pill. On the API rows that is 70 and 54, with the same rule as the pill (a calc-null release falls back to the branch).
  - **Detail Modal:** checked in a browser on a PR whose repo has human comments. The comments are hidden, with one "Review signals off" line, and reviewers and votes stay.
  - **Bug fixed:** a reviewer whose account matches no person rendered `{ "notApplicable": true }` as the name. `PrDetailModal` now shows `—` (regression case in the `pull-requests.spec.js` 6.2 test).

## 9. Integration check (needs VPN)

- [ ] 9.1 Against the real server, locally only:
  - sync once, and review the sync log counts for `build_runs`, `build_failed_steps` and `build_test_failures`
  - check the category mix of failed PR and nightly builds against 5 builds' timelines in the API
  - confirm that one agent-timeout PR shows build N/A and one test-failure PR fails with its tests listed
  - confirm the flaky marking on one same-commit red nightly run
  - confirm the commit range for one red run with new commits (the deferred `builds/{id}/changes` and commits probe)
  - confirm the test-results read with and without Test Management (Read) on the token

  Record only aggregate counts in the task note. Build health is announced only after this passes.

## Workflow follow-up

- Archive `tfs-live-connector` first: both changes modify `work/pull-requests` ("PR standard checks", "Pending checks"), and this change's text includes that one's.
- Archive this change after review, and check that the `work/build-health` capability is created.
