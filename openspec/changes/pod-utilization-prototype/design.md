# Design

## Context

See proposal.md (Why) for the motivation. This section records what the current code fixes in place.

**Principle: one employee, one workload forecast, many views.** POD intelligence extends Team utilization. It is not a parallel utilization system.

- **The first prototype is implemented** (tasks groups 1–8). It holds the People / PODs switch in `TeamUtilizationView.vue`, the pure modules `pods/podMock.js`, `podMetrics.js` and `podStore.js`, the PODs views, `unit/` and `e2e/pods.spec.js`. Percentage allocation runs through its seed, its effort generator, every capacity, FTE and utilization metric, the heatmap cell, Shared resources and the 100% guard. This revision removes all of that and keeps the rest.
- **The existing employee forecast.** `GET /utilization/team?period=<active sprint>`, built by `TeamFormulas` and `WorkViewFormulas.heatmapRow`, returns one row per person:
  - `people[]`: `{id, name, title, level, open, stale, overdue, work (d), capacity (d), utilization, band, onboarding, forecast}`
  - `heatmap`: `{days, today, rows[{id, name, cells, now, onboarding, forecast}]}`
  - a cell: `{date, today, kind: logged|planned|leave|visit|training|prejoin, value?, band?, label?, breakdown?}`
  - `forecast` (`TeamViews.forecast`): `{remainingHours, capacityDays, focus, capacityHoursLeft, util, issues[{key, summary, status, statusName, remainingHours, dueDate}], excluded[{date, reason: leave|visit|holiday}]}`
  - `unassigned` (`TeamViews.unassigned`): `{open, storyPoints, remainingHours, items[{key, summary, status, statusName, waiting, storyPoints, remainingHours}]}`
  - `kpis` (`TeamViews.liveKpis`): `overloaded` is utilization > 100; `underUtilized` is utilization < `under`
- **How the forecast is calculated today:**
  - `Workload.live`: `cap` = the person's working days from today to the sprint's last working day (leave, visits and holidays left out); `work` = remaining hours ÷ `focus`; `util` = round(`work` ÷ `cap` × 100), or `NO_CAPACITY` (999) when `cap` is 0
  - remaining hours per issue come from `Workload.remainingHours`, which tries Jira remaining → estimate − spent → story points × hours per point → Dev-window planned-left → 0. An issue waiting on others counts 0.
  - `TeamViews.heatmapRow`: a past cell's value is `dayUtilization(day)` = round(((hours − interval hours) ÷ `focus` + interval load ÷ `dayHours`) × 100), capped at 200 (`MAX_DAY_LOAD_PCT`). **Every cell from today on is `planned` with the same value, the person's live `util`.** A future leave or visit day carries a label instead.
  - Closed periods (`TeamViews.periodHeatmapRow`) show logged cells only. Period utilization is hours logged ÷ (working days × `dayHours`).
  - Bands: `Workload.band`: Under < 60 ≤ Healthy < 85 ≤ At capacity ≤ 100 < Over ≤ 120 < Critical (rules `under`, `healthy`, `over`). Rules `focus` 6 and `dayHours` 8.
- **People presentation:** `TeamUtilizationView.vue` holds `forecastTip`, `dayTip`, `excludedNote`, the breakdown lines ("Capacity left: N working days × 6 h focus = X h"; "Forecast: R h remaining ÷ X h capacity left = U%"), `FORECAST_ISSUE_COLUMNS`, and the breakdown drawer. `TeamHeatmap` renders the rows.
- **The existing rebalance** (`TeamViews.rebalance`):
  - source: the most loaded person above 100% who has To Do issues; it takes their largest To Do issue
  - target: someone with `util` < `under`, not onboarding, `cap` > 0 and `overdue` = 0
  - projection: `toAfter` = round((`work` + hours ÷ `focus`) ÷ `cap` × 100)
  - it also uses `skillsMatch`, which this prototype deliberately does not use (decision 7)
- **Other existing calculations the plan reuses:**
  - Closed and period people rows: `logged`, `capacity`, `utilization`, `issues` / `issuesDone`, `storyPointsDone`, `committed`, `commitment`, `carriedOver`, `onTime`, and `breakdown` (`TeamViews.periodBreakdown`): `{loggedHours, workDays, dayHours, capacityHours, utilization, issues[{key, hours, inProgressHours, worklogHours, days}], cappedHours, otherHours}`
  - `TeamViews.closedKpis`: team utilization = Σ logged ÷ Σ (working days × `dayHours`); `commitment` = done ÷ committed, in story points or issues (`unit`); `carriedOver`
  - `TeamViews.liveKpis`: team utilization = Σ `work` ÷ Σ `cap`; `overloaded` (> 100); `underUtilized` (< `under`, never onboarding); `staleAlert` (stale share > `STALE_SHARE_ALERT` 0.3)
  - `Workload.planned` and `TeamViews.plannedKpis`: the load of a sprint that has not started (open work ÷ capacity in its window, 10 days by default)
  - `ActionCenter.forecast`: sprint fit; open issues fill the focus hours left in due-date order, giving `{remaining, capacity, fits, pct, tone, carry[]}`, with `FORECAST_FIT_TONES`
  - stale: `Workload` with rule `staleDays` 2 (idle > 2 days); the response's `people[].stale` and `staleIssues`
  - phase bottlenecks: `PhaseDwell.stalled` and `averages`, with rules `reviewWaitAlertDays` 2 and `qaWaitAlertDays` 2, severity High above `PHASE_WAIT_HIGH` (2) × the limit, at most `STALLED_LIMIT` (5) listed
  - remaining hours per point: `work.hoursPerPoint` = spent ÷ points over the done issues of the last 3 closed sprints
  - production bugs: `BugStats.isProduction` (environment = "Production")
  - Action Center workload triggers (`WorkloadActionProvider`): High for a person in the Critical band (> `over`); Medium for `staleItems` (2) or more stale issues
  - a release in People shows team utilization by sprint (`WorkViews`), not a daily heatmap
- **UI available:** `PlTable`, `PlDrawer`, `PlModal`, `PlConfirm`, `PlTabs`, `PlField`, `PlAlert`, `showToast`, `StatTile`, `UtilizationMeter`, `TeamHeatmap`, `Badge`, `BuildPie` (with the `shares` legend from task 8.3). There is no popover; tooltips are native `title`.

## Goals / Non-Goals

**Goals:**
- **One forecast per person.** Every PODs view reads the same row of a Team-utilization-shaped response. A Shared person shows the identical forecast in every POD.
- **No new calculation math.** The prototype has no backend, so a mock adapter produces the existing response contract. Its few formulas are line-for-line mirrors of the named Pulse functions, with parity tests. POD views filter and join; they never calculate workload.
- **Removable.** When production integration happens, the adapter is replaced by `GET /utilization/team` with no change to the POD views.
- **The full demo flow works end to end:** POD overview → a member's daily utilization and forecast → an unassigned ticket → Best capacity fit → simulated assignment → the person's forecast updated everywhere.

**Non-Goals:**
- No new workload engine, capacity convention or forecast horizon. The only horizon is the remaining live sprint, as in Pulse.
- No per-day forecast distribution: Pulse shows one forecast value on every future day, and so does the prototype.
- No skills, proficiency, required skills, module familiarity or designation in recommendations.
- No server storage, Jira data or writes, or Action Center feed.
- No membership history: current memberships classify every period.

## Decisions

### 1. The switch and People isolation stay

The switch, the async `PodsView`, the title and caption branch, and the `?view`, `?pod` and `?tab` query state are kept, with `?tab` gaining `capacity`. No `?horizon`.

**One People-side change: a pure move.** `forecastTip`, `dayTip`, `excludedNote`, `more`, the breakdown line builders and the forecast issue columns move from `TeamUtilizationView.vue` into `utilization/heatmapPresentation.js`. Both People and PODs import them, so tooltips and breakdowns read identically. The People template does not change, and `utilization.spec.js` must pass unchanged.

- **Alternative considered:** copying the helpers into `pods/`. That would create two presentations of one forecast, which is what the principle forbids. Rejected.

### 2. The mock adapter produces the existing contract

A new `pods/podTeamAdapter.js` (pure, no Vue) returns, for any period key, the object `GET /utilization/team` returns for it, covering the **whole mock roster**:

- **The active sprint** (the key `/periods` marks `active`) uses the live layout:
  - `people[]`, `heatmap` and `unassigned`
  - a fixed **demo date** (the 6th working day of the sprint) stands in for `today`, so figures are deterministic. The caption says "Demo date".
- **A planned sprint** (not started) uses People's planned layout: planned load per person, with no logged cells.
- **Any other period** uses the closed layout: logged cells (a release shows utilization by sprint instead), period rows with their breakdown, and no forecast.

Inputs come from `podMock.js`:
- per-person day facts `{date, hours, intervalHours, intervalLoad, note}` derived from the mock effort
- leave, visits and holidays
- the live issues with their resolved `remainingHours` and `dueDate`
- the unassigned issues

**The mirrors.** Each is a named function with a comment pointing to its Java source:

| Mirror | Source | Feeds |
| --- | --- | --- |
| `remainingHours`, `hoursPerPoint` | `Workload.remainingHours`, `work.hoursPerPoint` | every open issue's remaining hours (waiting issues 0) |
| `dayUtilization` | `TeamViews.dayUtilization` (cap 200) | past cells |
| `liveMetrics` | `Workload.live`: `cap`, `work`, `util`, `NO_CAPACITY` | live rows |
| `forecastOf` | `TeamViews.forecast` | `forecast` |
| `heatmapRow`, `periodHeatmapRow` | `TeamViews` | cells |
| `periodRow` | the closed people row and `TeamViews.periodBreakdown`, including per-issue hours | period rows and POD effort |
| `plannedMetrics` | `Workload.planned` | a sprint that has not started |
| `band` | `Workload.band` | every band |
| `liveKpis`, `closedKpis`, `plannedKpis` | `TeamViews` | KPIs for any set of rows |
| `staleOf` | `Workload` stale rule (`staleDays`) | `stale`, `staleIssues` |
| `stalled`, `phaseAverages` | `PhaseDwell` | the `PhaseBottlenecksCard` payload |
| `sprintFit` | `ActionCenter.forecast` | fit and carry-over for capacity fit |
| `rebalance` (without `skillsMatch`) | `TeamViews.rebalance` | the per-POD suggestion |
| `utilizationBySprint` | `WorkViews` utilization by sprint | the release layout |

The constants are the defaults from `RuleCatalogue` and `WorkThresholds`: `focus` 6, `dayHours` 8, `under` 60, `healthy` 85, `over` 120, `staleDays` 2, `reviewWaitAlertDays` and `qaWaitAlertDays` 2, `PHASE_WAIT_HIGH` 2, `STALLED_LIMIT` 5, `STALE_SHARE_ALERT` 0.3, `staleItems` 2, and `FORECAST_FIT_TONES`. The prototype's own `STALE_DAYS` 3, `WAIT_DAYS` 2 and `DEMO_BANDS` are removed.

**Parity tests.** `unit/podTeamAdapter.test.js` asserts hand-computed figures for the same inputs as the Java code paths:
- a 5-day remainder with 36 h remaining → `capacityHoursLeft` 30, `util` 120
- `cap` 0 → 999
- a past day of 3 h interval hours and 3 h worklogs → round((3 ÷ 6 + 3 ÷ 8) × 100) = 88
- a future leave day → label `Leave`

**Alternative considered:** reading the real `/utilization/team` for the active sprint and mapping real people to mock PODs. That needs real POD memberships, which do not exist, mixes real people with mock ownership, and makes the demo depend on the live database. Rejected for the prototype. It is the production path.

### 3. One row, many views

- The PODs view builds the adapter response once per period: `teamFor(periodKey, assignments)`.
- Every view looks people up by id in that one response:
  - a POD's member table and heatmap are the response's rows filtered to the POD's members
  - Shared resources is the rows of Shared people
  - the overview's people lists come from the same rows
- No view recomputes `util`, `capacityHoursLeft` or a cell value, so a Shared person's forecast is identical everywhere by construction.
- A unit test checks that the same person's `forecast` object is deep-equal in every POD's filtered rows and in the full response.

### 4. Data model without allocation

- **`employees`:** `{id, name, role: PMG|Backend|Frontend|QA, title, level, joinedOn}`. The role is context only, and names are clearly fictional. There are no skills.
- **`pods`:** `{id, code, name, leadId, active, owningPodValue}`.
- **`memberships`:** `{podId, employeeId}`.
- **Classification is derived** over active PODs: one membership is Dedicated, two or more Shared, none Unassigned.
- **Items:**
  - keys are `MOTADATA-####`
  - `owningPod` is the mock value of the proposed field (a POD value, `null`, or unclaimed)
  - `assigneeId`, `status`, `statusName`, `storyPoints`, `estimateHours` (nullable), `spentHours`, `remainingHours` (resolved in the Pulse order, so an item with nothing known resolves to 0 and carries `estimated: false`), `dueDate`, `priority`
  - plus the existing phase, blocked and quality fields
- **Effort:** `{itemKey, employeeId, date, hours, activity}`. The adapter's day facts are derived from it.
- **The generator's internal weights.** Per-person weights decide where mock history falls. They live only inside the generator, are never exported or read by a metric, and a comment says they are not allocation.

### 5. Ownership through the "Owning POD" field

Unchanged from the approved revision:
- the single project `MOTADATA`
- a POD owns items whose `owningPod` equals its `owningPodValue`, ignoring case
- items no active POD claims are **Unmapped work**
- editing a mapping never changes an item, and a value that matches nothing shows 0 with a warning
- values are unique across PODs, ignoring case
- a read-only JQL preview (`project = MOTADATA AND "Owning POD" = "<value>"`) with the note *Proposed Jira field — not verified to exist*

### 6. POD metrics are aggregations of existing rows

`podMetrics.js` calculates no capacity, utilization, stale or bottleneck figure of its own. It selects rows from the adapter response and passes them to the existing aggregations, or groups their per-issue hours by owning POD.

| Metric | Derived from |
| --- | --- |
| Organization capacity | Σ `breakdown.capacityHours` of the period rows of everyone on the roster (each row once), so Unassigned people and their Unmapped work sit inside the organization totals |
| Dedicated capacity and utilization (POD) | `closedKpis(rows of its Dedicated members)`, which gives Σ capacity hours and team utilization, exactly as People's team figure is calculated |
| Shared pool capacity and utilization | `closedKpis(rows of all Shared people)` |
| Members' live load (POD) | `liveKpis(live rows of its members)`: overloaded, under-utilized, stale alert. Labelled "members' load across all work", never POD utilization |
| Attributed effort (POD) | Σ over every person's `breakdown.issues[].hours` for issues the POD owns |
| Dedicated home and elsewhere, shared, non-member effort | the same per-issue hours, split by the contributor's classification and membership |
| Delivery (POD) | Pulse's commitment definition (done ÷ committed, in points or issues by the same `unit` rule) and carried over, applied to the POD's items |
| Stale, blocked, overdue (POD) | the contract's `stale` / `staleIssues` and `overdue`, filtered to the POD's items |
| Phase bottlenecks | `stalled` and `phaseAverages` over the POD's items, as `PhaseBottlenecksCard` already expects |
| Production bugs | `BugStats.isProduction` over the POD's Bug items |
| Effort distribution, contribution matrix | new (Pulse has no activity type): the per-issue hours carry the mock `activity` |

- There is no POD utilization percentage and no FTE.
- **Reconciliation, unit-tested in every period kind:**
  - dedicated home + shared + non-member = attributed effort
  - Σ over PODs + Unmapped = Σ of all `breakdown.issues[].hours`. Logged hours differ from that sum by `cappedHours` and `otherHours`, exactly as People's breakdown explains.
  - distribution total = matrix total = attributed effort
  - Σ of dedicated capacity over PODs + pool capacity + unassigned people's capacity = organization capacity

### 7. Best capacity fit (advisory)

The existing forecast decides everything:

- **Ticket:** an unassigned item of the POD, from the adapter's `unassigned`, or an upcoming item. Shown: key, title, owning POD, priority, due date and `remainingHours`.
  - If its estimate is missing (`estimated: false`), the panel says the forecast would count it as 0 h, and RM enters the hours to try.
  - Changing the hours updates every projection.
- **Candidates:** the active members of the owning POD, whatever their role, which is shown as context only. RM can include all people for Unmapped tickets, or to look wider.
- **Free for more work: the rebalance target rule** (`TeamViews.rebalance`, without `skillsMatch`): `util` < `under` (60), not onboarding, `cap` > 0, and `overdue` = 0. This is also the rule behind People's Under-utilized KPI.
  - Members who fail it are listed below as "Not free for more work", with the existing reason (≥ 60%, overdue work, onboarding, or no capacity left) and their figures.
  - RM may still simulate any listed member, because RM decides.
- **Projection, using rebalance's own formula:**
  - after = `toAfter` = round((`work` + ticket hours ÷ `focus`) ÷ `cap` × 100)
  - free capacity now = `capacityHoursLeft` − `remainingHours`; after = now − ticket hours
- **Sprint fit,** using the `ActionCenter.forecast` mirror over the member's open issues plus the ticket, in due-date order: the percentage that fits and the issues that would carry over, with `FORECAST_FIT_TONES`. It replaces any new deadline logic.
  - The mirror is totals-based: carry-over appears only once the remaining work exceeds the capacity left, so sprint fit drops below 100% exactly when the projected forecast goes above 100%. A due-date clash at a lower forecast is not detected, and no scenario claims it (decided 2026-12-15 during task 10.3: keep the exact mirror, add no deadline math).
- **Order among free members:** most free capacity after assignment first, then lower `util`, then name.
  - This is the one deliberate extension to rebalance, which takes the first person by `util`. Capacity weighting is what the brief asks for, and it uses only existing fields.
  - Historical utilization, role, ticket counts and experience are not used.
- **Labels:**
  - the first free member whose projected `util` is ≤ `healthy` (85) and whose sprint fit stays 100% is **Best capacity fit**
  - other free members with projected `util` ≤ 100 are **Available for assignment**
  - free members above that are **Would exceed capacity**
  - members not free carry the reason they are not free

  The panel's title is "Capacity fit — suggestions only. RM or the POD lead decides."
- **Each candidate row shows:**
  - their daily heatmap row for the sprint: logged days and the forecast days, using the shared tooltips
  - forecast `util` now → after, with the band
  - free focus hours now → after
  - their open issues (`forecast.issues`) with each owning POD
  - excluded days (leave, visit, holiday)
  - a one-line reason, for example: "30 h capacity left · 6 h remaining · +12 h → 18 h, 60% · 12 h free"
- **Missing estimates:** a candidate whose open issues include unestimated ones gets a note: "N open issues without an estimate count as 0 h — this forecast may be understated". The figures stay the existing forecast's.
- **No one at or under 100% after assignment:** an alert says no member has enough capacity left in the sprint, and suggests reprioritising existing work, splitting the ticket, moving it to a later sprint, or including other people.
- **Worked example:**
  - Employee A: logged 80, 88, 100, 102 and 90; forecast 33% (10 h remaining of 30 h), so free for more work with 20 h free.
  - Employee B: logged 12, 11, 9, 10 and 12; forecast 70% (21 h of 30 h), so not free for more work (≥ 60%).
  - A is offered and B is listed below with the reason, despite A's higher history.
- **Capacity weighting:** C at 50% of 30 h (15 h free) ranks above D at 40% of 12 h (7.2 h free).

- **Upcoming tickets** in a sprint that has not started are evaluated with that sprint's planned layout (`Workload.planned`), not the live forecast, exactly as People shows a planned sprint.
- **Per-POD rebalance suggestion:** the POD detail shows the existing rebalance suggestion over its members' rows (the mirror without `skillsMatch`), in People's "Suggestion" alert style. It is advisory and has no Jira link.

### 8. Simulated assignment mirrors the forecast

Simulation is kept because it is the existing calculation with one more open issue:
- Confirming adds `{key, summary, status: 'To Do', remainingHours: hours}` to the person's live issues. The adapter then rebuilds that person's row with the same mirrors: `forecast`, `util`, `band`, the planned cells, `work`, and `open`.
- The ticket leaves `unassigned` (`open`, `remainingHours` and `items` updated).
- `kpis` follow.
- No other math is involved.

**Rules:**
- Assignments `[{itemKey, employeeId, hours, at}]` apply in order before the response is built, so sequential assignments accumulate, and every later Best capacity fit, in any POD, sees them.
- An item is assigned at most once; re-simulating replaces the earlier entry.
- History cells, effort and period figures never change. Nothing reaches Jira.
- `PlConfirm` shows before and after (`util`, band, free hours) for the chosen person.
- Undo works per assignment, and *Reset assignments* removes all of them. Rows carry a Simulated badge.

### 9. Unassigned capacity view (replaces demand planning)

With no skills, demand is shown as unassigned work against forecast free capacity, both from the existing contract. Unassigned hours are the contract's `unassigned.remainingHours`, filtered to each POD's items. For a planned sprint, the same view uses `plannedKpis` and the planned rows.
- **Per POD:** unassigned `remainingHours` of its items (and an unestimated count), next to the Σ of positive free hours of its members.
  - Shared people appear in each of their PODs, marked "also available to ‹PODs›".
  - There, free capacity is shown as possible, not reserved.
- **Organization line:** unassigned hours of all PODs and Unmapped work, against Σ positive free hours with each person counted once. The shortfall is the positive difference.
- Overloaded people add 0.

### 10. Work type is a share of effort (kept)

The POD effort distribution donut and the cross-functional contribution matrix are unchanged. A person's activity mix appears only in their member drawer, as a description.

### 11. Views

| File | Role |
| --- | --- |
| `PodsView.vue` | shell: Demo notice, sub-tabs Overview / Shared resources / Capacity, Manage PODs, Reset; builds `teamFor()` once |
| `PodOverview.vue` | KPIs, POD comparison with Attention reasons, "Available for more work", "Unassigned work" |
| `PodDetail.vue` | KPIs; **Member utilization & forecast** (People's live table and heatmap, filtered); unassigned queue; distribution; matrix; status; items; bottlenecks; blocked and stale; quality |
| `PodMemberDrawer.vue` (new) | the People forecast breakdown (shared lines and issue columns), plus contribution by POD and activity, open issues by owning POD, and completed items |
| `PodAssignDrawer.vue` (new, wide) | ticket, hours, candidates (decision 7), simulate → confirm, assignment log with undo |
| `PodSharedResources.vue` | Shared people: actual effort per POD (period), their one forecast, open remaining hours per POD from `forecast.issues`, Overloaded |
| `PodCapacity.vue` (new) | decision 9 |
| `PodManageDialog.vue` | details, Owning POD mapping, members with classification |
| `PodItemDrawer.vue` | kept, plus the owning POD value, assignee versus contributors, and the estimate flag |

- **Member table columns:**
  - People's live columns: open, stale, overdue, work (d), capacity (d), forecast utilization meter with band
  - plus: role, Dedicated/Shared, effort here and on other PODs (period), free focus hours
  - it can be filtered by role, membership and band, and is sorted by name
- **Outside the live sprint,** forecast sections show "Forecast and capacity fit are shown for the live sprint (<label>)" with a switch button, like People.

### 12. Persistence

- Key `pulse.demo.podUtilization.v2`, holding `{version: 2, pods, memberships, assignments}`. The v1 key is deleted on load.
- Missing, corrupt or outdated data, or unknown ids, fall back to the seed (only invalid assignments are dropped).
- Reset demo data restores the seed and clears assignments.

### 13. Validation in Manage PODs

- Required: a name, a unique 2–8 letter code, a lead, a unique `owningPodValue`, and no duplicate member.
- Joining further PODs is always allowed. No percentage.

### 14. Demo labelling and fair presentation

- The Demo notice, Demo badges, and Simulated badges.
- People tables sort by name.
- No ranking by performance. Best capacity fit is about free capacity, never technical suitability.
- The POD comparison sorts by name, and its Attention column lists reasons, not a score. Each reason is an existing Pulse trigger applied to the POD's members or items:
  - a member in the Critical band (> `over`), as `WorkloadActionProvider` raises High
  - a member with `staleItems` (2) or more stale issues (Medium)
  - the members' stale share over 30% (`liveKpis.staleAlert`)
  - a High-severity stalled item (`PhaseDwell`)
  - unassigned hours above the members' free capacity (decision 9)
  - unestimated open work (flag only)

  The earlier invented thresholds (≥ 3 blocked, completion < 70%) are dropped.

### 15. Mock scenarios (one set of facts, live sprint with 5 working days left)

1. A dedicated RUM member at 20% forecast (6 h of 30 h): Best capacity fit for a 12 h RUM ticket (→ 60%, 12 h free).
2. Employee A and Employee B from decision 7: A has high history and a 33% forecast (free); B has low history and a 70% forecast (not free for more work).
3. A Shared Frontend engineer with RUM 6 h, Logs 18 h and NET 12 h remaining: 120%, Over, and "Would exceed capacity" for any RUM ticket despite only 6 h of RUM work.
4. A QA member at 25% forecast offered for an implementation ticket: the role is shown, not used.
5. An unassigned RUM ticket with three offered members.
6. A 36 h Logs ticket: even a member with nothing remaining (30 h left) would reach 120%, so no one stays at or under 100% and the alert shows.
7. Unassigned Logs and RUM hours above their members' free hours, with an organization shortfall.
8. A Logs member's effort on NET items: non-member effort.
9. An unassigned ticket with no estimate (RM enters hours), and a member with an unestimated open issue (the note).
10. A member with 2 leave days in the remaining sprint: `capacityDays` 3, 18 h, with the days listed as excluded.
11. A member onboarding (no forecast, not free) and one with an overdue issue (not free).
12. A Shared member above 100% with a To Do issue, and a free member in the same POD: the per-POD rebalance suggestion appears.

### 16. Tests

- **Unit:**
  - determinism
  - classification
  - capacity counted once
  - reconciliation
  - adapter parity (decision 2)
  - one forecast per person across PODs (decision 3)
  - the Best capacity fit order and labels, including A over B and C over D
  - exclusions
  - the projection formula
  - sequential simulations accumulating
  - simulation leaving history unchanged
  - capacity view counting each person once
  - mapping uniqueness and JQL
  - v1 removal
- **E2E:**
  - the switch, the overview, membership edits, the mapping, the member table and drawer, Shared resources, Capacity, theme and scroll
  - a **demo flow** test
- `utilization.spec.js` unchanged.

## Superseded

**From the first prototype:**

| Was | Now |
| --- | --- |
| Allocation, FTE, POD and overall utilization, the allocation guard | removed (decisions 4, 6 and 13) |
| Projects and components | Owning POD value (decision 5) |
| `RUM-`, `LOG-` and `NET-` keys | `MOTADATA-####` |
| Heatmap ÷ (8 × allocation) | the People heatmap row of the person (decisions 2 and 3) |
| Planned/actual Shared resources | actual effort plus the one forecast (decision 11) |

**From the previous revision (2026-12-15),** removed by the "one forecast" correction:

| Was | Now |
| --- | --- |
| Independent `podForecast.js` engine, Next 5 / Next 10 horizons, proportional spread, overdue handling | the existing live-sprint forecast via the adapter mirrors (decisions 2 and 3) |
| Separate "working vs focus capacity" convention | the existing `focus` / `dayHours` rules, as Pulse already uses them |
| Availability statuses Available / Moderate / Near / Overloaded / Insufficient data / Unavailable | Pulse's bands on the forecast `util`; Overloaded is > 100 as in `liveKpis` |
| Missing estimates changing status | a note only; the forecast stays Pulse's (decision 7) |
| Skills, required skills, familiarity, deadline feasibility, confidence eligibility | removed; Best capacity fit uses free capacity only (decision 7) |
| Capability demand planning with secondary-skill support | the unassigned capacity view (decision 9) |
| Own dedicated, pool and organization capacity math (working days × 8) | `closedKpis` and `breakdown.capacityHours` of existing period rows (decision 6) |
| Own effort entries summed per POD | per-issue hours of `TeamViews.periodBreakdown`, grouped by owning POD (decision 6) |
| Prototype `STALE_DAYS` 3, `WAIT_DAYS` 2, own stale and bottleneck rules, `DEMO_BANDS` | the `staleDays`, `reviewWaitAlertDays` / `qaWaitAlertDays`, `PhaseDwell` severity and `Workload.band` rules (decision 2) |
| Own projection formula and "offered" rule | rebalance's `toAfter` and target rule (decision 7) |
| Own deadline feasibility | `ActionCenter.forecast` sprint fit (decision 7) |
| Upcoming tickets judged against the live forecast | the planned-sprint layout (`Workload.planned`) |
| Release heatmap grouped by ISO week | utilization by sprint, as People shows a release |
| Attention thresholds ≥ 3 blocked, completion < 70% | existing Action Center and `liveKpis` triggers (decision 14) |

## Risks / Trade-offs

- [The mirrors drift from the Java functions] → named one-to-one with source comments, parity tests, and replaced by the endpoint in production.
- [Missing estimates understate the forecast] → this is Pulse's existing behaviour, flagged on every affected person and ticket rather than corrected with different math.
- [One flat forecast value per future day hides lumpy work] → this is how Pulse shows it today. The open issues and due dates are listed beside it.
- [Mock people differ from People's real people] → the POD views consume People's contract and presentation, so the live integration shows the same values. The Demo notice says so.
- [The People helpers move] → a pure move, with `utilization.spec.js` unchanged.
- [Recommendations are read as instructions] → advisory wording, explicit confirmation, reasons on every row.

## Migration Plan

- Frontend build only.
- The v2 store deletes the v1 key.
- Rollback: remove `pods/`, the switch block, `heatmapPresentation.js` (moving the helpers back), the pod unit tests, the npm script and the eslint glob.

## Future production integration (not part of this change)

- Replace `podTeamAdapter` with `GET /utilization/team` for the organization or for POD members, with server-side PODs and effective-dated memberships, an audit log and `pods.manage`.
- Ownership from the real "Owning POD" field, once Jira administrators create it.
- Best capacity fit as an extension of `TeamViews.rebalance` (drop or keep `skillsMatch` by decision), optionally surfaced in the Action Center. A person still assigns in Jira.
- Activity type from real signals. RBAC per POD. Appraisal excluded.
