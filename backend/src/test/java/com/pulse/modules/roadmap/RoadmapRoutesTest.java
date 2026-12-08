package com.pulse.modules.roadmap;

import com.pulse.testsupport.RoleMatrix;
import com.pulse.testsupport.TestApi;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.client.HttpResponse;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Task 15.2: the road map on a real server with the Track 2 demo seed and "today" pinned to 28 Sep 2026:
 * the scenarios of spec growth/roadmap (propose to Proposed with the manager's Action center item, the
 * manager confirms, promotion readiness from the calc service, the skills gap, a peer refused) and
 * separation of duties. The criteria maths is in {@code PromotionReadinessTest}. Change
 * roadmap-milestone-completion (task 4.5): manager-added milestones, progress updates, the Done request,
 * send-back and completion, the promotion target, and the notification each step sends.
 */
class RoadmapRoutesTest
{

    private static final int PORT = 18_290;

    private static final String API = "/api/v1/roadmap";

    private static TestApi api;

    private static String priya;

    private static String priyaUser;

    private static String managerUser;

    @BeforeAll
    static void start() throws Exception
    {
        api = TestApi.start(PORT, new JsonObject().put("today", "2026-09-28"), "work", "pull_requests", "bugs", "effort", "progress",
                "okrs", "roadmap", "action_center");

        JsonObject person = api.queryOne("SELECT id, user_id AS \"userId\" FROM people WHERE source = 'seed' AND external_id = 'ps'");

        priya = person.getString("id");

        priyaUser = person.getString("userId");

        managerUser = api.queryOne("SELECT manager_id AS id FROM reporting_lines WHERE user_id = '" + priyaUser
                + "' AND valid_to IS NULL").getString("id");

        assertEquals(api.queryOne("SELECT id FROM users WHERE lower(email) = 'rahul@pulse.demo'").getString("id"), managerUser,
                "Rahul is Priya's direct manager");
    }

    @AfterAll
    static void stop() throws Exception
    {
        api.close();
    }

    @Test
    void onlyThePersonTheirManagerAndAllViewSeeARoadMap() throws Exception
    {
        RoleMatrix.assertRoleMatrix(api, "GET " + API + "/people/{person:priya@pulse.demo}", Map.of(
                RoleMatrix.ADMIN, 200,
                RoleMatrix.MANAGER, 200,
                RoleMatrix.EMPLOYEE, 200,
                RoleMatrix.PEER, 403));
    }

    @Test
    void theRoadMapHasMilestonesReadinessAndTheSkillsGap() throws Exception
    {
        JsonObject body = get(API + "/people/" + priya, RoleMatrix.EMPLOYEE);

        JsonArray milestones = body.getJsonArray("milestones");

        assertTrue(milestones.size() >= 5, "the 5 seeded milestones, plus any another test proposed");
        assertEquals("Joined Platform team \u00b7 Engineer II", milestones.getJsonObject(0).getString("title"));

        JsonObject readiness = body.getJsonObject("readiness");

        assertEquals("L4", readiness.getJsonObject("target").getString("level"));
        assertEquals(4, readiness.getJsonArray("criteria").size());
        assertEquals("Open", criterion(readiness, "epic").getString("status"), "no cross-team epic recorded");

        JsonArray skills = body.getJsonObject("skills").getJsonArray("items");

        assertEquals("−2", skill(skills, "Mentoring").getString("gap"));
        assertEquals("Ready", skill(skills, "Go / backend").getString("gap"));

        assertFalse(body.getJsonObject("can").getBoolean("confirm"), "Priya cannot confirm her own");
        assertTrue(get(API + "/people/" + priya, RoleMatrix.MANAGER).getJsonObject("can").getBoolean("confirm"));
    }

    @Test
    void aProposedMilestoneWaitsForTheManagerWhoConfirmsIt() throws Exception
    {
        HttpResponse<Buffer> missing = post(API + "/people/" + priya + "/milestones", RoleMatrix.EMPLOYEE, new JsonObject().put("title", "x"));

        assertEquals(400, missing.statusCode());

        HttpResponse<Buffer> proposed = post(API + "/people/" + priya + "/milestones", RoleMatrix.EMPLOYEE,
                new JsonObject().put("title", "Author 2 ADRs for the event bus").put("when", "Q1 2027").put("value", "Decision Making"));

        assertEquals(201, proposed.statusCode(), proposed.bodyAsString());

        JsonObject milestone = proposed.bodyAsJsonObject();

        assertEquals("proposed", milestone.getString("status"));
        assertEquals("Proposed", milestone.getString("note"));

        // the manager is told to confirm: an item in their Action center
        HttpResponse<Buffer> actions = api.get("/api/v1/action_center/items", RoleMatrix.session(api, RoleMatrix.MANAGER));

        assertTrue(actions.bodyAsJsonObject().getJsonArray("items").stream().map(i -> (JsonObject) i)
                .anyMatch(i -> "roadmap.milestone-proposed".equals(i.getString("key"))
                        && i.getString("text").equals("Milestone proposed: Author 2 ADRs for the event bus (Q1 2027)")), actions.bodyAsString());

        String confirm = API + "/milestones/" + milestone.getString("id") + "/confirm";

        assertEquals(403, post(confirm, RoleMatrix.EMPLOYEE, new JsonObject().put("version", 1)).statusCode());
        assertEquals(409, post(confirm, RoleMatrix.MANAGER, new JsonObject().put("version", milestone.getInteger("version") + 1)).statusCode());

        HttpResponse<Buffer> confirmed = post(confirm, RoleMatrix.MANAGER, new JsonObject().put("version", milestone.getInteger("version")));

        assertEquals(200, confirmed.statusCode(), confirmed.bodyAsString());
        assertEquals("confirmed", confirmed.bodyAsJsonObject().getString("status"));
        assertEquals("Planned", confirmed.bodyAsJsonObject().getString("note"));
        assertEquals(1, api.count("SELECT count(*) FROM audit_log WHERE action = 'roadmap.milestone.confirmed' AND target_id = '"
                + milestone.getString("id") + "'"));

        assertEquals("already_confirmed", TestApi.error(post(confirm, RoleMatrix.MANAGER,
                new JsonObject().put("version", confirmed.bodyAsJsonObject().getInteger("version")))).getString("code"));
    }

    @Test
    void aPeerCannotProposeOnAnotherRoadMap() throws Exception
    {
        assertEquals(403, post(API + "/people/" + priya + "/milestones", RoleMatrix.PEER,
                new JsonObject().put("title", "Something for Priya").put("when", "Q2 2027")).statusCode());
    }

    @Test
    void theManagerRatesSkillsAndAGapOfOneReadsMinusOne() throws Exception
    {
        assertEquals(403, put(API + "/people/" + priya + "/skills", RoleMatrix.EMPLOYEE,
                new JsonObject().put("skill", "Kafka").put("current", 2).put("needed", 3)).statusCode());

        HttpResponse<Buffer> rated = put(API + "/people/" + priya + "/skills", RoleMatrix.MANAGER,
                new JsonObject().put("skill", "Kafka").put("current", 2).put("needed", 3));

        assertEquals(200, rated.statusCode(), rated.bodyAsString());
        assertEquals("−1", rated.bodyAsJsonObject().getString("gap"));

        HttpResponse<Buffer> again = put(API + "/people/" + priya + "/skills", RoleMatrix.MANAGER,
                new JsonObject().put("skill", "kafka").put("current", 3).put("needed", 3));

        assertEquals("Ready", again.bodyAsJsonObject().getString("gap"));
        assertEquals(rated.bodyAsJsonObject().getString("id"), again.bodyAsJsonObject().getString("id"), "same skill, any case");

        HttpResponse<Buffer> removed = api.delete(API + "/people/" + priya + "/skills/" + rated.bodyAsJsonObject().getString("id"),
                RoleMatrix.session(api, RoleMatrix.MANAGER));

        assertEquals(204, removed.statusCode());
    }

    @Test
    void aManagerNeverConfirmsTheirOwnMilestone() throws Exception
    {
        String rahul = api.queryOne("""
                INSERT INTO people (user_id, name, source, external_id)
                SELECT id, name, 'test', 'roadmap-self' FROM users WHERE lower(email) = 'rahul@pulse.demo'
                RETURNING id""").getString("id");

        try
        {
            JsonObject own = post(API + "/people/" + rahul + "/milestones", RoleMatrix.MANAGER,
                    new JsonObject().put("title", "Run the platform guild").put("when", "Q1 2027")).bodyAsJsonObject();

            HttpResponse<Buffer> res = post(API + "/milestones/" + own.getString("id") + "/confirm", RoleMatrix.MANAGER,
                    new JsonObject().put("version", own.getInteger("version")));

            assertEquals(422, res.statusCode(), res.bodyAsString());
            assertEquals("self_action_refused", TestApi.error(res).getString("code"));
        }
        finally
        {
            api.exec("DELETE FROM milestones WHERE person_id = '" + rahul + "'");

            api.exec("DELETE FROM people WHERE id = '" + rahul + "'");
        }
    }

    // ------------------------------------------------------------------ milestone completion

    @Test
    void anEmployeesProposalNotifiesTheirManager() throws Exception
    {
        JsonObject proposed = post(API + "/people/" + priya + "/milestones", RoleMatrix.EMPLOYEE,
                new JsonObject().put("title", "Write the on-call handbook").put("when", "Q2 2027")).bodyAsJsonObject();

        assertEquals("proposed", proposed.getString("status"));
        assertEquals(1, notices("roadmap.milestone_proposed", managerUser, proposed.getString("id")));
        assertEquals(0, notices("roadmap.milestone_proposed", priyaUser, proposed.getString("id")), "never the actor");
    }

    @Test
    void aMilestoneTheManagerAddsIsConfirmedAndNotifiesThePerson() throws Exception
    {
        JsonObject added = add("Own the release train");

        assertEquals("confirmed", added.getString("status"));
        assertEquals("Planned", added.getString("note"));
        assertNotNull(added.getString("confirmedAt"));
        assertEquals(1, notices("roadmap.milestone_added", priyaUser, added.getString("id")));
        assertEquals(1, api.count("SELECT count(*) FROM audit_log WHERE action = 'roadmap.milestone.confirmed' AND target_id = '"
                + added.getString("id") + "'"));

        // no Confirm item for the manager
        HttpResponse<Buffer> actions = api.get("/api/v1/action_center/items", RoleMatrix.session(api, RoleMatrix.MANAGER));

        assertFalse(actions.bodyAsJsonObject().getJsonArray("items").stream().map(i -> (JsonObject) i)
                .anyMatch(i -> i.getString("text").contains("Own the release train")), actions.bodyAsString());
    }

    @Test
    void theDoneRequestIsSentBackThenRequestedAgainAndConfirmed() throws Exception
    {
        JsonObject m = add("Migrate the alert rules to the new engine");

        String id = m.getString("id");

        // the person moves it to In progress and sets progress, but not the note
        assertEquals(403, patch(id, RoleMatrix.EMPLOYEE, new JsonObject().put("version", m.getInteger("version")).put("note", "On track"))
                .statusCode());

        m = ok(patch(id, RoleMatrix.EMPLOYEE, new JsonObject().put("version", m.getInteger("version")).put("stage", "now")
                .put("progressPct", 40)));

        assertEquals("now", m.getString("stage"));
        assertEquals(40, m.getInteger("progress"));

        // the manager sets the note; 120% is a field error
        HttpResponse<Buffer> tooMuch = patch(id, RoleMatrix.MANAGER, new JsonObject().put("version", m.getInteger("version"))
                .put("progressPct", 120));

        assertEquals(400, tooMuch.statusCode());
        assertEquals("progressPct", TestApi.error(tooMuch).getString("field"));

        m = ok(patch(id, RoleMatrix.MANAGER, new JsonObject().put("version", m.getInteger("version")).put("note", "On track")));

        assertEquals("On track", m.getString("note"));

        // only the person requests Done
        assertEquals(403, post(API + "/milestones/" + id + "/request-done", RoleMatrix.MANAGER,
                new JsonObject().put("version", m.getInteger("version"))).statusCode());

        m = ok(post(API + "/milestones/" + id + "/request-done", RoleMatrix.EMPLOYEE,
                new JsonObject().put("version", m.getInteger("version")).put("note", "Rolled out to both clusters")));

        assertEquals("Rolled out to both clusters", m.getJsonObject("doneRequest").getString("note"));
        assertEquals(1, notices("roadmap.done_requested", managerUser, id));

        // the manager's Action center lists the pending request (task 5.1)
        JsonObject item = doneRequestedItem(id);

        assertNotNull(item, "a Done-requested item while the request is pending");
        assertEquals("Done requested: Migrate the alert rules to the new engine (Q1 2027)", item.getString("text"));
        assertEquals("Medium", item.getString("priority"));
        assertEquals("Review", item.getString("button"));

        // a short reason is refused, a proper one sends it back
        HttpResponse<Buffer> shortReason = post(API + "/milestones/" + id + "/send-back", RoleMatrix.MANAGER,
                new JsonObject().put("version", m.getInteger("version")).put("reason", "Not yet"));

        assertEquals(400, shortReason.statusCode());
        assertEquals("reason", TestApi.error(shortReason).getString("field"));

        m = ok(post(API + "/milestones/" + id + "/send-back", RoleMatrix.MANAGER,
                new JsonObject().put("version", m.getInteger("version")).put("reason", "Rollout to the second cluster is still pending")));

        assertNull(m.getValue("doneRequest"));
        assertEquals("now", m.getString("stage"), "back to its previous stage");
        assertEquals("Rollout to the second cluster is still pending", m.getJsonObject("sentBack").getString("reason"));
        assertEquals(1, notices("roadmap.milestone_sent_back", priyaUser, id));
        assertNull(doneRequestedItem(id), "sending it back clears the Action center item");
        assertEquals("no_request", TestApi.error(post(API + "/milestones/" + id + "/send-back", RoleMatrix.MANAGER,
                new JsonObject().put("version", m.getInteger("version")).put("reason", "Nothing is pending here at all"))).getString("code"));

        // requesting again clears the send-back
        m = ok(post(API + "/milestones/" + id + "/request-done", RoleMatrix.EMPLOYEE, new JsonObject().put("version", m.getInteger("version"))));

        assertNull(m.getValue("sentBack"));
        assertNotNull(m.getValue("doneRequest"));
        assertEquals(2, notices("roadmap.done_requested", managerUser, id));
        assertNotNull(doneRequestedItem(id), "the new request is listed again");

        // the person never completes; the manager confirms Done
        assertEquals(403, post(API + "/milestones/" + id + "/complete", RoleMatrix.EMPLOYEE,
                new JsonObject().put("version", m.getInteger("version"))).statusCode());

        m = ok(post(API + "/milestones/" + id + "/complete", RoleMatrix.MANAGER, new JsonObject().put("version", m.getInteger("version"))));

        assertEquals("done", m.getString("stage"));
        assertEquals(100, m.getInteger("progress"));
        assertNull(m.getValue("doneRequest"));
        assertNotNull(m.getString("completedAt"));
        assertNotNull(m.getString("completedByName"));
        assertEquals(1, notices("roadmap.milestone_done", priyaUser, id));
        assertNull(doneRequestedItem(id), "confirming Done clears the Action center item");

        for (String action : new String[] {"roadmap.milestone.updated", "roadmap.milestone.done_requested", "roadmap.milestone.sent_back",
                "roadmap.milestone.completed"})
        {
            assertTrue(api.count("SELECT count(*) FROM audit_log WHERE action = '" + action + "' AND target_id = '" + id + "'") >= 1, action);
        }

        // a Done milestone takes no further updates or requests
        assertEquals("already_done", TestApi.error(post(API + "/milestones/" + id + "/request-done", RoleMatrix.EMPLOYEE,
                new JsonObject().put("version", m.getInteger("version")))).getString("code"));
        assertEquals("already_done", TestApi.error(patch(id, RoleMatrix.MANAGER,
                new JsonObject().put("version", m.getInteger("version")).put("progressPct", 50))).getString("code"));
    }

    @Test
    void theManagerMarksDoneDirectlyAndStaleOrUnagreedWritesAreRefused() throws Exception
    {
        JsonObject m = add("Retire the legacy metrics exporter");

        String id = m.getString("id");

        HttpResponse<Buffer> stale = post(API + "/milestones/" + id + "/complete", RoleMatrix.MANAGER,
                new JsonObject().put("version", m.getInteger("version") + 1));

        assertEquals(409, stale.statusCode());
        assertEquals("stale_version", TestApi.error(stale).getString("code"));
        assertEquals(409, patch(id, RoleMatrix.MANAGER, new JsonObject().put("version", m.getInteger("version") + 1).put("progressPct", 10))
                .statusCode());

        m = ok(post(API + "/milestones/" + id + "/complete", RoleMatrix.MANAGER, new JsonObject().put("version", m.getInteger("version"))));

        assertEquals("done", m.getString("stage"));
        assertEquals(100, m.getInteger("progress"));
        assertEquals(1, notices("roadmap.milestone_done", priyaUser, id));

        // a proposed milestone is not agreed yet
        JsonObject proposed = post(API + "/people/" + priya + "/milestones", RoleMatrix.EMPLOYEE,
                new JsonObject().put("title", "Speak at the internal tech talk").put("when", "Q3 2027")).bodyAsJsonObject();

        HttpResponse<Buffer> early = post(API + "/milestones/" + proposed.getString("id") + "/request-done", RoleMatrix.EMPLOYEE,
                new JsonObject().put("version", proposed.getInteger("version")));

        assertEquals(422, early.statusCode());
        assertEquals("not_confirmed", TestApi.error(early).getString("code"));

        // the person can't send stage done
        HttpResponse<Buffer> done = patch(proposed.getString("id"), RoleMatrix.EMPLOYEE,
                new JsonObject().put("version", proposed.getInteger("version")).put("stage", "done"));

        assertEquals(400, done.statusCode());
        assertEquals("stage", TestApi.error(done).getString("field"));
    }

    @Test
    void aPeerIsRefusedAndAManagerCannotCompleteOrTargetTheirOwnRoadMap() throws Exception
    {
        JsonObject m = add("Document the capacity model");

        JsonObject version = new JsonObject().put("version", m.getInteger("version"));

        // a peer: refused by permission, and the milestone is not even visible to them (no existence leak)
        assertEquals(403, post(API + "/milestones/" + m.getString("id") + "/complete", RoleMatrix.PEER, version).statusCode());
        assertEquals(403, put(API + "/people/" + priya + "/promotion-target", RoleMatrix.PEER, target("L3", null, null)).statusCode());
        assertEquals(404, patch(m.getString("id"), RoleMatrix.PEER, version.copy().put("progressPct", 10)).statusCode());

        String rahul = api.queryOne("""
                INSERT INTO people (user_id, name, source, external_id)
                SELECT id, name, 'test', 'roadmap-self-complete' FROM users WHERE lower(email) = 'rahul@pulse.demo'
                RETURNING id""").getString("id");

        try
        {
            JsonObject own = post(API + "/people/" + rahul + "/milestones", RoleMatrix.MANAGER,
                    new JsonObject().put("title", "Grow two tech leads").put("when", "Q2 2027")).bodyAsJsonObject();

            assertEquals("proposed", own.getString("status"), "not confirmed on one's own road map");

            api.exec("UPDATE milestones SET status = 'confirmed' WHERE id = '" + own.getString("id") + "'");

            HttpResponse<Buffer> complete = post(API + "/milestones/" + own.getString("id") + "/complete", RoleMatrix.MANAGER,
                    new JsonObject().put("version", own.getInteger("version")));

            assertEquals(422, complete.statusCode(), complete.bodyAsString());
            assertEquals("self_action_refused", TestApi.error(complete).getString("code"));

            HttpResponse<Buffer> target = put(API + "/people/" + rahul + "/promotion-target", RoleMatrix.MANAGER, target("L5", null, null));

            assertEquals(422, target.statusCode(), target.bodyAsString());
            assertEquals("self_action_refused", TestApi.error(target).getString("code"));
            assertEquals(0, api.count("SELECT count(*) FROM promotion_targets WHERE person_id = '" + rahul + "'"));
        }
        finally
        {
            api.exec("DELETE FROM milestones WHERE person_id = '" + rahul + "'");

            api.exec("DELETE FROM people WHERE id = '" + rahul + "'");
        }
    }

    @Test
    void theManagerSetsChangesAndClearsThePromotionTarget() throws Exception
    {
        String path = API + "/people/" + priya + "/promotion-target";

        try
        {
            JsonObject seeded = get(API + "/people/" + priya, RoleMatrix.MANAGER).getJsonObject("promotionTarget");

            assertEquals("L4", seeded.getString("level"));
            assertEquals("2027-04", seeded.getString("on"));

            // invalid input is a field error
            assertField(put(path, RoleMatrix.MANAGER, target("L7", seeded.getInteger("version"), null)), "targetLevel");
            assertField(put(path, RoleMatrix.MANAGER, target("L3", seeded.getInteger("version"), "plat-2231")), "crossTeamEpicKey");
            assertField(put(path, RoleMatrix.MANAGER, target("L3", seeded.getInteger("version"), null).put("targetOn", "2026-07")),
                    "targetOn");

            // a target exists: a missing or stale version is a conflict
            assertEquals(409, put(path, RoleMatrix.MANAGER, target("L3", null, null)).statusCode());
            assertEquals(409, put(path, RoleMatrix.MANAGER, target("L3", seeded.getInteger("version") + 1, null)).statusCode());

            // the person may not set their own; the manager sets L3 and Priya is notified
            assertEquals(403, put(path, RoleMatrix.EMPLOYEE, target("L3", seeded.getInteger("version"), null)).statusCode());

            long before = notices("roadmap.promotion_target_set", priyaUser, null);

            JsonObject set = ok(put(path, RoleMatrix.MANAGER, target("L3", seeded.getInteger("version"), null)));

            assertEquals("L3", set.getString("level"));
            assertEquals(before + 1, notices("roadmap.promotion_target_set", priyaUser, null));

            JsonObject readiness = get(API + "/people/" + priya, RoleMatrix.EMPLOYEE).getJsonObject("readiness");

            assertEquals("L3", readiness.getJsonObject("target").getString("level"));
            assertEquals("2027-04-01", readiness.getJsonObject("target").getString("targetOn"));
            assertEquals("Open", criterion(readiness, "epic").getString("status"));

            // recording an epic key meets the criterion; the old version is stale now
            assertEquals(409, put(path, RoleMatrix.MANAGER, target("L3", seeded.getInteger("version"), "PLAT-2231")).statusCode());

            ok(put(path, RoleMatrix.MANAGER, target("L3", set.getInteger("version"), "PLAT-2231")));

            assertEquals("Met", criterion(get(API + "/people/" + priya, RoleMatrix.EMPLOYEE).getJsonObject("readiness"), "epic")
                    .getString("status"));

            // clearing: no target, the criteria stay listed
            assertEquals(204, delete(path, RoleMatrix.MANAGER).statusCode());
            assertEquals(204, delete(path, RoleMatrix.MANAGER).statusCode(), "idempotent");

            JsonObject cleared = get(API + "/people/" + priya, RoleMatrix.EMPLOYEE);

            assertNull(cleared.getValue("promotionTarget"));
            assertEquals(Boolean.TRUE, cleared.getJsonObject("readiness").getJsonObject("target").getBoolean("notApplicable"),
                    "no target (the calc service sends null as not applicable)");
            assertEquals(4, cleared.getJsonObject("readiness").getJsonArray("criteria").size());
            assertEquals(1, api.count("SELECT count(*) FROM audit_log WHERE action = 'roadmap.promotion_target.cleared' AND target_id = '"
                    + priya + "'"));
        }
        finally
        {
            // put the seeded target back through the API, so the cached readiness follows
            delete(path, RoleMatrix.MANAGER);

            ok(put(path, RoleMatrix.MANAGER, new JsonObject().put("targetLevel", "L4").put("targetTitle", "Senior Engineer")
                    .put("targetOn", "2027-04")));
        }
    }

    // ------------------------------------------------------------------ helpers

    /**
     * The manager's Action center item for a Done request on this milestone, or null.
     */
    private static JsonObject doneRequestedItem(String milestoneId) throws Exception
    {
        HttpResponse<Buffer> res = api.get("/api/v1/action_center/items", RoleMatrix.session(api, RoleMatrix.MANAGER));

        assertEquals(200, res.statusCode(), res.bodyAsString());

        return res.bodyAsJsonObject().getJsonArray("items").stream().map(i -> (JsonObject) i)
                .filter(i -> MilestoneActionProvider.DONE_REQUESTED.equals(i.getString("key")))
                .filter(i -> milestoneId.equals(i.getJsonObject("target").getString("id")))
                .findFirst().orElse(null);
    }

    private static JsonObject criterion(JsonObject readiness, String key)
    {
        return readiness.getJsonArray("criteria").stream().map(c -> (JsonObject) c).filter(c -> key.equals(c.getString("key")))
                .findFirst().orElseThrow();
    }

    private static JsonObject skill(JsonArray skills, String name)
    {
        return skills.stream().map(s -> (JsonObject) s).filter(s -> name.equals(s.getString("skill"))).findFirst().orElseThrow();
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

    private static HttpResponse<Buffer> put(String path, String email, JsonObject body) throws Exception
    {
        return api.put(path, RoleMatrix.session(api, email), body);
    }

    private static HttpResponse<Buffer> patch(String milestoneId, String email, JsonObject body) throws Exception
    {
        return api.patch(API + "/milestones/" + milestoneId, RoleMatrix.session(api, email), body);
    }

    private static HttpResponse<Buffer> delete(String path, String email) throws Exception
    {
        return api.delete(path, RoleMatrix.session(api, email));
    }

    private static JsonObject ok(HttpResponse<Buffer> res)
    {
        assertEquals(200, res.statusCode(), res.bodyAsString());

        return res.bodyAsJsonObject();
    }

    private static void assertField(HttpResponse<Buffer> res, String field)
    {
        assertEquals(400, res.statusCode(), res.bodyAsString());
        assertEquals(field, TestApi.error(res).getString("field"));
    }

    /**
     * The manager adds a milestone to Priya's road map (created confirmed).
     */
    private static JsonObject add(String title) throws Exception
    {
        HttpResponse<Buffer> res = post(API + "/people/" + priya + "/milestones", RoleMatrix.MANAGER,
                new JsonObject().put("title", title).put("when", "Q1 2027"));

        assertEquals(201, res.statusCode(), res.bodyAsString());

        return res.bodyAsJsonObject();
    }

    private static JsonObject target(String level, Integer version, String epicKey)
    {
        JsonObject body = new JsonObject().put("targetLevel", level).put("targetTitle", "Senior Engineer").put("targetOn", "2027-04");

        if (version != null)
        {
            body.put("version", version);
        }

        if (epicKey != null)
        {
            body.put("crossTeamEpicKey", epicKey);
        }

        return body;
    }

    /**
     * Notifications of {@code kind} to {@code userId}, for one milestone when {@code milestoneId} is given.
     */
    private static long notices(String kind, String userId, String milestoneId) throws Exception
    {
        return api.count("SELECT count(*) FROM notifications WHERE kind = '" + kind + "' AND user_id = '" + userId + "'"
                + (milestoneId == null ? "" : " AND link LIKE '%milestone=" + milestoneId + "%'"));
    }
}
