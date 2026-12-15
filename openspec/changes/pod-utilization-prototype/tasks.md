# Tasks: POD utilization prototype

This is a frontend-only change. It adds no handler, service, repository, migration or API, so the Vert.x and Java standards do not apply.

All work goes in `frontend/`.

Mock people have fictional names. Mock keys were `RUM-*`, `LOG-*` and `NET-*` in groups 1–8; from group 9 they are `MOTADATA-*`. Nothing from `pulse_live` goes into the seed, tests, commits or the PR.

**Order:**
1. Group 1 comes first.
2. Group 2 builds on it.
3. Groups 3–6 build on 1 and 2 and can land in any order once 3.1 exists.
4. Group 7 ran last for the first prototype.
5. Group 8 (cross-functional effort model) builds on everything before it and ends with its own integration run.
6. Groups 9–14 are the **revision for the cross-functional operating model** (design.md, revised 2026-12-15 for "one employee, one workload forecast, many views"). They remove percentage allocation; add membership classification and the Owning POD mapping; reuse Team utilization's daily utilization and forecast through a contract-shaped mock adapter; and add advisory Best capacity fit with simulation.
   - Order: 9 (data and store, P0) → 10 (pure metrics, P0) → 11 (demo-flow UI, P0) → 12 (P1) → 13 (P2) → 14 (integration).
   - Each group keeps lint, build and unit tests green.

**Superseded by the revision.** These checked tasks stay as history; the revision tasks named replace them:
- 1.3: FTE, allocated capacity, POD and overall utilization, and `sharedResources` flags (replaced by 10.1)
- 2.1: the allocation guard, `allocationTotals`, the project/component `jiraMatches` (replaced by 9.2)
- 4.1: the FTE, Capacity and Utilization columns and KPIs (replaced by 11.1 and 12.3)
- 4.2: member utilization against allocation and the allocation heatmap cell (replaced by 11.3)
- 5.1: the whole allocation-based Shared resources table (replaced by 12.1)
- 6.1: allocation inputs, totals and the 110% refusal; project and component chips (replaced by 11.2)
- 7.x and 8.4: their recorded results describe the first prototype only

Kept as they are: the switch (3.1, 3.2), drill-down and drawer (4.3), effort distribution and the contribution matrix (8.1–8.3), and delivery, quality, bottleneck, blocked and stale reporting.

## 1. Mock data and metrics (pure, no Vue)

- [x] 1.1 Add `npm run test:unit` (`node --test unit/`) and an eslint block for `unit/**/*.js` with Node globals. Add no new dependency.

  Verify: `npm run test:unit` runs and reports 0 tests, and `npm run lint` passes.
- [x] 1.2 Add `src/modules/utilization/pods/podMock.js` (design decision 4). It holds:
  - the seed: about 20 fictional employees with roles PMG, Backend, Frontend and QA; the PODs RUM / APM (`RUM`), Logs (`LOGS`) and Network Monitoring (`NET`); and memberships, where the shared Frontend engineers sit in 2–3 PODs and one engineer is at 110%
  - `generatePeriod(periodKey, employees)`, with a seeded PRNG: working days by period kind, leave, items with a single `podId`, and dated effort entries that follow the behaviour profiles (overloaded Frontend, underutilized Network, blocked and stale Logs, different completion rates)

  Verify: `unit/podMock.test.js` checks that the same key gives deep-equal output and a different key gives different output. It also checks that every item has exactly one known `podId`, that every effort entry falls on a working day of the period, and that sprint, month and release keys all produce data.
- [x] 1.3 *(Superseded by 10.1.)* Add `pods/podMetrics.js` (design decisions 5 and 6), with:
  - `ratio`
  - `availableHours`
  - `podSummary`, which covers capacity, FTE, effort, utilization, non-member effort, committed and completed, completion, blocked, remaining and production bugs
  - `overview`, which covers active PODs, unique members, FTE, capacity, effort, overall utilization and completion
  - `functionBreakdown`, `memberRows`, `heatmapRows` (by day, or by week for a release), `statusDistribution`, `bottlenecks` (in the `PhaseBottlenecksCard` shape), `staleBlocked`, `quality` and `sharedResources` (with the overallocated and overloaded flags)
  - `DEMO_BANDS` and `bandOf`

  (Partly superseded by 8.2: `functionBreakdown` is removed.)

  Verify: `unit/podMetrics.test.js` covers each scenario in `specs/work/pod-utilization` with hand-made fixtures:
  - capacity from allocation (100 h, FTE 1.25)
  - overall 83% rather than 70%
  - zero capacity gives `null`
  - unique headcount 18
  - completion 15 / 20 gives 75%, and nothing committed gives `null`
  - non-member effort is counted
  - the overloaded flag at 120%
  - leave is left out of capacity
  - band edges at 100 and 100.1

## 2. Demo state store

- [x] 2.1 *(Superseded by 9.2.)* Add `pods/podStore.js` (design decisions 7 and 8): a reactive `{ pods, memberships }` loaded from `localStorage` (`pulse.demo.podUtilization.v1`), falling back to the seed when the key is missing, the JSON is invalid, the version is different, or an employee is unknown. It also holds:
  - `savePod(pod, members)`, with validation: name, unique code, lead, allocations from 1 to 100, and no member of the edited POD above 100% in total. It returns the errors, or saves and persists.
  - `allocationTotals(draft)`
  - `jiraMatches(mapping, items)`, which counts matches and never changes `podId`
  - `resetDemo()`

  Keep the validation and the totals as pure exported helpers.

  Verify: `unit/podStore.test.js`, with `localStorage` stubbed, checks:
  - save and reload round-trip
  - a corrupt value falls back to the seed
  - the 60% + 50% save is refused, naming the person at 110%
  - an edit to a POD the 110% engineer is not in is allowed
  - a duplicate code is refused
  - a mapping claimed by another POD is refused
  - reset restores the seed

## 3. View switch on Team utilization

- [x] 3.1 In `TeamUtilizationView.vue`, add the `PlTabs` People / PODs switch to the header actions (design decisions 1 and 2):
  - read and write `?view=pods` and `viewState` key `utilization.view`
  - wrap the existing body in `v-if="view === 'people'"` without editing it
  - in PODs, show the title `PODs · <period label>` and the eyebrow `Manager view · Demo data`, and hide Set active sprint
  - load `pods/PodsView.vue` with `defineAsyncComponent`

  Verify:
  - `git diff` shows no change inside the People template and script, other than the wrapper and the title and caption branch
  - the existing `e2e/utilization.spec.js` passes unchanged
- [x] 3.2 Add `pods/PodsView.vue`. It holds:
  - the Demo data `PlAlert`
  - the sub-tabs Overview and Shared resources (`?tab=shared`)
  - the `?pod=<id>` detail switch, where an unknown id falls back to the overview
  - Manage PODs and Reset demo data, the latter behind `PlConfirm`
  - the computed `generatePeriod` result for the shared period key

  Verify: `e2e/pods.spec.js` "switch":
  - PODs shows the notice and the overview
  - a reload stays on PODs
  - browser Back from a detail returns to the overview
  - People still shows its own KPIs and table after switching back

## 4. POD overview and detail

- [x] 4.1 *(Superseded by 11.1 and 12.3.)* Add `pods/PodOverview.vue`. It holds:
  - a `PlKpiRow` of 7 `StatTile`s (two rows: 4 and 3)
  - a sortable `PlTable` with the columns from the spec, a `UtilizationMeter` cell, an `Inactive` badge, a default sort by name, and row click to the detail
  - a Demo badge on every card

  Verify: `e2e/pods.spec.js` "overview":
  - three PODs are listed with the spec's headers
  - the Utilization header sorts
  - the KPI values equal the figures computed for the same period in a unit fixture
  - clicking Network Monitoring opens its detail
- [x] 4.2 *(Partly superseded by 11.3: member utilization and the heatmap cell.)* Add `pods/PodDetail.vue`. It holds:
  - a Back to PODs control
  - summary KPIs
  - a function breakdown card with meters (superseded by 8.3: replaced by POD effort distribution, and no per-role utilization remains)
  - a members table (default sort by name, with the load-not-performance subtitle)
  - a `TeamHeatmap` of the members, with `DEMO_BANDS` tones and Leave cells
  - the status distribution
  - a work items table with status, type and assignee `PlField` selects and a Clear control
  - `PhaseBottlenecksCard` fed by `bottlenecks()`
  - blocked and stale cards, a quality card and a shared members card

  Verify: `e2e/pods.spec.js` "detail":
  - the PMG, Backend, Frontend and QA rows show
  - the Blocked filter lists only blocked items, and Clear restores them all
  - a Leave cell exists in a seeded sprint
- [x] 4.3 Add `pods/PodItemDrawer.vue` (`PlDrawer`), opened from the work item, blocked, stale and bottleneck rows. It shows status, assignee, effort by contributor, phase days and the blocked reason. It has no link out to Jira.

  Verify: in `e2e/pods.spec.js`, a click on a stalled bottleneck row opens the drawer with that key.

## 5. Shared resources

- [x] 5.1 *(Superseded by 12.1.)* Add `pods/PodSharedResources.vue`, a `PlTable` sorted by name. Each row shows:
  - employee and role
  - for each POD: planned %, allocated hours, actual hours and variance
  - total planned %, overall utilization with a meter, and the Overallocated and Overloaded badges

  Verify: `e2e/pods.spec.js` "shared":
  - every Frontend engineer is listed with two or more PODs
  - the seeded engineer at 110% carries Overallocated
  - at least one Frontend engineer carries Overloaded

## 6. POD management dialog

- [x] 6.1 *(Superseded by 11.2.)* Add `pods/PodManageDialog.vue` (`PlModal`). It holds:
  - a POD picker with New POD
  - name, code, lead (roster select) and an active toggle
  - Jira project and component chips, with the matching mock item count
  - a members list with an allocation input and Remove, an Add member select, and a running total per person across PODs (danger above 100%)
  - Save, which calls `savePod` and shows the errors via `PlFormError`; on success it closes and shows a `showToast`
  - Cancel

  Verify: `e2e/pods.spec.js` "manage":
  - raising a Logs allocation and saving changes Logs' capacity on the overview at once
  - the 60% + 50% edit is refused, naming the person and 110%, and the figures do not change
  - a new POD with no members shows a capacity of 0 h and a utilization of "—"
  - a reload keeps the new POD
  - Reset demo data restores exactly three PODs

## 7. Integration checks

- [x] 7.1 Run `npm run lint`, `npm run build`, `npm run test:unit` and `npm run test:e2e -- utilization.spec.js pods.spec.js`, and record the results here.

  Verify: all pass with 0 lint warnings. `git status` shows no change under `backend/`, `openspec/specs/` or the Jira or connector code.

  Results (2026-12-14):
  - `npm run lint`: passes, 0 warnings
  - `npm run build`: passes; `PodsView` is its own async chunk (about 57 kB, 18 kB gzip)
  - `npm run test:unit`: 35 tests, 35 pass
  - `utilization.spec.js` + `pods.spec.js`: 19 passed (`utilization.spec.js` unchanged)
  - `git status`: nothing under `openspec/specs/` or the Jira or connector code. `backend/` shows the separate shared CalcCache work that was already in the working tree; this change touches no backend file.
  - Outside `pods/`, the only edits are the switch in `TeamUtilizationView.vue` (3.1) and an optional `actions` slot on `PhaseBottlenecksCard.vue` (2 lines; People passes none, so its card is unchanged), which carries the bottleneck card's Demo badge (found by 7.2).
- [x] 7.2 Run a manual demo pass in light and dark themes and at a laptop width:
  - every PODs control does something, with no dead buttons
  - each card is labelled Demo
  - no horizontal page scroll (`expectNoHorizontalScroll` in the spec)

  Verify: the `pods.spec.js` theme and scroll checks pass, and the notes are recorded here.

  Notes (2026-12-14, 1280 × 800, light and dark):
  - New `pods.spec.js` test "theme and scroll": in both themes it opens the overview, Shared resources, each seeded POD's detail and Manage PODs. It checks 7 Demo KPI badges, a Demo badge on every card and no page scroll, and that the Shared resources table fits its card.
  - Controls checked: People/PODs switch, period tabs and select, Overview/Shared tabs, Manage PODs, Reset demo data, Back to PODs, status-distribution filters, item/type/assignee filters and Clear, rows of the comparison, work-item, blocked, stale and bottleneck tables (drawer), and the dialog's chips, member inputs, Remove, Save and Cancel. The e2e suite clicks all of these except the status-distribution filters, the Jira chip add/remove and member Remove. Those are wired to handlers (`showStatus`, `addProject`/`addComponent`/`removeChip`, `removeMember`) but were not clicked in this pass. No button is left without a handler.
  - Fixed during the pass: the Phase bottlenecks card on a POD detail had no Demo badge. At laptop width, Shared resources hid Overall utilization and Overloaded in its own scroll area. Now the role sits under the name, POD cells stack plan / actual / variance, and the flags sit under their figures.
  - Left as is: at 1280 px the POD comparison (11 spec columns) scrolls inside its table area to show Completion through Production bugs. The page itself does not scroll.

## 8. Cross-functional effort model

- [x] 8.1 In `podMock.js`, add `WORK_TYPES` (`requirements`, `implementation`, `testing`, `support`, `other`, with their labels) and an `activity` on every effort entry (design decisions 4 and 11):
  - drawn from a primary-role tendency (PMG → Requirements, Backend and Frontend → Implementation, QA → Testing, some of every type for every role), with effort on Bug items leaning to Support & Bug Fixes
  - drawn from its own PRNG stream, so items, dates and hours are unchanged

  Verify: `unit/podMock.test.js` checks that every entry has exactly one known activity, that the generator without `activity` is deep-equal to the earlier one (hours, dates, items), and that across the seed every role logs effort in at least three work types.
- [x] 8.2 In `podMetrics.js`, add `effortDistribution(model, podId)` and `contributionMatrix(model, podId)`, and remove `functionBreakdown` (design decisions 5 and 11; it was first renamed `capacityByPrimaryRole`, then dropped with its section).

  Verify: `unit/podMetrics.test.js` covers:
  - 40 h of 100 h reads 40% share; zero effort gives `null` shares
  - the QA Implementation cell
  - non-member effort counted under the contributor's role
  - every reconciliation identity, for every POD in sprint, month and release keys
- [x] 8.3 In `PodDetail.vue`:
  - replace the "Utilization by function" card with "POD effort distribution": a donut (`BuildPie`, with the new optional `shares` legend column) of the work types, each with its hours and share of effort, on categorical colours, never labelled utilization
  - add a "Cross-functional contribution" `PlTable`: primary roles by work types, hours per cell, row and column totals, and a subtitle that it shows where effort went, with no targets
  - remove the role card (first moved lower as "Capacity by primary role", then removed after review)
  - give every card the Demo badge

  Verify: `e2e/pods.spec.js` "detail" checks the five work types, that the distribution and matrix totals equal the Consumed effort KPI, the QA and PMG rows of the matrix, and that no per-role utilization section remains. The theme and scroll test still passes.
- [x] 8.4 Run `npm run lint`, `npm run build`, `npm run test:unit` and the `utilization.spec.js` + `pods.spec.js` e2e suites, plus a light and dark demo pass of a POD detail at laptop width, and record the results here.

  Results (2026-12-14):
  - `npm run lint`: passes, 0 warnings
  - `npm run build`: passes; `PodsView` chunk about 61 kB (20 kB gzip)
  - `npm run test:unit`: 42 tests, 42 pass, including the reconciliation identities for every POD in sprint, month and release keys and the fingerprint showing items, dates and hours unchanged by the activity draw
  - `utilization.spec.js` + `pods.spec.js`: 19 passed (`utilization.spec.js` unchanged)

  Notes from the demo pass (1280 × 800, light and dark):
  - The detail now reads: collective KPIs, POD effort distribution beside Work item status, Cross-functional contribution, Members, the heatmap and the rest. Capacity by primary role was removed after review; the unit and e2e checks were rerun (42 unit, 19 e2e passed).
  - The first tendencies made Support & Bug Fixes outweigh Implementation in RUM / APM (32% against 29%). The weights were retuned (only the activity stream; hours unchanged), so Implementation leads in 8 of the 9 POD-periods. Network Monitoring's Sprint 43 is testing-heavy (35% against 33%), which is left as a plausible sprint.
  - The matrix overflowed its card by 173 px. Its headers now wrap and its cells stay on one line, and the theme test checks the fit for every POD.
  - After review, the distribution became a donut reusing `BuildPie` (like Build health), with an optional `shares` prop that adds the share to its legend. With "% of effort" in each legend row the half-width card broke words ("Requiremen ts"), so the legend shows "40%" and the subtitle and the centre label say it is a share of effort. `pull-requests.spec.js` still passes (26). `bugs.spec.js` fails 4 of 8 with or without the `BuildPie` change (checked by stashing it), so that failure is not from this change.
  - The API's per-user limit (300 requests a minute) throttled the People suite's last tests once the PODs suite grew, with 429 on `/periods`. The theme and scroll test now runs as the Admin (all.view), so the Manager stays under the limit. No People test or code changed.

## 9. Revised data model and store (P0)

- [x] 9.1 Revise `pods/podMock.js` (design decisions 4, 5 and 15):
  - a clearly fictional roster `{id, name, role, title, level, joinedOn}`, with no skills
  - PODs with `owningPodValue`; memberships `{podId, employeeId}` with no allocation; at least four Shared Frontend engineers; one person Unassigned
  - mock holidays, leave and visits
  - items keyed `MOTADATA-####`, with `owningPod` (including `null` and an unclaimed value), the raw remaining, estimate, spent and story-point fields that the adapter's `remainingHours` mirror resolves (`estimated: false` when nothing is known), `dueDate`, `priority`, `environment` ("Production" for production bugs, replacing `productionBug`), and the phase stints `PhaseDwell` reads
  - per-person day facts `{date, hours, intervalHours, intervalLoad, note}` and per-issue hours, from which the adapter builds cells and the period breakdown
  - effort from generator-internal weights, never exported
  - the scenarios of decision 15
  - remove `OVERALLOCATED_EMPLOYEE_ID`, `FRONTEND_EFFORT` and every allocation read

  Verify: `unit/podMock.test.js` checks:
  - determinism
  - effort only on working, non-holiday, non-leave days
  - no `allocation` or `skills` field anywhere
  - keys matching `^MOTADATA-\d+$`
  - Unmapped items exist
  - in the active sprint, no effort after the demo date
  - every role logs at least three work types
  - a roster scan against the real-looking names agreed in review finds none
- [x] 9.2 Revise `pods/podStore.js` (decisions 8, 12 and 13):
  - key `pulse.demo.podUtilization.v2`, with the v1 key deleted
  - `savePod` validation: name, code, lead, unique case-insensitive `owningPodValue`, no duplicate member, no percentage
  - `classify`
  - `ownershipMatches` and `jqlPreview`
  - `simulateAssignment`, `undoAssignment` and `resetAssignments`, with one entry per item
  - `resetDemo`
  - remove `MAX_TOTAL_ALLOCATION`, `allocationTotals` and project/component matching

  Verify: `unit/podStore.test.js` covers:
  - round trip
  - v1 deleted and seeded
  - corrupt data → seed
  - a third membership saves
  - "logs" vs "Logs" refused
  - the `jqlPreview('Logs')` text
  - an inactive POD not counted in classification
  - a re-simulation replaced
  - an invalid stored assignment dropped
  - reset clears everything
- [x] 9.3 Move `forecastTip`, `dayTip`, `excludedNote`, `more`, the breakdown line builders and `FORECAST_ISSUE_COLUMNS` from `TeamUtilizationView.vue` into `utilization/heatmapPresentation.js`, unchanged, and import them back (decision 1).

  Verify:
  - `git diff` of `TeamUtilizationView.vue` shows only removed function bodies and the new import; the template is unchanged
  - `utilization.spec.js` passes unchanged
  - lint passes

  Results (2026-12-15):
  - `npm run lint`: passes, 0 warnings
  - `npm run build`: passes
  - `npm run test:unit`: 49 tests, 49 pass (`podMock` 19, `podStore` 11, `podMetrics` 19)
  - `utilization.spec.js` (chrome project): 9 passed, unchanged. A first run failed because the People template also calls `excludedNote`; importing it fixed that.
  - `TeamUtilizationView.vue` diff: the removed helpers, the new import and `pushText` dropped from the push import (it was used only by `dayTip`). The forecast and day lines of `breakdownFormula` became `forecastLines(f)` and `dayLines(d, value)`, because they were inline and could not be imported otherwise. `periodLines` moved too.

  Notes:
  - **Transition bridge until groups 10–11** (agreed before coding): `podMetrics.js` resolves an item's POD from `owningPod` against `owningPodValue` (ignoring case), and a membership without an allocation counts as 100% (`allocationOf`). `PodManageDialog.vue` lost the allocation inputs and Jira chips and gained an Owning POD value with its match count and JQL. `PodItemDrawer.vue` and `PodDetail.vue` read `owningPod` and `environment`. The `podMetrics` unit helpers use `owningPod` and `environment`. The reconciliation test now adds Unmapped effort. 10.1, 11.2, 11.3 and 12.4 replace all of this.
  - `e2e/pods.spec.js` imports `jiraMatches`, `OVERALLOCATED_EMPLOYEE_ID` and other exports that no longer exist, so it does not load until it is rewritten in groups 11–12. While it fails to load, a run that includes the `flows` project stops too: run single suites with `--project=chrome`.
  - The mock now takes `generatePeriod(key, employees, { active: true })` for the live sprint, with `demoDate`, `holidays`, `visits`, `days` (day facts) and `issueHours`. `PodsView.vue` does not pass `active` yet: 10.2 / 11.1 do.
  - Onboarding is a mock training plan (`ONBOARDING_IDS`), as in Pulse, not derived from `joinedOn`.
  - Issue for 10.3: scenario 13 cannot happen with the `ActionCenter.forecast` mirror. Its fit is totals-based (`pct` = capacity ÷ remaining, and `carry` is non-empty only when the total exceeds capacity), so sprint fit drops below 100% exactly when the projected `util` goes above 100%. A due-date clash alone changes only the order of the carry list. The data for it is in place (e09 at 40%, plus a 10 h NET ticket due the same day as e09's issue), but the decision needs a call before 10.3. **Decided 2026-12-15:** keep the exact mirror and drop scenario 13 (design decisions 7 and 15, the spec's "Due-date clash" scenario and 10.3's check updated).

## 10. Contract adapter and pure metrics (P0)

- [x] 10.1 Revise `pods/podMetrics.js` as aggregations over adapter rows (decision 6):
  - dedicated, pool and organization capacity and utilization via `closedKpis` and `breakdown.capacityHours` over the selected rows
  - members' live load via `liveKpis`
  - attributed effort and its split from `breakdown.issues[].hours` grouped by owning POD
  - delivery by the Pulse commitment definition and `unit`
  - stale, overdue, bottlenecks and production bugs from the adapter's existing-rule outputs, filtered to the POD's items
  - remove FTE, allocated capacity, POD and overall utilization, `availableHours`, `STALE_DAYS`, `WAIT_DAYS`, `DEMO_BANDS`, the ISO-week heatmap, and the allocation-based `sharedResources`
  - keep the effort distribution and the contribution matrix (the only new calculations)

  Verify: `unit/podMetrics.test.js` covers:
  - dedicated capacity and utilization equal `closedKpis` over the same rows (152 h, 86%), with a 72% home share
  - a Shared person counted once
  - headcount 18
  - completion in points and in issues, and `null`
  - every reconciliation identity of decision 6, for every POD in sprint, month and release keys
  - no `fte` or POD-level `utilization` field
  - `grep` finds no working-days or band arithmetic in `podMetrics.js`
- [x] 10.2 Add `pods/podTeamAdapter.js` (decisions 2 and 3): `teamFor(periodKey, assignments)` returns the `/utilization/team` contract for the whole roster. It uses the live layout for the active sprint (demo date), the planned layout for a sprint not started, and the closed layout otherwise, with a release showing utilization by sprint. It is built from the mirrors in decision 2's table, each with its Java source in a comment, and also returns the `PhaseBottlenecksCard` payload.

  Verify: `unit/podTeamAdapter.test.js` checks:
  - the response has every field People reads (`people[]`, `heatmap.rows[].cells/forecast/now`, `unassigned`, `kpis`)
  - parity: 36 h over 5 days → 30 h left, `util` 120, band Over, five planned cells at 120
  - 2 leave days → `capacityDays` 3, 18 h, two Leave cells listed in `excluded`
  - `cap` 0 → 999
  - a past day of 6 h with 3 h interval hours → 88
  - a cell cap of 200
  - closed periods have no `forecast`
  - planned sprint: 10 default days → 60 h, planned `util` from open work
  - the stale rule: idle 3 days with `staleDays` 2 → stale
  - a stalled review of 5 days with limit 2 → severity High
  - `remainingHours`: a waiting issue → 0; points only → points × `hoursPerPoint`
  - `closedKpis` and `liveKpis` reproduce hand-computed team figures
  - one person's `forecast` is deep-equal across the full response and every POD filter
- [x] 10.3 Add `capacityFit(team, itemKey, hours, podId, {includeAll})`, the per-POD `rebalance` mirror (without `skillsMatch`), the `sprintFit` mirror of `ActionCenter.forecast`, and the assignment overlay applied inside `teamFor` (decisions 7 and 8).

  Verify: `unit/podTeamAdapter.test.js` checks:
  - A (33%) offered, B (70%) listed as not free
  - C (15 h free) above D (7.2 h free)
  - the 6 h of 30 h + 12 h → 60%, 12 h free, Best capacity fit projection, equal to rebalance's `toAfter`
  - ~~the scenario 13 due-date clash~~ (dropped, see 9.3 notes): sprint fit < 100% only once the work exceeds the capacity left, with the carry-over named, never Best capacity fit
  - 12 → 24 h recalculating
  - onboarding, overdue, `cap` 0 and ≥ 60% members listed as not free, with reasons
  - the 36 h ticket returning no fit and the four options
  - an unestimated ticket requiring hours
  - role never changing the order
  - an upcoming ticket judged on the planned layout
  - the scenario 12 rebalance suggestion matching rebalance's from/to and after values
  - two sequential assignments accumulating across PODs
  - the overlay leaving logged cells, effort and period figures unchanged
  - undo restoring the earlier forecast

  Results (2026-12-15):
  - `npm run lint`: passes, 0 warnings
  - `npm run build`: passes (the adapter is not imported by a view yet; 11.1 wires it in)
  - `npm run test:unit`: 73 tests, 73 pass (`podMock` 20, `podStore` 11, `podMetrics` 14, `podTeamAdapter` 28)
  - The mock reproduces decision 15 through the mirrors: e04 20% (Best capacity fit for the 12 h RUM ticket, → 60%, 12 h free), e05 33% and e10 70% (A and B), e12 120% Over, e16 25% (QA, offered), e17 3 days / 18 h / 50% with two Leave days excluded, e13 overdue, e14 onboarding with no forecast, the 36 h Logs ticket with no fit, RUM 128 h unassigned. The scenario 12 suggestion in Logs moves e12's 6 h To Do issue to e17 (120% → 100%, 50% → 83%).
  - No People file changed in group 10, so `utilization.spec.js` was not rerun.

  Notes:
  - **Order:** done as 10.2 → 10.1 → 10.3, because 10.1 groups the adapter's rows.
  - **Transition (agreed before coding):** the first prototype's metrics moved unchanged to a temporary `pods/podMetricsLegacy.js`. `PodOverview.vue`, `PodDetail.vue` and `PodSharedResources.vue` import it until groups 11–12 rewrite them; those groups delete the file. Nothing new imports it. `e2e/pods.spec.js` still does not load (see 9.3).
  - **Added to `podMock.js`:** a planned-sprint mode (`generatePeriod(key, employees, { planned: true })`: all To Do, about 20% unassigned, nothing logged), its own function and PRNG stream, so the history and the live sprint are unchanged. Nothing generated a sprint that has not started before.
  - **`teamFor(periodKey, assignments, options)`:** `options.activeSprint` and `options.planned` come from GET /periods (`activeSprint`, the period's `planned`); `sprints` lists a release's sprints for utilization by sprint. The response carries `bottlenecks` (the `PhaseBottlenecksCard` payload) and an `internal` field that is not part of the contract: the per-person load and period rows, live issues and To Do lists the server keeps inside `TeamFormulas`, and the mock period. Only `podMetrics.js` and `capacityFit` read it.
  - **The live sprint's history:** People shows no period rows for the live sprint, but decision 6's POD effort needs them, so `internal.periodRows` / `periodPeople` hold the same closed-layout rows up to the demo date.
  - **Faithful consequences of the mirrors:** at the demo date 50% of the sprint has passed, above `notStartedPct` (40), so every To Do issue counts as Not started in the stale signal (`kpis.stale`, `staleIssues`, `liveKpis` over members), as in Pulse; the table's Stale column counts the Stale flag only. A simulated ticket is a To Do issue, so it is Not started too.
  - **Mock deviations from Pulse:** a release's breakdown keeps its per-issue hours (Pulse passes no day facts for a release, so its breakdown lists none), so POD effort reads for a release. The mock records idle working days directly (`idleDays`) where Pulse counts them from the last activity. Of `Workload.flags`, Estimate +50% and Low logged time are left out: they feed no POD figure.
  - **Decision 6 wording fixed:** organization capacity counts everyone on the roster once (it said "everyone in an active POD", which contradicted its own identity "dedicated + pool + unassigned = organization").
  - `capacityFit` and the per-POD `podRebalance` live in `podTeamAdapter.js`, so no POD module outside it computes `util` (14.1). The team-wide `suggestion` of the live response is the same rebalance without `skillsMatch`.

## 11. Demo-flow UI (P0)

The order follows the demo: overview → POD → member utilization and forecast → unassigned ticket → Best capacity fit → simulation → updated forecast.

- [x] 11.1 `PodsView.vue` builds `teamFor()` once per period and passes it down. `PodOverview.vue` (minimum for the flow):
  - a comparison table without FTE, capacity or utilization columns
  - an "Available for more work" card (forecast < 60%, sorted by name)
  - an "Unassigned work" card whose rows open the assignment drawer

  Verify: `e2e/pods.spec.js` "overview":
  - three PODs, no "FTE", "Allocation" or POD "Utilization" header
  - an unassigned row opens the drawer
- [x] 11.2 `PodManageDialog.vue`: remove allocation and projects/components; add the read-only `MOTADATA` project, the Owning POD value, the JQL preview, the match count with its 0-match warning, and the "Proposed Jira field" note; a members table of name, role, Dedicated/Shared after save, other PODs in `<details>`, membership count and Remove.

  Verify: `e2e/pods.spec.js` "manage":
  - a Dedicated Logs member added to NET shows Shared everywhere
  - the duplicate value is refused
  - the JQL text is shown
  - reload keeps changes, and Reset restores three PODs
- [x] 11.3 `PodDetail.vue`:
  - KPIs (dedicated, shared, attributed, remaining hours, unestimated)
  - **Member utilization & forecast**: `TeamHeatmap` with the members' rows from `teamFor()`, using the shared tooltips, and the member table (People's live columns, plus role, membership, effort here and elsewhere, and free hours; filters for role, membership and band; contributor badge; productivity caption)
  - the unassigned and upcoming card
  - keep the distribution, matrix, status, items, bottlenecks, blocked and stale, and quality
  - the "live sprint only" note outside the active sprint
  - the per-POD rebalance Suggestion alert
  - the release layout of utilization by sprint, as People shows it

  Verify: `e2e/pods.spec.js` "detail":
  - the scenario 3 engineer's forecast cells read 120% in RUM, Logs and NET, and the tooltip text equals People's format
  - the band filter works
  - the contributor row is badged
  - the effort split sums to attributed effort
  - the distribution and matrix totals agree
  - the Blocked filter and Clear work
  - a closed sprint shows the note
  - the scenario 12 suggestion appears in Logs
- [x] 11.4 Add `PodMemberDrawer.vue`: the People forecast breakdown lines and issue columns (via `heatmapPresentation.js`), each issue's owning POD, excluded days, the unestimated note, completed items, contribution by POD and activity, and contributed-not-assigned tickets.

  Verify: e2e "member": the scenario 3 drawer reads "Capacity left: 5 working days × 6 h focus = 30 h" and "36 h remaining ÷ 30 h capacity left = 120%", with RUM 6 h, Logs 18 h and NET 12 h of issues.
- [x] 11.5 Add `PodAssignDrawer.vue`:
  - the ticket facts and an hours input (required when unestimated)
  - free members (rebalance rule) with sprint fit, then the not-free list with reasons
  - the "include other people" toggle
  - under "Capacity fit — suggestions only. RM or the POD lead decides.": candidates with their heatmap row, forecast before → after, free hours before → after, open issues, excluded days and reason
  - the not-offered list and the no-fit alert
  - Simulate → `PlConfirm` → toast
  - an assignment log with Simulated badges, Undo and Reset assignments

  Verify: e2e "assign":
  - the scenario 5 ticket lists members in free-capacity order with one Best capacity fit
  - changing the hours changes projections
  - the scenario 6 ticket shows the alert
  - closing without confirming leaves it unassigned
- [x] 11.6 Demo-flow e2e: overview → POD → member forecast → unassigned ticket → capacity fit → confirm → the member's cells, table figures and drawer show the new forecast in every POD they belong to and in Shared resources, and they leave "Available for more work" if they cross 60% → a ticket in another POD sees the new forecast → logged cells unchanged → Undo restores.

  Verify: the `pods.spec.js` "demo flow" test passes.

## 12. Shared resources, capacity and overview (P1)

- [ ] 12.1 Rebuild `PodSharedResources.vue`: for each Shared person, role, PODs, actual effort per POD and its descriptive distribution (period), their one forecast and band, capacity left and free hours, remaining hours per POD and Unmapped from `forecast.issues`, Overloaded above 100%, a cross-POD matrix and the pool summary.

  Verify: e2e "shared":
  - every Shared engineer is listed, and each forecast equals that person's forecast in the POD details
  - the scenario 3 engineer carries Overloaded
  - no "planned", "allocation" or "variance" text
- [ ] 12.2 Add `PodCapacity.vue` (`?tab=capacity`, decision 9): per-POD unassigned hours and unestimated count against members' free hours (Shared marked "also available to…"), and an organization line counting each person once, with its shortfall.

  Verify:
  - unit: 150 h against 120 h → 30 h shortfall
  - unit: a Shared person's free hours are counted once in the organization line
  - unit: an overloaded person adds 0
  - e2e: the tab shows the scenario 7 shortfall
- [ ] 12.3 Complete the overview: every KPI of the spec (available and overloaded from `liveKpis` over all rows), the Attention column built from the existing triggers (Critical band, `staleItems`, `staleAlert`, High-severity stalled items) plus unassigned hours above free capacity and unestimated work, and an Unmapped work line.

  Verify: e2e "overview":
  - KPI values equal a unit-fixture computation
  - the Attention reasons for the scenario POD
  - sorting by name
- [ ] 12.4 Complete `PodItemDrawer.vue`: the owning POD value or Unmapped, assignee versus contributors, the estimate flag, and a Simulated badge.

  Verify: e2e: the scenario 9 item shows "No estimate"; a simulated item shows its assignee and badge.

## 13. Refinements (P2)

- [ ] 13.1 Add a `title` to every new KPI and column, and a "Definitions" disclosure on each card. The forecast definitions use the shared People wording.

  Verify: e2e: sampled headers and KPIs have a non-empty `title`.
- [ ] 13.2 Light and dark pass at 1280 × 800 over the overview, a detail, both drawers, Shared resources, Capacity and Manage PODs.

  Verify: the extended "theme and scroll" test passes, with notes recorded here.

## 14. Integration checks

- [ ] 14.1 Run `npm run lint`, `npm run build`, `npm run test:unit` and `npm run test:e2e -- utilization.spec.js pods.spec.js`, and record the results here.

  Verify:
  - all pass with 0 warnings, and `utilization.spec.js` is unchanged
  - `grep -rniE "allocation|skill" frontend/src/modules/utilization/pods frontend/unit` finds only the "not allocation" comment
  - no POD module computes `util` or `capacityHoursLeft` outside `podTeamAdapter.js`
  - `git status` shows no change under `backend/` or `openspec/specs/` from this change
  - no names from `pulse_live` appear

## Workflow follow-up

- After the demo, decide whether to archive this change as is, or to replace it with a production POD change (design.md, "Future production integration") before archiving.
