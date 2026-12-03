# Design

## Context

- **What the connector stores today.**
  - Every Jira changelog item becomes an `issue_events` row with `kind` (`transition`, `field_change`, `comment`, …), the display name in `field`, raw `from_value` / `to_value`, and the author (`actor_account_id`).
  - Status values are the raw Jira status names.
  - End Time (Dev) values are text such as `10/Mar/26 11:00 PM`.
  - Jira Server changelog items carry no field id: only `field` (the display name for custom fields), `fieldtype`, `from`/`fromString` and `to`/`toString` (checked on the recorded fixtures). The `/rest/api/2/field` catalogue maps names to ids, for example End Time (Dev) = `customfield_10201`; it is read only by Test connection today.
  - `issue_work_intervals` holds the *current* Start/End values; they come from the configured `devStartField` / `devEndField` ids (`jira-derived-hours`).
  - Comments are `issue_events` with `kind = 'comment'`. Assignee history is `assignee_change` (V294).
- **How people are matched.** Through `external_accounts` (tool `jira`). `issues.assignee_id` is not set for live rows; issues are matched by `assignee_account_id`.
- **Discipline.**
  - `Discipline.metrics` applies rules b–h to `work.disciplineInputs`, which is built from `discipline_inputs` and `daily_updates`.
  - Live people have neither, so their Discipline is "no data" (3.0).
  - There is a manager override in `discipline_overrides`.
- **Action Center.**
  - Each `ActionProvider` returns `ActionItems.item(...)` with a single `button` and `target`.
  - `NudgeService` only nudges stale or not-started issues, with rate limits of one per issue and sender per day.
- **Jobs.** `SchedulerVerticle` runs as one instance, runs the live hourly poll and nightly reconcile, and receives `WebhookRoutes.SYNC_REQUESTED`.
- **The audit numbers behind the defaults** are in proposal.md (Why); the figures are aggregates from `pulse_live`.

## Goals / Non-Goals

**Goals:**
- One place that decides what counts as a violation, so the Action Center, Discipline, Overview and the drawer can never disagree.
- Reviews survive re-detection, so re-syncing never undoes a manager's Mark legit.
- No noise from bulk cleanups, typo fixes or sub-tasks. Every ignored item stays visible with its reason.

**Non-Goals:**
- Dev/QA End Time (QA) slippage, and the other End-like fields (`End Date (QA)`, `End DateTime`, …). The design leaves room to add them as more fields to watch.
- Writing anything back to Jira (comments, field fixes). The connector stays read-only.
- Giving Discipline to people with no Discipline data. Rule i adjusts an existing score and does not create one; see decision 7.
- Configurable status names. They are fixed to the team's workflow names (decision 3).

## Decisions

### 0. Coding standards

The coding standards are those of `pulse-v2-live-connectors` design decision 0 and `openspec/config.yaml`:
- `JsonObject` / `JsonArray` only, with no DTOs
- SQL only in `BaseRepository` subclasses
- formulas registered as `Formula` descriptors through a `FormulaModule` in `CalcService`
- nothing blocking the event loop: the detection pass runs in `executeBlocking`
- `ctx.fail` through the central FailureHandler
- Allman braces

### 1. Keep the changelog field id (Track 3)

- **Change.** `issue_events` gets a nullable `field_id` column (V291). Each sync run reads `/rest/api/2/field` once, before the first search page.
- **How the id is resolved.** For a changelog item whose `fieldtype` is `custom`, `JiraMapper` looks up the item's `field` name among the catalogue's custom fields and stores the id. System items (`fieldtype` `jira`) and names that are missing or not unique in the catalogue stay null.
- **When the catalogue can't be read.** The sync goes on without ids and logs a warning; it never fails for this.
- **How a field is recognised.** A configured field is matched when `field_id` equals the configured id. Rows without a `field_id` fall back to the display name (`End Time (Dev)`, `Start Time (Dev)`).
- **Back-fill.** The connector's mapping version goes from 6 to 7, so the next run is a full read and fills `field_id` on stored rows; nobody has to clear the cursor.
- **Why.** The configured id is the key the admin chose, and lookups by id don't depend on the label. Detection also stays correct before the back-fill.
- **Known limit: renames.** Jira keeps the name a field had when each change was made. After a rename, older items no longer match the catalogue, so they keep a null id and fall back to the display-name match.
- **Alternatives rejected:**
  - Copying a changelog `fieldId`: Jira Server doesn't send one.
  - Matching only by display name: it ignores the configured id.
- **Alternative rejected:** parsing slippage inside the connector. Bursts need events across issues and people, and the grace period needs today's date. Both belong in a pass over stored events, not per search hit.

### 2. Detection is a stored pass, reviews are stored state (Track 2)

**New tables:** one migration with the next free version in the work module's range, checked when the change is applied.

- **`issue_slippage`** (`issue_id` PK):
  - `original_dev_end`, `current_dev_end`
  - `push_count`, `days_pushed`, `late_push_count`, `silent_push_count`, `ignored_push_count`
  - `last_push_at`, `refreshed_at`

  This is the per-issue summary asked for, read by the drawer and the section.
- **`jira_violations`**:
  - `id`
  - `rule`, one of `end_push`, `start_missing`, `end_missing`, `todo_done`, `reopened`, `qa_send_back`, `blocked_no_comment`, `wip_excess`
  - `occurrence_key`, unique
  - `issue_id` (null for WIP)
  - `person_id`, `actor_account_id`
  - `occurred_at`, `day`
  - `detail` as jsonb. For a push: `{from, to, days, late, silent, pushNo, comment}`. For WIP: `{firstDay, lastDay, peak, keys}`.
  - `ignored_reason`, one of `typo`, `burst`, or null
  - `review_status`, one of `open`, `legit`, `flagged`; plus `review_note`, `reviewed_by`, `reviewed_at`
  - `detected` (bool), `version`, `refreshed_at`

  Every push becomes an `end_push` row, with or without a comment (late and silent are its detail); a justified one is marked legit. Every push, including ignored ones, is still counted in `issue_slippage`, and the drawer reads the push list from `issue_events`.
- **Occurrence key.**
  - For changelog-based rules it is `rule:eventExternalId`.
  - For WIP it is `wip_excess:personId:firstDay`.
  - Upserts use this key, so the review columns are never overwritten.
- **Repositories.**
  - `HygieneRepository` holds the SQL. It reads team events and writes both tables in one `inTransaction`.
  - The pure detection runs in `JiraHygiene` (`calc/work`): JSON in, JSON out, unit-testable without a database.
- **Why a stored pass and not a pure formula.**
  - Reviews need a stable row to attach to.
  - Bursts and WIP span many issues.
  - The user asked for stored slippage fields.
  - The formula layer (decision 5) then reads small tables, so Overview, the Action Center and Discipline stay cheap.
- **Alternative rejected:** computing everything on every request in a formula, with reviews keyed by a hash. It costs about 10k events per person on every Action Center load, and a review would be orphaned when the hash inputs change.

### 3. Rule details (Track 2, `JiraHygiene`)

- **Time zone.** All days and comparisons use Asia/Kolkata. End Time values are parsed with `dd/MMM/yy h:mm a`; a value that fails to parse is ignored for that event and logged.
- **Push.**
  - A push is a new value later than the *latest value ever promised* on the issue (the high-water mark). Clearing a value and setting it again is one push. A pull-in followed by a move back within the promised date is a re-plan, not a push. Ignored pushes (typo, burst) never raise the mark.
  - `late`: `occurred_at` is after the promised date, unless that date was already in the past when it was entered.
  - `silent`: the modifier wrote no comment on that issue on the same IST day.
  - `days`: the calendar days between the promised and the new date.
  - Changed after review on live data: one issue was pulled in to a date already past and pushed out again 3 minutes later. It raised a High "late, silent push" although its deadline had moved earlier.
  - `original_dev_end`: the creation value (the `from_value` of the first change, if set), else the first value set.
- **Ignored.**
  - **Typo:** a gap of 360–370 days.
  - **Burst:** sort changes (transitions and End/Start Time changes) per actor by time. Inside any window of `burstSeconds`, if the actor touched at least `burstIssues` distinct issues, every change in that window is in a burst.
- **Value of a field at a move.** The last changelog value at or before the move. If no change came before the move, the `from_value` of the first change after it; else, with no changes at all, the current `issue_work_intervals` value. This is the rule the audit used, and it handles values set at creation, which have no changelog row.
- **Missing Start Time.**
  - A move into In Progress from a different status, with no value at the move.
  - The field must still be empty after `startGraceDays` working days (`WorkingDays` with the person's holidays).
  - Until the grace ends, nothing is raised.
- **Missing End Time.** A move into In QA or Done from any status other than Aborted, with no value at the move. There is no grace.
- **Statuses.** Fixed to the team's workflow names: `To Do`, `In Progress`, `In QA`, `Done`, `Resolved`, `Reopened`, `Blocked`, `Waiting`, `Aborted`. They sit as constants in `JiraHygiene` and are documented in the runbook.
- **Reopened vs QA send-back.**
  - Reopened is Done/Resolved → anything except Done/Resolved/Aborted, or → Reopened.
  - QA send-back is In QA → In Progress / To Do.
  - The two rules never overlap.
- **Blocked without comment.** A move into Blocked or Waiting with no comment by anyone within ±24 h.
- **WIP.**
  - Build the In Progress stays from transitions. A stay ends at the next transition, or today if there is none.
  - Drop sub-tasks, and stays entered by a burst move.
  - Count issues per person per working day. Runs of consecutive working days at or above `wipLimit` form one row with its peak.
- **Attribution.** The assignee at `occurred_at` from `assignee_change` history, else the current assignee. Only accounts linked to a person are kept.

### 4. When the pass runs (Track 2)

- **Job.** `work.jira-hygiene-refresh` is a `JobSpec` of the work module, cron `20 * * * *`, so it falls after the hourly poll at :05.
- **After a sync.** `SchedulerVerticle` also runs it after each successful live Jira sync: Sync now, a webhook-triggered sync and the nightly reconcile.
- **No overlap.** `JobRunner`'s no-overlap rule keeps it single.
- **Scope.** Every issue with a linked assignee: about 820 issues and about 10k events today.
- **Steps:**
  1. read the events
  2. detect, in `executeBlocking`
  3. in one transaction: replace `issue_slippage`, upsert `jira_violations` by key, delete open rows that were not detected, and set `detected = false` on reviewed ones
  4. publish the topic `work.hygiene`
- **Why hourly.** The grace period and WIP runs close with time, not with syncs.

### 5. Formula `work.jiraHygiene {person}` (Track 2)

- **What it returns.** `{window, counts: {rule: {open, flagged, legit, ignored}}, unexcused, items, slippage: {issues, pushes, late, silent}}`.
- **What it reads.** Rows that are detected and inside `hygiene.windowDays`. `unexcused` = open + flagged, with no ignore reason.
- **Registration.** A `Formula.of` descriptor in a new `HygieneFormulas` module, with topics `work.hygiene`, `CalcService.PEOPLE` and the rules topic.
- **Readers.** Overview, the Discipline panel, the Action Center provider and Discipline rule i, so they cannot disagree.

### 6. Review and nudge (Track 2)

- **Review endpoint.** `POST /work/jira-violations/:id/review` with `{decision: legit|flagged, note?, nudge?, version}`.
  - **Who:** a manager of the violation's person (reporting line) or an all.view holder.
  - **Refusals:** the person themselves gets 403; a stale version gets 409 (optimistic `version` as elsewhere); a note over 500 characters gets 422.
  - **Effects, in one transaction:** update the row, write audit event `work.jira-violation.reviewed` with before/after, and publish `work.hygiene`.
  - **Nudge:** `nudge: true` with `flagged` calls `NudgeService` with a reason `jira_violation`. Its stale-only check is bypassed for this reason, and the same rate limits apply. A rate-limited nudge does not roll back the review; the response carries `nudge: {sent: false, retryAfter}`.
- **Read endpoint.** `GET /work/people/:id/jira-violations?rule=&state=` serves the section. It uses the same visibility as Work items.
- **The issue drawer payload** gains `slippage` and `violations`.

### 7. Discipline rule i (Track 2)

- **Input.** `DisciplineFormulas.inputs` reads `work.jiraHygiene` optionally and adds `jira: {unexcused}`.
- **Adjustment.** `Discipline.metrics` adds `adjustment("i", "Jira hygiene", n + " unexcused", −0.25 | −0.5)` using the minor and major cut-offs. It is gated by `hygiene.inDiscipline`, the same way `attInCulture` gates rule h. The existing floor and the "never more than 1 below base" cap still apply.
- **People with no Discipline data.**
  - **The behaviour.** Discipline stays "no data" (3.0) for them; the violations show only in the section and the Action Center.
  - **The effect on live data.** On `pulse_live` today, rule i changes no score until daily updates or Discipline inputs exist for the live team.
  - **Why.** Building a Discipline score out of Jira data alone would make up a base band. Rule a needs daily-update compliance, which these people don't have.
  - **This is the decision to confirm in review.**
- **Why an adjustment and not rules c/d/f.** Those come from `discipline_inputs`, which is a reported number. Mixing a measured count into them would change the meaning of the seeded figures and the oracle.

### 8. Action Center items (Track 2)

- **Provider.** A new `JiraHygieneActionProvider` (work module) reads `work.jiraHygiene` for each visible report.
- **Push items.**
  - One item per unreviewed late or silent push: High if both late and silent, else Medium.
  - **Key:** `work.jira-push:<violationId>`.
  - **Main button:** opens the drawer (`target {module: work, tab: items, personId, id: issueKey}`).
- **Grouped item.** One Low item per person for the remaining unreviewed violations, which opens Overview → Jira violations.
- **Inline actions.** `ActionItems.item` gets an optional `actions` array: `[{id: "legit", label: "Mark legit", review: violationId, version}, {id: "flagged", label: "Keep flagged / Nudge", ...}]`.
  - `ActionCenterView` renders these as extra buttons that open a small confirm dialog: a note for legit, a nudge checkbox for flagged.
  - The dialog calls the review endpoint, then drops the item.
  - Items without `actions` render as before, so other providers are unchanged.

### 9. Screens (Track 2)

- **`JiraViolationsCard.vue`** (work module), used on `OverviewView` and inside `DisciplinePanel`.
  - Filter chips by rule and state with counts, and a list of rows: rule badge, issue link (opens the drawer), date, the detail line and the state.
  - Pushes show `Original → New · push n · late/silent · "comment"`.
  - The review buttons show only when the API marks the row `canReview`.
- **Issue drawer.** A slippage block (original, current, pushes, days). Each End Time (Dev) change in the timeline is badged late, silent or ignored. The issue's violations are listed with their review buttons.

### 10. Fixtures and privacy

- New Jira fixtures under `live-fixtures/jira-hygiene/` (their own folder, so `jira/`'s counts don't change) use `PROJ-*` keys and Person A–D. They cover: a late silent push, a push with a comment, a year typo, a 4-issue burst, start filled within grace, start never filled, Done without End, To Do → Done, Reopened, QA send-back, Waiting with no comment, and a 3-day WIP run with sub-tasks.
- `JiraFixturesTest` already rejects real names.
- Task 1.2 adds a guard test that fails if the live Jira project key appears in the fixtures or the tests.

## Risks / Trade-offs

- **[A field id is missing on old rows until the full read, or after a field rename]** → fall back to the display name (decision 1); mapping version 7 forces the full read.
- **[One extra request per sync run]** → `/rest/api/2/field` is read once per run, not per page.
- **[Status names are hard-coded]** → another team's workflow with different names finds fewer violations, never false ones. Configurable names are a later change.
- **[Attribution by assignee history]** → issues without assignee history fall back to the current assignee, a known limitation from the audit. It shows in the section's help text.
- **[Flooding on first deploy]** → the window (30 days) bounds Do today. Pushes before the window are visible in the section but raise no alerts.
- **[Rule i is invisible on live data]** → see decision 7. The section and the Action Center still work. This is the main point for review.
- **[Bursts hide a real bad habit]** → ignored items stay listed with the reason "bulk update", so a manager can still see them.
- **[Comment as reason]** → comment text is shown as Jira gave it; it may be long, so it is truncated in lists and shown in full in the drawer. Comments are already stored in `issue_events.to_value`.

## Migration Plan

1. **Deploy.**
   - The migration adds `issue_events.field_id`, `issue_slippage` and `jira_violations`. Nothing is back-filled by SQL.
   - Rule versions without the hygiene group read the defaults (as `activityDays` did).
2. **Refill and recompute.** Run Sync now: mapping version 7 makes it a full read. The refresh job runs after it.
3. **Rollback.**
   - Turn off `hygiene.inDiscipline` to stop the Discipline effect.
   - To remove the feature, drop the provider registration. The tables can stay; nothing else reads them.
