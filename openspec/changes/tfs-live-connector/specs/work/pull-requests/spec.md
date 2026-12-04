# Spec Delta

## MODIFIED Requirements

### Requirement: PR standard checks
The system SHALL judge each pull request against seven checks: title pattern, a linked work item, the description template, size, approvals, build passed, and blocking threads resolved before merge. The title pattern, the description headings, the size limit and the approvals SHALL be Rules values. Each check SHALL be switchable in Rules. The shipped defaults SHALL be:
- title: a Jira key is required, in either `WORKITEM type(scope): summary` or `Product ver | KEY | Area | summary`
- description: a `Summary` or `Problem` heading
- size: 400 changed lines or fewer
- approvals: 1

#### Scenario: Title fails
- **WHEN** a title is "fixed stuff."
- **THEN** the title check fails and a suggested rewrite is shown

#### Scenario: Team title convention passes
- **WHEN** a title is `Product 10.0.3 | ABC-123 | Search | Export times out on long windows`
- **THEN** the title check passes with the default pattern

#### Scenario: Problem heading accepted
- **WHEN** a description has a `## Problem` heading and no Summary, testing or risk heading
- **THEN** the description check passes with the default headings

### Requirement: Pending checks
A check that cannot be judged yet SHALL show Pending and be left out of the score. A check that does not apply to a pull request SHALL show N/A and be left out of the score. PR standard % SHALL be passed over judged checks, averaged across PRs, with a target of 85%.

#### Scenario: Open PR
- **WHEN** a PR is open with no build result
- **THEN** the build check is Pending and not counted

#### Scenario: No build policy on the target branch
- **WHEN** a TFS pull request targets a branch that has no build policy
- **THEN** the build check shows N/A, never Pending, and is not counted

## ADDED Requirements

### Requirement: TFS source badge and deep link
The system SHALL show TFS as the source of pull requests synced from TFS, and a link that opens the pull request in TFS in a new tab, on the PR list and PR detail.

#### Scenario: Live TFS PR detail
- **WHEN** a Manager opens a pull request synced from TFS
- **THEN** the detail shows a TFS badge and an "Open in TFS" link

### Requirement: Work item key from the pull request
The system SHALL take a pull request's work item as the first Jira issue key found in its title, then its description, then its source branch name. Links to TFS work items SHALL NOT be used.

#### Scenario: Key only in the branch
- **WHEN** neither the title nor the description has a Jira key and the source branch is `feature/ABC-123-export`
- **THEN** the work item is ABC-123 and the linked work item check passes

### Requirement: Draft pull requests
The system SHALL mark draft pull requests as Draft, SHALL list them, and SHALL leave them out of every PR standard, comment and rubber-stamp figure until they are published.

#### Scenario: Draft published
- **WHEN** a draft pull request is published as ready for review
- **THEN** from the next sync it is scored like any other pull request

### Requirement: Approximate size
When the changed lines of a pull request cannot be counted in full, the system SHALL judge the size and rubber-stamp checks on the number of changed files instead and SHALL mark the size as approximate, with the reason, on the PR list and detail. Binary files SHALL NOT add lines.

#### Scenario: Very large PR
- **WHEN** a TFS pull request changes more files than the counting cap
- **THEN** its size shows the file count marked "approximate" and the size check is judged on files

### Requirement: Minimum review sample
The system SHALL show "Not enough data" instead of a person's comment-class mix when they wrote fewer human review comments in the period than the Rules minimum (default 10), and instead of their rubber-stamp count when they gave fewer reviews (votes on others' pull requests) than that minimum. System messages from the tool SHALL NOT count as comments.

#### Scenario: Few comments
- **WHEN** a person wrote 3 human review comments in the month
- **THEN** their comment mix shows "Not enough data (3 of 10 comments)" and feeds no score

#### Scenario: Silent approver with enough reviews
- **WHEN** a reviewer approved 12 pull requests over 200 lines in the month and wrote no comments
- **THEN** their rubber-stamp count is shown (12), while their comment mix shows "Not enough data"

#### Scenario: Few reviews
- **WHEN** a reviewer gave 4 reviews in the month
- **THEN** their rubber-stamp count shows "Not enough data (4 of 10 reviews)"

#### Scenario: Vote messages ignored
- **WHEN** a pull request has only "voted" and "updated status" messages from TFS
- **THEN** it has no comments for the comment standard
