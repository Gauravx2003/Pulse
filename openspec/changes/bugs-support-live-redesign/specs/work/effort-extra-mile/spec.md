# Spec Delta

## MODIFIED Requirements

### Requirement: Extra-work detection
The system SHALL detect extra work automatically and show it as Awaiting manager, with points:
- added mid-sprint 1
- incident or hotfix 2
- took over 1
- helped on another's issue 1
- untracked useful work 1
- reviews for others 0.5 per 5
- extra support ticket 1: a resolved support ticket that was self-picked, or that reached the person after their sprint started or outside any sprint
- proactive fix 1.5: a self-picked bug fix

Each item SHALL show its credited values. An issue that earns an extra support ticket or proactive fix item SHALL NOT also earn a mid-sprint or took-over item.

#### Scenario: Mid-sprint addition
- **WHEN** an issue's Sprint field is set after the sprint started
- **THEN** an item appears with 1 point crediting Adaptability and Agility in Execution, with the changelog evidence

#### Scenario: Self-picked bug fix
- **WHEN** Person B self-picks an unassigned bug and fixes it in the period
- **THEN** one Proactive fix item of 1.5 points awaits confirmation, and no took-over item appears for that bug

#### Scenario: Support ticket planned in the sprint
- **WHEN** a support ticket was assigned to Person C and in their sprint at the sprint start, and is resolved
- **THEN** no Extra support ticket item is created

#### Scenario: Support ticket outside a sprint
- **WHEN** a support ticket in no sprint is assigned to Person C and resolved
- **THEN** one Extra support ticket item of 1 point awaits confirmation
