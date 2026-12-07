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
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Task 15.2: the road map on a real server with the Track 2 demo seed and "today" pinned to 28 Sep 2026:
 * the scenarios of spec growth/roadmap (propose to Proposed with the manager's Action center item, the
 * manager confirms, promotion readiness from the calc service, the skills gap, a peer refused) and
 * separation of duties. The criteria maths is in {@code PromotionReadinessTest}.
 *
 * <p>Change roadmap-milestone-completion (task 4.5): notifications on propose and add, milestone progress,
 * the Done request with its send-back and confirm, Mark done directly, the error codes, and the promotion
 * target (on Anjali, so Priya's seeded target stays as the readiness test expects).
 */
class RoadmapRoutesTest
{

    private static final int PORT = 18_290;

    private static final String API = "/api/v1/roadmap";

    private static TestApi api;

    private static String priya;

    @BeforeAll
    static void start() throws Exception
    {
        api = TestApi.start(PORT, new JsonObject().put("today", "2026-09-28"), "work", "pull_requests", "bugs", "effort", "progress",
                "okrs", "roadmap", "action_center");

        priya = api.queryOne("SELECT id FROM people WHERE source = 'seed' AND external_id = 'ps'").getString("id");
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

    // ------------------------------------------------------------------ milestone completion (task 4.5)

    @Test
    void anEmployeesProposalNotifiesTheirManager() throws Exception
    {
        JsonObject proposed = post(API + "/people/" + priya + "/milestones", RoleMatrix.EMPLOYEE,
                new JsonObject().put("title", "Write the on-call runbook").put("when", "Q2 2027")).bodyAsJsonObject();

        assertEquals("proposed", proposed.getString("status"));
        assertEquals(1, notifications(RoleMatrix.MANAGER, "roadmap.milestone_proposed", proposed.getString("id")));
        assertEquals(0, notifications(RoleMatrix.EMPLOYEE, "roadmap.milestone_proposed", proposed.getString("id")), "not the actor");
    }

    @Test
    void aManagerAddedMilestoneIsConfirmedAndNotifiesThePerson() throws Exception
    {
        JsonObject added = add("Own the tracing rollout");

        assertEquals("confirmed", added.getString("status"));
        assertEquals("Planned", added.getString("note"));
        assertEquals(1, notifications(RoleMatrix.EMPLOYEE, "roadmap.milestone_added", added.getString("id")));
        assertEquals(1, api.count("SELECT count(*) FROM audit_log WHERE action = 'roadmap.milestone.confirmed' AND target_id = '"
                + added.getString("id") + "'"));

        HttpResponse<Buffer> actions = api.get("/api/v1/action_center/items", RoleMatrix.session(api, RoleMatrix.MANAGER));

        assertFalse(actions.bodyAsJsonObject().getJsonArray("items").stream().map(i -> (JsonObject) i)
                .anyMatch(i -> "roadmap.milestone-proposed".equals(i.getString("key")) && i.getString("text").contains("Own the tracing rollout")),
                "no Confirm item for a milestone the manager added");
    }

    @Test
    void theDoneRequestIsSentBackThenRequestedAgainAndConfirmed() throws Exception
    {
        JsonObject milestone = add("Roll out the new ingest path");

        String id = milestone.getString("id");

        String path = API + "/milestones/" + id;

        // the person moves it to In progress; only the manager sets the note, and Done has its own action
        JsonObject updated = ok(patch(path, RoleMatrix.EMPLOYEE, new JsonObject().put("version", milestone.getInteger("version"))
                .put("stage", "now").put("progressPct", 40)));

        assertEquals("now", updated.getString("stage"));
        assertEquals(40, updated.getInteger("progress"));
        assertEquals(403, patch(path, RoleMatrix.EMPLOYEE, new JsonObject().put("version", updated.getInteger("version"))
                .put("note", "On track")).statusCode());
        assertEquals(400, patch(path, RoleMatrix.EMPLOYEE, new JsonObject().put("version", updated.getInteger("version"))
                .put("stage", "done")).statusCode());
        assertEquals(400, patch(path, RoleMatrix.MANAGER, new JsonObject().put("version", updated.getInteger("version"))
                .put("progressPct", 120)).statusCode());

        updated = ok(patch(path, RoleMatrix.MANAGER, new JsonObject().put("version", updated.getInteger("version")).put("note", "On track")));

        assertEquals("On track", updated.getString("note"));

        // request -> send back
        JsonObject requested = ok(post(path + "/request-done", RoleMatrix.EMPLOYEE, new JsonObject()
                .put("version", updated.getInteger("version")).put("note", "Both clusters are on the new path")));

        assertEquals("Both clusters are on the new path", requested.getJsonObject("doneRequest").getString("note"));
        assertEquals(1, notifications(RoleMatrix.MANAGER, "roadmap.done_requested", id));
        assertEquals(0, api.count("SELECT count(*) FROM notifications WHERE text LIKE '%Both clusters%'"), "the note stays on the road map");

        HttpResponse<Buffer> shortReason = post(path + "/send-back", RoleMatrix.MANAGER, new JsonObject()
                .put("version", requested.getInteger("version")).put("reason", "Not yet"));

        assertEquals(400, shortReason.statusCode());
        assertEquals("reason", TestApi.error(shortReason).getString("field"));

        JsonObject sentBack = ok(post(path + "/send-back", RoleMatrix.MANAGER, new JsonObject()
                .put("version", requested.getInteger("version")).put("reason", "Rollout to the second cluster is still pending")));

        assertEquals("now", sentBack.getString("stage"), "back to its previous stage");
        assertEquals(null, sentBack.getValue("doneRequest"));
        assertEquals("Rollout to the second cluster is still pending", sentBack.getJsonObject("sentBack").getString("reason"));
        assertEquals(1, notifications(RoleMatrix.EMPLOYEE, "roadmap.milestone_sent_back", id));

        // request again -> the person can't complete; a stale version is a conflict; the manager confirms
        JsonObject again = ok(post(path + "/request-done", RoleMatrix.EMPLOYEE, new JsonObject().put("version", sentBack.getInteger("version"))));

        assertEquals(null, again.getValue("sentBack"), "a new request clears the send-back");
        assertEquals(2, notifications(RoleMatrix.MANAGER, "roadmap.done_requested", id));

        assertEquals(403, post(path + "/complete", RoleMatrix.EMPLOYEE, new JsonObject().put("version", again.getInteger("version"))).statusCode());

        HttpResponse<Buffer> stale = post(path + "/complete", RoleMatrix.MANAGER, new JsonObject().put("version", again.getInteger("version") - 1));

        assertEquals(409, stale.statusCode());
        assertEquals("stale_version", TestApi.error(stale).getString("code"));

        JsonObject done = ok(post(path + "/complete", RoleMatrix.MANAGER, new JsonObject().put("version", again.getInteger("version"))));

        assertEquals("done", done.getString("stage"));
        assertEquals(100, done.getInteger("progress"));
        assertEquals(null, done.getValue("doneRequest"));
        assertTrue(done.getString("completedAt") != null && done.getString("completedByName") != null, done.encode());
        assertEquals(1, notifications(RoleMatrix.EMPLOYEE, "roadmap.milestone_done", id));

        for (String event : new String[] {"updated", "done_requested", "sent_back", "completed"})
        {
            assertTrue(api.count("SELECT count(*) FROM audit_log WHERE action = 'roadmap.milestone." + event + "' AND target_id = '" + id + "'") >= 1,
                    event);
        }

        // a Done milestone takes no further updates or requests
        assertEquals("already_done", TestApi.error(patch(path, RoleMatrix.MANAGER, new JsonObject().put("version", done.getInteger("version"))
                .put("progressPct", 50))).getString("code"));
        assertEquals("already_done", TestApi.error(post(path + "/request-done", RoleMatrix.EMPLOYEE,
                new JsonObject().put("version", done.getInteger("version")))).getString("code"));
    }

    @Test
    void theManagerMarksDoneDirectlyAndRequestsNeedAConfirmedMilestone() throws Exception
    {
        JsonObject milestone = add("Present the ingest design review");

        String path = API + "/milestones/" + milestone.getString("id");

        assertEquals("no_request", TestApi.error(post(path + "/send-back", RoleMatrix.MANAGER, new JsonObject()
                .put("version", milestone.getInteger("version")).put("reason", "Nothing was requested here"))).getString("code"));

        JsonObject done = ok(post(path + "/complete", RoleMatrix.MANAGER, new JsonObject().put("version", milestone.getInteger("version"))));

        assertEquals("done", done.getString("stage"));
        assertEquals(1, notifications(RoleMatrix.EMPLOYEE, "roadmap.milestone_done", milestone.getString("id")));

        JsonObject proposed = post(API + "/people/" + priya + "/milestones", RoleMatrix.EMPLOYEE,
                new JsonObject().put("title", "Pair on the billing migration").put("when", "Q3 2027")).bodyAsJsonObject();

        HttpResponse<Buffer> early = post(API + "/milestones/" + proposed.getString("id") + "/request-done", RoleMatrix.EMPLOYEE,
                new JsonObject().put("version", proposed.getInteger("version")));

        assertEquals(422, early.statusCode());
        assertEquals("not_confirmed", TestApi.error(early).getString("code"));
    }

    @Test
    void aPeerIsRefusedOnAnotherRoadMap() throws Exception
    {
        JsonObject milestone = add("Lead the incident review guild");

        String path = API + "/milestones/" + milestone.getString("id");

        JsonObject version = new JsonObject().put("version", milestone.getInteger("version"));

        assertEquals(403, patch(path, RoleMatrix.PEER, version.copy().put("progressPct", 10)).statusCode());
        assertEquals(403, post(path + "/request-done", RoleMatrix.PEER, version).statusCode());
        assertEquals(403, post(path + "/complete", RoleMatrix.PEER, version).statusCode());
        assertEquals(403, put(API + "/people/" + priya + "/promotion-target", RoleMatrix.PEER, target("L5", "Principal", "2027-06", null))
                .statusCode());
    }

    @Test
    void aManagerCannotCompleteOrSetATargetOnTheirOwnRoadMap() throws Exception
    {
        String rahul = api.queryOne("""
                INSERT INTO people (user_id, name, source, external_id)
                SELECT id, name, 'test', 'roadmap-self-done' FROM users WHERE lower(email) = 'rahul@pulse.demo'
                RETURNING id""").getString("id");

        try
        {
            JsonObject own = post(API + "/people/" + rahul + "/milestones", RoleMatrix.MANAGER,
                    new JsonObject().put("title", "Mentor two new leads").put("when", "Q2 2027")).bodyAsJsonObject();

            assertEquals("proposed", own.getString("status"), "on their own road map a manager proposes like anyone");

            api.exec("UPDATE milestones SET status = 'confirmed', confirmed_at = now() WHERE id = '" + own.getString("id") + "'");

            HttpResponse<Buffer> complete = post(API + "/milestones/" + own.getString("id") + "/complete", RoleMatrix.MANAGER,
                    new JsonObject().put("version", own.getInteger("version")));

            assertEquals("self_action_refused", TestApi.error(complete).getString("code"));

            HttpResponse<Buffer> target = put(API + "/people/" + rahul + "/promotion-target", RoleMatrix.MANAGER,
                    target("L5", "Director", "2027-06", null));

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
        String anjali = api.queryOne("""
                SELECT p.id FROM people p JOIN users u ON u.id = p.user_id WHERE lower(u.email) = 'anjali@pulse.demo'""").getString("id");

        String path = API + "/people/" + anjali + "/promotion-target";

        api.exec("DELETE FROM promotion_targets WHERE person_id = '" + anjali + "'");

        try
        {
            HttpResponse<Buffer> level = put(path, RoleMatrix.MANAGER, target("L7", "Senior Engineer", "2027-04", null));

            assertEquals(400, level.statusCode());
            assertEquals("targetLevel", TestApi.error(level).getString("field"));

            HttpResponse<Buffer> epic = put(path, RoleMatrix.MANAGER, target("L3", "Senior Engineer", "2027-04", "plat 12"));

            assertEquals(400, epic.statusCode());
            assertEquals("crossTeamEpicKey", TestApi.error(epic).getString("field"));

            assertEquals(400, put(path, RoleMatrix.MANAGER, target("L3", "Senior Engineer", "2026-07", null)).statusCode(),
                    "more than a month in the past");

            // set: readiness shows it, the epic criterion stays Open, the person is notified
            JsonObject set = ok(put(path, RoleMatrix.MANAGER, target("L3", "Senior Engineer", "2027-04", null)));

            assertEquals("2027-04", set.getString("on"));

            JsonObject roadmap = get(API + "/people/" + anjali, RoleMatrix.MANAGER);

            assertEquals("L3", roadmap.getJsonObject("promotionTarget").getString("level"));
            assertEquals("L3", roadmap.getJsonObject("readiness").getJsonObject("target").getString("level"));
            assertEquals("Open", criterion(roadmap.getJsonObject("readiness"), "epic").getString("status"));
            assertTrue(roadmap.getJsonObject("can").getBoolean("setTarget"));
            assertEquals(1, api.count("""
                    SELECT count(*) FROM notifications n JOIN users u ON u.id = n.user_id
                    WHERE lower(u.email) = 'anjali@pulse.demo' AND n.kind = 'roadmap.promotion_target_set'
                      AND n.text = 'Promotion target set: L3 · Senior Engineer · Apr 2027'"""));

            // change: without the current version (or with an old one) it is a conflict
            HttpResponse<Buffer> missing = put(path, RoleMatrix.MANAGER, target("L4", "Staff Engineer", "2027-10", "PLAT-1234"));

            assertEquals(409, missing.statusCode());
            assertEquals("stale_version", TestApi.error(missing).getString("code"));

            JsonObject changed = ok(put(path, RoleMatrix.MANAGER, target("L4", "Staff Engineer", "2027-10", "PLAT-1234")
                    .put("version", set.getInteger("version"))));

            assertEquals(set.getInteger("version") + 1, changed.getInteger("version"));
            assertEquals(409, put(path, RoleMatrix.MANAGER, target("L4", "Staff Engineer", "2027-11", null)
                    .put("version", set.getInteger("version"))).statusCode());
            assertEquals("Met", criterion(get(API + "/people/" + anjali, RoleMatrix.MANAGER).getJsonObject("readiness"), "epic")
                    .getString("status"), "an epic key is recorded");

            // clear: idempotent, and readiness shows no target
            assertEquals(204, api.delete(path, RoleMatrix.session(api, RoleMatrix.MANAGER)).statusCode());
            assertEquals(204, api.delete(path, RoleMatrix.session(api, RoleMatrix.MANAGER)).statusCode());

            roadmap = get(API + "/people/" + anjali, RoleMatrix.MANAGER);

            assertEquals(null, roadmap.getValue("promotionTarget"));
            Object cleared = roadmap.getJsonObject("readiness").getValue("target");

            assertTrue(cleared == null || ((JsonObject) cleared).getString("level") == null, "readiness shows no target: " + cleared);
            assertEquals(1, api.count("SELECT count(*) FROM audit_log WHERE action = 'roadmap.promotion_target.cleared' AND target_id = '"
                    + anjali + "'"), "a second clear records nothing");
        }
        finally
        {
            api.exec("DELETE FROM promotion_targets WHERE person_id = '" + anjali + "'");
        }
    }

    // ------------------------------------------------------------------ helpers

    /** A milestone the manager adds to Priya's road map (confirmed at once). */
    private static JsonObject add(String title) throws Exception
    {
        HttpResponse<Buffer> res = post(API + "/people/" + priya + "/milestones", RoleMatrix.MANAGER,
                new JsonObject().put("title", title).put("when", "Q1 2027"));

        assertEquals(201, res.statusCode(), res.bodyAsString());

        return res.bodyAsJsonObject();
    }

    private static JsonObject target(String level, String title, String on, String epicKey)
    {
        JsonObject body = new JsonObject().put("targetLevel", level).put("targetTitle", title).put("targetOn", on);

        return epicKey == null ? body : body.put("crossTeamEpicKey", epicKey);
    }

    /** Notifications of {@code kind} for the user with {@code email} that link to the milestone. */
    private static long notifications(String email, String kind, String milestoneId) throws Exception
    {
        return api.count("SELECT count(*) FROM notifications n JOIN users u ON u.id = n.user_id WHERE lower(u.email) = '" + email
                + "' AND n.kind = '" + kind + "' AND n.link LIKE '%milestone=" + milestoneId + "'");
    }

    private static JsonObject ok(HttpResponse<Buffer> res)
    {
        assertEquals(200, res.statusCode(), res.bodyAsString());

        return res.bodyAsJsonObject();
    }

    private static HttpResponse<Buffer> patch(String path, String email, JsonObject body) throws Exception
    {
        return api.patch(path, RoleMatrix.session(api, email), body);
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
}
