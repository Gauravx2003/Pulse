# Spec Delta

## Purpose

Detects end-date slippage and Jira hygiene violations from the synced Jira changelog of matched people, and lets managers review each one as legit or flagged so that only unexcused violations count.

## ADDED Requirements

### Requirement: End-date slippage
The system SHALL read every change of End Time (Dev) from the Jira changelog, matched by the configured End Time (Dev) field. For each issue it SHALL keep the original End Time (Dev), the number of pushes, the total days pushed, and the number of late, silent and ignored pushes.

#### Scenario: Slippage kept per issue
- **WHEN** the End Time (Dev) of PROJ-12 goes from 10 Mar to 17 Mar and then to 24 Mar
- **THEN** PROJ-12 keeps original 10 Mar, 2 pushes and 14 days pushed

### Requirement: Push against the promised date
A push SHALL be a change of End Time (Dev) to a date later than the latest End Time (Dev) ever promised on the issue (its high-water mark). A change to an earlier date, a change back to a date within the promised one, a first value and a cleared value SHALL NOT be pushes. An ignored push SHALL NOT raise the promised date.

#### Scenario: Moved earlier
- **WHEN** the End Time (Dev) of PROJ-12 is moved from 17 Mar to 15 Mar
- **THEN** no push is counted

#### Scenario: Cleared and set again
- **WHEN** the End Time (Dev) of PROJ-12 goes from 10 Mar to empty and later to 14 Mar
- **THEN** one push from 10 Mar to 14 Mar is counted

#### Scenario: Re-plan within the promised date
- **WHEN** the End Time (Dev) of PROJ-12 is set to 7 Dec, pulled in to 9 Nov, and moved out to 23 Nov
- **THEN** no push is counted: 23 Nov is still within the promised 7 Dec

#### Scenario: Push past the promised date
- **WHEN** the End Time (Dev) of PROJ-12 is set to 7 Dec, pulled in to 9 Nov, and moved out to 14 Dec
- **THEN** one push from 7 Dec to 14 Dec is counted, with 7 days pushed

### Requirement: Late and silent pushes
A push SHALL be late when it was made after the promised End Time (Dev) had passed, unless that promised date was already in the past when it was entered. It SHALL be silent when the person who made it wrote no comment on the issue on the same day in Asia/Kolkata. Days pushed SHALL be the calendar days between the promised and the new date, summed over pushes that are not ignored.

#### Scenario: Late and silent push
- **WHEN** Person A moves the End Time (Dev) of PROJ-12 from 10 Mar to 17 Mar on 12 Mar and writes no comment on PROJ-12 that day
- **THEN** PROJ-12 shows original 10 Mar, 1 push, 7 days pushed, and the push is late and silent

#### Scenario: Date already past when entered
- **WHEN** the first End Time (Dev) of PROJ-12, 1 Mar, is entered on 5 Mar, and moved to 10 Mar on 6 Mar
- **THEN** the push counts but is not late

#### Scenario: Push with a reason
- **WHEN** Person A moves the End Time (Dev) of PROJ-12 later on 8 Mar, before the deadline, and comments on PROJ-12 the same day
- **THEN** the push counts, is neither late nor silent, is still an End date pushed violation, and the comment is shown as its reason

### Requirement: Ignored changes
The system SHALL ignore a push of between 360 and 370 days as a typo correction. It SHALL also ignore every change that belongs to a bulk-update burst: one person changing the status or End Time (Dev) of at least the burst issue count (default 3) of distinct issues within the burst window (default 60 seconds). Ignored items SHALL be shown, marked with the reason, and SHALL count toward nothing.

#### Scenario: Year typo
- **WHEN** an End Time (Dev) is moved from 13 Jan 2024 to 13 Jan 2025
- **THEN** the push is listed as ignored (typo correction) and adds no push or days

#### Scenario: Bulk cleanup
- **WHEN** Person B moves PROJ-40, PROJ-41, PROJ-42 and PROJ-43 from To Do to In Progress to Done within 20 seconds
- **THEN** none of these moves raises a violation or counts toward WIP, and each is listed as ignored (bulk update)

### Requirement: Missing Start Time
The system SHALL raise a Missing Start Time violation when an issue moves into In Progress from another status without a Start Time (Dev), and the field is still empty after the start grace period (default 1 working day of the assignee).

#### Scenario: Filled within grace
- **WHEN** PROJ-7 moves to In Progress on Monday and Start Time (Dev) is set on Tuesday
- **THEN** no violation is raised

#### Scenario: Never filled
- **WHEN** PROJ-7 moves to In Progress on Monday and Start Time (Dev) is still empty on Wednesday
- **THEN** a Missing Start Time violation is raised for the move

### Requirement: Missing End Time
The system SHALL raise a Missing End Time violation when an issue moves into In QA or Done, from a status other than Aborted, without an End Time (Dev), and the field is still empty 15 minutes after the move and on the issue now.

#### Scenario: Done without End
- **WHEN** PROJ-8 moves from In Review to Done with no End Time (Dev) at that moment, and it is never filled
- **THEN** a Missing End Time violation is raised

#### Scenario: End saved with the transition
- **WHEN** PROJ-8 moves to Done at 12:07:40.363 and the transition screen's End Time (Dev) is saved at 12:07:40.658
- **THEN** no Missing End Time violation is raised

#### Scenario: End filled later
- **WHEN** PROJ-8 moves to Done with no End Time (Dev) and the field is filled two days later
- **THEN** no Missing End Time violation is raised, and an open one raised before the field was filled is removed by the next recompute

### Requirement: Field value at a move
A field's value at a move SHALL be its last changelog value at or before the move. If no change came before the move, it SHALL be the value set when the issue was created. For Missing Start Time and Missing End Time, a value set within 15 minutes after the move counts as set at the move (Jira saves a transition screen's fields as their own changelog entries, a moment after the status), and a field set on the issue now never leaves the move flagged.

#### Scenario: Set at creation
- **WHEN** PROJ-9 was created with a Start Time (Dev) and the changelog never changed it
- **THEN** its move to In Progress raises no Missing Start Time violation

### Requirement: Workflow anomalies
The system SHALL raise:
- a To Do → Done violation for a move straight from To Do to Done
- a Reopened violation for a move out of Done or Resolved to any status other than Done, Resolved or Aborted, or for any move to Reopened
- a QA Send-back violation for a move from In QA to In Progress or To Do
- a Blocked without comment violation for a move into Blocked or Waiting when nobody commented on the issue within 24 hours before or after the move

#### Scenario: Reopened
- **WHEN** PROJ-20 moves from Done to In Progress
- **THEN** a Reopened violation is raised and no QA Send-back violation

#### Scenario: QA send-back
- **WHEN** PROJ-21 moves from In QA to In Progress
- **THEN** a QA Send-back violation is raised and no Reopened violation

#### Scenario: Waiting with a comment
- **WHEN** PROJ-22 moves to Waiting and its assignee comments 3 hours later
- **THEN** no violation is raised

### Requirement: Excessive WIP
The system SHALL raise an Excessive WIP violation when a person holds at least the WIP limit (default 3) of non-sub-task issues In Progress on the same working day of their calendar. A stay In Progress that began with a move inside a bulk-update burst SHALL not count. Consecutive working days over the limit SHALL form one violation that records its first day, last day, peak count and the issues involved.

#### Scenario: Run of days
- **WHEN** Person C has 4 non-sub-task issues In Progress from Monday to Wednesday and 2 on Thursday
- **THEN** one Excessive WIP violation covers Monday–Wednesday with peak 4

#### Scenario: Sub-tasks only
- **WHEN** Person C has 2 stories and 5 sub-tasks In Progress on one day
- **THEN** no Excessive WIP violation is raised

### Requirement: Attribution
Each violation SHALL belong to the matched person who was the issue's assignee at the moment of the change, from the assignee history, or to the current assignee when there is no history. For a push it SHALL also record the person who changed the field. Changes on issues whose assignee is not matched to a person SHALL raise nothing.

#### Scenario: Reassigned later
- **WHEN** Person A pushes the End Time (Dev) of PROJ-30 while it is assigned to Person A, and PROJ-30 is later reassigned to Person B
- **THEN** the push stays with Person A

### Requirement: Review decisions
A manager of the person, or a holder of all.view, SHALL be able to review each violation and each late or silent push in one of two ways:
- **Mark legit**, with an optional note of up to 500 characters. This excuses the item from Discipline and alerts.
- **Keep flagged**, optionally with a nudge to the assignee. The item keeps counting and leaves Do today.

#### Scenario: Mark legit
- **WHEN** a manager marks a late push of their report legit with the note "Scope added by product"
- **THEN** the push no longer counts in Discipline, leaves Do today, and shows as Legit with the note and the reviewer

### Requirement: Review safeguards
A reviewer SHALL be able to change a decision later. Nobody SHALL review their own items. Every review SHALL be audited, and a review sent against an outdated version SHALL be refused with a conflict. A review SHALL survive later re-detection of the same item.

#### Scenario: Own item
- **WHEN** a person tries to review a violation of their own
- **THEN** the review is refused with 403

#### Scenario: Concurrent review
- **WHEN** two managers review the same item and the second sends the version both of them read
- **THEN** the second review is refused with 409

### Requirement: Jira violations section
The system SHALL show a Jira violations section on the Employee Overview and on the Discipline panel. It SHALL list the person's violations and late or silent pushes in the hygiene window, newest first, each with:
- its rule
- the issue
- the date
- for a push, `Original date → New date`, the push count and the comment given as the reason
- its review state

#### Scenario: No Jira data
- **WHEN** a person has no Jira issues
- **THEN** the section is not shown

### Requirement: Section filters and access
The Jira violations section SHALL offer filters by rule and by state (Open, Flagged, Legit, Ignored) with counts, and the review actions for permitted users. A person SHALL see their own section without the review actions.

#### Scenario: Employee view
- **WHEN** an employee opens their own Overview
- **THEN** they see their Jira violations and their review states, without Mark legit or Keep flagged

### Requirement: Refresh
The system SHALL recompute slippage and violations after each Jira sync and at least hourly, so the start grace period and runs of WIP days can close without a sync. A recompute SHALL keep the review of every item that is still detected. An open item that is no longer detected SHALL be removed. A reviewed item that is no longer detected SHALL be kept and hidden.

#### Scenario: Grace expires without a sync
- **WHEN** no sync runs after PROJ-7 moved to In Progress, and the grace period ends
- **THEN** the next hourly recompute raises the Missing Start Time violation

#### Scenario: Field filled after the violation
- **WHEN** a Missing Start Time or Missing End Time violation is open and Start Time (Dev) or End Time (Dev) is later set before the move it refers to is re-read
- **THEN** after the next recompute the violation is removed, unless it was reviewed
