# Spec Delta

## ADDED Requirements

### Requirement: Open bugs in own code not applicable
"Open bugs traced to own code" (Outcome Ownership) SHALL always be not applicable, with the note "No code attribution", and the other Outcome Ownership weights SHALL be re-normalized. No figure SHALL depend on who wrote the code.

#### Scenario: Outcome Ownership without attribution
- **WHEN** Outcome Ownership is calculated for any person
- **THEN** "Open bugs traced to own code" is marked not applicable and the other four parameters' weights are re-normalized to 100%

### Requirement: Bug and support parameters from synced data
For the quarter, "Bugs fixed without reopening" SHALL be the share of the person's fixed bugs with no reopen. "Self-picked bug fixes" (formerly "Others' bugs fixed proactively") SHALL count their self-picked fixes, not applicable at zero. "Support tickets resolved" SHALL count the support tickets they resolved.

#### Scenario: Live bug fixes
- **WHEN** a person fixed 10 bugs in the quarter and 1 of them was reopened
- **THEN** "Bugs fixed without reopening" is 90% of 10

#### Scenario: No self-picked fix
- **WHEN** a person self-picked no bug in the quarter
- **THEN** "Self-picked bug fixes" is not applicable and Problem Solving re-normalizes without it
