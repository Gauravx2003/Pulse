# Design

## Context

Findings from the December 2026 audit of `pulse_live` (see proposal.md, Why). Real names are left out.

- **TFS person columns are empty.** Live TFS rows leave `pull_requests.author_id`, `pr_reviews.reviewer_id`, `pr_comments.author_id` and `commit_days.person_id` empty. People are resolved only through the `*_with_people` views, which go via `external_accounts`. Six queries in `calc/work` read the raw tables:
  - `WorkCultureFormulas` (areas)
  - `EffortFormulas` ×3 (help, untracked, reviews)
  - `ProgressFormulas` (open PRs)
  - `WorkloadFormulas` (commit days)

  Two repository methods, `PullRequestRepository` and `IssueRepository.commitDays`, have the same flaw but nothing calls them.
- **PR titles have no conventional type.** Only 2 of 198 PR titles have one, e.g. `ObserveOps 10.0.3 | PROJ-1 | …`. `PrStandard.titleType` therefore finds no `refactor`, `perf`, `test`, `chore`, `build` or `ci`. "Automation PRs" counts every merged PR without a work item, 35 on live.
- **The audit's changelog data:**
  - `extra_items` is empty. `work.extraDetected` finds candidates, but they are only saved when a manager confirms one in Effort, and the culture parameters read `extra_items`. The changelog this quarter has 238 sprint changes and 530 reassignments.
  - There are no estimates and no worklogs. `issue_slippage` has 1,031 pushed issues and `jira_violations` has `end_push` rows. `todo_done` currently has none this quarter.
  - Only 2 bugs were unassigned this quarter.
- **Already correct:**
  - Finished sprints come from `PeriodCalendar.sprints()` by end date, so the Jira state doesn't matter.
  - The `PhaseDwell` blocked phase already includes Waiting.
  - `CultureScore.valData` already re-normalizes over parameters with a non-null `raw`.

## Goals / Non-Goals

**Goals:**
- Each audited parameter reads data that exists on live.
- An N/A parameter's weight is shared among the rest by the existing mechanism, with no new weighting code.
- Saving detected items is idempotent and never overrides a manager's decision.

**Non-Goals:**
- No change to the bonus (confirmed items only), the PR standard screen or `prMinSample`.
- No schema change, and no change to frozen closed-quarter snapshots.
- No deletion of the two dead repository methods. That's left to Track 2.

## Decisions

**1. People through the views.**
- Replace the six raw reads with `pull_requests_with_people`, `pr_reviews_with_people` and `commit_days_with_people`.
- Alternative rejected: back-filling `author_id` at ingest. That changes the connector contract and needs a migration, and the views already exist for this.
- `TfsConnector.FULL_READ_DAYS` goes from 30 to 90. The per-connection `backfillDays` override is unchanged.

**2. Keyword classes in `PrStandard`.**
- A helper classifies a PR from its title, source branch, repository and linked labels, by whole word and ignoring case. Tokens are split on non-alphanumerics, so `QA Pipeline` → {qa, pipeline} and `feature/ci-fix` → {feature, ci, fix}.
- The three classes:
  - automation = {pipeline, ci, script, scripts, automation, infra}, from title, branch and repo.
  - refactorPerf = {refactor, perf, performance}, from title and labels.
  - tests = {test, tests, testing, junit, pytest, template, templates}, from title and labels. `testing` is there so a label such as "Automation-Testing" counts.
- Plural forms are counted as the same word.
- Linked labels come from joining `pull_requests.work_item_key` to `issues.key` in the PR row query, added as `workItemLabels`.
- A conventional title type still matches through the same tokens, so the demo seed keeps its values.
- `kinds` keeps its shape (`refactor`, `perf`) for the existing views. `automation` and `tests` are computed from the new classes.
- Alternative rejected: changing the `prTitle` rule. It governs the PR standard check, not classification.

**3. Saving detections: a job in `modules/effort`.**
- Calculations are read-only, so saving goes in a new `ExtraItemRepository.saveDetected`: `INSERT … ON CONFLICT (detection_key) DO UPDATE SET is_done = EXCLUDED.is_done WHERE extra_items.state = 'pending'`.
- That keeps pending items' done flag current and never touches confirmed or rejected rows.
- A `JobSpec` named `effort.detect-extra` runs hourly and after each Jira and TFS sync, the same pattern as the hygiene refresh. For each linked person, it reads `work.extraDetected` for the current quarter and saves the kinds `midsprint`, `takeover` and `help`.
- Other detected kinds stay suggest-only, as today, so no other extra-mile flow changes.
- The culture query adds `state <> 'rejected'`. The bonus path already filters `state = 'confirmed'`.
- Alternative rejected: counting directly from the changelog in `WorkCultureFormulas` without saving. Managers couldn't remove a wrong detection.
- **Detection tightened after the live probe** (December 2026): a takeover is a reassignment while In Progress or In Review, never back to a previous holder, never inside a bulk edit (the same actor reassigning another issue within 60 seconds), once per issue. Mid-sprint additions skip bulk sprint moves the same way and count once per issue. Stored events carry the actor's name only, so the burst check compares names. On live this took takeovers from 271 to 3: most were self-triage of unassigned To Do issues and bounce-backs.
- **Positive-signal bands:** both parameters keep 0 as no opportunity (left out) and score 1 item 4 and 2 or more 5 (bands 2/1/1/1). With the old 4/3/2/1 bands one item scored 2, pulling the value well below where none (left out) would leave it (user decision). A value whose other parameters all score 5 still dips slightly with 1 item, since 4 is below its average: accepted.

**4. Discipline c and d from hygiene.**
- `DisciplineFormulas` reads, for the hygiene window:
  - **Rule c:** `[proactive, late]` = `[pushes − late pushes, late pushes]`, from the person's `issue_slippage` rows on issues assigned to them with a push in the window.
  - **Rule d:** `[wrong, checked]` = `[todo_done violations not ignored or legit, issues the person moved to Done]`.
- A `discipline_inputs` row still wins when present, for seeded people.
- Rule i excludes `end_push` and `todo_done`. `HygieneFormulas` gains an `unexcusedOther` count, and Discipline reads that. The Jira violations section keeps the full `unexcused`.
- Alternative rejected: keeping both rules on the same event. It double-penalizes (user decision).

**5. Effort predictability fallback in `calc/core`.**
- `CultureParameters` gains an alternate definition for `logged_vs_estimate`: higher is better, bands 90/80/65/50, format `pct`, its own "how" text.
- `WorkCultureFormulas` sets `basis: "endTime"` on the input when no done issue has an estimate, and `CultureScore.parameter` then uses the alternate definition.
- The raw value is the share of done issues in the last 3 finished sprints whose cycle end (first move into QA, else resolution) is on or before `issue_slippage.original_dev_end`. Issues with no End Time are left out, and none left gives N/A.
- Alternative rejected: a separate parameter key. That would break the weights-total-100 rule and the closed snapshots' key set.

**6. N/A thresholds.**
- **`review_comments_standard`:** null with note `sample` when comments written in the month are fewer than 5. This is the constant `CULTURE_MIN_COMMENTS` in `calc/work`, independent of `prMinSample`, which stays at 10 for the PR screen.
- **`others_bugs_fixed_proactively`:** null with note `pool` when fewer than 5 Jira bugs (`Bug`, `Defect`) had an `assignee_change` from empty in the quarter, across the project. Bugs carry no team, so the pool is project-wide.
- `CultureScore.parameter` shows notes `sample` and `pool` as "Not enough data". The weights are re-normalized by the existing mechanism.

## Risks / Trade-offs

- [Keyword false positives, e.g. "test" in "fix the unit test failures"] → Accepted. Such PRs do add tests. Classification is shown in the parameter's evidence.
- [Pending items count before review, so a wrong detection inflates a score until rejected] → The Effort queue shows them, and a reject applies at once through the topic.
- [Scores shift for the open quarter on deploy] → Expected. Closed-quarter snapshots are frozen. Note the change in the release notes.
- [The job runs `extraDetected` for every person every hour] → It's a cached formula, 19 people. Run off the event loop like the hygiene refresh.
- [A 90-day first read is slower] → Paging already limits it, and only a first or backfill sync pays the cost.

## Migration Plan

1. Deploy.
2. On live, run a one-time TFS backfill of 90 days so September–October PRs are stored. This needs Admin approval, because it calls the TFS server.
3. Let the detection job run once.
4. Recompute and compare open-quarter culture inputs before and after.

Rollback: revert the code. Saved pending items stay harmless, and managers can reject them.
