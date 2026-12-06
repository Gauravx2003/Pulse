# Spec Delta

## ADDED Requirements

### Requirement: TFS build and test reads
The TFS connector SHALL read, with GET calls only, each synced pull request's Build policy evaluations with their context, the build, timeline and test results of failed builds that still exist, and the project's scheduled and CI builds on the shared branches since the cursor.

#### Scenario: Reads only
- **WHEN** a sync reads builds and tests
- **THEN** every call it makes to TFS is a GET

### Requirement: TFS test results scope
The PAT checklist on the TFS form and in the runbook SHALL list Code, Build, Identity, Project and Team, and Test Management, each Read. A connection test SHALL report a warning, not a failure, when builds can be read but test results cannot, naming the Test Management (Read) scope.

#### Scenario: Token without test scope
- **WHEN** an Admin tests a TFS connection whose PAT reads code and builds but gets 401 on test runs
- **THEN** the test passes with the warning "Test results can't be read: add Test Management (Read) to the token", and syncs store failed builds without failed tests

#### Scenario: PAT checklist
- **WHEN** an Admin opens the TFS configuration form
- **THEN** the token help lists Code, Build, Identity, Project and Team, and Test Management, all Read
