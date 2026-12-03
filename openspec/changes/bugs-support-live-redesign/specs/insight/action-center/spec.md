# Spec Delta

## MODIFIED Requirements

### Requirement: Effort, training, review and quality triggers
The system SHALL raise:
- extra-mile items awaiting confirmation Medium
- visits to verify Medium
- overdue visit reports Low
- training final review due High
- mentor blockers in the last 5 days High
- open 360° reviews Medium when 10 or fewer working days remain
- high-severity bugs Medium: open High bugs assigned to the team, and High bugs nobody is assigned to
- rubber-stamp approvals Low

#### Scenario: Mentor blocker
- **WHEN** a mentor raised a blocker 2 days ago
- **THEN** a High item appears for the manager

#### Scenario: High bug unassigned
- **WHEN** an open High bug has no assignee
- **THEN** the manager's high-severity bugs item lists it

#### Scenario: No dispute trigger
- **WHEN** an old bug dispute row is still undecided
- **THEN** no "Disputed attribution" item appears
