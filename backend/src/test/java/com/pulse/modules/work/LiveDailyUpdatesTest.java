package com.pulse.modules.work;

import com.pulse.calc.core.CalcService;
import com.pulse.calc.core.FormulaRegistry;
import com.pulse.calc.core.PulseClock;
import com.pulse.calc.core.ResultGuard;
import com.pulse.platform.module.ModuleRegistry;
import com.pulse.platform.module.PulseModule;
import com.pulse.testsupport.RoleMatrix;
import com.pulse.testsupport.TestApi;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.client.HttpResponse;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.LocalDate;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Discipline from the Jira history: a person with no {@code daily_updates} or {@code discipline_inputs} rows (a live
 * workspace) gets rule a from their Jira events, rules c-g stay neutral, and the score and the Daily updates figure read
 * the same on Culture values, Team utilization, Progress and in CalcService.
 *
 * <p>Priya's demo Discipline rows are removed; JIRA-801, assigned to her linked Jira account, has been In Progress since
 * 24 Aug. She comments on it every weekday of the window (31 Aug – 25 Sep) but Wednesday 9 Sep, when only a field edit
 * of hers, a bot's comment and the connector's "Updated in Jira" marker happen: none is a meaningful update.
 */
class LiveDailyUpdatesTest
{
    private static final int PORT = 18_301;

    private static final String TODAY = "2026-09-28";

    private static final String MISSED = "2026-09-09";

    private static TestApi api;

    private static TestApi.Session manager;

    private static String priya;

    @BeforeAll
    static void start() throws Exception
    {
        api = TestApi.start(PORT, new JsonObject().put("today", TODAY).put("http.userPerMinute", 100_000)
                .put("calc.closePeriods", false), productModules());

        TestApi.Session admin = RoleMatrix.session(api, RoleMatrix.ADMIN);

        manager = RoleMatrix.session(api, RoleMatrix.MANAGER);

        priya = api.queryOne("SELECT id::text AS id FROM people WHERE source = 'seed' AND external_id = 'ps'").getString("id");

        api.exec("DELETE FROM daily_updates WHERE person_id = '" + priya + "'");
        api.exec("DELETE FROM discipline_inputs WHERE person_id = '" + priya + "'");

        String account = api.queryOne("INSERT INTO external_accounts (tool, tool_account_id, login, is_bot) VALUES"
                + " ('jira', 'priya.live', 'priya.live', false) RETURNING id::text AS id").getString("id");

        api.exec("INSERT INTO external_accounts (tool, tool_account_id, login, is_bot) VALUES ('jira', 'jira-bot', 'jira-bot', true)");

        ok(api.put("/api/v1/integrations/accounts/" + account + "/link", admin, new JsonObject().put("personId", priya)));

        api.exec("INSERT INTO issues (key, summary, status, status_name, story_points, estimate_hours, remaining_hours, started_on,"
                + " source, external_id, synced_at, assignee_account_id) VALUES ('JIRA-801', 'Live alarm router', 'In Progress',"
                + " 'In Progress', 3, 40, 20, '2026-08-24', 'jira', 'JIRA-801', now(), 'priya.live')");

        event("e0", "2026-08-20 10:00", "created", null, null, "priya.live");
        event("e1", "2026-08-24 10:00", "transition", "To Do", "In Progress", "priya.live");

        int n = 2;

        for (LocalDate d = LocalDate.parse("2026-08-31"); d.isBefore(LocalDate.parse(TODAY)); d = d.plusDays(1))
        {
            if (d.getDayOfWeek().getValue() <= 5 && !d.toString().equals(MISSED))
            {
                event("e" + n++, d + " 11:00", "comment", null, null, "priya.live");
            }
        }

        // 9 Sep: a field edit of hers (re-planning) and a bot's comment, neither a meaningful update
        api.exec("INSERT INTO issue_events (issue_id, occurred_at, kind, field, from_value, to_value, actor_name, summary, source,"
                + " external_id, synced_at, actor_account_id) SELECT id, '" + MISSED + " 12:00+05:30', 'field_change', 'duedate',"
                + " '2026-09-10', '2026-09-14', 'Priya Shah', 'Due date changed', 'jira', 'JIRA-801:f1', now(), 'priya.live'"
                + " FROM issues WHERE external_id = 'JIRA-801'");
        event("b1", MISSED + " 13:00", "comment", null, null, "jira-bot");

        // and the connector's "Updated in Jira" marker, credited to her when non-assignee edits are kept: not an update
        api.exec("INSERT INTO issue_events (issue_id, occurred_at, kind, field, actor_name, summary, source, external_id, synced_at,"
                + " actor_account_id) SELECT id, '" + MISSED + " 14:00+05:30', 'transition', 'updated', 'Priya Shah',"
                + " 'Updated in Jira', 'jira', 'JIRA-801:updated', now(), 'priya.live' FROM issues WHERE external_id = 'JIRA-801'");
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
    void dailyUpdatesComeFromTheJiraHistoryAndUnconnectedRulesAreNeutral() throws Exception
    {
        JsonObject discipline = ok(api.get("/api/v1/culture/people/" + priya + "/discipline", manager));

        assertEquals("auto", discipline.getString("source"), discipline.encode());

        JsonObject m = discipline.getJsonObject("metrics");

        JsonArray days = m.getJsonArray("days");

        int updated = 0;

        for (Object o : days)
        {
            JsonArray day = (JsonArray) o;

            LocalDate d = LocalDate.parse(day.getString(0));

            assertTrue(d.getDayOfWeek().getValue() <= 5 && !d.isBefore(LocalDate.parse("2026-08-31")) && d.isBefore(LocalDate.parse(TODAY)),
                    "a working day of the window: " + d);
            assertEquals(!MISSED.equals(day.getString(0)), day.getBoolean(1), "updated on " + d);

            updated += day.getBoolean(1) ? 1 : 0;
        }

        // her working days of the window (weekdays less her leave, visits and holidays), all with JIRA-801 In Progress
        assertTrue(days.size() >= 15 && days.size() <= 20, days.encode());
        assertEquals(updated, m.getInteger("updated"));
        assertEquals(Math.round(updated * 100.0 / days.size()), m.getInteger("compliance").longValue());
        assertTrue(m.getBoolean("enoughData"), "four weeks of history, no waiting: " + m.encode());

        // rules c-f have no source: neutral, never an adjustment
        for (String rule : new String[] {"replan", "status", "block", "logSame"})
        {
            assertTrue(m.getValue(rule) == null || ResultGuard.isNotApplicable(m.getValue(rule)), rule + ": " + m.getValue(rule));
        }

        Set<String> allowed = Set.of("b", "g", "h", "i");

        m.getJsonArray("adjustments").forEach(a -> assertTrue(allowed.contains(((JsonObject) a).getString("rule")), a.toString()));
    }

    @Test
    void scoreAndDailyUpdatesReadTheSameOnEveryScreen() throws Exception
    {
        CalcService calc = new CalcService(api.sql(), PulseClock.of(Clock.systemUTC(), TODAY, false), FormulaRegistry.discover());

        JsonObject core = (JsonObject) ResultGuard.unguard(TestApi.await(calc.get("core.discipline", new JsonObject().put("person", priya))));

        double score = core.getDouble("score");

        int compliance = core.getJsonObject("metrics").getInteger("compliance");

        // Culture values → Discipline
        JsonObject culture = ok(api.get("/api/v1/culture/people/" + priya + "/discipline", manager));

        assertEquals(score, culture.getDouble("score"), 1e-9);
        assertEquals(compliance, culture.getJsonObject("metrics").getInteger("compliance"));

        // Team utilization: the Daily updates and Discipline columns
        JsonObject row = ok(api.get("/api/v1/utilization/team", manager)).getJsonArray("people").stream().map(JsonObject.class::cast)
                .filter(r -> priya.equals(r.getString("id"))).findFirst().orElseThrow();

        assertEquals(compliance, row.getInteger("dailyUpdates"), row.encode());
        assertEquals(score, row.getDouble("discipline"), 1e-9);

        // Progress: 1 missed day of about 19 is 90% or more, the Daily updates achievement with the same figure
        assertTrue(compliance >= 90, "compliance " + compliance);

        JsonObject progress = ok(api.get("/api/v1/progress/people/" + priya, manager));

        JsonObject achievement = progress.getJsonArray("achievements").stream().map(JsonObject.class::cast)
                .filter(a -> "Daily updates".equals(a.getString("title"))).findFirst().orElseThrow(() -> new AssertionError(progress.encode()));

        assertEquals("Updated Jira on " + compliance + "% of working days", achievement.getString("detail"));
    }

    @Test
    void withoutLiveIssuesOrSeedRowsThereIsNoDisciplineData() throws Exception
    {
        // a person with no Jira history and no stored rows keeps the "none" source (Not enough input)
        String other = api.queryOne("SELECT p.id::text AS id FROM people p WHERE NOT EXISTS (SELECT 1 FROM daily_updates d"
                + " WHERE d.person_id = p.id) AND NOT EXISTS (SELECT 1 FROM discipline_inputs i WHERE i.person_id = p.id)"
                + " AND p.id <> '" + priya + "' LIMIT 1").getString("id");

        CalcService calc = new CalcService(api.sql(), PulseClock.of(Clock.systemUTC(), TODAY, false), FormulaRegistry.discover());

        JsonObject core = (JsonObject) ResultGuard.unguard(TestApi.await(calc.get("core.discipline", new JsonObject().put("person", other))));

        assertEquals("none", core.getString("source"));
        assertNull(core.getValue("metrics"));
    }

    private static void event(String id, String at, String kind, String from, String to, String account) throws Exception
    {
        api.exec("INSERT INTO issue_events (issue_id, occurred_at, kind, field, from_value, to_value, actor_name, summary, source,"
                + " external_id, synced_at, actor_account_id) SELECT id, '" + at + "+05:30', '" + kind + "', "
                + ("transition".equals(kind) ? "'status'" : "NULL") + ", " + (from == null ? "NULL" : "'" + from + "'") + ", "
                + (to == null ? "NULL" : "'" + to + "'") + ", '" + account + "', '" + kind + "', 'jira', 'JIRA-801:" + id + "', now(), '"
                + account + "' FROM issues WHERE external_id = 'JIRA-801'");
    }

    private static JsonObject ok(HttpResponse<Buffer> res)
    {
        assertEquals(200, res.statusCode(), res.bodyAsString());

        return res.bodyAsJsonObject();
    }

    private static String[] productModules()
    {
        return ModuleRegistry.discover().modules().stream()
                .filter(m -> Files.isDirectory(Path.of("modules", m.id())))
                .map(PulseModule::id)
                .toArray(String[]::new);
    }
}
