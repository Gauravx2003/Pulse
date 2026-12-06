package com.pulse.modules.pull_requests;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * Task 3.6 of tfs-build-attribution-and-pr-cleanup: the release filter of the PR list in {@link PullRequestService},
 * by pill (spec work/pull-requests "Release pill").
 */
class PullRequestReleaseTest
{
    private static final JsonObject VIEW = new JsonObject().put("prs", new JsonArray()
            .add(row("1", "10.0.3", "master"))
            .add(row("2", null, "dev"))
            .add(row("3", "10.0.3", "dev"))
            .add(row("4", "8.2.10", "master"))
            .add(row("5", null, null)));

    @Test
    void thePillIsTheReleaseElseTheTargetBranch()
    {
        assertEquals("10.0.3", PullRequestService.pill(row("1", "10.0.3", "master")));
        assertEquals("dev", PullRequestService.pill(row("2", null, "dev")));
        assertEquals(new JsonArray().add("10.0.3").add("8.2.10").add("dev"), PullRequestService.releases(VIEW.getJsonArray("prs")));
    }

    @Test
    void filteringKeepsThePrsOfThatPill()
    {
        assertEquals(new JsonArray().add("1").add("3"), ids(PullRequestService.byRelease(VIEW, "10.0.3")));
        assertEquals(new JsonArray().add("2"), ids(PullRequestService.byRelease(VIEW, " dev ")), "the branch fallback");
        assertEquals(new JsonArray(), ids(PullRequestService.byRelease(VIEW, "9.9.9")));
        assertSame(VIEW, PullRequestService.byRelease(VIEW, null), "no filter");
        assertSame(VIEW, PullRequestService.byRelease(VIEW, ""), "no filter");
    }

    private static JsonArray ids(JsonObject view)
    {
        JsonArray out = new JsonArray();

        view.getJsonArray("prs").forEach(pr -> out.add(((JsonObject) pr).getString("id")));

        return out;
    }

    private static JsonObject row(String id, String release, String target)
    {
        return new JsonObject().put("id", id).put("release", release).put("targetBranch", target);
    }
}
