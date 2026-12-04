# Spec Delta

## MODIFIED Requirements

### Requirement: Data parameters
Each data parameter SHALL be scored 1–5 by its bands and averaged by weight, with the parameters, sources, weights and bands of the culture parameter table (change culture-values-real-stack, design.md §2). Within each value the parameter weights SHALL total 100%. A parameter with no data or no opportunity SHALL be left out and remaining weights re-normalized.

#### Scenario: No opportunity
- **WHEN** a person has no customer visits in the quarter
- **THEN** "Customer visit CSAT" is marked not applicable and excluded, and the other Outcome Ownership weights are re-normalized

#### Scenario: Weights per value
- **WHEN** the parameter weights of any value with data parameters are added up
- **THEN** they total 100%

#### Scenario: Lower is better
- **WHEN** a person's median PR review turnaround is 10 hours
- **THEN** "PR review turnaround time" scores 4 (≤ 12 h) under bands ≤ 4 / 12 / 24 / 48 h

## ADDED Requirements

### Requirement: Sources limited to the real stack
Every data parameter SHALL be measured from Jira, Microsoft TFS or Pulse's own records (1:1s, kudos, customer visits, attendance, training, weekly pulse, Effort). No parameter SHALL read Confluence, PagerDuty, Slack, an idea board or code-ownership attribution, and no parameter SHALL be a self-reported or seeded signal.

#### Scenario: Source labels
- **WHEN** a user opens any value's parameter table
- **THEN** every source label names Jira, TFS or a Pulse area, such as "Jira · last 3 sprints", "TFS · last month" or "Pulse 1:1s · quarter"

#### Scenario: Retired parameters
- **WHEN** a user opens Decision Making
- **THEN** "Decisions documented" and "Decisions reversed" are not shown, and the parameters are "Blocker & clarification resolution time", "PR review turnaround time" and "Scope & estimate stability"

### Requirement: Source not connected
A parameter whose source has no connected data for the person SHALL be treated as no data: it is left out, the other weights are re-normalized and the table marks it "Source not connected". It SHALL never count as a 0 or a band 1.

#### Scenario: TFS not connected
- **WHEN** live data has no TFS pull requests
- **THEN** "Clean PR builds", "PR review turnaround time", "Small, focused PRs", "PR reviews given" and "Review comment quality" show "Source not connected", and each value is scored from its remaining parameters

#### Scenario: Demo keeps TFS values
- **WHEN** the demo seed is loaded
- **THEN** the TFS parameters show seeded pull request values and score by their bands

### Requirement: A count of zero
For a count parameter whose last cut-off is 0, a count of 0 SHALL be left out as no opportunity, except "Self-picked bug fixes", which SHALL score 1 at 0. Every such rule SHALL be stated in the parameter's "how it is measured" text.

#### Scenario: Self-picked bug fixes at zero
- **WHEN** a person picked up and resolved no unassigned bugs in the quarter
- **THEN** "Self-picked bug fixes" scores 1 and counts in Problem Solving

#### Scenario: No spikes
- **WHEN** a person completed no Spike or POC issue in the quarter
- **THEN** "POCs, spikes & R&D tasks delivered" is not applicable and the other Risk Appetite weights are re-normalized

### Requirement: Discipline rule b and g inputs
Discipline rule b SHALL count only issues that can be stale: In Progress or In Review, never In QA or a Waiting status. The PR review part of rule g SHALL be the person's PR standard % on TFS pull requests, and SHALL be left out while the person has no TFS pull requests.

#### Scenario: Waiting and QA are not stale
- **WHEN** a person has 3 idle issues, 2 of them In QA and 1 In Progress past the stale threshold
- **THEN** rule b counts 1 stale ticket and applies no "3 or more" adjustment

#### Scenario: Rule g without TFS
- **WHEN** a person has no TFS pull requests in the month
- **THEN** rule g averages only the parts that have data and the PR review part is not shown as 0

## REMOVED Requirements

### Requirement: Reported inputs without a live source
**Reason**: Every parameter now comes from Jira, TFS or Pulse. The parameters that were reported inputs (manager follow-ups, decisions documented, median time to decide, decisions reversed, root-cause analyses, spikes and experiments, ideas piloted, risks raised, time to productivity, cross-team issues, docs and templates shared, hours saved) are either retired or replaced by a measured parameter.
**Migration**: The seeded `culture_signals` rows of retired parameters are no longer read. "Follow-ups needed from the manager" becomes "1:1 action items closed on time" (Pulse 1:1s). "Spikes and experiments run" becomes "POCs, spikes & R&D tasks delivered" (Jira). "Risks raised in planning" becomes "Early risks & blockers raised" (Jira). "Cross-team issues" folds into "Cross-component work & kudos". Closed-quarter snapshots keep their frozen scores.
