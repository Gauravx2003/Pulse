package com.pulse.calc.work;

import com.pulse.calc.core.RuleCatalogue;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Task 3.4 of tfs-build-attribution-and-pr-cleanup: the description check's three modes, read from {@code prDescTfs}
 * for TFS and {@code prDesc} for GitHub (spec work/pull-requests "TFS description check off by default" and "Advisory
 * description").
 */
class PrDescriptionModesTest
{
    @Test
    void shippedDefaultsAreOffForTfsAndRequiredForGitHub()
    {
        JsonObject rules = RuleCatalogue.defaults();

        assertNull(desc(pr("TFS"), rules), "the TFS check is not shown");
        assertEquals(1.0, PrStandard.score(pr("TFS").put("reviews", approved()), rules), 1e-9, "and not counted");

        assertEquals(Boolean.FALSE, desc(pr("GitHub"), rules).getBoolean("ok"));
        assertEquals("Missing: Summary / problem", desc(pr("GitHub"), rules).getString("why"));
    }

    @Test
    void requiredIsScoredOnEachTool()
    {
        JsonObject rules = RuleCatalogue.defaults().put("prDescTfs", "required");

        assertEquals(Boolean.FALSE, desc(pr("TFS"), rules).getBoolean("ok"));

        JsonObject withProblem = pr("TFS").put("descriptionHeadings", new JsonArray().add("Problem"));

        assertEquals(Boolean.TRUE, desc(withProblem, rules).getBoolean("ok"));
        assertEquals(Boolean.TRUE, desc(pr("GitHub").put("descriptionHeadings", new JsonArray().add("summary")), rules).getBoolean("ok"));
    }

    @Test
    void advisoryShowsTheHeadingsAndIsNotCounted()
    {
        JsonObject rules = RuleCatalogue.defaults().put("prDescTfs", "advisory").put("prDesc", "advisory");

        for (String tool : new String[] {"TFS", "GitHub"})
        {
            JsonObject none = desc(pr(tool), rules);

            assertNull(none.getValue("ok"), tool);
            assertEquals("advisory", PrViews.state(none));
            assertEquals("Advisory: no Summary or Problem heading", none.getString("why"));
            assertEquals(1.0, PrStandard.score(pr(tool).put("reviews", approved()), rules), 1e-9, "not counted");

            JsonObject found = desc(pr(tool).put("descriptionHeadings", new JsonArray().add("Summary").add("Notes")), rules);

            assertEquals("Advisory: headings found: Summary, Notes", found.getString("why"));
            assertEquals(new JsonArray().add("Summary").add("Notes"), found.getJsonArray("headings"));
        }
    }

    @Test
    void offHidesTheCheckOnEachTool()
    {
        JsonObject rules = RuleCatalogue.defaults().put("prDesc", "off");

        assertNull(desc(pr("GitHub"), rules));
        assertNull(desc(pr("TFS"), rules));

        // a rule set saved before the modes: a stored true is required, false is off
        assertTrue(desc(pr("GitHub"), RuleCatalogue.withDefaults(new JsonObject().put("prDesc", true))) != null);
        assertNull(desc(pr("GitHub"), RuleCatalogue.withDefaults(new JsonObject().put("prDesc", false))));
    }

    private static JsonObject desc(JsonObject pr, JsonObject rules)
    {
        return PrStandard.checks(pr, rules).stream().map(c -> (JsonObject) c).filter(c -> "desc".equals(c.getString("k")))
                .findFirst().orElse(null);
    }

    private static JsonArray approved()
    {
        return new JsonArray().add(new JsonObject().put("reviewerId", "r").put("vote", "Approved").put("comments", new JsonArray()));
    }

    private static JsonObject pr(String tool)
    {
        return new JsonObject().put("id", "1").put("authorId", "a").put("status", "Completed").put("tool", tool).put("repo", "repo-a")
                .put("title", "Product 10.0.3 | ABC-123 | Search | Export times out").put("workItemKey", "ABC-123")
                .put("openedAt", "2026-11-10").put("linesChanged", 120).put("filesChanged", 4).put("buildState", "passed")
                .put("isDraft", false).put("sizeApproximate", false).put("descriptionHeadings", new JsonArray())
                .put("reviews", new JsonArray());
    }
}
