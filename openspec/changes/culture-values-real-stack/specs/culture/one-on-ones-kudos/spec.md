# Spec Delta

## MODIFIED Requirements

### Requirement: Kudos
A user holding oneonone SHALL give kudos to a person for a value with text, MAY send it to Slack or Teams, SHALL be unable to give kudos to themselves, and kudos SHALL appear in a feed as evidence, not score. Kudos SHALL be given only in Pulse; messages in Slack or Teams SHALL NOT be ingested as kudos.

#### Scenario: Self kudos
- **WHEN** a user selects themselves as recipient
- **THEN** the form refuses

#### Scenario: Only in-app kudos count
- **WHEN** a person received 2 kudos in Pulse this quarter
- **THEN** the kudos part of "Cross-component work & kudos" counts 2, whatever was posted in Slack
