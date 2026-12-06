-- V198 connection test warnings (change tfs-build-attribution-and-pr-cleanup, task 2.5). Additive only.
--
-- The warnings of the passing connection test a connection was saved with, as the connector reported them:
-- [{code, message}], e.g. TFS's tfs_test_results_unreadable when the token lacks Test Management (Read).
-- The Action center reads them (task 5.1). Never a secret: connector warnings name scopes, not values.
-- Numbered in the live range (x89-x99) because it alters integration_connections (V190).
ALTER TABLE integration_connections
    ADD COLUMN test_warnings jsonb NOT NULL DEFAULT '[]'::jsonb
        CONSTRAINT integration_connections_test_warnings_ck CHECK (jsonb_typeof(test_warnings) = 'array');
