# Tasks

Every task that adds a handler, service or repository follows the Vert.x & Java Coding Standards in `design.md` ("Vert.x & Java Coding Standards", from `openspec/changes/pulse-v1-baseline/design.md` Decision 1). Backend DB tests run with `DB_PASSWORD=pulse_secret_dev PULSE_REQUIRE_DB=true mvn -o test`, or they skip.

## 1. Schema

- [x] 1.1 Add `backend/modules/roadmap/migrations/V221__roadmap_milestone_completion.sql` (design decision 1).
  - Columns: `done_requested_by/at/note`, `sent_back_by/at/reason`, `completed_by/at`.
  - Backfill `completed_at` and `completed_by` on rows that are already at `stage = 'done'`.
  - Two checks: a request is allowed only on a confirmed milestone that isn't done; `completed_*` are set exactly when the stage is done.
  - The partial index `milestones_done_requested_idx`.
  - Verify: the backend starts on a fresh database and on a copy holding V220 seed data; `\d milestones` shows the columns and constraints.

## 2. Notification triggers

- [x] 2.1 In `NotificationTriggers`, add the seven `roadmap.*` kinds and builders from design decision 4, and update the trigger table in the class Javadoc.
  - Manager notices carry `aboutPersonId` with `DOMAIN_PERSON`.
  - Titles are trimmed to 120 characters.
  - Links are `/roadmap?person=…&milestone=…`.
  - Verify: `NotificationTriggersTest` covers each builder's text, link and kind; a 300-character title yields text within `MAX_TEXT`; `checkText` accepts every text.

## 3. Repository

- [x] 3.1 Add the following to `RoadmapRepository`:
  - `managerOf(personId)` (the open `reporting_lines` manager user) and `userOf(personId)`;
  - `update(id, stage, progressPct, note, expectedVersion)`, `requestDone`, `complete`, `sendBack`;
  - `doneRequested(scope)`;
  - `target(scope, personId)`, `setTarget(...)` (upsert on `person_id`, version check) and `clearTarget(personId)`.

  Every version-checked write returns null on a version mismatch. `MILESTONE_SELECT` adds the request, sent-back and completed fields, with names joined from `users`. `propose` gains a `confirmed` flag (design decision 3). Verify: these compile and are covered through the route tests in 4.5.

## 4. Service and routes

- [x] 4.1 `RoadmapService.propose`:
  - When the caller `manages` the person, insert the milestone as confirmed and audit both `proposed` and `confirmed`.
  - Notify the person with `milestoneAdded`, or the direct manager with `milestoneProposed` when the person proposes.
  - Remove the `TODO(5.3)`.
  - `confirm` notifies the person with `milestoneConfirmed`.
  - All of it in the same transaction; skip the recipient when it is null or is the actor.
- [x] 4.2 Add `update`, `requestDone`, `complete` and `sendBack` (design decision 2), with these checks:
  - the person or manager check, and `refuseSelf` for `complete` and `send-back`;
  - error codes `not_confirmed`, `already_done` and `no_request` (422), and `stale_version` (409);
  - field validation: progress 0–100, note ≤40, request note ≤500, reason ≥10.

  Each one writes its audit event (`roadmap.milestone.updated/done_requested/completed/sent_back`), sends its notification and calls `changed()`.
- [x] 4.3 Add `setTarget` and `clearTarget`, with these checks:
  - level L1–L5, a non-blank title, `targetOn` as `YYYY-MM` and no more than one month in the past;
  - an epic key matching `[A-Z][A-Z0-9]+-\d+`;
  - `refuseSelf`, and a version check when a target exists.

  Audit `roadmap.promotion_target.set` or `.cleared`. `setTarget` notifies the person with `promotionTargetSet`, and both call `changed()`. `GET /people/:personId` returns `promotionTarget` and the new `can.*` flags.
- [x] 4.4 Mount `PATCH /milestones/:id`, `POST /milestones/:id/request-done`, `/complete`, `/send-back`, and `PUT` and `DELETE /people/:personId/promotion-target` in `RoadmapRoutes`, with their VIEW or MANAGE guards. Update `backend/modules/roadmap/contract.test` if the module has one.
- [x] 4.5 Extend `RoadmapRoutesTest` (DB) to cover:
  - an employee's proposal notifies the manager;
  - a manager-added milestone is created confirmed and notifies the person;
  - the full request → send back (short reason refused) → request → confirm cycle, with a notification row for each step;
  - Mark done directly; a request on a proposed milestone returns 422; a stale version returns 409;
  - a peer gets 403 and a manager on their own road map is refused;
  - the person can't send `stage: done` or `complete`;
  - set, change (stale version gives 409) and clear the promotion target, with readiness reflecting it;
  - an invalid level or epic key returns 400.

  Verify: run the DB tests with the command at the top of this file; they pass.

## 5. Action center

- [x] 5.1 Make `MilestoneActionProvider` also emit `roadmap.milestone-done-requested` items (Medium, "Done requested: <title> (<when>)", Review), skipping the viewer's own milestones. Verify: a provider test shows the item while a request is pending and not after it is decided.

## 6. Frontend

- [x] 6.1 In `RoadmapView.vue`, add the milestone actions driven by the server's `can.*` flags:
  - Update (`MilestoneUpdateModal.vue`), Request done (`RequestDoneModal.vue`), Mark done, and Confirm done or Send back (`DecideDoneModal.vue`, with a 10-character minimum and a live counter);
  - the "Done requested" badge with its note, the "Sent back" callout with its reason, and "Completed <date> by <name>";
  - `?milestone=` scrolls to and highlights that milestone;
  - a 409 reloads the road map with a notice.
- [x] 6.2 On the Skills card, add Rate skill, Edit and Remove (`RateSkillModal.vue` with 0–5 and 1–5 segmented levels, and a confirm dialog on Remove), using the existing `PUT` and `DELETE` skills API.
- [x] 6.3 On the Readiness card, add Set target, Edit and Clear (`PromotionTargetModal.vue`: an L1–L5 select, a title, a month input, and an optional epic key validated inline).
- [x] 6.4 Update `roadmap.spec.js` unit tests for the action visibility per `can` flags and the form validation (reason length, progress range, epic key). Verify: `npm run test`, `npm run lint` and `npm run build` pass.
- [x] 6.5 Add `frontend/e2e/roadmap.spec.js`, with anonymized fixture people:
  - the manager adds a milestone, it shows Confirmed, and the employee's notification bell shows it;
  - the employee requests Done and the manager's bell and Action center show it;
  - the manager sends it back, the reason shows, the employee requests again and the manager confirms, and it shows Done at 100%;
  - the manager rates a skill and the gap shows; the manager sets a target and Readiness shows it;
  - the Employee doesn't see Mark done, Rate skill or Set target.

  Verify: the Playwright spec passes against the e2e backend.

## 7. Spec and docs

- [x] 7.1 Add an "Implementation notes" section to `design.md` covering anything that changed during the build. Verify: `openspec validate roadmap-milestone-completion` passes.
- [ ] 7.2 Manual check on a local backend (restart with `scripts/live.sh --build`). As a manager:
  1. Add a milestone for a report, update it to In progress at 40%, and set a promotion target.
  2. Sign in as the report, check the notifications, and request Done.
  3. Sign in as the manager, check the notification and the Action center item, send the request back, then confirm it after the report requests again.

## Workflow follow-up

- After implementation and review, sync the delta specs into `openspec/specs/growth/roadmap/spec.md` and `openspec/specs/platform/notifications/spec.md`, and archive the change.
