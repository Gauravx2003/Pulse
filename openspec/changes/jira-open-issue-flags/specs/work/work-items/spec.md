# Spec Delta

## ADDED Requirements

### Requirement: Open issues outside a sprint
The system SHALL offer, on Work items, an Open issues view of every issue of the person that is not Done, whatever its sprint and with or without an active sprint. Each issue SHALL carry the Overdue and Stale flags with the same rules as the live sprint. An issue with no activity by anyone within the activity window SHALL be marked Dormant instead of Stale, and the view SHALL offer the filters All, Overdue, Stale and Dormant with counts.

#### Scenario: No active sprint
- **WHEN** no sprint contains today and a person has an In Progress issue with no assignee activity for 4 working days, touched by someone 10 days ago
- **THEN** the Open issues view lists it as Stale

#### Scenario: Dormant issue
- **WHEN** an open issue has had no activity by anyone for 45 days and the activity window is 30 days
- **THEN** it is listed as Dormant, not Stale, and it can still be Overdue

#### Scenario: Seed demo
- **WHEN** the demo seed runs with its active sprint
- **THEN** the live sprint view and its flags are unchanged
