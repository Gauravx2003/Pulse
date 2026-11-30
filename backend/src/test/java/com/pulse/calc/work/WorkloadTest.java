package com.pulse.calc.work;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.Test;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.List;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Task 8.1: the workload rules of spec work/work-items and reference section 12 that the prototype has
 * no function for: the remaining-hours fallback chain, "no estimate", the drawer's date and time checks,
 * the reopen rate and staleness across a holiday.
 */
class WorkloadTest
{

    private static final JsonObject RULES = new JsonObject()
            .put("staleDays", 2).put("notStartedPct", 40).put("focus", 6)
            .put("under", 60).put("healthy", 85).put("over", 120).put("dayHours", 8);

    private static final LocalDate GANDHI_JAYANTI = LocalDate.parse("2026-10-02");

    /**
     * Weekdays except Gandhi Jayanti.
     */
    private static final Predicate<LocalDate> WORKING = day -> day.getDayOfWeek() != DayOfWeek.SATURDAY
            && day.getDayOfWeek() != DayOfWeek.SUNDAY && !day.equals(GANDHI_JAYANTI);

    @Test
    void remainingHoursFallBackFromJiraToOriginalMinusSpentToStoryPoints()
    {
        assertEquals(9, Workload.remainingHours(new JsonObject().put("remainingHours", 9).put("estimateHours", 16), 4), 1e-9);
        assertEquals(7, Workload.remainingHours(new JsonObject().put("estimateHours", 16).put("spentHours", 9), 4), 1e-9);
        assertEquals(0, Workload.remainingHours(new JsonObject().put("estimateHours", 8).put("spentHours", 12), 4), 1e-9);
        assertEquals(20, Workload.remainingHours(new JsonObject().put("storyPoints", 5), 4), 1e-9);
        assertEquals(0, Workload.remainingHours(new JsonObject(), 4), 1e-9);
    }

    @Test
    void noEstimateMeansNeitherAnEstimateNorStoryPoints()
    {
        assertTrue(Workload.noEstimate(new JsonObject()));
        assertTrue(Workload.noEstimate(new JsonObject().put("estimateHours", 0).put("storyPoints", 0)));
        assertFalse(Workload.noEstimate(new JsonObject().put("storyPoints", 3)));
        assertFalse(Workload.noEstimate(new JsonObject().put("estimateHours", 4)));
    }

    @Test
    void idleAcrossAHolidayIsNotStale()
    {
        // Last touched Thursday 1 Oct; Friday 2 Oct is a holiday, so on Monday 5 Oct only Monday counts.
        JsonObject issue = new JsonObject().put("key", "PLAT-1").put("status", "In Progress")
                .put("lastActivity", "2026-10-01T16:00").put("spentHours", 4).put("remainingHours", 4)
                .put("estimateHours", 8).put("startedOn", "2026-10-01");

        LocalDate monday = LocalDate.parse("2026-10-05");

        assertEquals(1, Workload.idleDays(LocalDate.parse("2026-10-01"), monday, WORKING));

        JsonArray flags = Workload.flags(issue, monday, RULES, 10, WORKING);

        assertFalse(flags.stream().anyMatch(f -> "Stale".equals(((JsonArray) f).getString(1))), flags.encode());

        // Two more working days and it is stale (more than 2 idle working days).
        assertTrue(Workload.flags(issue, LocalDate.parse("2026-10-07"), RULES, 10, WORKING).stream()
                .anyMatch(f -> "Stale".equals(((JsonArray) f).getString(1))));
    }

    /**
     * Change phase-dwell-time-tracker 1.5, spec work/work-items "Waiting on a reviewer": PROJ-1 (Person A) moved
     * to Code Review on Wednesday 23 Sep at 10:00 and nothing happened since; by Monday 28 Sep at 10:00 that is 3
     * working days in review and 3 idle working days. It is judged by Review wait, not Stale.
     */
    @Test
    void anIssueWaitingOnAReviewerIsReviewWaitNotStale()
    {
        JsonArray events = new JsonArray()
                .add(new JsonObject().put("kind", "created").put("occurredAt", "2026-09-21T10:00:00+05:30"))
                .add(transition("2026-09-21T11:00:00+05:30", "To Do", "In Progress"))
                .add(transition("2026-09-23T10:00:00+05:30", "In Progress", "Code Review"));

        JsonObject names = PhaseDwell.nameMap(new JsonArray()
                .add(new JsonObject().put("name", "in progress").put("status", "In Progress").put("waiting", false)));

        LocalDate monday = LocalDate.parse("2026-09-28");

        JsonObject dwell = PhaseDwell.dwell(PhaseDwell.stints(events, names), null, WORKING, RULES, monday,
                java.time.OffsetDateTime.parse("2026-09-28T10:00:00+05:30").toInstant());

        JsonObject rules = RULES.copy().put("reviewWaitAlertDays", 2);

        dwell.put("bottleneck", PhaseDwell.bottleneck(dwell, "In Review", false, rules));

        JsonObject issue = new JsonObject().put("key", "PROJ-1").put("status", "In Review")
                .put("lastActivity", "2026-09-23T10:00").put("phase", dwell);

        JsonArray flags = Workload.flags(issue, monday, rules, 10, WORKING);

        assertFalse(hasFlag(flags, "Stale"), flags.encode());
        assertTrue(hasFlag(flags, "Review wait"), flags.encode());
        assertFalse(Workload.checks(issue, monday, rules, WORKING).getBoolean("stale"), "the drawer agrees");

        // the same issue without its phase is Stale, as before the change
        assertTrue(hasFlag(Workload.flags(issue.copy().put("phase", null), monday, rules, 10, WORKING), "Stale"));
    }

    /**
     * Spec work/work-items "Review with no recorded entry": a seed issue In Review whose only transition is its
     * "Status → In Progress" event, idle for 3 working days, is Stale as before and has no Review wait.
     */
    @Test
    void aReviewWithNoRecordedEntryStaysStalable()
    {
        JsonArray events = new JsonArray().add(transition("2026-09-21T10:00:00+05:30", null, "In Progress"));

        JsonObject names = PhaseDwell.nameMap(new JsonArray()
                .add(new JsonObject().put("name", "in progress").put("status", "In Progress").put("waiting", false)));

        LocalDate monday = LocalDate.parse("2026-09-28");

        JsonObject dwell = PhaseDwell.dwell(PhaseDwell.stints(events, names), null, WORKING, RULES, monday,
                java.time.OffsetDateTime.parse("2026-09-28T10:00:00+05:30").toInstant());

        dwell.put("bottleneck", PhaseDwell.bottleneck(dwell, "In Review", false, RULES));

        JsonObject issue = new JsonObject().put("key", "PROJ-2").put("status", "In Review")
                .put("lastActivity", "2026-09-23T10:00").put("phase", dwell);

        JsonArray flags = Workload.flags(issue, monday, RULES, 10, WORKING);

        assertTrue(hasFlag(flags, "Stale"), flags.encode());
        assertFalse(hasFlag(flags, "Review wait"), flags.encode());
    }

    private static JsonObject transition(String at, String from, String to)
    {
        return new JsonObject().put("kind", "transition").put("occurredAt", at).put("fromValue", from).put("toValue", to);
    }

    @Test
    void anIssueWaitingOnSomeoneElseIsNeverStale()
    {
        // idle since Monday 21 Sep: 5 working days by Monday 28 Sep, so Stale unless it waits on QA
        JsonObject issue = new JsonObject().put("key", "PLAT-3").put("status", "In Progress")
                .put("lastActivity", "2026-09-21T10:00").put("startedOn", "2026-09-21");

        LocalDate today = LocalDate.parse("2026-09-28");

        assertTrue(hasFlag(Workload.flags(issue, today, RULES, 10, WORKING), "Stale"));
        assertTrue(Workload.checks(issue, today, RULES, WORKING).getBoolean("stale"));

        JsonObject inQa = issue.copy().put("waiting", true);

        assertFalse(hasFlag(Workload.flags(inQa, today, RULES, 10, WORKING), "Stale"));
        assertFalse(Workload.checks(inQa, today, RULES, WORKING).getBoolean("stale"));
        assertEquals(5, Workload.checks(inQa, today, RULES, WORKING).getInteger("idleDays"), "idle days are still shown");
    }

    @Test
    void aBlockedIssueIsNeverNotStarted()
    {
        JsonObject issue = new JsonObject().put("key", "PLAT-5").put("status", "To Do").put("lastActivity", "2026-09-21");

        LocalDate today = LocalDate.parse("2026-09-28");

        assertTrue(hasFlag(Workload.flags(issue, today, RULES, 60, WORKING), "Not started"));
        assertFalse(hasFlag(Workload.flags(issue.copy().put("waiting", true), today, RULES, 60, WORKING), "Not started"));
    }

    @Test
    void lowLoggedTimeCountsWorkIntervalsWhenNoTimeIsSpent()
    {
        // 6 working days in progress at 6 h focus: 27 h expected; nothing in Jira's time spent
        JsonObject issue = new JsonObject().put("key", "PLAT-4").put("status", "In Progress")
                .put("lastActivity", "2026-09-28").put("startedOn", "2026-09-21").put("spentHours", 0);

        LocalDate today = LocalDate.parse("2026-09-28");

        assertTrue(hasFlag(Workload.flags(issue, today, RULES, 10, WORKING), "Low logged time"));

        JsonObject intervals = issue.copy().put("intervalHours", 40);

        assertFalse(hasFlag(Workload.flags(intervals, today, RULES, 10, WORKING), "Low logged time"));
        assertEquals(40.0 / 27, Workload.checks(intervals, today, RULES, WORKING).getDouble("loggedShare"), 1e-9);

        // time spent in Jira wins over intervals
        JsonObject spent = intervals.copy().put("spentHours", 2);

        assertTrue(hasFlag(Workload.flags(spent, today, RULES, 10, WORKING), "Low logged time"));
    }

    private static boolean hasFlag(JsonArray flags, String label)
    {
        return flags.stream().anyMatch(f -> label.equals(((JsonArray) f).getString(1)));
    }

    @Test
    void drawerChecksFollowTheSpec()
    {
        // In progress for 6 working days at 6 h focus: expected 6 x 6 x 0.75 = 27 h; 5 h logged is 18.5%.
        JsonObject issue = new JsonObject().put("key", "PLAT-2").put("status", "In Progress")
                .put("lastActivity", "2026-09-28").put("startedOn", "2026-09-21").put("estimateHours", 4)
                .put("spentHours", 5).put("remainingHours", 3);

        JsonObject checks = Workload.checks(issue, LocalDate.parse("2026-09-28"), RULES, WORKING);

        assertEquals(6, checks.getInteger("workingDaysInProgress"));
        assertEquals(27, checks.getDouble("expectedHours"), 1e-9);
        assertEquals(5.0 / 27, checks.getDouble("loggedShare"), 1e-9);
        assertTrue(checks.getBoolean("lowLogged"));
        assertEquals(2.0, checks.getDouble("estimateDrift"), 1e-9);
        assertTrue(checks.getBoolean("estimateGrew"));
        // 6 working days in progress against an estimate of 4 h = 0.67 d: more than twice as long.
        assertTrue(checks.getBoolean("longerThanEstimate"));
        assertEquals(0.5, checks.getDouble("daysLeft"), 1e-9);
        assertFalse(checks.getBoolean("stale"));

        JsonObject unstarted = Workload.checks(new JsonObject().put("status", "To Do").put("lastActivity", "2026-09-20"),
                LocalDate.parse("2026-09-28"), RULES, WORKING);

        assertNull(unstarted.getValue("loggedShare"));
        assertNull(unstarted.getValue("estimateDrift"));
        assertFalse(unstarted.getBoolean("stale"), "To Do is judged as Not started, not as stale");
    }

    @Test
    void anOverloadedSprintIsCritical()
    {
        // Spec scenario: 10.3 days of work against 6 days of capacity.
        double utilization = Math.round(10.3 / 6 * 100);

        assertEquals("Critical", Workload.band(utilization, RULES).getString(1));
        assertEquals("At capacity", Workload.band(100, RULES).getString(1));
        assertEquals("Over", Workload.band(100.1, RULES).getString(1));
    }

    @Test
    void reopenRateIsReopenedDoneIssuesOverDoneIssues()
    {
        List<JsonObject> issues = List.of(
                new JsonObject().put("status", "Done").put("reopened", true),
                new JsonObject().put("status", "Done"),
                new JsonObject().put("status", "Done"),
                new JsonObject().put("status", "Done"),
                new JsonObject().put("status", "In Progress").put("reopened", true));

        assertEquals(25, SprintMetrics.reopenRate(issues));
        assertNull(SprintMetrics.reopenRate(List.of(new JsonObject().put("status", "To Do"))));
    }

    @Test
    void medianOfAnEvenCountIsTheMeanOfTheMiddleTwo()
    {
        assertEquals(2.5, SprintMetrics.median(List.of(4.0, 1.0, 2.0, 3.0)), 1e-9);
        assertEquals(0, SprintMetrics.median(List.of()), 1e-9);
    }
}
