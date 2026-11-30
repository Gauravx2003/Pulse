# Proposal

## Why

Pulse can tell that an issue is slow, but not where it is slow. An issue that has been in review for four days looks the same as one the developer stopped working on. Issues in a Waiting status such as In QA are already exempt from Stale (`jira-open-issue-flags`), so they raise no signal at all. An issue In Review can still turn Stale, which blames the developer for a reviewer's delay.

The data to tell these cases apart is already stored. Every Jira status change is an `issue_events` transition holding the Jira status name, and Start Time (QA) is stored as the start of the issue's `qa` work interval (`jira-derived-hours`). Nothing reads these as phases yet.

## What Changes

- **Phase dwell time (calc).** For each issue, Pulse works out the working hours and working days spent in each phase, from its status transitions:
  - **Dev:** In Progress-like statuses. Blocked and Waiting time is left out and shown as its own grey bucket.
  - **Review:** statuses whose name contains "review".
  - **QA:** In QA. When Start Time (QA) is set, this is split into *Queue* (before Start Time (QA)) and *Active QA* (from it on).
- **Phase bottlenecks.** An open issue that has sat in its current review stint longer than `reviewWaitAlertDays` (default 2 working days) gets a **Review wait** flag. One that has sat in its current QA stint longer than `qaWaitAlertDays` (default 2) gets a **QA wait** flag.
- **Stale vs. bottleneck.** An In Review issue with a known review entry time is judged by Review wait, not Stale. In QA is already never Stale.
  - **BREAKING (behaviour):** live In Review issues no longer count toward Stale totals.
  - Seed issues have no review transitions, so the demo is unchanged.
- **Rules & thresholds.** The two thresholds are added to Staleness & capacity: integers from 1 to 10, default 2.
- **Issue drawer.** A Phase breakdown bar (Dev · Review · QA, plus Blocked when there is any) sits above Date & time verification.
- **Work items and Overview:**
  - a **Bottlenecked** filter chip on the live sprint and Open issues views
  - **Review wait** and **QA wait** signal badges
- **Team utilization.** A **Phase bottlenecks · <period>** card. It shows average Dev, Review and QA days per issue done in the period, and the issues stalled longest in review or QA right now.
- **Action Center.** One item per bottlenecked issue: Medium past the threshold, High past twice the threshold. Each item has **Open** (Issue drawer) and **Nudge**. Nudge is allowed for Review wait and QA wait issues. It goes to the assignee, the only person on the issue Pulse knows.

## Capabilities

### New Capabilities

- `work/phase-dwell`: phase classification of status history, dwell time per phase in working hours and days, the QA queue/active split, and the Review wait and QA wait bottleneck rule.

### Modified Capabilities

- `work/work-items`:
  - Stale no longer applies to an In Review issue with a known review entry
  - Bottlenecked filter chip and wait badges
  - Phase breakdown in the Issue drawer
  - Nudge allowed for bottlenecked issues
- `work/team-utilization`: Phase bottlenecks card for the live sprint and closed periods.
- `insight/action-center`: phase bottleneck triggers.
- `platform/rules-thresholds`: the `reviewWaitAlertDays` and `qaWaitAlertDays` rules.

## Impact

- **Track 2, calc:**
  - new `calc/work/PhaseDwell.java` (pure) and `calc/work/PhaseFormulas.java`, with descriptors `work.phaseDwell` and `work.phaseBottlenecks`
  - `Workload.flags` / `checks`
  - the `work.liveSprint`, `work.openIssues` and `work.issue` loaders
  - `RuleCatalogue`
  - `WorkThresholds`
- **Track 2, modules:**
  - `WorkService` filters
  - `NudgeService` (nudgeable flags)
  - new `PhaseBottleneckActionProvider`
  - Team view data
- **Track 2, frontend:**
  - `IssueDrawer.vue`
  - `WorkItemsView.vue`
  - `OverviewView.vue`
  - `TeamUtilizationView.vue`
  - `presentation.js`
  - the Action Center list
- **No migration and no connector change.** The calc reads `issue_events`, `issues_with_assignee` (`status`, `status_name`, `waiting`) and `issue_work_intervals` as they are.
- **Track 1:**
  - `docs/live-connectors.md`: how phases are read
  - acceptance on `pulse_live`, with anonymised results only
