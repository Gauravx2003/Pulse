# Spec Delta

## MODIFIED Requirements

### Requirement: PR standard checks
The system SHALL judge each pull request against seven checks: title pattern, a linked work item, the description template, size, approvals, build passed, and blocking threads resolved before merge. The title pattern, the description headings, the size limit and the approvals SHALL be Rules values. Each check SHALL be switchable in Rules. The description check SHALL have three modes, set separately for TFS and GitHub pull requests: required (scored), advisory (shown with the headings found, not scored) and off. The shipped defaults SHALL be:
- title: a Jira key is required anywhere in the title, in either `WORKITEM type(scope): summary` or the team convention `Product ver | KEY | Area | summary`, which needs at least one `|` separator and also accepts `||` and `:-`, with `-`, `:-` or a space between product and version
- description: off for TFS, and required for GitHub, with a `Summary` or `Problem` heading
- size: 400 changed lines or fewer
- approvals: 1

A failing title SHALL get a suggested rewrite in the team convention, filled from the PR's product, release, work item and title, with `<Product>`, `<ver>` and `<KEY>` where a part is unknown.

#### Scenario: Title fails
- **WHEN** a title is "fixed stuff."
- **THEN** the title check fails and a suggested rewrite is shown

#### Scenario: Team title convention passes
- **WHEN** a title is `Product 10.0.3 | ABC-123 | Search | Export times out on long windows`
- **THEN** the title check passes with the default pattern

#### Scenario: Separator variants pass
- **WHEN** titles are `Product:- 10.0.3 || ABC-123 || PROD | Add a device type` and `Product-10.0.3 | ABC-123 | NCM | Fix backup`
- **THEN** both pass the title check with the default pattern

#### Scenario: Single separator passes
- **WHEN** a title is `ObserveOps 10.0.3 | MOTADATA-1234 - Session export`
- **THEN** the title check passes with the default pattern

#### Scenario: Untagged titles fail
- **WHEN** titles are `PIPLINE UPDATES` and `Unity chages`
- **THEN** both fail the title check, and the suggested rewrite for the first is `ObserveOps <ver> | <KEY> | PIPLINE UPDATES` when ObserveOps is the repo's most common product in the period

#### Scenario: Missing key still fails
- **WHEN** a title is `Product 10.0.3 | Search | Export times out` with no Jira key
- **THEN** the title check fails, and the suggested rewrite is `Product 10.0.3 | <KEY> | Search | Export times out`, with the key taken from the description or branch when one is found

#### Scenario: Problem heading accepted
- **WHEN** the description check is required and a description has a `## Problem` heading and no Summary, testing or risk heading
- **THEN** the description check passes with the default headings

#### Scenario: TFS description check off by default
- **WHEN** a TFS pull request has no description headings and the shipped Rules apply
- **THEN** the description check is not shown and not counted

#### Scenario: Advisory description
- **WHEN** the TFS description check is set to advisory and a PR description has no headings
- **THEN** the PR detail shows the description check as "Advisory: no Summary or Problem heading" and the check is not counted in PR standard %

### Requirement: Pending checks
A check that cannot be judged yet SHALL show Pending and be left out of the score. A check that does not apply to a pull request SHALL show N/A, with the reason, and be left out of the score. PR standard % SHALL be passed over judged checks, averaged across PRs, with a target of 85%.

#### Scenario: Open PR
- **WHEN** a PR is open with no build result
- **THEN** the build check is Pending and not counted

#### Scenario: No build policy on the target branch
- **WHEN** a TFS pull request targets a branch that has no build policy
- **THEN** the build check shows N/A, never Pending, and is not counted

### Requirement: Review comment standard
The system SHALL classify comments as Standard, No label, Needs a reason or Too short using conventional-comment labels and a reason, requiring 20 or more characters for issue, suggestion and todo, and SHALL show a suggested rewrite for non-standard comments. The comment mix SHALL be shown, and SHALL feed other figures, only for pull requests in repos whose review signals are on.

#### Scenario: Short issue comment
- **WHEN** review signals are on for the repo and an "issue:" comment has 8 characters
- **THEN** it is classed Too short

### Requirement: Rubber-stamp
For a pull request in a repo whose review signals are on, the system SHALL flag an approval of a PR over 200 lines with no comment as a rubber-stamp. In a repo whose review signals are off, rubber-stamps SHALL NOT be shown, counted or raised in the Action center.

#### Scenario: Large PR approved silently
- **WHEN** review signals are on for the repo and a reviewer approves a 350-line PR without commenting
- **THEN** it counts as a rubber-stamp for that reviewer

#### Scenario: Signals off
- **WHEN** review signals are off for the repo and a reviewer approves a 350-line PR without commenting
- **THEN** no rubber-stamp is shown or counted

### Requirement: PR detail
The system SHALL show a PR's source, repo, status, title, author, dates, size, first review time, work item, release, target branch, each check with its reason, reviewers with votes and, while review signals are on for its repo, each comment with its class, plus a link to the source. An empty comment list SHALL collapse to "No review comments", and the comment panel SHALL be hidden while review signals are off for the repo. When the PR has a failed build, the detail SHALL show the build's category, its failed stages, jobs and tasks with their error messages, its failing test names with their error messages, an attribution badge (Own PR break, Infra/timeout, Canceled, No evidence, Not run before merge, Disputed, Kept or Removed), the Dispute, Keep and Remove controls by permission, and a link to the build in the tool while the build still exists.

#### Scenario: Link out
- **WHEN** a user clicks the source link
- **THEN** it opens the PR in TFS or GitHub

#### Scenario: Failed build shown
- **WHEN** a Manager opens a PR whose blocking build failed with 3 failed tests
- **THEN** the detail shows category Test with the badge "Own PR break", the failed stage and task, the 3 test names with their error messages, a Dispute control for the author, and Keep and Remove controls for the author's manager

#### Scenario: No comments
- **WHEN** a PR has no human review comments
- **THEN** the detail shows "No review comments" instead of an empty comment table

## ADDED Requirements

### Requirement: Build check attribution
The build check SHALL be judged from the PR's blocking Build policies, and from optional ones only when it has none. A failed build SHALL count against the PR only when it is an own PR break: category `test` or `build_script` and not removed by a manager, or kept by a manager. Otherwise the check SHALL be N/A with the reason. A completed PR whose blocking build never finished SHALL show N/A "Not run before merge" and SHALL be listed as merged without standard.

#### Scenario: Agent timeout is not the author's
- **WHEN** a PR's blocking build failed because the agent ran longer than its maximum time
- **THEN** the build check shows N/A "Infra/timeout (agent timeout)" and is not counted

#### Scenario: No evidence is not counted
- **WHEN** a PR's blocking build was deleted by the tool before any evidence was captured
- **THEN** the build check shows N/A "No evidence: build deleted before capture" and is not counted

#### Scenario: Optional build never ran
- **WHEN** a completed PR's blocking build passed and an optional build policy is still queued
- **THEN** the build check passes

#### Scenario: Merged with the build still queued
- **WHEN** a completed PR's only blocking build is still queued
- **THEN** the build check shows N/A "Not run before merge", is not counted, and the PR is listed as merged without standard

#### Scenario: Test failure counts
- **WHEN** a PR's blocking build failed with category `test` and no manager removed it
- **THEN** the build check fails and lists the failed tests

### Requirement: Review signals per repo
Holders of rules.manage SHALL set review signals to auto, on or off in Rules; the default SHALL be auto. In auto, review signals SHALL be on for a repo in a period only when at least the Rules minimum (default 5) of the repo's pull requests opened in the period have a human review comment.

#### Scenario: Few commented PRs keep signals off
- **WHEN** a repo has 9 human review comments on 2 of its 82 pull requests in the period, with the shipped Rules
- **THEN** its comment classes and rubber-stamp figures are hidden, and the Team tab shows "Review signals off for this repo: 9 human comments on 2 PRs in this period"

#### Scenario: Enough commented PRs turn signals on
- **WHEN** 5 of a repo's pull requests in the period have a human review comment
- **THEN** that repo's comment mix and rubber-stamp figures appear, subject to the minimum review sample

#### Scenario: Forced on
- **WHEN** an Admin sets review signals to on
- **THEN** the comment mix and rubber-stamp figures appear for every repo, subject to the minimum review sample

### Requirement: Review signals off
While review signals are off for a repo, the Team, Person and PR detail views SHALL hide that repo's comment classes, comment mix and rubber-stamp figures and SHALL show one line per such repo with its human comment and commented-PR counts. These figures SHALL NOT feed Collaboration, Discipline, appraisal evidence, achievements or the Action center.

#### Scenario: Notice instead of figures
- **WHEN** a Manager opens the Team tab and one repo's review signals are off
- **THEN** that repo's figures are absent, the one-line notice is shown, and no Collaboration or appraisal evidence value comes from its comments or approvals

### Requirement: Release pill
The system SHALL take a pull request's release as the first version found in its title by the Rules release pattern (default: three dot-separated numbers, such as `10.0.3`), and SHALL show it as a pill `→ <release>` on every row of the PR list and in the detail. When the title has no version, the pill SHALL show the target branch instead, so that every row has a pill. The PR list SHALL be filterable by release.

#### Scenario: Release from the title
- **WHEN** a PR titled `Product 8.2.10 | ABC-123 | NCM | Fix backup` targets `master`
- **THEN** its pill shows `→ 8.2.10` and the detail shows target branch `master`

#### Scenario: No version in the title
- **WHEN** a PR titled `ABC-123 fix(search): export timeout` targets `dev`
- **THEN** its pill shows `→ dev`

#### Scenario: Filter by release
- **WHEN** a Manager filters the PR list by release 10.0.3
- **THEN** only PRs whose release is 10.0.3 are listed
