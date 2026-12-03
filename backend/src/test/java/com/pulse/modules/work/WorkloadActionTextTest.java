package com.pulse.modules.work;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The stale-issues item of the Action center says why the issues need attention: each issue once, under its first
 * reason in the order overdue, stale, not started.
 */
class WorkloadActionTextTest
{
    private static JsonObject issue(String key, boolean dormant, String... flags)
    {
        JsonArray f = new JsonArray();

        for (String flag : flags)
        {
            f.add(new JsonArray().add("accent").add(flag));
        }

        return new JsonObject().put("key", key).put("dormant", dormant).put("flags", f);
    }

    @Test
    void eachIssueCountsOnceUnderItsFirstReason()
    {
        JsonObject live = new JsonObject()
                .put("stale", new JsonArray().add("P-1").add("P-2").add("P-3"))
                .put("staleFlags", new JsonObject()
                        .put("P-1", new JsonArray().add("Overdue").add("Stale"))
                        .put("P-2", new JsonArray().add("Not started"))
                        .put("P-3", new JsonArray().add("Stale")));

        JsonObject open = new JsonObject().put("issues", new JsonArray()
                .add(issue("P-1", false, "Overdue", "Stale"))
                .add(issue("P-4", false, "Overdue"))
                .add(issue("P-5", true, "Overdue"))
                .add(issue("P-6", false, "Review wait")));

        Map<String, String> reasons = WorkloadActionProvider.staleReasons(live, open);

        Map<String, String> expected = new LinkedHashMap<>();

        expected.put("P-1", "Overdue");
        expected.put("P-2", "Not started");
        expected.put("P-3", "Stale");
        expected.put("P-4", "Overdue");

        assertEquals(expected, reasons, "a dormant issue and a phase wait are not counted");
        assertEquals("4 issues need attention: 2 overdue, 1 stale, 1 not started (P-1, P-2, P-3, P-4)",
                WorkloadActionProvider.staleText(reasons));
    }

    @Test
    void oneIssueReadsInTheSingular()
    {
        assertEquals("1 issue needs attention: 1 stale (P-9)", WorkloadActionProvider.staleText(Map.of("P-9", "Stale")));
    }
}
