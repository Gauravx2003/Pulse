package com.pulse.calc.work;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.Test;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.List;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** The Jira culture parameters' pure parts (change culture-values-real-stack, task 3.1), on small fixtures. */
class JiraCultureTest
{
    private static final Predicate<LocalDate> WEEKDAYS = d -> d.getDayOfWeek() != DayOfWeek.SATURDAY
            && d.getDayOfWeek() != DayOfWeek.SUNDAY;

    @Test
    void carryOverIsPerSprint()
    {
        assertEquals(1.3, JiraCulture.perSprint(4, 3));

        assertEquals(0.0, JiraCulture.perSprint(0, 3));

        assertNull(JiraCulture.perSprint(0, 0), "no finished sprint: no data");
    }

    @Test
    void staleShareLeavesWaitingAndQaOutOfOpenWork()
    {
        // 5 open, 2 of them in QA or Waiting, 1 stale: 1 of 3
        assertEquals(33, JiraCulture.staleShare(1, 5, 2));

        assertEquals(0, JiraCulture.staleShare(0, 2, 2), "everything waits on others: nothing to be stale");

        assertEquals(0, JiraCulture.staleShare(0, 0, 0));
    }

    @Test
    void blockerDaysIsTheMedianOfIssuesThatWereBlocked()
    {
        List<JsonObject> dwells = List.of(dwell(1.0), dwell(3.5), dwell(0), new JsonObject(), dwell(2.0));

        assertEquals(2.0, JiraCulture.blockerDays(dwells), "the issue never blocked is left out");

        assertNull(JiraCulture.blockerDays(List.of(dwell(0), new JsonObject())), "nothing blocked: no data");
    }

    @Test
    void crossComponentWorkCountsDoneIssuesOutsideTheMainComponent()
    {
        List<JsonObject> done = List.of(issue("2026-08-10", "Alarms"), issue("2026-09-02", "Alarms"),
                issue("2026-09-10", "Reports"), issue("2026-09-12", "Reports", "Alarms"), issue("2026-09-15"),
                issue("2026-06-01", "Reports"));

        assertEquals("Alarms", JiraCulture.mainComponent(done));

        // the quarter: Reports on 10 Sep counts; with Alarms on it, 12 Sep does not; no component, 15 Sep does not
        assertEquals(1, JiraCulture.crossComponent(done, "Alarms", LocalDate.parse("2026-07-01"),
                LocalDate.parse("2026-09-30")));

        assertNull(JiraCulture.mainComponent(List.of(issue("2026-09-01"))));

        assertEquals(0, JiraCulture.crossComponent(done, null, LocalDate.parse("2026-07-01"), LocalDate.parse("2026-09-30")));

        assertEquals("Alarms", JiraCulture.mainComponent(List.of(issue("2026-09-01", "Reports"), issue("2026-09-02", "Alarms"))),
                "a tie goes to the first name");
    }

    @Test
    void aCycleEndsAtTheFirstMoveIntoQa()
    {
        JsonObject toQa = new JsonObject().put("id", "a").put("status", "Done").put("startedOn", "2026-09-07")
                .put("resolvedOn", "2026-09-18");

        JsonObject straight = new JsonObject().put("id", "b").put("status", "Done").put("startedOn", "2026-09-07")
                .put("resolvedOn", "2026-09-09");

        JsonObject open = new JsonObject().put("id", "c").put("status", "In Progress").put("startedOn", "2026-09-07");

        // a: Mon 7 to Wed 9 (QA) = 3 working days, not to Fri 18; b: Mon 7 to Wed 9 = 3
        JsonArray cycles = JiraCulture.cycles(List.of(toQa, straight, open), new JsonObject().put("a", "2026-09-09"), WEEKDAYS);

        assertEquals(new JsonArray().add(3).add(3), cycles);
    }

    @Test
    void effortAccuracyUsesWorkIntervalsWhenNoTimeIsLogged()
    {
        JsonObject logged = new JsonObject().put("status", "Done").put("estimateHours", 10).put("spentHours", 12);

        JsonObject intervals = new JsonObject().put("status", "Done").put("estimateHours", 10).put("spentHours", 0)
                .put("intervalHours", 13);

        JsonObject unestimated = new JsonObject().put("status", "Done").put("spentHours", 40);

        assertEquals(125, JiraCulture.effortAccuracy(List.of(logged, intervals, unestimated)));

        assertNull(JiraCulture.effortAccuracy(List.of(unestimated)), "no estimate: no data");
    }

    /** Change culture-data-coverage task 5.2: the End Time basis of Effort predictability. */
    @Test
    void endTimeShareCountsDoneIssuesFinishedByTheirFirstEndTime()
    {
        // a: resolved on the promised day; b: to QA a day early, resolved late; c: resolved a day late
        JsonObject onTime = done("a", "2026-09-10");
        JsonObject qaEarly = done("b", "2026-09-15");
        JsonObject late = done("c", "2026-09-11");

        // d has no End Time (Dev); e is not done
        JsonObject noEndTime = done("d", "2026-09-01");
        JsonObject open = new JsonObject().put("id", "e").put("status", "In Progress");

        JsonObject qaOn = new JsonObject().put("b", "2026-09-09");

        JsonObject firstEnd = new JsonObject().put("a", "2026-09-10").put("b", "2026-09-10").put("c", "2026-09-10")
                .put("e", "2026-09-10");

        JsonObject share = JiraCulture.endTimeShare(List.of(onTime, qaEarly, late, noEndTime, open), qaOn, firstEnd);

        assertEquals(new JsonObject().put("onTime", 2).put("of", 3), share, "d and e are left out");

        assertEquals(new JsonObject().put("onTime", 0).put("of", 0),
                JiraCulture.endTimeShare(List.of(noEndTime), qaOn, new JsonObject()), "no End Time: nothing to measure");
    }

    private static JsonObject done(String id, String resolvedOn)
    {
        return new JsonObject().put("id", id).put("status", "Done").put("resolvedOn", resolvedOn);
    }

    private static JsonObject dwell(double blockedDays)
    {
        return new JsonObject().put("phases", new JsonObject().put(PhaseDwell.BLOCKED,
                new JsonObject().put("hours", blockedDays * 8).put("days", blockedDays)));
    }

    private static JsonObject issue(String resolvedOn, String... components)
    {
        return new JsonObject().put("resolvedOn", resolvedOn).put("components", new JsonArray(List.of((Object[]) components)));
    }
}
