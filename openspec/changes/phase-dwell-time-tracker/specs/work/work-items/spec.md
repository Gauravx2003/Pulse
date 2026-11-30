# Spec Delta

## MODIFIED Requirements

### Requirement: Stale and related flags
The system SHALL flag an issue as stale when In Progress or In Review with more than 2 working days idle, not started when To Do after 40% of the sprint, overdue when past due and not Done, and no estimate when it has neither estimate nor story points. Last activity SHALL be a transition, worklog, comment or linked commit by the assignee, never Jira's updated field alone. An In Review issue whose entry into its review status is recorded SHALL NOT be flagged stale; it is judged by the Review wait flag instead.

#### Scenario: Idle across a holiday
- **WHEN** an issue is untouched over 2 weekdays that include a holiday
- **THEN** the holiday day does not count and the issue is not stale

#### Scenario: Waiting on a reviewer
- **WHEN** a live issue moved to Code Review 3 working days ago and its assignee has done nothing since
- **THEN** it is not stale, and it is flagged Review wait

#### Scenario: Review with no recorded entry
- **WHEN** a seed issue is In Review with no review transition and has been idle for 3 working days
- **THEN** it is stale, as before

### Requirement: Issue drawer
The system SHALL open a drawer with key, status, type, story points, summary, assignee, due date, signal badges, Original / Logged / Remaining, a phase breakdown, the date and time checks and an activity timeline in which bot and planning events are greyed and marked "not counted as activity".

#### Scenario: Time checks
- **WHEN** spent ÷ (working hours in progress × 0.75) is below 0.3
- **THEN** the drawer shows "Low logged time" with its explanation

#### Scenario: Phase breakdown
- **WHEN** an issue spent 16 working hours in Dev, 12 in Review and 6 in QA (2 of them queue)
- **THEN** above Date & time verification the drawer shows one horizontal bar:
  - its Dev, Review and QA segments are in proportion
  - each segment is labelled with its hours and working days
  - QA shows Queue and Active QA apart

#### Scenario: No status history
- **WHEN** an issue has no status transition
- **THEN** the phase breakdown reads "No status history" and shows no bar

### Requirement: Nudge
The system SHALL let permitted users send a Slack or Teams nudge to the assignee of a stale issue or of an issue flagged Review wait or QA wait, SHALL rate-limit nudges per issue and sender, and SHALL record each nudge.

#### Scenario: Repeated nudge
- **WHEN** a nudge for the same issue is sent twice within the limit window
- **THEN** the second is refused with a message

#### Scenario: Nudge a bottlenecked issue
- **WHEN** a manager nudges an issue flagged QA wait
- **THEN** the assignee gets a message saying the issue has waited in QA for its working days, and the nudge is recorded

## ADDED Requirements

### Requirement: Bottlenecked filter and wait badges
The system SHALL show a Review wait or QA wait signal badge on each flagged issue, wherever issue signals are shown (Overview, Work items, Issue drawer). The live sprint list and the Open issues view SHALL each offer a Bottlenecked filter chip, with a count, listing the issues flagged Review wait or QA wait.

#### Scenario: Filter bottlenecked
- **WHEN** a person has 2 issues flagged Review wait, 1 flagged QA wait and 4 other open issues
- **THEN** the Bottlenecked chip reads 3 and lists only those 3, each with its badge and working days waited

#### Scenario: Badge on Overview
- **WHEN** an issue on a person's Overview is flagged QA wait
- **THEN** it shows a QA wait badge and no Stale badge
