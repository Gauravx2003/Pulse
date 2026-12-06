package com.pulse.calc.work;

import com.pulse.calc.core.RuleCatalogue;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Task 3.3 of tfs-build-attribution-and-pr-cleanup (design.md decision 7, spec work/pull-requests "Review signals per
 * repo" and "Review signals off"): signals per repo in auto, on and off, and that a repo with signals off feeds no
 * comment mix and no rubber-stamp.
 */
class ReviewSignalsTest
{
    /** The shipped rules, without the minimum review sample so the gate is the only thing in play. */
    private static final JsonObject RULES = RuleCatalogue.defaults().put("prMinSample", 0);

    @Test
    void manyCommentsOnFewPrsKeepAutoOff()
    {
        // 82 PRs, 9 human comments on 2 of them
        List<JsonObject> prs = new ArrayList<>();

        for (int i = 0; i < 82; i++)
        {
            prs.add(repoRow("repo-a", i == 0 ? 5 : i == 1 ? 4 : 0));
        }

        JsonObject signal = only(PrStandard.reviewSignals(prs, RULES));

        assertEquals(new JsonObject().put("repo", "repo-a").put("on", false).put("humanComments", 9).put("prsWithComments", 2), signal);

        // a silent 350-line approval in that repo: no rubber-stamp, and no figure fed
        JsonObject pr = pr("1", "repo-a", 350).put("reviews", new JsonArray().add(review("r", "Approved")));

        JsonObject off = PrStandard.person("r", List.of(pr), null, null, RULES, PrStandard.signalsOff(new JsonArray().add(signal)));

        assertEquals(0, off.getInteger("stamps"));
        assertEquals(new JsonArray().add("1"), off.getJsonArray("rv"), "still a review given");

        JsonObject on = PrStandard.person("r", List.of(pr), null, null, RULES, Set.of());

        assertEquals(1, on.getInteger("stamps"), "the same approval with signals on");
    }

    @Test
    void fiveCommentedPrsTurnAutoOn()
    {
        List<JsonObject> prs = new ArrayList<>();

        for (int i = 0; i < 20; i++)
        {
            prs.add(repoRow("repo-a", i < 5 ? 1 : 0));
        }

        prs.add(repoRow("repo-a", 3).put("isDraft", true));

        JsonObject signal = only(PrStandard.reviewSignals(prs, RULES));

        assertTrue(signal.getBoolean("on"));
        assertEquals(5, signal.getInteger("prsWithComments"), "a draft is left out");

        assertFalse(only(PrStandard.reviewSignals(prs.subList(1, 20), RULES)).getBoolean("on"), "4 commented PRs");

        // as today: the minimum review sample still applies
        JsonObject sampled = PrStandard.person("r", List.of(pr("1", "repo-a", 350).put("reviews",
                new JsonArray().add(review("r", "Approved")))), null, null, RuleCatalogue.defaults(), Set.of());

        assertEquals(PrStandard.INSUFFICIENT, sampled.getJsonObject("stampSample").getString("state"));
    }

    @Test
    void onAndOffForceEveryRepo()
    {
        List<JsonObject> prs = List.of(repoRow("repo-a", 0), repoRow("repo-b", 9));

        for (Object item : PrStandard.reviewSignals(prs, RULES.copy().put("prReviewSignals", "on")))
        {
            assertTrue(((JsonObject) item).getBoolean("on"));
        }

        for (Object item : PrStandard.reviewSignals(prs, RULES.copy().put("prReviewSignals", "off")))
        {
            assertFalse(((JsonObject) item).getBoolean("on"));
        }
    }

    @Test
    void oneTeamViewWithOneRepoOnAndOneOff()
    {
        JsonObject commented = pr("1", "repo-on", 350).put("reviews", new JsonArray()
                .add(review("r", "Approved").put("comments", new JsonArray()
                        .add(new JsonObject().put("body", "issue: this leaks a connection on retry").put("isResolved", true)))));

        JsonObject silentOn = pr("2", "repo-on", 350).put("reviews", new JsonArray().add(review("r", "Approved")));

        JsonObject silentOff = pr("3", "repo-off", 350).put("reviews", new JsonArray().add(review("r", "Approved")
                .put("comments", new JsonArray().add(new JsonObject().put("body", "ok").put("isResolved", true)))));

        JsonObject silentOff2 = pr("4", "repo-off", 400).put("reviews", new JsonArray().add(review("r", "Approved")));

        JsonObject team = PrStandard.team(List.of("a", "r"), List.of(commented, silentOn, silentOff, silentOff2), null, null, RULES,
                Set.of("repo-off"));

        assertEquals(1, team.getInteger("stamps"), "only repo-on's silent approval");
        assertEquals(1, team.getInteger("comments"), "only repo-on's comment");
        assertEquals(new JsonObject().put(PrStandard.STANDARD, 1), team.getJsonObject("commentClasses"));

        JsonObject view = PrViews.person("r", List.of(commented, silentOff), RULES, Set.of("repo-off"), new JsonObject());

        assertEquals(1, view.getJsonObject("comments").getJsonArray("items").size());

        JsonObject reviewer = PrStandard.person("r", List.of(silentOff, silentOff2), null, null, RULES, Set.of("repo-off"));

        assertNull(reviewer.getValue("stdPct"), "no comment mix to feed Collaboration");
        assertEquals(0, reviewer.getInteger("stamps"));
    }

    // ------------------------------------------------------------------ helpers

    private static JsonObject only(JsonArray signals)
    {
        assertEquals(1, signals.size());

        return signals.getJsonObject(0);
    }

    private static JsonObject repoRow(String repo, int comments)
    {
        return new JsonObject().put("repo", repo).put("title", "x").put("isDraft", false).put("humanComments", comments);
    }

    private static JsonObject pr(String id, String repo, int lines)
    {
        return new JsonObject().put("id", id).put("authorId", "a").put("status", "Completed").put("tool", "TFS").put("repo", repo)
                .put("title", "Product 10.0.3 | ABC-123 | Search | Export times out").put("workItemKey", "ABC-123")
                .put("openedAt", "2026-11-10").put("linesChanged", lines).put("filesChanged", 4).put("buildState", "passed")
                .put("isDraft", false).put("sizeApproximate", false).put("descriptionHeadings", new JsonArray());
    }

    private static JsonObject review(String reviewer, String vote)
    {
        return new JsonObject().put("reviewerId", reviewer).put("vote", vote).put("comments", new JsonArray());
    }
}
