# Proposal

## Why

A road map milestone can be proposed and confirmed, but nobody can finish one. No API or screen moves a milestone to In progress or Done, sets its progress, rates a skill from the screen, or sets the promotion target. Readiness therefore always shows "No target", and a timeline never shows anything done. Nobody is told about road map changes either: the propose flow carries a `TODO(5.3)` for the manager notification that the spec already promises, and the employee learns nothing when their manager adds or confirms a milestone.

## What Changes

- **Milestone completion.**
  - On a confirmed milestone that isn't done, the person can **request Done** and add an optional note.
  - The request stays pending until their direct manager does one of two things:
    - **confirms Done**: the stage becomes Done, progress becomes 100% and the time is recorded;
    - **sends it back** with a reason of at least 10 characters. The reason shows on the milestone, and the person can request again.
  - A manager can also **mark a milestone Done directly**, with no request.
  - Separation of duties: nobody completes a milestone on their own road map.
- **Milestone progress.** On a confirmed milestone, the manager can set the stage (Up next or In progress), the progress (0–100%) and the status note ("On track", "At risk" and so on). The person can set progress and move their milestone to In progress, but only the manager can mark it Done.
- **A manager's milestone is agreed when added.** The manager is the one who would confirm it, so it is stored as Confirmed, not Proposed. The person is notified that it was added. An employee's proposal still waits for the manager to confirm it.
- **Skills matrix form.** Managers get Rate skill, Edit and Remove on the Skills card. These use the existing `PUT` and `DELETE /roadmap/people/:personId/skills` routes; no new API.
- **Promotion target.**
  - New `PUT` and `DELETE /roadmap/people/:personId/promotion-target` routes, for managers only and excluding their own road map. They carry the target level (L1–L5), the title, the target month and an optional cross-team epic key.
  - A Set target / Edit / Clear form on the Readiness card.
- **Notifications** through the platform notification service:
  - the direct manager is notified when the person proposes a milestone or requests Done (this resolves the `TODO(5.3)` in the roadmap service);
  - the person is notified when a milestone is added to their road map by the manager, confirmed, marked Done or sent back, and when their promotion target is set.
- **Action center.** Managers get a "Done requested" item, with a Review action, beside the existing "Milestone proposed" item.

No breaking API changes. Existing routes keep their contracts. The only behaviour change is that a milestone the manager adds is created as Confirmed.

## Capabilities

### New Capabilities

None.

### Modified Capabilities

- `growth/roadmap`:
  - the Milestones requirement changes: a manager's milestone is agreed when added, and the person is notified when it is confirmed;
  - added: milestone progress, the Done request and its decision, the skills form and promotion target setting;
  - the Permissions requirement covers the new actions.
- `platform/notifications`: Notification triggers gains the road map triggers.

## Impact

- **Backend**, all in `backend/modules/roadmap/`:
  - `RoadmapRoutes`, `RoadmapService`, `RoadmapRepository`, `MilestoneActionProvider`;
  - new migration `V221__roadmap_milestone_completion.sql`, which adds the done-request, send-back and completion columns to `milestones`.
- **Backend**, in `backend/src/main/java/com/pulse/platform/notify/`: `NotificationTriggers` gains the road map builders and kinds.
- **Calc**: none. Readiness already reads `promotion_targets`, and the roadmap service already drops the cached results through `changed()`.
- **Frontend**, in `frontend/src/modules/roadmap/`:
  - `RoadmapView.vue`;
  - new modals: milestone update, request Done, decide Done, rate skill, promotion target;
  - `roadmap.spec.js`.
- **Tests**:
  - `RoadmapRoutesTest` and `NotificationTriggersTest`;
  - a new e2e spec for the road map flows.
- **Audit**: new events `roadmap.milestone.updated`, `.done_requested`, `.completed`, `.sent_back`, and `roadmap.promotion_target.set` and `.cleared`.
