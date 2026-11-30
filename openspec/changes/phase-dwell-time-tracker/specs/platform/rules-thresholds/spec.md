# Spec Delta

## ADDED Requirements

### Requirement: Phase wait thresholds
The system SHALL keep two rules in the staleness and capacity group:
- **Review wait alert after** (`reviewWaitAlertDays`)
- **QA wait alert after** (`qaWaitAlertDays`)

Each is a whole number of working days, default 2, allowed from 1 to 10. A rule version saved before these rules existed SHALL read the defaults.

#### Scenario: Default thresholds
- **WHEN** rules have never been changed
- **THEN** both thresholds are 2 working days

#### Scenario: Edit applies on the next request
- **WHEN** an Admin sets QA wait alert after to 4 working days
- **THEN** an issue In QA for 3 working days is no longer flagged QA wait on any screen from the next request

#### Scenario: Out of range
- **WHEN** a rules.manage holder saves a review wait threshold of 0
- **THEN** the save is rejected with a message on the field, and the previous rule version stays in force
