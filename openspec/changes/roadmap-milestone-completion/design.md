# Design

## Context

The road map module (`backend/modules/roadmap/`) already has:

- **Routes**:
  - `GET /roadmap/people/:personId`
  - `POST /people/:personId/milestones`, for the person or their manager
  - `POST /milestones/:id/confirm`, MANAGE (team.view or all.view)
  - `PUT` and `DELETE /people/:personId/skills`, MANAGE
- **Schema** (V220):
  - `milestones` already carries `stage` (`done`/`now`/`next`), `progress_pct`, `note`, `status` (`proposed`/`confirmed`) and `version`.
  - `promotion_targets` already exists, with one row per person, but nothing writes to it.
- **Service** (`RoadmapService`):
  - `manages(user, personId)` is true when the user holds team.view or all.view, can see the person, and isn't the person.
  - `refuseSelf(...)` enforces separation of duties.
  - Every write is audited.
  - `changed()` drops the cached readiness results.
- **Notifications**: `NotificationService.notify(tx, notice)` delivers inside the caller's transaction and skips recipients who are inactive or not allowed to see `aboutPersonId`. Builders live in `NotificationTriggers`; `PulseRepository.managerOf` already resolves the current direct manager from `reporting_lines`.
- **Frontend**: `RoadmapView.vue` shows the timeline, Add milestone, Confirm, a read-only skills table and the readiness card. It reads `?person=` from the route.

## Goals / Non-Goals

**Goals:**

- Every write lives in the existing roadmap service and repository. Each one:
  - runs in one transaction with its audit event and notification;
  - checks the version, so a stale write gets a 409.
- Notifications reach the right person through the existing service and its privacy checks.
- Forms reuse the existing modal and form components.

**Non-Goals:**

- Notifications for skill ratings. These are frequent, small edits; the person sees the matrix.
- Reordering milestones, editing a milestone's title or "when", deleting milestones.
- Slack or e-mail copies beyond what the notification service already does.
- Linking milestones to Jira issues (`linked_issues` stays read-only).
- Computing the cross-team epic criterion from Jira. It stays a key the manager records.

## Decisions

### 1. The Done request lives on the milestone row (V221)

The migration is `backend/modules/roadmap/migrations/V221__roadmap_milestone_completion.sql`. It adds nullable columns to `milestones`:

- `done_requested_by` (uuid → users), `done_requested_at`, `done_request_note`
- `sent_back_by`, `sent_back_at`, `sent_back_reason`
- `completed_by`, `completed_at`

It also adds these constraints and indexes:

- CHECK: a request exists only while `status = 'confirmed'` and `stage <> 'done'`.
- CHECK: `completed_*` are set exactly when `stage = 'done'`.
- A partial index `milestones_done_requested_idx ON milestones (person_id) WHERE done_requested_at IS NOT NULL`, for the Action center.

Why not a separate requests table: there is at most one open request per milestone, and history is already in the audit log, as with confirm. A table would add joins with no new behaviour.

- **Number:** module range, next free after V220. The roadmap tables don't read live-connector tables, so they don't need the x89–x99 range.
- **Existing rows:** only the new columns are added, all nullable. The one backfill is for rows already at `stage = 'done'`, which today come only from seed data: they get `completed_at = updated_at` and `completed_by = confirmed_by` before the completion check is added. That lets the check validate on existing data.

### 2. Routes

All routes are mounted in `RoadmapRoutes` on the existing sub-router. Every body is a JsonObject and every handler calls the service and replies with `ctx.json`. Failures go through `ctx.fail` and the central FailureHandler.

| Route | Who | Body | Effect |
|---|---|---|---|
| `PATCH /milestones/:id` | VIEW (the service checks the person or `manages`) | `{version, stage?: now\|next, progressPct?: 0-100, note?: ≤40 chars}` | Updates a confirmed milestone that isn't done. The person may send only `stage: now` and `progressPct`. |
| `POST /milestones/:id/request-done` | VIEW (the service checks that the caller is the person) | `{version, note?: ≤500 chars}` | Sets `done_requested_*`, clears `sent_back_*`, and notifies the manager. |
| `POST /milestones/:id/complete` | MANAGE, plus `refuseSelf(COMPLETE_ACTION)` | `{version}` | Sets stage done and progress 100, sets `completed_*`, clears the request, and notifies the person. Works with or without a pending request. |
| `POST /milestones/:id/send-back` | MANAGE, plus `refuseSelf` | `{version, reason: ≥10 chars}` | Requires a pending request. Clears it, sets `sent_back_*`, and notifies the person. |
| `PUT /people/:personId/promotion-target` | MANAGE, plus `refuseSelf(TARGET_ACTION)` | `{version?, targetLevel: L1-L5, targetTitle, targetOn: YYYY-MM, crossTeamEpicKey?: [A-Z][A-Z0-9]+-\d+}` | Upserts on `person_id` and stores `target_on` as the first day of the month. `version` is required when a row exists, and a mismatch returns 409. Notifies the person. |
| `DELETE /people/:personId/promotion-target` | MANAGE, plus `refuseSelf` | none | Idempotent, like DELETE skills. |

Error codes follow the existing contract:

- `invalid_field` with `.field(...)` for bad input (400);
- `not_found` (404);
- `stale_version` (409);
- `not_confirmed`, `already_done`, `no_request` (422).

`GET /people/:personId` adds, per milestone: `doneRequest {byName, at, note}`, `sentBack {byName, at, reason}`, `completedAt` and `completedByName`. It also adds `promotionTarget {level, title, on, epicKey, version}`, and `can.update`, `can.requestDone`, `can.complete` and `can.setTarget`.

Alternatives considered:

- **Overloading `PATCH` with `stage: done`.** Rejected: Done has different authority (manager only), a notification, and the request lifecycle. A separate verb keeps each permission check in one place.
- **Letting the person mark Done themselves.** Rejected: the milestone was agreed in a 1:1, so closing it needs the same agreement.

### 3. A milestone the manager adds is created confirmed

`RoadmapRepository.propose` gains a `confirmed` flag. When `manages(user, personId)` is true, the row is inserted with `status = 'confirmed'`, `confirmed_by = proposed_by = user` and `confirmed_at = now()`. It writes the audit event `roadmap.milestone.confirmed` along with `proposed`, and no Confirm item appears.

When an employee proposes, nothing changes from today.

Why: the manager is the confirming party, so asking them to confirm their own entry is a needless click. The person is told through the "added" notification and can raise it in the 1:1. Separation of duties is unaffected, because it is about the subject's own road map, which a manager can't propose on as a manager.

### 4. Notifications

`NotificationTriggers` gains these kinds and builders. Each builder returns `notice(...)`; texts are built from names, titles and levels only; the link is `/roadmap?person=<personId>&milestone=<id>`.

| Kind | Builder | Recipient | Text |
|---|---|---|---|
| `roadmap.milestone_proposed` | `milestoneProposed(managerUserId, personId, personName, title, milestoneId)` | direct manager, `about(personId, DOMAIN_PERSON)` | "<name> proposed a milestone: <title> — confirm it" |
| `roadmap.milestone_added` | `milestoneAdded(personUserId, managerName, title, …)` | person | "<manager> added a milestone to your road map: <title>" |
| `roadmap.milestone_confirmed` | `milestoneConfirmed(personUserId, managerName, title, …)` | person | "<manager> confirmed your milestone: <title>" |
| `roadmap.done_requested` | `milestoneDoneRequested(managerUserId, personId, personName, title, …)` | direct manager, about person | "<name> asks to mark a milestone done: <title>" |
| `roadmap.milestone_done` | `milestoneDone(personUserId, managerName, title, …)` | person | "Milestone done: <title>" |
| `roadmap.milestone_sent_back` | `milestoneSentBack(personUserId, managerName, title, …)` | person | "<manager> sent back your milestone: <title> — see the reason on your road map" |
| `roadmap.promotion_target_set` | `promotionTargetSet(personUserId, level, title, LocalDate on)` | person | "Promotion target set: L3 · Senior Engineer · Apr 2027" |

- **Recipients.**
  - The manager is the current direct manager: a new `RoadmapRepository.managerOf(personId)` selects the open `reporting_lines` row joined on `people.user_id`, the same query as `PulseRepository.managerOf`.
  - The person is `people.user_id`.
  - Before a notice is built, the recipient is skipped when it is null or equals the acting user.
  - If someone other than the direct manager decides (for example an all.view holder), the person is still notified, and the direct manager isn't.
- **Title length.** A title is trimmed to 120 characters with an ellipsis, so every text stays under `NotificationService.MAX_TEXT` (300).
- **What stays out.** Notes and reasons never enter the text (privacy rule, and length).
- **Delivery.** Notify runs inside the write's transaction (`ctx.notifications().notify(tx, …)`), as `ProgressService` does, so a rolled-back write sends nothing.
- **Frontend.** `RoadmapView` reads `?milestone=` and scrolls to and highlights that milestone.

### 5. Action center

`MilestoneActionProvider` also lists milestones with `done_requested_at IS NOT NULL` from a new repository method, `doneRequested(scope)`, under the key `roadmap.milestone-done-requested`:

- severity Medium, "Done requested: <title> (<when>)", action "Review";
- the target is the road map with `id` set to the milestone;
- the viewer's own milestones are skipped, as today.

The item clears as soon as the request is decided, because the query no longer returns it.

### 6. Frontend

All of this lives in `frontend/src/modules/roadmap/` and follows `AddMilestoneModal.vue`, the Pl components and `can()`.

- **Milestone rows**, with actions driven by the server's `can.*` flags, never by the role:
  - **Manager:** Update (stage, progress, note), Mark done, and, on a pending request, Confirm done or Send back (reason required, 10 characters minimum, with a live counter).
  - **Person:** Update progress and Request done (optional note).
  - **Status:** a "Done requested · <date>" badge with the note; a "Sent back" callout with the reason, shown to both until the next request; Done rows show "Completed <date> by <name>".
- **Skills card:**
  - Rate skill opens a modal: a skill name, then a 0–5 current level and a 1–5 needed level, each a segmented control showing the level guide labels.
  - Each row has Edit (prefilled; renaming an existing skill is out of scope) and Remove (confirm dialog).
  - The gap updates from the response.
- **Readiness card:**
  - "Set target" when there is none, otherwise "Edit" and "Clear".
  - The modal has a level select L1–L5, a title, a month input and an optional epic key with inline format validation.
- **Conflicts:** a 409 on any write reloads the road map and shows "This changed since you opened it. Review and try again."

## Risks / Trade-offs

- **[Changing manager-added milestones to confirmed changes existing behaviour]** → It is visible only on new milestones, existing rows keep their status, and the spec delta records it.
- **[The direct manager in `reporting_lines` differs from the user who holds scope]** (for example, a skip-level manager with all.view) → Notifications go to the direct manager, the Action center goes to everyone with scope, and the deciding user is recorded in the audit log.
- **[A person without a user account]** (`people.user_id` null) → The person's notifications are skipped, and the write still succeeds.
- **[Notification spam from progress updates]** → `PATCH` doesn't notify; only agreement and completion events do.
- **[A stale form submit]** → Every write carries `version`, and a 409 reloads the screen.

## Migration Plan

1. V221 adds the nullable columns, backfills `completed_at` for seeded done rows, then adds and validates the checks. It is safe on a live database, because `milestones` is small.
2. Roll back by deploying the previous jar. The new columns are ignored by the old code, and V221 needs no down migration.

## Vert.x & Java Coding Standards

Every handler, service and repository task follows the standards in `openspec/changes/pulse-v1-baseline/design.md` (Decision 1). For this change that means:

- **Placement.** No new verticle: the routes mount on the roadmap sub-router.
- **Data access.**
  - SQL lives only in `RoadmapRepository`, with parameterized `Tuple` queries through the shared `SqlExecutor`/BaseRepository helpers.
  - Writes run in `ctx.sql().inTransaction(tx -> …)`, which composes the repository write, the audit event and the notification with `.compose(...)`.
- **Data shapes.** Only `JsonObject` and `JsonArray` pass between layers; there are no DTOs.
- **Concurrency.** Nothing blocks the event loop.
- **Errors.** `ApiException` and the central FailureHandler give the 400/403/404/409/422 contract.
- **Style.** Allman braces, with blank lines between logical blocks.

## Open Questions

- Should the target month allow past dates? Default: refuse a month more than 1 month in the past (`invalid_field`). This can be relaxed later without changing the approach.

## Implementation notes

What changed from the decisions above during the build:

- **V221 completion check is one-way.** `milestones_completed_chk` is `stage = 'done' OR (completed_by IS NULL AND completed_at IS NULL)`, not "set exactly when done". Seed files run after every migration, so on a fresh database S220's done rows arrive with no `completed_*` and a two-way check would reject them. The service always sets `completed_*` when it completes a milestone. The backfill for existing done rows is unchanged.
- **Notification texts and builder signatures.** Every builder also takes `personId`, for the link. Two texts drop the manager's name: `milestoneAdded` is "New milestone on your road map: <title>" and `milestoneSentBack` is "Milestone sent back: <title>". `milestoneDone` and `milestoneSentBack` take no manager name. The kinds, recipients, links and 120-character title trim are as designed.
- **Validation limits added.** These limits weren't in the design:
  - A send-back reason is 10–500 characters.
  - A target title is 1–120 characters.
  - A status note can't be blank.
  - `PATCH` with no stage, progress or note is 400 `invalid_field` (field `stage`).
  - A person who sends `stage: next` or a note gets 403 `no_access`. The person may send only `stage: now` and `progressPct`.
- **Promotion-target versions.** Once a target exists, a missing or wrong `version` is 409 `stale_version`, not 400. A `version` sent when no target exists (for example, it was cleared meanwhile) is also 409. `promotionTarget.on` is returned as `YYYY-MM`. "No more than one month in the past" means the earliest accepted month is last month, by the calc clock (this settles the Open Question above).
- **Clearing a target that isn't there** returns 204 and writes no audit event.
- **Shared service helper.** `update`, `requestDone`, `complete` and `sendBack` share `onMilestone`. It runs the scope check, locks the row in a transaction (404 when it isn't visible), checks the version, then runs the write. `complete` and `send-back` both use `COMPLETE_ACTION` for `refuseSelf`. Setting and clearing a target both use `TARGET_ACTION`.
- **Test support for PATCH.** `TestApi.patch` was added, and `RoleMatrix` and `ContractMatrixTest` now accept `PATCH` lines. `contract.test` covers the six new routes. On `PATCH`/`request-done` every role gets 400 for a bad body, because the person-or-manager check is in the service.
- **Frontend rules module and tests.** The rules for which actions show and the form checks are in `frontend/src/modules/roadmap/presentation.js`. The frontend has no unit-test runner (`npm run test` doesn't exist), so task 6.4's tests are pure-function tests plus screen tests against a mocked API at the end of `frontend/e2e/roadmap.spec.js`, run by Playwright. `AddMilestoneModal` shows "Milestone added" when the server returns the milestone confirmed.
