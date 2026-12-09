package com.pulse.calc.work;

import com.pulse.testsupport.Oracle;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Task 11.1: {@link Effort} against spec work/effort-extra-mile and against the prototype oracle: each
 * seeded item's points ({@code itemPts}), the effort totals of {@code monthStats} for every person and
 * every sprint and month, the requester ranking of {@code pEffortTeam}, all under the default and an
 * altered rule set; and the detection evidence text, which must read like the seeded items'.
 */
class EffortTest
{

    private static Oracle oracle;

    @BeforeAll
    static void start() throws Exception
    {
        oracle = Oracle.start();
    }

    @AfterAll
    static void stop()
    {
        oracle.close();
    }

    @AfterEach
    void reset()
    {
        oracle.reset();
    }

    // ------------------------------------------------------------------ oracle

    @Test
    void everyItemsPointsMatchItemPts()
    {
        JsonObject rules = rules();

        JsonArray extra = (JsonArray) oracle.eval("EXTRA");

        JsonObject visits = visitPoints();

        for (int i = 0; i < extra.size(); i++)
        {
            JsonObject item = item(extra.getJsonObject(i));

            oracle.compare("itemPts", Oracle.args(Oracle.js("EXTRA[" + i + "]")), 2, in -> Effort.points(item, rules, visits));
        }

        assertTrue(extra.size() > 30, "every seeded item: " + extra.size());
    }

    @Test
    void totalsMatchMonthStatsForEveryPersonAndPeriod()
    {
        compareTotals(rules());
    }

    /**
     * Effort data quality: "Who gives unplanned work" counts only work another person gave (Self-added is left out),
     * and one person is one row: names match ignoring case, and a first name alone joins its single full name.
     */
    @Test
    void requestersLeaveOutSelfAddedAndMergeOnePersonsNames()
    {
        List<JsonObject> items = List.of(
                given("midsprint", "Self-added", 5),
                given("takeover", "Self-picked", 6),
                given("support", "Self-picked from support queue", 2),
                given("midsprint", "Asha Verma · teammate", 4),
                given("help", "Asha · teammate", 1),
                given("takeover", "ravi joshi · teammate", 2),
                given("midsprint", "Ravi Joshi · teammate", 3),
                given("help", "Nitin · teammate", 1),
                given("midsprint", "Nitin Shah · teammate", 1),
                given("midsprint", "Nitin Desai · teammate", 1));

        JsonArray rows = Effort.requesters(items);

        Map<String, String> byName = new java.util.LinkedHashMap<>();

        rows.forEach(r -> byName.put(((JsonObject) r).getString("by"),
                ((JsonObject) r).getInteger("items") + " / " + ((JsonObject) r).getDouble("hours")));

        assertEquals(Map.of(
                "Self-picked from support queue", "1 / 2.0",
                "Asha Verma · teammate", "2 / 5.0",
                "Ravi Joshi · teammate", "2 / 5.0",
                "Nitin · teammate", "1 / 1.0",
                "Nitin Shah · teammate", "1 / 1.0",
                "Nitin Desai · teammate", "1 / 1.0"), byName,
                "Self-added and Self-picked left out (a support ticket keeps its own giver); a first name that fits two people stays apart");
    }

    @Test
    void anUnlinkedLowercaseJiraNameGetsCapitals()
    {
        assertEquals("Ravi Joshi", Effort.displayName("ravi joshi"));
        assertEquals("Asha Verma", Effort.displayName("Asha Verma"));
        assertEquals("deSouza Ray", Effort.displayName("deSouza Ray"), "a mixed-case name is kept as written");
    }

    @Test
    void aHelpItemNamesTheAssigneeInFull()
    {
        JsonObject help = Effort.help(new JsonObject().put("key", "PLAT-1").put("summary", "x"), "Priya", "Neha Joshi", 1,
                LocalDate.parse("2026-11-02"), 1);

        assertEquals("Neha Joshi · teammate", help.getString("requestedBy"));
        assertEquals("GitHub: 1 commit by Priya on branch PLAT-1 (assignee Neha)", help.getString("detectionNote"));
    }

    private static JsonObject given(String kind, String by, double hours)
    {
        return new JsonObject().put("kind", kind).put("requestedBy", by).put("hours", hours);
    }

    @Test
    void requestersMatchTheTeamViewForEveryPeriod()
    {
        String ids = ((JsonArray) oracle.eval("PEOPLE.map(function(p){return p.id})")).encode();

        for (String period : periods())
        {
            // The ranking of pEffortTeam() (app.js ~501-503) over everyone.
            JsonArray prototype = (JsonArray) oracle.eval("(function(ids,per){var all=[];ids.forEach(function(id){"
                    + "all=all.concat(monthStats(person(id),per).items)});var src={};all.forEach(function(it){"
                    + "if(it.kind==='untracked'||it.kind==='reviews')return;var k=it.by;src[k]=src[k]||{n:0,h:0};src[k].n++;"
                    + "src[k].h+=it.hours});return Object.keys(src).sort(function(a,b){return src[b].h-src[a].h})"
                    + ".map(function(k){return {by:k,items:src[k].n,hours:src[k].h}})})(" + ids + ",perOf('" + period + "'))");

            List<JsonObject> all = new ArrayList<>();

            for (Object id : (JsonArray) oracle.eval("PEOPLE.map(function(p){return p.id})"))
            {
                all.addAll(items("monthStats(person('" + id + "'),perOf('" + period + "')).items"));
            }

            assertSame("requesters " + period, prototype, Effort.requesters(all));
        }
    }

    @Test
    void totalsStillMatchUnderAlteredRules()
    {
        oracle.eval("S.rules.monthCap = 3; S.rules.pts.midsprint = 2; S.rules.pts.reviews = 1; S.rules.visitCap = 2");

        JsonObject rules = rules();

        assertEquals(3, rules.getInteger("monthCap"));

        compareTotals(rules);
    }

    // ------------------------------------------------------------------ spec scenarios

    @Test
    void theCulturePortScoresConfirmedPointsUpToEachMonthsCapInConfirmationOrder()
    {
        JsonObject rules = new JsonObject().put("monthCap", 6).put("visitCap", 8)
                .put("pts", new JsonObject().put("incident", 2).put("help", 1));

        List<JsonObject> items = List.of(
                scoredItem("a", "incident", "2026-09-03", "2026-09-04T10:00:00Z", "confirmed"),
                scoredItem("b", "incident", "2026-09-20", "2026-09-21T10:00:00Z", "confirmed"),
                scoredItem("c", "help", "2026-09-25", "2026-09-26T10:00:00Z", "confirmed"),
                scoredItem("d", "incident", "2026-09-01", "2026-09-28T10:00:00Z", "confirmed"),   // older work, confirmed last
                scoredItem("e", "incident", "2026-09-05", null, "pending"),
                scoredItem("f", "incident", "2026-08-30", "2026-09-28T11:00:00Z", "confirmed"));  // August: its own cap

        JsonArray scored = Effort.scored(items, rules, null);

        assertEquals(2.0, scored.getJsonObject(0).getDouble("points"), 1e-9);
        assertEquals(2.0, scored.getJsonObject(1).getDouble("points"), 1e-9);
        assertEquals(1.0, scored.getJsonObject(2).getDouble("points"), 1e-9);
        assertEquals(1.0, scored.getJsonObject(3).getDouble("points"), 1e-9, "only 1 of its 2 points fits under 6");
        assertEquals(1.0, scored.getJsonObject(3).getDouble("capped"), 1e-9);
        assertEquals(2.0, scored.getJsonObject(4).getDouble("points"), 1e-9, "pending keeps its points; the bonus skips it");
        assertEquals(2.0, scored.getJsonObject(5).getDouble("points"), 1e-9);
        assertEquals("confirmed", scored.getJsonObject(3).getString("state"));
    }

    @Test
    void visitPointsHaveTheirOwnMonthlyCap()
    {
        JsonObject rules = new JsonObject().put("monthCap", 6).put("visitCap", 8).put("pts", new JsonObject().put("incident", 2));

        JsonObject visits = new JsonObject().put("VIS-1", 5.0).put("VIS-2", 5.0);

        List<JsonObject> items = List.of(
                scoredItem("a", "incident", "2026-09-03", "2026-09-04T10:00:00Z", "confirmed").put("ref", "INC-1"),
                scoredItem("b", "visit", "2026-09-04", "2026-09-05T10:00:00Z", "confirmed").put("ref", "VIS-1"),
                scoredItem("c", "visit", "2026-09-10", "2026-09-11T10:00:00Z", "confirmed").put("ref", "VIS-2"));

        JsonArray scored = Effort.scored(items, rules, visits);

        assertEquals(2.0, scored.getJsonObject(0).getDouble("points"), 1e-9);
        assertEquals(5.0, scored.getJsonObject(1).getDouble("points"), 1e-9);
        assertEquals(3.0, scored.getJsonObject(2).getDouble("points"), 1e-9, "visits stop at 8, apart from work points");
    }

    @Test
    void theDailyLogMarksEachKindOfDay()
    {
        JsonObject rules = new JsonObject().put("dayHours", 8).put("over", 120);

        JsonArray facts = new JsonArray()
                .add(fact("2026-09-01", true, 0, false).put("beforeJoining", true))
                .add(fact("2026-09-02", true, 0, false).put("holiday", true))
                .add(fact("2026-09-03", true, 0, false).put("leave", true))
                .add(fact("2026-09-04", true, 6, false).put("visit", true))
                .add(fact("2026-09-05", false, 3, false))
                .add(fact("2026-09-06", false, 0, false))
                .add(fact("2026-09-07", true, 0, true))
                .add(fact("2026-09-08", true, 3, false))
                .add(fact("2026-09-09", true, 7.5, false))
                .add(fact("2026-09-10", true, 9, false))
                .add(fact("2026-09-11", true, 10, false))
                .add(fact("2026-09-30", true, 0, false));

        JsonArray log = Effort.dailyLog(facts, LocalDate.parse("2026-09-28"), rules);

        List<String> kinds = log.stream().map(d -> ((JsonObject) d).getString("kind")).toList();

        assertEquals(List.of("prejoin", "holiday", "leave", "visit", "weekend", "off", "codeOnly", "work", "work", "long", "long", "future"), kinds);
        assertEquals(List.of("", "", "", "", "accent", "", "info", "info", "ok", "warn", "danger", ""),
                log.stream().map(d -> ((JsonObject) d).getString("tone")).toList());
        assertEquals("7.5h", log.getJsonObject(8).getString("label"));
        assertEquals("Code", log.getJsonObject(6).getString("label"));
    }

    @Test
    void dailyLogLabelShowsAtMostOneDecimal()
    {
        JsonObject rules = new JsonObject().put("dayHours", 8).put("over", 120);

        JsonArray facts = new JsonArray()
                .add(fact("2026-09-08", true, 22.0 / 3, false))
                .add(fact("2026-09-09", true, 7.96, false))
                .add(fact("2026-09-10", true, 0.05, false));

        JsonArray log = Effort.dailyLog(facts, LocalDate.parse("2026-09-28"), rules);

        assertEquals(List.of("7.3h", "8h", "0.1h"), log.stream().map(d -> ((JsonObject) d).getString("label")).toList());
    }

    @Test
    void confirmedPointsAboveTheMonthlyCapDoNotScore()
    {
        JsonObject rules = new JsonObject().put("monthCap", 6).put("visitCap", 8).put("pts", new JsonObject().put("incident", 2));

        List<JsonObject> items = new ArrayList<>();

        for (int i = 0; i < 4; i++)
        {
            items.add(new JsonObject().put("kind", "incident").put("ref", "INC-" + i).put("isDone", true).put("state", "confirmed")
                    .put("hours", 2));
        }

        JsonObject totals = Effort.totals(items, 40, rules, null);

        assertEquals(6.0, totals.getDouble("ptsConf"), 1e-9, "8 confirmed points, capped at 6");
        assertTrue(totals.getBoolean("capped"));
    }

    @Test
    void aHighUnplannedShareIsAPlanningSignal()
    {
        JsonObject rules = new JsonObject().put("unplannedAlert", 30);

        List<JsonObject> items = List.of(new JsonObject().put("kind", "midsprint").put("hours", 14).put("state", "pending"));

        JsonObject totals = Effort.totals(items, 40, rules, null);

        assertEquals(35, totals.getInteger("share"));
        assertTrue(Effort.planningSignal(totals.getInteger("share"), rules));
        assertFalse(Effort.planningSignal(29, rules));
        assertEquals("This is a planning signal for the manager, not a performance problem", Effort.PLANNING_MESSAGE);
    }

    @Test
    void aMidSprintAdditionEarnsOnePointWithItsChangelogEvidence()
    {
        JsonObject issue = new JsonObject().put("key", "PLAT-2271").put("summary", "Investigate tenant 42 dropped traps")
                .put("status", "Done");

        JsonObject item = Effort.midSprint(issue, "Sprint 43", LocalDate.parse("2026-09-21"),
                Instant.parse("2026-09-22T05:34:00Z"), "Rahul Nair · manager", 8);

        assertEquals(seededNote("x1"), item.getString("detectionNote"));
        assertEquals(List.of("Adaptability", "Agility in Execution"), item.getJsonArray("valuesCredited").getList());
        assertEquals(1.0, Effort.points(item, rules(), null), 1e-9);
    }

    /** Change risk-appetite-rm-confirmation, task 1.2: a done Risk Appetite item earns pts.risk and credits Risk Appetite. */
    @Test
    void aDoneRiskItemEarnsItsRulePointsAndCreditsRiskAppetite()
    {
        JsonObject item = new JsonObject().put("kind", Effort.RISK).put("ref", "PLAT-1").put("isDone", true);

        assertEquals(1.0, Effort.points(item, com.pulse.calc.core.RuleCatalogue.withDefaults(rules()), null), 1e-9);
        assertEquals(List.of("Risk Appetite"), Effort.CREDITS.get(Effort.RISK));
    }

    @Test
    void detectionEvidenceReadsLikeTheSeededItems()
    {
        JsonObject takeover = Effort.takeover(new JsonObject().put("key", "PLAT-2190").put("summary", "Collector config reload")
                .put("status", "Done"), "Kiran Rao", "Priya Shah", Instant.parse("2026-09-10T06:00:00Z"), "Rahul Nair · manager", 7);

        assertEquals(seededNote("x4"), takeover.getString("detectionNote"));
        assertEquals("Collector config reload (from Kiran Rao)", takeover.getString("title"));

        JsonObject untracked = Effort.untracked(new JsonObject().put("number", "#805").put("title", "CI cache script").put("tool", "GitHub"),
                LocalDate.parse("2026-09-17"), 4);

        assertEquals(seededNote("x5"), untracked.getString("detectionNote"));
        assertEquals("PR #805", untracked.getString("ref"));

        JsonObject tfs = Effort.untracked(new JsonObject().put("number", "!805").put("title", "Tenant CRUD").put("tool", "TFS"),
                LocalDate.parse("2026-10-16"), 0);

        assertEquals("TFS PR merged 16 Oct with no Jira key in branch, title or commits", tfs.getString("detectionNote"),
                "the note names the PR's own tool");
        assertEquals("TFS", tfs.getString("evidenceSource"));

        assertEquals(seededNote("x6"), Effort.reviews(14, 3, LocalDate.parse("2026-09-30"), 5).getString("detectionNote"));

        assertEquals(seededNote("x8"), Effort.help(new JsonObject().put("key", "PLAT-2141").put("summary", "Trap filter bug"),
                "Priya", "Neha", 3, LocalDate.parse("2026-08-19"), 3).getString("detectionNote"));

        JsonObject reviews = Effort.reviews(14, 3, LocalDate.parse("2026-09-30"), 5);

        assertEquals(1.0, Effort.points(reviews, new JsonObject().put("pts", new JsonObject().put("reviews", 0.5)), null), 1e-9,
                "0.5 per 5 reviews: 14 reviews earn 1 point");
    }

    // ------------------------------------------------------------------ fixtures

    private static void compareTotals(JsonObject rules)
    {
        JsonObject visits = visitPoints();

        int compared = 0;

        for (Object id : (JsonArray) oracle.eval("PEOPLE.map(function(p){return p.id})"))
        {
            for (String period : periods())
            {
                String stats = "monthStats(person('" + id + "'),perOf('" + period + "'))";

                Object prototype = oracle.eval("(function(r){return {unplanned:r.unplanned,untracked:r.untracked,reviews:r.reviews,"
                        + "visitH:r.visitH,planned:r.planned,ptsConf:r.ptsConf,ptsPend:r.ptsPend,capped:r.capped,"
                        + "visitPts:r.visitPts,share:r.share}})(" + stats + ")");

                double logged = ((Number) oracle.eval(stats + ".logged")).doubleValue();

                assertSame(id + " " + period, prototype, Effort.totals(items(stats + ".items"), logged, rules, visits));

                compared++;
            }
        }

        assertTrue(compared > 100, "every person and period: " + compared);
    }

    private static List<JsonObject> items(String expression)
    {
        List<JsonObject> out = new ArrayList<>();

        for (Object x : (JsonArray) oracle.eval(expression))
        {
            out.add(item((JsonObject) x));
        }

        return out;
    }

    /**
     * A prototype EXTRA item in the shape of the extra_items rows.
     */
    // ------------------------------------------------------------------ unplanned without a started sprint

    private static final LocalDate NOV_FROM = LocalDate.parse("2026-11-01");

    private static final LocalDate NOV_TO = LocalDate.parse("2026-11-30");

    @Test
    void fallbackCountsReactiveAndTakeoverHoursEachIssueOnce()
    {
        List<JsonObject> issues = List.of(
                issue("BUG-1", "Bug", "2026-11-10", null),
                issue("DEF-2", "Defect", "2026-11-12", null),
                issue("SUP-3", "Support", "2026-10-28", null),
                issue("TASK-4", "Task", "2026-10-01", "2026-11-12"),
                issue("INC-5", "Incident", "2026-11-16", "2026-11-17"),
                issue("TASK-6", "Task", "2026-10-01", "2026-10-30"));

        java.util.Map<String, JsonObject> hours = java.util.Map.of(
                "BUG-1", days("2026-11-10", 2, "2026-11-11", 3),
                "DEF-2", days("2026-11-12", 1),
                "SUP-3", days("2026-11-02", 5),
                "TASK-4", days("2026-11-11", 6, "2026-11-12", 2, "2026-11-13", 1),
                "INC-5", days("2026-11-16", 1.5, "2026-11-17", 1),
                "TASK-6", days("2026-11-03", 7));

        JsonObject out = Effort.fallbackUnplanned(issues, hours, NOV_FROM, NOV_TO);

        // BUG-1 5 h, DEF-2 1 h and INC-5 2.5 h (all of it, though also taken over); SUP-3 was created before the month
        assertEquals(8.5, out.getDouble(Effort.FALLBACK_REACTIVE), 1e-9);
        // TASK-4 counts from the takeover on the 12th, not the 6 h before; TASK-6 was taken over before the month
        assertEquals(3.0, out.getDouble(Effort.FALLBACK_TAKEOVER), 1e-9);
        assertEquals(11.5, out.getDouble("hours"), 1e-9);
        assertEquals(List.of("BUG-1", "DEF-2", "TASK-4", "INC-5"),
                out.getJsonArray("issues").stream().map(i -> ((JsonObject) i).getString("key")).toList());
        assertFalse(out.containsKey("midMonth"), "no creation-date rule");
    }

    @Test
    void normalWorkCreatedDuringTheMonthStaysPlanned()
    {
        // stories, tasks, improvements and epics created and started mid-month are planned work
        List<JsonObject> issues = List.of(issue("STORY-1", "Story", "2026-11-18", null), issue("TASK-2", "Task", "2026-11-25", null),
                issue("IMP-3", "Improvement", "2026-11-09", null), issue("EPIC-4", "Epic", "2026-11-20", null));

        java.util.Map<String, JsonObject> hours = java.util.Map.of("STORY-1", days("2026-11-18", 4), "TASK-2", days("2026-11-25", 3),
                "IMP-3", days("2026-11-10", 2), "EPIC-4", days("2026-11-20", 1));

        JsonObject out = Effort.fallbackUnplanned(issues, hours, NOV_FROM, NOV_TO);

        assertEquals(0.0, out.getDouble("hours"), 1e-9);
        assertTrue(out.getJsonArray("issues").isEmpty());
    }

    @Test
    void fallbackIssueTypesAndDatesAreReadLeniently()
    {
        // type case and surrounding spaces do not matter; a timestamp reads as its day; no created day, no reason
        List<JsonObject> issues = List.of(issue("BUG-1", " bug ", "2026-11-10T09:00:00", null), issue("BUG-2", "Bug", null, null));

        JsonObject out = Effort.fallbackUnplanned(issues, java.util.Map.of("BUG-1", days("2026-11-10", 1), "BUG-2", days("2026-11-10", 1)),
                NOV_FROM, NOV_TO);

        assertEquals(1.0, out.getDouble("hours"), 1e-9);
    }

    @Test
    void withUnplannedWorksOutPlannedAndShareAgain()
    {
        JsonObject totals = new JsonObject().put("unplanned", 0.0).put("untracked", 2.0).put("reviews", 1.0).put("visitH", 3.0)
                .put("planned", 34.0).put("share", 5);

        JsonObject out = Effort.withUnplanned(totals, 10, 40);

        assertEquals(10.0, out.getDouble("unplanned"));
        assertEquals(24.0, out.getDouble("planned"));
        assertEquals(30, out.getInteger("share"));
        assertEquals(0.0, totals.getDouble("unplanned"), "the totals given are left as they are");
        assertEquals(0.0, Effort.withUnplanned(totals, 50, 40).getDouble("planned"), "planned never goes below 0");
        assertEquals(40.0, Effort.withUnplanned(totals, 50, 40).getDouble("unplanned"), "never more unplanned than logged");
        assertEquals(100, Effort.withUnplanned(totals, 50, 40).getInteger("share"), "the share never passes 100%");
    }

    @Test
    void unplannedNeverPassesTheHoursLogged()
    {
        // items worth more than the period's whole log (60 h of 30 h): the share read 200% before the cap
        List<JsonObject> items = List.of(
                new JsonObject().put("kind", "midsprint").put("ref", "PLAT-1").put("hours", 40.0).put("state", "pending"),
                new JsonObject().put("kind", "takeover").put("ref", "PLAT-2").put("hours", 20.0).put("state", "pending"));

        JsonObject totals = Effort.totals(items, 30, new JsonObject(), null);

        assertEquals(30.0, totals.getDouble("unplanned"), 1e-9);
        assertEquals(0.0, totals.getDouble("planned"), 1e-9);
        assertEquals(100, totals.getInteger("share"));
        assertEquals(100, Effort.share(80, 30), "unplanned and untracked together still read at most 100%");
        assertEquals(0, Effort.share(5, 0));
    }

    @Test
    void inPeriodCountsOnlyTheHoursWorkedInsideThePeriod()
    {
        List<JsonObject> items = List.of(
                // carried in: 50 h over its life, 6 h of it inside the sprint
                new JsonObject().put("kind", "midsprint").put("ref", "PLAT-1").put("hours", 50.0),
                // tracked issue, none of its time in the sprint
                new JsonObject().put("kind", "takeover").put("ref", "PLAT-2").put("hours", 12.0),
                // all of its time in the sprint: unchanged, no hoursAll
                new JsonObject().put("kind", "help").put("ref", "PLAT-3").put("hours", 4.0),
                // no tracked issue behind it: keeps its stored hours
                new JsonObject().put("kind", "support").put("ref", "SUP-9").put("hours", 3.0),
                // hours of its own, never an issue's
                new JsonObject().put("kind", "visit").put("ref", "PLAT-1").put("hours", 8.0),
                new JsonObject().put("kind", "untracked").put("ref", "PR-7").put("hours", 1.0));

        List<JsonObject> out = Effort.inPeriod(items, Map.of("PLAT-1", 6.0, "PLAT-2", 0.0, "PLAT-3", 4.0));

        assertEquals(6.0, out.get(0).getDouble("hours"));
        assertEquals(50.0, out.get(0).getDouble("hoursAll"));
        assertEquals(0.0, out.get(1).getDouble("hours"));
        assertEquals(4.0, out.get(2).getDouble("hours"));
        assertFalse(out.get(2).containsKey("hoursAll"));
        assertEquals(3.0, out.get(3).getDouble("hours"));
        assertEquals(8.0, out.get(4).getDouble("hours"));
        assertEquals(1.0, out.get(5).getDouble("hours"));
        assertEquals(50.0, items.get(0).getDouble("hours"), "the items given are left as they are");

        JsonObject totals = Effort.totals(out, 40, new JsonObject(), null);

        assertEquals(13.0, totals.getDouble("unplanned"), 1e-9, "6 + 0 + 4 + 3");
        assertEquals(18.0, totals.getDouble("planned"), 1e-9, "40 - 13 unplanned - 1 untracked - 8 visit");
    }

    private static JsonObject issue(String key, String type, String created, String takenOver)
    {
        return new JsonObject().put("issueId", key).put("key", key).put("issueType", type).put("createdOn", created)
                .put("takenOverOn", takenOver);
    }

    private static JsonObject days(Object... dayHours)
    {
        JsonObject out = new JsonObject();

        for (int i = 0; i < dayHours.length; i += 2)
        {
            out.put((String) dayHours[i], ((Number) dayHours[i + 1]).doubleValue());
        }

        return out;
    }

    private static JsonObject fact(String date, boolean weekday, double hours, boolean commits)
    {
        return new JsonObject().put("date", date).put("weekday", weekday).put("hours", hours).put("commits", commits);
    }

    private static JsonObject scoredItem(String id, String kind, String occurredOn, String decidedAt, String state)
    {
        return new JsonObject().put("id", id).put("kind", kind).put("ref", id).put("isDone", true).put("state", state)
                .put("occurredOn", occurredOn).put("decidedAt", decidedAt).put("valuesCredited", new JsonArray().add("Collaboration"));
    }

    private static JsonObject item(JsonObject x)
    {
        return new JsonObject()
                .put("id", x.getString("id"))
                .put("kind", x.getString("kind"))
                .put("ref", x.getString("ref"))
                .put("title", x.getString("title"))
                .put("requestedBy", x.getString("by"))
                .put("detectionNote", x.getString("how"))
                .put("occurredOn", x.getString("date"))
                .put("hours", x.getValue("hours"))
                .put("isDone", x.getBoolean("done", false))
                .put("valuesCredited", x.getJsonArray("values"))
                .put("state", x.getString("state"));
    }

    /**
     * Track 3's visit points, as the prototype gives them: visit item ref to points.
     */
    private static JsonObject visitPoints()
    {
        return (JsonObject) oracle.eval("(function(){var o={};EXTRA.forEach(function(it){if(it.kind==='visit')o[it.ref]=itemPts(it)});"
                + "return o})()");
    }

    private static String seededNote(String id)
    {
        return (String) oracle.eval("EXTRA.filter(function(it){return it.id==='" + id + "'})[0].how");
    }

    private static JsonObject rules()
    {
        return (JsonObject) oracle.eval("S.rules");
    }

    private static List<String> periods()
    {
        List<String> out = new ArrayList<>();

        for (Object id : (JsonArray) oracle.eval("SPRINTS.map(function(s){return s.id})"))
        {
            out.add("s:" + id);
        }

        for (Object month : (JsonArray) oracle.eval("PER_MONTHS.map(function(m){return m[0]})"))
        {
            out.add("m:" + month);
        }

        return out;
    }

    private static void assertSame(String where, Object prototype, Object port)
    {
        List<String> diffs = new ArrayList<>();

        diff("$", prototype, port, diffs);

        if (!diffs.isEmpty())
        {
            fail(where + ": " + String.join("; ", diffs));
        }
    }

    private static void diff(String path, Object expected, Object actual, List<String> diffs)
    {
        if (expected instanceof Number e && actual instanceof Number a)
        {
            if (!Oracle.display(e, 2).equals(Oracle.display(a, 2)))
            {
                diffs.add(path + ": prototype " + e + ", port " + a);
            }

            return;
        }

        if (expected instanceof JsonObject e && actual instanceof JsonObject a)
        {
            if (!e.fieldNames().equals(a.fieldNames()))
            {
                diffs.add(path + ": keys " + e.fieldNames() + " vs " + a.fieldNames());

                return;
            }

            for (String key : e.fieldNames())
            {
                diff(path + "." + key, e.getValue(key), a.getValue(key), diffs);
            }

            return;
        }

        if (expected instanceof JsonArray e && actual instanceof JsonArray a)
        {
            if (e.size() != a.size())
            {
                diffs.add(path + ": " + e.encode() + " vs " + a.encode());

                return;
            }

            for (int i = 0; i < e.size(); i++)
            {
                diff(path + "[" + i + "]", e.getValue(i), a.getValue(i), diffs);
            }

            return;
        }

        if (expected == null ? actual != null : !expected.equals(actual))
        {
            diffs.add(path + ": prototype " + expected + ", port " + actual);
        }
    }
}
