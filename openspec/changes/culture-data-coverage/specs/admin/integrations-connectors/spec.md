# Spec Delta

## ADDED Requirements

### Requirement: TFS read window
A TFS sync with no cursor and no one-time backfill SHALL read pull requests created or closed in the last 90 days, plus every active pull request, so that one sync covers a full quarter. A one-time backfill SHALL still override this window, up to its maximum.

#### Scenario: First sync covers the quarter
- **WHEN** an Admin connects TFS on 5 December and runs Sync now
- **THEN** pull requests closed since 6 September are stored

#### Scenario: Backfill still wins
- **WHEN** an Admin sets a one-time backfill of 200 days
- **THEN** the next sync reads 200 days back and later syncs return to the cursor

### Requirement: Linked accounts in calculations
Every calculation that reads TFS pull requests, reviews, comments or commit days for a person SHALL include rows whose stored person is empty but whose tool account is linked to that person.

#### Scenario: Breadth from a live PR
- **WHEN** Person A's linked TFS account merged a PR in a repository they had not worked in during the last 6 months
- **THEN** "Breadth across components & repos" counts that repository for Person A
