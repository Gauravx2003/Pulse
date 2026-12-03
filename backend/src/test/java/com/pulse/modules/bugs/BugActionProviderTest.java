package com.pulse.modules.bugs;

import com.pulse.testsupport.RoleMatrix;
import com.pulse.testsupport.TestApi;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.client.HttpResponse;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The Action Center's bug items (change bugs-support-live-redesign, spec insight/action-center "Effort, training,
 * review and quality triggers"): "High bug unassigned" and "No dispute trigger", on the demo seed.
 */
class BugActionProviderTest
{
    private static final int PORT = 18_453;

    private static final String API = "/api/v1/action_center/items";

    private static TestApi api;

    @BeforeAll
    static void start() throws Exception
    {
        api = TestApi.start(PORT, new JsonObject().put("today", "2026-09-28"), "work", "pull_requests", "bugs", "effort", "progress",
                "action_center");

        // an open High bug nobody is assigned to, and one assigned in the tool to someone outside Pulse
        api.exec("INSERT INTO bugs (key, title, severity, status, environment, reported_on, source, external_id) VALUES "
                + "('PROJ-1', 'Unassigned High bug', 'High', 'Open', 'Production', DATE '2026-09-20', 'test', 'PROJ-1')");
        api.exec("INSERT INTO bugs (key, title, severity, status, environment, assignee_account_id, reported_on, source, external_id) "
                + "VALUES ('PROJ-2', 'Another team''s High bug', 'High', 'Open', 'Staging', 'outsider', DATE '2026-09-21', 'test', 'PROJ-2')");

        // an old dispute still undecided on Priya's bug
        api.exec("INSERT INTO bug_disputes (bug_id, person_id, reason, raised_by) "
                + "SELECT b.id, p.id, 'An old dispute that was never decided', u.id FROM bugs b, people p, users u "
                + "WHERE b.key = 'BUG-4101' AND p.external_id = 'ps' AND p.source = 'seed' AND u.email = 'priya@pulse.demo'");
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
    void anUnassignedHighBugIsListedAndNoDisputeItemAppears() throws Exception
    {
        HttpResponse<Buffer> res = api.get(API, RoleMatrix.session(api, RoleMatrix.MANAGER));

        assertEquals(200, res.statusCode(), res.bodyAsString());

        JsonArray items = res.bodyAsJsonObject().getJsonArray("items");

        JsonObject high = items.stream().map(JsonObject.class::cast)
                .filter(i -> BugActionProvider.HIGH_SEVERITY.equals(i.getString("key"))).findFirst()
                .orElseThrow(() -> new AssertionError("no high-severity item in " + items.encode()));

        assertEquals("Medium", high.getString("priority"));
        assertEquals("3 high-severity bugs open (PROJ-1, BUG-4101, BUG-4102)", high.getString("text"),
                "the team's two and the unassigned one, not another team's");

        assertTrue(items.stream().map(JsonObject.class::cast).noneMatch(i -> "bugs.disputes".equals(i.getString("key"))
                || i.getString("text", "").contains("Disputed attribution")), items.encode());
    }
}
