# Spec Delta

## ADDED Requirements

### Requirement: Open-issue triggers
The system SHALL count a person's stale and overdue issues for the "2 or more stale issues" trigger and the per-person signals over all the person's open issues with activity inside the activity window, with or without an active sprint. Dormant issues SHALL raise no trigger. Discipline's stale tickets (rule b) SHALL count the same stale open issues, in any sprint or none (revised 2026-12-09: an In Progress issue in no sprint showed Stale on Open issues while Discipline said 0 stale, and with no active sprint Discipline counted none for anyone).

#### Scenario: Stale outside a sprint
- **WHEN** there is no active sprint and a report has 3 stale open issues inside the activity window
- **THEN** a Medium item for stale issues appears for that report

#### Scenario: Only dormant issues
- **WHEN** a report's only stale-looking issues have had no activity for longer than the activity window
- **THEN** no stale trigger is raised

#### Scenario: Discipline counts stale open issues
- **WHEN** there is no active sprint and a person has 4 In Progress issues in no sprint that Open issues flags Stale
- **THEN** Discipline rule b counts 4 stale tickets, and a dormant issue is not one of them
