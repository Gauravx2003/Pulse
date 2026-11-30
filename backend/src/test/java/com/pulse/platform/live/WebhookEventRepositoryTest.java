package com.pulse.platform.live;

import com.pulse.platform.db.MigrationRunner;
import com.pulse.platform.db.ScriptCatalog;
import com.pulse.platform.db.SqlExecutor;
import com.pulse.platform.db.TestDb;
import com.pulse.platform.module.ModuleRegistry;
import com.pulse.testsupport.TestApi;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Tuple;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.concurrent.ExecutionException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Task 4.1 (change jira-scheduled-sync-and-webhooks): webhook events recorded once by tool and event id,
 * the last event time, and the 30-day purge.
 */
class WebhookEventRepositoryTest
{
    private static TestDb db;

    private static SqlExecutor sql;

    private static WebhookEventRepository events;

    @BeforeAll
    static void start() throws Exception
    {
        db = TestDb.open();

        ClassLoader loader = WebhookEventRepositoryTest.class.getClassLoader();

        TestApi.await(MigrationRunner.migrate(db.ownerPool(), ScriptCatalog.load(loader,
                ScriptCatalog.sourcesFor(ModuleRegistry.discover(loader).modules()))));

        sql = new SqlExecutor(db.ownerPool());

        events = new WebhookEventRepository(sql);
    }

    @AfterAll
    static void stop() throws Exception
    {
        if (db != null)
        {
            db.close();
        }
    }

    @BeforeEach
    void clean() throws Exception
    {
        TestApi.await(sql.execute("DELETE FROM webhook_events", Tuple.tuple()));

        TestApi.await(sql.execute("DELETE FROM integration_connections", Tuple.tuple()));
    }

    private static long count(String where) throws Exception
    {
        return TestApi.await(sql.queryOne("SELECT count(*) AS n FROM webhook_events WHERE " + where)).getLong("n");
    }

    @Test
    void aNewEventIsRecordedWithItsHandling() throws Exception
    {
        JsonObject queued = TestApi.await(events.record("jira", "evt-1", "jira:issue_updated", WebhookEventRepository.QUEUED));

        assertNotNull(queued.getString("id"));
        assertEquals("queued", queued.getString("handling"));

        JsonObject ignored = TestApi.await(events.record("jira", "evt-2", "jira:worklog_created", WebhookEventRepository.IGNORED));

        assertEquals("ignored", ignored.getString("handling"));

        assertEquals(1, count("event_id = 'evt-1' AND type = 'jira:issue_updated' AND handling = 'queued'"));
        assertEquals(1, count("event_id = 'evt-2' AND handling = 'ignored'"));
    }

    @Test
    void aDuplicateToolAndEventIdReturnsDuplicateAndKeepsTheFirstRow() throws Exception
    {
        TestApi.await(events.record("jira", "evt-1", "jira:issue_updated", WebhookEventRepository.QUEUED));

        JsonObject again = TestApi.await(events.record("jira", "evt-1", "jira:issue_updated", WebhookEventRepository.IGNORED));

        assertEquals(new JsonObject().put("handling", "duplicate"), again);

        assertEquals(1, count("tool = 'jira' AND event_id = 'evt-1'"));
        assertEquals(1, count("tool = 'jira' AND event_id = 'evt-1' AND handling = 'queued'"), "the first row is untouched");

        // the same event id of another tool is a different event
        assertEquals("queued", TestApi.await(events.record("gh", "evt-1", "push", WebhookEventRepository.QUEUED))
                .getString("handling"));
    }

    @Test
    void onlyQueuedOrIgnoredCanBeRecorded()
    {
        ExecutionException e = assertThrows(ExecutionException.class,
                () -> TestApi.await(events.record("jira", "evt-1", "jira:issue_updated", WebhookEventRepository.DUPLICATE)));

        assertInstanceOf(IllegalArgumentException.class, e.getCause());
    }

    @Test
    void lastEventTimeIsKeptOnTheConnection() throws Exception
    {
        assertFalse(TestApi.await(events.touchLastEvent("jira")), "no connection row yet");
        assertNull(TestApi.await(events.lastEventAt("jira")));

        TestApi.await(sql.execute("INSERT INTO integration_connections (tool, state) VALUES ('jira', 'connected')",
                Tuple.tuple()));

        assertNull(TestApi.await(events.lastEventAt("jira")), "no events yet");

        assertTrue(TestApi.await(events.touchLastEvent("jira")));

        OffsetDateTime last = OffsetDateTime.parse(TestApi.await(events.lastEventAt("jira")));

        assertTrue(last.isAfter(OffsetDateTime.now().minusMinutes(1)), last.toString());
    }

    @Test
    void purgeRemovesEventsOlderThan30Days() throws Exception
    {
        String insert = "INSERT INTO webhook_events (tool, event_id, type, handling, received_at) "
                + "VALUES ('jira', $1, 'jira:issue_updated', 'queued', now() - $2::int * interval '1 day')";

        TestApi.await(sql.execute(insert, Tuple.of("old", 31)));
        TestApi.await(sql.execute(insert, Tuple.of("recent", 29)));
        TestApi.await(sql.execute(insert, Tuple.of("today", 0)));

        int deleted = TestApi.await(events.purgeBefore(LocalDate.now().minusDays(WebhookEventRepository.RETENTION_DAYS)));

        assertEquals(1, deleted);
        assertEquals(0, count("event_id = 'old'"));
        assertEquals(2, count("event_id IN ('recent', 'today')"));
    }
}
