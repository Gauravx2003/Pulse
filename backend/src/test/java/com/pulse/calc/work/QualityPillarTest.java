package com.pulse.calc.work;

import com.pulse.calc.core.PerformanceIndex;
import com.pulse.calc.core.RuleCatalogue;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The Quality pillar from bugs (change bugs-support-live-redesign, spec platform/calculation-engine "Quality
 * pillar from bugs"): "Both halves", "No bugs fixed" and "Default bands", on plain data.
 */
class QualityPillarTest
{
    private static final LocalDate FROM = LocalDate.parse("2026-10-01");

    private static final LocalDate TO = LocalDate.parse("2026-12-31");

    private static final Set<String> TEAM = Set.of("a", "b");

    private static final JsonObject DEFAULT_RULES = RuleCatalogue.defaults().getJsonObject("quality");

    @Test
    void bothHalves()
    {
        List<JsonObject> bugs = new ArrayList<>();

        // Person A fixed 20 bugs, 1 reopened (5%); 18 of the team's 100 bugs reached production (18%)
        for (int i = 0; i < 100; i++)
        {
            boolean mine = i < 20;

            bugs.add(bug(mine ? "a" : "b", mine, i == 0 ? 1 : 0, i < 18 ? "Production" : "Staging"));
        }

        JsonObject q = QualityPillar.of("a", TEAM, bugs, FROM, TO, DEFAULT_RULES);

        assertEquals(4, q.getJsonObject("personal").getInteger("band"), "5% reopened");
        assertEquals(5.0, q.getJsonObject("personal").getDouble("rate"), 1e-9);
        assertEquals(20, q.getJsonObject("personal").getInteger("of"));
        assertEquals(3, q.getJsonObject("team").getInteger("band"), "18% escaped");
        assertEquals(18.0, q.getJsonObject("team").getDouble("rate"), 1e-9);
        assertEquals(100, q.getJsonObject("team").getInteger("of"));
        assertEquals(3.5, q.getDouble("score"), 1e-9);
    }

    @Test
    void noBugsFixedGivesTheTeamScoreAlone()
    {
        List<JsonObject> bugs = new ArrayList<>();

        // the team's escape rate is 15% (band 3); Person A fixed nothing
        for (int i = 0; i < 20; i++)
        {
            bugs.add(bug("b", true, 0, i < 3 ? "Production" : "Staging"));
        }

        JsonObject q = QualityPillar.of("a", TEAM, bugs, FROM, TO, DEFAULT_RULES);

        assertEquals(3.0, q.getDouble("score"), 1e-9, "the team score, never a penalty");
        assertTrue(q.getJsonObject("personal").getBoolean("notApplicable"));
        assertNull(q.getJsonObject("personal").getValue("band"));
        assertEquals(0, q.getJsonObject("personal").getInteger("of"));
    }

    @Test
    void defaultBands()
    {
        assertEquals(new JsonArray(List.of(3, 7, 12, 20)), DEFAULT_RULES.getJsonArray("reopenBands"));
        assertEquals(new JsonArray(List.of(5, 10, 20, 30)), DEFAULT_RULES.getJsonArray("escapeBands"));

        double[][] reopen = {{0, 5}, {3, 5}, {3.1, 4}, {7, 4}, {12, 3}, {20, 2}, {20.1, 1}, {100, 1}};

        for (double[] c : reopen)
        {
            assertEquals((int) c[1], QualityPillar.band(c[0], QualityPillar.REOPEN_BANDS), c[0] + "% reopened");
        }

        double[][] escape = {{5, 5}, {10, 4}, {10.5, 3}, {20, 3}, {30, 2}, {31, 1}};

        for (double[] c : escape)
        {
            assertEquals((int) c[1], QualityPillar.band(c[0], QualityPillar.ESCAPE_BANDS), c[0] + "% escaped");
        }
    }

    @Test
    void editedBandsAreUsed()
    {
        // 25% escaped
        List<JsonObject> bugs = List.of(bug("a", true, 0, "Production"), bug("a", true, 0, "Staging"),
                bug("a", true, 0, "Staging"), bug("a", true, 0, "Staging"));

        JsonObject looser = new JsonObject()
                .put("reopenBands", new JsonArray(List.of(3, 7, 12, 20)))
                .put("escapeBands", new JsonArray(List.of(10, 20, 30, 40)));

        assertEquals(2, QualityPillar.of("a", TEAM, bugs, FROM, TO, DEFAULT_RULES).getJsonObject("team").getInteger("band"));
        assertEquals(3, QualityPillar.of("a", TEAM, bugs, FROM, TO, looser).getJsonObject("team").getInteger("band"));
    }

    @Test
    void noTeamBugsInTheQuarterIsNull()
    {
        JsonObject old = bug("a", true, 0, "Production").put("reportedOn", "2026-09-01").put("resolvedOn", "2026-09-02");

        assertNull(QualityPillar.of("a", TEAM, List.of(old), FROM, TO, DEFAULT_RULES));

        JsonObject other = bug("c", true, 0, "Production");

        assertNull(QualityPillar.of("a", TEAM, List.of(other), FROM, TO, DEFAULT_RULES), "not the team's bug");
    }

    @Test
    void aNonFixClosureIsNotAFix()
    {
        JsonObject aborted = bug("a", true, 0, "Staging").put("fixed", false);

        JsonObject q = QualityPillar.of("a", TEAM, List.of(aborted), FROM, TO, DEFAULT_RULES);

        assertNotNull(q, "it was still reported by the team");
        assertEquals(0, q.getJsonObject("personal").getInteger("of"));
    }

    @Test
    void pillarsUseQualityFromBugsWhenThereIsOne()
    {
        JsonObject seeded = new JsonObject().put("delivery", 4.0).put("quality", 4.2).put("okr", 3.5).put("growth", 3.8);

        JsonArray culture = new JsonArray(List.of(3, 3, 3, 3, 3, 3, 3, 3, 3, 3, 3));

        JsonArray vw = RuleCatalogue.defaults().getJsonArray("vw");

        assertEquals(4.2, PerformanceIndex.pillars(seeded, culture, vw, null, null, null).getDouble("quality"), 1e-9, "seeded");
        assertEquals(3.5, PerformanceIndex.pillars(seeded, culture, vw, null, null, 3.5).getDouble("quality"), 1e-9, "from bugs");
    }

    /** A bug of the team reported and resolved in the quarter; fixed by {@code person} when {@code fixed}. */
    private static JsonObject bug(String person, boolean fixed, int reopens, String environment)
    {
        return new JsonObject()
                .put("assigneeId", person)
                .put("fixedById", fixed ? person : null)
                .put("fixed", fixed)
                .put("status", fixed ? "Resolved" : "Open")
                .put("environment", environment)
                .put("reopenCount", reopens)
                .put("reportedOn", "2026-10-10")
                .put("resolvedOn", fixed ? "2026-10-12" : null);
    }
}
