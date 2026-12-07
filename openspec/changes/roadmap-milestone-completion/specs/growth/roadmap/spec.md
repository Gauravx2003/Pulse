## MODIFIED Requirements

### Requirement: Milestones
The system SHALL show a timeline of milestones agreed in 1:1s. An employee SHALL propose a milestone (outcome, when, value it grows) and it SHALL show as Proposed until their manager confirms it; the employee SHALL be notified when it is confirmed. A milestone the manager adds to a report's road map SHALL be agreed when added (Confirmed, with no separate confirm step) and the person SHALL be notified that it was added.

#### Scenario: Propose
- **WHEN** an Employee proposes a milestone
- **THEN** it shows Proposed and the manager is notified to confirm

#### Scenario: Confirm a proposal
- **WHEN** the manager confirms a milestone the Employee proposed
- **THEN** it shows Confirmed and the Employee is notified that it was confirmed

#### Scenario: Manager adds a milestone
- **WHEN** a manager adds a milestone to a report's road map
- **THEN** it shows Confirmed at once, no Confirm item is raised, and the report is notified that a milestone was added

### Requirement: Permissions and visibility
Only the person, their manager and all.view holders SHALL see a road map. Only the manager SHALL confirm milestones, mark a milestone Done, decide a Done request, rate skills and set the promotion target. No one SHALL do any of these on their own road map. Only the person SHALL request Done on their milestone.

#### Scenario: Peer access
- **WHEN** a peer opens another's road map
- **THEN** access is refused

#### Scenario: Manager on their own road map
- **WHEN** a manager tries to mark Done, rate a skill or set the promotion target on their own road map
- **THEN** the request is refused and nothing changes

## ADDED Requirements

### Requirement: Milestone progress
On a confirmed milestone that is not Done, the system SHALL let the manager set the stage to Up next or In progress, the progress from 0 to 100% and a short status note. The person SHALL be able to move their own milestone to In progress and set its progress, but not mark it Done. A proposed milestone SHALL NOT be updated until it is confirmed. Updates SHALL be refused with a conflict when the milestone changed since it was read.

#### Scenario: Manager sets progress
- **WHEN** the manager sets a confirmed milestone to In progress at 40% with the note "On track"
- **THEN** the timeline shows it In progress with 40% and "On track"

#### Scenario: Out-of-range progress
- **WHEN** a progress of 120 is sent
- **THEN** the request is refused with a field error and nothing changes

#### Scenario: Stale update
- **WHEN** the milestone changed since the editor read it
- **THEN** the update is refused with a conflict and the screen reloads the milestone

### Requirement: Milestone completion
The person SHALL be able to request Done on a confirmed milestone that is not Done, with an optional note. The milestone SHALL show "Done requested" until the direct manager confirms it, which sets the stage to Done and the progress to 100% and records who completed it and when, or sends it back with a reason of at least 10 characters. The manager SHALL also be able to mark a confirmed milestone Done directly.

#### Scenario: Request Done
- **WHEN** an Employee requests Done on their confirmed In progress milestone with a note
- **THEN** it shows "Done requested", the manager is notified, and the manager's Action center lists it with Review

#### Scenario: Confirm Done
- **WHEN** the manager confirms the request
- **THEN** the milestone shows Done at 100%, the Action center item clears, and the Employee is notified

#### Scenario: Send back
- **WHEN** the manager sends the request back with the reason "Rollout to the second cluster is still pending"
- **THEN** the milestone returns to its previous stage, the reason shows on it, and the Employee is notified that it was sent back

#### Scenario: Short reason
- **WHEN** the manager sends a request back with a reason shorter than 10 characters
- **THEN** the request is refused with a field error

#### Scenario: Manager marks Done directly
- **WHEN** the manager marks a confirmed milestone Done with no pending request
- **THEN** it shows Done at 100% and the Employee is notified

#### Scenario: Request on a proposed milestone
- **WHEN** an Employee requests Done on a milestone that is still Proposed
- **THEN** the request is refused because the milestone is not agreed yet

### Requirement: Completion record
A sent-back reason SHALL show on the milestone until the person requests Done again. A Done milestone SHALL accept no further requests or updates. Every Done request, completion and send-back SHALL be audited.

#### Scenario: Update a Done milestone
- **WHEN** anyone tries to update or request Done on a Done milestone
- **THEN** the request is refused and the milestone is unchanged

### Requirement: Skills matrix rating
The system SHALL let the manager add a skill rating (skill, current level 0–5, level needed 1–5), change a rating and remove a skill from the person's road map screen. The gap SHALL update as soon as the rating is saved. Rating an existing skill name SHALL replace its levels instead of adding a duplicate.

#### Scenario: Rate a new skill
- **WHEN** the manager rates "Distributed tracing" at current 2, needed 3
- **THEN** the skills table shows it with gap "−1"

#### Scenario: Remove a skill
- **WHEN** the manager removes a skill and confirms
- **THEN** it leaves the table, and the empty state shows when none are left

### Requirement: Promotion target
The system SHALL let the manager set, change and clear the person's promotion target: target level L1–L5, target title, target month and an optional cross-team epic key in Jira key form. Readiness SHALL show the new target as soon as it is saved, and the "led a cross-team epic" criterion SHALL be Met only while an epic key is recorded. The person SHALL be notified when their target is set or changed. Changes SHALL be refused with a conflict when the target changed since it was read.

#### Scenario: Set a target
- **WHEN** the manager sets L3 "Senior Engineer" for Apr 2027 with no epic key
- **THEN** Readiness shows "L3 · Senior Engineer · Apr 2027", the cross-team epic criterion is Open, and the person is notified

#### Scenario: Invalid level
- **WHEN** a target level of L7 is sent
- **THEN** the request is refused with a field error

#### Scenario: Clear the target
- **WHEN** the manager clears the target
- **THEN** Readiness shows no target and the criteria stay listed as Open
