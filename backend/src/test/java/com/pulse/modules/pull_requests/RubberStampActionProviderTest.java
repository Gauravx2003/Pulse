package com.pulse.modules.pull_requests;

import com.pulse.calc.work.PrStandard;
import com.pulse.modules.action_center.ActionItems;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Task 6.4 (change tfs-live-connector, design.md decision 8; spec work/pull-requests "Minimum sample"): the
 * rubber-stamp Action center item counts only reviewers whose reviews given reach {@code prMinSample}.
 */
class RubberStampActionProviderTest
{
    /** A {@code work.prStats} value with {@code stamps} rubber-stamps over {@code given} reviews (minimum 10). */
    private static JsonObject stats(int stamps, int given)
    {
        return new JsonObject()
                .put("stamps", stamps)
                .put("stampSample", new JsonObject()
                        .put("state", given < 10 ? PrStandard.INSUFFICIENT : "ok")
                        .put("count", given)
                        .put("min", 10)
                        .put("unit", "reviews"));
    }

    @Test
    void onlyTheReviewerOverTheMinimumCounts()
    {
        // Person A gave 4 reviews (under 10) with 3 stamps; Person B gave 12 with 2: only Person B's 2 count.
        List<JsonObject> items = RubberStampActionProvider.items(List.of(stats(3, 4), stats(2, 12)));

        assertEquals(1, items.size());

        JsonObject item = items.get(0);

        assertEquals(RubberStampActionProvider.KEY, item.getString("key"));
        assertEquals(ActionItems.LOW, item.getString("priority"));
        assertEquals("2 rubber-stamp approvals this sprint (big PRs, no comments)", item.getString("text"));
    }

    @Test
    void aReviewerExactlyAtTheMinimumCounts()
    {
        List<JsonObject> items = RubberStampActionProvider.items(List.of(stats(1, 10)));

        assertEquals(1, items.size());
        assertEquals("1 rubber-stamp approval this sprint (big PRs, no comments)", items.get(0).getString("text"));
    }

    @Test
    void stampsOnlyUnderTheMinimumMakeNoItem()
    {
        assertTrue(RubberStampActionProvider.items(List.of(stats(5, 3), stats(0, 20))).isEmpty());
    }

    @Test
    void aMissingValueOrSampleIsTolerated()
    {
        // A failed calc gives null; a value without stampSample (minimum off) counts as before.
        List<JsonObject> items = RubberStampActionProvider.items(Arrays.asList(null, new JsonObject().put("stamps", 2)));

        assertEquals(1, items.size());
        assertEquals("2 rubber-stamp approvals this sprint (big PRs, no comments)", items.get(0).getString("text"));
    }

    /**
     * Change tfs-build-attribution-and-pr-cleanup, task 5.2 (spec insight/action-center "Rubber-stamp with review
     * signals off"): the item reads {@code work.prStats}, which leaves out the reviews of repos whose review signals
     * are off, so a 500-line approval without comments raises no item there and the item as today where they are on.
     */
    @Test
    void theItemIsGatedOnTheRepoReviewSignals()
    {
        JsonObject pr = new JsonObject().put("id", "pr-1").put("number", "!301").put("title", "PROJ-1 Big change").put("repo", "core")
                .put("tool", "tfs").put("status", "Completed").put("authorId", "p-a").put("openedAt", "2026-11-10")
                .put("linesChanged", 500).put("filesChanged", 12).put("isDraft", false)
                .put("reviews", new io.vertx.core.json.JsonArray().add(new JsonObject().put("reviewerId", "p-b")
                        .put("vote", "Approved").put("comments", new io.vertx.core.json.JsonArray())));

        LocalDate from = LocalDate.parse("2026-11-01");

        LocalDate to = LocalDate.parse("2026-11-30");

        JsonObject off = PrStandard.person("p-b", List.of(pr), from, to, new JsonObject(), Set.of("core"));

        assertTrue(RubberStampActionProvider.items(List.of(off)).isEmpty(), "signals off for the repo: no item");

        JsonObject on = PrStandard.person("p-b", List.of(pr), from, to, new JsonObject(), Set.of());

        List<JsonObject> items = RubberStampActionProvider.items(List.of(on));

        assertEquals(1, items.size(), "signals on: the item as today");
        assertEquals("1 rubber-stamp approval this sprint (big PRs, no comments)", items.get(0).getString("text"));
    }
}
