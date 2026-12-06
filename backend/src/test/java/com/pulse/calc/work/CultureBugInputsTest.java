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
 * The bug and support culture parameters (change bugs-support-live-redesign, spec culture/culture-values; change
 * culture-values-real-stack): "Live bug fixes", "No self-picked fix" and no bug data, from {@code work.bugStats}
 * figures through {@link WorkCultureFormulas#bugInputs} and {@link CultureScore#valData}.
 */
class CultureBugInputsTest
{
    private static final JsonObject RULES = RuleCatalogue.defaults();

    @Test
    void noBugDataAtAllIsSourceNotConnected()
    {
        JsonObject none = new JsonObject();

        WorkCultureFormulas.bugInputs(none, null, 0);

        for (String key : new String[] {"bugs_fixed_without_reopening", "others_bugs_fixed_proactively", "support_tickets_resolved"})
        {
            assertNull(none.getJsonObject(key).getValue("raw"), key);
            assertEquals(WorkCultureFormulas.SOURCE, none.getJsonObject(key).getString("note"), key);
        }

        // change culture-values-real-stack: "Open bugs traced to own code" is retired, so it is never an input
        assertFalse(inputs(stats(10, 1, 0, 0)).containsKey("open_bugs_own_code"));
    }

    @Test
    void liveBugFixes()
    {
        JsonObject value = CultureScore.valData("Problem Solving", inputs(stats(10, 1, 2, 3)), RULES);

        JsonObject reopen = parameter(value, "bugs_fixed_without_reopening");

        assertEquals(90, reopen.getInteger("raw"));
        assertEquals("90% of 10", reopen.getString("display"));
        assertEquals("Jira Bugs · quarter", reopen.getString("source"));

        JsonObject picked = parameter(value, "others_bugs_fixed_proactively");

        assertEquals("Self-picked bug fixes", picked.getString("name"));
        assertEquals(2, picked.getInteger("raw"));

        assertEquals(3, parameter(value, "support_tickets_resolved").getInteger("raw"), "resolved this quarter");
    }

    @Test
    void noSelfPickedFix()
    {
        JsonObject value = CultureScore.valData("Problem Solving", inputs(stats(10, 0, 0, 0)), RULES);

        JsonObject picked = parameter(value, "others_bugs_fixed_proactively");

        // change culture-values-real-stack: none scores 1 and counts, instead of "no opportunity"
        assertFalse(picked.getBoolean("notApplicable"), "applies at zero");
        assertEquals(1, picked.getInteger("score"));
        assertEquals("0", picked.getString("display"));

        // "Bugs fixed without reopening" (40) and self-picked (30) apply; support tickets at 0 do not
        assertEquals(70, value.getInteger("weight"));
        assertFalse(parameter(value, "bugs_fixed_without_reopening").getBoolean("notApplicable"));
    }

    /**
     * Change culture-data-coverage task 6.1: under 5 bugs unassigned in the quarter (project-wide), self-picked fixes
     * are not applicable with note "pool" for everyone, and Problem Solving re-normalizes over the rest.
     */
    @Test
    void selfPickedIsNotEnoughDataUnderFiveUnassignedBugs()
    {
        JsonObject four = new JsonObject();

        WorkCultureFormulas.bugInputs(four, stats(10, 0, 0, 2), 4);

        assertNull(four.getJsonObject("others_bugs_fixed_proactively").getValue("raw"));
        assertEquals(WorkCultureFormulas.POOL, four.getJsonObject("others_bugs_fixed_proactively").getString("note"));

        JsonObject value = CultureScore.valData("Problem Solving", four, RULES);

        JsonObject picked = parameter(value, "others_bugs_fixed_proactively");

        assertTrue(picked.getBoolean("notApplicable"));
        assertNull(picked.getValue("score"));
        assertEquals("Not enough data", picked.getString("display"));
        assertEquals(WorkCultureFormulas.POOL, picked.getString("note"));
        assertEquals(70, value.getInteger("weight"), "reopen share (40) and support tickets (30)");

        JsonObject five = new JsonObject();

        WorkCultureFormulas.bugInputs(five, stats(10, 0, 0, 2), 5);

        assertEquals(0, five.getJsonObject("others_bugs_fixed_proactively").getInteger("raw"), "at 5, none picked scores 1");
        assertNull(five.getJsonObject("others_bugs_fixed_proactively").getString("note"));
        assertEquals(1, parameter(CultureScore.valData("Problem Solving", five, RULES), "others_bugs_fixed_proactively")
                .getInteger("score"));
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

        WorkCultureFormulas.bugInputs(inputs, stats, WorkCultureFormulas.CULTURE_MIN_UNASSIGNED_BUGS);

        return inputs;
    }

    private static JsonObject parameter(JsonObject value, String key)
    {
        return value.getJsonArray("parameters").stream().map(JsonObject.class::cast)
                .filter(p -> key.equals(p.getString("key"))).findFirst().orElseThrow();
    }
}
