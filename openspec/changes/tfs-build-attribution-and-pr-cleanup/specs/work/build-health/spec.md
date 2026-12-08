# Spec Delta

## Purpose

Defines how Pulse captures build and test failure evidence from the source tool before the tool deletes it, classifies each failure by cause, keeps own PR breaks apart from nightly regressions on shared branches, lets managers keep or remove a break, and summarizes build health on the Pull requests page.

## ADDED Requirements

### Requirement: PR build evidence
On each sync, the system SHALL store the build behind every Build policy evaluation of a synced pull request: build id, definition, state, start time, whether the policy is blocking, whether the evaluation is stale or expired, and the tool's output preview (job, task, first errors).

#### Scenario: Build already gone at first sync
- **WHEN** a policy evaluation names a build the tool no longer has
- **THEN** the build is stored from the evaluation and its preview alone

### Requirement: Failed build detail
While a failed build still exists in the tool, the system SHALL store its failed timeline records (stage, job or task, name, error messages) and its failed test cases (automated test name, error message, test run name). Stored detail SHALL stay after the tool deletes the build, and a build whose detail is complete SHALL NOT be read again.

#### Scenario: Build deleted by the tool
- **WHEN** a PR build failed, was synced while it existed, and the tool later deletes it
- **THEN** its failed steps and failed tests are still shown on the PR

#### Scenario: Test failures listed
- **WHEN** a failed build's test run has 1 failed test of 8
- **THEN** the failed test's automated test name and error message are stored with the build

#### Scenario: Many failed tests
- **WHEN** a failed build has 450 failed tests
- **THEN** the first 200 are stored and the build is marked as having more failed tests than shown

### Requirement: Nightly and CI builds
The system SHALL read the project's scheduled and continuous-integration builds incrementally, with the same failure detail, on the shared branches only. The shared branches SHALL be a Rules list, default `master`, `main` and `dev`. The system SHALL NOT read manual builds for nightly regressions.

#### Scenario: Nightly run read
- **WHEN** a scheduled build on `master` finishes failed between two syncs
- **THEN** the next sync stores it with its failed steps and failed tests

#### Scenario: Manual build ignored
- **WHEN** a person queues a build by hand on a feature branch
- **THEN** it is not stored for nightly regressions

#### Scenario: Branch outside the list
- **WHEN** a scheduled build runs on a feature branch that is not in the shared branches list
- **THEN** it is not stored, and none of its detail is read

### Requirement: Failure category
The system SHALL give every failed build exactly one category, by the first rule that matches, in this order:
- `infra` (Infra/timeout): the agent timed out, was lost or ran out of resources
- `canceled`: the build or its job was canceled
- `test`: tests failed
- `build_script` (Build/script): any other failed step with an error
- `unknown` (No evidence): nothing was captured

#### Scenario: Agent timeout
- **WHEN** a build's job was canceled because it ran longer than the agent's maximum time of 120 minutes
- **THEN** the category is `infra`, not `canceled`

#### Scenario: Test failure
- **WHEN** the failed step is the test-results publish step and the test run has failed tests
- **THEN** the category is `test`

#### Scenario: Manual cancel
- **WHEN** a person canceled the build
- **THEN** the category is `canceled`

#### Scenario: Deleted before capture
- **WHEN** a build was deleted by the tool before any sync read it, and its policy preview has no errors
- **THEN** the category is `unknown`, shown as "No evidence"

### Requirement: Failure category evidence
The category SHALL be shown with the evidence it came from. A build SHALL be `unknown` only when no timeline, test run or preview error was ever captured for it. Compile and restore errors SHALL NOT be told apart.

#### Scenario: Evidence shown
- **WHEN** a user opens a failed build of category `infra`
- **THEN** the error message that matched, such as the agent timeout text, is shown with the category

### Requirement: Own PR break
A failed build of a pull request's deciding Build policy SHALL count as an own PR break of the PR's author only when its category is `test` or `build_script` and no manager removed it, or when a manager kept it. Builds of category `infra`, `canceled` or `unknown` SHALL NOT count against the author unless a manager kept them.

#### Scenario: Timeout not blamed
- **WHEN** a PR's blocking build failed with category `infra`
- **THEN** it is not an own PR break, and it is shown with the badge "Infra/timeout, not counted"

#### Scenario: No evidence not blamed
- **WHEN** a PR's blocking build failed with category `unknown`
- **THEN** it is not an own PR break, and it is shown with the badge "No evidence, not counted"

### Requirement: Nightly regressions
The system SHALL show, per build definition and shared branch, the last green run, the current red streak, the failing tests of the latest run, the tests that newly failed compared with the previous run, and the flaky tests. A test SHALL be marked flaky on a definition when it failed on a commit that the same definition also built green.

#### Scenario: Never green
- **WHEN** a definition has had no green run in the shown period
- **THEN** nightly regressions show "no green run since" the period start, with its failing tests

#### Scenario: Same commit turns red
- **WHEN** a nightly definition builds commit X green, then builds the same commit X red with one failed test
- **THEN** that test is marked flaky

### Requirement: Nightly regressions are not attribution
For a red run with new commits since the previous run, the system SHALL show the commit range and the pull requests merged into the branch in it, labelled as context. Nightly regressions SHALL NOT name a person as the cause and SHALL NOT feed any person's score.

#### Scenario: No author penalty
- **WHEN** a nightly run turns red after two pull requests were merged into its branch
- **THEN** both pull requests are listed as context, and neither author's PR standard changes

#### Scenario: Same commit has no range
- **WHEN** a red run built the same commit as the previous run
- **THEN** no commit range or pull request is shown for it

### Requirement: Disputing an own PR break
The author of a pull request, and only the author, SHALL be able to dispute an own PR break with a written reason of 10 or more characters; their direct manager decides it, or Keeps or Removes the build without a dispute. A disputed break SHALL keep counting until a manager decides it. Raising a dispute SHALL be audited.

#### Scenario: Author disputes
- **WHEN** an author disputes a `test` break with the reason "test is flaky on the shared agent"
- **THEN** the PR shows the badge "Disputed", the break still counts, and the author's direct manager gets an Action center item

### Requirement: Keeping a build failure
The author's direct manager or a holder of all.view SHALL be able to Keep a PR's failed build, with or without an open dispute, giving a reason of 10 or more characters. A kept failure SHALL count as an own PR break, whatever its category.

#### Scenario: Keep a no-evidence failure
- **WHEN** a manager keeps a `No evidence` failure with the reason "confirmed broken compile with the author"
- **THEN** the build check fails, and the badge reads "Kept"

### Requirement: Removing a build failure
The author's direct manager or a holder of all.view SHALL be able to Remove a PR's failed build, with or without an open dispute, as `infra`, `canceled` or `flaky`, giving a reason of 10 or more characters. A removed failure SHALL NOT count.

#### Scenario: Flaky test removed
- **WHEN** a manager removes a disputed `test` break as `flaky`
- **THEN** the PR's build check shows N/A "Removed by manager: flaky", the badge reads "Removed", and it is not counted

### Requirement: Build decision rules
A person SHALL NOT keep or remove a failure on their own pull request. A decision SHALL survive later syncs, SHALL be replaceable by a later decision, and every decision SHALL be audited.

#### Scenario: Own PR
- **WHEN** a Manager opens their own pull request's failed build
- **THEN** the Keep and Remove controls are absent, and the API returns 422

#### Scenario: Resync keeps the decision
- **WHEN** a removed build is read again by a later sync
- **THEN** the removal still applies

### Requirement: Build health summary
The Pull requests page SHALL have a Build health tab with two sections:
- **Own PR breaks:** for the period, counted breaks by category, excluded failures by reason (Infra/timeout, Canceled, No evidence, Removed), open disputes, and the most frequent failing tests, each linking to its PR
- **Nightly regressions:** one row per definition and shared branch, with last green, red streak, failing count and flaky count, and a run detail

#### Scenario: Summary counts
- **WHEN** a Manager opens Build health for a period with 4 test breaks, 2 build/script breaks and 5 agent timeouts
- **THEN** own PR breaks show 6 counted and 5 excluded as Infra/timeout

### Requirement: Build evidence visibility
Build evidence for a pull request SHALL be visible to those who can see that pull request. Own PR breaks in the summary SHALL be listed only for pull requests the user can see. Nightly regressions SHALL be visible to every user who can open the Pull requests page. Error messages and test names SHALL be stored as the tool reports them, truncated to a fixed length.

#### Scenario: Peer's PR
- **WHEN** an Employee opens the build evidence of a peer's pull request through the API
- **THEN** the API returns 403
