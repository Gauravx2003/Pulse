package com.pulse.modules.bugs;

import com.pulse.calc.core.CalcService;
import com.pulse.modules.connectors.jira.JiraMapperAccess;
import com.pulse.platform.ingest.IngestService;
import com.pulse.testsupport.RoleMatrix;
import com.pulse.testsupport.TestApi;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.client.HttpResponse;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Live Jira Support tickets (change bugs-support-live-redesign, spec work/bugs-support "Support tickets from Jira"
 * and "Support tickets") on 28 Sep 2026, written by the Jira connector's own batch through IngestService. Jira
 * accounts {@code priya.ls} and {@code arjun.ls} are linked to Priya and Arjun.
 *
 * <ul>
 *   <li>LS-1: {@code ADANI | POC | Agent crash}, Done, moved from unassigned to herself by Priya, 2 h logged:
 *   self-picked.</li>
 *   <li>LS-2: {@code Support call | Datastore restore}, Waiting, given to Arjun by a lead.</li>
 *   <li>LS-3: an open ticket nobody has: in the queue.</li>
 *   <li>LS-4: an open ticket assigned in Jira to a user no person is linked to: not in the queue.</li>
 *   <li>LS-SUB: a Support sub-task: no ticket.</li>
 * </ul>
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class LiveSupportTest
{

    private static final int PORT = 18_452;

    private static final String TODAY = "2026-09-28";

    private static final String BASE = "http://jira.test";

    private static TestApi api;

    private static String priya;

    private static String arjun;

    @BeforeAll
    static void start() throws Exception
    {
        api = TestApi.start(PORT, new JsonObject().put("today", TODAY), "work", "pull_requests", "bugs", "effort", "progress");

        priya = api.queryOne("SELECT id::text AS id FROM people WHERE source = 'seed' AND external_id = 'ps'").getString("id");

        arjun = api.queryOne("SELECT id::text AS id FROM people WHERE source = 'seed' AND external_id = 'am'").getString("id");

        api.exec("INSERT INTO external_accounts (tool, tool_account_id, login, person_id) VALUES "
                + "('jira', 'priya.ls', 'priya.ls', '" + priya + "'), ('jira', 'arjun.ls', 'arjun.ls', '" + arjun + "')");

        sync();
    }

    @AfterAll
    static void stop() throws Exception
    {
        if (api != null)
        {
            api.close();
        }
    }

    @Test
    @Order(1)
    void everySupportIssueIsATicketAndStaysWork() throws Exception
    {
        assertEquals(4, api.count("SELECT count(*) FROM support_tickets WHERE source = 'jira'"), "LS-1 to LS-4");
        assertEquals(0, api.count("SELECT count(*) FROM support_tickets WHERE key = 'LS-SUB'"), "a sub-task is no ticket");
        assertEquals(5, api.count("SELECT count(*) FROM issues WHERE source = 'jira'"), "all of them stay issues");

        JsonObject picked = ticket("LS-1");

        assertEquals("ADANI", picked.getString("customer"));
        assertEquals("Resolved", picked.getString("status"));
        assertEquals(priya, picked.getString("person"));
        assertTrue(picked.getBoolean("self_picked"));
        assertEquals("Self-picked", picked.getString("how_taken"));
        assertEquals(2.0, picked.getDouble("hours"), 1e-9, "Jira logged time");
        assertNull(picked.getValue("csat"));

        JsonObject given = ticket("LS-2");

        assertNull(given.getValue("customer"), "a generic prefix");
        assertEquals("Open", given.getString("status"), "Waiting is not resolved");
        assertEquals(arjun, given.getString("person"));
        assertFalse(given.getBoolean("self_picked"));
        assertTrue(given.getString("how_taken").startsWith("Assigned by"), given.getString("how_taken"));
    }

    @Test
    @Order(2)
    void thePersonTabListsTheirTicketsAndTheQueue() throws Exception
    {
        JsonObject her = get("/api/v1/bugs/people/" + priya, RoleMatrix.EMPLOYEE);

        JsonObject ls1 = her.getJsonArray("tickets").stream().map(JsonObject.class::cast)
                .filter(t -> "LS-1".equals(t.getString("key"))).findFirst().orElseThrow();

        assertEquals("ADANI", ls1.getString("customer"));
        assertTrue(ls1.getBoolean("selfPicked"));
        assertFalse(ls1.getBoolean("waiting"), "resolved");

        JsonObject ls2 = get("/api/v1/bugs/people/" + arjun, RoleMatrix.PEER).getJsonArray("tickets").stream()
                .map(JsonObject.class::cast).filter(t -> "LS-2".equals(t.getString("key"))).findFirst().orElseThrow();

        assertTrue(ls2.getBoolean("waiting"), "in Jira's Waiting status: waiting on the customer");
        assertEquals("Waiting", ls2.getString("statusName"));
        assertTrue(ls1.getValue("csat") instanceof JsonObject na && na.getBoolean("notApplicable"), "no CSAT: shown as — / 5");

        List<String> queue = keys(her.getJsonArray("queue"));

        assertTrue(queue.contains("LS-3"));
        assertFalse(queue.contains("LS-4"), "someone outside Pulse has it");
        assertFalse(queue.contains("LS-2"), "Arjun has it");
    }

    @Test
    @Order(3)
    void aQueueTicketIsTakenOnce() throws Exception
    {
        HttpResponse<Buffer> taken = post("/api/v1/bugs/tickets/LS-3/take", RoleMatrix.PEER, new JsonObject());

        assertEquals(200, taken.statusCode(), taken.bodyAsString());
        assertEquals(arjun, taken.bodyAsJsonObject().getString("personId"));

        assertEquals("ticket_taken", TestApi.error(post("/api/v1/bugs/tickets/LS-3/take", RoleMatrix.EMPLOYEE, new JsonObject()))
                .getString("code"));
        assertEquals("ticket_taken", TestApi.error(post("/api/v1/bugs/tickets/LS-4/take", RoleMatrix.EMPLOYEE, new JsonObject()))
                .getString("code"), "assigned in Jira");

        assertFalse(keys(get("/api/v1/bugs/people/" + priya, RoleMatrix.EMPLOYEE).getJsonArray("queue")).contains("LS-3"));
    }

    @Test
    @Order(4)
    void resolvingATakenTicketAddsAnExtraSupportItemAndSurvivesTheNextSync() throws Exception
    {
        HttpResponse<Buffer> resolved = post("/api/v1/bugs/tickets/LS-3/resolve", RoleMatrix.PEER,
                new JsonObject().put("hours", 1.5).put("note", "Restarted the collector and cleared the cache"));

        assertEquals(200, resolved.statusCode(), resolved.bodyAsString());
        assertEquals("Resolved", resolved.bodyAsJsonObject().getString("status"));

        JsonObject item = api.queryOne("SELECT kind, state FROM extra_items WHERE detection_key = 'support:LS-3:" + arjun + "'");

        assertNotNull(item);
        assertEquals("support", item.getString("kind"));
        assertEquals("pending", item.getString("state"));

        sync();

        JsonObject after = ticket("LS-3");

        assertEquals("Resolved", after.getString("status"), "Pulse's resolution stays over the open Jira ticket");
        assertEquals(arjun, after.getString("person"));
        assertEquals(1.5, after.getDouble("hours"), 1e-9);
    }

    // ------------------------------------------------------------------ data

    private static JsonArray issues()
    {
        JsonObject ls1 = hit("LS-1", "ADANI | POC | Agent crash", "Done", "done", "priya.ls", "2026-09-15T10:00:00.000+0530");

        ls1.getJsonObject("fields").put("timespent", 7200).put("resolutiondate", "2026-09-17T16:00:00.000+0530")
                .put("priority", new JsonObject().put("name", "Highest"));

        ls1.put("changelog", new JsonObject().put("histories", new JsonArray()
                .add(change("1", "2026-09-15T11:00:00.000+0530", "priya.ls",
                        new JsonObject().put("field", "assignee").put("from", null).put("to", "priya.ls").put("toString", "Priya")))));

        JsonObject ls2 = hit("LS-2", "Support call | Datastore restore", "Waiting", "indeterminate", "arjun.ls",
                "2026-09-20T10:00:00.000+0530");

        ls2.put("changelog", new JsonObject().put("histories", new JsonArray()
                .add(change("2", "2026-09-20T11:00:00.000+0530", "lead.ls",
                        new JsonObject().put("field", "assignee").put("from", null).put("to", "arjun.ls").put("toString", "Arjun")))));

        JsonObject sub = hit("LS-SUB", "Collect the logs", "To Do", "new", "priya.ls", "2026-09-22T10:00:00.000+0530");

        sub.getJsonObject("fields").getJsonObject("issuetype").put("subtask", true);

        return new JsonArray()
                .add(ls1)
                .add(ls2)
                .add(hit("LS-3", "Customer X | Collector CPU spikes", "To Do", "new", null, "2026-09-24T10:00:00.000+0530"))
                .add(hit("LS-4", "Customer Y | Export misses a column", "To Do", "new", "outsider.ls", "2026-09-24T11:00:00.000+0530"))
                .add(sub);
    }

    private static JsonObject hit(String key, String summary, String status, String category, String assignee, String created)
    {
        JsonObject fields = new JsonObject()
                .put("summary", summary)
                .put("issuetype", new JsonObject().put("name", "Support"))
                .put("status", new JsonObject().put("name", status).put("statusCategory", new JsonObject().put("key", category)))
                .put("created", created)
                .put("updated", "2026-09-25T10:00:00.000+0530");

        if (assignee != null)
        {
            fields.put("assignee", new JsonObject().put("name", assignee).put("displayName", assignee));
        }

        return new JsonObject().put("key", key).put("fields", fields);
    }

    private static JsonObject change(String id, String at, String author, JsonObject item)
    {
        return new JsonObject().put("id", id).put("created", at).put("author", new JsonObject().put("name", author))
                .put("items", new JsonArray().add(item));
    }

    // ------------------------------------------------------------------ helpers

    private static void sync() throws Exception
    {
        TestApi.await(new IngestService(api.sql()).ingest(JiraMapperAccess.batch(new JsonObject(), BASE, issues())));

        api.vertx().eventBus().publish(CalcService.INVALIDATE_ADDRESS, new JsonObject().put("topics", new JsonArray().add(CalcService.ALL)));
    }

    private static JsonObject ticket(String key) throws Exception
    {
        return api.queryOne("SELECT customer, status, person_id::text AS person, self_picked, hours, csat, how_taken "
                + "FROM support_tickets_current WHERE key = '" + key + "'");
    }

    private static List<String> keys(JsonArray rows)
    {
        return rows == null ? List.of() : rows.stream().map(r -> ((JsonObject) r).getString("key")).toList();
    }

    private static JsonObject get(String path, String email) throws Exception
    {
        HttpResponse<Buffer> res = api.get(path, api.signIn(email, TestApi.DEMO_PASSWORD));

        assertEquals(200, res.statusCode(), res.bodyAsString());

        return res.bodyAsJsonObject();
    }

    private static HttpResponse<Buffer> post(String path, String email, JsonObject body) throws Exception
    {
        return api.post(path, api.signIn(email, TestApi.DEMO_PASSWORD), body);
    }
}
