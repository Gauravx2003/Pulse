package com.pulse.modules.work;

import com.pulse.calc.work.BuildHealth;
import com.pulse.modules.action_center.ActionItems;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Change tfs-build-attribution-and-pr-cleanup, task 5.1 (design.md decision 8, spec insight/action-center): the four
 * build health triggers, their thresholds and keys, and items clearing once their condition ends. Breaks go through
 * {@link BuildHealth#breaks}, so the item counts exactly what the build check and Build health count.
 */
class BuildHealthActionProviderTest
{
    private static final JsonObject REPORT = new JsonObject().put("id", "p-a").put("name", "Person A");

    @Test
    void anOpenDisputeIsAMediumItemThatOpensThePrAtItsBuild()
    {
        JsonArray disputes = new JsonArray().add(new JsonObject().put("build", "tfs|9001").put("prId", "pr-1")
                .put("number", "!301").put("title", "PROJ-1 Fix totals").put("authorId", "p-a").put("authorName", "Person A"));

        List<JsonObject> items = items(disputes, List.of(), new JsonArray(), new JsonArray(), false);

        assertEquals(1, items.size());

        JsonObject item = items.get(0);

        assertEquals("work.build-dispute:tfs|9001", item.getString("key"));
        assertEquals(ActionItems.MEDIUM, item.getString("priority"));
        assertEquals("build", item.getJsonObject("target").getString("section"));
        assertEquals("pr-1", item.getJsonObject("target").getString("prId"));
        assertEquals("Build health", item.getString("source"));

        assertTrue(items(new JsonArray(), List.of(), new JsonArray(), new JsonArray(), true).isEmpty(),
                "a decision closes the dispute, and the item clears");
    }

    @Test
    void threeCountedBreaksInTheWindowRaiseALowItemAndTwoDoNot()
    {
        assertTrue(items(new JsonArray(), List.of(REPORT), breaks("test", "build_script"), new JsonArray(), false).isEmpty());

        List<JsonObject> items = items(new JsonArray(), List.of(REPORT), breaks("test", "build_script", "test"), new JsonArray(), false);

        assertEquals(1, items.size());
        assertEquals("work.build-breaks:p-a", items.get(0).getString("key"));
        assertEquals(ActionItems.LOW, items.get(0).getString("priority"));
        assertEquals("3 own PR build breaks in the last 14 days", items.get(0).getString("text"));
    }

    @Test
    void timeoutsAndRemovedBreaksRaiseNothing()
    {
        assertTrue(items(new JsonArray(), List.of(REPORT), breaks("infra", "infra", "infra", "infra"), new JsonArray(), false).isEmpty(),
                "4 agent timeouts are not own breaks");

        JsonArray two = breaks("test", "test", "removed");

        assertTrue(items(new JsonArray(), List.of(REPORT), two, new JsonArray(), false).isEmpty(), "a removed break does not count");
    }

    @Test
    void aBreakOfSomeoneNotAReportRaisesNothing()
    {
        JsonObject other = new JsonObject().put("id", "p-b").put("name", "Person B");

        assertTrue(items(new JsonArray(), List.of(other), breaks("test", "test", "test"), new JsonArray(), false).isEmpty());
    }

    @Test
    void threeRedRunsRaiseANightlyItemWithNoPersonForAllViewOnly()
    {
        JsonArray two = new JsonArray().add(nightly(2, "Suite.A"));

        assertTrue(items(new JsonArray(), List.of(), new JsonArray(), two, true).isEmpty(), "2 red runs raise nothing");

        JsonArray three = new JsonArray().add(nightly(3, "Suite.A"));

        List<JsonObject> items = items(new JsonArray(), List.of(), new JsonArray(), three, true);

        assertEquals(1, items.size());
        assertEquals("work.nightly:def-n:master", items.get(0).getString("key"));
        assertEquals(ActionItems.MEDIUM, items.get(0).getString("priority"));
        assertNull(items.get(0).getValue("personId"));
        assertEquals(ActionItems.TEAM, items.get(0).getString("personName"));

        assertTrue(items(new JsonArray(), List.of(), new JsonArray(), three, false).isEmpty(), "a Manager without all.view sees none");
        assertTrue(items(new JsonArray(), List.of(), new JsonArray(), new JsonArray().add(nightly(3)), true).isEmpty(),
                "no failing test, no item");
        assertTrue(items(new JsonArray(), List.of(), new JsonArray(), new JsonArray().add(nightly(0)), true).isEmpty(),
                "a green run ends the streak and clears the item");
    }

    @Test
    void anUnreadableTestScopeIsALowAdminItem()
    {
        List<JsonObject> items = BuildHealthActionProvider.items(new JsonArray(), List.of(), new JsonObject(),
                new JsonArray().add(new JsonObject().put("tool", "tfs")), false);

        assertEquals(1, items.size());
        assertEquals("work.build-tests-scope:tfs", items.get(0).getString("key"));
        assertEquals(ActionItems.LOW, items.get(0).getString("priority"));
        assertEquals("integrations", items.get(0).getJsonObject("target").getString("module"));
        // task 6.5: every build item carries the source badge "Build health"
        assertEquals("Build health", items.get(0).getString("source"));
    }

    // ------------------------------------------------------------------ helpers

    private static List<JsonObject> items(JsonArray disputes, List<JsonObject> reports, JsonArray breaks, JsonArray nightly, boolean everyone)
    {
        return BuildHealthActionProvider.items(disputes, reports, new JsonObject().put("breaks", breaks).put("nightly", nightly),
                new JsonArray(), everyone);
    }

    /** {@link BuildHealth#breaks} rows of Person A's failed PR builds, one per category ({@code removed}: a removed test break). */
    private static JsonArray breaks(String... categories)
    {
        List<JsonObject> prs = new ArrayList<>();

        for (int i = 0; i < categories.length; i++)
        {
            boolean removed = "removed".equals(categories[i]);

            JsonObject build = new JsonObject().put("externalId", "tfs|" + i).put("category", removed ? "test" : categories[i])
                    .put("result", "failed").put("failedTests", new JsonArray())
                    .put("dispute", removed ? new JsonObject().put("state", "removed").put("removedAs", "flaky") : null);

            prs.add(new JsonObject().put("id", "pr-" + i).put("number", "!" + i).put("title", "PROJ-1 Change").put("repo", "core")
                    .put("tool", "tfs").put("status", "Completed").put("authorId", "p-a").put("authorName", "Person A")
                    .put("buildState", "failed").put("isDraft", false).put("build", build).put("reviews", new JsonArray()));
        }

        return new JsonArray(new ArrayList<>(BuildHealth.breaks(prs, new JsonObject())));
    }

    private static JsonObject nightly(int redStreak, String... failing)
    {
        return new JsonObject().put("definitionId", "def-n").put("definitionName", "Nightly").put("branch", "master")
                .put("redStreak", redStreak).put("failing", new JsonArray(List.of((Object[]) failing)));
    }
}
