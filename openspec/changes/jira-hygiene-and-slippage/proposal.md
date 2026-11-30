# Proposal

## Why

Managers learn that a deadline slipped from emails and by reading Jira history issue by issue. Pulse already holds the full Jira changelog for the live team, but it doesn't use it to show when work slipped or when Jira wasn't kept up to date.

A read-only audit of `pulse_live` (4 imported people, about 820 issues, Jan 2024 – Nov 2026) shows the problem is real and measurable:

- **End Time (Dev) slips.** It was moved later 233 times on 172 issues. 131 of those moves were made after the deadline had already passed, and 147 had no comment from the person who made the change that day.
- **Timestamps are missing.** About 11% of moves to In Progress had no Start Time (Dev); most of these were filled in within a day. About 12% of moves to Done had no End Time (Dev).
- **The workflow is skipped.** 57 issues went straight from To Do to Done, 32 were reopened, 23 were sent back from QA, and a few were moved to Blocked or Waiting without a comment.
- **Too much work in progress.** On 148 person-weekdays someone had 3 or more non-sub-task issues In Progress at once.

The audit also showed what makes a rule fair:

- Bulk cleanups (one person updating many issues within seconds) and one-year typo fixes must be ignored.
- Sub-tasks inflate the WIP count.
- A short grace period separates a late Start Time from one that was never set.

## What Changes

- **End-date slippage (rule 1).** Pulse reads every End Time (Dev) change from the Jira changelog. The field is matched by its configured id, for example `customfield_10201`. For each issue Pulse keeps:
  - `original_dev_end`, `push_count`, `days_pushed`
  - for each push, whether it was made after the previous deadline had passed (`is_late_push`)
  - for each push, whether the person who made it left no comment on the issue that day in IST (`is_silent_push`)

  A push of about one year (a typo fix) is ignored, and so is any change that is part of a bulk-cleanup burst: the same person updating 3 or more issues within 60 seconds.
- **Jira hygiene violations (rules 2–4):**
  - **Missing Start Time.** Moved to In Progress without Start Time (Dev), and still empty after a grace period of 1 working day.
  - **Missing End Time.** Moved to In QA or Done without End Time (Dev).
  - **To Do → Done.** Moved straight from To Do to Done.
  - **Reopened.** Moved out of Done or Resolved, in the changelog.
  - **QA send-back.** Moved from In QA to In Progress or To Do.
  - **Blocked/Waiting without a comment.** No comment within ±24 h of the move.
  - **Excessive WIP.** 3 or more non-sub-task issues In Progress on the same working day, counted once per run of consecutive days. Bulk-cleanup bursts are left out.
- **RM review instead of email hunting:**
  - Late and silent pushes show in **Action Center → Do today**. The other violations show there grouped per person.
  - A **Jira violations** section on the Employee Overview and the Discipline panel lists them.
  - The **Issue drawer** timeline shows `Original date → New date`, the number of pushes and the comment given as the reason.
  - On every item a manager can **Mark legit** with an optional note, which excuses it from Discipline and alerts. They can also **Keep flagged / Nudge**, which keeps it counting and can send the assignee a nudge.
- **Discipline.** A new adjustment, rule i "Jira hygiene", counts violations that are not excused within the hygiene window. It can be turned off with a rule toggle.
- **Rules & thresholds.** A new **Jira hygiene** group holds the thresholds: grace days, WIP limit, burst seconds and issue count, window, and the Discipline cut-offs.
- **Unchanged:**
  - seed data and oracle figures (the seed has no Jira changelog)
  - the existing stale/overdue flags and their triggers
  - the performance index formula, other than through Discipline

## Capabilities

### New Capabilities

- `work/jira-hygiene`: detecting end-date slippage and hygiene violations from the Jira changelog, what is ignored and why, how each item is attributed to a person, the Jira violations views and the Mark legit / Keep flagged review.

### Modified Capabilities

- `admin/integrations-connectors`: Jira custom-field changelog items get their field id, resolved from the field catalogue at sync, so End and Start Time (Dev) are matched by the configured field.
- `insight/action-center`: Do today items for late or silent pushes and for other unreviewed violations, with the review actions on the item.
- `work/work-items`: the Issue drawer shows the slippage history and the issue's violations, and Nudge also works on a flagged violation.
- `culture/culture-values`: Discipline gets rule i, Jira hygiene.
- `platform/rules-thresholds`: the Jira hygiene rule group.

## Impact

- **Track 3 (connector):**
  - the sync reads `/rest/api/2/field` once per run, and `JiraMapper` stores the resolved field id on `issue_events`; this needs a migration
  - mapping version 7 makes the next run a full read, which back-fills the field id
  - Jira fixtures use `PROJ-*` keys
- **Track 2 (calc, work and UI):**
  - a new migration for `issue_slippage` and `jira_violations`
  - a refresh service and a job in the work module
  - the `work.jiraHygiene` formula, Discipline rule i, a `RuleCatalogue` group, and a new action provider with inline actions
  - review and nudge endpoints
  - the Jira violations card on Overview and the Discipline panel, the drawer timeline, and inline actions in `ActionCenterView`
- **Track 1:**
  - `docs/live-connectors.md` and `docs/demo.md`
  - acceptance on `pulse_live`, compared with the audit counts; these stay local and are anonymized in PR text
- **Privacy:** no real names or `MOTADATA-*` keys in specs, fixtures or tests. Use Person A–D and `PROJ-*`.
