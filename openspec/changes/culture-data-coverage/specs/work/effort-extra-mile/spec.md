# Spec Delta

## ADDED Requirements

### Requirement: Detected items saved for review
The system SHALL save detected mid-sprint additions, takeovers and help on another's issue as pending extra-mile items on a schedule and after each Jira or TFS sync. Each SHALL be saved once per detection key, SHALL keep its evidence, and SHALL never overwrite a confirmed or rejected item.

#### Scenario: Saved after sync
- **WHEN** a Jira sync records that an issue assigned to Person A was added to the active sprint after it started
- **THEN** a pending mid-sprint item for Person A appears in Effort with the changelog evidence, without anyone opening Effort first

#### Scenario: Decision kept
- **WHEN** a manager has rejected a detected item and the detection job runs again
- **THEN** the item stays rejected and no duplicate is created

#### Scenario: Bonus still needs confirmation
- **WHEN** a saved item is pending
- **THEN** it adds nothing to any value's extra-mile bonus until a manager confirms it

### Requirement: Only genuine takeovers are detected
A takeover SHALL be a reassignment to the person while the issue was In Progress or In Review. It SHALL NOT be a move back to someone who held the issue before, nor part of a bulk edit (the same actor reassigning another issue within 60 seconds). It SHALL count at most once per issue and person in a period.

#### Scenario: Triage is not a takeover
- **WHEN** Person A assigns an unassigned To Do issue to themselves
- **THEN** no takeover is detected

#### Scenario: Mid-work takeover
- **WHEN** Person B's In Progress issue is reassigned to Person A
- **THEN** a takeover is detected for Person A

#### Scenario: Bounce back
- **WHEN** an issue moved from Person A to Person B and later back to Person A
- **THEN** the move back is not a takeover

#### Scenario: Bulk reassignment
- **WHEN** one actor reassigns two In Progress issues to Person A 30 seconds apart
- **THEN** neither is a takeover

#### Scenario: Once per issue
- **WHEN** the same In Progress issue is reassigned to Person A twice in the period
- **THEN** one takeover is detected

### Requirement: Bulk sprint moves are not mid-sprint additions
A mid-sprint addition SHALL NOT be part of a bulk edit (the same actor moving another issue's sprint within 60 seconds), and SHALL count at most once per issue and person in a period.

#### Scenario: Bulk sprint move
- **WHEN** one actor moves two of Person A's issues into the active sprint 20 seconds apart
- **THEN** neither is a mid-sprint addition

#### Scenario: Added alone
- **WHEN** Person A's issue is added to the active sprint on its own after the sprint started
- **THEN** one mid-sprint addition is detected

### Requirement: Detection reads linked tool accounts
Detection SHALL attribute TFS pull requests, reviews and commit days to the person whose TFS or Git account is linked, also when the stored row carries only the tool's account id.

#### Scenario: Untracked tool from a live PR
- **WHEN** Person A's linked TFS account merged a PR with an automation keyword and no work item
- **THEN** Effort detects an untracked-tool item for Person A
