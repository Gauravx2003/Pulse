# Spec Delta

## MODIFIED Requirements

### Requirement: Discipline rules
Discipline SHALL be data only:
- a base band from rule a: compliance 95/85/70/50 → 5/4/3/2, else 1
- adjustments from rules b–i: stale, re-planning, status accuracy, time logging, early blockers, process adherence, attendance and Jira hygiene
- never more than 1 below the base
- 3.0 until 4 weeks of data exist

Rule i SHALL count the person's Jira violations and late or silent pushes in the hygiene window that are neither ignored nor marked legit. At or above the major cut-off (default 6) it SHALL subtract 0.5; at or above the minor cut-off (default 3) it SHALL subtract 0.25. Rule i SHALL apply only while the Jira hygiene in Discipline rule is on, and only to a person who has Discipline data.

#### Scenario: Under four weeks
- **WHEN** a person has 2 weeks of data
- **THEN** Discipline shows 3.0

#### Scenario: Jira hygiene adjustment
- **WHEN** a person with Discipline data has 4 unexcused Jira violations in the window
- **THEN** Discipline shows the adjustment "Jira hygiene −0.25" with the count

#### Scenario: Excused violations
- **WHEN** 2 of those 4 violations are marked legit
- **THEN** the Jira hygiene adjustment is no longer applied

#### Scenario: Rule off
- **WHEN** the Jira hygiene in Discipline rule is off
- **THEN** violations still show in the Jira violations section and Discipline has no rule i adjustment
