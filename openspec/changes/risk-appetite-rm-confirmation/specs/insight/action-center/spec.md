# Spec Delta

## ADDED Requirements

### Requirement: Risk Appetite candidates to confirm
For a holder of effort.confirm, Do today SHALL show one Medium item per pending Risk Appetite candidate of their reports, naming the person, the signal and the issue or pull request, with in-place Confirm and Reject. Its main button SHALL open the issue in Jira, or the pull request in TFS, in a new tab. A decision made there SHALL take the item out of Do today. These candidates SHALL NOT also be counted in the "waiting for your confirmation" extra-mile item.

#### Scenario: Confirm in place
- **WHEN** a manager clicks Confirm on a Risk Appetite candidate in Do today
- **THEN** the candidate is confirmed, the item leaves Do today and the person's Risk Appetite counts it

#### Scenario: Reject in place
- **WHEN** a manager clicks Reject on a Risk Appetite candidate in Do today
- **THEN** the candidate is rejected, the item leaves Do today and it never counts

#### Scenario: Open in Jira
- **WHEN** a manager clicks Open in Jira on a Risk Appetite candidate whose ref is a synced Jira issue
- **THEN** the issue opens in Jira in a new tab, and the manager stays on the Action Center

#### Scenario: Not counted twice
- **WHEN** a manager's reports have 2 pending mid-sprint items and 1 pending Risk Appetite candidate
- **THEN** Do today shows "2 done items waiting for your confirmation" and one separate Risk Appetite item

#### Scenario: No permission
- **WHEN** a user without effort.confirm opens the Action Center
- **THEN** no Risk Appetite candidate item is shown
