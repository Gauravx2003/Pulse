# Spec Delta

## ADDED Requirements

### Requirement: Open-issue triggers
The system SHALL count a person's stale and overdue issues for the "2 or more stale issues" trigger and the per-person signals over all the person's open issues with activity inside the activity window, with or without an active sprint. Dormant issues SHALL raise no trigger. Discipline and the performance index SHALL keep reading the active sprint only.

#### Scenario: Stale outside a sprint
- **WHEN** there is no active sprint and a report has 3 stale open issues inside the activity window
- **THEN** a Medium item for stale issues appears for that report

#### Scenario: Only dormant issues
- **WHEN** a report's only stale-looking issues have had no activity for longer than the activity window
- **THEN** no stale trigger is raised

#### Scenario: Index unchanged
- **WHEN** open issues outside the active sprint are stale
- **THEN** Discipline and the performance index do not change
