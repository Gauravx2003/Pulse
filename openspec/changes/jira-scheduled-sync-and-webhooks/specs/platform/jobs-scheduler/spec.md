# Spec Delta

## MODIFIED Requirements

### Requirement: Scheduled jobs
The system SHALL run these jobs in-process: hourly live poll, nightly live reconcile, daily stale-signal refresh, Friday weekly-pulse prompt, Monday weekly digest, month-end attendance reminder, expiring-token check and raw-event retention purge. Each module MAY register jobs through its descriptor.

#### Scenario: Friday pulse
- **WHEN** it is Friday at the configured time
- **THEN** every active Employee without an answer for the week gets a weekly-pulse prompt

#### Scenario: Hourly live poll
- **WHEN** the hourly live poll runs with Jira connected in Webhooks + hourly mode
- **THEN** one incremental sync of Jira runs and the job's run record lists Jira with its outcome and counts

#### Scenario: Nightly live reconcile
- **WHEN** the nightly live reconcile runs with Jira connected
- **THEN** one full re-read of Jira runs and the job's run record lists Jira with its outcome and counts

## ADDED Requirements

### Requirement: Webhook-requested syncs run in the scheduler
The system SHALL run every sync that a webhook requests in the single scheduler instance, whichever HTTP instance received the webhook. A webhook-requested sync SHALL NOT run in the request handler.

#### Scenario: Several HTTP instances
- **WHEN** two HTTP instances each receive a Jira webhook event within the debounce window
- **THEN** exactly one sync of Jira runs, started by the scheduler
