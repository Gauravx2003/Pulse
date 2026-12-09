package com.pulse.modules.work;

import com.pulse.calc.core.CalcService;
import com.pulse.calc.core.Discipline;
import com.pulse.calc.core.FormulaRegistry;
import com.pulse.calc.core.PulseClock;
import com.pulse.calc.core.ResultGuard;
import com.pulse.calc.work.WorkloadFormulas;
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
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Change jira-open-issue-flags, task 2.2: {@code work.openIssues {person}} on a day with no active sprint
 * (26 Nov 2026, after the seed's last sprint S43). Live issues credited to Priya's Jira account, with
 * {@code staleDays} 2, {@code activityDays} 30 and a holiday on Tue 24 Nov:
 *
 * <ul>
 *   <li>OI-STALE, In Progress: Priya's last activity Fri 20 Nov (idle Mon, Wed, Thu: 3 working days),
 *       another person's comment on 16 Nov: Stale.</li>
 *   <li>OI-HOLIDAY, In Progress: Priya's last activity Mon 23 Nov; the holiday leaves 2 idle working days,
 *       so it is not Stale (3 without the holiday).</li>
 *   <li>OI-OVERDUE, In Progress in the closed Sprint 42, due 20 Nov, touched today: Overdue only.</li>
 *   <li>OI-DORMANT, In Progress, due 1 Nov, nothing by anyone since 12 Oct (45 days): Dormant, Overdue
 *       kept, Stale dropped.</li>
 *   <li>OI-TODO, To Do, created 25 Nov: in the list, never Not started.</li>
 *   <li>OI-DONE, Done: not in the list.</li>
 *   <li>OI-STALE2, In Progress: Priya's last activity Thu 19 Nov: Stale.</li>
 * </ul>
 *
 * <p>Task 2.3: the Action Center's stale item for Priya counts her 3 stale or overdue open issues with no active
 * sprint; Arjun's live issues are only dormant (one of them overdue) and raise none. Discipline and the
 * performance index read the same before and after the live issues were added.
 */
class OpenIssuesTest
{

    private static final int PORT = 18_380;

    private static final String TODAY = "2026-11-26";

    private static final String ACCOUNT = "priya.oi";

    private static final String ARJUN = "arjun.oi";


    private static TestApi api;

    private static String priya;

    private static String arjun;

    /** Priya's Discipline and index before the live issues were added. */
    private static Object disciplineBefore;

    @BeforeAll
    static void start() throws Exception
    {
        api = TestApi.start(PORT, new JsonObject().put("today", TODAY).put("calc.closePeriods", false), productModules());

        priya = api.queryOne("SELECT id::text AS id FROM people WHERE source = 'seed' AND external_id = 'ps'").getString("id");

        arjun = api.queryOne("SELECT id::text AS id FROM people WHERE source = 'seed' AND external_id = 'am'").getString("id");

        disciplineBefore = get("core.discipline", person());

        api.exec("INSERT INTO external_accounts (tool, tool_account_id, login, person_id) VALUES ('jira', '" + ARJUN + "', '"
                + ARJUN + "', '" + arjun + "')");

        api.exec("INSERT INTO external_accounts (tool, tool_account_id, login, person_id) VALUES ('jira', '" + ACCOUNT + "', '"
                + ACCOUNT + "', '" + priya + "')");

        api.exec("INSERT INTO holidays (holiday_on, name, source) VALUES ('2026-11-24', 'Test holiday', 'test')");

        issue("OI-STALE", "In Progress", null, null);
        event("OI-STALE", "2026-11-16 11:00", "comment", "other.oi");
        event("OI-STALE", "2026-11-20 15:00", "transition", ACCOUNT);

        issue("OI-HOLIDAY", "In Progress", null, null);
        event("OI-HOLIDAY", "2026-11-23 12:00", "transition", ACCOUNT);

        issue("OI-OVERDUE", "In Progress", "2026-11-20", "S42");
        event("OI-OVERDUE", "2026-11-26 10:00", "comment", ACCOUNT);

        issue("OI-DORMANT", "In Progress", "2026-11-01", null);
        event("OI-DORMANT", "2026-10-12 10:00", "transition", ACCOUNT);

        issue("OI-TODO", "To Do", null, null);
        event("OI-TODO", "2026-11-25 10:00", "created", "other.oi");

        issue("OI-DONE", "Done", "2026-11-01", null);
        event("OI-DONE", "2026-11-02 10:00", "transition", ACCOUNT);

        issue("OI-STALE2", "In Progress", null, null);
        event("OI-STALE2", "2026-11-19 10:00", "transition", ACCOUNT);

        issue("OI-ARJUN-1", "In Progress", "2026-10-15", null, ARJUN);
        event("OI-ARJUN-1", "2026-10-01 10:00", "transition", ARJUN);

        issue("OI-ARJUN-2", "In Review", null, null, ARJUN);
        event("OI-ARJUN-2", "2026-10-05 10:00", "transition", ARJUN);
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
    void noSprintIsActiveOnTheTestDay() throws Exception
    {
        assertNull(get(WorkloadFormulas.LIVE_SPRINT, person()), "26 Nov 2026 is after the seed's last sprint");
    }

    @Test
    void staleOutsideASprint() throws Exception
    {
        JsonObject issue = issue(openIssues(), "OI-STALE");

        assertEquals(List.of("Stale"), labels(issue), "3 idle working days > staleDays 2");
        assertEquals(3, issue.getInteger("idle"));
        assertEquals("2026-11-20T15:00", issue.getString("lastActivity"), "the assignee's");
        assertEquals("2026-11-20T15:00", issue.getString("lastAnyActivity"), "the latest by anyone");
        assertFalse(issue.getBoolean("dormant"));
        assertNull(issue.getValue("sprintKey"), "in no sprint");
    }

    @Test
    void aHolidayInTheIdleSpanIsNotCounted() throws Exception
    {
        JsonObject issue = issue(openIssues(), "OI-HOLIDAY");

        assertEquals(2, issue.getInteger("idle"), "Wed and Thu; Tue 24 Nov is a holiday");
        assertEquals(List.of(), labels(issue));
    }

    @Test
    void overdueInAClosedSprint() throws Exception
    {
        JsonObject issue = issue(openIssues(), "OI-OVERDUE");

        assertEquals(List.of("Overdue"), labels(issue));
        assertEquals("S42", issue.getString("sprintKey"), "any sprint, not only the active one");
    }

    @Test
    void dormantDropsStaleAndKeepsOverdue() throws Exception
    {
        JsonObject issue = issue(openIssues(), "OI-DORMANT");

        assertTrue(issue.getBoolean("dormant"), "45 days without activity > activityDays 30");
        assertEquals(List.of("Overdue"), labels(issue), "Stale dropped, Overdue kept");
    }

    @Test
    void notStartedIsNeverSetAndDoneIsLeftOut() throws Exception
    {
        JsonObject open = openIssues();

        assertEquals(List.of(), labels(issue(open, "OI-TODO")), "Not started needs sprint progress");
        assertTrue(open.getJsonArray("issues").stream().map(JsonObject.class::cast).noneMatch(i -> "OI-DONE".equals(i.getString("key"))));
        assertTrue(open.getJsonArray("issues").stream().map(JsonObject.class::cast)
                .noneMatch(i -> labels(i).contains("Not started")), "on no open issue of the person");
    }

    @Test
    void countsMatchTheList() throws Exception
    {
        JsonObject open = openIssues();

        JsonArray issues = open.getJsonArray("issues");

        JsonObject counts = open.getJsonObject("counts");

        assertEquals(issues.size(), counts.getInteger("all"));
        assertEquals(count(issues, "Overdue"), (long) counts.getInteger("overdue"));
        assertEquals(count(issues, "Stale"), (long) counts.getInteger("stale"));
        assertEquals(issues.stream().map(JsonObject.class::cast).filter(i -> i.getBoolean("dormant")).count(),
                (long) counts.getInteger("dormant"));
        assertTrue(counts.getInteger("dormant") >= 1);
        assertEquals(30, open.getInteger("activityDays"));
        assertEquals(2, open.getInteger("staleAfter"));
    }

    // ------------------------------------------------------------------ 2.3 Action Center

    @Test
    void staleItemOutsideASprint() throws Exception
    {
        JsonArray items = actionItems();

        JsonObject item = staleItem(items, "Priya Shah");

        assertEquals("Medium", item.getString("priority"));
        assertEquals("3 issues need attention: 1 overdue, 2 stale (OI-OVERDUE, OI-STALE, OI-STALE2)", item.getString("text"),
                "her stale and overdue open issues; OI-DORMANT and the seed's old issues are dormant");
        assertEquals("work-items", item.getJsonObject("target").getString("module"));
    }

    @Test
    void onlyDormantIssuesRaiseNoItem() throws Exception
    {
        JsonObject open = (JsonObject) get(WorkloadFormulas.OPEN_ISSUES, new JsonObject().put("person", arjun));

        assertTrue(open.getJsonArray("issues").stream().map(JsonObject.class::cast)
                .filter(i -> i.getString("key").startsWith("OI-ARJUN")).allMatch(i -> i.getBoolean("dormant")));
        assertEquals(List.of("Overdue"), labels(issue(open, "OI-ARJUN-1")), "dormant and still overdue");

        assertTrue(actionItems().stream().map(JsonObject.class::cast)
                        .noneMatch(i -> "work.stale".equals(i.getString("key")) && "Arjun Mehta".equals(i.getString("personName"))),
                "no stale item for dormant issues only");
    }

    /**
     * Discipline rule b counts the stale tickets Open issues flags, in any sprint or none (Priya's OI-STALE and
     * OI-STALE2 are in no sprint), never a dormant one; the rest of Discipline is as before.
     */
    @Test
    void disciplineCountsTheStaleOpenIssues() throws Exception
    {
        JsonObject discipline = ((JsonObject) get("core.discipline", person())).copy();

        JsonObject metrics = discipline.getJsonObject("metrics");

        JsonObject before = ((JsonObject) disciplineBefore).getJsonObject("metrics").copy();

        // rule i (jira-hygiene-and-slippage) reads Priya's Jira hygiene now that she has Jira data; her live issues
        // are no unexcused violations, so it costs nothing
        JsonObject jira = (JsonObject) metrics.remove("jira");

        assertEquals(0, jira.getInteger("unexcused"), "no hygiene adjustment");

        JsonObject open = (JsonObject) get(WorkloadFormulas.OPEN_ISSUES, person());

        int stale = open.getJsonObject("counts").getInteger("stale");

        assertTrue(stale > before.getInteger("stale"), "the off-sprint stale issues count: " + stale);
        assertEquals(stale, metrics.getInteger("stale"), "Discipline counts what Open issues flags Stale");

        for (String key : List.of("days", "updated", "compliance", "base", "replan", "status", "process"))
        {
            assertEquals(before.getValue(key), metrics.getValue(key), key + " is unchanged");
        }

        // rule b costs 0.5 from 3 stale tickets, or from any at a base of 5
        boolean costs = stale >= Discipline.STALE_LIMIT || metrics.getInteger("base") == 5;

        assertEquals(costs, metrics.getJsonArray("adjustments").stream().map(JsonObject.class::cast)
                .anyMatch(a -> "b".equals(a.getString("rule"))), stale + " stale: " + metrics.getJsonArray("adjustments"));
    }

    /**
     * The Admin's Do today list on 26 Nov holds Attendance's month-missing items, which have no person
     * ({@code personName} null). Sorting them answered 500 before the sort read a null as "".
     */
    @Test
    void itemsWithoutAPersonSortWithoutFailing() throws Exception
    {
        HttpResponse<Buffer> res = api.get("/api/v1/action_center/items", RoleMatrix.session(api, RoleMatrix.ADMIN));

        assertEquals(200, res.statusCode(), res.bodyAsString());
        assertTrue(res.bodyAsJsonObject().getJsonArray("items").stream().map(JsonObject.class::cast)
                        .anyMatch(i -> "attendance.month-missing".equals(i.getString("key"))),
                "an item without a person is in the list: " + res.bodyAsString());
    }

    /** Rahul's Do today list: Priya and Arjun both report to him. */
    private static JsonArray actionItems() throws Exception
    {
        HttpResponse<Buffer> res = api.get("/api/v1/action_center/items", RoleMatrix.session(api, RoleMatrix.MANAGER));

        assertEquals(200, res.statusCode(), res.bodyAsString());

        return res.bodyAsJsonObject().getJsonArray("items");
    }

    private static JsonObject staleItem(JsonArray items, String name)
    {
        return items.stream().map(JsonObject.class::cast)
                .filter(i -> "work.stale".equals(i.getString("key")) && name.equals(i.getString("personName"))).findFirst()
                .orElseThrow(() -> new AssertionError("no stale item for " + name + ": " + items.encode()));
    }

    // ------------------------------------------------------------------ 3.1 Open issues view

    @Test
    void openIssuesViewFiltersWithCountsAndIgnoresThePeriod() throws Exception
    {
        TestApi.Session rahul = RoleMatrix.session(api, RoleMatrix.MANAGER);

        String base = "/api/v1/work/people/" + priya + "/work-items?view=open";

        JsonObject all = ok(api.get(base, rahul));

        assertEquals("open", all.getString("view"));
        assertEquals("Priya Shah", all.getJsonObject("person").getString("name"));
        assertEquals(30, all.getInteger("activityDays"));

        JsonObject chips = all.getJsonObject("chips");

        assertEquals(all.getJsonArray("items").size(), chips.getInteger("all"));
        assertEquals(List.of("OI-DORMANT", "OI-OVERDUE"), keys(ok(api.get(base + "&filter=overdue&source=jira", rahul))),
                "Overdue: the dormant one keeps it");
        assertEquals(List.of("OI-STALE", "OI-STALE2"), keys(ok(api.get(base + "&filter=stale&source=jira&sort=key", rahul))));
        assertTrue(keys(ok(api.get(base + "&filter=dormant", rahul))).contains("OI-DORMANT"));
        assertEquals(chips.getInteger("dormant"), ok(api.get(base + "&filter=dormant", rahul)).getJsonArray("items").size());

        JsonObject jira = ok(api.get(base + "&source=jira&sort=due", rahul));

        assertEquals(6, jira.getJsonObject("chips").getInteger("all"), "Priya's 6 open live issues");
        assertEquals("OI-DORMANT", keys(jira).get(0), "due 1 Nov first; issues with no due date last, no failure");
        assertEquals(List.of("OI-HOLIDAY"), keys(ok(api.get(base + "&source=jira&q=holiday", rahul))), "search");

        assertEquals(keys(all), keys(ok(api.get(base + "&period=s:S42", rahul))), "the period does not change the view");

        assertEquals(400, api.get(base.replace("view=open", "view=board"), rahul).statusCode());
        assertEquals(400, api.get(base + "&filter=review", rahul).statusCode(), "the live sprint's filters are not the view's");

        // an Action center row's keys: only those issues, with chips counted over them
        JsonObject named = ok(api.get(base + "&keys=OI-STALE,OI-OVERDUE,NOT-PRIYAS&sort=key", rahul));

        assertEquals(List.of("OI-OVERDUE", "OI-STALE"), keys(named), "only the named issues of the person");
        assertEquals(2, named.getJsonObject("chips").getInteger("all"));
        assertEquals(new JsonArray().add("OI-STALE").add("OI-OVERDUE").add("NOT-PRIYAS"), named.getJsonArray("keys"));
        assertEquals(List.of("OI-STALE"), keys(ok(api.get(base + "&keys=OI-STALE,OI-OVERDUE&filter=stale", rahul))),
                "the filters apply within the named issues");
        assertEquals(400, api.get(base.replace("view=open", "period=s:S42") + "&keys=OI-STALE", rahul).statusCode(),
                "keys belong to the open view");
        String tooMany = String.join(",", java.util.stream.IntStream.rangeClosed(1, 101).mapToObj(i -> "K-" + i).toList());

        assertEquals(400, api.get(base + "&keys=" + tooMany, rahul).statusCode(), "at most 100 keys");
    }

    private static JsonObject ok(HttpResponse<Buffer> res)
    {
        assertEquals(200, res.statusCode(), res.bodyAsString());

        return res.bodyAsJsonObject();
    }

    private static List<String> keys(JsonObject body)
    {
        return body.getJsonArray("items").stream().map(i -> ((JsonObject) i).getString("key")).toList();
    }

    // ------------------------------------------------------------------ helpers

    private static JsonObject openIssues() throws Exception
    {
        return (JsonObject) get(WorkloadFormulas.OPEN_ISSUES, person());
    }

    private static JsonObject person()
    {
        return new JsonObject().put("person", priya);
    }

    /**
     * A formula's value from a fresh {@link CalcService}, so nothing is cached.
     */
    static Object get(String formula, JsonObject params) throws Exception
    {
        CalcService calc = new CalcService(api.sql(), PulseClock.of(Clock.systemUTC(), TODAY, false), FormulaRegistry.discover());

        return ResultGuard.unguard(TestApi.await(calc.get(formula, params)));
    }

    private static JsonObject issue(JsonObject open, String key)
    {
        return open.getJsonArray("issues").stream().map(JsonObject.class::cast).filter(i -> key.equals(i.getString("key")))
                .findFirst().orElseThrow(() -> new AssertionError(key + " not in " + open.encode()));
    }

    private static List<String> labels(JsonObject issue)
    {
        return issue.getJsonArray("flags").stream().map(f -> ((JsonArray) f).getString(1))
                .filter(l -> List.of("Overdue", "Stale", "Not started").contains(l)).toList();
    }

    private static long count(JsonArray issues, String label)
    {
        return issues.stream().map(JsonObject.class::cast).filter(i -> labels(i).contains(label)).count();
    }

    private static void issue(String key, String status, String dueOn, String sprint) throws Exception
    {
        issue(key, status, dueOn, sprint, ACCOUNT);
    }

    private static void issue(String key, String status, String dueOn, String sprint, String account) throws Exception
    {
        api.exec("INSERT INTO issues (key, summary, status, due_on, sprint_id, source, external_id, synced_at, assignee_account_id)"
                + " VALUES ('" + key + "', 'Live issue " + key + "', '" + status + "', " + (dueOn == null ? "NULL" : "'" + dueOn + "'")
                + ", " + (sprint == null ? "NULL" : "(SELECT id FROM sprints WHERE key = '" + sprint + "')")
                + ", 'jira', '" + key + "', now(), '" + account + "')");
    }

    private static void event(String key, String at, String kind, String account) throws Exception
    {
        api.exec("INSERT INTO issue_events (issue_id, occurred_at, kind, actor_name, summary, source, external_id, synced_at,"
                + " actor_account_id) SELECT id, '" + at + "+05:30', '" + kind + "', 'Someone', 'Event', 'jira', '" + key + ":" + at
                + "', now(), '" + account + "' FROM issues WHERE key = '" + key + "'");
    }

    static String[] productModules()
    {
        return ModuleRegistry.discover().modules().stream()
                .filter(m -> Files.isDirectory(Path.of("modules", m.id())))
                .map(PulseModule::id)
                .toArray(String[]::new);
    }
}
