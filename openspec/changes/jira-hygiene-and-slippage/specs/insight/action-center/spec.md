# Spec Delta

## ADDED Requirements

### Requirement: Jira hygiene triggers
The system SHALL raise, for each report, inside the hygiene window:
- one item per unreviewed late or silent End Time (Dev) push: High when the push is both late and silent, else Medium. The text names the issue, `Original date → New date`, the push number, and whether it was late or silent.
- one Low item per report counting their other unreviewed violations, opening that person's Jira violations section

Ignored items and items marked legit or kept flagged SHALL raise nothing.

#### Scenario: Late and silent push
- **WHEN** a report pushed an End Time (Dev) after it had passed and left no comment that day
- **THEN** a High item appears for their manager

#### Scenario: Reviewed push
- **WHEN** the manager marks that push legit or keeps it flagged
- **THEN** the item leaves Do today

#### Scenario: Grouped violations
- **WHEN** a report has 2 unreviewed Missing Start Time violations and 1 Reopened violation in the window
- **THEN** one Low item reads "3 Jira hygiene violations to review"

### Requirement: Review actions on Do today items
Each Jira push item in Do today SHALL carry, besides its main action that opens the Issue drawer, the review actions Mark legit (with an optional note) and Keep flagged / Nudge. These SHALL apply the review in place, without leaving the page. Other items SHALL keep their single action.

#### Scenario: Review in place
- **WHEN** a manager clicks Mark legit on a push item and confirms
- **THEN** the item disappears from Do today and a success toast shows
