package com.pulse.modules.work;

import com.pulse.calc.core.CalcService;
import com.pulse.calc.core.FormulaRegistry;
import com.pulse.calc.core.PulseClock;
import com.pulse.platform.live.LoopbackFlag;
import com.pulse.platform.live.testkit.LiveMockServer;
import com.pulse.platform.secrets.SecretBox;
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

import java.time.Clock;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tasks 4.1–4.3 (change jira-hygiene-and-slippage, design.md decision 6): the Jira violations section, the review
 * endpoint with its nudge, and the drawer's slippage, on a real server. A real Jira Sync now ingests
 * {@code live-fixtures/jira-hygiene/} and {@link HygieneRefresh} fills the tables; "today" is Fri 20 Mar 2026, with
 * Slack connected by the Integrations seed.
 * <ul>
 *   <li>Person A is Priya (the Employee), a report of Rahul (the Manager): PROJ-101 late silent push, PROJ-121 push,
 *       PROJ-114 Waiting without a comment;</li>
 *   <li>Person C is a person outside Rahul's reports (every seeded person reports to him): the WIP run;</li>
 *   <li>Person D is a person of Rahul's own account: PROJ-109..113.</li>
 * </ul>
 * The tests run in order on the same rows.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class JiraViolationReviewTest
{
    private static final int PORT = 18_422;

    private static final String TODAY = "2026-03-20";

    private static final String API = "/api/v1/work";

    private static final String SECRET = "jira-Review-Password-Plain-422";

    private static TestApi api;

    private static LiveMockServer mock;

    private static String priya;

    @BeforeAll
    static void start() throws Exception
    {
        api = TestApi.start(PORT, new JsonObject()
                        .put(SecretBox.CONFIG_KEY, SecretBox.generateKey())
                        .put(LoopbackFlag.CONFIG_KEY, true)
                        .put("today", TODAY)
                        .put("calc.closePeriods", false),
                "work", "pull_requests", "bugs", "effort", "progress", "integrations", "rules", "connectors", "action_center");

        TestApi.Session admin = RoleMatrix.session(api, RoleMatrix.ADMIN);

        mock = TestApi.await(LiveMockServer.start(api.vertx(), "jira-hygiene"));

        priya = personOf(RoleMatrix.EMPLOYEE);

        String rahulUser = api.queryOne("SELECT id::text AS id FROM users WHERE lower(email) = 'rahul@pulse.demo'")
                .getString("id");

        String rahul = api.queryOne("INSERT INTO people (user_id, name, source, external_id) VALUES ('" + rahulUser
                + "', 'Rahul', 'test', 'hygiene-rahul') RETURNING id::text AS id").getString("id");

        // every seeded person reports to Rahul: the outsider is a person with no reporting line
        String outsider = api.queryOne("INSERT INTO people (name, source, external_id) VALUES ('Outsider', 'test',"
                + " 'hygiene-outsider') RETURNING id::text AS id").getString("id");

        String other = api.queryOne("SELECT p.id::text AS id FROM people p WHERE p.source = 'seed'"
                + " AND p.id NOT IN ('" + priya + "', '" + outsider + "') ORDER BY p.external_id LIMIT 1").getString("id");

        link("person.a", priya);
        link("person.b", other);
        link("person.c", outsider);
        link("person.d", rahul);

        JsonObject values = new JsonObject()
                .put("config", new JsonObject()
                        .put("baseUrl", mock.baseUrl())
                        .put("authMode", "basic")
                        .put("username", "pulse.readonly")
                        .put("projectKeys", new JsonArray().add("PROJ"))
                        .put("storyPointsField", "customfield_10111")
                        .put("sprintField", "customfield_10108")
                        .put("devStartField", "customfield_10200")
                        .put("devEndField", "customfield_10201"))
                .put("secret", SECRET);

        JsonObject tested = ok(api.post("/api/v1/integrations/jira/test", admin, values));

        ok(api.put("/api/v1/integrations/jira/connection", admin, values.copy().put("proof", tested.getString("proof"))));

        ok(api.post("/api/v1/integrations/jira/sync", admin, new JsonObject()));

        CalcService calc = new CalcService(api.sql(), PulseClock.of(Clock.systemUTC(), TODAY, false), FormulaRegistry.discover());

        TestApi.await(new HygieneRefresh(api.vertx(), api.sql(), calc).run());
    }

    @AfterAll
    static void stop() throws Exception
    {
        if (mock != null)
        {
            mock.close();
        }

        if (api != null)
        {
            api.close();
        }
    }

    // ------------------------------------------------------------------ helpers

    private static String personOf(String email) throws Exception
    {
        return api.queryOne("SELECT p.id::text AS id FROM people p JOIN users u ON u.id = p.user_id"
                + " WHERE lower(u.email) = '" + email + "'").getString("id");
    }

    /** The review notifications of the violation's person about it, oldest first: {text, link}. */
    private static List<JsonObject> reviewNotices(JsonObject violation, String key) throws Exception
    {
        List<JsonObject> out = new java.util.ArrayList<>();

        TestApi.await(api.sql().queryList("SELECT n.text, n.link FROM notifications n JOIN people p ON p.user_id = n.user_id"
                + " JOIN jira_violations v ON v.person_id = p.id WHERE v.id = '" + violation.getString("id") + "'"
                + " AND n.kind = 'work.violation_reviewed'"
                + (key == null ? "" : " AND n.text LIKE '%" + key + " %'")
                + " ORDER BY n.created_at")).forEach(r -> out.add((JsonObject) r));

        return out;
    }

    private static void link(String login, String person) throws Exception
    {
        api.exec("INSERT INTO external_accounts (person_id, tool, tool_account_id, login) VALUES ('" + person
                + "', 'jira', '" + login + "', '" + login + "')");
    }

    private static JsonObject ok(HttpResponse<Buffer> res)
    {
        assertEquals(200, res.statusCode(), res.bodyAsString());

        return res.bodyAsJsonObject();
    }

    private static JsonObject section(String email, String query) throws Exception
    {
        return ok(api.get(API + "/people/" + priya + "/jira-violations" + query, RoleMatrix.session(api, email)));
    }

    /** The row of {@code rule} on {@code key} ({@code null}: the WIP run): {@code {id, version}}. */
    private static JsonObject row(String rule, String key) throws Exception
    {
        return api.queryOne("SELECT v.id::text AS id, v.version, v.review_status AS status, v.review_note AS note"
                + " FROM jira_violations v LEFT JOIN issues i ON i.id = v.issue_id WHERE v.rule = '" + rule + "' AND "
                + (key == null ? "v.issue_id IS NULL" : "i.key = '" + key + "'"));
    }

    private static HttpResponse<Buffer> review(String email, JsonObject row, JsonObject body) throws Exception
    {
        return api.post(API + "/jira-violations/" + row.getString("id") + "/review", RoleMatrix.session(api, email),
                body.copy().put("version", body.containsKey("version") ? body.getInteger("version") : row.getInteger("version")));
    }

    private static String error(HttpResponse<Buffer> res)
    {
        return res.bodyAsJsonObject().getJsonObject("error").getString("code");
    }

    private static List<String> keys(JsonArray items)
    {
        return items.stream().map(JsonObject.class::cast)
                .map(i -> i.getString("rule") + ":" + i.getString("issueKey", "-")).toList();
    }

    /** The Jira hygiene items of Rahul's Do today list, as {@code "priority text"}. */
    private static List<String> doToday() throws Exception
    {
        JsonArray items = ok(api.get("/api/v1/action_center/items", RoleMatrix.session(api, RoleMatrix.MANAGER)))
                .getJsonArray("items");

        return items.stream().map(JsonObject.class::cast)
                .filter(i -> "Jira hygiene".equals(i.getString("source")))
                .map(i -> i.getString("priority") + " " + i.getString("personName") + ": " + i.getString("text")).toList();
    }

    // ------------------------------------------------------------------ 5.2 Action Center (before any review)

    @Test
    @Order(0)
    void doTodayRaisesThePushesAndTheGroupedItem() throws Exception
    {
        String priyaName = api.queryOne("SELECT name FROM people WHERE id = '" + priya + "'").getString("name");

        // PROJ-101 and PROJ-121 late and silent (121 moved on 11 Mar, after its 10 Mar deadline); PROJ-114 and
        // PROJ-102's on-time commented push are her other violations, and Person B's two commented PROJ-120 pushes
        // his; Rahul's own rows (Person D) and the outsider's run are not his reports. A Medium push is covered by
        // JiraHygieneActionProviderTest.
        assertEquals(List.of(
                "High " + priyaName + ": PROJ-101 · End Time (Dev) 10 Mar → 17 Mar · push 1 · late, silent",
                "High " + priyaName + ": PROJ-121 · End Time (Dev) 10 Mar → 18 Mar · push 1 · late, silent",
                "Low " + personB() + ": 2 Jira hygiene violations to review",
                "Low " + priyaName + ": 2 Jira hygiene violations to review"), doToday());

        JsonObject push = ok(api.get("/api/v1/action_center/items", RoleMatrix.session(api, RoleMatrix.MANAGER)))
                .getJsonArray("items").stream().map(JsonObject.class::cast)
                .filter(i -> i.getString("key").startsWith(JiraHygieneActionProvider.PUSH)).findFirst().orElseThrow();

        assertEquals(2, push.getJsonArray("actions").size());
        assertEquals(row("end_push", "PROJ-101").getString("id"), push.getJsonArray("actions").getJsonObject(0).getString("review"));
    }

    // ------------------------------------------------------------------ 4.1 section

    @Test
    @Order(1)
    void theManagerSeesTheSectionWithReviewActions() throws Exception
    {
        JsonObject s = section(RoleMatrix.MANAGER, "");

        assertTrue(s.getBoolean("hasJira"));
        assertTrue(s.getBoolean("canReview"));
        assertEquals(4, s.getInteger("unexcused"));
        assertEquals(List.of("end_push:PROJ-101", "end_push:PROJ-121", "end_push:PROJ-102", "blocked_no_comment:PROJ-114"),
                keys(s.getJsonArray("items")), "every push is a violation, PROJ-102's commented one too");

        JsonObject push = s.getJsonArray("items").getJsonObject(0);

        assertTrue(push.getBoolean("canReview"));
        assertEquals("End date pushed", push.getString("label"));
        assertFalse(push.getJsonObject("detail").containsKey("comment"), "a silent push has no comment: " + push.encode());

        // filters narrow the list, not the counts
        JsonObject pushes = section(RoleMatrix.MANAGER, "?rule=end_push&state=open");

        assertEquals(List.of("end_push:PROJ-101", "end_push:PROJ-121", "end_push:PROJ-102"), keys(pushes.getJsonArray("items")));
        assertEquals(1, pushes.getJsonObject("counts").getJsonObject("blocked_no_comment").getInteger("open"));

        assertEquals(0, section(RoleMatrix.MANAGER, "?state=legit").getJsonArray("items").size());

        assertEquals(400, api.get(API + "/people/" + priya + "/jira-violations?rule=nope",
                RoleMatrix.session(api, RoleMatrix.MANAGER)).statusCode());
        assertEquals(400, api.get(API + "/people/" + priya + "/jira-violations?state=nope",
                RoleMatrix.session(api, RoleMatrix.MANAGER)).statusCode());
    }

    @Test
    @Order(2)
    void theEmployeeSeesTheirOwnSectionReadOnly() throws Exception
    {
        JsonObject s = section(RoleMatrix.EMPLOYEE, "");

        assertTrue(s.getBoolean("hasJira"));
        assertFalse(s.getBoolean("canReview"));
        assertEquals(4, s.getJsonArray("items").size());
        s.getJsonArray("items").forEach(i -> assertFalse(((JsonObject) i).getBoolean("canReview")));

        // and may not review it
        assertEquals(403, review(RoleMatrix.EMPLOYEE, row("end_push", "PROJ-101"),
                new JsonObject().put("decision", "legit")).statusCode());

        // a peer sees nothing
        assertEquals(403, api.get(API + "/people/" + priya + "/jira-violations", RoleMatrix.session(api, RoleMatrix.PEER))
                .statusCode());
    }

    @Test
    @Order(3)
    void aPersonWithNoJiraDataHasNoSection() throws Exception
    {
        String unlinked = api.queryOne("SELECT p.id::text AS id FROM people p WHERE p.source = 'seed' AND NOT EXISTS"
                + " (SELECT 1 FROM external_accounts a WHERE a.person_id = p.id AND a.tool = 'jira')"
                + " ORDER BY p.external_id LIMIT 1").getString("id");

        JsonObject s = ok(api.get(API + "/people/" + unlinked + "/jira-violations", RoleMatrix.session(api, RoleMatrix.ADMIN)));

        assertFalse(s.getBoolean("hasJira"), s.encode());
        assertEquals(0, s.getJsonArray("items").size());
    }

    // ------------------------------------------------------------------ 4.1 review safeguards

    @Test
    @Order(4)
    void aManagerCannotReviewTheirOwnItem() throws Exception
    {
        JsonObject own = row("todo_done", "PROJ-111");

        HttpResponse<Buffer> res = review(RoleMatrix.MANAGER, own, new JsonObject().put("decision", "legit"));

        assertEquals(403, res.statusCode(), res.bodyAsString());
        assertEquals("self_review_refused", error(res));
        assertEquals("open", row("todo_done", "PROJ-111").getString("status"));
        assertEquals(1, api.count("SELECT count(*) FROM audit_log WHERE action = 'work.jira_violation.reviewed'"
                + " AND outcome = 'refused' AND target_id = '" + own.getString("id") + "'"));
    }

    @Test
    @Order(5)
    void aManagerCannotReviewSomeoneOutsideTheirReports() throws Exception
    {
        HttpResponse<Buffer> res = review(RoleMatrix.MANAGER, row("wip_excess", null), new JsonObject().put("decision", "legit"));

        assertEquals(403, res.statusCode(), res.bodyAsString());
        assertEquals("open", row("wip_excess", null).getString("status"));

        // an unknown id: the same refusal for a manager, 404 for all.view
        JsonObject missing = new JsonObject().put("id", "00000000-0000-0000-0000-000000000001").put("version", 1);

        assertEquals(403, review(RoleMatrix.MANAGER, missing, new JsonObject().put("decision", "legit")).statusCode());
        assertEquals(404, review(RoleMatrix.ADMIN, missing, new JsonObject().put("decision", "legit")).statusCode());
    }

    @Test
    @Order(6)
    void aLongNoteAndANudgeWithLegitAreRefused() throws Exception
    {
        JsonObject push = row("end_push", "PROJ-121");

        HttpResponse<Buffer> longNote = review(RoleMatrix.MANAGER, push, new JsonObject().put("decision", "legit")
                .put("note", "x".repeat(501)));

        assertEquals(422, longNote.statusCode(), longNote.bodyAsString());
        assertEquals("note_too_long", error(longNote));

        HttpResponse<Buffer> nudge = review(RoleMatrix.MANAGER, push, new JsonObject().put("decision", "legit").put("nudge", true));

        assertEquals(422, nudge.statusCode(), nudge.bodyAsString());
        assertEquals("open", row("end_push", "PROJ-121").getString("status"));
    }

    // ------------------------------------------------------------------ 4.1 review

    @Test
    @Order(7)
    void markLegitExcusesThePushAndIsAudited() throws Exception
    {
        JsonObject push = row("end_push", "PROJ-121");

        JsonObject res = ok(review(RoleMatrix.MANAGER, push, new JsonObject().put("decision", "legit")
                .put("note", "Scope added by product")));

        JsonObject violation = res.getJsonObject("violation");

        assertEquals("legit", violation.getString("state"));
        assertEquals("Scope added by product", violation.getString("reviewNote"));
        assertEquals(push.getInteger("version") + 1, violation.getInteger("version"));
        assertTrue(violation.getString("reviewer") != null, violation.encode());
        assertNull(res.getValue("nudge"));

        JsonObject audit = api.queryOne("SELECT summary FROM audit_log WHERE action = 'work.jira_violation.reviewed'"
                + " AND outcome = 'success' AND target_id = '" + push.getString("id") + "'");

        JsonObject summary = audit.getJsonObject("summary");

        assertEquals("open", summary.getJsonObject("before").getString("reviewStatus"));
        assertEquals("legit", summary.getJsonObject("after").getString("reviewStatus"));

        // the person is told in the bell, without the note's text
        List<JsonObject> notices = reviewNotices(push, "PROJ-121");

        assertEquals(1, notices.size(), notices.toString());
        assertTrue(notices.get(0).getString("text").matches(".+ marked \u201cEnd date pushed\u201d on PROJ-121 as legit \u00b7 with a note"),
                notices.get(0).getString("text"));
        assertFalse(notices.get(0).getString("text").contains("Scope added"), "the note stays on the issue");
        assertEquals("/work-items?issue=PROJ-121", notices.get(0).getString("link"));

        // the section reads the review at once (the topic was published)
        JsonObject s = section(RoleMatrix.MANAGER, "?state=legit");

        assertEquals(List.of("end_push:PROJ-121"), keys(s.getJsonArray("items")));
        assertEquals(3, s.getInteger("unexcused"));
    }

    @Test
    @Order(8)
    void aStaleVersionIsAConflict() throws Exception
    {
        JsonObject push = row("end_push", "PROJ-121");

        HttpResponse<Buffer> res = review(RoleMatrix.ADMIN, push, new JsonObject().put("decision", "flagged")
                .put("version", push.getInteger("version") - 1));

        assertEquals(409, res.statusCode(), res.bodyAsString());
        assertEquals("legit", row("end_push", "PROJ-121").getString("status"));
    }

    // ------------------------------------------------------------------ 4.2 nudge

    @Test
    @Order(9)
    void keepFlaggedWithNudgeIsSentOnceADayAndTheReviewStays() throws Exception
    {
        JsonObject push = row("end_push", "PROJ-101");

        JsonObject first = ok(review(RoleMatrix.MANAGER, push, new JsonObject().put("decision", "flagged").put("nudge", true)));

        assertEquals("flagged", first.getJsonObject("violation").getString("state"));
        assertTrue(first.getJsonObject("nudge").getBoolean("sent"), first.encode());

        JsonObject message = api.queryOne("SELECT recipient, body FROM outbox WHERE payload->>'issueKey' = 'PROJ-101'");

        assertEquals("priya@pulse.demo", message.getString("recipient"));
        assertTrue(message.getString("body").contains("End date pushed"), message.getString("body"));
        assertEquals(1, api.count("SELECT count(*) FROM notifications n JOIN users u ON u.id = n.user_id"
                + " WHERE lower(u.email) = 'priya@pulse.demo' AND n.text LIKE '%PROJ-101%End date pushed%'"));
        assertEquals(1, api.count("SELECT count(*) FROM audit_log WHERE action = 'work.issue.nudged'"
                + " AND summary->>'reason' = 'jira_violation' AND summary->>'key' = 'PROJ-101'"));
        assertEquals(List.of(), reviewNotices(push, "PROJ-101"), "the nudge's notification is the only one");

        // the same issue again the same day: the review is saved, the nudge refused with its wait
        JsonObject again = row("end_push", "PROJ-101");

        JsonObject second = ok(review(RoleMatrix.MANAGER, again, new JsonObject().put("decision", "flagged")
                .put("note", "Still no reason").put("nudge", true)));

        JsonObject nudge = second.getJsonObject("nudge");

        assertFalse(nudge.getBoolean("sent"), second.encode());
        assertEquals("nudge_rate_limited", nudge.getString("code"));
        assertTrue(nudge.getLong("retryAfter") > 0, nudge.encode());
        assertEquals("Still no reason", row("end_push", "PROJ-101").getString("note"));
        assertEquals(again.getInteger("version") + 1, row("end_push", "PROJ-101").getInteger("version"));
        assertEquals(1, api.count("SELECT count(*) FROM outbox WHERE payload->>'issueKey' = 'PROJ-101'"));

        // the nudge was refused, so the review itself tells the person
        List<JsonObject> notices = reviewNotices(push, "PROJ-101");

        assertEquals(1, notices.size(), notices.toString());
        assertTrue(notices.get(0).getString("text").endsWith(
                " kept \u201cEnd date pushed\u201d on PROJ-101 flagged \u00b7 please add the reason in Jira \u00b7 with a note"),
                notices.get(0).getString("text"));
    }

    @Test
    @Order(10)
    void aWipRunHasNoIssueToNudge() throws Exception
    {
        JsonObject wip = row("wip_excess", null);

        JsonObject res = ok(review(RoleMatrix.ADMIN, wip, new JsonObject().put("decision", "flagged").put("nudge", true)));

        assertEquals("flagged", res.getJsonObject("violation").getString("state"));
        assertEquals("no_issue", res.getJsonObject("nudge").getString("code"));

        // the WIP run is the Outsider's, a person with no Pulse account: nobody to tell
        assertEquals(List.of(), reviewNotices(wip, null));
    }

    // ------------------------------------------------------------------ 4.3 drawer

    @Test
    @Order(11)
    void theDrawerShowsThePushedTwiceIssue() throws Exception
    {
        JsonObject drawer = ok(api.get(API + "/issues/PROJ-120", RoleMatrix.session(api, RoleMatrix.ADMIN)));

        JsonObject slippage = drawer.getJsonObject("slippage");

        assertTrue(slippage.getString("originalDevEnd").startsWith("2026-03-10T17:30"), slippage.encode());
        assertTrue(slippage.getString("currentDevEnd").startsWith("2026-03-24T17:30"), slippage.encode());
        assertEquals(2, slippage.getInteger("pushCount"));
        assertEquals(14, slippage.getInteger("daysPushed"));

        JsonArray pushes = slippage.getJsonArray("pushes");

        assertEquals(2, pushes.size(), pushes.encode());

        for (Object o : pushes)
        {
            JsonObject push = (JsonObject) o;

            assertFalse(push.getBoolean("late"), push.encode());
            assertFalse(push.getBoolean("silent"), push.encode());
            assertTrue(push.getString("comment") != null && !push.getString("comment").isBlank(), push.encode());
        }

        assertEquals(List.of(1, 2), pushes.stream().map(p -> ((JsonObject) p).getInteger("pushNo")).toList());
        assertEquals(2, drawer.getJsonArray("violations").size(), "on time and commented, each push is still a violation");
    }

    @Test
    @Order(12)
    void theDrawerListsTheIssueViolationsWithReviewActions() throws Exception
    {
        JsonObject manager = ok(api.get(API + "/issues/PROJ-101", RoleMatrix.session(api, RoleMatrix.MANAGER)));

        JsonObject push = manager.getJsonArray("violations").getJsonObject(0);

        assertEquals("end_push", push.getString("rule"));
        assertEquals("flagged", push.getString("state"));
        assertTrue(push.getBoolean("canReview"));
        assertFalse(push.containsKey("personUserId"), push.encode());

        JsonObject late = manager.getJsonObject("slippage").getJsonArray("pushes").getJsonObject(0);

        assertTrue(late.getBoolean("late") && late.getBoolean("silent"), late.encode());

        JsonObject own = ok(api.get(API + "/issues/PROJ-101", RoleMatrix.session(api, RoleMatrix.EMPLOYEE)));

        assertFalse(own.getJsonArray("violations").getJsonObject(0).getBoolean("canReview"));

        // the year typo is listed as ignored
        JsonObject typo = ok(api.get(API + "/issues/PROJ-103", RoleMatrix.session(api, RoleMatrix.ADMIN)));

        assertEquals("typo", typo.getJsonObject("slippage").getJsonArray("pushes").getJsonObject(0).getString("ignoredReason"));

        // a seeded issue has no slippage
        JsonObject seed = ok(api.get(API + "/issues/PLAT-2231", RoleMatrix.session(api, RoleMatrix.ADMIN)));

        assertNull(seed.getValue("slippage"));
        assertEquals(0, seed.getJsonArray("violations").size());
    }

    /** After the reviews above (PROJ-121 legit, PROJ-101 kept flagged): only the grouped item is left. */
    @Test
    @Order(13)
    void reviewedPushesLeaveDoToday() throws Exception
    {
        String priyaName = api.queryOne("SELECT name FROM people WHERE id = '" + priya + "'").getString("name");

        assertEquals(List.of("Low " + personB() + ": 2 Jira hygiene violations to review",
                "Low " + priyaName + ": 2 Jira hygiene violations to review"), doToday());
    }

    /** Person B's name: the owner of PROJ-120's commented pushes. */
    private static String personB() throws Exception
    {
        return api.queryOne("SELECT p.name FROM issues_with_assignee i JOIN people p ON p.id = i.assignee_id WHERE i.key = 'PROJ-120'")
                .getString("name");
    }

    @Test
    @Order(14)
    void theDailyBreakdownsTagPushedIssuesAndShowAReviewAtOnce() throws Exception
    {
        TestApi.Session manager = RoleMatrix.session(api, RoleMatrix.MANAGER);

        JsonObject team = ok(api.get("/api/v1/utilization/team", manager));

        // PROJ-120 was pushed twice (task 4.3), both pushes still open: every day it worked on carries the summary
        JsonObject day = pushedDay(team.getJsonObject("heatmap").getJsonArray("rows"), "PROJ-120");

        JsonObject line = line(day.getJsonArray("issues"), "PROJ-120");

        JsonObject push = line.getJsonObject("push");

        assertEquals(2, push.getInteger("pushCount"));
        assertEquals("open", push.getString("state"));
        assertTrue(push.getBoolean("canReview"), "a manager of the person reviews from the breakdown");
        assertEquals(2, push.getJsonArray("violations").size());
        assertTrue(day.getDouble("pushedHours") >= line.getDouble("hoursCounted"), "the pushed issue's hours are split out");
        assertTrue(day.getDouble("pushedHours") <= day.getDouble("inProgressHours") + day.getDouble("worklogHours"));

        // Daily load on Work items reads the same lists, for the active sprint (set in Pulse over the fixture's days)
        ok(api.put(API + "/sprints/S31/active", manager, new JsonObject().put("startsOn", "2026-03-02").put("endsOn", "2026-03-27")));

        String person = api.queryOne("SELECT v.person_id::text AS id FROM jira_violations v JOIN issues i ON i.id = v.issue_id"
                + " WHERE i.key = 'PROJ-120' LIMIT 1").getString("id");

        JsonArray days = ok(api.get(API + "/people/" + person + "/work-items?period=s:S31", manager))
                .getJsonObject("dailyLoad").getJsonArray("days");

        JsonObject daily = days.stream().map(d -> (JsonObject) d)
                .filter(d -> d.getValue("issues") instanceof JsonArray list && line(list, "PROJ-120") != null)
                .findFirst().orElseThrow();

        assertEquals(2, line(daily.getJsonArray("issues"), "PROJ-120").getJsonObject("push").getInteger("pushCount"));
        assertTrue(daily.getDouble("pushedHours") > 0);

        // a review on the screen shows on the next read, without waiting for the formula's cache
        for (Object o : push.getJsonArray("violations"))
        {
            JsonObject v = (JsonObject) o;

            ok(review(RoleMatrix.MANAGER, v, new JsonObject().put("decision", "legit")));
        }

        JsonObject after = pushedDay(ok(api.get("/api/v1/utilization/team", manager)).getJsonObject("heatmap").getJsonArray("rows"),
                "PROJ-120");

        assertEquals("legit", line(after.getJsonArray("issues"), "PROJ-120").getJsonObject("push").getString("state"));
        assertEquals(day.getDouble("pushedHours"), after.getDouble("pushedHours"), "an excused push is still a pushed issue");

        ok(api.delete(API + "/sprints/active", manager));
    }

    /** The first heatmap day breakdown listing {@code key}. */
    private static JsonObject pushedDay(JsonArray rows, String key)
    {
        for (Object row : rows)
        {
            for (Object cell : ((JsonObject) row).getJsonArray("cells"))
            {
                if (((JsonObject) cell).getValue("breakdown") instanceof JsonObject b && line(b.getJsonArray("issues"), key) != null)
                {
                    return b;
                }
            }
        }

        throw new AssertionError("no day lists " + key);
    }

    private static JsonObject line(JsonArray issues, String key)
    {
        return issues.stream().map(i -> (JsonObject) i).filter(i -> key.equals(i.getString("key"))).findFirst().orElse(null);
    }
}
