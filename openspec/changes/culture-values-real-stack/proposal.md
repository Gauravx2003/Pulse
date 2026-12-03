# Proposal

## Why

The culture values still use the prototype's data parameters. 12 of the 35 are `signal` parameters that read seeded `culture_signals` rows from tools the company does not use: Confluence, PagerDuty, an idea board, Slack `/kudos`, and `git blame` code ownership. On live data these parameters never get a value, so they drop out and the remaining parameters carry the whole data share. The company's real stack is **Jira, Microsoft TFS and Pulse's own workflows** (1:1s, kudos, visits, training, weekly pulse, Effort). The parameters should measure what that stack records.

## What Changes

- **Unchanged formula.** A value score is still `V = min(5, R360 × (1 − s) + S_data × s + B)` with `s = 40%`. A parameter with no data or no opportunity is left out and the other weights re-normalize. Moral & Ethics stays 360° only. Discipline stays data only, from rules a–h, plus rule i (Jira hygiene), which is unchanged.
- **Unchanged value weights.** OO 15, M&E 10, DM 10, PS 10, RA 5, Ad 5, AiE 10, Col 10, Res 5, Rsf 10, Disc 10.
- **New parameter set.** The data parameters, their weights (totalling 100% within each value), their sources and their 1–5 bands follow the table in `design.md` §2. The sources are only Jira, TFS and Pulse.
- **BREAKING: removed parameters.** These parameters go away:
  - `open_bugs_own_code` (`git blame`)
  - `decisions_documented`, `decisions_reversed`, `root_cause_analyses_written`, `docs_templates_prompts_shared` (Confluence)
  - `ideas_proposed_piloted` (idea board)
  - `time_to_productivity_new_tool` (onboarding checklist)
  - `hours_saved_by_automation` (self-reported)
  - `cross_team_issues` (folded into "Cross-component work & kudos")
  - `incidents_handled` from PagerDuty (replaced by "PROD escapes & customer escalations handled")

  Their `culture_signals` seed rows and the "reported input" path for them are retired.
- **New measured parameters** from data Pulse already has or can read:
  - From Jira:
    - blocker and Waiting resolution time
    - estimate and due-date churn
    - Spike and POC issues
    - `risk` label and early blockers
    - components touched
    - PROD bugs and urgent support tickets
  - From Pulse:
    - overdue 1:1 action items
    - confirmed automation or process extra-mile items
  - From TFS:
    - clean PR builds
    - review turnaround
    - refactor and perf PRs
    - automation PRs
    - test, template and CI PRs
- **TFS has no connector yet.** On live data every TFS-sourced parameter has no data. It is left out and the other weights re-normalize, so no one is penalised for a missing source. The demo seed keeps values for these parameters, so the demo screens still show them.
- **Bands and parameter weights stay fixed in code** (`CultureParameters`). They are not added to Rules & thresholds. Value weights and the data share `s` stay editable as they are today.
- **Discipline:**
  - Rule b (stale tickets) counts only issues that can be stale. In QA and Waiting issues never count. This is already true of the live sprint's stale list, and it becomes a stated requirement.
  - The PR review part of rule g reads the PR standard % from TFS pull requests.
- **Kudos come only from the in-app Pulse kudos.** Slack `/kudos` ingestion is removed from the spec.
- **UI.** The culture value detail and the rules table show the new names, sources ("Jira · last 3 sprints", "TFS · last month", "Pulse 1:1s · quarter"), how each is measured, and the bands.

## Capabilities

### New Capabilities

None.

### Modified Capabilities

- `culture/culture-values`: the data parameter set, sources and bands, the retired reported inputs, Discipline rule b (stale issues only) and rule g (TFS PR standard).
- `culture/one-on-ones-kudos`: kudos come from Pulse only, and Slack `/kudos` ingestion is dropped.

## Impact

- **Track 1 (`calc/core`):**
  - `CultureParameters`: new definitions.
  - `CultureScore`: the format of the new parameters.
  - `Discipline`: rule b and g wording and targets.
  - `culture_signals` seed: rows of retired parameters removed.
  - The oracle and `CultureScoreTest` expected values for the demo people.
- **Track 2 (`calc/work`, work data):**
  - `WorkCultureFormulas`: the new Jira and TFS inputs.
  - A migration adding `issues.labels` and `issues.components`.
  - PR data fields for build result, first review decision and PR kind, read from the seed until a TFS source exists.
- **Track 3:**
  - `JiraMapper` writes labels and components.
  - `CultureInputsFormulas`: overdue 1:1 actions, PROD escapes with escalation visits, confirmed automation items, and Pulse-only kudos.
  - UI copy in `CultureView.vue`, `ValueDetail.vue` and `kit/CultureValues.vue`.
  - Jira fixtures with labels and components.
- **Demo:** the demo culture scores change for every value except Moral & Ethics. Snapshots of closed quarters are frozen and do not move.
- **Privacy:** no real names or `MOTADATA-*` keys in specs, fixtures or tests. Use Person A–D and `PROJ-*`.
