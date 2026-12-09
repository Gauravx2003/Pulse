# Spec Delta

## MODIFIED Requirements

### Requirement: Extra-work detection
The system SHALL detect extra work automatically and show it as Awaiting manager with points: added mid-sprint 1, incident or hotfix 2, took over 1, helped on another's issue 1, untracked useful work 1, reviews for others 0.5 per 5, extra support ticket 1, proactive fix 1.5, confirmed early risk / POC 1, each with its credited values.

#### Scenario: Mid-sprint addition
- **WHEN** an issue's Sprint field is set after the sprint started
- **THEN** an item appears with 1 point crediting Adaptability and Agility in Execution, with the changelog evidence

#### Scenario: Early risk / POC item
- **WHEN** a Risk Appetite candidate is detected for a person
- **THEN** an item appears Awaiting manager with 1 point crediting Risk Appetite, with the Jira or TFS evidence

## ADDED Requirements

### Requirement: Risk Appetite candidate detection
The system SHALL detect Risk Appetite candidates from Jira and TFS, without reading any `risk` label: an early risk or blocker raised by the assignee, a POC / spike / R&D issue, and a merged core refactor or performance pull request. Each candidate SHALL record which of these three signals it came from.

#### Scenario: Blocked before End Time (Dev)
- **WHEN** the assignee moves their issue to a Blocked or Waiting status before its End Time (Dev) day
- **THEN** an early risk candidate is detected for the assignee on that issue

#### Scenario: Blocker link before the due date
- **WHEN** the assignee adds an "is blocked by" link to their issue that has no End Time (Dev), before its due date
- **THEN** an early risk candidate is detected for the assignee on that issue

#### Scenario: Raised too late
- **WHEN** the move to Blocked happens after the issue's End Time (Dev) has passed
- **THEN** no early risk candidate is detected

#### Scenario: Someone else blocks the issue
- **WHEN** a person other than the assignee moves the issue to Blocked
- **THEN** no early risk candidate is detected for the assignee

#### Scenario: Spike issue
- **WHEN** a person finishes an issue of type Spike, or one with POC or R&D in its summary
- **THEN** a POC / spike candidate is detected for that person

#### Scenario: Refactor pull request
- **WHEN** a person's TFS pull request with "refactor" or "perf" in its title is merged
- **THEN** a refactor / performance candidate is detected for its author

#### Scenario: Risk label ignored
- **WHEN** an issue carries a Jira label `risk` and matches none of the three signals
- **THEN** no candidate is detected

### Requirement: Risk Appetite candidates saved for review
The scheduled detection SHALL save every Risk Appetite candidate as a pending item, at most once per candidate, and SHALL never change an item a manager already confirmed or rejected. Pending candidates SHALL be offered with Confirm and Reject wherever pending extra-mile items are reviewed: the Action Center, Effort → Unplanned & extra work, and the Risk Appetite value detail.

#### Scenario: Job runs twice
- **WHEN** the detection job runs twice over the same data
- **THEN** each candidate is saved once, as pending

#### Scenario: Rejected stays rejected
- **WHEN** a manager rejected a candidate and the job runs again
- **THEN** the item stays rejected

#### Scenario: Effort review
- **WHEN** a manager opens Effort → Unplanned & extra work for a person with a pending Risk Appetite candidate
- **THEN** the candidate shows as Awaiting manager with Confirm and Reject, like any other pending item
