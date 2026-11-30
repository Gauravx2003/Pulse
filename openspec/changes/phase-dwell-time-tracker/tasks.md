# Tasks: Phase dwell time and bottlenecks

Every handler, service and repository follows the Vert.x & Java Coding Standards (`pulse-v2-live-connectors` decision 0, `openspec/config.yaml`):
- `JsonObject` / `JsonArray` only, with no DTOs
- SQL in `WorkSql` (calc) or `BaseRepository` repositories, never in services or handlers
- pure `CalcService` descriptors
- nothing blocking the event loop
- Allman braces, with blank lines between blocks

Test data is anonymised: Person A–D and `PROJ-*` keys. No live name, hour or host goes into a commit or a task note.

**Order:**
1. Group 1 comes first.
2. Groups 2, 3 and 4 build on it and can land in any order.
3. Group 5 runs last.

## 1. Phase dwell calculation (Track 2, calc)

- [x] 1.1 On `pulse_live`, list the distinct transition `to_value` names, counts only. Do not commit the output. Then check each against design decision 2: names that would get no phase, and QA-like names missing from `QA_STATUSES`. Record the decision here: extend `QA_STATUSES` or the defaults, or leave as is.

  Verify: this task notes how many names were found, how many get no phase, and which list changed, if any.

  Result (2026-11-28, read-only):
  - 11 distinct names were found.
  - 5 get no phase. All 5 are To Do- or Done-category names, and none is Dev-like.
  - 1 review name no issue holds today still gets Review, by the name rule.
  - No QA-like name is missing from `QA_STATUSES`.
  - Decision: both lists stay as they are, and no list changed.
- [x] 1.2 Add `calc/work/PhaseDwell.java` (pure): `classify`, `stints`, `dwell`, `bottleneck` (design decisions 1–4).
  - Move `QA_STATUSES` here.
  - `WorkloadFormulas.DEV_DELIVERY` reads it from here.

  Verify: a new `PhaseDwellTest` covers every scenario of `specs/work/phase-dwell`:
  - status names, unknown status
  - review across a weekend, two review stints, assignee on leave
  - QA started late, no QA timestamps
  - seed issue with no history
  - review past the threshold, exactly at the threshold, bounced back, dormant

  On-time delivery tests stay green.
- [x] 1.3 Add the rules `reviewWaitAlertDays` and `qaWaitAlertDays` to `RuleCatalogue`:
  - in the defaults and the Staleness & capacity group
  - integer 1–10, step 1, unit " d"
  - filled in for older versions by `withDefaults`

  Add `PHASE_WAIT_HIGH = 2` to `WorkThresholds.json`.

  Verify:
  - `RulesRoutesTest` covers the default of 2 and the refusal of 0
  - the rules contract test is updated and passes
- [x] 1.4 Add the batched loader `PhaseDwell.load(ctx, issueIds)`, with one query each for transitions, the status name map and QA starts. Add `PhaseFormulas` with `work.phaseDwell {issue}`, registered with the same topics as `work.issue` (design decision 5).

  Verify:
  - a `WorkloadFormulasTest`-style DB test (`DB_PASSWORD` + `PULSE_REQUIRE_DB`) inserts a `PROJ-1` issue with Code Review → In QA transitions and a QA interval
  - it checks the phases and the split through `CalcService`
- [x] 1.5 Put `phase` on each issue of `work.liveSprint`, `work.openIssues` and `work.issue`. In `Workload.flags`, add Review wait and QA wait. Make `Workload.stalable` false for In Review with a recorded review entry (design decision 6).

  Verify:
  - `WorkloadTest` covers the work-items scenarios "Waiting on a reviewer" and "Review with no recorded entry"
  - `WorkloadOracleTest` and the seed oracle figures are unchanged
- [x] 1.6 Document phases, the status name rules, the company calendar and the QA split limit (time tracking) in `docs/calc.md` and `docs/live-connectors.md`.

  Verify: both docs name the two rules and the "no status history" case.

## 2. Work items, Overview and Issue drawer (Track 2)

- [x] 2.1 Add `bottlenecked` to `WorkService.LIVE_FILTERS` and `OPEN_FILTERS`, with chip counts. Return `phases` in `GET /work/issues/:key`.

  Verify:
  - the work `contract.test` covers the new filter and the `phases` shape
  - `WorkRoutesTest` covers the scenario "Filter bottlenecked" (3 of 7)
- [x] 2.2 Frontend:
  - **Chips.** Add the Bottlenecked chip to `WorkItemsView.vue`, in the live and Open issues views.
  - **Badges.** Add Review wait / QA wait badge text and the days waited to `presentation.js`. They show on Overview and Work items.
  - **Drawer.** Add a Phase breakdown section to `IssueDrawer.vue`, above Date & time verification (design decision 7):
    - token colours only
    - `role="img"` with a full `aria-label`
    - "No status history" when there is none

  Verify:
  - `live-work-items.spec.js` uses a stubbed API with `PROJ-*` issues and Person A
  - it covers the chip count, the badges, the bar segments, the QA split, and the no-history text
  - `npm run lint` is clean
- [x] 2.3 Nudge: add Review wait and QA wait to `NudgeService.NUDGEABLE`, with a message template per flag. The error code stays `not_stale`, with new text (design decision 9).

  Verify:
  - `NudgeServiceTest` covers "Nudge a bottlenecked issue" and the existing rate-limit scenario
  - a non-flagged issue still answers 422

## 3. Team utilization card (Track 2)

- [x] 3.1 Add `work.phaseBottlenecks {people, period}` (design decision 8):
  - averages over the issues resolved in the period that have history, with `n`
  - the stalled top 5 and `total`, from `work.openIssues`

  Verify: a calc test covers the team-utilization scenarios: averages 1/2/3/6 → 3.0 with n = 4, 7 stalled → 5 shown and "+2 more", and no history.
- [x] 3.2 Add the "Phase bottlenecks · {period.short}" `PlCard` to `TeamUtilizationView.vue`, in the live and period layouts. Rows open the Issue drawer.

  Verify:
  - `utilization.spec.js` (stubbed) shows the card title with the period, the averages, the stalled list, and that a row opens the drawer
  - `npm run lint` is clean

## 4. Action Center (Track 2)

- [x] 4.1 Add `PhaseBottleneckActionProvider` and register it in `WorkModule.actionProviders()` (design decision 9):
  - Medium items, or High past 2× the threshold
  - Open (Issue drawer) and Nudge when rule `nudge` is on
  - no effect on the stale-issues item

  Verify:
  - a provider test covers "Review wait item", "Long QA wait" and "Nudges off", using Person A/B and `PROJ-12`
  - the Action Center `contract.test` and `action-center.spec.js` pass
  - the seed Action Center list is unchanged

## 5. Integration and acceptance

- [x] 5.1 Add one Jira fixture in `backend/src/test/resources/live-fixtures/jira/`:
  - Code Review → In QA → Done changelog
  - a Start Time (QA)
  - `PROJ-*` key, no real name or email

  Verify:
  - `JiraFixturesTest` and `JiraShapeTest` pass
  - the live-flow e2e opens that issue's drawer and shows Review and QA segments
- [x] 5.2 Acceptance on `pulse_live`, counts only, not committed:
  - open issues flagged Review wait and QA wait
  - Stale count before and after decision 6
  - one drawer checked by hand against its Jira changelog

  Verify: this task notes the counts and that the hand check matched.

  Result (2026-11-28):
  - Method: read-only, on a scratch copy of `pulse_live` (dropped afterwards), with the current build and the default rules (2 d each).
  - 33 open issues of 4 people. 23 have status history.
  - Flags: 5 Review wait and 2 QA wait. The Bottlenecked chips add up to 7.
  - Stale: 5 before and 4 after decision 6. 7 In Review issues all have a recorded review stint, and 1 of them was idle past `staleDays`.
  - "Before" is derived as Stale now, plus the In Review issues with a recorded review stint that are idle past `staleDays`, not waiting and not dormant.
  - Hand check: one open issue with Dev, Review and QA stints. Its phases were recomputed outside Pulse from its synced status changelog, on the company calendar (10:00–18:00). Dev, Review and QA all matched the drawer to 0.01 h. It has no Start Time (QA), so there is no split.
- [x] 5.3 Run `openspec validate phase-dwell-time-tracker --strict`, the backend tests with `PULSE_REQUIRE_DB`, `npm run lint` and the e2e suite.

  Verify: all are green.

  Result (2026-11-28):
  - `openspec validate --strict`: valid.
  - Backend, with `PULSE_REQUIRE_DB`: 1497 tests, no failures and none skipped.
  - `npm run lint`: clean.
  - e2e: 151 passed and 2 failed.
    - `jira-hygiene.spec.js` (6.3) found a bug in `PhaseBottleneckActionProvider`, which is fixed. It took the not-applicable marker for a bottleneck, so issues with history and no bottleneck raised items. The spec now passes, and a provider test covers the marker.
    - `effort.spec.js` ("Priya sees her own effort") fails because of the uncommitted unplanned-work fallback in `Effort.java` / `EffortFormulas.java`. That work is outside this change, and this change does not touch effort.

## Workflow follow-up

- Archive the change after review, and sync the specs into `openspec/specs/`.
