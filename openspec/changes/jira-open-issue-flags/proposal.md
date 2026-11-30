# Proposal

## Why

For the live Jira team, Pulse shows no Overdue or Stale issues.

- **There is no due date.** Jira's Due date is set on 15 of about 10,700 issues. The team's deadline is the planned End Time (Dev) / End Time (QA): on the last edit, 84% of Dev and 88% of QA End values were typed ahead of time, most by more than a day.
- **There is no active sprint.** Flags are worked out only for the active sprint, and this team rarely starts sprints in Jira: the last dated sprint ended on 4 Oct 2026. 728 issues are open, 221 of them touched in the last 14 days, and none is in an active sprint.

The same measurement also shows a fault in the hours of `jira-derived-hours`. That change ends a work interval at the End field, which is usually the *planned* end. An issue resolved before its planned End therefore keeps counting hours until the planned date.

## What Changes

- **Deadline from Jira (B).** The connector sets an issue's due date from the first of these that is set:
  1. Jira's Due date
  2. a configured "Target end" field
  3. the planned End of the phase the issue is in: End Time (QA) once QA has started, else End Time (Dev)

  An open issue past its due date is flagged Overdue.
- **Flags outside a sprint (C).** Overdue and Stale are evaluated on every open issue of a person, not only on the active sprint's issues:
  - Work items gets an **Open issues** view that does not depend on a period.
  - The Action Center's stale trigger and per-person signals count these issues.
  - A new rule, the **activity window** (default 30 days), leaves out issues with no activity for that long. They show as **Dormant** in the Open issues view instead of raising alerts.
- **Hours end at the real finish.** A work interval ends at whichever comes first: its End field, or the issue's resolution time when it is resolved.
- **Unchanged:**
  - "Not started" stays a sprint signal, since it needs sprint progress
  - Discipline and the performance index keep reading the active sprint only
  - seed data and oracle figures

## Capabilities

### New Capabilities

None.

### Modified Capabilities

- `admin/integrations-connectors`: the Jira deadline (due date sources, phase rule, Target end field discovery), and a work interval ending at the earlier of its End and the resolution.
- `work/work-items`: an Open issues view with Overdue, Stale and Dormant, independent of the active sprint.
- `insight/action-center`: stale and overdue counts from open issues inside the activity window, with or without an active sprint.
- `platform/rules-thresholds`: the activity window rule.

## Impact

- **Track 3:**
  - `JiraMapper` / `JiraConnector`: `due_on`, `targetEndField` with its proposal, and interval ends
  - Jira fixtures, connector tests, the live-flow e2e
- **Track 2:**
  - `calc/work`: open-issue loader and flags; Action Center triggers and signals
  - `RuleCatalogue` (activity window)
  - Work items API and screen (Open issues view)
- **Track 1:**
  - `docs/live-connectors.md` and `docs/demo.md`
  - acceptance on `pulse_live`: due dates, flag counts, and a re-check of the `jira-derived-hours` 6.1 hours
- **No migration needed.** `issues.due_on` already exists. Rows get their due dates and corrected interval ends on the next full read.
- **Hours drop.** Hours logged go down for issues resolved before their planned End. Closed periods need a re-freeze on `pulse_live`, as in jira-derived-hours 6.1.
