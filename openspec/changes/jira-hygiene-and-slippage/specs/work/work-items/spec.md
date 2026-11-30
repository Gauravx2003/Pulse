# Spec Delta

## ADDED Requirements

### Requirement: Slippage in the Issue drawer
For a Jira issue with End Time (Dev) history, the Issue drawer SHALL show:
- the original End Time (Dev) and the current one
- the number of pushes and the total days pushed
- in the timeline, each push as `Original date → New date`, marked late, silent or ignored, with the modifier's comment of that day as its reason

It SHALL also list the issue's violations with their review state, and the review actions for permitted users.

#### Scenario: Pushed twice
- **WHEN** a manager opens PROJ-12, whose End Time (Dev) went 10 Mar → 17 Mar → 24 Mar
- **THEN** the drawer shows original 10 Mar, current 24 Mar, 2 pushes, 14 days, and both pushes in the timeline

### Requirement: Nudge on a Jira violation
The system SHALL let a permitted user nudge the assignee about a violation or push they keep flagged, even when the issue is not stale. The message SHALL name the rule, the same rate limits SHALL apply as for stale nudges, and the nudge SHALL be recorded.

#### Scenario: Keep flagged with nudge
- **WHEN** a manager keeps a silent push flagged with Nudge selected
- **THEN** the assignee receives a nudge asking for the reason, and a second nudge on that issue the same day is refused
