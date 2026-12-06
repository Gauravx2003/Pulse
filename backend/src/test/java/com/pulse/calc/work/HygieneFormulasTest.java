package com.pulse.calc.work;

import com.pulse.calc.core.CalcService;
import com.pulse.calc.core.Formula;
import com.pulse.calc.core.FormulaRegistry;
import com.pulse.calc.core.PulseClock;
import com.pulse.calc.core.ResultGuard;
import com.pulse.modules.work.HygieneRefresh;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Task 3.4 (change jira-hygiene-and-slippage, design.md decision 5): {@value HygieneFormulas#HYGIENE} reads the
 * stored hygiene pass. A real Jira Sync now ingests {@code live-fixtures/jira-hygiene/} (March 2026), Person A–D are
 * linked to four seeded people, {@link HygieneRefresh} fills the tables and "today" is Fri 20 Mar 2026. The tests run
 * in order on the same rows.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class HygieneFormulasTest
{
    private static final int PORT = 18_421;

    private static final String TODAY = "2026-03-20";

    private static final String SECRET = "jira-Formula-Password-Plain-421";

    private static final List<String> LOGINS = List.of("person.a", "person.b", "person.c", "person.d");

    private static TestApi api;

    private static LiveMockServer mock;

    private static CalcService calc;

    /** Login → linked person id. */
    private static final Map<String, String> PEOPLE = new LinkedHashMap<>();

    private static String unlinked;

    @BeforeAll
    static void start() throws Exception
    {
        api = TestApi.start(PORT, new JsonObject()
                .put(SecretBox.CONFIG_KEY, SecretBox.generateKey())
                .put(LoopbackFlag.CONFIG_KEY, true)
                .put("today", TODAY)
                .put("calc.closePeriods", false), "work", "integrations", "connectors");

        TestApi.Session admin = RoleMatrix.session(api, RoleMatrix.ADMIN);

        mock = TestApi.await(LiveMockServer.start(api.vertx(), "jira-hygiene"));

        JsonArray people = TestApi.await(api.sql().queryList("SELECT id::text AS id FROM people WHERE source = 'seed'"
                + " ORDER BY external_id LIMIT 5"));

        for (int i = 0; i < LOGINS.size(); i++)
        {
            String id = people.getJsonObject(i).getString("id");

            PEOPLE.put(LOGINS.get(i), id);

            api.exec("INSERT INTO external_accounts (person_id, tool, tool_account_id, login) VALUES ('" + id + "', 'jira', '"
                    + LOGINS.get(i) + "', '" + LOGINS.get(i) + "')");
        }

        unlinked = people.getJsonObject(4).getString("id");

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

        calc = new CalcService(api.sql(), PulseClock.of(Clock.systemUTC(), TODAY, false), FormulaRegistry.discover());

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

    private static JsonObject ok(HttpResponse<Buffer> res)
    {
        assertEquals(200, res.statusCode(), res.bodyAsString());

        return res.bodyAsJsonObject();
    }

    private static JsonObject hygiene(String login) throws Exception
    {
        return (JsonObject) TestApi.await(calc.get(HygieneFormulas.HYGIENE, new JsonObject().put("person", PEOPLE.get(login))));
    }

    private static int count(JsonObject h, String rule, String state)
    {
        return h.getJsonObject("counts").getJsonObject(rule).getInteger(state);
    }

    private static List<String> items(JsonObject h)
    {
        return h.getJsonArray("items").stream().map(JsonObject.class::cast)
                .map(i -> i.getString("rule") + ":" + i.getString("issueKey", "-") + ":" + i.getString("state")).toList();
    }

    private static void review(String rule, String key, String status) throws Exception
    {
        api.exec("UPDATE jira_violations v SET review_status = '" + status + "', reviewed_at = now(), version = v.version + 1,"
                + " reviewed_by = (SELECT id FROM users ORDER BY email LIMIT 1) FROM issues i"
                + " WHERE i.id = v.issue_id AND i.source = 'jira' AND i.key = '" + key + "' AND v.rule = '" + rule + "'");
    }

    /**
     * Person A: the late silent push on PROJ-101, the push made on PROJ-121 before it was reassigned, and the Waiting
     * move on PROJ-114. PROJ-102 (pushed with a reason, before the deadline) raises nothing but counts in slippage.
     */
    @Test
    @Order(1)
    void personACountsMatchTheFixtures() throws Exception
    {
        JsonObject a = hygiene("person.a");

        assertEquals(new JsonObject().put("days", 30).put("from", "2026-02-19").put("to", TODAY), a.getJsonObject("window"));
        // PROJ-102's on-time push with a same-day comment is a violation too: every push counts
        assertEquals(3, count(a, JiraHygiene.END_PUSH, "open"));
        assertEquals(1, count(a, JiraHygiene.BLOCKED_NO_COMMENT, "open"));
        assertEquals(4, a.getInteger("unexcused"));
        // rule i's count leaves out the three pushes, which rule c scores
        assertEquals(1, a.getInteger("unexcusedOther"));
        assertEquals(List.of("end_push:PROJ-101:open", "end_push:PROJ-121:open", "end_push:PROJ-102:open",
                "blocked_no_comment:PROJ-114:open"), items(a));

        JsonObject push = a.getJsonArray("items").getJsonObject(0);

        assertEquals("2026-03-12", push.getString("day"));
        assertTrue(push.getJsonObject("detail").getBoolean("late"), push.encode());
        assertTrue(push.getJsonObject("detail").getBoolean("silent"), push.encode());
        assertFalse(push.containsKey("reviewNote"), "no null field: " + push.encode());

        assertEquals(new JsonObject().put("issues", 2).put("pushes", 2).put("late", 1).put("silent", 1),
                a.getJsonObject("slippage"));
    }

    /**
     * Person B: the year typo on PROJ-103 and the 4-issue burst are listed as ignored; PROJ-120's two pushes, on time
     * and commented, are violations all the same.
     */
    @Test
    @Order(2)
    void personBsCommentedPushesAreViolationsAndTheIgnoredRowsAreNot() throws Exception
    {
        JsonObject b = hygiene("person.b");

        assertEquals(1, count(b, JiraHygiene.END_PUSH, "ignored"));
        assertEquals(4, count(b, JiraHygiene.END_MISSING, "ignored"));
        assertEquals(2, count(b, JiraHygiene.END_PUSH, "open"));
        assertEquals(2, b.getInteger("unexcused"), "the two PROJ-120 pushes, nothing ignored");

        // PROJ-120: two pushes with reasons, before the deadline; the typo push on PROJ-103 is not counted
        assertEquals(new JsonObject().put("issues", 1).put("pushes", 2).put("late", 0).put("silent", 0),
                b.getJsonObject("slippage"));
    }

    /** Person D: one row for each status rule; PROJ-108 filled its Start Time within the grace. */
    @Test
    @Order(3)
    void personDHasOneRowPerStatusRule() throws Exception
    {
        JsonObject d = hygiene("person.d");

        for (String rule : List.of(JiraHygiene.START_MISSING, JiraHygiene.END_MISSING, JiraHygiene.TODO_DONE,
                JiraHygiene.REOPENED, JiraHygiene.QA_SEND_BACK))
        {
            assertEquals(1, count(d, rule, "open"), rule + " in " + d.getJsonObject("counts").encode());
        }

        assertTrue(items(d).containsAll(List.of("start_missing:PROJ-109:open", "end_missing:PROJ-110:open",
                "todo_done:PROJ-111:open", "reopened:PROJ-112:open", "qa_send_back:PROJ-113:open")), items(d).toString());
        assertFalse(items(d).contains("start_missing:PROJ-108:open"), items(d).toString());

        // never 3 stories In Progress on one day
        assertEquals(0, count(d, JiraHygiene.WIP_EXCESS, "open"));

        // rule i's count leaves out the To Do → Done move, which rule d scores
        assertEquals(5, d.getInteger("unexcused"));
        assertEquals(4, d.getInteger("unexcusedOther"));
    }

    /** Person C: the 3-day WIP run of PROJ-115..117; the two sub-tasks never count. */
    @Test
    @Order(3)
    void personCHasTheOnlyWipRun() throws Exception
    {
        JsonObject c = hygiene("person.c");

        assertEquals(List.of("wip_excess:-:open"), items(c));
        assertEquals(1, c.getInteger("unexcused"));

        JsonObject run = c.getJsonArray("items").getJsonObject(0);

        assertFalse(run.containsKey("issueKey"), "a WIP run has no issue: " + run.encode());

        JsonObject detail = run.getJsonObject("detail");

        assertEquals("2026-03-09", detail.getString("firstDay"));
        assertEquals("2026-03-11", detail.getString("lastDay"));
        assertEquals(3, detail.getInteger("peak"));
        assertEquals(new JsonArray().add("PROJ-115").add("PROJ-116").add("PROJ-117"), detail.getJsonArray("keys"));
    }

    /** No linked Jira account and no stored row: not applicable, so the section is hidden. */
    @Test
    @Order(4)
    void aPersonWithNoJiraDataIsNotApplicable() throws Exception
    {
        Object value = TestApi.await(calc.get(HygieneFormulas.HYGIENE, new JsonObject().put("person", unlinked)));

        assertTrue(ResultGuard.isNotApplicable(value), String.valueOf(value));
    }

    @Test
    @Order(5)
    void unexcusedDropsAfterALegitReview() throws Exception
    {
        review(JiraHygiene.END_PUSH, "PROJ-101", "legit");

        calc.invalidate(JiraHygiene.TOPIC);

        JsonObject a = hygiene("person.a");

        assertEquals(3, a.getInteger("unexcused"));
        assertEquals(1, count(a, JiraHygiene.END_PUSH, "legit"));
        assertEquals(2, count(a, JiraHygiene.END_PUSH, "open"));

        JsonObject legit = a.getJsonArray("items").getJsonObject(0);

        assertEquals("legit", legit.getString("state"));
        assertTrue(legit.getString("reviewer") != null && !legit.getString("reviewer").isBlank(), legit.encode());
    }

    @Test
    @Order(6)
    void theFormulaIsInvalidatedByTheHygieneTopic() throws Exception
    {
        Formula formula = calc.registry().formula(HygieneFormulas.HYGIENE);

        assertTrue(formula.topics().contains(JiraHygiene.TOPIC), formula.topics().toString());

        // a flag written without the topic: the cached value stays
        review(JiraHygiene.BLOCKED_NO_COMMENT, "PROJ-114", "flagged");

        assertEquals(0, count(hygiene("person.a"), JiraHygiene.BLOCKED_NO_COMMENT, "flagged"));

        // the refresh and the review endpoint publish it: the next read sees the flag; still unexcused
        calc.invalidate(JiraHygiene.TOPIC);

        JsonObject a = hygiene("person.a");

        assertEquals(1, count(a, JiraHygiene.BLOCKED_NO_COMMENT, "flagged"));
        assertEquals(3, a.getInteger("unexcused"));
    }

    /** A reviewed row that the refresh no longer detects is hidden. */
    @Test
    @Order(7)
    void aHiddenRowIsNotRead() throws Exception
    {
        api.exec("UPDATE jira_violations v SET detected = false FROM issues i WHERE i.id = v.issue_id"
                + " AND i.key = 'PROJ-101' AND v.rule = 'end_push'");

        calc.invalidate(JiraHygiene.TOPIC);

        JsonObject a = hygiene("person.a");

        assertEquals(0, count(a, JiraHygiene.END_PUSH, "legit"));
        assertFalse(items(a).contains("end_push:PROJ-101:legit"), items(a).toString());
    }

    /**
     * Discipline rule i (task 5.1): {@code work.disciplineInputs} carries Person D's unexcused count, {@code core.discipline}
     * shows the adjustment, and a legit review published on {@code work.hygiene} reaches both.
     */
    @Test
    @Order(8)
    void disciplineReadsTheUnexcusedCount() throws Exception
    {
        String d = PEOPLE.get("person.d");

        api.exec("INSERT INTO discipline_inputs (person_id, log_same_pct, dod_pct, review_pct, standup_pct) VALUES ('" + d
                + "', 100, 100, 100, 100) ON CONFLICT (person_id) DO NOTHING");

        calc.invalidate(DisciplineFormulas.DISCIPLINE);

        JsonObject inputs = (JsonObject) TestApi.await(calc.get(DisciplineFormulas.INPUTS, new JsonObject().put("person", d)));

        assertEquals(5, inputs.getJsonObject("jira").getInteger("unexcused"), inputs.encode());

        assertEquals(List.of("i:-0.25"), ruleI(d));

        // a legit review, then the topic: 4 unexcused, still the minor cut-off; one more: under it
        review(JiraHygiene.TODO_DONE, "PROJ-111", "legit");
        review(JiraHygiene.REOPENED, "PROJ-112", "legit");

        calc.invalidate(JiraHygiene.TOPIC);

        JsonObject after = (JsonObject) TestApi.await(calc.get(DisciplineFormulas.INPUTS, new JsonObject().put("person", d)));

        assertEquals(3, after.getJsonObject("jira").getInteger("unexcused"));

        review(JiraHygiene.QA_SEND_BACK, "PROJ-113", "legit");

        calc.invalidate(JiraHygiene.TOPIC);

        assertEquals(List.of(), ruleI(d));

        // no discipline_inputs row (rules c-g not connected): the daily updates and rule i still make inputs, and the
        // unconnected rules arrive as not applicable, a neutral 0 in Discipline
        api.exec("DELETE FROM discipline_inputs WHERE person_id = '" + PEOPLE.get("person.c") + "'");

        calc.invalidate(DisciplineFormulas.DISCIPLINE);

        JsonObject unconnected = (JsonObject) TestApi.await(calc.get(DisciplineFormulas.INPUTS,
                new JsonObject().put("person", PEOPLE.get("person.c"))));

        assertFalse(unconnected.getJsonArray("days").isEmpty(), unconnected.encode());
        assertTrue(ResultGuard.isNotApplicable(unconnected.getValue("replan")), unconnected.encode());
        assertTrue(ResultGuard.isNotApplicable(unconnected.getValue("logSame")), unconnected.encode());
        assertTrue(unconnected.containsKey("jira"), unconnected.encode());
    }

    /**
     * Rules c and d from Jira (change culture-data-coverage, task 4.2): a fifth person with no {@code discipline_inputs}
     * row, 4 End Time pushes (1 late) and 20 issues moved to Done, 3 of them straight from To Do. Re-planning shows 75%
     * and rule c −0.25, status accuracy 85% and rule d −0.25; the skipped moves cost nothing under rule i. A stored row
     * still wins.
     */
    @Test
    @Order(9)
    void rulesCAndDAreReadFromJiraWithoutAStoredRow() throws Exception
    {
        String e = unlinked;

        api.exec("DELETE FROM discipline_inputs WHERE person_id = '" + e + "'");
        api.exec("INSERT INTO external_accounts (person_id, tool, tool_account_id, login) VALUES ('" + e
                + "', 'jira', 'person.e', 'person.e')");

        // 20 weekdays, all updated: base 5, and 4 weeks of data
        api.exec("INSERT INTO daily_updates (person_id, day, updated) SELECT '" + e + "', d::date, true"
                + " FROM generate_series('2026-02-23'::date, '2026-03-20'::date, interval '1 day') d"
                + " WHERE extract(isodow FROM d) < 6 ON CONFLICT (person_id, day) DO UPDATE SET updated = true");

        // PROJ-901..920, assigned to Person E and moved to Done by them on 10 Mar
        api.exec("INSERT INTO issues (key, summary, status, source, external_id, assignee_account_id, resolved_on)"
                + " SELECT 'PROJ-' || (900 + n), 'Story ' || n, 'Done', 'jira', 'e-' || n, 'person.e', '2026-03-10'"
                + " FROM generate_series(1, 20) n");
        api.exec("INSERT INTO issue_events (issue_id, occurred_at, kind, field, from_value, to_value, actor_name, summary,"
                + " source, external_id, actor_account_id)"
                + " SELECT i.id, '2026-03-10T10:00:00+05:30', 'transition', 'status',"
                + " CASE WHEN i.key IN ('PROJ-901', 'PROJ-902', 'PROJ-903') THEN 'To Do' ELSE 'In QA' END, 'Done',"
                + " 'Person E', 'Status → Done', 'jira', 'done-' || i.key, 'person.e'"
                + " FROM issues i WHERE i.source = 'jira' AND i.external_id LIKE 'e-%'");
        api.exec("INSERT INTO jira_violations (rule, occurrence_key, issue_id, person_id, actor_account_id, occurred_at, day)"
                + " SELECT 'todo_done', 'todo_done:done-' || i.key, i.id, '" + e + "', 'person.e',"
                + " '2026-03-10T10:00:00+05:30', '2026-03-10'"
                + " FROM issues i WHERE i.source = 'jira' AND i.key IN ('PROJ-901', 'PROJ-902', 'PROJ-903')");

        // 4 pushes on PROJ-904..907, the one on PROJ-907 late
        api.exec("INSERT INTO issue_slippage (issue_id, push_count, late_push_count, last_push_at)"
                + " SELECT i.id, 1, CASE WHEN i.key = 'PROJ-907' THEN 1 ELSE 0 END, '2026-03-09T12:00:00+05:30'"
                + " FROM issues i WHERE i.source = 'jira' AND i.key IN ('PROJ-904', 'PROJ-905', 'PROJ-906', 'PROJ-907')");

        calc.invalidate(JiraHygiene.TOPIC);
        calc.invalidate(DisciplineFormulas.DISCIPLINE);

        JsonObject inputs = (JsonObject) TestApi.await(calc.get(DisciplineFormulas.INPUTS, new JsonObject().put("person", e)));

        assertEquals(new JsonArray().add(3).add(1), inputs.getJsonArray("replan"), inputs.encode());
        assertEquals(new JsonArray().add(3).add(20), inputs.getJsonArray("status"), inputs.encode());

        JsonObject metrics = discipline(e);

        assertEquals(75, metrics.getInteger("replan"));
        assertEquals(85, metrics.getInteger("status"));
        assertEquals(List.of("c:-0.25", "d:-0.25"), adjustments(metrics));

        // a stored row wins: 9 proactive and 1 late, 0 wrong of 10
        api.exec("INSERT INTO discipline_inputs (person_id, replan_proactive, replan_late, status_wrong, status_checked,"
                + " log_same_pct, dod_pct, review_pct, standup_pct) VALUES ('" + e + "', 9, 1, 0, 10, 100, 100, 100, 100)");

        calc.invalidate(DisciplineFormulas.DISCIPLINE);

        JsonObject stored = discipline(e);

        assertEquals(90, stored.getInteger("replan"));
        assertEquals(100, stored.getInteger("status"));
        assertEquals(List.of(), adjustments(stored));
    }

    private static JsonObject discipline(String person) throws Exception
    {
        JsonObject disc = (JsonObject) TestApi.await(calc.get("core.discipline", new JsonObject().put("person", person)));

        return disc.getJsonObject("metrics");
    }

    /** The adjustments of Discipline metrics as {@code "rule:points"}, rule h (attendance) left out. */
    private static List<String> adjustments(JsonObject metrics)
    {
        return metrics.getJsonArray("adjustments").stream().map(JsonObject.class::cast)
                .filter(a -> !"h".equals(a.getString("rule")))
                .map(a -> a.getString("rule") + ":" + a.getDouble("points")).toList();
    }

    /** The rule i adjustments of {@code core.discipline} as {@code "i:points"}. */
    private static List<String> ruleI(String person) throws Exception
    {
        JsonObject disc = (JsonObject) TestApi.await(calc.get("core.discipline", new JsonObject().put("person", person)));

        return disc.getJsonObject("metrics").getJsonArray("adjustments").stream().map(JsonObject.class::cast)
                .filter(a -> "i".equals(a.getString("rule")))
                .map(a -> "i:" + a.getDouble("points")).toList();
    }
}
