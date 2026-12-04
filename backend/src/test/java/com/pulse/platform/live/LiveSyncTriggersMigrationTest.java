package com.pulse.platform.live;

import com.pulse.platform.db.MigrationRunner;
import com.pulse.platform.db.ScriptCatalog;
import com.pulse.platform.db.SqlExecutor;
import com.pulse.platform.db.SqlScript;
import com.pulse.platform.db.TestDb;
import com.pulse.platform.module.ModuleRegistry;
import com.pulse.testsupport.TestApi;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Tuple;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Task 1.1 (change jira-scheduled-sync-and-webhooks): migration V191 adds {@code sync_log.trigger}, the
 * webhook secret columns of {@code integration_connections} and the {@code webhook_events} table.
 */
class LiveSyncTriggersMigrationTest
{
    @Test
    void v191IsAdditiveAndExistingSyncLogRowsReadManual() throws Exception
    {
        ClassLoader loader = getClass().getClassLoader();

        ScriptCatalog full = ScriptCatalog.load(loader, ScriptCatalog.sourcesFor(ModuleRegistry.discover(loader).modules()));

        // a database with every migration but V191, holding a sync log row written by Sync now before it; V197 (the
        // 15-minute trigger, change tfs-live-connector) widens V191's trigger check, so it waits for V191 too
        List<SqlScript> withoutV191 = full.scripts(SqlScript.Kind.MIGRATION).stream()
                .filter(s -> s.version() != 191 && s.version() != 197)
                .toList();

        try (TestDb db = TestDb.open())
        {
            TestApi.await(MigrationRunner.migrate(db.ownerPool(), ScriptCatalog.of(withoutV191)));

            SqlExecutor sql = new SqlExecutor(db.ownerPool());

            String oldRow = TestApi.await(sql.queryOne("INSERT INTO sync_log (tool, outcome, simulated)"
                    + " VALUES ('jira', 'success', false) RETURNING id::text AS id")).getString("id");

            TestApi.await(sql.execute("INSERT INTO integration_connections (tool, state) VALUES ('jira', 'connected')",
                    Tuple.tuple()));

            List<Integer> applied = TestApi.await(MigrationRunner.migrate(db.ownerPool(), full)).stream()
                    .map(SqlScript::version)
                    .toList();

            assertEquals(List.of(191, 197), applied);

            // existing rows keep their data and read as manual
            assertEquals("manual", TestApi.await(sql.queryOne("SELECT trigger FROM sync_log WHERE id = $1::uuid",
                    Tuple.of(oldRow))).getString("trigger"));

            JsonObject connection = TestApi.await(sql.queryOne("SELECT state, webhook_secret_ciphertext IS NULL AS no_secret,"
                    + " webhook_last_event_at IS NULL AS no_event FROM integration_connections WHERE tool = 'jira'"));

            assertEquals(new JsonObject().put("state", "connected").put("no_secret", true).put("no_event", true), connection);

            for (String trigger : List.of("manual", "hourly", "nightly", "webhook"))
            {
                TestApi.await(sql.execute("INSERT INTO sync_log (tool, outcome, trigger) VALUES ('jira', 'running', $1)",
                        Tuple.of(trigger)));
            }

            assertThrows(Exception.class, () -> TestApi.await(sql.execute(
                    "INSERT INTO sync_log (tool, outcome, trigger) VALUES ('jira', 'running', 'cron')", Tuple.tuple())));

            // the webhook secret is a pair, like the connection secret
            assertThrows(Exception.class, () -> TestApi.await(sql.execute(
                    "UPDATE integration_connections SET webhook_secret_ciphertext = '\\x00'::bytea WHERE tool = 'jira'",
                    Tuple.tuple())));
        }
    }

    @Test
    void webhookEventsAreUniqueByToolAndEventIdAndKeepNoBody() throws Exception
    {
        ClassLoader loader = getClass().getClassLoader();

        ScriptCatalog full = ScriptCatalog.load(loader, ScriptCatalog.sourcesFor(ModuleRegistry.discover(loader).modules()));

        try (TestDb db = TestDb.open())
        {
            TestApi.await(MigrationRunner.migrate(db.ownerPool(), full));

            SqlExecutor sql = new SqlExecutor(db.ownerPool());

            String insert = "INSERT INTO webhook_events (tool, event_id, type, handling) VALUES ($1, $2, 'jira:issue_updated', $3)";

            TestApi.await(sql.execute(insert, Tuple.of("jira", "evt-1", "queued")));

            // the same event id of another tool is a different event
            TestApi.await(sql.execute(insert, Tuple.of("gh", "evt-1", "queued")));

            assertThrows(Exception.class, () -> TestApi.await(sql.execute(insert, Tuple.of("jira", "evt-1", "queued"))));

            assertThrows(Exception.class, () -> TestApi.await(sql.execute(insert, Tuple.of("jira", "evt-2", "processed"))));

            List<String> columns = TestApi.await(sql.queryList("SELECT column_name AS name FROM information_schema.columns"
                    + " WHERE table_schema = current_schema() AND table_name = 'webhook_events' ORDER BY ordinal_position"))
                    .stream()
                    .map(o -> ((JsonObject) o).getString("name"))
                    .toList();

            assertEquals(List.of("id", "tool", "event_id", "type", "received_at", "handling"), columns);
            assertFalse(columns.stream().anyMatch(c -> c.contains("body") || c.contains("payload")), "no body column");

            JsonObject index = TestApi.await(sql.queryOne("SELECT indexdef FROM pg_indexes WHERE schemaname = current_schema()"
                    + " AND indexname = 'webhook_events_tool_received_idx'"));

            assertTrue(index.getString("indexdef").contains("(tool, received_at DESC)"), index.encode());
        }
    }
}
