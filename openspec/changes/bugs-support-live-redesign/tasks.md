# Tasks: Bugs & support for the team's real workflow

**Coding rules:**
- Follow the Vert.x & Java Coding Standards of `pulse-v1-baseline` design decision 1: `JsonObject` / `JsonArray` only, SQL in repositories through `SqlExecutor`, nothing blocking the event loop, failures through the central FailureHandler, Allman braces.
- **Fixtures:** anonymized only (Person A–D, `PROJ-n`), with no real names, hosts or keys from `pulse_live`.
- **DB tests:** run with `DB_PASSWORD=pulse_secret_dev PULSE_REQUIRE_DB=true`, in a scratch copy of the repo.

**Order:** groups 1–2 (data) come first. Groups 3–5 (calc) build on them. Group 6 (API and UI) follows group 3. Group 7 checks everything together.

## 1. Schema and backfill (V392)

- [x] 1.1 Add `backend/modules/work/migrations/V392__bugs_support_live.sql`. Do not edit V390/V391.
  - **`bugs` columns:** `resolution`, `fixed`, `self_picked`.
  - **`support_tickets` columns:** `person_account_id`, `assigned_by`, `html_url`, `self_picked`, `sprint_planned`.
  - **Views:**
    - re-create `bugs_with_people` / `bugs_current`, appending `fixed` and `self_picked`
    - `fixed_by_id` is null unless fixed
    - `proactive = coalesce(w.proactive, b.self_picked)`
    - new `support_tickets_with_people`; `support_tickets_current` reads from it
  - **Seed rows:** `fixed` and `self_picked` derived as in design decision 1.

  Verify: `WorkSchemaTest` / a new migration test applies V392 on a Phase 1 database and on one with V390/V391 already applied.
- [x] 1.2 Backfill in V392 from `issues` + `issue_events` (`ON CONFLICT DO NOTHING` for new tickets; UPDATE for the new bug columns):
  - bugs: `fixed` (not Aborted, not a non-fix resolution) and `self_picked` (an assignee event from empty to its actor, who is the fixer)
  - support tickets: customer, priority, status, dates, account, how taken, `self_picked`, `sprint_planned`, hours from `spent_hours`

  Verify:
  - a DB test with anonymized issues and events gets the expected rows
  - on `pulse_live`, a count check shows 57 tickets, and fixed bugs + 157 Aborted = resolved bugs
- [x] 1.3 In `ConnectorsModule`, change the reserved-range comment to V393–V399.

  Verify: no duplicate migration version at startup. Run `mvn clean` first, per the stale-target note.

## 2. Jira connector (mapping version 12)

- [x] 2.1 In `JiraMapper`:
  - `isSupport(fields)`
  - `nonFix(statusName, resolution)`
  - `selfPicked(hit, username)`: the assignee goes from empty to the author
  - `customer(summary)`, with the generic stop-list
  - `bug()` gains `resolution`, `fixed`, `self_picked`, and no fixer when not fixed
  - new `supportTicket(hit, baseUrl)` with the ticket fields and `sprint_planned`

  Verify: `JiraBugMappingTest` and a new `JiraSupportMappingTest` cover every scenario of `specs/admin/integrations-connectors` (Aborted, self-picked from the changelog, assigned ticket, waiting ticket) and the customer cases (`ADANI | POC | …`, `Support call | …`, no pipe).
- [x] 2.2 In `JiraConnector`:
  - `FIELDS` adds `resolution`
  - `batch()` emits a `support_tickets` entity after `issues`
  - `MAPPING_VERSION` = 12, with doc text

  Verify:
  - `JiraConnectorTest` expects 12
  - the batch test expects bugs and support tickets after their issues, and none without them
- [x] 2.3 Update `docs/live-connectors.md`: the support mapping, non-fix resolutions, self-picked and the V392 backfill.

  Verify: the doc names only anonymized examples.

## 3. Bug and support figures (calc)

- [x] 3.1 Reshape `BugStats.of` / `periodRow` per design decision 6: assigned open, resolved (fixed), prod, reopened, self-picked, tickets and hours, plus `fixedQ` / `fixedNoReopen`.

  Verify: `BugStatsTest` covers the "Fixed bug", "Duplicate closed", "Reopened twice" and "Picked from the pool" scenarios, and that no bug is counted twice.
- [x] 3.2 Add the formula `work.supportTickets {person}`, with hours falling back to `intervalHoursByIssue`. Make `work.bugStats` and `work.bugHistory` use it and the new bug columns.

  Verify: a DB test for the "No worklog" scenario shows the same hours in `work.bugStats`, `work.extraDetected` and the utilization figure for that issue.

## 4. Effort detection

- [x] 4.1 `EffortFormulas.detected`:
  - **proactive fix:** `self_picked AND fixed AND fixed_by = person`, resolved in the period
  - **support:** a resolved ticket with `self_picked OR NOT sprint_planned`
  - **skip:** mid-sprint and took-over skip Support issues, and took-over skips Bug assignee changes from empty to the actor

  Verify: `EffortFormulasTest` covers each scenario of `specs/work/effort-extra-mile`, and that detection keys are unchanged for items that already exist.

## 5. Culture and Quality pillar

- [x] 5.1 `WorkCultureFormulas` / `CultureParameters`:
  - `open_bugs_own_code` is always N/A, with the note "No code attribution"
  - `bugs_fixed_without_reopening` comes from `fixedQ` / `fixedNoReopen` (label "Jira · quarter")
  - `others_bugs_fixed_proactively` is renamed "Self-picked bug fixes" and fed `selfPicked`
  - `support_tickets_resolved` reads the live tickets

  Verify: culture tests cover the three `specs/culture/culture-values` scenarios, and the oracle tests are updated with every changed figure noted.
- [x] 5.2 Quality: rule `quality` in `RuleCatalogue` (reopen and escape bands, editable), formula `work.qualityPillar`, and `core.pillars` using it when it is not null.

  Verify: `PerformanceIndex` / formula tests cover "Both halves" (3.5), "No bugs fixed" (team score only), "Default bands", and the seeded fallback for a seeded team.

## 6. Bugs & support API, UI and Action Center

- [x] 6.1 Backend:
  - **`BugRepository` / `BugService`:** new Team and Person payloads (KPIs, people table, period rows, unassigned bugs and tickets, assigned open bugs, bugs to pick up, tickets taken, queue).
  - **Pick up:** only for unassigned open bugs, otherwise 409.
  - **Remove:** the dispute, decide and take handlers and repository methods.
  - **`BugsRoutes`:** drop those routes.

  Verify:
  - `BugsRoutesTest` and `LiveBugsTest` are updated, and a new `LiveSupportTest` covers sync, the queue, take and resolve.
  - `contract.test` drops the removed rows, and `ContractMatrixTest` passes.
- [x] 6.2 `BugActionProvider`: remove the disputes trigger; high severity uses `assignee_id` in the team or null.

  Verify: Action Center tests cover "High bug unassigned" and "No dispute trigger".
- [ ] 6.3 Frontend:
  - rewrite `BugsView.vue` to the Team and Person layout in `specs/work/bugs-support` "Views", with Pick up, Mark resolved, Take ticket and Resolve
  - CSAT reads `— / 5` when empty
  - delete `DisputeModal.vue` and remove its imports

  Verify: `npm run lint` and `npm run build` pass, and both tabs render on the demo seed and on `pulse_live` with no "own code" or dispute text.

## 7. Integration checks

- [ ] 7.1 Waiting rule: confirm with a test that a Support issue in Waiting (issues.waiting) is never Stale in Work items, the Overview and Team utilization.

  Verify: a test covering the `specs/work/work-items` scenario.
- [ ] 7.2 Run the full backend suite in a scratch copy and list any failure that was there before this change separately.

  Verify: `mvn -o test` output, with only the known earlier failures left.
- [ ] 7.3 On `pulse_live`, after a restart (`mvn clean` first) and the full re-read, check that these figures agree:
  - support hours for one ticket across Bugs & support, Effort and Team utilization
  - a person's bugs resolved and self-picked counts, Bugs & support vs Culture values detail
  - Quality pillar halves vs the Team KPIs

  Verify: the queried figures, reported to the user in the terminal only.

## Workflow follow-up

- Archive the change after review. Sync the `work/bugs-support` delta into the main spec.
