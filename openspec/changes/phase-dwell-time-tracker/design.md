# Design

## Context

See proposal.md (Why). What exists today:

- **Status history.**
  - Every Jira changelog status item is an `issue_events` row with `kind = 'transition'`, `field = 'status'`. Its `from_value` and `to_value` hold **Jira's status names** (`JiraMapper.events` / `changeValue`), for example "Code Review" or "In QA".
  - Index `issue_events_issue_idx (issue_id, occurred_at DESC)` covers reads per issue.
  - Seed issues have only a synthetic "Status → In Progress" transition (`WorkSeedMappers.events`). They never have a review or QA transition.
- **Current status.** `issues_with_assignee` carries:
  - `status`: Pulse's four statuses (To Do / In Progress / In Review / Done)
  - `status_name`: Jira's name (V298)
  - `waiting`: true in a configured Waiting status, by default In QA, Waiting and Blocked (V297)

  `JiraMapper.status` maps a Jira status to In Review when its name contains "review". In QA stays In Progress with `waiting = true`.
- **QA timestamps.**
  - Start Time (QA) is stored as `issue_work_intervals.starts_at` for `kind = 'qa'` (V295). It is only written when the issue has no Jira time tracking.
  - `WorkloadFormulas.QA_STATUSES = {"in qa"}` already names the QA statuses for On-time delivery.
- **Working time.**
  - `WorkIntervals.hours` splits `[{startsAt, endsAt}]` into working hours per day, inside `workday.start`–`workday.end` and capped at `dayHours`.
  - `WorkloadFormulas.days(ctx, person)` returns both a personal calendar and a **company** calendar (`Days.company`: weekdays without company holidays).
- **Flags.**
  - `Workload.flags` builds the `[tone, label]` signals that the live sprint (`work.liveSprint`), Open issues (`work.openIssues`) and the drawer (`work.issue`) show.
  - `Workload.stalable` already excludes `waiting` issues. It still includes In Review.
- **Nudge.** `NudgeService.NUDGEABLE = ["Stale", "Not started"]`. Any other issue answers 422 `not_stale`.

## Goals / Non-Goals

**Goals:**
- One pure calculation of phase dwell per issue, reused by the drawer, the flags, the Team card and the Action Center.
- No migration and no connector change. Everything is read from rows already synced.
- The seed demo and its oracle figures do not change.

**Non-Goals:**
- Knowing who the reviewer or QA person is. Pulse stores no reviewer, so nudges go to the assignee (decision 9).
- Phase dwell for issues without status history. Times are never guessed from `started_on` or `resolved_on`.
- Feeding phase dwell into Discipline, the performance index or culture facts.
- A Jira status catalogue or per-connection phase mapping UI.

## Decisions

### 0. Coding standards

As `pulse-v2-live-connectors` decision 0 and `openspec/config.yaml`:
- `JsonObject` / `JsonArray` only, with no record or DTO for phase data. The existing `Days` loader record stays as it is.
- SQL lives in `calc/work` through `WorkSql` (calc loaders) and in module repositories through `BaseRepository`. No SQL in services or handlers.
- `CalcService` descriptors are pure functions of their loaded inputs.
- Nothing blocks the event loop.
- Allman braces, with blank lines between logical blocks.

### 1. Status stints from transitions

- **Reading the history.** `PhaseDwell` reads an issue's status transitions ordered by `occurred_at`, then `external_id`.
- **Building stints.**
  - Stint *i* runs from transition *i* to transition *i+1*, in status `to_value`.
  - The first transition's `from_value` covers the time from the issue's `created` event to that first transition.
  - The last stint of an open issue runs to `now`. For a Done issue, the last stint is the Done status, which has no phase, so nothing runs on.
- **Alternative considered:** reading only `started_on` / `resolved_on`. Rejected: it cannot separate review from QA. Under Non-Goals, issues with no history get no phase times.

### 2. Phase of a status name: from the data, not a fixed list

Rules are applied in this order, ignoring case:

1. The name contains "review" → **Review**. This is the same rule as `JiraMapper.status`.
2. The name is in `PhaseDwell.QA_STATUSES` → **QA**.
   - This becomes the single list.
   - `WorkloadFormulas.QA_STATUSES` will point to it, so On-time delivery and phases cannot drift apart.
3. The name is a Waiting status → **Blocked**. A Waiting status here is either:
   - `waiting = true` on any issue that holds that `status_name` now, or
   - one of the connector defaults (Waiting, Blocked).
4. The name maps to Pulse status In Progress on any issue that holds it now → **Dev**.
5. Anything else → no phase. This covers To Do and Done names, and names no issue holds today.

The name map comes from one query: `SELECT DISTINCT lower(status_name), status, waiting FROM issues_with_assignee WHERE status_name IS NOT NULL`. It is loaded once per formula call.

- **Why:** transitions carry names only, with no Jira category. The `issues` table already records how the connector categorised each name it has seen.
- **Alternatives rejected:**
  - Storing the Jira category on each event needs a migration and a full re-sync.
  - A hard-coded list of Dev names breaks on the first renamed workflow.
- **Limit:** a status nobody holds today has no phase. See Risks.

### 3. Working hours on the company calendar

- **How it is counted.**
  - Each stint of a phase goes through `WorkIntervals.hours(stints, from, to, days.company(), rules, today, now)`.
  - The result is summed per phase.
  - Days = hours ÷ (`workday.end` − `workday.start`), rounded to one decimal for display only.
- **Why the company calendar and not the assignee's.** A reviewer or QA wait does not stop when the assignee is on leave, and the point of the feature is not to blame the assignee.
- **Why `WorkIntervals`.** It already handles the window, the zone (Asia/Kolkata) and holidays. It also caps each day at `dayHours`; that cap never triggers here, because a single stint covers at most the window.

### 4. QA queue / active split

- **When the split applies.** The issue has a `kind = 'qa'` interval with a non-null `starts_at` (Start Time (QA)).
- **How it splits.** Each QA stint is cut at that instant: the part before is Queue, the part from it on is Active QA.
- **Edge cases.**
  - If Start Time (QA) is before the stint, the whole stint is Active QA.
  - Without it, the stint stays plain QA.
- The bottleneck flag uses the whole current QA stint, as the request asked (`qaWaitAlertDays` counts days in In QA).

### 5. Calc shape and descriptors

**`calc/work/PhaseDwell.java` (pure)**

- `classify(name, nameMap)`
- `stints(events)`
- `dwell(stints, qaStart, calendar, rules, today, now)`
- `bottleneck(dwell, status, dormant, rules)`

The result is plain JSON:

```json
{"hasHistory": true,
 "phases": {"dev": {"hours": 16.0, "days": 2.0}, "review": {...}, "qa": {...},
            "qaQueue": {...}, "qaActive": {...}, "blocked": {...}},
 "current": {"phase": "review", "since": "2026-11-24T15:10:00+05:30", "hours": 20.0, "days": 2.5},
 "bottleneck": {"flag": "Review wait", "days": 2.5, "threshold": 2, "severity": "Medium"}}
```

`qaQueue` and `qaActive` are present only with a split. `bottleneck` is null when no flag applies.

**`PhaseDwell.load(ctx, issueIds)`**

- One loader that batches three queries for many issues: transitions, the name map, and QA starts.
- It returns `{issueId: dwell}`.
- `work.liveSprint`, `work.openIssues` and `work.issue` call it before `Workload.flags` and put the result on each issue as `phase`.

**Descriptors (new `PhaseFormulas`, `FormulaModule` "work")**

- `work.phaseDwell {issue}`: one issue's dwell, for tests and the drawer.
- `work.phaseBottlenecks {people, period}`: the Team card (decision 8).

Both use the same topics as `work.issue` (ISSUES, WORKLOGS and the calendar). A sync or a rule save therefore refreshes them, as it does the other flags.

**Rules**

- `reviewWaitAlertDays` and `qaWaitAlertDays` go in `RuleCatalogue` defaults and the Staleness & capacity group: integer, 1–10, step 1, unit " d".
- `withDefaults` fills them in for older rule versions.
- `WorkThresholds.json` exposes the High multiplier (`PHASE_WAIT_HIGH = 2`) so screens do not hard-code it.

### 6. Flags and Stale (review point)

`Workload.flags` adds `["warn", "Review wait"]` or `["warn", "QA wait"]` after Stale, from `issue.phase.bottleneck`.

`Workload.stalable` returns false for an In Review issue whose `phase.current.phase == "review"`. That means its entry into review is recorded.

- **Effect.** A live In Review issue is never Stale. It is judged by Review wait.
- **Seed.** Seed In Review issues have no review transition, so they stay stalable. The oracle and demo do not change.
- **Why not keep both flags.** With both thresholds at 2 days, Stale would fire on the same day and blame the developer. The request was the opposite.
- **Alternative considered:** drop Stale only once Review wait fires. Rejected: the issue would be Stale for the whole wait before it turned into a bottleneck.

### 7. Work items, Overview and drawer (Track 2 screens, `3-design-system` tokens)

**Filters**

- `WorkService.LIVE_FILTERS` and `OPEN_FILTERS` gain `bottlenecked`.
- It matches the Review wait or QA wait flag, and the chips carry its count.
- Badges come from the existing flag rendering (`presentation.js`), so Overview and Work items show them with no new component.

**Drawer**

- The `work.issue` result gains `phases`.
- `IssueDrawer.vue` gets a `<section aria-labelledby="phases-title">` titled **Phase breakdown**, just above **Date & time verification**.
- **The bar.** One horizontal bar made of flex segments, each sized in proportion to its hours. The colours come from the design-system tone tokens in `tokens.css`, with no new colours:

  | Segment | Token |
  |---|---|
  | Dev | `--brand` |
  | Review | `--info` |
  | QA queue | `--warn-soft` with a `--warn` border |
  | QA active | `--warn` |
  | Blocked | `--border-strong` |

- **Legend.** A legend row below the bar reads "Dev 16 h · 2.0 d".
- **Current stint.** The current phase gets a "now" marker.
- **Accessibility.** The bar has `role="img"` and an `aria-label` that spells out every value.
- Without history, the section reads "No status history".

### 8. Team card

`work.phaseBottlenecks {people, period}` returns three things.

**Averages**

- The issues of `people` resolved inside the period, with history, are averaged per phase in working days.
- It also returns `n`, the number of issues averaged.
- For the live sprint, the period is the active sprint, and the averages count issues done so far.

**Stalled**

- It runs `work.openIssues` for each person.
- It keeps the issues with a bottleneck, sorts them by `current.days` descending and keeps 5.
- It also returns `total`.

**Screen.** `TeamUtilizationView.vue` adds a `PlCard` titled "Phase bottlenecks · {period.short}" in both the live and the period layout. The averages use the drawer's bar, one row per phase. Stalled rows open the Issue drawer.

### 9. Action Center and Nudge (review point)

**Action items**

- A new `PhaseBottleneckActionProvider`, registered in `WorkModule.actionProviders()`, reads `work.openIssues` for each report (`Reports.of`).
- It raises one item per issue with a bottleneck. Its key is `work.phase-wait:<issue key>`. Its severity comes from `bottleneck.severity`: High past 2× the threshold, else Medium.
- **Main action.** Open opens the Issue drawer, as the hygiene push items already do.
- **Second action.** Nudge, only when rule `nudge` is on.
- **Dormant issues** are already left out by `work.openIssues`.
- **No double counting.** These issues are not Stale, so they never also feed the "2 or more stale issues" item.

**Nudge**

- `NudgeService.NUDGEABLE` adds Review wait and QA wait. The refusal text becomes "Only stale, not-started or bottlenecked issues can be nudged". The error code stays `not_stale` for API compatibility.
- The message template depends on the flag: "PROJ-12 has waited in review for 3.0 working days — can you chase the reviewer?"
- The recipient is the **assignee**, because Pulse has no reviewer or QA owner.
- **Alternative considered:** nudge the last actor who moved the issue into review or QA. Rejected: that person is usually the developer themselves.

### 10. Tests and fixtures (privacy)

- **Calc tests** use anonymised people (Person A–D) and keys `PROJ-1…`, built in code.
- **Jira fixtures** in `backend/src/test/resources/live-fixtures/jira/` gain one issue with a Code Review → In QA → Done history and a Start Time (QA). It uses `PROJ-*` keys and no real name, email or host.
- **pulse_live results** go into the task status as counts only, following the live-data-stays-local rule.

## Risks / Trade-offs

- **[A status name no issue currently holds]** → It is classified as no phase, so its time is under-counted. Review and QA names are matched by name rule and list, so this only affects Dev-like names. Task 1.1 lists the distinct transition names on `pulse_live` that resolve to no phase. The result is counts only; extend `QA_STATUSES` or the defaults if needed.
- **[QA split only without Jira time tracking]** → V295 writes the QA interval only for issues without time tracking. Others show undivided QA. This is documented in `docs/live-connectors.md`.
- **[Freshness]** → Flags are as fresh as the work cache: every sync, plus the daily stale refresh (`WorkModule`). A wait can cross its threshold between refreshes and show up to one sync late. This is acceptable for day-scale thresholds.
- **[Many Action Center items]** → One item per issue could flood a manager with many reports. Mitigation: the threshold is configurable, and these items sort below High. If live counts are high, a follow-up can group them per person, like the hygiene Low item.
- **[In Review leaves Stale totals (behaviour change)]** → Stale counts on live data drop by the number of In Review issues with history. Discipline reads stale facts from the active sprint only, and the live team rarely has one, so the index effect is small. Task 5.2 records the before/after counts.
- **[Transition volume]** → The batched transition query covers only the issues already loaded (one person's open issues, or one drawer issue), through `issue_events_issue_idx`. The Team card reads issues resolved in one period.

## Migration Plan

- **No schema change.** Rules gain two keys filled from defaults, so no rule version is written on deploy.
- **Deploy.** Deploy as usual. The next request computes phases from the existing `issue_events`.
- **Rollback.** Revert the code. No data was written, and a later rule save has only added two unused keys.
