package com.pulse.calc.work;

import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * {@link BugStats#of} (change bugs-support-live-redesign, design.md decision 6; spec work/bugs-support): bugs
 * counted by assignee and fixer, a non-fix closure counted for nobody, reopens and self-picked fixes among the
 * quarter's fixes, and no bug counted twice.
 */
class BugStatsTest
{

    private static final LocalDate QUARTER = LocalDate.parse("2026-10-01");

    private static final LocalDate FROM = LocalDate.parse("2026-11-01");

    private static final LocalDate TO = LocalDate.parse("2026-11-30");

    @Test
    void fixedBugCountsOnceForItsFixer()
    {
        JsonObject bug = bug("a", "a", true, false, 0, "2026-11-10");

        JsonObject a = stats("a", List.of(bug));

        assertEquals(1, a.getInteger("resolved"));
        assertEquals(0, a.getInteger("open"), "resolved, so not open");
        assertEquals(1, a.getInteger("fixedQ"));
        assertEquals(1, a.getInteger("fixedNoReopen"));
    }

    @Test
    void duplicateClosedCountsForNobody()
    {
        // V392 / the mapper: a non-fix closure is Resolved with no fixer and fixed = false
        JsonObject bug = bug("a", null, false, false, 0, "2026-11-10");

        JsonObject a = stats("a", List.of(bug));

        assertEquals(0, a.getInteger("resolved"));
        assertEquals(0, a.getInteger("open"));
        assertEquals(0, a.getInteger("fixedQ"));
    }

    @Test
    void aToolRowWithAFixerButNotFixedStillCountsForNobody()
    {
        JsonObject bug = bug("a", "a", false, false, 0, "2026-11-10");

        assertEquals(0, stats("a", List.of(bug)).getInteger("resolved"));
    }

    @Test
    void reopenedTwiceCountsOnceUnderReopened()
    {
        JsonObject bug = bug("a", "a", true, false, 2, "2026-11-10");

        JsonObject a = stats("a", List.of(bug));

        assertEquals(1, a.getInteger("resolved"));
        assertEquals(1, a.getInteger("reopened"));
        assertEquals(1, a.getInteger("fixedQ"));
        assertEquals(0, a.getInteger("fixedNoReopen"));
    }

    @Test
    void pickedFromThePoolIsASelfPickedFix()
    {
        JsonObject picked = bug("b", "b", true, true, 0, "2026-11-10");

        JsonObject assigned = bug("b", "b", true, false, 0, "2026-11-11");

        JsonObject b = stats("b", List.of(picked, assigned));

        assertEquals(2, b.getInteger("resolved"));
        assertEquals(1, b.getInteger("selfPicked"), "assigned by the lead is not self-picked");
    }

    @Test
    void openBugsAreTheAssigneesAndFixesCountThisQuarterOnly()
    {
        List<JsonObject> bugs = new ArrayList<>();

        bugs.add(bug("a", null, false, false, 0, null).put("severity", "High"));
        bugs.add(bug("a", null, false, false, 0, null));
        bugs.add(bug("b", null, false, false, 0, null));
        bugs.add(bug("a", "a", true, false, 0, "2026-09-30").put("environment", "Production"));
        bugs.add(bug("a", "a", true, false, 0, "2026-10-02").put("environment", "Production"));

        JsonObject a = stats("a", bugs);

        assertEquals(2, a.getInteger("open"));
        assertEquals(1, a.getInteger("high"));
        assertEquals(1, a.getInteger("resolved"), "the September fix is last quarter's");
        assertEquals(1, a.getInteger("prod"));
    }

    @Test
    void noBugIsCountedTwice()
    {
        // fixed by b though a was once its assignee; open and assigned to b
        List<JsonObject> bugs = List.of(bug("a", "b", true, false, 0, "2026-11-10"), bug("b", null, false, false, 0, null));

        JsonObject a = stats("a", bugs);

        JsonObject b = stats("b", bugs);

        assertEquals(0, a.getInteger("open") + a.getInteger("resolved"));
        assertEquals(1, b.getInteger("open"));
        assertEquals(1, b.getInteger("resolved"));
    }

    @Test
    void ticketsCountInThePeriodWithTheirHours()
    {
        List<JsonObject> tickets = List.of(
                ticket("a", "2026-11-03", 2.5, "Resolved", 4),
                ticket("a", "2026-11-20", 6.0, "Open", null),
                ticket("a", "2026-10-15", 1.0, "Resolved", null),
                ticket("b", "2026-11-04", 3.0, "Resolved", 5));

        JsonObject a = BugStats.of("a", List.of(), tickets, QUARTER, FROM, TO);

        assertEquals(3, a.getInteger("sup"));
        assertEquals(2, a.getInteger("supM"));
        assertEquals(8.5, a.getDouble("supH"), 1e-9);
        assertEquals(2, a.getInteger("supResolved"));
        assertEquals(4.0, a.getDouble("csat"), 1e-9);

        assertNull(BugStats.of("c", List.of(), tickets, QUARTER, FROM, TO).getValue("csat"), "no rated ticket");
    }

    @Test
    void ticketsResolvedThisQuarterForCulture()
    {
        List<JsonObject> tickets = List.of(
                ticket("a", "2026-09-20", 1.0, "Resolved", null).put("resolvedOn", "2026-10-02"),
                ticket("a", "2026-09-01", 1.0, "Resolved", null).put("resolvedOn", "2026-09-05"),
                ticket("a", "2026-10-20", 1.0, "Resolved", null),
                ticket("a", "2026-10-21", 1.0, "Open", null));

        JsonObject a = BugStats.of("a", List.of(), tickets, QUARTER, FROM, TO);

        assertEquals(3, a.getInteger("supResolved"), "any date");
        assertEquals(2, a.getInteger("supResolvedQ"), "resolved this quarter; no resolved date counts its opened date");
    }

    @Test
    void supportTabCountsActiveWaitingAndResolvedInThePeriod()
    {
        List<JsonObject> tickets = List.of(
                ticket("a", "2026-10-20", 1.0, "Open", null),
                ticket("a", "2026-10-21", 1.0, "Open", null).put("waiting", true),
                ticket("a", "2026-10-22", 2.0, "Resolved", null).put("resolvedOn", "2026-11-03"),
                ticket("a", "2026-10-02", 1.0, "Resolved", null).put("resolvedOn", "2026-10-05"),
                ticket("a", "2026-10-03", 1.0, "Resolved", null).put("resolvedOn", "2026-11-04").put("waiting", true));

        JsonObject a = BugStats.of("a", List.of(), tickets, QUARTER, FROM, TO);

        assertEquals(1, a.getInteger("supActive"), "open, not waiting on the customer");
        assertEquals(1, a.getInteger("supWaiting"));
        assertEquals(2, a.getInteger("supResolvedP"), "resolved in November, whenever opened; a resolved ticket never waits");

        JsonObject row = BugStats.periodRow(java.util.Set.of("a"), List.of(), tickets, FROM, TO);

        assertEquals(2, row.getInteger("ticketsResolved"));
        assertEquals(0, row.getInteger("tickets"), "none opened in November");
    }

    @Test
    void eachTileListsExactlyTheTicketsItCounts()
    {
        List<JsonObject> tickets = List.of(
                ticket("a", "2026-11-02", 1.0, "Open", null),
                ticket("a", "2026-11-05", 0.4, "Open", null).put("waiting", true),
                ticket("a", "2026-10-21", 3.0, "Open", null).put("waiting", true),
                ticket("a", "2026-11-10", 1.0, "Resolved", null).put("resolvedOn", "2026-11-10"),
                ticket("a", "2026-10-02", 2.0, "Resolved", null).put("resolvedOn", "2026-11-04"),
                ticket("a", "2026-10-03", 1.0, "Resolved", null).put("resolvedOn", "2026-10-05"));

        JsonObject a = BugStats.of("a", List.of(), tickets, QUARTER, FROM, TO);

        io.vertx.core.json.JsonArray tagged = BugStats.withTiles(new io.vertx.core.json.JsonArray(new ArrayList<>(tickets)), FROM, TO);

        assertEquals((int) a.getInteger("supActive"), count(tagged, BugStats.TILE_ACTIVE));
        assertEquals((int) a.getInteger("supWaiting"), count(tagged, BugStats.TILE_WAITING));
        assertEquals((int) a.getInteger("supResolvedP"), count(tagged, BugStats.TILE_RESOLVED));
        assertEquals((int) a.getInteger("supM"), count(tagged, BugStats.TILE_HOURS));

        double hours = tagged.stream().map(t -> (JsonObject) t).filter(t -> t.getJsonObject("tiles").getBoolean(BugStats.TILE_HOURS))
                .mapToDouble(t -> t.getDouble("hours")).sum();

        assertEquals(a.getDouble("supH"), hours, 1e-9, "the hours list adds up to the tile");
        assertEquals(2.4, hours, 1e-9, "opened in November: 1 + 0.4 + 1");
        assertEquals(null, tickets.get(0).getValue("tiles"), "the tickets themselves are not changed");
    }

    private static int count(io.vertx.core.json.JsonArray tagged, String tile)
    {
        return (int) tagged.stream().filter(t -> ((JsonObject) t).getJsonObject("tiles").getBoolean(tile)).count();
    }

    private static JsonObject stats(String person, List<JsonObject> bugs)
    {
        return BugStats.of(person, bugs, List.of(), QUARTER, FROM, TO);
    }

    private static JsonObject bug(String assignee, String fixer, boolean fixed, boolean selfPicked, int reopens, String resolved)
    {
        return new JsonObject().put("key", "PROJ-" + Math.abs((assignee + fixer + resolved + reopens + selfPicked).hashCode() % 1000))
                .put("assigneeId", assignee).put("fixedById", fixer).put("fixed", fixed).put("selfPicked", selfPicked)
                .put("reopenCount", reopens).put("severity", "Medium").put("environment", "Staging")
                .put("reportedOn", "2026-09-01").put("resolvedOn", resolved).put("status", resolved == null ? "Open" : "Resolved");
    }

    private static JsonObject ticket(String person, String opened, Double hours, String status, Integer csat)
    {
        return new JsonObject().put("personId", person).put("openedOn", opened).put("hours", hours).put("status", status).put("csat", csat);
    }
}
