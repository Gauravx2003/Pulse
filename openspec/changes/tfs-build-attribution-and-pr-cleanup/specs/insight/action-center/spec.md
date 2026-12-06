# Spec Delta

## MODIFIED Requirements

### Requirement: Effort, training, review and quality triggers
The system SHALL raise: extra-mile items awaiting confirmation Medium; visits to verify Medium; overdue visit reports Low; training final review due High; mentor blockers in the last 5 days High; open 360° reviews Medium when 10 or fewer working days remain; high-severity bugs Medium; disputed attribution Medium; rubber-stamp approvals Low, only for pull requests in repos whose review signals are on.

#### Scenario: Mentor blocker
- **WHEN** a mentor raised a blocker 2 days ago
- **THEN** a High item appears for the manager

#### Scenario: Rubber-stamp with review signals off
- **WHEN** a report approves a 350-line pull request without commenting in a repo whose review signals are off
- **THEN** no rubber-stamp item is raised

## ADDED Requirements

### Requirement: Build dispute trigger
The system SHALL raise a Medium item for the PR author's direct manager when a build dispute awaits a decision. Its action SHALL open the PR detail at the build section.

#### Scenario: Dispute awaiting decision
- **WHEN** an author disputes an own PR break
- **THEN** a Medium item appears for their direct manager, and its action opens the PR detail at the build section with Keep and Remove

### Requirement: Repeated own PR breaks trigger
The system SHALL raise a Low item for the manager when one report has 3 or more counted own PR breaks among pull requests opened in the last 14 days. `infra`, `canceled`, `No evidence` and removed failures SHALL NOT count toward it, and a single break SHALL raise nothing.

#### Scenario: Timeouts raise nothing
- **WHEN** a report's PR builds failed 4 times in 14 days, all with category `infra`
- **THEN** no repeated-breaks item is raised

#### Scenario: Third break
- **WHEN** a report's third counted own PR break in 14 days is synced
- **THEN** a Low item appears for their manager

### Requirement: Nightly regression trigger
The system SHALL raise a Medium item for all.view holders only, naming no person, when a definition on a shared branch has been red for 3 or more consecutive runs and its latest run has a test that has failed since its last green run.

#### Scenario: Nightly regression has no person
- **WHEN** a nightly definition on `master` is red for 3 runs in a row with a test that newly failed
- **THEN** a Medium item without a person appears for all.view holders, and Managers without all.view do not see it

### Requirement: Test results scope trigger
The system SHALL raise a Low item for Admins while a TFS connection reports that test results can't be read because the token lacks Test Management (Read).

#### Scenario: Missing scope
- **WHEN** a TFS connection test passes with the Test Management (Read) warning
- **THEN** a Low item appears for Admins until a later test or sync reads test results

### Requirement: Build health item lifecycle
Each build health condition SHALL raise one item at a time per dispute, person, definition and branch, or connection, and the item SHALL clear when the condition no longer holds.

#### Scenario: Decision clears the item
- **WHEN** the manager keeps or removes a disputed break
- **THEN** the dispute item disappears
