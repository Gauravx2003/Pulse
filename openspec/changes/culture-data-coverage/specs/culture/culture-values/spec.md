# Spec Delta

## MODIFIED Requirements

### Requirement: Discipline rules
Discipline SHALL be data only:
- a base band from rule a: compliance 95/85/70/50 → 5/4/3/2, else 1
- adjustments from rules b–i: stale, re-planning, status accuracy, time logging, early blockers, process adherence, attendance and Jira hygiene
- never more than 1 below the base
- 3.0 until 4 weeks of data exist

Rule c SHALL read the person's End Time (Dev) pushes in the hygiene window: a push made before the promised date has passed is proactive, a late push is not. Rule d SHALL read the person's skipped To Do → Done moves against the issues they moved to Done in the window. Without Jira data for the person, rules c and d SHALL fall back to stored inputs, else be left out.

Rule i SHALL count the person's Jira violations in the hygiene window that are neither ignored nor marked legit, except End Time pushes and skipped To Do → Done moves, which rules c and d already score. At or above the major cut-off (default 6) it SHALL subtract 0.5; at or above the minor cut-off (default 3) it SHALL subtract 0.25. Rule i SHALL apply only while the Jira hygiene in Discipline rule is on, and only to a person who has Discipline data.

#### Scenario: Under four weeks
- **WHEN** a person has 2 weeks of data
- **THEN** Discipline shows 3.0

#### Scenario: Jira hygiene adjustment
- **WHEN** a person with Discipline data has 4 unexcused Jira violations in the window, none of them pushes or skipped moves
- **THEN** Discipline shows the adjustment "Jira hygiene −0.25" with the count

#### Scenario: Excused violations
- **WHEN** 2 of those 4 violations are marked legit
- **THEN** the Jira hygiene adjustment is no longer applied

#### Scenario: Rule off
- **WHEN** the Jira hygiene in Discipline rule is off
- **THEN** violations still show in the Jira violations section and Discipline has no rule i adjustment

#### Scenario: Re-planning from pushes
- **WHEN** a person has 4 End Time pushes in the window, 1 of them late, and no `discipline_inputs` row
- **THEN** rule c shows 75% proactive and subtracts 0.25

#### Scenario: Status accuracy from skipped moves
- **WHEN** a person moved 20 issues to Done in the window and 3 of them went straight from To Do
- **THEN** rule d shows 85% and subtracts 0.25

#### Scenario: A push costs once
- **WHEN** a person's only violations are 6 unexcused End Time pushes
- **THEN** rule c reflects the pushes and rule i applies no adjustment

## ADDED Requirements

### Requirement: PR work-type keywords
The PR parameters SHALL classify merged pull requests by whole-word, case-insensitive keywords, not title type: automation PRs by `pipeline`, `ci`, `script`, `automation` or `infra` in title, branch or repository; refactor/perf PRs by `refactor`, `perf` or `performance`, and templates & tests by `test`, `testing`, `junit`, `pytest` or `template`, in title or linked Jira labels.

#### Scenario: No work item is not automation
- **WHEN** a person merged a feature PR with no Jira key and no automation keyword
- **THEN** "Internal tools, scripts & automation PRs" does not count it

#### Scenario: Repository keyword
- **WHEN** a person merged a PR in the repository "QA Pipeline"
- **THEN** it counts as an automation PR

#### Scenario: Whole words only
- **WHEN** a PR title is "Support decimal values in the grid"
- **THEN** it is not counted as an automation PR, though "decimal" contains "ci"

#### Scenario: Label on the linked issue
- **WHEN** a merged PR's linked Jira issue is labelled "Automation-Testing" and its title has no keyword
- **THEN** it counts toward "Reusable templates & test coverage"

### Requirement: Extra work counted from detection
"Mid-sprint work absorbed" and "Helped others & issue takeovers" SHALL count the person's detected extra-mile items of the quarter that are pending or confirmed, and SHALL NOT count rejected items. Both SHALL be positive signals: none is not applicable, 1 scores 4, and 2 or more score 5.

#### Scenario: Pending counts
- **WHEN** a person has 2 detected mid-sprint items awaiting their manager
- **THEN** "Mid-sprint work absorbed" counts 2 before anyone confirms them

#### Scenario: Rejected is removed
- **WHEN** the manager rejects one of them
- **THEN** "Mid-sprint work absorbed" counts 1

#### Scenario: A positive signal
- **WHEN** a person has 1 counted mid-sprint item
- **THEN** "Mid-sprint work absorbed" scores 4; with 2 or more it scores 5, and "Helped others & issue takeovers" is scored the same way

#### Scenario: None is no opportunity
- **WHEN** a person has no counted mid-sprint item
- **THEN** "Mid-sprint work absorbed" is not applicable and the other Adaptability weights are re-normalized

### Requirement: Effort predictability without estimates
When none of the person's done issues in the last 3 finished sprints has an original estimate, "Effort predictability" SHALL score the share of those done issues finished on or before their first End Time (Dev). Higher is better, with bands 90 / 80 / 65 / 50. Its "how it is measured" text SHALL say which basis was used. With estimates, the hours ÷ estimate ratio SHALL apply as before.

#### Scenario: End Time basis
- **WHEN** a person has 10 done issues with an End Time (Dev) and no estimates, 8 finished on or before the first promised date
- **THEN** "Effort predictability" shows 80% on End Time and scores 4

#### Scenario: Nothing to measure
- **WHEN** a person's done issues have neither estimates nor an End Time (Dev)
- **THEN** "Effort predictability" is not applicable and the other Agility in Execution weights are re-normalized

### Requirement: Too little data for a fair score
"Review comment quality" SHALL be not applicable when the person wrote fewer than 5 human review comments in the month. "Self-picked bug fixes" SHALL be not applicable when fewer than 5 bugs were unassigned in the quarter across the Jira project. Either way, the other weights of the value SHALL be re-normalized and the table SHALL say why.

#### Scenario: Few review comments
- **WHEN** a person wrote 3 review comments in the month
- **THEN** "Review comment quality" shows not applicable and Collaboration is scored from its other parameters

#### Scenario: Small unassigned pool
- **WHEN** only 2 bugs were unassigned in the quarter
- **THEN** "Self-picked bug fixes" is not applicable for everyone, instead of scoring 1

#### Scenario: Enough unassigned bugs
- **WHEN** 8 bugs were unassigned in the quarter and a person picked up none
- **THEN** "Self-picked bug fixes" scores 1
