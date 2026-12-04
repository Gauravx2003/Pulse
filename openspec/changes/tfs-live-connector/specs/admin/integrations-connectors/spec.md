# Spec Delta

## ADDED Requirements

### Requirement: TFS live connector
The system SHALL provide a read-only live connector for an on-premises Microsoft TFS / Azure DevOps Server collection. It SHALL read pull requests, their reviewers, threads, iterations, changed files and policy evaluations, and commits and pushes for the configured repositories, and SHALL upsert them through `IngestService` with `source = 'tfs'`. Once connected, the TFS tile SHALL use live data instead of seeded data.

#### Scenario: First sync
- **WHEN** an Admin runs Sync now on a connected TFS tile with no cursor
- **THEN** pull requests of every status, their reviewers and comments, and commit days are stored with `source = 'tfs'` and the tile shows "synced just now"

#### Scenario: Incremental sync
- **WHEN** a sync runs after a previous successful sync
- **THEN** only pull requests created or closed since the cursor, plus pull requests still active, and commits since the cursor are read, and changed rows are updated in place

#### Scenario: Scheduled every 15 minutes
- **WHEN** automatic live sync is on and 15 minutes have passed since the last TFS sync
- **THEN** an incremental TFS sync runs with the trigger recorded in the sync log

### Requirement: TFS authentication and API version
The system SHALL authenticate to TFS with the personal access token as the password of Basic auth with an empty user name, SHALL send every request with `api-version=6.0`, and SHALL never show the token in a response, log or sync log.

#### Scenario: Token stays secret
- **WHEN** an Admin tests or syncs a TFS connection
- **THEN** each request carries a Basic authorization header and the token appears in no response body, log line or sync log entry

### Requirement: TFS configuration
The system SHALL let an Admin set for TFS the collection URL, the project name and the repositories to sync (all repositories of the project by default). The collection URL SHALL follow the same origin rules as other live connectors: one `https` or `http` origin, LAN hosts allowed, no user info, query or fragment.

#### Scenario: Repository scope
- **WHEN** an Admin limits the TFS connection to two repositories
- **THEN** a sync reads pull requests and commits from those two repositories only

### Requirement: TFS connection test
The system SHALL test a TFS connection with `GET <collection>/_apis/connectionData` and `GET <collection>/<project>/_apis/git/repositories`, SHALL pass only when both answer 200, and SHALL show the authenticated account, the server version and the repositories found.

#### Scenario: Token without code access
- **WHEN** the token can read the collection but not the project's repositories
- **THEN** the test fails, shows the status of the repositories call and says the token needs Code (Read)

### Requirement: Trusted certificate per connector
The system SHALL let a live connector trust an additional certificate authority given as a PEM file by configuration, alongside the default trust store. Certificate and host-name verification SHALL stay on, and the system SHALL offer no switch that disables them.

#### Scenario: Self-signed TFS server
- **WHEN** the TFS server presents a self-signed certificate whose PEM is configured for the TFS connector and whose names include the configured host
- **THEN** the connection test passes

#### Scenario: Certificate not configured
- **WHEN** no PEM is configured and the server's certificate is not trusted
- **THEN** the test fails with "Certificate not trusted" and a pointer to the runbook, and no request is retried without verification

### Requirement: TFS person matching
The system SHALL match TFS pull-request authors and reviewers by the e-mail address the identities API returns for them, and commit authors by the commit e-mail address, both case-insensitively against work e-mail and approved aliases. Group reviewers SHALL NOT be stored as accounts. An unmatched identity or e-mail SHALL appear under unmatched accounts.

#### Scenario: Domain account resolved
- **WHEN** a pull request's author is a domain account whose identity e-mail equals a person's work e-mail
- **THEN** the pull request is counted for that person on the next read

#### Scenario: Group reviewer ignored
- **WHEN** a team group is listed as a reviewer on a pull request
- **THEN** no review row and no account is created for the group

### Requirement: E-mail aliases
The system SHALL let one person have several e-mail aliases. Holders of `users.all` (the built-in Admin role, which is HR) SHALL add and remove aliases. An alias SHALL be unique across people. Commits and activity under an alias SHALL count for its person from the next read.

#### Scenario: Personal Git e-mail
- **WHEN** HR adds a personal address as an alias of a person
- **THEN** commit days under that address count for the person from the next read and the address leaves the unmatched list

#### Scenario: Alias already taken
- **WHEN** HR adds an alias that belongs to another person
- **THEN** the save is refused with 409 and names neither person's other aliases

### Requirement: Alias proposals
An employee SHALL be able to propose an e-mail alias for their own account. HR SHALL approve or reject it. An approved proposal SHALL become an alias. A pending or rejected proposal SHALL have no effect on figures. Each decision SHALL be written to the audit log.

#### Scenario: Employee proposes, HR approves
- **WHEN** an employee proposes an address and HR approves it
- **THEN** the alias is added, the employee is notified and the decision is in the audit log

#### Scenario: Proposal for someone else
- **WHEN** an employee tries to propose an alias for another person
- **THEN** the request is refused with 403
