# Tasks

Coding rules are those of `openspec/config.yaml` and `pulse-v1-baseline` design decision 1:
- `JsonObject` / `JsonArray` only
- SQL only in repositories or `calc` formula SQL
- nothing blocking the event loop
- Allman braces

**Privacy:** fixtures and tests use Person A–D and `PROJ-*`, never live names or keys.

**Running the DB tests:** `DB_PASSWORD=pulse_secret_dev PULSE_REQUIRE_DB=true mvn -o test` from a scratchpad copy of `backend`, `seed`, `openspec` and `reference`. A test that reports skipped does not count as passing.

## 1. TFS people and read window

- [x] 1.1 Six `calc/work` queries read `pull_requests_with_people`, `pr_reviews_with_people` and `commit_days_with_people` (design decision 1).

  Verify: `WorkCultureInputsTest.breadthCountsTheRepositoryOfALivePullRequestLinkedThroughItsTfsAccount` fails on the old query (5 ≠ 6) and passes. The related culture, effort, progress and workload test classes pass, none skipped.
- [x] 1.2 Set `TfsConnector.FULL_READ_DAYS` to 90 and update the `backfillDays` help text.

  Verify: a `TfsSyncTest` case with no cursor and no backfill asks for PRs from 90 days back, and the existing backfill test still passes.

## 2. PR keyword classes

- [x] 2.1 Add the PR row's linked Jira labels (`workItemLabels`) to `PrFormulas.PR_ROW`.

  Verify: a `PrFormulas` test where a PR with `work_item_key = PROJ-1` carries that issue's labels.
- [x] 2.2 In `PrStandard`, add whole-word keyword classes (automation, refactorPerf, tests) and use them for `automation`, `kinds` and `tests`. Drop the no-work-item rule from `automation` (design decision 2).

  Verify, in `PrStandardTest`:
  - "decimal" does not match `ci`
  - the repository "QA Pipeline" and the branch `feature/ci-fix` match automation
  - a merged PR with no work item and no keyword is not automation
  - a label "Automation-Testing" on the linked issue counts for tests
  - `refactor(x):` titles still match
- [x] 2.3 Update the `how` texts of the three parameters in `CultureParameters`.

  Verify: `WorkCultureInputsTest.theKeysAreThoseOfTheParameterTable` passes, and a culture detail response shows the new texts.

## 3. Saved detections

- [x] 3.1 Add `ExtraItemRepository.saveDetected`: insert, or on a conflicting detection key update `is_done` only while the item is pending.

  Verify: a repository test where a rejected item stays rejected, a pending one gets its `is_done` refreshed, and a second save adds no row.
- [x] 3.2 Add the `effort.detect-extra` `JobSpec`: hourly and after Jira and TFS syncs. For each linked person it reads `work.extraDetected` for the current quarter and saves the `midsprint`, `takeover` and `help` items, off the event loop.

  Verify: a job test on fixtures (a mid-sprint sprint change and a reassignment for Person A) creates two pending items with evidence, and a rerun creates none.
- [x] 3.3 Make `WorkCultureFormulas` count extra items with `state <> 'rejected'`. The bonus path stays confirmed-only.

  Verify: `WorkCultureInputsTest` with pending, confirmed and rejected items counts pending + confirmed. `CultureScore.valueBonus` tests are unchanged.

- [x] 3.4 Tighten detection in `EffortFormulas`: takeovers only while In Progress or In Review, never a bounce-back or a bulk edit (60 s, by actor name), once per issue; mid-sprint additions skip bulk edits and count once per issue.

  Verify: `EffortFormulasTest.onlyGenuineMidWorkTakeoversAreDetected` and `midSprintAdditionsSkipBulkEditsAndCountOncePerIssue`; the read-only probe on `pulse_live` gives realistic counts.
- [x] 3.5 Positive-signal bands (2/1/1/1, 0 left out) for `mid_sprint_work_absorbed` and `helped_others`, and band text without repeated thresholds.

  Verify: `CultureScoreTest.extraWorkIsAPositiveSignal`; on `pulse_live` 1 item scores 4 and 2 or more 5. A value whose other parameters all score 5 still dips with 1 item (weighted average), as decided.

## 4. Discipline c, d and i

- [x] 4.1 `HygieneFormulas` returns `unexcusedOther`: unexcused violations except `end_push` and `todo_done`. Discipline rule i reads it.

  Verify:
  - `HygieneFormulasTest` counts it
  - `DisciplineTest`: 6 unexcused pushes alone give no rule i adjustment
- [x] 4.2 `DisciplineFormulas` fills `replan` from the person's slippage pushes in the window and `status` from `todo_done` violations against issues moved to Done, when there is no `discipline_inputs` row (design decision 4).

  Verify: a DB test where 4 pushes (1 late) give 75% and −0.25, and 20 moved to Done with 3 skipped give 85% and −0.25. A `discipline_inputs` row still wins.
- [x] 4.3 Update the `Discipline` class Javadoc rule list and `docs/calc.md` section 5.

  Verify: the documented rules match `DisciplineTest`.

## 5. Effort predictability fallback

- [x] 5.1 Add the alternate `logged_vs_estimate` definition in `CultureParameters` (higher is better, 90/80/65/50, "End Time" how text), and pick it in `CultureScore.parameter` when the input's `basis` is `endTime`.

  Verify: `CultureScoreTest`: 80% on End Time scores 4, and the estimate basis keeps its bands.
- [x] 5.2 Compute the End Time share in `WorkCultureFormulas` / `JiraCulture` from cycle end versus `issue_slippage.original_dev_end`, for the last 3 finished sprints, when no done issue has an estimate.

  Verify:
  - `JiraCultureTest` covers on-time, late and no-End-Time issues
  - `WorkCultureInputsTest` gives `basis: endTime` with no estimates and the old ratio with them

## 6. Not-applicable thresholds

- [x] 6.1 `review_comments_standard` is null with note `sample` under 5 comments written in the month. `others_bugs_fixed_proactively` is null with note `pool` when fewer than 5 bugs were unassigned in the quarter. `CultureScore.parameter` shows both notes as "Not enough data".

  Verify: `CultureBugInputsTest` and `WorkCultureInputsTest` cover both thresholds at 4 and 5, and `CultureScoreTest` shows the display text and re-normalized weights.
- [x] 6.2 Show the note in the culture value table on the frontend if it isn't already rendered from `display`.

  Verify: `npm run lint` and `npm run build` pass, and the Collaboration table shows "Not enough data".

## 7. Integration on live

- [ ] 7.1 Full backend test run in the scratchpad copy. Then `npm run lint` and `npm run build`.

  Verify: all green, no DB test skipped.
- [ ] 7.2 On `pulse_live`, after an Admin-approved 90-day TFS backfill and one detection job run, recompute open-quarter culture inputs for every linked person and compare with the audit.

  Verify: Breadth counts repos; automation PRs no longer equal the no-work-item count; mid-sprint and helped are non-zero where the changelog has events; Discipline c and d show for people with pushes; comment quality and self-picked show "Not enough data". Real names stay out of the PR text.

## Workflow follow-up

- Track 2 reviews `calc/work` and `modules/effort` changes.
- Archive the change after merge.
