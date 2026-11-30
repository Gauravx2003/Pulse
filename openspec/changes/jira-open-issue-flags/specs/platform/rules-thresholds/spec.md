# Spec Delta

## ADDED Requirements

### Requirement: Activity window
The system SHALL keep an activity window rule in the staleness and capacity group, a whole number of days with the default 30, allowed from 7 to 365. An open issue with no activity by anyone for longer than the window SHALL count as dormant.

#### Scenario: Default window
- **WHEN** rules have never been changed
- **THEN** the activity window is 30 days

#### Scenario: Out of range
- **WHEN** a rules.manage holder saves an activity window of 3 days
- **THEN** the save is rejected with a message on the field, and the previous rule version stays in force
