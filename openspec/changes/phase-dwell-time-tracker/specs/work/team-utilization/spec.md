# Spec Delta

## ADDED Requirements

### Requirement: Phase bottlenecks card
The Team tab SHALL show a "Phase bottlenecks · <period>" card for the live sprint and for a closed period. It SHALL have two parts:
- **Average time per phase:** average Dev, Review and QA working days per issue that reached Done in the period and has status history, with the number of issues it is based on.
- **Stalled now:** the open issues currently flagged Review wait or QA wait, longest wait first, at most 5. Each row opens the Issue drawer.

#### Scenario: Averages
- **WHEN** 4 issues of the team reached Done in the period, with Review times of 1, 2, 3 and 6 working days
- **THEN** the card shows an average Review time of 3.0 days, based on 4 issues

#### Scenario: Stalled list
- **WHEN** 7 open issues of the team are flagged Review wait or QA wait
- **THEN** the card lists the 5 with the longest current wait, each with its key, assignee, phase and working days, and reads "+2 more"

#### Scenario: No history
- **WHEN** no issue done in the period has status history
- **THEN** the averages read "No status history in this period", and the stalled list is still shown
