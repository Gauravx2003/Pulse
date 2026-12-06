# Proposal

## Why

An audit of the culture parameters against live Jira and TFS data (December 2026) found three kinds of problem:

- **Data is dropped.** Six calculation queries read the person columns of the raw TFS tables. Live rows only carry account ids, so those columns are always null and the queries find nothing.
- **Parameters assume a workflow the team doesn't follow.** They expect conventional PR title types (`refactor:`), Jira estimates, a "risk" label and `discipline_inputs` rows. None of these are used, so the parameters are empty, or inflated in the case of "Automation PRs".
- **Data Pulse already holds is not wired in.** The changelog already shows sprint additions, reassignments and End Time (Dev) pushes, but no culture parameter or Discipline rule reads them.

Culture values carry a data share in appraisal, so empty or skewed parameters move people's scores.

## What Changes

**TFS data**
- Calculation queries read people through the `*_with_people` views, so live TFS PRs, reviews and commit days count for their linked person.
- The TFS connector's default read window goes from 30 to 90 days, so one sync covers a whole quarter.

**PR parameters, by keyword instead of title type**
- **BREAKING (scores):** "Internal tools, scripts & automation PRs" counts only merged PRs whose title, source branch or repository has the whole word `pipeline`, `ci`, `script`, `automation` or `infra`. A missing work item no longer makes a PR count.
- "Core refactoring / perf PRs" matches `refactor`, `perf` or `performance` in the PR title or the linked Jira issue's labels.
- "Reusable templates & test coverage" matches `test`, `testing`, `junit`, `pytest` or `template` in the same places. It still adds done Jira issues with a template or automation label.

**Changelog-detected extra work**
- Detected mid-sprint additions, takeovers and help on others' issues are saved as pending extra-mile items by a scheduled job, so managers can confirm or reject them in Effort.
- "Mid-sprint work absorbed" and "Helped others & issue takeovers" count pending and confirmed items. A rejected item never counts.
- The extra-mile bonus still counts confirmed items only.

**Discipline**
- Rule c (re-planning) is read from End Time (Dev) pushes: proactive versus late.
- Rule d (status accuracy) is read from skipped To Do → Done moves, against the issues the person moved to Done.
- Rule i stops counting `end_push` and `todo_done` violations, so the same event never costs twice.

**Effort predictability**
- With no estimates on the done issues, the parameter scores the share of done issues finished on or before their first End Time (Dev). Higher is better, bands 90 / 80 / 65 / 50.

**Not applicable when there isn't enough data** (the parameter's weight is shared among the rest of the value)
- "Review comment quality" when the person wrote fewer than 5 review comments.
- "Self-picked bug fixes" when fewer than 5 bugs were unassigned in the quarter.

**Already correct, no change**
- Finished sprints are already chosen by end date, so unclosed sprints such as 10.0.2 count.
- Blocker resolution time already includes Waiting.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `culture/culture-values`:
  - Discipline rules c, d and i
  - PR keyword parameters
  - Effort predictability fallback
  - Extra-work counting for two parameters
  - Not-applicable thresholds for comment quality and self-picked bugs
- `work/effort-extra-mile`: detected items are saved as pending items for review.
- `admin/integrations-connectors`: the TFS read window is 90 days by default.

## Impact

**Code**
- `backend/calc/work`: `WorkCultureFormulas`, `EffortFormulas`, `ProgressFormulas`, `WorkloadFormulas`, `PrStandard`, `DisciplineFormulas`, `HygieneFormulas`, `JiraCulture`.
- `backend/calc/core`: `CultureParameters`, `CultureScore`, `Discipline`.
- `backend/modules/effort`: a new detection job and repository insert.
- `backend/modules/connectors/tfs/TfsConnector`.

**Data**
- No schema change. Saved items are `extra_items` rows with `state = 'pending'`.

**Scores**
- Open-quarter culture and Discipline scores change on recompute.
- Closed-quarter snapshots keep their frozen values.

**Ownership**
- `calc/work` and `modules/effort` belong to Track 2. The PR needs Track 2's review.
