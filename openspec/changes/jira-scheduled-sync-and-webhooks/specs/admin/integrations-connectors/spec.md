# Spec Delta

## MODIFIED Requirements

### Requirement: Sync now
The system SHALL run Sync now for GitHub and Jira by calling the connector's `fetchChanges(since)` and writing through `IngestService`, SHALL write a sync log entry with the tool, counts, outcome and trigger (`manual`, `hourly`, `nightly` or `webhook`), and SHALL invalidate the calculation cache so every screen shows the new figures. A live sync runs through Sync now, the scheduled live sync jobs or a Jira webhook event.

#### Scenario: Live Sync now
- **WHEN** an Admin clicks Sync now on GitHub
- **THEN** the connector fetches from GitHub, a sync log entry with trigger `manual` shows its counts, the tile shows "synced just now" and the next read of calculated figures reflects the new rows

#### Scenario: Tool unreachable
- **WHEN** the tool times out or answers 429 or 5xx during a sync
- **THEN** the sync stops, rows already written stay, the tile shows "Sync failed" with the code and a Fix action, and the failure is logged

### Requirement: Simulated sync for seeded tools
The system SHALL let an Admin choose a sync mode per tool in Settings (Webhooks + hourly, Hourly poll only, Nightly only) as a stored setting, and SHALL run Sync now for a seeded tool as a simulation that re-derives aggregates from seeded data, updates "synced N min ago" and writes a sync log entry. For a seeded tool the sync mode stays a stored setting only: no scheduled job and no webhook syncs it.

#### Scenario: Seeded Sync now
- **WHEN** an Admin clicks Sync now on Slack
- **THEN** a sync log entry is written with counts and no network call is made

#### Scenario: Seeded tool not scheduled
- **WHEN** the hourly live poll runs and Slack's sync mode is Webhooks + hourly
- **THEN** no sync of Slack runs and no sync log entry is written for it

## ADDED Requirements

### Requirement: Sync mode applies to live tools
The system SHALL apply the stored sync mode of a connected live tool. With Webhooks + hourly it SHALL accept that tool's webhooks and include it in the hourly poll. With Hourly poll only it SHALL include it in the hourly poll and ignore its webhooks. With Nightly only it SHALL include it in neither. Every connected live tool SHALL be in the nightly reconcile.

#### Scenario: Hourly poll only
- **WHEN** Jira's sync mode is Hourly poll only and a valid Jira webhook event arrives
- **THEN** the event is acknowledged and recorded as ignored, and no sync starts because of it

#### Scenario: Nightly only
- **WHEN** Jira's sync mode is Nightly only
- **THEN** the hourly poll skips Jira and the nightly reconcile still syncs it

### Requirement: Scheduled live sync
The system SHALL run, for each connected live tool in scope, an incremental sync every hour from the stored cursor, and a full re-read every night that reads every record the connector's configured scope covers. Both SHALL write through the same path as Sync now, keep rows already written when they fail, and move the cursor only on success.

#### Scenario: Hourly poll picks up changes
- **WHEN** a Jira issue changes and no webhook reaches Pulse
- **THEN** the next hourly poll ingests the change and writes a sync log entry with trigger `hourly`

#### Scenario: Nightly reconcile
- **WHEN** the nightly reconcile runs for Jira
- **THEN** every issue in the configured projects is read again regardless of the cursor, no duplicate rows are created, and a sync log entry with trigger `nightly` is written

#### Scenario: Not connected
- **WHEN** a scheduled sync is due for a live tool with no stored credentials
- **THEN** no request is sent and no sync log entry is written for that tool

### Requirement: Automatic syncs never overlap
The system SHALL NOT start a scheduled or webhook sync of a tool while another sync of the same tool is running. The skipped sync SHALL be recorded in the job run, SHALL NOT be queued, and SHALL NOT mark the tool as failed.

#### Scenario: Hourly poll meets a running Sync now
- **WHEN** the hourly poll is due for Jira while an Admin's Sync now of Jira is running
- **THEN** the poll skips Jira, the job run records it as skipped, and the tile keeps the outcome of the running sync

### Requirement: Scheduled sync failures surface once
A scheduled or webhook sync that fails SHALL put the tool in "Sync failed · code" with a Fix action and a High Action center item, as a failed Sync now does. It SHALL NOT also raise a failed-job item for the same failure.

#### Scenario: Hourly poll gets 401
- **WHEN** the hourly poll of Jira answers 401
- **THEN** the Jira tile shows "Sync failed · 401" with Fix, one High Action center item is shown for it, and the hourly poll job run itself succeeds with Jira's outcome recorded as failed

### Requirement: Automatic sync switch
The system SHALL provide a deployment setting that turns off every automatic live sync (hourly poll, nightly reconcile and webhook-triggered syncs) while Sync now keeps working. The setting SHALL be on by default.

#### Scenario: Frozen demo
- **WHEN** automatic live sync is switched off and a Jira webhook event arrives
- **THEN** the event is acknowledged and recorded as ignored, the scheduled jobs run without syncing any tool, and Sync now still syncs Jira

### Requirement: Jira webhook receiver
The system SHALL accept Jira Server webhook events at a public per-tool URL without a session. An authentic event for a tool in Webhooks + hourly mode SHALL request a sync of that tool. Requests that arrive within a short debounce window SHALL cause a single sync, with trigger `webhook`. The event payload SHALL NOT be written as data; the sync reads from Jira through the connector.

#### Scenario: Issue updated
- **WHEN** Jira sends an authentic `jira:issue_updated` event and Jira is in Webhooks + hourly mode
- **THEN** Pulse answers 2xx, and a sync with trigger `webhook` runs within the debounce window and ingests the change

#### Scenario: Burst of events
- **WHEN** Jira sends 20 authentic events within the debounce window
- **THEN** exactly one sync of Jira starts for them

#### Scenario: Tool without webhooks
- **WHEN** a request arrives at the webhook URL of a tool whose connector does not accept webhooks
- **THEN** Pulse answers 404 and nothing is recorded

### Requirement: Webhook authenticity
The system SHALL verify every webhook request against that tool's webhook secret, generated by Pulse and stored encrypted. It SHALL verify the HMAC-SHA256 signature when the request carries one, and SHALL otherwise require the secret token in the URL. Comparisons SHALL take constant time. A request that fails verification SHALL be refused with 401, never logged with its body, and never trigger a sync.

#### Scenario: Wrong token
- **WHEN** a request arrives at the Jira webhook URL with a wrong token and no signature
- **THEN** Pulse answers 401, records no event and starts no sync

#### Scenario: Bad signature
- **WHEN** a request carries an `X-Hub-Signature` that does not match its body
- **THEN** Pulse answers 401 even if the URL token is right

#### Scenario: Secret regenerated
- **WHEN** an Admin regenerates the Jira webhook secret
- **THEN** requests that use the old token or signature are refused from then on, and the change is in the credential activity log

### Requirement: Idempotent webhook events
The system SHALL record each authentic webhook event once by tool and event id, together with its event type, received time and handling (`queued`, `ignored` or `duplicate`). It SHALL acknowledge a repeated event id with 2xx without requesting another sync. It SHALL NOT store the payload body.

#### Scenario: Jira retries a delivery
- **WHEN** Jira delivers the same event twice
- **THEN** both deliveries get 2xx, only one event row exists, and the second does not request a sync

### Requirement: Webhook request limits
The system SHALL rate-limit the webhook endpoint per source IP with a stricter limit than other endpoints, and SHALL refuse bodies over its size cap while streaming, with 429 and 413 respectively.

#### Scenario: Flood
- **WHEN** one IP sends more webhook requests per minute than the limit
- **THEN** the excess requests get 429 and start no sync

### Requirement: Webhook settings on the Integrations screen
For a live tool that accepts webhooks, the Integrations settings SHALL show to an Admin the webhook URL to register in the tool, the time of the last authentic event, and a regenerate secret action. The full secret SHALL be shown only right after it is generated; afterwards only its last 4 characters SHALL be shown. Non-Admins SHALL NOT see any of it.

#### Scenario: Copy the URL
- **WHEN** an Admin generates the Jira webhook secret
- **THEN** the settings show the full webhook URL once with a copy action, and later visits show it masked with the last 4 characters and "last event N min ago"
