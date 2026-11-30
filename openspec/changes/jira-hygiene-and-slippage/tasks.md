# Tasks: Jira hygiene and end-date slippage

Coding rules are those of `pulse-v2-live-connectors` design decision 0 and `openspec/config.yaml`:
- `JsonObject` / `JsonArray` only, no DTOs
- SQL only in `BaseRepository` subclasses
- formulas as `Formula` descriptors through `CalcService`
- nothing blocking the event loop
- `ctx.fail` through the central FailureHandler
- Allman braces

Every task that adds a handler, service or repository must comply with them.

**Privacy:** no real names, emails or `MOTADATA-*` keys in specs, fixtures, tests or PR text. Use Person A–D and `PROJ-*`.

**Order:**
- Group 1 (Track 3) and groups 2–3 (Track 2) can start together. Group 2 falls back to display names until 1.1 lands.
- Group 4 needs group 3.
- Groups 5–6 need groups 3–4.
- Group 7 runs last.

## 1. Changelog field id (Track 3)

- [x] 1.1 Migration V291: nullable `issue_events.field_id`. Each sync run reads `/rest/api/2/field` once, and `JiraMapper` stores the id of each custom changelog item, looked up by name (design decision 1).

  Verify:
  - `JiraConnectorTest`: a custom item named End Time (Dev) gets its catalogue id; a system item, an unknown name and a duplicated name get null
  - a sync whose `/field` answers 500 still writes the events, with null ids
  - `LiveIssuesTest`: V291 adds the nullable column, and an ingested changelog item keeps its id
  - the mapping version is 7, so the next run is a full read that back-fills the ids

  Done: the catalogue is read after the first search page, before its batch is written, so every run still starts with the search. `JiraConnectorTest`, the contract test, `LiveIssuesTest` and the live sync tests pass (138 tests, none skipped).
- [x] 1.2 Add Jira fixtures (`PROJ-*`, Person A–D) for every case in design decision 10.

  Verify:
  - `JiraFixturesTest` and `JiraShapeTest` pass
  - a new guard test fails if the live Jira project key appears under `live-fixtures/` or `backend/src/test`.

  Done:
  - The fixtures are in their own folder, `live-fixtures/jira-hygiene/`, the same pattern as `jira-e2e`. Adding them to `jira/` would change the issue counts its tests assert.
  - The page has 21 issues, PROJ-101..121, in March 2026. Its `routes.json` notes say which case each issue covers. Besides the decision 10 cases it adds a pushed-twice issue (PROJ-120, for 4.3/6.2) and a reassigned-after-a-push issue (PROJ-121, for attribution).
  - The guard (`JiraFixturesTest.noFixtureOrTestSourceHoldsTheCompanyName`) checks for the company name, which is the same word as the live project key. CI has no local connection config to read it from, so the word sits in that one test file, which the guard skips; the fixture scans already used it.

## 2. Detection core (Track 2)

- [x] 2.1 Add `JiraHygiene` in `calc/work`: pure functions over `JsonArray` events, issues, assignee history, calendars and rules. It returns the slippage per issue and the violation rows (design decision 3): pushes with late, silent and days, typo and burst ignores, value at a move, Missing Start (with grace) and Missing End, To Do → Done, Reopened, QA send-back, Blocked/Waiting without a comment, WIP runs, and attribution.

  Verify: `JiraHygieneTest` has one case per scenario of `specs/work/jira-hygiene`, plus:
  - an End Time that fails to parse
  - a holiday inside the grace period
  - a burst straddling the window edge

  Done:
  - `JiraHygiene.detect(data, rules, today, now)` takes `{issues, events, people, holidays, fields}` with camelCase keys (the aliases `HygieneRepository` will select) and returns `{slippage, violations, unparsed}`. It has no clock and no logger: `unparsed` lists the events whose End/Start value failed to parse, for `HygieneRefresh` to log.
  - Detection covers all events, not just the hygiene window. The formula applies the window (decision 5), so a burst across the window edge is still seen whole.
  - An ignored push (typo or burst) is an `end_push` row with its `ignoredReason` only when it is also late or silent. Each slippage summary carries its full `pushes` list (late, silent, ignored, comment) for the drawer (4.3, 6.2).
  - Missing Start Time is raised only when the field is empty at the move, at the end of the grace, and still empty now. That makes "Field filled after the violation" drop the row on the next pass. A grace of 0 checks at the move.
  - A WIP stay counts on every day it touches, for the assignee on that day.
  - `JiraHygieneTest`: 31 cases, all passing.
- [x] 2.2 Add the Jira hygiene rule group to `RuleCatalogue`: window, start grace, WIP limit, burst seconds and issue count, the minor and major cut-offs, and in Discipline, with the defaults and ranges of `specs/platform/rules-thresholds`. Add a `groupProblem` check that major ≥ minor. Older rule versions are filled from the defaults.

  Verify: `RulesRoutesTest` covers the defaults, a WIP limit of 1 refused, and major < minor refused.

  Done: group `jira_hygiene` ("Jira hygiene", rules.manage), placed between Discipline bands and Index weights, with paths `hygiene.windowDays`, `startGraceDays`, `wipLimit`, `burstSeconds`, `burstIssues`, `minor`, `major` and `inDiscipline`. A WIP limit out of range gets 400 on the field. Major below minor gets 422 `hygiene_cutoffs` on `values.hygiene.major`, as the other group checks do. Major equal to minor is allowed. `RulesRoutesTest`, `ThresholdsTest`, the seed and oracle tests and the snapshot tests pass (118 tests, none skipped).

## 3. Storage and refresh (Track 2)

- [x] 3.1 Migration: `issue_slippage` and `jira_violations` as in design decision 2, with a unique `occurrence_key`, a `review_status` check, and indexes on `(person_id, day)` and `issue_id`.

  Verify: the migration applies on a fresh database and on a copy of `pulse_live`.

  Done:
  - The migration is V270. V290–V299 are taken, and V270 is the next free slot in the Track 2 range with a gap. It needs only `issues`, `people` and `users`, so it applies out of order after them, as the runner allows.
  - Additions to decision 2:
    - `created_at` / `updated_at` on `jira_violations`, because `updateVersioned` (4.1) writes `updated_at`
    - a 500-character check on `review_note`
    - `issue_id` may be null only for `wip_excess`
    - a reviewed row must have `reviewed_at`
  - Applied on a fresh database (`HygieneRefreshTest`, `WorkSchemaTest`, `Track2ScopeTest`) and with `psql` on a local copy of `pulse_live`, which has V371 applied. The copy was dropped afterwards.
- [x] 3.2 `HygieneRepository` (extends `BaseRepository`) and `HygieneRefresh`:
  - read the team's events
  - detect in `executeBlocking`
  - write in one transaction: replace the slippage, upsert by key keeping the review columns, delete undetected open rows, set `detected = false` on reviewed ones
  - publish `work.hygiene`

  Verify: `HygieneRefreshTest` (DB) shows that:
  - a second run with no change is a no-op
  - a legit review survives a re-run
  - an open Missing Start row disappears once the field is set
  - a reviewed row that is no longer detected is kept hidden

  Done:
  - Scope as in decision 4: the Jira issues whose current assignee is linked, or whose assignee history names a linked person. That keeps a push made before a reassignment. Bursts are seen across those issues only.
  - Rows are written in bulk through `jsonb_to_recordset`. A row whose values are unchanged is not written, so a run with no change writes nothing and does not publish `work.hygiene` (`JiraHygiene.TOPIC`). The refresh never touches the review columns or `version`. A hidden row that is detected again gets `detected = true` and keeps its review.
  - The configured field ids come from the Jira connection config. Leave and visit days come from the Track 3 ports when they are installed. `unparsed` is logged as a warning.
  - The push list is not stored; the drawer reads it from `issue_events`, as decision 2 says.
  - `HygieneRefreshTest`: 7 cases, all passing. They cover the migration, the first run, a no-op second run, a legit review surviving a re-run, Missing Start removed once the field is set, and a reviewed row kept hidden and then detected again. They also check scope: an unlinked account's issue is skipped, and a reassigned issue keeps Person A's push.
  - Measured on a local copy of `pulse_live`, aggregates only: 823 issues and about 16k events. The first run takes 1.7 s and the no-op run 1.1 s, giving 319 violations and 734 slippage rows.
- [x] 3.3 Job `work.jira-hygiene-refresh` (`20 * * * *`) in `WorkModule.jobs()`. `SchedulerVerticle` also runs it after each successful Jira sync (design decision 4).

  Verify:
  - `JobRoutesTest` lists the job
  - `LiveSyncRoutesTest`: after Sync now on the Jira fixtures, `jira_violations` holds the fixture cases

  Done:
  - The platform stays tool-agnostic. `LiveSyncService` publishes `live.sync.succeeded {tool, trigger}` after every successful run, whatever the trigger (Sync now, webhook, hourly, nightly). A `JobSpec` declares `alsoAfterSync("jira")`, and `SchedulerVerticle` consumes the address and runs those jobs as scheduled runs, so the no-overlap rule still applies. A sync that ends while a refresh is running is covered by the :20 run.
  - The tests live where they fit: `JobsTest` (there is no `JobRoutesTest`) lists and triggers the job. The new `HygieneAfterSyncTest` stands in for the `LiveSyncRoutesTest` case, because that class is built on the stub connector. It runs the real scheduler and a real Jira Sync now on `live-fixtures/jira-hygiene/`, then finds a violation for every rule (PROJ-101, 109–114 and the WIP run), none for PROJ-108, and 2 pushes / 14 days on PROJ-120. 51 tests pass, none skipped (`HygieneAfterSyncTest`, `JobsTest`, `HygieneRefreshTest`, `LiveSyncRoutesTest`, `LiveSyncJobsTest`, `WebhookDebounceSchedulerTest`).
- [x] 3.4 Formula `work.jiraHygiene {person}` in a new `HygieneFormulas` module (design decision 5).

  Verify: `HygieneFormulasTest` shows that:
  - the counts by rule and state match the fixtures
  - `unexcused` drops after a legit review
  - the formula is invalidated by the `work.hygiene` topic

  Done:
  - The shape is decision 5's: `{window: {days, from, to}, counts, unexcused, items, slippage}`.
    - Every rule has all four state counts, even at zero.
    - A row's state is `ignored` when it has an ignore reason, else its review status.
    - The window is the last `windowDays` days, ending today. A WIP run counts while its last day is in the window.
    - Items are newest first, with the issue, the detail, the review fields and the reviewer's name. Null fields are left out, because the result guard would turn them into the not-applicable state.
    - `slippage` is taken over the issues currently assigned to the person whose last push is in the window.
  - A person with no Jira data reads as not applicable, so the section can hide. No Jira data means no Jira issue through a linked account and no stored row.
  - The topics are `work.hygiene`, `people` and `rules`. `docs/calc.md` lists the new port.
  - `HygieneFormulasTest` runs on the `jira-hygiene` fixtures after a real Sync now and a refresh, "today" 20 Mar 2026. All its cases pass, as do all 353 other `calc` tests:
    - the counts for Persons A, B and D, with the slippage of A and B
    - not applicable for an unlinked person
    - a legit review dropping `unexcused`
    - the cached value kept until `work.hygiene`
    - a hidden row not read
  - **Fixture fix (task 1.2).** At first the fixtures did not give the WIP case they were written for:
    - PROJ-115..117 started in the same minute, so the burst rule ignored them.
    - Person D held 3 issues In Progress on 3–5 Mar and from 12 Mar.

    Fixed in `search.json` and its notes:
    - the three starts are at 09:05, 09:20 and 09:35
    - PROJ-110 starts on 4 Mar
    - PROJ-113 goes to In Review on 3 Mar
    - PROJ-108 goes to In Review on 11 Mar 17:00, after its Start Time is set

    The test now asserts Person C's run (9–11 Mar, peak 3, PROJ-115..117) and no WIP for Person D, making 8 cases. `HygieneAfterSyncTest` asserts the single run. The Jira fixture, connector, shape and hygiene tests still pass.

## 4. Review, nudge and API (Track 2)

- [x] 4.1 `GET /work/people/:id/jira-violations` and `POST /work/jira-violations/:id/review` (design decision 6). The POST covers permission (manager of the person, or all.view; never the person themselves), optimistic version, a note of 500 characters at most, and the audit event `work.jira-violation.reviewed`.

  Verify: `WorkRoutesTest` and `contract.test` cover 200, 403 own, 403 outsider, 409 stale version, 422 long note, and the audit entry.

  Done:
  - `HygieneService` (work module) serves both endpoints.
  - **GET section.** The same visibility as Work items. It answers the formula's value with `hasJira`, `canReview`, and each item's `label` and `canReview`. `rule` and `state` filter the items, not the counts. An unknown value gets 400. A person with no Jira data gets `hasJira: false` and no items.
  - **POST review.**
    - The route allows team.view or all.view. The body is `{decision, note?, nudge?, version}`.
    - Own item: 403 `self_review_refused`, audited as refused. "Own" means the person, or a person of the caller's user account.
    - Outsider: 403 through `requireVisible`. An unknown id gets 403, or 404 for all.view.
    - A note over 500 characters gets 422 `note_too_long`. `nudge` with legit gets 422 `nudge_needs_flagged`.
    - A stale version gets 409 `version_conflict`.
    - The update and the audit entry (before/after review status, whether there is a note) are one transaction. Then `work.hygiene` is published. The answer is `{violation, nudge}`.
  - **Audit name.** The event is `work.jira_violation.reviewed`. The audit registry only allows `[a-z0-9_]` segments, so the hyphen of the spec's name is refused at start-up.
  - **Tests.** The cases are in a new `JiraViolationReviewTest`, on the hygiene fixtures after a real Sync now. Two rows were added to the work `contract.test`. `WorkRoutesTest`, `NudgeRoutesTest` and `ContractMatrixTest` pass unchanged.
- [x] 4.2 Add the `jira_violation` reason to `NudgeService`: no stale check, the same rate limits, and a message naming the rule. A refused nudge leaves the review saved and returns `retryAfter`.

  Verify: `NudgeServiceTest` covers a flagged push nudged once, the second nudge the same day refused with 429, and the review kept.

  Done:
  - `NudgeService.violation` nudges the violation's person.
    - It shares the stale nudge's checks (turned off, self, chat tool, address), its rate limits and its transaction (record, outbox, notification, audit with `reason: jira_violation` and the rule).
    - The message and the in-app notice (new `NotificationTriggers.jiraViolationNudge`, stale-nudge kind) name the rule, from `HygieneFormulas.LABELS`.
  - A refused nudge answers `nudge: {sent: false, code, message, retryAfter?}`, with the review already committed.
  - A WIP run has no issue, and `nudges.issue_id` is NOT NULL, so it answers `code: no_issue`.
  - Tested in `JiraViolationReviewTest`: the first Keep flagged with a nudge is sent, and the second on the same issue that day gets `nudge_rate_limited` with `retryAfter`, while its note and version are saved. There is no `NudgeServiceTest` class.
- [x] 4.3 The issue drawer payload gains `slippage` and `violations`, each violation with `canReview`.

  Verify: a `WorkRoutesTest` case on the pushed-twice fixture matches the "Slippage in the Issue drawer" scenario.

  Done:
  - **Slippage.** `slippage` is the stored `issue_slippage` row plus `pushes`. Each push has `externalId`, so 6.2 can badge the timeline event, plus from, to, days, late, silent, pushNo, comment and ignoredReason.
  - **How pushes are marked.** The pushes are marked by `JiraHygiene.detect` itself, over the issue's changelog plus the same actors' changes on in-scope issues within ±`burstSeconds` of theirs (`HygieneRepository.pushContext`). A burst window that holds a change at t lies in [t − B, t + B], so the marks match the full pass exactly, and nothing new is stored, as decision 2 says.
  - **Violations.** `violations` are the issue's detected rows with `label`, `state` and `canReview`. A non-Jira issue gets `slippage: null` and no violations.
  - **Tests.** In `JiraViolationReviewTest`:
    - PROJ-120 shows original 10 Mar, current 24 Mar, 2 pushes, 14 days, and both pushes with their comments.
    - PROJ-101 shows the late silent push, with `canReview` for the manager and not for the employee.
    - PROJ-103's push is `typo`.
    - A seeded issue has neither.
  - **Formula fix.** `work.jiraHygiene` now drops null fields inside `detail` too: a silent push's `comment` would otherwise have become the not-applicable state.
  - **Test fix.** `HygieneRefreshTest`'s constraint check is now limited to its own schema. It counted every test schema in a broad run.
  - **Run.** 622 tests pass across the work, nudge, contract, hygiene, job and sync tests and all `calc` tests.

## 5. Discipline and Action Center (Track 2)

- [x] 5.1 Discipline rule i (design decision 7): `DisciplineFormulas` reads `work.jiraHygiene` optionally, and `Discipline.metrics` adds the "Jira hygiene" adjustment under the gate.

  Verify:
  - `DisciplineTest` covers 4 unexcused → −0.25, 6 → −0.5, legit drops it, the rule off, and no Discipline data → still 3.0
  - the Discipline oracle tests pass unchanged on the seed

  Done:
  - `DisciplineFormulas.inputs` reads `work.jiraHygiene` through `ctx.optional`. It adds `jira: {unexcused}` only for a person with Jira data, and only when Discipline inputs exist (no row still means no data, 3.0). `work.hygiene` is among its topics.
  - `CoreFormulas` passes `hygieneInDiscipline`, `hygieneMinor` and `hygieneMajor` from the rule set.
  - `Discipline.metrics` adds `i` "Jira hygiene" "n unexcused": −0.5 at or above major, −0.25 at or above minor, when the rule is on. The existing floor and the 1-below-base cap apply. The metrics carry `jira` only when it is there, so the seeded output is unchanged.
  - `DisciplineTest` (3 new cases): 4 → −0.25 (4.75), 6 → −0.5 (4.5), 2 → nothing, the rule off, no Jira data (no rule i, no `jira` key), no Discipline data → 3.0, and the cap with three −0.5 adjustments → 4.0.
  - `HygieneFormulasTest` case 8 runs end to end on the fixtures:
    - Person D's 5 unexcused rows reach `work.disciplineInputs` and give −0.25 in `core.discipline`.
    - Legit reviews published on `work.hygiene` bring the count to 3 and then remove rule i.
    - A person without Discipline inputs stays not applicable.
  - All 313 `calc` tests pass, the Discipline oracle on the seed among them.
- [x] 5.2 `JiraHygieneActionProvider` and the optional `actions` on `ActionItems.item` (design decision 8).

  Verify:
  - an `ActionCenterServiceTest` case covers a High late+silent push, a Medium silent push, the grouped Low item, and a reviewed push gone
  - the Action Center oracle and e2e tests pass unchanged on the seed

  Done:
  - `JiraHygieneActionProvider` (key `work.jira-hygiene`) reads `work.jiraHygiene` for each report. "Reports" means the Action Center's usual people: a manager's reports, everyone for all.view, never the viewer.
    - **Push items.** One per open late or silent push. High when late and silent, else Medium.
      - Key: `work.jira-push:<violation id>`.
      - Text: `PROJ-101 · End Time (Dev) 10 Mar → 17 Mar · push 1 · late, silent`.
      - Button: "Open", with target `{module: work-items, personId, id: key}`.
      - `actions`: `[{id: legit, label: "Mark legit", review, version}, {id: flagged, label: "Keep flagged / Nudge", …}]`.
    - **Grouped item.** One Low "N Jira hygiene violation(s) to review" per person for the other open rows, opening `{module: overview, tab: jira-violations, personId}`.
    - Rows that are reviewed or ignored raise nothing.
  - `ActionItems.item` has an overload with `actions`. Items without them are unchanged. The frontend target map gains `overview` → `/overview`. Opening the drawer from `id` and the section from `tab` are screen work for group 6.
  - Tests:
    - A new `JiraHygieneActionProviderTest` (4 unit cases) covers High late+silent with its actions, Medium silent and Medium late, the grouped Low item ("3 Jira hygiene violations to review"), and reviewed or ignored rows raising nothing. The provider's item builder is package-private in the work module, so the cases are there rather than in `ActionCenterServiceTest`.
    - `JiraViolationReviewTest` runs end to end through `GET /action_center/items` as the manager. Before the reviews: PROJ-101 and PROJ-121 are High (both late and silent), plus the grouped Low item. After the reviews only the Low item is left.
    - The run covers 634 tests: the Action Center tests, the seed oracle tests and all `calc` tests.

## 6. Screens (Track 2)

- [x] 6.1 `JiraViolationsCard.vue` on `OverviewView` and in `DisciplinePanel`, with rule and state filters and counts, push detail lines, and the review dialog (note for legit, nudge checkbox for flagged). It is hidden when there is no Jira data. Employees see it read-only.

  Verify:
  - an e2e test with a stubbed person covers legit with a note and flagged with a nudge
  - the employee view has no buttons
  - `npm run lint` is clean

  Done:
  - `JiraViolationsCard.vue` (work module) reads `GET /work/people/:id/jira-violations`. It is placed under the Overview and inside `DisciplinePanel` (`CultureView` now passes the person id).
    - Rule chips show only the rules with rows. State chips (Open, Flagged, Legit, Ignored) count within the chosen rule.
    - Rows show the rule badge, the issue key (opens the drawer), the day and the state, then the detail line: `21 Sep → 28 Sep · push 1 · late, silent · "comment"`, the status move, or the WIP days, peak and keys.
    - Ignored rows show their reason, and reviewed rows show the reviewer and note.
    - The review buttons appear only where the API says `canReview`, so an employee's own card is read-only.
    - The card is hidden when `hasJira` is false. `?tab=jira-violations` (the Action Center's grouped item) scrolls to it.
  - `JiraReviewDialog.vue` is shared by the card, the drawer and the Action Center: a note (up to 500) for Mark legit, a nudge checkbox for Keep flagged (disabled for a WIP run). A 409 asks to reload, and a refused nudge shows in the toast.
  - `hygiene.js` holds the shared labels, tones and detail lines.
  - `e2e/jira-hygiene.spec.js`:
    - stubbed person: chips and counts, legit with a note, flagged with a nudge (the POST bodies checked);
    - employee view: no buttons;
    - hidden with no Jira data.

    `npm run lint` is clean.
- [x] 6.2 Issue drawer: the slippage block, push badges in the timeline (late, silent, ignored), and the violation list with the review buttons.

  Verify: an e2e test on the pushed-twice fixture shows original, current, 2 pushes and 14 days.

  Done:
  - `IssueDrawer` shows:
    - an "End Time (Dev) slippage" block: Original, Current, Pushes and Days pushed, plus the late, silent and ignored counts;
    - each End Time (Dev) change in the timeline badged `Push n · late, silent` or `Ignored · typo correction`, with its dates and the comment as the reason;
    - the issue's Jira violations with Mark legit and Keep flagged where `canReview`.
  - Pushes are matched to timeline events by `externalId`, which the timeline query now returns.
  - Work items opens the drawer from `?id=KEY`, the Action Center push target, and drops `id` on close.
  - e2e: on the pushed-twice payload (PROJ-120), the drawer shows 10 Mar, 24 Mar, 2 pushes, 14 d, and Push 1 and Push 2 in the timeline with their reasons.
- [x] 6.3 `ActionCenterView` renders item `actions` as extra buttons with the confirm dialog, and drops the item on success.

  Verify: an e2e test reviews a push item in place, then sees the toast and the item gone; other items still have one button.

  Done:
  - `ActionCenterView` renders each item's `actions` as more buttons. They open `JiraReviewDialog`, and on success the item is dropped from Do today without a reload.
  - e2e: a push item added to the real overview answer has 3 buttons and every seeded item still has 1. Mark legit shows the toast and removes the item.
  - **Runs:**
    - Playwright: 21 passed (the new spec with `work`, `action-center`, `culture` and `open-issues`), on a fresh e2e database.
    - Backend: 275 passed (the drawer, work-item, live and contract tests), re-run after the timeline query change.
  - **Follow-up (user request).** A push item's Open button now opens the issue drawer on the Action Center instead of going to Work items. Items without an issue id still open their screen. A review made in that drawer also removes the item from Do today: the drawer now emits the reviewed violation id.
    - **Bug fixed along the way.** Modals were z-index 50 and drawers 51, so the review dialog opened from a drawer sat under it and could not be clicked. `.pl-modal` is now 60.
    - **e2e.** A new test checks that Open keeps the URL on `/actions`, that the drawer shows the slippage block, and that Mark legit in the drawer removes the item. 39 passed: the hygiene spec, `action-center`, `work`, `primitives` and `shell`.

## 7. Docs, end-to-end and acceptance

- [x] 7.1 (Track 3) Extend `live-fixtures/jira-e2e/` and the live-flow spec: after Sync now, Person A's late silent push on `PROJ-*` shows in Do today; Mark legit removes it and the Overview section shows it as Legit.

  Verify: `npm run test:live-flows` passes on a fresh database.
- [ ] 7.2 (Track 1) `docs/live-connectors.md`: `field_id`, the cursor clear, and the refresh job. `docs/demo.md`: each rule, what is ignored and why, the review actions, rule i and its gate, the hygiene rules, and the fixed status names.

  Verify: the rule table in the docs matches `specs/work/jira-hygiene` and `specs/platform/rules-thresholds`.
- [ ] 7.3 (Track 1) On `pulse_live`: run Sync now (mapping version 7 makes it a full read), and let the refresh run. Compare with the read-only audit, which is kept locally:
  - pushes, late and silent counts
  - missing timestamps after grace
  - To Do → Done, Reopened, QA send-back, Blocked/Waiting without a comment
  - WIP runs

  Check five items of each rule by hand in Jira.

  Verify: the counts and differences are explained in the PR description as aggregates only, with no names or keys.
