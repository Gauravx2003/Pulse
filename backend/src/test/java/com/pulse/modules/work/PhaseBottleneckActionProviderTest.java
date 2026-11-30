package com.pulse.modules.work;

import com.pulse.calc.work.PhaseDwell;
import com.pulse.modules.action_center.ActionItems;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Task 4.1 (change phase-dwell-time-tracker, design.md decision 9; spec insight/action-center "Phase bottleneck
 * triggers"): the items {@link PhaseBottleneckActionProvider} builds from one person's {@code work.openIssues} value.
 */
class PhaseBottleneckActionProviderTest
{
    private static final JsonObject PERSON_A = new JsonObject().put("id", "p-a").put("name", "Person A");

    private static final JsonObject PERSON_B = new JsonObject().put("id", "p-b").put("name", "Person B");

    /** An open issue whose {@code phase.bottleneck} is {@code bottleneck} (null for none). */
    private static JsonObject issue(String key, JsonObject bottleneck, boolean dormant)
    {
        return new JsonObject()
                .put("key", key)
                .put("dormant", dormant)
                .put("phase", new JsonObject().put("hasHistory", true).put("bottleneck", bottleneck));
    }

    private static JsonObject wait(String flag, double days, String severity)
    {
        return new JsonObject().put("flag", flag).put("days", days).put("threshold", 2).put("severity", severity);
    }

    private static JsonObject open(JsonObject... issues)
    {
        return new JsonObject().put("issues", new JsonArray(List.of((Object[]) issues)));
    }

    @Test
    void aReviewWaitIsAMediumItemWithOpenAndNudge()
    {
        List<JsonObject> items = PhaseBottleneckActionProvider.items(PERSON_A,
                open(issue("PROJ-12", wait(PhaseDwell.REVIEW_WAIT, 3.0, "Medium"), false)), true);

        assertEquals(1, items.size());

        JsonObject item = items.get(0);

        assertEquals("work.phase-wait:PROJ-12", item.getString("key"));
        assertEquals(ActionItems.MEDIUM, item.getString("priority"));
        assertEquals("Person A", item.getString("personName"));
        assertEquals("PROJ-12 waiting in review · 3.0 working days", item.getString("text"));
        assertEquals("Open", item.getString("button"));
        assertEquals(new JsonObject().put("module", "work-items").put("personId", "p-a").put("id", "PROJ-12"),
                item.getJsonObject("target"));

        JsonArray actions = item.getJsonArray("actions");

        assertEquals(1, actions.size());
        assertEquals(new JsonObject().put("id", "nudge").put("label", "Nudge").put("issue", "PROJ-12"), actions.getJsonObject(0));
    }

    @Test
    void aLongQaWaitIsHigh()
    {
        List<JsonObject> items = PhaseBottleneckActionProvider.items(PERSON_B,
                open(issue("PROJ-14", wait(PhaseDwell.QA_WAIT, 4.5, "High"), false)), true);

        assertEquals(1, items.size());
        assertEquals(ActionItems.HIGH, items.get(0).getString("priority"));
        assertEquals("PROJ-14 waiting in QA · 4.5 working days", items.get(0).getString("text"));
        assertEquals("p-b", items.get(0).getString("personId"));
    }

    @Test
    void withNudgesOffTheItemOffersOpenOnly()
    {
        JsonObject item = PhaseBottleneckActionProvider.items(PERSON_A,
                open(issue("PROJ-12", wait(PhaseDwell.REVIEW_WAIT, 3.0, "Medium"), false)), false).get(0);

        assertEquals("Open", item.getString("button"));
        assertFalse(item.containsKey("actions"));
    }

    @Test
    void issuesWithoutABottleneckOrDormantRaiseNothing()
    {
        JsonObject noPhase = new JsonObject().put("key", "PROJ-15").put("dormant", false);

        List<JsonObject> items = PhaseBottleneckActionProvider.items(PERSON_A, open(
                issue("PROJ-13", null, false),
                noPhase,
                issue("PROJ-16", wait(PhaseDwell.REVIEW_WAIT, 5.0, "High"), true)), true);

        assertTrue(items.isEmpty());
    }

    /**
     * Read through the calc cache, a null {@code bottleneck} (and a null {@code phase}) comes back as the
     * not-applicable marker: such issues raise nothing (seed In Review issues have no review stint).
     */
    @Test
    void theNotApplicableMarkerIsNoBottleneck()
    {
        JsonObject marker = new JsonObject().put("notApplicable", true);

        JsonObject noBottleneck = new JsonObject().put("key", "PROJ-18").put("dormant", false)
                .put("phase", new JsonObject().put("hasHistory", true).put("current", marker.copy()).put("bottleneck", marker.copy()));

        JsonObject noPhase = new JsonObject().put("key", "PROJ-19").put("dormant", false).put("phase", marker.copy());

        assertTrue(PhaseBottleneckActionProvider.items(PERSON_A, open(noBottleneck, noPhase), true).isEmpty());
    }

    @Test
    void eachFlaggedIssueIsItsOwnItem()
    {
        List<JsonObject> items = PhaseBottleneckActionProvider.items(PERSON_A, open(
                issue("PROJ-12", wait(PhaseDwell.REVIEW_WAIT, 3.0, "Medium"), false),
                issue("PROJ-17", wait(PhaseDwell.QA_WAIT, 2.5, "Medium"), false)), true);

        assertEquals(List.of("work.phase-wait:PROJ-12", "work.phase-wait:PROJ-17"),
                items.stream().map(i -> i.getString("key")).toList());
    }
}
