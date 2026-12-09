package com.pulse.calc.core;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Task 3.1 of tfs-build-attribution-and-pr-cleanup: the new PR rules, their defaults, the read-back of the boolean
 * {@code prDesc}, the title default and the choice type. The 422 for an invalid release pattern is in
 * {@code RulesRoutesTest}.
 */
class RuleCatalogueTest
{
    @Test
    void theNewRulesHaveTheirDefaults()
    {
        JsonObject d = RuleCatalogue.defaults();

        assertEquals("auto", d.getString("prReviewSignals"));
        assertEquals(5, d.getInteger("prReviewSignalsMinPrs"));
        assertEquals("required", d.getString("prDesc"));
        assertEquals("off", d.getString("prDescTfs"));
        assertFalse(d.getBoolean("prThreadsTfs"), "blocking threads are off for TFS by default");
        assertTrue(RuleCatalogue.threadsOn(d, "GitHub"));
        assertFalse(RuleCatalogue.threadsOn(d, "TFS"));
        assertFalse(RuleCatalogue.threadsOn(new JsonObject(), "TFS"), "a rule set without the key reads off for TFS");
        assertTrue(RuleCatalogue.threadsOn(new JsonObject().put("prThreadsTfs", true), "TFS"));
        assertEquals("\\b\\d+\\.\\d+\\.\\d+\\b", d.getString("prReleasePattern"));
        assertEquals(new JsonArray().add("master").add("main").add("dev"), d.getJsonArray("buildHealthBranches"));
        assertEquals(RuleCatalogue.PR_TITLE_DEFAULT, d.getString("prTitle"));

        for (String path : new String[] {"prReviewSignals", "prReviewSignalsMinPrs", "prDesc", "prDescTfs", "prReleasePattern",
                "buildHealthBranches"})
        {
            JsonObject field = RuleCatalogue.field(path);

            assertNotNull(field, path);
            assertEquals(RuleCatalogue.PR_STANDARD, field.getString("group"), path);
            assertTrue(!field.getString("help").isBlank(), path + " has help text");
        }

        assertEquals(new JsonArray().add("auto").add("on").add("off"), RuleCatalogue.field("prReviewSignals").getJsonArray("options"));
        assertEquals(new JsonArray().add("required").add("advisory").add("off"), RuleCatalogue.field("prDescTfs").getJsonArray("options"));
    }

    @Test
    void aStoredBooleanDescriptionRuleReadsAsAMode()
    {
        assertEquals("required", RuleCatalogue.withDefaults(new JsonObject().put("prDesc", true)).getString("prDesc"));
        assertEquals("off", RuleCatalogue.withDefaults(new JsonObject().put("prDesc", false)).getString("prDesc"));
        assertEquals("advisory", RuleCatalogue.withDefaults(new JsonObject().put("prDesc", "advisory")).getString("prDesc"));

        // the mode per tool, also on a rule set never read through withDefaults (the prototype's)
        assertEquals("required", RuleCatalogue.descMode(new JsonObject(), "GitHub"));
        assertEquals("off", RuleCatalogue.descMode(new JsonObject(), "TFS"));
        assertEquals("off", RuleCatalogue.descMode(new JsonObject().put("prDesc", false), "GitHub"));
        assertEquals("advisory", RuleCatalogue.descMode(new JsonObject().put("prDescTfs", "advisory"), "TFS"));
    }

    /** Change risk-appetite-rm-confirmation, task 1.2: "Confirmed early risk / POC", 1 point by default. */
    @Test
    void aConfirmedRiskItemEarnsOnePointByDefaultAlsoOnAnOlderRuleSet()
    {
        assertEquals(1, RuleCatalogue.defaults().getJsonObject("pts").getInteger("risk"));

        JsonObject older = new JsonObject().put("pts", new JsonObject().put("midsprint", 2).put("proactivefix", 1.5));

        JsonObject read = RuleCatalogue.withDefaults(older).getJsonObject("pts");

        assertEquals(1, read.getInteger("risk"), "a rule version saved before the rule reads its default");
        assertEquals(2, read.getInteger("midsprint"), "a saved value is kept");

        JsonObject field = RuleCatalogue.field("pts.risk");

        assertEquals("Confirmed early risk / POC", field.getString("label"));
        assertTrue(field.getString("help").contains("Risk Appetite"));
    }

    @Test
    void thePreviousTitleDefaultMovesAndACustomPatternIsKept()
    {
        assertEquals(RuleCatalogue.PR_TITLE_DEFAULT,
                RuleCatalogue.withDefaults(new JsonObject().put("prTitle", RuleCatalogue.PR_TITLE_PREVIOUS)).getString("prTitle"));
        assertEquals(RuleCatalogue.PR_TITLE_DEFAULT,
                RuleCatalogue.withDefaults(new JsonObject().put("prTitle", RuleCatalogue.PR_TITLE_STRICT_KEY)).getString("prTitle"),
                "the default before spaced keys reads the current one");

        String custom = "^[A-Z]+-\\d+ .+$";

        assertEquals(custom, RuleCatalogue.withDefaults(new JsonObject().put("prTitle", custom)).getString("prTitle"));
    }

    @Test
    void aChoiceTakesOnlyItsOptions()
    {
        assertNull(RuleCatalogue.problem("prReviewSignals", "on"));
        assertNull(RuleCatalogue.problem("prDescTfs", "advisory"));
        assertEquals("must be one of auto, on, off", RuleCatalogue.problem("prReviewSignals", "sometimes"));
        assertEquals("must be one of required, advisory, off", RuleCatalogue.problem("prDesc", true));
        assertEquals("must be between 1 and 50", RuleCatalogue.problem("prReviewSignalsMinPrs", 0));
        assertEquals("must be a regular expression", RuleCatalogue.problem("prReleasePattern", " "));
        assertEquals("must be a list of 1 to 10 entries", RuleCatalogue.problem("buildHealthBranches", new JsonArray()));
    }
}
