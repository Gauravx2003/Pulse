package com.pulse.modules.pull_requests;

import com.pulse.calc.work.PrStandard;
import com.pulse.modules.action_center.ActionItems;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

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
}
