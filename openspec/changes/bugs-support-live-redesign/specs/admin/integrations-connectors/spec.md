# Spec Delta

## ADDED Requirements

### Requirement: Jira bugs and support tickets
The Jira connector SHALL write every issue of type Bug or Support that is not a sub-task to `bugs` or `support_tickets` as well as to `issues`, keyed by the Jira issue key with `source = 'jira'`. A sync SHALL never overwrite Pulse's own decisions: picking up, marking resolved, taking or resolving a ticket. People SHALL travel as tool account ids, resolved through the linked accounts at read time.

#### Scenario: Bug and Support synced
- **WHEN** a sync reads a Bug, a Support issue, a Story and a Sub-task labelled `bug`
- **THEN** all four are in `issues`, the Bug is also in `bugs`, the Support issue is also in `support_tickets`, and the others are in neither

#### Scenario: Pulse decision kept
- **WHEN** a person picked up a bug in Pulse and the next sync still shows it unassigned in Jira
- **THEN** the bug stays assigned to that person in Pulse

### Requirement: Jira bug fields
For a bug the connector SHALL record:
- severity from the priority: Blocker, Critical, Highest, High → High; Low, Lowest, Trivial, Minor → Low; any other → Medium
- In production from a `prod` label, in any case
- the reopen count from the changelog
- the resolution, and whether it was a fix: not Aborted and not a non-fix resolution
- the fixer: the assignee of a fixed bug
- self-picked: the fixer's own changelog entry moving the bug from unassigned to themselves

#### Scenario: Aborted
- **WHEN** a Bug assigned to Person A is in status Aborted
- **THEN** it is stored Resolved with no fixer

#### Scenario: Self-picked from the changelog
- **WHEN** Person B's changelog entry moves a Bug's assignee from empty to Person B, and the bug is Done
- **THEN** it is stored with Person B as fixer and self-picked true

### Requirement: Jira support ticket fields
For a support ticket the connector SHALL record:
- the customer from the summary prefix
- the priority, mapped like bug severity
- Open, or Resolved once Done or Aborted
- the dates
- the assignee's account
- how it was taken: Assigned by the person who gave it to the assignee, from the changelog, else its creator; a Jira ticket is never self-picked, because the customer team tells a developer, who then creates or takes the ticket
- the hours logged on it in Jira

#### Scenario: Assigned ticket
- **WHEN** a lead creates a Support issue and assigns it to Person C
- **THEN** the ticket is stored with Person C's account and how taken "Assigned by" the lead

#### Scenario: Ticket the developer created for themselves
- **WHEN** Person C creates a Support issue assigned to themselves, or moves an unassigned one to themselves
- **THEN** the ticket is stored as "Assigned by" Person C and is not self-picked

#### Scenario: Waiting ticket
- **WHEN** a Support issue is in Jira status Waiting
- **THEN** the ticket is Open

### Requirement: Bugs and tickets backfilled from synced issues
A migration SHALL fill `bugs` and `support_tickets` from the Jira issues and changelog events already stored, with the same rules as the connector, without reading Jira. It SHALL never overwrite a row the connector already wrote. A bump of the mapping version SHALL make the next sync a full read that rewrites every row with the connector's own values.

#### Scenario: Backfill on an existing database
- **WHEN** the migration runs on a database with synced Jira issues and no support tickets
- **THEN** each synced Support issue has a support ticket with its customer, status, dates and how taken
