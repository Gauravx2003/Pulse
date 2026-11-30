# Spec Delta

## ADDED Requirements

### Requirement: Jira hygiene thresholds
The system SHALL keep a Jira hygiene rule group with these detection rules:

| Rule | Default | Allowed |
|---|---|---|
| hygiene window (days) | 30 | 7–180 |
| start grace (working days) | 1 | 0–5 |
| WIP limit | 3 | 2–10 |
| burst window (seconds) | 60 | 10–600 |
| burst issue count | 3 | 2–20 |

Rule versions saved before this group existed SHALL read the defaults.

#### Scenario: Defaults
- **WHEN** rules have never been changed
- **THEN** the WIP limit is 3, the start grace is 1 working day and the burst window is 60 seconds

### Requirement: Jira hygiene Discipline rules
The Jira hygiene group SHALL also hold the Discipline minor cut-off (default 3, allowed 1–50), the major cut-off (default 6, allowed 1–50) and the Jira hygiene in Discipline switch (default on). The major cut-off SHALL not be below the minor cut-off.

#### Scenario: Cut-offs out of order
- **WHEN** a rules.manage holder saves a major cut-off of 2 with a minor cut-off of 3
- **THEN** the save is rejected with a message on the field, and the previous rule version stays in force
