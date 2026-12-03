# Spec Delta

## ADDED Requirements

### Requirement: Bug assignment and resolution
The system SHALL track each bug by its assignee, not by a code owner. A bug is open until it is Resolved. It is fixed only when it was resolved with a fix: a bug closed as Aborted, Cannot Reproduce, Duplicate, Won't Fix or a similar non-fix resolution is Resolved with no fixer, and it SHALL NOT count as a resolved bug for anyone.

#### Scenario: Fixed bug
- **WHEN** a Bug assigned to Person A moves to Done with resolution Done
- **THEN** it is Resolved, Person A is its fixer, and it counts once in Person A's bugs resolved

#### Scenario: Duplicate closed
- **WHEN** a Bug assigned to Person A is closed with resolution Duplicate
- **THEN** it is Resolved, has no fixer, and Person A's bugs resolved does not change

### Requirement: Production and reopens
The system SHALL mark a bug In production when it carries a `prod` label in any letter case, and otherwise Staging. It SHALL count a bug's reopens from its status history: each move back from a closed status, other than to Aborted.

#### Scenario: Escaped bug
- **WHEN** a Bug has the labels `UI` and `PROD`
- **THEN** it is counted In production

#### Scenario: Reopened twice
- **WHEN** a Bug moves Done → In Progress, later Done → Reopened, and is finally Done
- **THEN** its reopen count is 2 and it counts once under Reopened

### Requirement: Self-picked fixes
The system SHALL mark a fixed bug self-picked when its fixer moved it from unassigned to themselves, per the tool's changelog, or by Pick up in Pulse. A bug assigned by someone else SHALL NOT be self-picked. A self-picked fix SHALL count as one self-picked fix for its fixer in the quarter it was resolved.

#### Scenario: Picked from the pool
- **WHEN** Person B assigns an unassigned Bug to themselves and later resolves it with a fix
- **THEN** the bug is a self-picked fix for Person B

#### Scenario: Assigned by the lead
- **WHEN** a lead assigns an unassigned Bug to Person B, who resolves it
- **THEN** it is a resolved bug for Person B but not self-picked

### Requirement: Pick up and Mark resolved
The system SHALL let a person pick up an open, unassigned bug, which assigns it to them in Pulse as self-picked. It SHALL let the person a bug is assigned to mark it resolved. A bug assigned to someone else SHALL NOT be picked up.

#### Scenario: Pick up
- **WHEN** Person B picks up an open unassigned bug and marks it resolved
- **THEN** it is a self-picked fix for Person B and a 1.5-point Proactive fix item awaits confirmation

#### Scenario: Already assigned
- **WHEN** Person B tries to pick up a bug assigned to Person A
- **THEN** the request is refused with 409 and nothing changes

### Requirement: Support tickets from Jira
The system SHALL treat every Jira `Support` issue that is not a sub-task as a support ticket, keeping it a work item too.
- **Customer**: the summary text before the first `|`, trimmed, unless that text is a generic label (Support, Support call, Client call…, Customer call…); otherwise empty.
- **How taken**: Assigned for every ticket from Jira (the customer team tells a developer, who creates or takes the ticket); Self-picked only for a ticket taken from the queue in Pulse.
- **CSAT**: empty when unknown.

#### Scenario: Customer from the summary
- **WHEN** a Support issue is titled `ADANI | POC | Agent crash`
- **THEN** the ticket's customer is `ADANI`

#### Scenario: Generic prefix
- **WHEN** a Support issue is titled `Support call | Datastore restore`
- **THEN** the ticket has no customer

### Requirement: Support hours
The system SHALL give a support ticket its hours from the time logged on it in the tool. When none is logged, it SHALL use the person's working hours on that issue, derived from its status intervals with the same rules as Effort and Team utilization, so all three views agree.

#### Scenario: No worklog
- **WHEN** a resolved Support issue has no worklog and its assignee had it In Progress for 6 weighted working hours
- **THEN** the ticket shows 6 h in Bugs & support, and Effort and Team utilization show the same 6 h

## MODIFIED Requirements

### Requirement: Support tickets
The system SHALL list the support tickets each person has taken (self-picked or assigned), with customer, hours, status and CSAT (`— / 5` when unknown). It SHALL let anyone take an unassigned open ticket from the queue, and SHALL require hours and a resolution note to resolve a ticket in Pulse. A ticket resolved after being taken outside the sprint plan SHALL create a pending 1-point Extra support ticket item.

#### Scenario: Resolve ticket
- **WHEN** a person resolves a ticket with hours 2 and a note
- **THEN** the ticket is closed and a 1-point item awaits confirmation

#### Scenario: Jira ticket without CSAT
- **WHEN** a Support issue synced from Jira is listed
- **THEN** its CSAT reads `— / 5`

### Requirement: Views
The system SHALL provide a Team tab for managers and a Person tab; employees see the Person tab only.
- **Team KPIs**: Open bugs (unassigned · in production), Self-picked fixes (quarter), Support tickets (hours this period), Support queue (unassigned).
- **Team tables**: people (Open bugs, High, Bugs resolved, In production, Reopened, Self-picked, Support tickets, Support hours); by period (Created, High, In production, Resolved, Self-picked, tickets, hours).
- **Team queues**: unassigned open bugs and tickets.
- **Person KPIs**: Open bugs assigned (High), Bugs resolved (in production), Self-picked fixes, Support tickets (hours).
- **Person sections**: open bugs assigned (Mark resolved), bugs to pick up (Pick up), a period table, tickets taken (Resolve), and the queue (Take ticket).

#### Scenario: Employee view
- **WHEN** an Employee opens Bugs & support
- **THEN** no Team tab is offered

#### Scenario: Team KPIs
- **WHEN** the team has 12 open bugs, 3 unassigned and 2 labelled prod
- **THEN** the Open bugs tile reads 12 with "3 unassigned · 2 in production"

#### Scenario: No attribution shown
- **WHEN** a manager opens either tab
- **THEN** no code owner, "own code", "fixed for others" or dispute appears

### Requirement: Visibility and fairness
Bug data SHALL follow platform visibility. Copy SHALL not use blame wording, and no figure SHALL depend on who wrote the code.

#### Scenario: Copy check
- **WHEN** open bugs are listed
- **THEN** they are labelled by assignee, and no subtitle names a code owner or uses blame wording

## REMOVED Requirements

### Requirement: Attribution
**Reason**: The team does not record "is caused by" links or use blame on fixing PRs; 3 of 1,464 live bugs have a link, so attribution read 0 for everyone.
**Migration**: Bugs are counted by assignee and fixer. The attribution columns stay in the database unchanged and unused.

### Requirement: Dispute
**Reason**: There is no attribution left to dispute.
**Migration**: The dispute and decide endpoints are removed. Existing dispute rows stay in the database for audit history.

### Requirement: Take it and pick up
**Reason**: "Take it" (the code owner takes the fix) needs attribution.
**Migration**: Pick up and Mark resolved are kept under "Pick up and Mark resolved"; the take endpoint is removed.
