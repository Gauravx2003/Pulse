package com.pulse.calc.work;

import com.pulse.calc.core.CultureScore;
import com.pulse.calc.core.RuleCatalogue;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The bug and support culture parameters (change bugs-support-live-redesign, spec culture/culture-values):
 * "Outcome Ownership without attribution", "Live bug fixes" and "No self-picked fix", from {@code work.bugStats}
 * figures through {@link WorkCultureFormulas#bugInputs} and {@link CultureScore#valData}.
 */
class CultureBugInputsTest
{
    private static final JsonObject RULES = RuleCatalogue.defaults();

    @Test
    void outcomeOwnershipWithoutAttribution()
    {
        JsonObject inputs = inputs(stats(0, 0, 0, 0))
                .put("commitment_met", new JsonObject().put("raw", 90))
                .put("issues_carried_over", new JsonObject().put("raw", 1))
                .put("customer_visit_rating", new JsonObject().put("raw", 4.5));

        JsonObject signals = new JsonObject().put("manager_follow_ups", new JsonObject().put("raw", 1).put("display", "1"));

        JsonObject value = CultureScore.valData("Outcome Ownership", inputs, signals, RULES);

        JsonObject own = parameter(value, "open_bugs_own_code");

        assertTrue(own.getBoolean("notApplicable"));
        assertEquals(WorkCultureFormulas.NO_CODE_ATTRIBUTION, own.getString("note"));
        assertNull(own.getValue("score"));

        // the other four re-normalize to 100%: 35 + 20 + 10 + 15 = 80 of weight, scored 4, 4, 4, 4
        assertEquals(80, value.getInteger("weight"));
        assertEquals(4.0, value.getDouble("score"), 1e-9);
    }

    @Test
    void ownCodeIsNeverMeasuredEvenWithOpenBugs()
    {
        JsonObject inputs = inputs(stats(10, 1, 0, 0).put("open", 5).put("high", 2));

        assertNull(inputs.getJsonObject("open_bugs_own_code").getValue("raw"), "5 open bugs assigned, still not measured");
        assertEquals(WorkCultureFormulas.NO_CODE_ATTRIBUTION, inputs.getJsonObject("open_bugs_own_code").getString("note"));

        JsonObject none = new JsonObject();

        WorkCultureFormulas.bugInputs(none, null);

        assertEquals(WorkCultureFormulas.NO_CODE_ATTRIBUTION, none.getJsonObject("open_bugs_own_code").getString("note"),
                "also with no bug data at all");
    }

    @Test
    void liveBugFixes()
    {
        JsonObject value = CultureScore.valData("Problem Solving", inputs(stats(10, 1, 2, 3)), null, RULES);

        JsonObject reopen = parameter(value, "bugs_fixed_without_reopening");

        assertEquals(90, reopen.getInteger("raw"));
        assertEquals("90% of 10", reopen.getString("display"));
        assertEquals("Jira · quarter", reopen.getString("source"));

        JsonObject picked = parameter(value, "others_bugs_fixed_proactively");

        assertEquals("Self-picked bug fixes", picked.getString("name"));
        assertEquals(2, picked.getInteger("raw"));

        assertEquals(3, parameter(value, "support_tickets_resolved").getInteger("raw"), "resolved this quarter");
    }

    @Test
    void noSelfPickedFix()
    {
        JsonObject value = CultureScore.valData("Problem Solving", inputs(stats(10, 0, 0, 0)), null, RULES);

        JsonObject picked = parameter(value, "others_bugs_fixed_proactively");

        assertTrue(picked.getBoolean("notApplicable"), "not applicable at zero");
        assertEquals("0 — no opportunity", picked.getString("display"));

        // only "Bugs fixed without reopening" applies: Root-cause analyses (a signal) and support tickets (0) do not
        assertEquals(35, value.getInteger("weight"));
        assertFalse(parameter(value, "bugs_fixed_without_reopening").getBoolean("notApplicable"));
    }

    @Test
    void noFixesLeavesTheReopenShareOut()
    {
        assertNull(inputs(stats(0, 0, 0, 0)).getJsonObject("bugs_fixed_without_reopening").getValue("raw"));
    }

    /** {@code work.bugStats} figures: bugs fixed this quarter, of them reopened, self-picked, and tickets resolved. */
    private static JsonObject stats(int fixed, int reopened, int selfPicked, int ticketsResolved)
    {
        return new JsonObject().put("open", 0).put("high", 0).put("fixedQ", fixed).put("fixedNoReopen", fixed - reopened)
                .put("selfPicked", selfPicked).put("supResolvedQ", ticketsResolved);
    }

    private static JsonObject inputs(JsonObject stats)
    {
        JsonObject inputs = new JsonObject();

        WorkCultureFormulas.bugInputs(inputs, stats);

        return inputs;
    }

    private static JsonObject parameter(JsonObject value, String key)
    {
        return value.getJsonArray("parameters").stream().map(JsonObject.class::cast)
                .filter(p -> key.equals(p.getString("key"))).findFirst().orElseThrow();
    }
}
