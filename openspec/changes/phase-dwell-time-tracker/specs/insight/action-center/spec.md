# Spec Delta

## ADDED Requirements

### Requirement: Phase bottleneck triggers
For each open issue of a report flagged Review wait or QA wait, the system SHALL raise one Do today item:
- **Medium** past the threshold, **High** past twice the threshold.
- The item text SHALL name the issue, the phase and the working days waited.
- Its main action **Open** SHALL open the Issue drawer, and it SHALL offer **Nudge** when nudges are enabled.
- These items SHALL NOT count toward the stale-issues trigger.

#### Scenario: Review wait item
- **WHEN** an issue of Person A has been in review for 3 working days and `reviewWaitAlertDays` is 2
- **THEN** a Medium item reads "PROJ-12 waiting in review · 3.0 working days", with Open and Nudge

#### Scenario: Long QA wait
- **WHEN** an issue of Person B has been In QA for 4.5 working days and `qaWaitAlertDays` is 2
- **THEN** the item is High

#### Scenario: Nudges off
- **WHEN** the Slack nudges rule is off
- **THEN** the item offers Open only
