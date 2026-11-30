# Tasks: Jira deadlines and flags on open issues

Coding rules are those of `pulse-v2-live-connectors` design decision 0: `JsonObject` only, SQL in repositories, nothing blocking the event loop, Allman braces.

**Order:**
- Groups 1 (Track 3) and 2 (Track 2) are independent and can land in either order. Neither needs a migration.
- Group 3 (Track 2 screen) follows group 2.
- Groups 4–5 run after all of them.
- Track 2 reviews the deadline rule (1.1); Track 3 reviews the open-issue rules (2.1).

## 1. Jira connector (Track 3)

- [x] 1.1 Deadline (design decision 1):
  - add the optional `targetEndField` to `configSchema`, with a proposal for a date or datetime field named "Target end"
  - set `due_on` from `duedate`, else Target end, else the phase End (QA End when Start Time (QA) is set, else Dev End), as the date in Asia/Kolkata
  - with none of these configured, `due_on` stays `duedate`

  Verify: `JiraConnectorTest` covers each scenario of `specs/admin/integrations-connectors` "Jira deadline" (planned Dev end, QA phase, Due date wins, no deadline) and the Target end proposal.
- [x] 1.2 Interval end (design decision 2): `ends_at` is the earlier of the End field and `resolutiondate`, and `end_source` is whichever won.

  Verify:
  - `JiraDerivedHoursTest` covers resolved before and after the planned End
  - the existing interval scenarios pass
- [x] 1.3 Fixtures: add to `live-fixtures/jira/` an open issue past its planned Dev End, one in QA phase with a future QA End, one with a Jira Due date, and one resolved before its planned End.

  Verify:
  - `JiraFixturesTest` passes, with no real name or email
  - `JiraShapeTest` passes

## 2. Open issues and triggers (Track 2)

- [x] 2.1 Add the rule `activityDays` (Staleness & capacity, integer 7–365, default 30) to `RuleCatalogue`, filled from defaults for older rule versions as `workday` is.

  Verify: `RulesRoutesTest` covers the default and the 3-day refusal.
- [x] 2.2 Add `work.openIssues {person}` (design decision 3):
  - the person's not-Done issues in any sprint or none
  - `lastActivity` (assignee) and `lastAnyActivity` (anyone)
  - flags with sprint progress 0
  - `dormant` over `activityDays`; a dormant issue drops Stale and keeps Overdue

  Verify: a calc test with no active sprint covers Stale, Overdue, Dormant, a holiday in the idle span, and Not started never set.
- [x] 2.3 Point the Action Center's stale trigger and per-person stale and overdue signals at `work.openIssues` inside the window (design decision 4).

  Verify:
  - a test with no active sprint raises the stale item for 3 stale issues and none for dormant ones
  - Discipline and the index are unchanged
  - the Action Center oracle and e2e tests pass unchanged on the seed; if not, apply the fallback of design decision 5 and record it here

## 3. Work items screen (Track 2)

- [x] 3.1 `GET /work/people/:id/work-items?view=open` and an **Open issues** view on Work items:
  - filters All / Overdue / Stale / Dormant with counts
  - search and sort as in the live list
  - not tied to the period picker

  Verify:
  - an e2e test with a stubbed person with no active sprint shows Stale, Overdue and Dormant rows and their counts
  - the live sprint and history views are unchanged
  - `npm run lint` is clean

## 4. End-to-end and docs

- [x] 4.1 (Track 3) Extend `live-fixtures/jira-e2e/` and `frontend/e2e/live-flows/jira.spec.js`: after Sync now, with no active sprint, Priya's open issue past its planned Dev End shows as Overdue in Open issues, and her Action Center row shows the stale item.

  Verify: `npm run test:live-flows` passes on a fresh database.

  Done as a separate flow: `jira.spec.js` needs Jira sprint 147 active on 26 Nov. So `jira-open-issues.spec.js` runs in a second project (`no-sprint`) of `playwright.live.config.js`, on its own fresh database, with today 10 Dec 2026, when no sprint is active. The fixture issue is PUL-211.
- [x] 4.2 (Track 1) `docs/live-connectors.md`: the `due_on` row (order and phase rule), `targetEndField`, and the interval end rule. `docs/demo.md`: what Overdue, Stale and Dormant mean for the live team, and where to change the activity window.

  Verify: the rows match 1.1, 1.2 and 2.2.

## 5. Acceptance on real data (Track 1)

- [ ] 5.1 On `pulse_live`, after deploying groups 1–3:
  - confirm or skip Target end and save
  - run a full Sync now (cursor cleared by the save, or once by hand)
  - record the counts: issues with a due date by source; open issues Overdue, Stale and Dormant; people with an Action Center stale item
  - check five Overdue issues by hand against their Jira End fields

  Verify: the counts and checks are in the PR description, with no real names.
- [ ] 5.2 Re-freeze the closed periods (as in `jira-derived-hours` 6.1). Re-check the hand calculation for the same three sprints with the new interval ends, and record the change in hours logged per sprint, anonymized.

  Verify: every recomputed value matches the hand calculation.
