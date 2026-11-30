# Spec Delta

## ADDED Requirements

### Requirement: Jira deadline
The system SHALL set a synced Jira issue's due date from the first of these that is set: Jira's Due date; the Target end field when an Admin configured one; the planned End of the phase the issue is in, which is End Time (QA) once Start Time (QA) is set, else End Time (Dev). The date SHALL be read in the company time zone. The system SHALL propose a datetime or date custom field named "Target end" during Test connection, used only after the Admin confirms and saves it.

#### Scenario: Planned Dev end
- **WHEN** an open issue has no Due date, no Target end, End Time (Dev) 20 Nov 2026 18:00 and no Start Time (QA)
- **THEN** its due date is 20 Nov 2026, and on 26 Nov 2026 it is Overdue

#### Scenario: QA phase
- **WHEN** an open issue has End Time (Dev) 10 Nov 2026, Start Time (QA) 12 Nov 2026 and End Time (QA) 28 Nov 2026
- **THEN** its due date is 28 Nov 2026, and on 26 Nov 2026 it is not Overdue

#### Scenario: Jira Due date wins
- **WHEN** an issue has a Jira Due date of 30 Nov 2026 and End Time (Dev) 20 Nov 2026
- **THEN** its due date is 30 Nov 2026

#### Scenario: No deadline
- **WHEN** an issue has none of the fields set
- **THEN** it has no due date and is never Overdue

### Requirement: Work interval ends at the real finish
The system SHALL end a work interval at the earlier of its End field and the issue's resolution time when the issue is resolved, so an issue finished before its planned End counts no hours after it was resolved.

#### Scenario: Resolved before the planned end
- **WHEN** an issue has Start Time (Dev) 24 Nov 2026 10:00, End Time (Dev) 27 Nov 2026 18:00, and was resolved on 25 Nov 2026 at 12:00
- **THEN** its Dev interval ends at 25 Nov 2026 12:00

#### Scenario: Resolved after the planned end
- **WHEN** the same issue was resolved on 30 Nov 2026
- **THEN** its Dev interval ends at 27 Nov 2026 18:00
