package com.pulse.calc.work;

import com.pulse.testsupport.Oracle;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Task 9.1: {@link TeamViews} against the prototype's Team utilization page ({@code pTeam} rendered as
 * {@code rahul@}), fed with the prototype's own per-person metrics, plus the rules the page does not
 * show directly: band edges, onboarding recipients, the skills match, heatmap cells and closed-period
 * KPIs.
 */
class TeamViewsTest
{

    private static Oracle oracle;

    private static JsonObject rules;

    private static List<JsonObject> rows;

    private static Map<String, List<JsonObject>> toDo;

    private static String page;

    @BeforeAll
    static void start() throws Exception
    {
        oracle = Oracle.start();

        rules = (JsonObject) oracle.eval("S.rules");

        JsonArray people = (JsonArray) oracle.eval("""
                PEOPLE.map(function(p){var m=metrics(p);return {id:p.id,name:p.name,level:p.level,util:m.util,work:m.work,
                cap:m.cap,open:m.open.length,stale:m.stale.length,onboarding:onboarding(p.id),
                toDo:p.tasks.filter(function(t){return t.status==='To Do'}).map(function(t){return {key:t.key,summary:t.summary,remainingHours:t.rem}})}})""");

        rows = new ArrayList<>();

        toDo = new HashMap<>();

        for (Object item : people)
        {
            JsonObject row = (JsonObject) item;

            List<JsonObject> waiting = new ArrayList<>();

            row.getJsonArray("toDo").forEach(t -> waiting.add((JsonObject) t));

            toDo.put(row.getString("id"), waiting);

            rows.add(row);
        }

        page = (String) oracle.eval("(function(){S.uid='u-rn';return pTeam()})()");
    }

    @AfterAll
    static void stop()
    {
        oracle.close();
    }

    // ------------------------------------------------------------------ against the prototype page

    @Test
    void liveKpisMatchThePrototypePage()
    {
        JsonObject kpis = TeamViews.liveKpis(rows, rules);

        List<String> stats = stats(page);

        assertEquals(stats.get(0), kpis.getInteger("utilization") + "%");
        assertEquals(stats.get(1), kpis.getJsonArray("overloaded").size() + "/ " + kpis.getInteger("people"));
        assertEquals(stats.get(2), kpis.getJsonArray("underUtilized").size() + "/ " + kpis.getInteger("countable"));
        assertEquals(stats.get(3), kpis.getInteger("stale") + "/ " + kpis.getInteger("open") + " open");

        assertEquals("Priya Shah", kpis.getJsonArray("overloaded").getJsonObject(0).getString("name"));
        assertEquals(2, kpis.getInteger("onboarding"));
    }

    @Test
    void thePlat2198SuggestionReadsAsInThePrototype()
    {
        JsonObject suggestion = TeamViews.rebalance(rows, toDo, TeamViews::skillsMatch, rules);

        String expected = "Move PLAT-2198 (24 h) from Priya Shah (171%) to Dev Patel (52%). New levels ≈ 104% and 96%.";

        assertEquals(expected, suggestion.getString("text"));
        assertEquals(expected, prototypeSuggestion(page));

        assertEquals("PLAT-2198", suggestion.getJsonObject("issue").getString("key"));
        assertEquals(104, suggestion.getJsonObject("from").getInteger("after"));
        assertEquals(96, suggestion.getJsonObject("to").getInteger("after"));
    }

    // ------------------------------------------------------------------ rules

    @Test
    void exactly100IsAtCapacityAnd100Point1IsOver()
    {
        assertEquals("At capacity", Workload.band(100, rules).getString(1));
        assertEquals("Over", Workload.band(100.1, rules).getString(1));

        List<JsonObject> team = List.of(row("a", "A", 100, 6, 6, false), row("b", "B", 100.1, 6.006, 6, false));

        JsonArray overloaded = TeamViews.liveKpis(team, rules).getJsonArray("overloaded");

        assertEquals(1, overloaded.size());
        assertEquals("B", overloaded.getJsonObject(0).getString("name"));
    }

    @Test
    void anOnboardingJoinerIsNeverUnderUsedNorARecipient()
    {
        List<JsonObject> team = List.of(
                row("a", "Asha", 150, 9, 6, false),
                row("b", "Bala", 10, 0.9, 9, true));

        Map<String, List<JsonObject>> work = Map.of("a", List.of(issue("X-1", 12)));

        assertTrue(TeamViews.liveKpis(team, rules).getJsonArray("underUtilized").isEmpty());
        assertNull(TeamViews.rebalance(team, work, TeamViews::skillsMatch, rules));
    }

    @Test
    void theSuggestionMovesTheBiggestToDoIssueToTheFirstMatchingPerson()
    {
        List<JsonObject> team = List.of(
                row("a", "Asha", 150, 9, 6, false).put("level", "L3"),
                row("b", "Bala", 50, 4.5, 9, false).put("level", "L2"),
                row("c", "Chen", 40, 3.6, 9, false).put("level", "L4"));

        Map<String, List<JsonObject>> work = Map.of("a", List.of(issue("X-1", 6), issue("X-2", 12.25)));

        JsonObject suggestion = TeamViews.rebalance(team, work, TeamViews::skillsMatch, rules);

        assertEquals("X-2", suggestion.getJsonObject("issue").getString("key"));
        assertEquals("Chen", suggestion.getJsonObject("to").getString("name"), "Bala is a level below Asha");
        assertTrue(suggestion.getString("text").startsWith("Move X-2 (12.3 h) from Asha (150%) to Chen (40%)."), suggestion.getString("text"));
        assertNull(suggestion.getJsonObject("issue").getValue("htmlUrl"), "a seed issue has no tool link");
    }

    @Test
    void unassignedLiveIssuesAreTotalledForTheTeamAndAddedToItsOpenIssues()
    {
        List<JsonObject> loose = List.of(
                new JsonObject().put("key", "JIRA-9").put("summary", "B").put("status", "In Progress").put("storyPoints", 3)
                        .put("estimateHours", 10).put("spentHours", 4).put("htmlUrl", "http://jira.test/browse/JIRA-9"),
                new JsonObject().put("key", "JIRA-2").put("summary", "A").put("status", "To Do").put("storyPoints", 2)
                        .put("remainingHours", 5),
                new JsonObject().put("key", "JIRA-5").put("summary", "C").put("status", "Done").put("storyPoints", 1)
                        .put("remainingHours", 7));

        JsonObject unassigned = TeamViews.unassigned(loose);

        assertEquals(2, unassigned.getInteger("open"));
        assertEquals(6.0, unassigned.getDouble("storyPoints"));
        assertEquals(11.0, unassigned.getDouble("remainingHours"), "5 h left plus 10 - 4, nothing for the done issue");
        assertEquals(List.of("JIRA-2", "JIRA-5", "JIRA-9"),
                unassigned.getJsonArray("items").stream().map(i -> ((JsonObject) i).getString("key")).toList());
        assertEquals("http://jira.test/browse/JIRA-9", unassigned.getJsonArray("items").getJsonObject(2).getString("htmlUrl"));

        JsonObject people = TeamViews.liveKpis(rows, rules);

        JsonObject team = TeamViews.liveKpis(rows, rules, unassigned.getInteger("open"));

        assertEquals(people.getInteger("open") + 2, team.getInteger("open"));
        assertEquals(people.getInteger("stale"), team.getInteger("stale"), "an issue with no person is never stale");
        assertEquals(people.getValue("utilization"), team.getValue("utilization"), "it has no capacity to load");
    }

    @Test
    void aLiveIssueSuggestionKeepsItsJiraLink()
    {
        List<JsonObject> team = List.of(
                row("a", "Asha", 150, 9, 6, false).put("level", "L3"),
                row("c", "Chen", 40, 3.6, 9, false).put("level", "L4"));

        Map<String, List<JsonObject>> work = Map.of("a",
                List.of(issue("JIRA-7", 12).put("htmlUrl", "http://jira.test/browse/JIRA-7"), issue("X-1", 6)));

        JsonObject suggestion = TeamViews.rebalance(team, work, TeamViews::skillsMatch, rules);

        assertEquals("JIRA-7", suggestion.getJsonObject("issue").getString("key"));
        assertEquals("http://jira.test/browse/JIRA-7", suggestion.getJsonObject("issue").getString("htmlUrl"));
    }

    @Test
    void ratedSkillsMustShareOneHeldAtLevel3()
    {
        JsonObject from = new JsonObject().put("level", "L3")
                .put("skills", new JsonArray().add(skill("Go / backend", 4)).add(skill("Observability", 4)));

        JsonObject weak = new JsonObject().put("level", "L3").put("skills", new JsonArray().add(skill("go / Backend", 2)));

        JsonObject strong = new JsonObject().put("level", "L3").put("skills", new JsonArray().add(skill("Observability", 3)));

        JsonObject unrated = new JsonObject().put("level", "L3");

        assertFalse(TeamViews.skillsMatch(from, weak));
        assertTrue(TeamViews.skillsMatch(from, strong));
        assertTrue(TeamViews.skillsMatch(from, unrated));
        assertFalse(TeamViews.skillsMatch(from, new JsonObject().put("level", "L2")));
    }

    @Test
    void heatmapCellsLabelPreJoiningLeaveVisitAndTraining()
    {
        JsonArray load = new JsonArray()
                .add(day("2026-09-21", "logged", 6.0, null))
                .add(day("2026-09-22", "logged", null, "Leave"))
                .add(day("2026-09-23", "logged", null, "Customer visit"))
                .add(day("2026-09-28", "planned", 4.0, null));

        JsonArray cells = TeamViews.heatmapRow(load, "2026-09-22", false, 130, rules);

        assertEquals("prejoin", cells.getJsonObject(0).getString("kind"));
        assertEquals("Leave", cells.getJsonObject(1).getString("label"));
        assertNull(cells.getJsonObject(1).getValue("value"), "a leave cell has no utilization value");
        assertEquals("Visit", cells.getJsonObject(2).getString("label"));
        assertEquals(130, cells.getJsonObject(3).getInteger("value"), "from today the live utilization");
        assertEquals("Critical", cells.getJsonObject(3).getJsonArray("band").getString(1));

        JsonArray logged = TeamViews.heatmapRow(load, null, false, 130, rules);

        assertEquals(100, logged.getJsonObject(0).getInteger("value"), "6 h logged of 6 focus hours");

        JsonArray training = TeamViews.heatmapRow(load, null, true, 0, rules);

        assertEquals("Training", training.getJsonObject(3).getString("label"));
        assertEquals("Leave", training.getJsonObject(1).getString("label"), "leave wins over training");
    }

    @Test
    void closedKpisUseLoggedHoursOverWorkingDaysAndSkipNewJoiners()
    {
        List<JsonObject> team = List.of(
                new JsonObject().put("id", "a").put("name", "Asha").put("logged", 80.0).put("work", 10.0)
                        .put("com", 20.0).put("dsp", 15.0).put("carry", 2).put("util", 100.0),
                new JsonObject().put("id", "b").put("name", "Bala").put("logged", 16.0).put("work", 10.0)
                        .put("com", 10.0).put("dsp", 10.0).put("carry", 0).put("util", 20.0).put("newJoiner", true),
                new JsonObject().put("id", "c").put("name", "Chen").put("logged", 96.0).put("work", 10.0)
                        .put("com", 0.0).put("dsp", 0.0).put("carry", 1).put("util", 120.0));

        JsonObject kpis = TeamViews.closedKpis(team, rules);

        assertEquals(80, kpis.getInteger("utilization"), "192 h over 30 days × 8 h");
        assertEquals(25.0, kpis.getDouble("storyPointsDone"), 1e-9);
        assertEquals(83, kpis.getInteger("commitment"));
        assertEquals(3, kpis.getInteger("carriedOver"));
        assertEquals("Chen", kpis.getJsonArray("over").getJsonObject(0).getString("name"));
        assertTrue(kpis.getJsonArray("under").isEmpty(), "Bala is a new joiner");
    }

    @Test
    void withoutStoryPointsTheTeamCountsIssues()
    {
        JsonObject a = SprintMetrics.of(List.of(issue("A-1", "Done", null), issue("A-2", "Done", null), issue("A-3", "In Progress", null)),
                new JsonObject());

        JsonObject b = SprintMetrics.of(List.of(issue("B-1", "Done", 0.0)), new JsonObject());

        assertEquals("issues", a.getString("unit"));
        assertEquals(3.0, a.getDouble("com"), 1e-9);
        assertEquals(2.0, a.getDouble("dsp"), 1e-9);
        assertEquals(67, a.getInteger("commit"), "2 of 3 issues");

        List<JsonObject> team = new ArrayList<>();

        for (JsonObject m : List.of(a, b))
        {
            team.add(new JsonObject().put("id", m.hashCode() + "").put("name", "P").put("logged", 0.0).put("work", 1.0)
                    .put("com", m.getValue("com")).put("dsp", m.getValue("dsp")).put("unit", m.getString("unit"))
                    .put("comSp", m.getValue("comSp")).put("dspSp", m.getValue("dspSp"))
                    .put("issuesCommitted", m.getValue("issues")).put("doneIssues", m.getValue("doneIssues"))
                    .put("carry", 0).put("util", 80.0));
        }

        JsonObject kpis = TeamViews.closedKpis(team, rules);

        assertEquals("issues", kpis.getString("unit"));
        assertEquals(4.0, kpis.getDouble("committed"), 1e-9);
        assertEquals(3.0, kpis.getDouble("storyPointsDone"), 1e-9);
        assertEquals(75, kpis.getInteger("commitment"));
    }

    @Test
    void anyStoryPointsKeepPointsForTheSprintAndTheTeam()
    {
        JsonObject m = SprintMetrics.of(List.of(issue("A-1", "Done", 3.0), issue("A-2", "In Progress", null)), new JsonObject());

        assertEquals("SP", m.getString("unit"));
        assertEquals(3.0, m.getDouble("com"), 1e-9);
        assertEquals(100, m.getInteger("commit"));

        JsonObject empty = SprintMetrics.of(List.of(), new JsonObject());

        assertEquals("issues", empty.getString("unit"), "no story points committed: counted in issues, also with none");
        assertEquals(0.0, empty.getDouble("com"), 1e-9);
        assertNull(empty.getValue("commit"), "nothing committed");
    }

    @Test
    void onTimeDeliveryCountsDoneIssuesWhoseDevFinishedByTheDevDeadline()
    {
        JsonObject m = SprintMetrics.of(List.of(
                issue("A-1", "Done", null).put("devDue", "2026-11-20").put("devDone", "2026-11-19"),
                issue("A-2", "Done", null).put("devDue", "2026-11-20").put("devDone", "2026-11-20"),
                issue("A-3", "Done", null).put("devDue", "2026-11-20").put("devDone", "2026-11-23"),
                issue("A-4", "Done", null).put("devDone", "2026-11-19"),
                issue("A-5", "In Progress", null).put("devDue", "2026-11-18")), new JsonObject());

        assertEquals(3, m.getInteger("withDeadline"), "done with a Dev deadline; no deadline and not done are left out");
        assertEquals(2, m.getInteger("onTime"), "handed on on the deadline day counts as on time");
    }

    private static JsonObject issue(String key, String status, Double points)
    {
        return new JsonObject().put("key", key).put("status", status).put("storyPoints", points);
    }

    @Test
    void aClosedPeriodHeatmapShowsLoggedHoursOnWorkingDaysUpToToday()
    {
        JsonArray facts = new JsonArray()
                .add(day("2026-11-02", true, false).put("beforeJoining", true))
                .add(day("2026-11-03", true, false).put("hours", 6.0))
                .add(day("2026-11-04", true, false).put("leave", true))
                .add(day("2026-11-05", true, false).put("visit", true).put("hours", 8.0))
                .add(day("2026-11-06", true, true))
                .add(day("2026-11-07", false, false).put("hours", 3.0))
                .add(day("2026-11-09", true, false).put("hours", 1.5))
                .add(day("2026-11-10", true, false).put("hours", 9.0));

        JsonArray cells = TeamViews.periodHeatmapRow(facts, java.time.LocalDate.parse("2026-11-09"), rules);

        // the holiday, the weekend and the day after today are left out
        assertEquals(List.of("2026-11-02", "2026-11-03", "2026-11-04", "2026-11-05", "2026-11-09"),
                cells.stream().map(c -> ((JsonObject) c).getString("date")).toList());
        assertEquals("—", cells.getJsonObject(0).getString("label"));
        assertEquals(6.0 / rules.getDouble("focus", 6.0) * 100, cells.getJsonObject(1).getInteger("value"), 1);
        assertEquals("Leave", cells.getJsonObject(2).getString("label"));
        assertEquals("Visit", cells.getJsonObject(3).getString("label"));
        assertTrue(cells.getJsonObject(4).getBoolean("today"));
        assertNotNull(cells.getJsonObject(4).getString("band"));
    }

    private static JsonObject day(String date, boolean weekday, boolean holiday)
    {
        return new JsonObject().put("date", date).put("weekday", weekday).put("holiday", holiday).put("hours", 0.0);
    }

    @Test
    void sprintUtilizationIsAForecastForTheLiveSprint()
    {
        assertEquals(70, TeamViews.sprintUtilization(true, List.of(100.0, 40.0), 0, 0, rules));
        assertEquals(75, TeamViews.sprintUtilization(false, List.of(), 60, 10, rules));
        assertEquals(0, TeamViews.sprintUtilization(false, List.of(), 60, 0, rules));
    }

    // ------------------------------------------------------------------ helpers

    private static List<String> stats(String html)
    {
        Matcher m = Pattern.compile("pl-stat-value\">([^<]*)<small>([^<]*)").matcher(html);

        List<String> out = new ArrayList<>();

        while (m.find())
        {
            out.add(m.group(1) + m.group(2));
        }

        return out;
    }

    private static String prototypeSuggestion(String html)
    {
        Matcher m = Pattern.compile("(Move <b>.*?)</span>").matcher(html);

        assertTrue(m.find(), "the prototype page shows a suggestion");

        return m.group(1).replaceAll("<[^>]+>", "");
    }

    @Test
    void someoneWithOverdueWorkIsNeverSuggestedAsFree()
    {
        JsonObject rules = new JsonObject().put("under", 60.0).put("focus", 6.0);

        List<JsonObject> rows = List.of(
                row("a", "Asha Rao", 150, 15, 10, false),
                row("b", "Bala Iyer", 55, 5.5, 10, false).put("overdue", 2),
                row("c", "Chitra Das", 50, 5, 10, false));

        Map<String, List<JsonObject>> toDo = Map.of("a", List.of(issue("A-1", 12)));

        JsonObject suggestion = TeamViews.rebalance(rows, toDo, (from, to) -> true, rules);

        assertEquals("c", suggestion.getJsonObject("to").getString("id"), "Bala, first below the under rule, has overdue work");

        assertNull(TeamViews.rebalance(List.of(rows.get(0), rows.get(1)), toDo, (from, to) -> true, rules), "nobody else is free");
    }

    @Test
    void plannedKpisAreTheTeamsPlannedWorkOverItsCapacity()
    {
        JsonObject rules = new JsonObject().put("under", 60.0).put("healthy", 85.0).put("over", 120.0);

        List<JsonObject> rows = List.of(
                new JsonObject().put("id", "a").put("planWork", 14.0).put("cap", 10).put("open", 5),
                new JsonObject().put("id", "b").put("planWork", 4.0).put("cap", 10).put("open", 2),
                new JsonObject().put("id", "c").put("open", 0));

        JsonObject kpis = TeamViews.plannedKpis(rows, rules, 3);

        assertTrue(kpis.getBoolean("planned"));
        assertEquals(90, kpis.getInteger("utilization"), "18 d of open work over 20 d of capacity");
        assertEquals(new JsonArray().add("accent").add("At capacity"), kpis.getJsonArray("band"));
        assertEquals(10, kpis.getInteger("open"), "the team's open issues and the 3 that count for nobody");
        assertEquals(3, kpis.getInteger("unassignedOpen"));

        JsonObject none = TeamViews.plannedKpis(List.of(), rules, 0);

        assertNull(none.getValue("utilization"));
        assertNull(none.getValue("band"));
    }

    private static JsonObject row(String id, String name, double util, double work, double cap, boolean onboarding)
    {
        return new JsonObject().put("id", id).put("name", name).put("util", util).put("work", work).put("cap", cap)
                .put("open", 0).put("stale", 0).put("onboarding", onboarding);
    }

    private static JsonObject issue(String key, double hours)
    {
        return new JsonObject().put("key", key).put("summary", key).put("remainingHours", hours);
    }

    private static JsonObject skill(String name, int current)
    {
        return new JsonObject().put("skill", name).put("current", current);
    }

    // ------------------------------------------------------------------ interval vs worklog hours

    /** Focus 6 h, day 8 h and the default bands, independent of the prototype's rules. */
    private static final JsonObject SPLIT_RULES = new JsonObject()
            .put("focus", 6.0).put("dayHours", 8.0).put("under", 60.0).put("healthy", 85.0).put("over", 120.0);

    @Test
    void aFullDayInProgressFromWorkIntervalsIsAtCapacityNotCritical()
    {
        JsonObject fullDay = new JsonObject().put("hours", 8.0).put("intervalHours", 8.0);

        assertEquals(100, TeamViews.dayUtilization(fullDay, SPLIT_RULES), "8 h of intervals over 8 day hours");
        assertEquals("At capacity", Workload.band(TeamViews.dayUtilization(fullDay, SPLIT_RULES), SPLIT_RULES).getString(1));

        assertEquals(50, TeamViews.dayUtilization(new JsonObject().put("hours", 4.0).put("intervalHours", 4.0), SPLIT_RULES));
    }

    @Test
    void aDayNeverReadsAbove200Percent()
    {
        // five issues in progress at once (40 h of load on an 8 h day) read 200%, still Critical
        JsonObject parallel = new JsonObject().put("hours", 8.0).put("intervalHours", 8.0).put("intervalLoad", 40.0);

        assertEquals(200, TeamViews.dayUtilization(parallel, SPLIT_RULES));
        assertEquals("Critical", Workload.band(TeamViews.dayUtilization(parallel, SPLIT_RULES), SPLIT_RULES).getString(1));

        // worklogs alone cannot pass the cap either: 18 h logged of 6 focus hours
        assertEquals(200, TeamViews.dayUtilization(new JsonObject().put("hours", 18.0), SPLIT_RULES));

        // just under the cap is kept as it is
        assertEquals(150, TeamViews.dayUtilization(new JsonObject().put("hours", 8.0).put("intervalHours", 8.0).put("intervalLoad", 12.0),
                SPLIT_RULES));
    }

    @Test
    void worklogHoursStillCountAgainstFocusHours()
    {
        assertEquals(133, TeamViews.dayUtilization(new JsonObject().put("hours", 8.0), SPLIT_RULES), "8 h logged of 6 focus hours");
        assertEquals(100, TeamViews.dayUtilization(new JsonObject().put("hours", 6.0).put("intervalHours", 0.0), SPLIT_RULES));
        assertEquals(0, TeamViews.dayUtilization(new JsonObject().put("hours", 0.0), SPLIT_RULES));
        assertEquals(0, TeamViews.dayUtilization(new JsonObject(), SPLIT_RULES), "no hours at all");
    }

    @Test
    void aMixedDayDividesEachSourceByItsOwnHours()
    {
        // 3 h logged on one issue (3 / 6 = 50%) and 4 h in progress on another (4 / 8 = 50%)
        assertEquals(100, TeamViews.dayUtilization(new JsonObject().put("hours", 7.0).put("intervalHours", 4.0), SPLIT_RULES));

        // interval hours never count for more than the day's hours
        assertEquals(100, TeamViews.dayUtilization(new JsonObject().put("hours", 8.0).put("intervalHours", 12.0), SPLIT_RULES));
    }

    @Test
    void concurrentIssuesInProgressRaiseTheDayAboveCapacity()
    {
        // two issues in progress 10:00-18:00: 8 h covered, a 16 h load
        JsonObject twoIssues = new JsonObject().put("hours", 8.0).put("intervalHours", 8.0).put("intervalLoad", 16.0);

        assertEquals(200, TeamViews.dayUtilization(twoIssues, SPLIT_RULES));
        assertEquals("Critical", Workload.band(200, SPLIT_RULES).getString(1));

        // one issue all day and one half the day: 12 h load
        assertEquals(150, TeamViews.dayUtilization(new JsonObject().put("hours", 8.0).put("intervalHours", 8.0)
                .put("intervalLoad", 12.0), SPLIT_RULES));

        // one issue all day: the load is its hours
        assertEquals(100, TeamViews.dayUtilization(new JsonObject().put("hours", 8.0).put("intervalHours", 8.0)
                .put("intervalLoad", 8.0), SPLIT_RULES));

        // 3 h of worklogs (50%) and two issues in progress for 4 h each (8 h load, 100%)
        assertEquals(150, TeamViews.dayUtilization(new JsonObject().put("hours", 7.0).put("intervalHours", 4.0)
                .put("intervalLoad", 8.0), SPLIT_RULES));
    }

    @Test
    void theHeatmapsReadTheIntervalLoad()
    {
        JsonArray load = new JsonArray().add(day("2026-09-21", "logged", 8.0, null).put("intervalHours", 8.0).put("intervalLoad", 16.0));

        assertEquals(200, TeamViews.heatmapRow(load, null, false, 90, SPLIT_RULES).getJsonObject(0).getInteger("value"));

        JsonArray facts = new JsonArray().add(day("2026-11-03", true, false).put("hours", 8.0).put("intervalHours", 8.0)
                .put("intervalLoad", 12.0));

        JsonObject cell = TeamViews.periodHeatmapRow(facts, java.time.LocalDate.parse("2026-11-03"), SPLIT_RULES).getJsonObject(0);

        assertEquals(150, cell.getInteger("value"));
        assertEquals("Critical", cell.getJsonArray("band").getString(1));
    }

    @Test
    void bothHeatmapsUseDayHoursForIntervalDays()
    {
        JsonArray load = new JsonArray()
                .add(day("2026-09-21", "logged", 8.0, null).put("intervalHours", 8.0))
                .add(day("2026-09-22", "logged", 8.0, null))
                .add(day("2026-09-23", "logged", 0.0, null));

        JsonArray live = TeamViews.heatmapRow(load, null, false, 90, SPLIT_RULES);

        assertEquals(100, live.getJsonObject(0).getInteger("value"), "a full day in progress");
        assertEquals("At capacity", live.getJsonObject(0).getJsonArray("band").getString(1));
        assertEquals(133, live.getJsonObject(1).getInteger("value"), "8 h of worklogs");
        assertEquals(0, live.getJsonObject(2).getInteger("value"));

        JsonArray facts = new JsonArray()
                .add(day("2026-11-03", true, false).put("hours", 8.0).put("intervalHours", 8.0))
                .add(day("2026-11-04", true, false).put("hours", 8.0))
                .add(day("2026-11-05", true, false).put("hours", 7.0).put("intervalHours", 4.0));

        JsonArray closed = TeamViews.periodHeatmapRow(facts, java.time.LocalDate.parse("2026-11-05"), SPLIT_RULES);

        assertEquals(100, closed.getJsonObject(0).getInteger("value"));
        assertEquals("At capacity", closed.getJsonObject(0).getJsonArray("band").getString(1));
        assertEquals(133, closed.getJsonObject(1).getInteger("value"));
        assertEquals("Critical", closed.getJsonObject(1).getJsonArray("band").getString(1));
        assertEquals(100, closed.getJsonObject(2).getInteger("value"));
    }

    @Test
    void staleIssuesKeepTheCountedKeysWithTheirSignalsIdleLongestFirst()
    {
        JsonObject person = new JsonObject().put("id", "p1").put("name", "Priya Shah");

        JsonArray issues = new JsonArray()
                .add(issue("PLAT-1", 3, new JsonArray().add(flag("accent", "Stale")).add(flag("warn", "Estimate +50%"))))
                .add(issue("PLAT-2", 0, new JsonArray().add(flag("danger", "Overdue"))).put("statusName", "In Review"))
                .add(issue("PLAT-3", 9, new JsonArray().add(flag("accent", "Not started"))))
                .add(issue("PLAT-4", 7, new JsonArray().add(flag("warn", "Low logged time"))));

        List<JsonObject> stale = TeamViews.staleIssues(person, new JsonArray().add("PLAT-1").add("PLAT-2").add("PLAT-3"), issues);

        assertEquals(3, stale.size(), "PLAT-4 is not in the stale keys");
        assertEquals(new JsonArray().add("Stale"), stale.get(0).getJsonArray("flags"), "only the signals that count");
        assertEquals("Priya Shah", stale.get(0).getString("assignee"));
        assertEquals("p1", stale.get(0).getString("assigneeId"));
        assertEquals("In Review", stale.get(1).getString("statusName"), "the tool's own status for the badge");

        JsonArray sorted = TeamViews.byIdle(stale);

        assertEquals(List.of("PLAT-3", "PLAT-1", "PLAT-2"), sorted.stream().map(i -> ((JsonObject) i).getString("key")).toList());
    }

    @Test
    void dayIssuesListEachIssueBehindADayLargestFirst()
    {
        Map<String, JsonObject> effort = new HashMap<>();

        effort.put("i1", new JsonObject().put("2026-12-01", 3.0).put("2026-12-02", 1.5));
        effort.put("i2", new JsonObject().put("2026-12-01", 2.0).put("2026-12-02", 0.0));

        Map<String, JsonObject> info = new HashMap<>();

        info.put("i1", new JsonObject().put("key", "PLAT-1").put("summary", "Login").put("status", "In Progress").put("issueType", "Task"));
        info.put("i2", new JsonObject().put("key", "PLAT-2").put("summary", "Fix").put("status", "In Review").put("issueType", "Sub-task"));

        JsonArray worklogs = new JsonArray().add(new JsonObject().put("day", "2026-12-01").put("issueId", "i3")
                .put("key", "PLAT-3").put("summary", "Docs").put("status", "Done").put("hours", 4.0));

        JsonObject byDay = TeamViews.dayIssues(effort, info, worklogs);

        JsonArray first = byDay.getJsonArray("2026-12-01");

        assertEquals(List.of("PLAT-3", "PLAT-1", "PLAT-2"), first.stream().map(i -> ((JsonObject) i).getString("key")).toList(),
                "largest hours first");
        assertEquals(TeamViews.SOURCE_WORKLOG, first.getJsonObject(0).getString("source"));
        assertEquals(TeamViews.SOURCE_IN_PROGRESS, first.getJsonObject(1).getString("source"));
        assertEquals(3.0, first.getJsonObject(1).getDouble("hoursCounted"));
        assertTrue(first.getJsonObject(2).getBoolean("subTask"), "a sub-task runs alongside its parent");
        assertEquals(1, byDay.getJsonArray("2026-12-02").size(), "a day with no hours on an issue leaves it out");
        assertEquals("i3", first.getJsonObject(0).getString("issueId"), "a worklog line names its issue");
        assertEquals("i1", first.getJsonObject(1).getString("issueId"), "an interval line names its issue");
    }

    @Test
    void aPushSummaryCountsThePushesNotIgnoredAndTheirMarks()
    {
        JsonArray rows = new JsonArray()
                .add(push("v1", "2026-11-20T10:00:00Z", false, true, null, "legit", 2))
                .add(push("v2", "2026-11-25T10:00:00Z", true, false, null, "open", 1))
                .add(push("v3", "2026-11-26T10:00:00Z", true, true, "typo", "open", 1));

        JsonObject summary = TeamViews.pushSummary(rows);

        assertEquals(2, summary.getInteger("pushCount"), "an ignored push (typo, bulk update) is left out");
        assertEquals("v2", summary.getString("violationId"), "the newest push not ignored");
        assertTrue(summary.getBoolean("late"));
        assertTrue(summary.getBoolean("silent"));
        assertEquals("open", summary.getString("state"), "open while one push is unreviewed");
        assertEquals(1, summary.getJsonObject("counts").getInteger("legit"));
        assertEquals(List.of("v2", "v1"), summary.getJsonArray("violations").stream().map(v -> ((JsonObject) v).getString("id")).toList());
        assertEquals(2, summary.getJsonArray("violations").getJsonObject(1).getInteger("version"));
    }

    @Test
    void aPushSummaryIsFlaggedOrLegitOnceEveryPushIsReviewed()
    {
        assertEquals("flagged", TeamViews.pushSummary(new JsonArray()
                .add(push("v1", "2026-11-20T10:00:00Z", false, false, null, "legit", 2))
                .add(push("v2", "2026-11-21T10:00:00Z", false, false, null, "flagged", 2))).getString("state"));
        assertEquals("legit", TeamViews.pushSummary(new JsonArray()
                .add(push("v1", "2026-11-20T10:00:00Z", false, false, null, "legit", 2))).getString("state"));
        assertNull(TeamViews.pushSummary(new JsonArray()
                .add(push("v1", "2026-11-20T10:00:00Z", true, true, "burst", "open", 1))), "only ignored pushes: none");
        assertNull(TeamViews.pushSummary(new JsonArray()));
    }

    @Test
    void markPushedTagsTheIssuesAndAddsTheirHoursWithoutSubTasks()
    {
        JsonArray issues = new JsonArray()
                .add(line("A-1", 4.0, TeamViews.SOURCE_IN_PROGRESS, false).put("issueId", "i1"))
                .add(line("A-1", 1.5, TeamViews.SOURCE_WORKLOG, false).put("issueId", "i1"))
                .add(line("A-2", 2.0, TeamViews.SOURCE_IN_PROGRESS, true).put("issueId", "i2"))
                .add(line("A-3", 3.0, TeamViews.SOURCE_IN_PROGRESS, false).put("issueId", "i3"))
                .add(line(null, 1.0, TeamViews.SOURCE_WORKLOG, false));

        JsonObject summary = new JsonObject().put("pushCount", 2);

        double pushed = TeamViews.markPushed(issues, Map.of("i1", summary, "i2", summary));

        assertEquals(5.5, pushed, "both sources of a pushed issue count; a sub-task does not, as on the day's load");
        assertEquals(summary, issues.getJsonObject(0).getJsonObject("push"));
        assertEquals(summary, issues.getJsonObject(2).getJsonObject("push"), "a sub-task still shows its pill");
        assertFalse(issues.getJsonObject(3).containsKey("push"));
        assertFalse(issues.getJsonObject(4).containsKey("push"), "hours on no issue have no push");
    }

    private static JsonObject push(String id, String at, boolean late, boolean silent, String ignored, String status, int version)
    {
        return new JsonObject().put("id", id).put("occurredAt", at)
                .put("detail", new JsonObject().put("late", late).put("silent", silent))
                .put("ignoredReason", ignored).put("reviewStatus", status).put("version", version);
    }

    @Test
    void aPastCellCarriesTheTwoPartsOfItsPercentAndItsIssues()
    {
        JsonArray days = new JsonArray()
                .add(new JsonObject().put("date", "2026-12-01").put("hours", 7.0).put("intervalHours", 4.0).put("intervalLoad", 4.0))
                .add(new JsonObject().put("date", "2026-12-02").put("hours", 20.0).put("intervalHours", 20.0).put("intervalLoad", 20.0));

        JsonArray cells = new JsonArray()
                .add(new JsonObject().put("date", "2026-12-01").put("kind", "logged").put("value", TeamViews.dayUtilization(days.getJsonObject(0), SPLIT_RULES)))
                .add(new JsonObject().put("date", "2026-12-02").put("kind", "logged").put("value", TeamViews.dayUtilization(days.getJsonObject(1), SPLIT_RULES)))
                .add(new JsonObject().put("date", "2026-12-03").put("kind", "leave").put("label", "Leave"))
                .add(new JsonObject().put("date", "2026-12-04").put("kind", "planned").put("value", 90));

        JsonObject issues = new JsonObject().put("2026-12-01", new JsonArray().add(new JsonObject().put("key", "PLAT-1")));

        JsonArray out = TeamViews.withDayBreakdown(cells, days, issues, SPLIT_RULES);

        JsonObject mixed = out.getJsonObject(0).getJsonObject("breakdown");

        assertEquals(4.0, mixed.getDouble("inProgressHours"));
        assertEquals(3.0, mixed.getDouble("worklogHours"));
        assertEquals(8.0, mixed.getDouble("dayHours"));
        assertEquals(6.0, mixed.getDouble("focus"));
        assertEquals(out.getJsonObject(0).getInteger("value"),
                (int) Math.round((mixed.getDouble("worklogHours") / mixed.getDouble("focus") + mixed.getDouble("inProgressHours") / mixed.getDouble("dayHours")) * 100),
                "the breakdown adds up to the cell");
        assertFalse(mixed.getBoolean("capped"));
        assertEquals("PLAT-1", mixed.getJsonArray("issues").getJsonObject(0).getString("key"));

        JsonObject capped = out.getJsonObject(1).getJsonObject("breakdown");

        assertTrue(capped.getBoolean("capped"), "20 h in progress reads 250%, shown as 200%");
        assertEquals(250, capped.getInteger("uncappedPct"));
        assertEquals(0, capped.getJsonArray("issues").size());

        assertNull(out.getJsonObject(2).getValue("breakdown"), "a leave cell has nothing to explain");
        assertNull(out.getJsonObject(3).getValue("breakdown"), "a forecast cell reads the row's forecast");
    }

    @Test
    void aCappedDayShowsTheHoursItsIssuesAddUpTo()
    {
        // the load was capped at 16 h (200%); the issues behind it add up to 44.5 h, a sub-task's hours not added
        JsonObject day = new JsonObject().put("date", "2026-12-02").put("hours", 16.0).put("intervalHours", 16.0).put("intervalLoad", 16.0);

        JsonArray lines = new JsonArray();

        for (int i = 0; i < 14; i++)
        {
            lines.add(new JsonObject().put("key", "A-" + i).put("hoursCounted", 3.0).put("source", TeamViews.SOURCE_IN_PROGRESS).put("subTask", false));
        }

        lines.add(new JsonObject().put("key", "A-14").put("hoursCounted", 2.5).put("source", TeamViews.SOURCE_IN_PROGRESS).put("subTask", false));
        lines.add(new JsonObject().put("key", "A-15").put("hoursCounted", 2.0).put("source", TeamViews.SOURCE_IN_PROGRESS).put("subTask", true));

        JsonArray cells = new JsonArray().add(new JsonObject().put("date", "2026-12-02").put("kind", "logged")
                .put("value", TeamViews.dayUtilization(day, SPLIT_RULES)));

        JsonObject b = TeamViews.withDayBreakdown(cells, new JsonArray().add(day),
                new JsonObject().put("2026-12-02", lines), SPLIT_RULES).getJsonObject(0).getJsonObject("breakdown");

        assertEquals(200, cells.getJsonObject(0).getInteger("value"), "the cell stays capped");
        assertEquals(44.5, b.getDouble("inProgressHours"), 1e-9, "14 x 3 h + 2.5 h, the sub-task left out");
        assertEquals(556, b.getInteger("uncappedPct"), "44.5 h / 8 h");
        assertTrue(b.getBoolean("capped"));
    }

    // ------------------------------------------------------------------ period Avg and Utilization breakdown

    @Test
    void theHeatmapAvgIsTheMeanOfTheWorkingDayCellsShown()
    {
        JsonArray cells = new JsonArray()
                .add(new JsonObject().put("kind", "logged").put("value", 38))
                .add(new JsonObject().put("kind", "logged").put("value", 38))
                .add(new JsonObject().put("kind", "logged").put("value", 113))
                .add(new JsonObject().put("kind", "leave").put("label", "Leave"))
                .add(new JsonObject().put("kind", "visit").put("label", "Visit"))
                .add(new JsonObject().put("kind", "prejoin").put("label", "—"))
                .add(new JsonObject().put("kind", "logged").put("value", 0));

        // (38 + 38 + 113 + 0) / 4 = 47.25: the labelled days are left out, a working day with nothing counts as 0
        assertEquals(47, TeamViews.heatmapAverage(cells));
        assertNull(TeamViews.heatmapAverage(new JsonArray().add(new JsonObject().put("kind", "leave").put("label", "Leave"))),
                "no working day shown, no average");
    }

    /** A day fact of a closed period, as dayFacts writes it. */
    private static JsonObject fact(String date, boolean weekday, double hours)
    {
        return new JsonObject().put("date", date).put("weekday", weekday).put("holiday", false).put("leave", false)
                .put("visit", false).put("beforeJoining", false).put("hours", hours).put("commits", false);
    }

    private static JsonObject line(String key, double hours, String source, boolean subTask)
    {
        return new JsonObject().put("key", key).put("summary", key + " summary").put("status", "Done").put("statusName", "Done")
                .put("hoursCounted", hours).put("source", source).put("subTask", subTask);
    }

    @Test
    void thePeriodBreakdownIsHoursLoggedOverWorkingDaysWithTheIssuesBehindThem()
    {
        java.time.LocalDate today = java.time.LocalDate.parse("2026-12-03");

        // Mon-Wed worked, Thu on leave (its hours never count), Fri nothing; a Saturday worklog still counts
        JsonArray facts = new JsonArray()
                .add(fact("2026-09-07", true, 3.0))
                .add(fact("2026-09-08", true, 6.0))
                .add(fact("2026-09-09", true, 16.0))
                .add(fact("2026-09-10", true, 4.0).put("leave", true))
                .add(fact("2026-09-11", true, 0.0))
                .add(fact("2026-09-12", false, 2.0));

        JsonObject issues = new JsonObject()
                .put("2026-09-07", new JsonArray().add(line("A-1", 3.0, TeamViews.SOURCE_IN_PROGRESS, false))
                        .add(line("A-9", 2.0, TeamViews.SOURCE_IN_PROGRESS, true)))
                .put("2026-09-08", new JsonArray().add(line("A-1", 3.0, TeamViews.SOURCE_IN_PROGRESS, false))
                        .add(line("A-2", 3.0, TeamViews.SOURCE_WORKLOG, false)))
                // listed 18 h, the day counts 16 h (the 200% cap): 2 h capped
                .put("2026-09-09", new JsonArray().add(line("A-1", 3.0, TeamViews.SOURCE_IN_PROGRESS, false))
                        .add(line("A-3", 15.0, TeamViews.SOURCE_WORKLOG, false)))
                .put("2026-09-10", new JsonArray().add(line("A-1", 4.0, TeamViews.SOURCE_WORKLOG, false)))
                .put("2026-09-12", new JsonArray().add(line("A-2", 2.0, TeamViews.SOURCE_WORKLOG, false)));

        // the figures shown: a snapshot frozen with other hours (40 h over 5 days = 100%)
        JsonObject frozen = new JsonObject().put("logged", 40.0).put("work", 5).put("cover", 100);

        JsonObject b = TeamViews.periodBreakdown(frozen, facts, issues, today, SPLIT_RULES);

        assertEquals(40.0, b.getDouble("loggedHours"));
        assertEquals(5, b.getInteger("workDays"), "5 working days shown, as frozen");
        assertEquals(40.0, b.getDouble("capacityHours"), 1e-9, "5 x 8 h");
        assertEquals(100, b.getInteger("utilization"));

        // today: 3 + 6 + 16 + 0 + 2 = 27 h (the leave day's 4 h left out) over 4 working days (leave left out) x 8 h = 84%
        JsonObject current = b.getJsonObject("current");

        assertEquals(27.0, current.getDouble("loggedHours"), 1e-9);
        assertEquals(4, current.getInteger("workDays"));
        assertEquals(32.0, current.getDouble("capacityHours"), 1e-9);
        assertEquals(84, current.getInteger("utilization"));
        assertTrue(b.getBoolean("changed"), "the frozen figures differ from today's");

        JsonArray list = b.getJsonArray("issues");

        assertEquals(List.of("A-3", "A-1", "A-2"), list.stream().map(i -> ((JsonObject) i).getString("key")).toList(),
                "most hours first; the sub-task A-9 is not added; the leave day adds nothing");

        JsonObject a1 = list.getJsonObject(1);

        assertEquals(9.0, a1.getDouble("hours"), 1e-9, "3 days x 3 h, not the leave day's worklog");
        assertEquals(9.0, a1.getDouble("inProgressHours"), 1e-9);
        assertEquals(new JsonArray().add("2026-09-07").add("2026-09-08").add("2026-09-09"), a1.getJsonArray("days"));
        assertEquals(5.0, list.getJsonObject(2).getDouble("worklogHours"), 1e-9, "the weekend worklog counts");

        double sum = list.stream().mapToDouble(i -> ((JsonObject) i).getDouble("hours")).sum();

        assertEquals(2.0, b.getDouble("cappedHours"), 1e-9);
        assertEquals(0.0, b.getDouble("otherHours"), 1e-9);
        assertEquals(current.getDouble("loggedHours"), sum - b.getDouble("cappedHours") + b.getDouble("otherHours"), 1e-9,
                "the issues, less the capped hours, are today's hours logged");
    }

    @Test
    void thePeriodBreakdownMatchesWhenNothingChangedAndHasNoIssuesWithoutFacts()
    {
        java.time.LocalDate today = java.time.LocalDate.parse("2026-12-03");

        JsonArray facts = new JsonArray().add(fact("2026-09-07", true, 6.0)).add(fact("2026-09-08", true, 2.0))
                // a visit's on-site hours replace its issues: hours the day counts beyond its issues
                .add(fact("2026-09-09", true, 8.0).put("visit", true));

        JsonObject issues = new JsonObject()
                .put("2026-09-07", new JsonArray().add(line("A-1", 6.0, TeamViews.SOURCE_WORKLOG, false)))
                .put("2026-09-08", new JsonArray().add(line("A-1", 2.0, TeamViews.SOURCE_IN_PROGRESS, false))
                        .add(line("A-0", 0.001, TeamViews.SOURCE_IN_PROGRESS, false)));

        JsonObject b = TeamViews.periodBreakdown(new JsonObject().put("logged", 16.0).put("work", 3).put("cover", 67),
                facts, issues, today, SPLIT_RULES);

        assertFalse(b.getBoolean("changed"));
        assertEquals(67, b.getJsonObject("current").getInteger("utilization"), "16 h / (3 x 8 h)");
        assertEquals(8.0, b.getDouble("otherHours"), 1e-9, "the visit's on-site hours");
        assertEquals(1, b.getJsonArray("issues").size(), "an issue that added nothing is not listed");

        JsonObject release = TeamViews.periodBreakdown(new JsonObject().put("logged", 16.0).put("work", 3).put("cover", 67),
                new JsonArray(), new JsonObject(), today, SPLIT_RULES);

        assertNull(release.getValue("current"), "a release reads no day facts");
        assertFalse(release.getBoolean("changed"));
        assertEquals(0, release.getJsonArray("issues").size());
        assertEquals(24.0, release.getDouble("capacityHours"), 1e-9);
    }

    @Test
    void theForecastIsRemainingOverCapacityLeftWithTheOpenIssues()
    {
        JsonObject metrics = new JsonObject().put("rem", 27.0).put("cap", 3).put("util", 150);

        JsonArray items = new JsonArray()
                .add(new JsonObject().put("key", "PLAT-1").put("status", "In Progress").put("remainingHours", 6.0).put("dueOn", "2026-12-05"))
                .add(new JsonObject().put("key", "PLAT-2").put("status", "Done").put("remainingHours", 0.0))
                .add(new JsonObject().put("key", "PLAT-3").put("status", "To Do").put("remainingHours", 21.0));

        JsonArray excluded = new JsonArray().add(new JsonObject().put("date", "2026-12-04").put("reason", "leave"));

        JsonObject forecast = TeamViews.forecast(metrics, items, excluded, SPLIT_RULES);

        assertEquals(27.0, forecast.getDouble("remainingHours"));
        assertEquals(3, forecast.getInteger("capacityDays"));
        assertEquals(18.0, forecast.getDouble("capacityHoursLeft"), "3 working days at 6 focus hours");
        assertEquals(150, forecast.getInteger("util"));
        assertEquals((int) Math.round(forecast.getDouble("remainingHours") / forecast.getDouble("capacityHoursLeft") * 100),
                forecast.getInteger("util"), "the same % as Workload.live");
        assertEquals(List.of("PLAT-3", "PLAT-1"), forecast.getJsonArray("issues").stream().map(i -> ((JsonObject) i).getString("key")).toList(),
                "open issues only, most remaining first");
        assertEquals("2026-12-05", forecast.getJsonArray("issues").getJsonObject(1).getString("dueDate"));
        assertEquals(excluded, forecast.getJsonArray("excluded"));
    }

    private static JsonObject issue(String key, int idle, JsonArray flags)
    {
        return new JsonObject().put("key", key).put("summary", key + " summary").put("status", "In Progress")
                .put("idleDays", idle).put("flags", flags).put("htmlUrl", "https://jira.example/browse/" + key);
    }

    private static JsonArray flag(String tone, String label)
    {
        return new JsonArray().add(tone).add(label);
    }

    private static JsonObject day(String date, String kind, Double hours, String note)
    {
        return new JsonObject().put("date", date).put("kind", kind).put("hours", hours).put("note", note).put("today", false);
    }
}
