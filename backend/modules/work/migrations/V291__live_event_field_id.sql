-- V291 the field id of a live Jira changelog item (Track 3, change jira-hygiene-and-slippage, design.md decision 1).
-- Additive only: one nullable column. Seed rows and system-field items have none and stay null.

-- Jira Server's changelog names a custom field by its display name only. The connector reads the field
-- catalogue (/rest/api/2/field) once per sync and stores the id of each custom-field item whose name is unique
-- there, e.g. End Time (Dev) = customfield_10201, so the configured field ids (devStartField, devEndField, ...)
-- find their history. Version 291 sits among the other live issue migrations; on a database that already has
-- later versions the runner applies it out of order with a warning. Rows written before it get the id on the
-- next full read (connector mapping version 7).
ALTER TABLE issue_events ADD COLUMN field_id text;
