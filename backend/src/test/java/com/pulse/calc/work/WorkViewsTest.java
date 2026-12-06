package com.pulse.calc.work;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * {@link WorkViews#dailyLoad}: past days carry the part of their hours read from work intervals (concurrent
 * issues summed) and their utilization % as the heatmap reads it ({@link TeamViews#dayUtilization}).
 */
class WorkViewsTest
{

    private static final List<LocalDate> DAYS = List.of(
            LocalDate.parse("2026-11-23"), LocalDate.parse("2026-11-24"), LocalDate.parse("2026-11-25"),
            LocalDate.parse("2026-11-26"), LocalDate.parse("2026-11-27"));

    private static final LocalDate TODAY = LocalDate.parse("2026-11-26");

    private static final JsonObject RULES = new JsonObject().put("focus", 6.0).put("dayHours", 8.0);

    @Test
    void pastDaysCarryTheIssuesBehindThemAndTheHeatmapReadsThemBack()
    {
        JsonArray days = new JsonArray()
                .add(new JsonObject().put("date", "2026-12-01").put("kind", "logged").put("hours", 6.0))
                .add(new JsonObject().put("date", "2026-12-02").put("kind", "logged").put("hours", 0.0))
                .add(new JsonObject().put("date", "2026-12-03").put("kind", "planned").put("hours", 4.0));

        JsonArray lines = new JsonArray().add(new JsonObject().put("key", "A-1").put("issueId", "i1").put("hoursCounted", 6.0));

        WorkViews.withIssues(days, new JsonObject().put("2026-12-01", lines));

        assertEquals(lines, days.getJsonObject(0).getJsonArray("issues"));
        assertEquals(new JsonArray(), days.getJsonObject(1).getJsonArray("issues"), "a past day with no issue hours lists none");
        assertNull(days.getJsonObject(2).getValue("issues"), "a forecast day has no issues behind it");

        JsonObject back = WorkViews.issuesByDay(days);

        assertEquals(Set.of("2026-12-01", "2026-12-02"), back.fieldNames());
        assertEquals(lines, back.getJsonArray("2026-12-01"));
    }

    @Test
    void pastDaysCarryTheirIntervalLoadAndUtilization()
    {
        // 23rd: two issues in progress all day; 24th: 3 h worklogs + one issue half a day; 25th: worklogs only
        Map<String, Double> hours = Map.of("2026-11-23", 16.0, "2026-11-24", 7.0, "2026-11-25", 6.0, "2026-11-26", 8.0);

        JsonObject load = new JsonObject().put("2026-11-23", 16.0).put("2026-11-24", 4.0).put("2026-11-26", 8.0);

        JsonArray days = WorkViews.dailyLoad(DAYS, TODAY, hours, load, 12, 2, day -> true, Set.of(), Set.of(), RULES);

        assertEquals(16.0, days.getJsonObject(0).getDouble("intervalHours"), "two issues in progress all day");
        assertEquals(16.0, days.getJsonObject(0).getDouble("hours"), "hours logged are the load");
        assertEquals(200, days.getJsonObject(0).getInteger("util"), "16 h / 8 h");
        assertEquals(4.0, days.getJsonObject(1).getDouble("intervalHours"), "a mixed day keeps only its interval part");
        assertEquals(100, days.getJsonObject(1).getInteger("util"), "3 h / 6 h focus + 4 h / 8 h");
        assertFalse(days.getJsonObject(2).containsKey("intervalHours"), "a worklog-only day has none");
        assertEquals(100, days.getJsonObject(2).getInteger("util"), "6 h / 6 h focus");
        assertFalse(days.getJsonObject(3).containsKey("intervalHours"), "from today the day is planned, not logged");
        assertFalse(days.getJsonObject(3).containsKey("util"));
        assertEquals(6.0, days.getJsonObject(3).getDouble("hours"), "remaining 12 h over a capacity of 2 days");
    }

    @Test
    void leaveDaysAndMissingIntervalsCarryNone()
    {
        JsonObject load = new JsonObject().put("2026-11-23", 8.0);

        JsonArray onLeave = WorkViews.dailyLoad(DAYS, TODAY, Map.of("2026-11-23", 8.0), load, 0, 2, day -> true,
                Set.of("2026-11-23"), Set.of(), RULES);

        assertNull(onLeave.getJsonObject(0).getValue("hours"));
        assertFalse(onLeave.getJsonObject(0).containsKey("intervalHours"));
        assertFalse(onLeave.getJsonObject(0).containsKey("util"));

        JsonArray none = WorkViews.dailyLoad(DAYS, TODAY, Map.of("2026-11-23", 8.0), null, 0, 2, day -> true, Set.of(), Set.of(), RULES);

        assertFalse(none.getJsonObject(0).containsKey("intervalHours"));
        assertEquals(8.0, none.getJsonObject(0).getDouble("hours"));
    }
}
