# Spec Delta

## ADDED Requirements

### Requirement: Jira changelog field ids
The system SHALL store, with each Jira changelog item of a custom field, that field's id, resolved by name from Jira's field catalogue once per sync. Items of system fields, and names that are missing or not unique in the catalogue, SHALL have no id. Fields configured by id (Start and End Time of Dev and QA) SHALL be recognised in the changelog by that id, and by display name where an item has no id. A sync SHALL not fail because the field catalogue can't be read.

#### Scenario: Custom field item
- **WHEN** a changelog item changes End Time (Dev), whose catalogue id is the configured End Time (Dev) field
- **THEN** the stored event carries that id

#### Scenario: Catalogue unavailable
- **WHEN** the field catalogue answers an error during a sync
- **THEN** the sync still stores the events, without field ids

#### Scenario: Back-fill
- **WHEN** the change is deployed on a database with stored Jira events
- **THEN** the next full read fills the field id on every stored custom-field changelog item
