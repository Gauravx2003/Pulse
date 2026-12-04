# Jira webhook fixtures (change jira-scheduled-sync-and-webhooks, task 5.1)

Sanitized Jira Server webhook deliveries in Jira's payload shape: `PROJ-*` keys, Person A and B,
`example.com` addresses and `jira.example.local`. They are request bodies, not mock-server answers,
so this folder has no `routes.json`. `JiraConnectorTest` reads them to check the event id and type that
`JiraConnector.webhookEvent` gives each one. Task 5.2 adds one delivery recorded from the internal Jira.
