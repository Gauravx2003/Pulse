# Proposal

## Why

Release management asked who breaks the build and the tests. Today Pulse can't answer that fairly. A PR's build check reads only the TFS `Build` policy result, and every `rejected` counts against the PR's author. A read-only probe of the live Azure DevOps Server 2020 on 2026-12-04 found three problems:
- **Many "failed" PR builds are not the author's fault.** 25 rejected Build policy evaluations were checked:
  - 9 carried an output preview, and 8 of those 9 were agent timeouts ("ran longer than the maximum time of 120 minutes") or manual cancels
  - the other 16 had no preview at all
- **The evidence disappears.** All 12 builds behind recent rejected PR policies (10 to 17 days old) were already deleted by retention (404), together with their timelines and test runs. Only the policy evaluation's `context` remains.
- **Nightly failures can't be traced to a PR.** Over 60 days:
  - 16 of 19 scheduled (nightly) definitions were never green
  - most nightly runs rebuild the same commit
  - of 54 red nightly runs with new failed tests, 49 had the same commit as the run before (flaky)
  - the other 5 had no PR merged into the branch in the range
  - CI builds after merge are rare (5 in 30 days, all on `master`), and the release branches have none

The same probe shows what is reliable. A build that still exists has a timeline whose error text separates test failures, build/script errors, agent timeouts and cancels. Test failures publish test runs with each failed test's name (`automatedTestName`) and error message (35 recent failed builds checked: 17 test, 9 build/script, 8 infra/timeout, 1 gone).

The live server is not reachable for further probes while this change is planned (no VPN), so the planned `builds/{id}/changes` probe is skipped. Build capture is designed and tested against anonymized fixtures built from the 2026-12-04 probe. The PR cleanup is checked against the 198 TFS PRs already in `pulse_live`.

The PR pages carry noise from defaults that don't match how the team works (198 live PRs, 30 days, 3 repos):
- **Review comments:** 11 human review comments in total: 2 on 2 PRs in one repo, 9 on 2 PRs in another, 0 in the third. So 97 of the 98 approvals on PRs over 200 lines count as rubber-stamps, and the comment panels are empty.
- **Description template:** 32 of 198 descriptions have a `Summary` or `Problem` heading, and 143 have no headings at all. The team does not use a template.
- **Title:** the team writes `ObserveOps 10.0.3 | MOTADATA-XXXX | Area | summary`. 138 titles carry a Jira key, but the default pattern fails 3 of them, which use one `|` (`ObserveOps 10.0.3 | MOTADATA-XXXX - summary`). The 60 untagged titles (for example `PIPLINE UPDATES`, `Unity chages`) fail, as they should. The suggested rewrite uses the conventional-commit format, which the team doesn't use.
- **Release:** the release is in the title (134 of 198 titles carry a version such as 10.0.3 or 8.2.10), while the TFS target branch is `master` (93), `dev` (42), `main` (6) or a feature branch. The PR list shows neither.

## What Changes

**Build evidence captured at sync time (TFS connector, 15-minute sync)**
- **Every PR build:** for each Build policy evaluation, the connector stores:
  - the build id, definition, state, start time and whether it is stale or expired
  - the output preview (job, task, first errors)
- **While the build still exists, the connector also stores:**
  - its failed timeline records (stage, job, task, error messages)
  - its failed test cases (`automatedTestName`, `errorMessage`), capped per build
- **Nightly and CI builds:** scheduled and CI builds on the shared branches (a Rules list, default `master`, `main`, `dev`) are read incrementally, with the same failure detail.
- **Failure category:** each failed build gets one category, from the error text and result: `test`, `build_script` (Build/script), `infra` (Infra/timeout: agent timeout, lost agent, no resources) or `canceled`. A build deleted before any evidence was captured gets `unknown` (No evidence).
- **PAT checklist:** **Test Management (Read)** is added to the PAT scopes. The connection test warns when test results can't be read and the token lacks that scope.

**Fair attribution**
- **Own PR breaks:** a failed blocking PR build counts against the PR's author only when its category is `test` or `build_script`. `infra`, `canceled` and `unknown` show the build check as **N/A** with the reason and are left out of the score.
- **Blocking policies decide:**
  - The build state comes from **blocking** Build policies. Optional policies count only when a PR has no blocking build policy.
  - A completed PR whose blocking build never finished shows **"Not run before merge"** as N/A. It is listed under merged-without-standard and is not counted as a failure.
- **Nightly regressions:** scheduled and CI failures on the shared branches are shown per definition and branch: last green, red streak, failing tests, new failures and flaky tests. They never name or score a person. A red run's commit range and the PRs merged in it are shown as context only.
- **Dispute / Keep / Remove:**
  - **Dispute:** the author of a PR (or their manager) disputes a counted own PR break with a reason.
  - **Keep / Remove:** the author's direct manager or a holder of `all.view` decides, never on their own PR. **Keep** confirms that the break counts. **Remove** excludes it as `infra`, `canceled` or `flaky`. A manager can also Keep a `No evidence` break to count it, or Remove a break that nobody disputed.
  - **Lasting:** a decision survives later syncs and is audited.

**Pull request pages, adjusted to the team's workflow**
- **Review signals (auto):** the review-comment mix, comment panels and rubber-stamp turn on per repo only when, in the period, 5 or more of that repo's PRs have a human review comment (Rules: mode `auto | on | off`, default `auto`, and the minimum). Below that:
  - the figures are hidden on the Team, Person and PR detail views and feed nothing
  - the views show one line instead, for example "Review signals off for this repo: 9 human comments on 2 PRs in this period"
  - an empty comment panel in the PR detail collapses to "No review comments"
- **Description check per tool:** the check has three modes: **required**, **advisory** and **off**. The default is **off** for TFS and stays **required** for GitHub.
- **Title:** the default pattern requires a Jira key and accepts the team's format (`ObserveOps 10.0.3 | MOTADATA-XXXX | …`, including the single-`|` and `||` and `:-` variants) or the conventional-commit format. Untagged titles still fail. The suggested rewrite follows the team's format.
- **Release pill:**
  - **On every PR row and in the detail:** a pill shows the release from the title (`→ 10.0.3`, `→ 8.2.10`), with the TFS target branch as the fallback (`→ master`). The PR detail also shows the target branch.
  - **Filter:** the PR list can be filtered by release.
  - **Rules:** the version pattern is a Rules value.

**Where it shows**
- **PR Detail Modal:** the build section shows failed stages, jobs and tasks with their errors, the failing test names with their error messages, an attribution badge (Own PR break, Infra/timeout, Canceled, No evidence, Not run before merge, Disputed, Kept, Removed), and the Dispute, Keep and Remove controls by permission.
- **Pull requests › Build health:** a summary of own PR breaks in the period (counted and excluded, by category, with the top failing tests) and of nightly regressions per definition and branch.
- **Action center:** high-signal items only:
  - a build dispute awaiting your decision
  - a report with 3 or more counted own PR breaks in 14 days
  - a shared-branch definition red for 3 or more runs with new failing tests (all.view, no person)
  - test results unreadable for lack of the Test Management (Read) scope (Admins)

  Rubber-stamp items are raised only for repos whose review signals are on.

## Out of scope

- Naming or scoring a person for a nightly or CI break on a shared branch. The probe shows that this can't be done reliably today. It can be reconsidered once the team runs post-merge CI on target branches.
- The `builds/{id}/changes` probe and any other new live probing. It is deferred to the integration check (tasks group 9), to be run once on VPN.
- Telling compile errors from restore/dependency errors. Task names are custom and messages are generic ("Build failed.", exit codes).
- Re-running, retrying or commenting on builds. Pulse stays read-only.
- Recovering detail for builds that were already deleted before this change ships. Those show `No evidence` unless their policy preview says otherwise.
- TFS release pipelines (classic Release Management) and test plans.

## Capabilities

### New Capabilities

- `work/build-health`: build failure evidence captured from the source tool (PR, nightly and CI builds), the failure categories, failed test cases, own PR breaks and nightly regressions, the Build health summary, and Dispute / Keep / Remove.

### Modified Capabilities

- `work/pull-requests`:
  - the build check counts only own PR breaks, uses blocking policies, and has "Not run before merge"
  - review signals in auto mode per repo
  - the description check modes, per tool
  - the title default and the team-format suggested title
  - the release pill on every row and the filter
  - the PR detail's build section and attribution badge
- `admin/integrations-connectors`:
  - TFS build and test reads and the Test Management (Read) scope in the PAT checklist and connection test
- `insight/action-center`:
  - build-health triggers, and rubber-stamp items only where review signals are on

## Impact

- **Connector** (`backend/modules/connectors/tfs/`):
  - new reads: build, timeline, test runs and failed results, and scheduled and CI builds (all GET)
  - richer policy evaluation mapping
  - a failure classifier
  - new anonymized fixtures under `backend/src/test/resources/live-fixtures/tfs/`, built from the 2026-12-04 probe
- **Database (work, additive):**
  - `build_runs` (one row per build: definition, reason, branch, commit, result, category, preview, linked PR)
  - `build_failed_steps`
  - `build_test_failures`
  - `build_disputes` (Dispute / Keep / Remove)
  - views resolving the account ids
  - Work module migrations already reach V399, the top of the range, so this one takes the free lower number in the live range (V389). The runner applies a lower pending version with a warning.
- **Calc:** `PrStandard`'s build check (categories, blocking policies, decisions); the review signals gate per repo; the description modes per tool; the title default and rewrite; the release extraction. `RuleCatalogue` gets `prReviewSignals`, `prReviewSignalsMinPrs`, `prDesc` and `prDescTfs` modes, `prReleasePattern`, `buildHealthBranches` and a new `prTitle` default.
- **API:**
  - build health (summary, nightly regressions per definition and branch, run detail)
  - a PR's build evidence
  - dispute, keep and remove, audited
  - the PR list's `release` filter
- **Action center:** a new `BuildHealthActionProvider`, and the existing rubber-stamp trigger gated by review signals.
- **Frontend:** the PR list (release pill on every row, filter), the PR Detail Modal (build section, attribution badge, Dispute / Keep / Remove, collapsed comment panel), the Team and Person tabs (review signals per repo), the Rules screen, and a new Build health tab on the Pull requests page.
- **External systems:** extra read-only GET calls each sync: a build, timeline and test results per new failed build (about 15 nightly builds a day and a few PR builds), plus policy evaluations as today.
- **Docs:** `docs/live-connectors.md` (PAT scopes with Test Management (Read), failure categories, own PR breaks vs nightly regressions, Dispute / Keep / Remove).
- **Privacy:** error messages and test names are stored as the tool reports them, truncated, and shown only to those who can see the PR or the Pull requests page. Fixtures stay anonymized.
- **Order:** this change builds on `tfs-live-connector`. Archive that change first, because both modify `work/pull-requests`.
