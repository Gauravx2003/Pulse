package com.pulse.calc.work;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Discipline rule a from the Jira history: the working days of the 4-week window with an In Progress ticket, and
 * whether the person updated that day.
 */
class DailyUpdatesTest
{
    /** Monday 28 Sep 2026: the window is Mon 31 Aug to Sun 27 Sep. */
    private static final LocalDate TODAY = LocalDate.parse("2026-09-28");

    private static final Instant NOW = Instant.parse("2026-09-28T06:00:00Z");

    private static final Predicate<LocalDate> WEEKDAYS = d -> d.getDayOfWeek().getValue() <= 5;

    private static JsonObject stint(String phase, String from, String to)
    {
        return new JsonObject().put("status", phase).put("phase", phase).put("startsAt", from).put("endsAt", to);
    }

    private static JsonObject issue(JsonObject... stints)
    {
        return new JsonObject().put("status", "In Progress").put("stints", new JsonArray(List.of((Object[]) stints)));
    }

    private static List<String> dayKeys(JsonArray days)
    {
        return days.stream().map(d -> ((JsonArray) d).getString(0)).toList();
    }

    @Test
    void theDenominatorIsTheWorkingDaysWithAnInProgressTicket()
    {
        // In Progress Tue 1 Sep 10:00 IST to Thu 3 Sep, then In Review: three active days, Review waits on others
        JsonObject one = issue(stint("dev", "2026-09-01T04:30:00Z", "2026-09-03T08:00:00Z"),
                stint("review", "2026-09-03T08:00:00Z", null));

        JsonArray days = DailyUpdates.days(List.of(one), Set.of(LocalDate.parse("2026-09-02")), WEEKDAYS, TODAY, NOW);

        assertEquals(List.of("2026-09-01", "2026-09-02", "2026-09-03"), dayKeys(days));
        assertEquals(new JsonArray().add("2026-09-02").add(true), days.getJsonArray(1));
        assertEquals(new JsonArray().add("2026-09-01").add(false), days.getJsonArray(0));
    }

    @Test
    void leaveHolidaysVisitsAndWeekendsAreLeftOut()
    {
        // In Progress the whole window; Fri 4 Sep is leave
        JsonObject open = issue(stint("dev", "2026-08-20T04:30:00Z", null));

        Predicate<LocalDate> working = WEEKDAYS.and(d -> !d.equals(LocalDate.parse("2026-09-04")));

        JsonArray days = DailyUpdates.days(List.of(open), Set.of(), working, TODAY, NOW);

        assertEquals(19, days.size(), days.encode());
        assertEquals("2026-08-31", days.getJsonArray(0).getString(0));
        assertEquals("2026-09-25", days.getJsonArray(days.size() - 1).getString(0));
        assertTrue(dayKeys(days).stream().noneMatch("2026-09-04"::equals));
    }

    @Test
    void todayIsLeftOutAndAnOpenStintRunsToNow()
    {
        JsonObject open = issue(stint("dev", "2026-09-24T04:30:00Z", null));

        JsonArray days = DailyUpdates.days(List.of(open), Set.of(TODAY), WEEKDAYS, TODAY, NOW);

        assertEquals(List.of("2026-09-24", "2026-09-25"), dayKeys(days));
    }

    @Test
    void daysFollowTheCompanyTimeZone()
    {
        // 21:00 UTC on 7 Sep is 02:30 IST on 8 Sep: the stint starts on Tuesday, not Monday
        JsonObject late = issue(stint("dev", "2026-09-07T21:00:00Z", "2026-09-08T10:00:00Z"));

        assertEquals(List.of("2026-09-08"), dayKeys(DailyUpdates.days(List.of(late), Set.of(), WEEKDAYS, TODAY, NOW)));
    }

    @Test
    void withoutStatusHistoryAnInProgressIssueCountsFromItsStart()
    {
        JsonObject noHistory = new JsonObject().put("status", "In Progress").put("startedOn", "2026-09-23").put("stints", new JsonArray());

        JsonObject toDo = new JsonObject().put("status", "To Do").put("startedOn", "2026-09-01").put("stints", new JsonArray());

        assertEquals(List.of("2026-09-23", "2026-09-24", "2026-09-25"),
                dayKeys(DailyUpdates.days(List.of(noHistory, toDo), Set.of(), WEEKDAYS, TODAY, NOW)));
    }
}
