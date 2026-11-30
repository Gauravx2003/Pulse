package com.pulse.calc.work;

import com.pulse.calc.core.RuleCatalogue;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Task 3.1 (change phase-dwell-time-tracker): the Team card's {@link PhaseDwell#averages} and
 * {@link PhaseDwell#stalled} against the scenarios of spec work/team-utilization "Phase bottlenecks card", with the
 * default 10:00-18:00 window (a working day is 8 hours). People are Person A-D, keys {@code PROJ-*}.
 */
class PhaseBottlenecksTest
{

    private static final Map<String, String> NAMES = Map.of("a", "Person A", "b", "Person B", "c", "Person C", "d", "Person D");

    // ------------------------------------------------------------------ averages

    @Test
    void averages()
    {
        // 4 issues done in the period with Review times of 1, 2, 3 and 6 working days
        List<JsonObject> dwells = new ArrayList<>();

        for (double days : new double[] {1, 2, 3, 6})
        {
            dwells.add(done(8, days * 8, 0));
        }

        JsonObject averages = PhaseDwell.averages(dwells, rules());

        assertEquals(4, averages.getInteger("n"));
        assertEquals(3.0, averages.getJsonObject("phases").getJsonObject("review").getDouble("days"));
        assertEquals(24.0, averages.getJsonObject("phases").getJsonObject("review").getDouble("hours"));
        assertEquals(1.0, averages.getJsonObject("phases").getJsonObject("dev").getDouble("days"));
        assertEquals(0.0, averages.getJsonObject("phases").getJsonObject("qa").getDouble("days"));
        assertEquals(0.0, averages.getJsonObject("phases").getJsonObject("blocked").getDouble("days"));
    }

    @Test
    void noHistory()
    {
        // no issue done in the period has status history: nothing to average
        JsonObject none = new JsonObject().put("hasHistory", false).put("phases", new JsonObject()).putNull("current");

        JsonObject averages = PhaseDwell.averages(List.of(none, none), rules());

        assertEquals(0, averages.getInteger("n"));
        assertTrue(averages.getJsonObject("phases").isEmpty());

        // the stalled list is worked out on its own and still shown
        JsonObject stalled = PhaseDwell.stalled(List.of(stalledIssue("PROJ-1", "a", "review", 3.0)), NAMES);

        assertEquals(1, stalled.getInteger("total"));
    }

    @Test
    void aDoneIssueWhoseHistoryStopsInAPhaseIsNotAveraged()
    {
        // a seed issue: only "Status → In Progress", so its Dev stint would run on to now
        JsonObject seed = done(8, 0, 0).put("current", new JsonObject().put("phase", "dev").put("hours", 400.0).put("days", 50.0));

        JsonObject averages = PhaseDwell.averages(List.of(seed, done(16, 8, 0)), rules());

        assertEquals(1, averages.getInteger("n"));
        assertEquals(2.0, averages.getJsonObject("phases").getJsonObject("dev").getDouble("days"));
    }

    // ------------------------------------------------------------------ stalled

    @Test
    void stalledList()
    {
        // 7 open issues flagged Review wait or QA wait, plus one not flagged
        List<JsonObject> open = new ArrayList<>(List.of(
                stalledIssue("PROJ-1", "a", "review", 2.5),
                stalledIssue("PROJ-2", "b", "qa", 6.0),
                stalledIssue("PROJ-3", "c", "review", 3.0),
                stalledIssue("PROJ-4", "d", "qa", 2.1),
                stalledIssue("PROJ-5", "a", "review", 4.0),
                stalledIssue("PROJ-6", "b", "qa", 5.0),
                stalledIssue("PROJ-7", "c", "review", 2.2)));

        open.add(new JsonObject().put("key", "PROJ-8").put("assigneeId", "d")
                .put("phase", new JsonObject().put("current", new JsonObject().put("phase", "review").put("hours", 80.0))
                        .putNull("bottleneck")));

        JsonObject stalled = PhaseDwell.stalled(open, NAMES);

        assertEquals(7, stalled.getInteger("total"), "the card reads \"+2 more\"");

        JsonArray items = stalled.getJsonArray("items");

        assertEquals(5, items.size());

        List<String> keys = new ArrayList<>();

        items.forEach(i -> keys.add(((JsonObject) i).getString("key")));

        assertEquals(List.of("PROJ-2", "PROJ-6", "PROJ-5", "PROJ-3", "PROJ-1"), keys, "longest current wait first");

        JsonObject first = items.getJsonObject(0);

        assertEquals("Person B", first.getString("assignee"));
        assertEquals("qa", first.getString("phase"));
        assertEquals("QA wait", first.getString("flag"));
        assertEquals(6.0, first.getDouble("days"));
        assertEquals("High", first.getString("severity"));
    }

    // ------------------------------------------------------------------ helpers

    private static JsonObject rules()
    {
        return RuleCatalogue.defaults();
    }

    /** A Done issue with a complete history: its last stint is Done, so {@code current} is null. */
    private static JsonObject done(double devHours, double reviewHours, double qaHours)
    {
        return new JsonObject()
                .put("hasHistory", true)
                .put("phases", new JsonObject()
                        .put("dev", amount(devHours))
                        .put("review", amount(reviewHours))
                        .put("qa", amount(qaHours))
                        .put("blocked", amount(0)))
                .putNull("current")
                .putNull("bottleneck");
    }

    private static JsonObject stalledIssue(String key, String assignee, String phase, double days)
    {
        String flag = "review".equals(phase) ? "Review wait" : "QA wait";

        return new JsonObject()
                .put("key", key)
                .put("summary", "Issue " + key)
                .put("assigneeId", assignee)
                .put("phase", new JsonObject()
                        .put("current", new JsonObject().put("phase", phase).put("hours", days * 8).put("days", days))
                        .put("bottleneck", new JsonObject().put("flag", flag).put("days", days).put("threshold", 2)
                                .put("severity", days > 4 ? "High" : "Medium")));
    }

    private static JsonObject amount(double hours)
    {
        return new JsonObject().put("hours", hours).put("days", hours / 8);
    }
}
