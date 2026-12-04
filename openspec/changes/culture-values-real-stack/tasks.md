# Tasks: Culture values on the real stack (Jira + TFS + Pulse)

Coding rules are those of `pulse-v2-live-connectors` design decision 0 and `openspec/config.yaml`:
- `JsonObject` / `JsonArray` only, no DTOs
- SQL only in `BaseRepository` subclasses
- formulas as `Formula` descriptors through `CalcService`
- nothing blocking the event loop
- Allman braces

**Privacy:** no real names, emails or `MOTADATA-*` keys in specs, fixtures, tests or PR text. Use Person A–D and `PROJ-*`.

**Order:**
- Groups 1 (Track 2) and 2 (Track 3) can start together. They change nothing visible.
- Group 3 (Track 2) needs groups 1–2.
- Group 4 (Track 3) can start with group 3.
- Group 5 (Track 1) needs groups 3–4.
- Group 6 (Track 3) needs group 5.
- Group 7 runs last.

The parameter table is design.md §2.

## 1. Work data (Track 2)

- [x] 1.1 Add a migration with the next free Track 2 number: `issues.labels text[] NOT NULL DEFAULT '{}'` and `issues.components text[] NOT NULL DEFAULT '{}'`. Accept them in the ingest shape (`JiraShapeTest`). Verify: migration test and `JiraShapeTest` pass.
- [x] 1.2 Add the PR fields the TFS parameters need (`build_failed_own`, the first review decision time per reviewer, `kind` from the title type, `repo`) to the PR data layer and fill them in the demo PR seed. Verify: the seed test passes, and the PR person formula returns the new fields for a seed person.
- [x] 1.3 Run a read-only count on `pulse_live`: issues with any label, issues with the `risk` label, issues with components, the distinct issue type names (Spike / POC / R&D), and Blocked/Waiting stints per person. Note the counts, anonymized, in design.md Risks. Verify: the note is in design.md.

## 2. Jira connector (Track 3)

- [x] 2.1 `JiraMapper` writes `labels` and `components` (component names) for every issue, ask for `components` in `fields=`, and bump the mapping version so the next sync back-fills them. Verify: a `JiraConnectorTest` case maps labels and components from a fixture issue, and the contract test passes.
- [x] 2.2 Add labels (`risk`, `template`) and components to the `jira-e2e` fixtures for at least two issues each, and one Spike issue, sanitized as `PROJ-*`/`PUL-*`. `jira/` already holds recorded labels and components, and `jira-recorded/` stays as recorded. Verify: `JiraFixturesTest` passes.

## 3. Work culture inputs (Track 2)

- [x] 3.1 `WorkCultureFormulas`: measure the Jira parameters of design.md §2 that are new or changed:
  - `issues_carried_over` per sprint
  - `blocker_resolution_days` (PhaseDwell blocked stints)
  - `scope_estimate_churn`
  - `spikes_pocs_delivered`
  - `early_risks_raised`
  - `mid_sprint_work_absorbed` with takeovers
  - `areas_worked_in` from components and repos
  - `median_cycle_time` ending at In QA or Done
  - `stale_share` without Waiting and In QA in the denominator
  - `logged_vs_estimate` with interval hours
  - `helped_others` without mentees
  - the Jira part of `cross_component_and_kudos`

  Verify: unit tests for each parameter on small fixtures, including the no-data case.
- [x] 3.2 `WorkCultureFormulas`: measure the TFS parameters (`clean_pr_builds`, `pr_review_turnaround_hours`, `refactor_perf_prs`, `automation_prs`, `tests_templates_ci`, plus the existing `median_pr_size`, `pr_reviews_given` and `review_comments_standard`). Return `{raw: null, note: "source"}` when the person has no PR data and no PR source is connected. Verify: tests for the demo seed values and for the "source" note on an empty PR table.
- [x] 3.3 Drop the inputs of retired parameters (`open_bugs_own_code`, `useful_tools_scripts`). Verify: `work.cultureInputs` returns exactly the Track 2 keys of design.md §2, checked by a test.

## 4. People culture inputs (Track 3)

- [x] 4.1 `CultureInputsFormulas`: `one_on_one_actions_overdue` from `one_on_one_actions` (own actions in the quarter past `due_on` and not done, or done after due; null when the person had no 1:1 in the quarter). Verify: unit test with on-time, late and open actions, and the no-1:1 case.
- [x] 4.2 `CultureInputsFormulas`: `prod_escapes_handled` = resolved PROD bugs + resolved High-severity support tickets + reported Escalation visits, replacing `incidents_handled`. Verify: unit test that counts each source once.
- [x] 4.3 `CultureInputsFormulas`: `confirmed_extra_mile_impact` (confirmed `untracked` and `proactivefix` items in the quarter) and the in-app kudos count for `cross_component_and_kudos`. Retire `kudos_received`. Verify: unit tests, including an unconfirmed item that does not count.

## 5. Definitions and scoring (Track 1)

- [x] 5.1 Replace the definitions in `CultureParameters` with design.md §2: names, source labels, how-texts, bands, direction, weights, zero rules and formats. Remove the `signal` format and `signalKeys()`. Verify: a test asserts that each value's weights total 100 and that no source label names Confluence, PagerDuty, Slack, GitHub, an idea board or code ownership.
- [x] 5.2 `CultureScore`:
  - add `zeroScoresOne`
  - add `sourceMissing` from `note: "source"`
  - stop reading `culture_signals`

  Verify: `CultureScoreTest` covers self-picked bug fixes at 0 → 1, a TFS parameter with the source missing (left out, weights re-normalized), and the lower-is-better bands of review turnaround (10 h → 4).
- [x] 5.3 Discipline: rule b and g wording and targets as in the spec delta. On live data, rule g leaves the PR review part out when there are no PRs. Verify: tests for 2 In QA + 1 In Progress stale → 1 stale, and for rule g without PRs.
- [x] 5.4 Remove the seeded `culture_signals` rows of retired parameters, and update the oracle, `CultureScoreTest` and `FullOracleTest` expectations for the demo people. Verify: the full backend suite passes.

## 6. Culture values UI (Track 3)

- [x] 6.1 `CultureView.vue`, `ValueDetail.vue` and `kit/CultureValues.vue`:
  - show the new names, source labels and how-texts from the API
  - show "Source not connected" for `sourceMissing`
  - drop the "reported input" marker
  - in the rules table, describe Discipline rule b as "In Progress / In Review only" and rule g as "TFS PR standard"

  Verify: `npm run lint` and `npm run build` pass, and the culture e2e flow checks Decision Making's three parameters and a "Source not connected" row on live data.
- [x] 6.2 Update the kit demo data (`kitData.js`) so no source label names a retired tool. Verify: `grep` for Confluence, PagerDuty and "Slack /kudos" under `frontend/src` finds nothing, and `npm run build` passes.

## 7. Acceptance

- [x] 7.1 Run the full backend suite, `npm run lint`, `npm run build` and the live flows. Then open Culture values on `pulse_live` for a linked person (local only) and check that every value scores from Jira and Pulse parameters only, with TFS rows marked "Source not connected". Verify: all commands pass, and the check is recorded in the PR text, anonymized.
