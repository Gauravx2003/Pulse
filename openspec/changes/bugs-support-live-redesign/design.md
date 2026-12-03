# Design

## Context

- **What exists today (from the earlier live-bugs work, mapping version 11):**
  - `JiraMapper.bug()` writes `bugs` rows with raw Jira usernames in `assignee_account_id` / `fixed_by_account_id`, plus `self_assigned`, `reopen_count`, `caused_by_key` and `html_url`.
  - V390 adds those columns and the `bugs_with_people` view, re-creates `bugs_current` and backfills from `issues` / `issue_events`. V391 adds `assigned`. Both are applied on `pulse_live` and must not be edited.
- **Data observed in `pulse_live`:**
  - 1,464 Bugs: 1,258 Done, 157 Aborted, 265 `prod`-labelled, 56 reopened, 172 with an assignee self-assignment, 3 with an "is caused by" link.
  - 57 Supports: 45 Done, 10 Waiting, 2 In Progress; 47 have a `|` in the summary.
  - Jira's `resolution` is always "Done" here, so non-fix closure shows up as the **Aborted** status.
  - Support priorities are null or Highest.
- **Pulse's own decisions** live in `bug_work` / `ticket_work`, and `*_current` views apply them over the synced rows. `IngestService` upserts by (source, external_id) into any table with source, external_id and synced_at, so `support_tickets` qualifies already.
- **Calc:**
  - `work.bugStats` / `work.bugHistory` (`BugStats`) feed Bugs & support, the culture inputs and the appraisal evidence.
  - `work.extraDetected` (`EffortFormulas`) detects the support and proactive-fix items.
  - `CultureScore` treats a null raw value as not applicable and re-normalizes.
  - The Quality pillar comes from the seeded `pillars` table.
- **Waiting:** V297 already gives `issues.waiting` for the connector's Waiting statuses (default In QA, Waiting, Blocked), and every stale check skips waiting issues.

## Goals / Non-Goals

**Goals:**
- One meaning of "bug resolved", "self-picked" and "support hours", used by Bugs & support, culture, Effort, Quality and Team utilization.
- Additive schema: no column dropped and no row deleted, and V390/V391 stay untouched.
- Live and seed rows go through the same views and formulas.

**Non-Goals:**
- Deleting the attribution columns, `bug_disputes` or `blame_person_id`.
- A performance index for live people without seeded Delivery, OKR or Growth.
- The `Defect` issue type.
- CSAT from a support desk.

## Decisions

1. **Migration V392 in `work/migrations`.**
   - It must run after V390/V391 and after V190 on a Phase 1 database (the x90–x99 rule), so it takes the next free number. The "V392–V399 reserved" note in `ConnectorsModule` moves to V393–V399.
   - **`bugs` columns:**
     - `resolution text`
     - `fixed boolean NOT NULL DEFAULT false`: resolved with a fix
     - `self_picked boolean NOT NULL DEFAULT false`
   - **`support_tickets` columns:** `person_account_id text`, `assigned_by text`, `html_url text`, `self_picked boolean NOT NULL DEFAULT false`, `sprint_planned boolean NOT NULL DEFAULT false` (in the person's sprint at its start).
   - **Views:**
     - `bugs_with_people` and `bugs_current` are re-created with `fixed` and `self_picked`, appended last for CREATE OR REPLACE.
     - `fixed_by_id` stays null unless the bug is fixed.
     - `proactive` becomes `coalesce(w.proactive, b.self_picked)`, which keeps every existing reader correct: Pulse Pick up still writes `bug_work.proactive = true`.
   - **Support views:** a new `support_tickets_with_people` resolves `person_account_id` through `external_accounts`, like V390, and `support_tickets_current` reads from it.
   - **Seeds:** seeded bugs get `fixed = (status = 'Resolved' AND fixed_by_id IS NOT NULL)` and `self_picked = proactive`, so the demo keeps its meaning.
   - *Alternative rejected:* overloading `self_assigned` / `proactive`. They already mean something else in applied V390 rows, and overloading would make the backfill ambiguous.

2. **Self-picked in the mapper.**
   - The rule: a history entry authored by user U with an assignee item `from = null, to = U`, on a bug that is fixed with U as the fixer.
   - For support tickets, a reporter who created the ticket assigned to themselves also counts.
   - The existing `selfAssigned` is kept, because V390 rows use it.
   - Non-fix detection is a constant list: status Aborted, or the resolution names Cannot Reproduce, Duplicate, Won't Fix, Won't Do, Not a Bug, Rejected and Incomplete, compared case-insensitively.
   - `FIELDS` gains `resolution`; `MAPPING_VERSION` becomes 12, which triggers a full read.

3. **Customer parsing.**
   - The customer is the text before the first `|`, trimmed. It is null when that text is blank, longer than 60 characters, or matches the generic pattern `^(support( call)?|(client|customer) calls?\b.*)$`, ignoring case.
   - A stop-list is enough for the prefixes we saw ("Support", "Support call", "Client call during …", "Customer calls in …").
   - *Alternative rejected:* a configurable customer field. There is no such field in this Jira.

4. **Support hours are computed at read time.**
   - The stored `support_tickets.hours` is Jira's `timespent` hours, or null.
   - A new formula, `work.supportTickets {person}`, returns the person's tickets. Tickets with no hours get them from `WorkloadFormulas.intervalHoursByIssue`, the same weighted intervals Effort and utilization use, joined to the issue by key.
   - `BugStats`, `BugService` and the Effort support item read this formula, so the hours are the same everywhere.
   - *Alternative rejected:* storing interval hours at sync time. They depend on rules and the calendar, and would go stale.

5. **Extra support ticket and dedupe.**
   - **When a ticket earns the item:** it was resolved in the period and is either self-picked (taken from the queue in Pulse; a Jira ticket never is, see V393), or not `sprint_planned`.
   - **What "sprint_planned" means:** the ticket was in a sprint at that sprint's start and already assigned to the person. The mapper works this out from the Sprint and assignee changelog. The backfill uses the `sprint_change` and `assignee_change` events.
   - **No double credit:** the mid-sprint and took-over detections skip `issue_type = 'Support'`. The took-over detection also skips assignee changes from empty to the actor (a pick, not a takeover) on Bug issues.
   - **Item keys:** detection keys stay `support:<key>:<person>` and `proactivefix:<key>:<person>`, so items already created are not duplicated.

6. **BugStats reshaped.**
   - `of()` returns:
     - `open` (assigned to the person, not resolved), `high`
     - `resolved` (fixed by them in the quarter), `prod` (of those resolved), `reopened` (resolved with reopen_count > 0)
     - `selfPicked`, `sup`, `supM`, `supH`, `csat`, `supResolved`
     - `fixedQ` / `fixedNoReopen` for culture
   - `periodRow()` returns `created`, `high`, `prod`, `resolved`, `selfPicked`, `tickets` and `hours` for bugs assigned to or fixed by the people.
   - **Which date counts:** "Created" uses reported_on, "Resolved" uses resolved_on, and tickets use opened_on.
   - **No bug counted twice:** an open bug counts for its current assignee only, and a fixed bug for its fixer only.

7. **Quality pillar.**
   - A new formula, `work.qualityPillar {person, period}`, returns `{score, personal:{rate, of, band}, team:{rate, of, band}}`, or null when the team has no non-seed bugs in the quarter.
   - `core.pillars` uses it when it is not null and keeps the seeded value otherwise.
   - A new rule, `quality`, holds `reopenBands [3,7,12,20]` and `escapeBands [5,10,20,30]`, both lower-is-better and editable in Rules.
   - The team is the manager's direct reports plus the person, from `reporting_lines`. A person with no manager uses the people who report to them, or themselves.
   - *Alternative rejected:* team = everyone on the board. Pulse already scopes teams by manager everywhere.

8. **API and UI.**
   - **Routes:** `GET /bugs/team` and `GET /bugs/people/:id` keep their paths with new payloads. `POST /items/:key/pick-up`, `/items/:key/resolve`, `/tickets/:key/take` and `/tickets/:key/resolve` stay. `/items/:key/dispute`, `/disputes/:id/decide` and `/items/:key/take` are removed, so they return 404.
   - **Pick up:** allowed only on an open bug with no assignee, whether from Pulse or the tool. It writes `bug_work.proactive = true`.
   - **Mark resolved:** allowed for the bug's current assignee.
   - **Frontend:** `BugsView.vue` is rewritten for the layout in the spec, and `DisputeModal.vue` is deleted.
   - **Action Center:** `BugActionProvider` drops `DISPUTES`, and the high-severity query uses `assignee_id` in the team or null.

9. **Culture.**
   - `open_bugs_own_code` is always `raw(null)` with the note "No code attribution".
   - `bugs_fixed_without_reopening` comes from `fixedQ` / `fixedNoReopen` (quarter) instead of the sprint `doneBugs` facts, which counted Aborted bugs and depended on sprints this team rarely starts. Its source label becomes "Jira · quarter".
   - `others_bugs_fixed_proactively` keeps its key, for stored inputs and snapshots, but is renamed "Self-picked bug fixes" and fed `selfPicked`.

## Risks / Trade-offs

- [Demo oracle figures change: seed culture, Bugs & support and Quality] → Seeded people keep their seeded Quality, because the team has no non-seed bugs. The oracle tests for bug and culture figures are updated deliberately, and each changed expectation is listed in the task notes.
- [Removing routes breaks old clients] → The UI is the only client, and it ships in the same change. `contract.test` is updated.
- [The customer stop-list misses a new generic prefix] → The customer is display-only. The pattern lives in one constant with a test.
- [`sprint_planned` is false for a team that rarely uses sprints, so every resolved ticket earns 1 pt] → That matches the intent ("taken beyond sprint work"). Every item still needs manager confirmation, and monthly caps apply.
- [The full re-read after the mapping-version bump takes about 30 min on `pulse_live`] → The backfill fills both tables right away, so the UI is correct before the read finishes.

## Migration Plan

1. Deploy: V392 adds the columns and views and backfills `bugs` (`fixed`, `self_picked`, `resolution`) and `support_tickets` from `issues` + `issue_events`.
2. The next Jira sync, a full read because of mapping version 12, rewrites the rows with the connector's values.
3. Rollback: redeploy the previous build. V392's columns and views are additive, and the old code ignores them, except `support_tickets` rows, which the old UI shows as ordinary tickets.

## Open Questions

- Should the `Defect` issue type (280 issues) be treated as a Bug later? This can be added to `isBug` without changing the specs' shape.
