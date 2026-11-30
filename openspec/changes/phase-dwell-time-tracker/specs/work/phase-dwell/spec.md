# Spec Delta

## Purpose

Shows where an issue spent its time between Dev, Review and QA, using its status history. Flags open issues that are stuck waiting on a reviewer or on QA, so the delay is not put on the developer.

## ADDED Requirements

### Requirement: Phase of a status
The system SHALL classify each status an issue held into one phase:
- **Review:** the status name contains "review", ignoring case.
- **QA:** a QA status (In QA).
- **Blocked:** a Waiting status other than QA, such as Blocked or Waiting.
- **Dev:** any other status counted as In Progress.

To Do, Done and unknown statuses SHALL belong to no phase.

#### Scenario: Status names
- **WHEN** an issue moved To Do → In Progress → Code Review → In QA → Blocked → Done
- **THEN** the phases are none, Dev, Review, QA, Blocked and none

#### Scenario: Unknown status
- **WHEN** an issue held a status that no issue holds today and that matches no review, QA or Waiting name
- **THEN** that time belongs to no phase

### Requirement: Dwell time per phase
For each issue, the system SHALL sum the time spent in each phase across all of its stints. Each stint SHALL run from the transition into the status to the next transition, or to now while the issue is still in it. Time SHALL be counted in working hours only: within the working-day window (`workday.start`–`workday.end`), on weekdays that are not company holidays. Working days SHALL be working hours divided by the length of that window.

#### Scenario: Review across a weekend
- **WHEN** an issue entered Code Review on Friday at 16:00 and left it on Monday at 12:00, with a 10:00–18:00 window
- **THEN** its Review time is 4 working hours, or 0.5 working days

#### Scenario: Two review stints
- **WHEN** an issue was in review for 3 working hours, went back to Dev, and was in review again for 5 working hours
- **THEN** its Review time is 8 working hours

#### Scenario: Assignee on leave
- **WHEN** the assignee is on leave while the issue waits in review
- **THEN** those days still count as Review time, because the wait does not depend on the assignee

### Requirement: QA queue and active split
When the issue's Start Time (QA) is set, the system SHALL split QA time into Queue (QA time before Start Time (QA)) and Active QA (from it on). Without Start Time (QA), all QA time SHALL be shown undivided as QA.

#### Scenario: QA started late
- **WHEN** an issue entered In QA on Monday at 10:00 and Start Time (QA) is Tuesday at 14:00
- **THEN** QA Queue is 12 working hours, and the time after that is Active QA

#### Scenario: No QA timestamps
- **WHEN** an issue was in In QA for 6 working hours and has no Start Time (QA)
- **THEN** QA is 6 working hours with no queue/active split

### Requirement: No status history
The system SHALL report no phase times when an issue has no status transition. It SHALL NOT guess times from start or resolution dates.

#### Scenario: Seed issue
- **WHEN** a demo seed issue has only its "Status → In Progress" event and is In Review today
- **THEN** it has no Review time and no Review wait flag

### Requirement: Phase bottleneck flags
The system SHALL flag an open issue **Review wait** when its current stint in a Review status has lasted more than `reviewWaitAlertDays` working days. It SHALL flag an open issue **QA wait** when its current stint in a QA status has lasted more than `qaWaitAlertDays` working days. Earlier stints SHALL NOT count toward the flag. A Done or dormant issue SHALL never be flagged.

#### Scenario: Review past the threshold
- **WHEN** an issue has been in Code Review for 2.5 working days and `reviewWaitAlertDays` is 2
- **THEN** it is flagged Review wait

#### Scenario: Exactly at the threshold
- **WHEN** an issue has been in In QA for exactly 2.0 working days and `qaWaitAlertDays` is 2
- **THEN** it is not flagged QA wait

#### Scenario: Bounced back
- **WHEN** an issue spent 3 working days in review, went back to Dev, and re-entered review 1 working day ago
- **THEN** it is not flagged Review wait, and its Review time is 4 working days

#### Scenario: Dormant issue
- **WHEN** an open issue has been In QA for 40 days with no activity by anyone, and the activity window is 30 days
- **THEN** it is Dormant and not flagged QA wait
