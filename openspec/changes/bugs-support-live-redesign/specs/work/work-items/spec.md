# Spec Delta

## ADDED Requirements

### Requirement: Waiting support and bug issues are never stale
A Support or Bug issue in one of the connector's Waiting statuses (by default In QA, Waiting and Blocked) SHALL keep its Pulse status. It SHALL never be flagged Stale in Work items, Overview or Team utilization, because the next step is the customer's or someone else's.

#### Scenario: Waiting on the customer
- **WHEN** a Support issue has sat in Jira status Waiting for 5 working days with no activity by its assignee
- **THEN** it is not Stale in Work items, Overview or Team utilization, and it still counts as open work
