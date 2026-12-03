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

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Task 12.1 and change bugs-support-live-redesign: Bugs & support on a real server with the Track 2 demo seed and
 * "today" pinned to 28 Sep 2026. Bugs are listed by assignee: the scenarios of spec work/bugs-support (pick up an
 * unassigned bug to a Proactive fix item, a bug someone has is refused with 409, Mark resolved by the assignee,
 * resolve a ticket to a support item, employee view, no attribution shown) and the role matrix. Each test acts on
 * its own bugs and tickets.
 */
class BugsRoutesTest
{

    private static final int PORT = 18_260;

    private static final String API = "/api/v1/bugs";

    private static TestApi api;

    private static String priya;

    private static String arjun;

    @BeforeAll
    static void start() throws Exception
    {
        api = TestApi.start(PORT, new JsonObject().put("today", "2026-09-28"), "work", "pull_requests", "bugs", "effort", "progress");

        priya = person("ps");

        arjun = person("am");
    }

    @AfterAll
    static void stop() throws Exception
    {
        api.close();
    }

    // ------------------------------------------------------------------ access and views

    @Test
    void anEmployeeHasNoTeamTab() throws Exception
    {
        RoleMatrix.assertRoleMatrix(api, "GET " + API + "/team", Map.of(
                RoleMatrix.ADMIN, 200,
                RoleMatrix.MANAGER, 200,
                RoleMatrix.EMPLOYEE, 403,
                RoleMatrix.PEER, 403));

        RoleMatrix.assertRoleMatrix(api, "GET " + API + "/people/{person:priya@pulse.demo}", Map.of(
                RoleMatrix.ADMIN, 200,
                RoleMatrix.MANAGER, 200,
                RoleMatrix.EMPLOYEE, 200,
                RoleMatrix.PEER, 403));
    }

    @Test
    void thePersonTabListsTheBugsAssignedToThemAndThePools() throws Exception
    {
        JsonObject body = get(API + "/people/" + priya, RoleMatrix.EMPLOYEE);

        List<String> open = keys(body.getJsonArray("open"));

        assertEquals(List.of("BUG-4101", "BUG-4088"), open, "assigned to her, High first");
        assertFalse(open.contains("BUG-4050"), "assigned to Neha, whoever wrote the code");
        assertTrue(keys(body.getJsonArray("toPickUp")).contains("BUG-4090"), "nobody is assigned");
        assertTrue(body.getJsonArray("toPickUp").stream().noneMatch(b -> ((JsonObject) b).getBoolean("assigned")));
        assertTrue(keys(body.getJsonArray("queue")).contains("SUP-8872"));
        assertTrue(keys(body.getJsonArray("tickets")).containsAll(List.of("SUP-8812", "SUP-8840")), "the tickets she took");

        JsonObject manager = get(API + "/people/" + priya, RoleMatrix.MANAGER);

        assertNull(manager.getValue("toPickUp"), "only the person sees what they could pick up");
        assertNull(manager.getValue("queue"));
    }

    @Test
    void noAttributionIsShown() throws Exception
    {
        for (String body : List.of(get(API + "/people/" + priya, RoleMatrix.EMPLOYEE).encode(), get(API + "/team", RoleMatrix.MANAGER).encode()))
        {
            for (String word : List.of("own code", "originPersonId", "fixedForOthers", "inCode", "dispute", "blame", "subtitle"))
            {
                assertFalse(body.toLowerCase().contains(word.toLowerCase()), word + " in " + body);
            }
        }
    }

    @Test
    void thePersonAndTeamTabsHaveTheirHeaderAndThePeriodTable() throws Exception
    {
        JsonObject person = get(API + "/people/" + priya + "?period=s:S42", RoleMatrix.EMPLOYEE);

        assertEquals("Priya Shah", person.getJsonObject("person").getString("name"));

        JsonArray history = person.getJsonArray("history");

        assertEquals(6, history.size(), "this sprint and the five before it");
        assertEquals("s:S42", history.getJsonObject(0).getString("period"));
        assertTrue(history.getJsonObject(0).getInteger("created") >= 1, "BUG-4088 was reported on 18 Sep, assigned to her");

        JsonObject team = get(API + "/team?period=m:2026-09", RoleMatrix.MANAGER);

        assertEquals("Platform", team.getString("team"));
        assertEquals("m:2026-09", team.getJsonArray("history").getJsonObject(0).getString("period"));
    }

    @Test
    void theTeamKpisCountAssignedAndUnassignedOpenBugs() throws Exception
    {
        JsonObject team = get(API + "/team?period=m:2026-09", RoleMatrix.MANAGER);

        JsonObject kpis = team.getJsonObject("kpis");

        int assigned = team.getJsonArray("people").stream().mapToInt(p -> ((JsonObject) p).getJsonObject("stats").getInteger("open")).sum();

        assertEquals(assigned + kpis.getInteger("unassigned"), kpis.getInteger("openBugs"), "assigned to the team, or to nobody");
        assertEquals(team.getJsonArray("unassigned").size(), kpis.getInteger("unassigned"));
        assertTrue(kpis.getInteger("inProduction") >= 3, "BUG-4088, BUG-4050 and BUG-4102 at least");
        assertEquals(team.getJsonArray("queue").size(), kpis.getInteger("queue"));
        assertTrue(kpis.getInteger("selfPicked") >= 3, "the seed's proactive fixes this quarter");

        JsonObject stats = team.getJsonArray("people").getJsonObject(0).getJsonObject("stats");

        for (String key : List.of("open", "high", "resolved", "prod", "reopened", "selfPicked", "supM", "supH"))
        {
            assertTrue(stats.containsKey(key), key);
        }
    }

    @Test
    void theAttributionRoutesAreGone() throws Exception
    {
        assertEquals(404, post(API + "/items/BUG-4101/dispute", RoleMatrix.EMPLOYEE,
                new JsonObject().put("reason", "The regression came from a config change")).statusCode());
        assertEquals(404, post(API + "/disputes/00000000-0000-0000-0000-000000000000/decide", RoleMatrix.MANAGER,
                new JsonObject().put("decision", "keep")).statusCode());
        assertEquals(404, post(API + "/items/BUG-4101/take", RoleMatrix.EMPLOYEE, new JsonObject()).statusCode());
    }

    // ------------------------------------------------------------------ fixing

    @Test
    void pickingUpAndResolvingAnUnassignedBugAddsAProactiveItemAwaitingConfirmation() throws Exception
    {
        HttpResponse<Buffer> picked = post(API + "/items/BUG-4077/pick-up", RoleMatrix.PEER, new JsonObject());

        assertEquals(200, picked.statusCode(), picked.bodyAsString());
        assertTrue(picked.bodyAsJsonObject().getBoolean("proactive"));
        assertTrue(picked.bodyAsJsonObject().getBoolean("selfPicked"));
        assertEquals(arjun, picked.bodyAsJsonObject().getString("assigneeId"));

        HttpResponse<Buffer> resolved = post(API + "/items/BUG-4077/resolve", RoleMatrix.PEER, new JsonObject().put("hours", 3));

        assertEquals(200, resolved.statusCode(), resolved.bodyAsString());
        assertEquals("Resolved", resolved.bodyAsJsonObject().getString("status"));
        assertEquals(arjun, resolved.bodyAsJsonObject().getString("fixedById"));
        assertTrue(resolved.bodyAsJsonObject().getBoolean("fixed"));
        assertTrue(resolved.bodyAsJsonObject().getBoolean("pendingItem"));

        JsonObject item = api.queryOne("SELECT kind, state, is_done, values_credited::text AS v FROM extra_items"
                + " WHERE detection_key = 'proactivefix:BUG-4077:" + arjun + "'");

        assertEquals("proactivefix", item.getString("kind"));
        assertEquals("pending", item.getString("state"));
        assertEquals("{\"Problem Solving\",Collaboration}", item.getString("v"));

        assertTrue(get(API + "/people/" + arjun, RoleMatrix.PEER).getJsonObject("stats").getInteger("selfPicked") >= 1,
                "a self-picked fix for Arjun this quarter");

        assertEquals("already_resolved", TestApi.error(post(API + "/items/BUG-4077/resolve", RoleMatrix.PEER, new JsonObject()))
                .getString("code"));
    }

    @Test
    void aBugSomeoneHasCannotBePickedUp() throws Exception
    {
        HttpResponse<Buffer> assigned = post(API + "/items/BUG-4050/pick-up", RoleMatrix.PEER, new JsonObject());

        assertEquals(409, assigned.statusCode(), assigned.bodyAsString());
        assertEquals("already_assigned", TestApi.error(assigned).getString("code"));
        assertEquals(person("nj"), api.queryOne("SELECT assignee_id::text AS a FROM bugs_current WHERE key = 'BUG-4050'").getString("a"),
                "nothing changes");

        assertEquals(409, post(API + "/items/BUG-3990/pick-up", RoleMatrix.PEER, new JsonObject()).statusCode(), "already resolved");
        assertEquals(404, post(API + "/items/BUG-0000/pick-up", RoleMatrix.PEER, new JsonObject()).statusCode());
    }

    @Test
    void onlyThePersonABugIsAssignedToResolvesIt() throws Exception
    {
        HttpResponse<Buffer> res = post(API + "/items/BUG-4066/resolve", RoleMatrix.MANAGER, new JsonObject());

        assertEquals(422, res.statusCode(), res.bodyAsString());
        assertEquals("not_assigned_to_you", TestApi.error(res).getString("code"));
    }

    // ------------------------------------------------------------------ support

    @Test
    void resolvingATicketWithHoursAndANoteClosesItAndAddsAPointAwaitingConfirmation() throws Exception
    {
        HttpResponse<Buffer> taken = post(API + "/tickets/SUP-8870/take", RoleMatrix.EMPLOYEE, new JsonObject());

        assertEquals(200, taken.statusCode(), taken.bodyAsString());
        assertEquals(priya, taken.bodyAsJsonObject().getString("personId"));

        assertEquals("ticket_taken", TestApi.error(post(API + "/tickets/SUP-8870/take", RoleMatrix.PEER, new JsonObject()))
                .getString("code"));

        assertEquals(400, post(API + "/tickets/SUP-8870/resolve", RoleMatrix.EMPLOYEE,
                new JsonObject().put("hours", 0).put("note", "Fixed the trap filter")).statusCode());

        assertEquals(400, post(API + "/tickets/SUP-8870/resolve", RoleMatrix.EMPLOYEE, new JsonObject().put("hours", 2)).statusCode());

        HttpResponse<Buffer> resolved = post(API + "/tickets/SUP-8870/resolve", RoleMatrix.EMPLOYEE,
                new JsonObject().put("hours", 2).put("note", "Re-keyed the v3 auth profile for the device family"));

        assertEquals(200, resolved.statusCode(), resolved.bodyAsString());
        assertEquals("Resolved", resolved.bodyAsJsonObject().getString("status"));
        assertEquals(2.0, resolved.bodyAsJsonObject().getDouble("hours"), 1e-9);

        JsonObject item = api.queryOne("SELECT kind, state FROM extra_items WHERE detection_key = 'support:SUP-8870:" + priya + "'");

        assertNotNull(item);
        assertEquals("pending", item.getString("state"));

        assertFalse(keys(get(API + "/people/" + priya, RoleMatrix.EMPLOYEE).getJsonArray("queue")).contains("SUP-8870"));
    }

    // ------------------------------------------------------------------ helpers

    private static String person(String externalId) throws Exception
    {
        return api.queryOne("SELECT id FROM people WHERE source = 'seed' AND external_id = '" + externalId + "'").getString("id");
    }

    private static JsonObject get(String path, String email) throws Exception
    {
        HttpResponse<Buffer> res = api.get(path, RoleMatrix.session(api, email));

        assertEquals(200, res.statusCode(), path + ": " + res.bodyAsString());

        return res.bodyAsJsonObject();
    }

    private static HttpResponse<Buffer> post(String path, String email, JsonObject body) throws Exception
    {
        return api.post(path, RoleMatrix.session(api, email), body);
    }

    private static List<String> keys(JsonArray items)
    {
        return items.stream().map(i -> ((JsonObject) i).getString("key")).toList();
    }
}
