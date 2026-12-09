# Design

## Context

- **Flags today.**
  - `Workload.flags` sets Overdue (`dueOn` before today, not Done), Stale (In Progress / In Review idle by the assignee over `staleDays` working days) and Not started (To Do after `notStartedPct` of the sprint).
  - It runs only for the active sprint's issues (`work.liveSprint`), which feed Overview, Work items, Team utilization, Progress, the Action Center, culture facts and Discipline.
- **Due date.**
  - `issues.due_on` is mapped from Jira `duedate` only.
  - It is read only by the Overdue flag, the "due" sort and display, so changing its source has no other effect.
- **Measured on the live database (26 Nov 2026):**
  - Due date is set on 15 issues.
  - On the last edit of each issue's End field, the value was later than the edit itself:
    - End Time (Dev): 4,244 of 5,032 last edits (84%)
    - End Time (QA): 3,079 of 3,494 (88%)
    - about two thirds of all these by more than a day
  - The last dated sprint ended on 4 Oct.
  - Open issues by last activity of anyone:
    - < 14 d: 221
    - 14–30 d: 62
    - 30–90 d: 85
    - 90 d – 1 y: 360
- **Demo seed.** 36 issues are In Progress in old sprints (S31–S42), outside the active S43.
- **Owners.** Interval ends (`jira-derived-hours`) are set in the connector: End field, else resolution, else open.

## Goals / Non-Goals

**Goals:**
- Overdue means "past the planned end of the phase the issue is in", for a team that plans in End Time fields.
- Stale and Overdue are visible for open work outside a started sprint, without alerting on long-abandoned issues.
- Hours stop when the issue was resolved, not at a later planned End.

**Non-Goals:**
- "Not started" outside a sprint. It needs sprint progress.
- Changing Discipline or the performance index. They keep the active sprint only, so index history stays comparable.
  *Revised 2026-12-09:* Discipline rule b now counts the stale open issues (`work.openIssues`), in any sprint or none. With no active sprint on live it counted 0 for everyone while Open issues showed Stale tickets; the user chose consistency over comparable index history.
- The other End-like fields seen in the changelog (`End Date (QA)`, `End-Date-QA`, `End DateTime`, `QAEndDate`). They can be added as further Target end candidates later.
- Reading deadlines from fix versions or releases.

## Decisions

### 1. The connector computes the due date (Track 3)

- **Order:**
  1. Jira `duedate`
  2. the `targetEndField` (new optional config field, `customfield_[0-9]+`; Test connection proposes a date or datetime field named "Target end", ignoring case)
  3. the **phase End**: End Time (QA) when Start Time (QA) is set, else End Time (Dev)
- **Format.** Stored as the date in Asia/Kolkata.
- **When it is skipped.** It applies only when the field ids are configured; with none configured, `due_on` stays `duedate` as today.
- **Why the phase End and not the latest End.** QA End is often typed ahead while the issue is still in Dev. The latest End would judge a Dev-phase issue by the QA date and hide a late Dev phase.
- **Why in the connector.** It has the raw datetimes and the field ids, while the calc layer sees only `due_on`. Done issues get a due date too; flags ignore Done.

### 2. Interval end = the earlier of End and resolution (Track 3)

- `ends_at = min(End field, resolutiondate)` when both exist. `end_source` is `field` or `resolution`, whichever won.
- An open interval with no End keeps today's rule: resolution, else open.
- **Rationale.** End is usually planned (84–88% typed ahead). Resolution is the real finish when it comes first.
- **Effect.** Hours of issues resolved early drop. The `jira-derived-hours` 6.1 numbers are re-checked on `pulse_live` (task 5.2).

### 3. Open issues as their own formula (Track 2)

- **The formula.** `work.openIssues {person}` returns the person's issues that are not Done, through `issues_with_assignee`, in any sprint or none. For each issue:
  - `lastActivity`: the assignee's, as today
  - `lastAnyActivity`: the latest event by anyone
  - flags from `Workload.flags` with sprint progress 0, so Not started never fires
  - `dormant`: no activity by anyone for more than `activityDays`
- **Dormant issues.**
  - They drop Stale but keep Overdue: a forgotten issue past its date is still late.
  - They raise no Action Center trigger.
- **Rule.** `activityDays` sits in Staleness & capacity: integer, 7–365, default 30.
- **Why a window.** About 445 open issues have had no activity for over 30 days. Flagging them all as Stale would bury the 283 active ones.

### 4. Where open issues show (Track 2)

- **Work items.** An **Open issues** view next to the period views (`GET /work/people/:id/work-items?view=open`). It doesn't depend on the period picker. Filters: All, Overdue, Stale, Dormant, with counts. The live sprint and history views stay as they are.
- **Action Center.** The "2 or more stale issues" trigger and the stale and overdue per-person signals count `work.openIssues` inside the window, with or without an active sprint. The active sprint's issues are open issues too, so nothing is counted twice.
- **Not changed.** Discipline, the index, Team utilization and Progress keep `work.liveSprint` (except Discipline rule b since 2026-12-09, which reads `work.openIssues`).

### 5. The seed stays as it is

- **The risk.** The seed has 36 In Progress issues in S31–S42. With `PULSE_TODAY = 2026-09-28` and a 30-day window, most should be Dormant. Any inside the window would add Action Center stale items to the demo.
- **Check.** Task 2.3 runs the Action Center oracle and e2e tests.
- **Fallback if they change.** Open-issue triggers count only live rows (`source <> 'seed'`), plus the active sprint's issues as today. This keeps the demo identical and is recorded in the task status.

## Risks / Trade-offs

- **[A planned End is changed late, or never set]** → Overdue follows the latest value, and an issue without one is never Overdue. The runbook says Overdue follows the phase End.
- **[Phase detection by Start Time (QA)]** → an issue that went back from QA to Dev still has a QA start, so it is judged by the QA End. Acceptable; noted in the docs.
- **[Hours drop after the interval-end fix]** → this corrects an overstatement. Closed periods on `pulse_live` are re-frozen, as in 6.1.
- **[Full read needed]** → due dates and interval ends change on rows already stored. Saving the new Target end field (or any config change) clears the cursor (6.2). Otherwise the cursor is cleared once, as in `jira-sprint-names` 4.2.
- **[Open issues formula cost]** → about 700 issues per team, one query per person with the existing activity join. It is cached and invalidated like `work.liveSprint`.
