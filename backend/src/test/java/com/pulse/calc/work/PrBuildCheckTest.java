package com.pulse.calc.work;

import com.pulse.calc.core.RuleCatalogue;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Task 3.2 of tfs-build-attribution-and-pr-cleanup (design.md decision 4): the build check by category, the manager's
 * decision first, "Not run before merge", and what the result carries. Seed rows (no {@code buildState}) keep the
 * prototype's rule, which {@code PrStandardTest}'s oracle tests cover; no seed-dependent value moved.
 */
class PrBuildCheckTest
{
    private static final JsonObject RULES = RuleCatalogue.defaults();

    @Test
    void ownBreaksFailWithTheirTests()
    {
        JsonArray tests = new JsonArray()
                .add(new JsonObject().put("name", "Suite.a").put("message", "expected 1"))
                .add(new JsonObject().put("name", "Suite.b").put("message", "expected 2"));

        JsonObject test = build(failed("test", null, tests));

        assertEquals(Boolean.FALSE, test.getBoolean("ok"));
        assertEquals("own_break", test.getString("attribution"));
        assertEquals("test", test.getString("category"));
        assertEquals(tests, test.getJsonArray("failedTests"));
        assertEquals("Own PR break: Test · 2 failed tests", test.getString("why"));
        assertEquals("fail", PrViews.state(test));

        JsonObject script = build(failed("build_script", null, new JsonArray()));

        assertEquals(Boolean.FALSE, script.getBoolean("ok"));
        assertEquals("Own PR break: Build/script", script.getString("why"));
    }

    @Test
    void failuresThatAreNotTheAuthorsAreNaWithTheReason()
    {
        JsonObject timeout = build(failed("infra", null, new JsonArray()).put("timeout", true));

        assertNull(timeout.getValue("ok"));
        assertEquals("na", PrViews.state(timeout));
        assertEquals("infra", timeout.getString("attribution"));
        assertEquals("Infra/timeout (agent timeout)", timeout.getString("why"));

        assertEquals("Infra/timeout", build(failed("infra", null, new JsonArray())).getString("why"));

        JsonObject canceled = build(failed("canceled", null, new JsonArray()));

        assertEquals("canceled", canceled.getString("attribution"));
        assertEquals("Canceled", canceled.getString("why"));

        JsonObject unknown = build(failed("unknown", null, new JsonArray()));

        assertEquals("no_evidence", unknown.getString("attribution"));
        assertEquals("No evidence: build deleted before capture", unknown.getString("why"));

        JsonObject nothing = PrStandardBuild.check(pr().put("buildState", "failed"));

        assertEquals("no_evidence", nothing.getString("attribution"), "no build captured at all");
        assertNull(nothing.getValue("ok"));
    }

    @Test
    void theManagersDecisionComesFirst()
    {
        JsonObject disputed = build(failed("test", "open", new JsonArray()));

        assertEquals(Boolean.FALSE, disputed.getBoolean("ok"), "an open dispute still counts until decided");
        assertEquals("disputed", disputed.getString("attribution"));

        JsonObject keptUnknown = build(failed("unknown", "kept", new JsonArray()));

        assertEquals(Boolean.FALSE, keptUnknown.getBoolean("ok"), "a kept No evidence break counts");
        assertEquals("kept", keptUnknown.getString("attribution"));

        JsonObject run = failed("test", "removed", new JsonArray());

        run.getJsonObject("dispute").put("removedAs", "flaky");

        JsonObject removed = build(run);

        assertNull(removed.getValue("ok"));
        assertEquals("removed", removed.getString("attribution"));
        assertEquals("flaky", removed.getString("removedAs"));
        assertEquals("Removed by a manager as Flaky", removed.getString("why"));
    }

    @Test
    void aMergedPrWhoseBuildNeverFinishedIsNotRunBeforeMerge()
    {
        JsonObject merged = pr().put("buildState", "pending").put("reviews", new JsonArray()
                .add(new JsonObject().put("reviewerId", "r").put("vote", "Approved").put("comments", new JsonArray())));

        JsonObject check = PrStandardBuild.check(merged);

        assertNull(check.getValue("ok"));
        assertEquals("not_run", check.getString("attribution"));
        assertEquals("Not run before merge", check.getString("why"));
        assertTrue(check.getBoolean("belowStandard"));

        JsonObject open = PrStandardBuild.check(pr().put("buildState", "pending").put("status", "Active"));

        assertEquals("pending", PrViews.state(open), "an open PR's build is still Pending");

        // merged without the standard, though no check failed
        JsonObject team = PrStandard.team(List.of("a"), List.of(merged), null, null, RULES);

        assertEquals(new JsonArray().add("1"), team.getJsonArray("belowStandard"));
        assertEquals(1.0, PrStandard.score(merged, RULES), 1e-9, "N/A is left out of the score");
    }

    @Test
    void onlyJudgedBuildsCountAsCleanBuilds()
    {
        JsonObject infra = pr().put("id", "2").put("buildState", "failed").put("build", failed("infra", null, new JsonArray()));

        JsonObject own = pr().put("id", "3").put("buildState", "failed").put("build", failed("test", null, new JsonArray()));

        JsonObject stats = PrStandard.person("a", List.of(pr(), infra, own), null, null, RULES);

        assertEquals(new JsonObject().put("judged", 2).put("clean", 1), stats.getJsonObject("builds"));
        assertFalse(stats.getJsonObject("builds").containsKey("na"));
    }

    // ------------------------------------------------------------------ helpers

    private static JsonObject build(JsonObject run)
    {
        return PrStandardBuild.check(pr().put("buildState", "failed").put("build", run));
    }

    private static JsonObject failed(String category, String decision, JsonArray tests)
    {
        JsonObject run = new JsonObject().put("externalId", "tfs|1").put("category", category).put("failedTests", tests)
                .put("testsTruncated", false).put("timeout", false);

        return decision == null ? run : run.put("dispute", new JsonObject().put("state", decision));
    }

    private static JsonObject pr()
    {
        return new JsonObject().put("id", "1").put("authorId", "a").put("status", "Completed").put("tool", "TFS")
                .put("repo", "repo-a").put("title", "Product 10.0.3 | ABC-123 | Search | Export times out")
                .put("workItemKey", "ABC-123").put("openedAt", "2026-11-10").put("linesChanged", 120).put("filesChanged", 4)
                .put("buildState", "passed").put("isDraft", false).put("sizeApproximate", false)
                .put("descriptionHeadings", new JsonArray()).put("reviews", new JsonArray());
    }

    /** The build check of a row, as {@link PrStandard#checks} has it. */
    private static final class PrStandardBuild
    {
        static JsonObject check(JsonObject pr)
        {
            return PrStandard.checks(pr, RULES).stream().map(c -> (JsonObject) c)
                    .filter(c -> "build".equals(c.getString("k"))).findFirst().orElseThrow();
        }
    }
}
