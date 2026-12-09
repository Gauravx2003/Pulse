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

    @Test
    void lowLoggedTimeIsNeverJudgedOnTheDevWindowFallback()
    {
        // 6 working days in progress at 6 h focus: 27 h expected. A small task whose Dev window spans two calendar
        // days gives 4 h of fallback hours, 15% of expected, but no worklog says the work was not logged
        JsonObject window = new JsonObject().put("key", "PLAT-5").put("status", "In Progress")
                .put("lastActivity", "2026-09-28").put("startedOn", "2026-09-21").put("spentHours", 0)
                .put("intervalHours", 4);

        LocalDate today = LocalDate.parse("2026-09-28");

        assertEquals("devWindow", Workload.loggedSource(window));
        assertFalse(hasFlag(Workload.flags(window, today, RULES, 10, WORKING), "Low logged time"));
        assertFalse(Workload.checks(window, today, RULES, WORKING).getBoolean("lowLogged"));

        // the same 4 h from Jira worklogs is still low
        JsonObject worklogs = window.copy().put("spentHours", 4);

        assertTrue(hasFlag(Workload.flags(worklogs, today, RULES, 10, WORKING), "Low logged time"));
        assertTrue(Workload.checks(worklogs, today, RULES, WORKING).getBoolean("lowLogged"));
    }

    @Test
    void anEpicIsNeverStaleNorLowLoggedTime()
    {
        // In Progress since 21 Sep, nothing logged and no counted activity of its own for a week: a Story is both
        JsonObject story = new JsonObject().put("key", "PLAT-6").put("issueType", "Story").put("status", "In Progress")
                .put("lastActivity", "2026-09-21").put("startedOn", "2026-09-21").put("spentHours", 0);

        LocalDate today = LocalDate.parse("2026-09-28");

        assertTrue(hasFlag(Workload.flags(story, today, RULES, 10, WORKING), "Stale"));
        assertTrue(hasFlag(Workload.flags(story, today, RULES, 10, WORKING), "Low logged time"));

        // the same as an Epic, a container whose work happens on its child issues: neither, in the list or the drawer
        JsonObject epic = story.copy().put("issueType", "Epic");

        assertTrue(Workload.epic(epic));
        assertFalse(hasFlag(Workload.flags(epic, today, RULES, 10, WORKING), "Stale"));
        assertFalse(hasFlag(Workload.flags(epic, today, RULES, 10, WORKING), "Low logged time"));
        assertFalse(Workload.checks(epic, today, RULES, WORKING).getBoolean("stale"));
        assertFalse(Workload.checks(epic, today, RULES, WORKING).getBoolean("lowLogged"));
        assertFalse(hasFlag(Workload.openIssue(epic, today, RULES, WORKING).getJsonArray("flags"), "Stale"));

        // other signals still apply: an overdue Epic is Overdue
        assertTrue(hasFlag(Workload.flags(epic.copy().put("dueOn", "2026-09-25"), today, RULES, 10, WORKING), "Overdue"));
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

    // ------------------------------------------------------------------ planned load (change jira-future-sprints)

    @Test
    void plannedLoadIsOpenWorkOverTheWorkingDaysOfTheWindow()
    {
        List<JsonObject> issues = List.of(
                new JsonObject().put("key", "A-1").put("status", "To Do").put("remainingHours", 30),
                new JsonObject().put("key", "A-2").put("status", "In Progress").put("estimateHours", 24).put("spentHours", 6),
                new JsonObject().put("key", "A-3").put("status", "To Do").put("storyPoints", 3),
                new JsonObject().put("key", "A-4").put("status", "Done").put("remainingHours", 40));

        // the default window of a sprint without dates: Monday 26 Oct to Friday 6 Nov, ten working days
        JsonObject load = Workload.planned(issues, LocalDate.parse("2026-10-26"), LocalDate.parse("2026-11-06"), RULES, WORKING, 4);

        assertEquals(new JsonArray().add("A-1").add("A-2").add("A-3"), load.getJsonArray("open"), "a done issue is no load");
        assertEquals(30 + 18 + 12, load.getDouble("rem"), 1e-9, "remaining, else original minus spent, else points × hours per point");
        assertEquals(10, load.getDouble("work"), 1e-9, "60 h at 6 focus hours a day");
        assertEquals(10, load.getInteger("cap"));
        assertEquals(100, load.getInteger("util"));
        assertEquals(new JsonArray().add("accent").add("At capacity"), load.getJsonArray("band"));
    }

    @Test
    void plannedLoadCountsOnlyThePersonsWorkingDays()
    {
        List<JsonObject> issues = List.of(new JsonObject().put("key", "A-1").put("status", "To Do").put("remainingHours", 24));

        // 28 Sep – 9 Oct holds Gandhi Jayanti: nine working days, 4 days of work
        JsonObject load = Workload.planned(issues, LocalDate.parse("2026-09-28"), LocalDate.parse("2026-10-09"), RULES, WORKING, 0);

        assertEquals(9, load.getInteger("cap"));
        assertEquals(44, load.getInteger("util"));
        assertEquals(new JsonArray().add("info").add("Under"), load.getJsonArray("band"));

        JsonObject away = Workload.planned(issues, LocalDate.parse("2026-09-28"), LocalDate.parse("2026-10-09"), RULES, day -> false, 0);

        assertEquals(0, away.getInteger("cap"));
        assertEquals(Workload.NO_CAPACITY, away.getInteger("util"), "no working day in the window, as the live sprint");
    }

    @Test
    void anIssueWithoutAnEstimateCountsWhatIsLeftOfItsDevWindow()
    {
        JsonObject window = new JsonObject().put("status", "In Progress").put("plannedHours", 16).put("plannedLeftHours", 10);

        assertEquals(10, Workload.remainingHours(window, 4), 1e-9, "never more than the hours still ahead");
        assertEquals(6, Workload.remainingHours(window.copy().put("spentHours", 10), 4), 1e-9, "planned minus logged");
        assertEquals(4, Workload.remainingHours(window.copy().put("intervalHours", 12), 4), 1e-9, "interval hours are logged hours too");
        assertEquals(0, Workload.remainingHours(window.copy().put("spentHours", 20), 4), 1e-9, "logged past the plan: nothing left");
        assertEquals(0, Workload.remainingHours(window.copy().put("plannedLeftHours", 0), 4), 1e-9,
                "nothing of the window ahead in the sprint: 0");
        assertEquals(5, Workload.remainingHours(window.copy().put("remainingHours", 5), 4), 1e-9, "a Jira estimate wins");
        assertEquals(10, Workload.remainingHours(window.copy().put("estimateHours", 10), 4), 1e-9, "so does an original estimate");
        assertEquals(20, Workload.remainingHours(window.copy().put("storyPoints", 5), 4), 1e-9, "and story points");
        assertEquals(10, Workload.remainingHours(window.copy().put("storyPoints", 5), 0), 1e-9,
                "story points without a calibrated rate: the Dev window");
        assertEquals(8, Workload.remainingHours(new JsonObject().put("storyPoints", 2), 4), 1e-9, "no window: story points");
    }

    @Test
    void aSameDayUnestimatedIssueCountsItsDurationOrTwoHours()
    {
        java.time.Instant ten = java.time.Instant.parse("2026-09-28T04:30:00Z");

        assertEquals(1.5, Workload.sameDayHours(ten, ten.plusSeconds(80 * 60)), 1e-9, "1 h 20 m rounds to 1.5 h");
        assertEquals(0.5, Workload.sameDayHours(ten, ten.plusSeconds(30 * 60)), 1e-9);
        assertEquals(6, Workload.sameDayHours(ten, ten.plusSeconds(6 * 3600)), 1e-9);
        assertEquals(2, Workload.sameDayHours(ten, ten), 1e-9, "dates without a time: the default");
        assertEquals(2, Workload.sameDayHours(ten, ten.plusSeconds(20 * 60)), 1e-9, "under half an hour: the default");
        assertEquals(6, Workload.sameDayHours(ten, ten.plusSeconds(8 * 3600)), 1e-9, "a whole working day span: one focus day, not 8 h");
        assertEquals(6, Workload.sameDayHours(ten, ten.plusSeconds(Math.round(10.3 * 3600))), 1e-9,
                "a longer window never counts less than a shorter one");
    }

    @Test
    void anUnestimatedMultiDayIssueIsWeightedByItsType()
    {
        assertEquals(2, Workload.unestimatedDailyHours("Sub-task"), 1e-9);
        assertEquals(2, Workload.unestimatedDailyHours("Subtask"), 1e-9);
        assertEquals(2, Workload.unestimatedDailyHours("Bug"), 1e-9);
        assertEquals(3, Workload.unestimatedDailyHours("Task"), 1e-9);
        assertEquals(3, Workload.unestimatedDailyHours("Improvement"), 1e-9);
        assertEquals(3, Workload.unestimatedDailyHours("Story"), 1e-9);
        assertEquals(3, Workload.unestimatedDailyHours(null), 1e-9);
    }

    @Test
    void theDevWindowOfAnUnestimatedIssueNeverReadsAsAWholeFocusDayPerTicket()
    {
        LocalDate today = LocalDate.parse("2026-09-28");

        // three small fixes today: 1 h and 1.5 h with exact times, one with dates only
        WorkloadFormulas.Planned one = WorkloadFormulas.planned(dev("Bug", "2026-09-28T10:00:00+05:30", "2026-09-28T11:00:00+05:30", "2026-10-09"), today, WORKING);
        WorkloadFormulas.Planned oneHalf = WorkloadFormulas.planned(dev("Sub-task", "2026-09-28T14:00:00+05:30", "2026-09-28T15:30:00+05:30", "2026-10-09"), today, WORKING);
        WorkloadFormulas.Planned dates = WorkloadFormulas.planned(dev("Bug", "2026-09-28T00:00:00+05:30", "2026-09-28T00:00:00+05:30", "2026-10-09"), today, WORKING);

        assertEquals(1, one.hours(), 1e-9);
        assertEquals(1.5, oneHalf.left(), 1e-9);
        assertEquals(2, dates.hours(), 1e-9);

        double day = 0;

        for (WorkloadFormulas.Planned p : List.of(one, oneHalf, dates))
        {
            day += Workload.remainingHours(issue(p), 4);
        }

        assertEquals(4.5, day, 1e-9, "three fixes in a day: under one 6 h focus day, not 18 h");

        // two parallel Tasks over Mon–Wed: 3 h a working day each, one focus day together
        WorkloadFormulas.Planned task = WorkloadFormulas.planned(dev("Task", "2026-09-28T10:00:00+05:30", "2026-09-30T19:00:00+05:30", "2026-10-09"), today, WORKING);

        assertEquals(9, task.hours(), 1e-9);
        assertEquals(9, Workload.remainingHours(issue(task), 4), 1e-9);
        assertEquals(6, 2 * task.focus(), 1e-9, "two Tasks: 6 h a day, 100% not 200%");

        // a Sub-task over Mon–Fri skips Gandhi Jayanti: 4 working days at 2 h
        WorkloadFormulas.Planned sub = WorkloadFormulas.planned(dev("Sub-task", "2026-09-28T10:00:00+05:30", "2026-10-02T19:00:00+05:30", "2026-10-09"), today, WORKING);

        assertEquals(8, sub.hours(), 1e-9);
        assertEquals(6, Workload.remainingHours(issue(sub).put("spentHours", 2), 4), 1e-9, "logged hours come off");

        // started last week: only today onwards is left, and never past the sprint's end
        WorkloadFormulas.Planned started = WorkloadFormulas.planned(dev("Story", "2026-09-21T10:00:00+05:30", "2026-10-16T19:00:00+05:30", "2026-10-09"), today, WORKING);

        assertEquals(19 * 3, started.hours(), 1e-9);
        assertEquals(9 * 3, started.left(), 1e-9, "28 Sep – 9 Oct: nine working days");

        // End Time (Dev) only: single day 2 h, else the type's rate from today
        assertEquals(2, WorkloadFormulas.planned(dev("Task", null, "2026-09-28T19:00:00+05:30", "2026-10-09"), today, WORKING).hours(), 1e-9);
        assertEquals(6, WorkloadFormulas.planned(dev("Bug", null, "2026-09-30T19:00:00+05:30", "2026-10-09"), today, WORKING).hours(), 1e-9);

        // a same-day issue that ended before today leaves nothing; overdue, it carries its own hours, not a focus day
        WorkloadFormulas.Planned late = WorkloadFormulas.planned(dev("Bug", "2026-09-25T10:00:00+05:30", "2026-09-25T11:00:00+05:30", "2026-10-09"), today, WORKING);

        assertEquals(0, late.left(), 1e-9);
        assertTrue(late.overdue());
        assertEquals(1, Workload.remainingHours(issue(late), 4), 1e-9);
        assertEquals(0, Workload.remainingHours(issue(late).put("status", "Done"), 4), 1e-9, "Done: nothing");
        assertEquals(0, Workload.remainingHours(issue(task).put("statusName", "In QA"), 4), 1e-9, "In QA: nothing");
    }

    @Test
    void loggedHoursSayWhereTheyComeFrom()
    {
        JsonObject jira = new JsonObject().put("spentHours", 5).put("intervalHours", 81);

        assertEquals(5, Workload.loggedHours(jira), 1e-9, "Jira time spent wins");
        assertEquals(Workload.LOGGED_JIRA, Workload.loggedSource(jira));

        JsonObject window = new JsonObject().put("spentHours", 0).put("intervalHours", 81);

        assertEquals(81, Workload.loggedHours(window), 1e-9);
        assertEquals(Workload.LOGGED_DEV_WINDOW, Workload.loggedSource(window));
        assertNull(Workload.loggedSource(new JsonObject().put("spentHours", 0)), "nothing logged: no source");
    }

    private static JsonObject dev(String type, String start, String end, String sprintEnd)
    {
        return new JsonObject().put("issueType", type).put("startsAt", start).put("endsAt", end).put("sprintEnd", sprintEnd);
    }

    /** An In Progress issue carrying a Dev window as {@link WorkloadFormulas#withIntervalHours} puts it. */
    private static JsonObject issue(WorkloadFormulas.Planned p)
    {
        return new JsonObject().put("status", "In Progress").put("plannedHours", p.hours()).put("plannedLeftHours", p.left())
                .put("plannedOverdue", p.overdue()).put("plannedCarryCap", p.carryCap()).put("plannedFocus", p.focus());
    }

    @Test
    void anIssueInQaIsNoRemainingWorkNorStaleForTheDeveloper()
    {
        JsonObject qa = new JsonObject().put("key", "A-9").put("status", "In Progress").put("statusName", "In QA")
                .put("remainingHours", 12).put("startedOn", "2026-09-01").put("lastActivity", "2026-09-01T10:00");

        assertTrue(Workload.inQa(qa));
        assertEquals(0, Workload.remainingHours(qa, 4), 1e-9);
        assertFalse(Workload.stalable(qa));
        assertFalse(Workload.flags(qa, LocalDate.parse("2026-09-28"), RULES, 50, WORKING).stream()
                .anyMatch(f -> "Stale".equals(((JsonArray) f).getString(1))), "never stale against the developer");

        JsonObject dev = qa.copy().put("statusName", "In Progress");

        assertFalse(Workload.inQa(dev));
        assertEquals(12, Workload.remainingHours(dev, 4), 1e-9);
        assertTrue(Workload.stalable(dev));
        assertFalse(Workload.inQa(qa.copy().put("status", "Done")), "a done issue is not in QA");
    }

    /**
     * Change culture-values-real-stack (spec "Discipline rule b and g inputs"): of 3 idle issues, 2 in QA and 1 In
     * Progress past the stale threshold, Discipline rule b counts 1, as {@code work.disciplineInputs} counts the live
     * issues flagged Stale.
     */
    @Test
    void ruleBCountsOnlyTheIdleIssueStillWithTheDeveloper()
    {
        JsonObject qa = new JsonObject().put("key", "A-11").put("status", "In Progress").put("statusName", "In QA")
                .put("startedOn", "2026-09-01").put("lastActivity", "2026-09-01T10:00");

        List<JsonObject> idle = List.of(qa, qa.copy().put("key", "A-12"), qa.copy().put("key", "A-13").put("statusName", "In Progress"));

        LocalDate today = LocalDate.parse("2026-09-28");

        long stale = idle.stream().map(i -> i.copy().put("flags", Workload.flags(i, today, RULES, 50, WORKING)))
                .filter(i -> Workload.hasFlag(i, "Stale")).count();

        assertEquals(1, stale);
    }

    @Test
    void anIssueWaitingOnTheCustomerIsNeverOverdueStaleNorCapacity()
    {
        // Jira's Waiting status (a Waiting status, not QA): past its due date and its End Time (Dev), idle for weeks
        JsonObject parked = new JsonObject().put("key", "A-10").put("status", "In Progress").put("statusName", "Waiting")
                .put("waiting", true).put("dueOn", "2026-09-10").put("remainingHours", 12).put("plannedHours", 16)
                .put("plannedLeftHours", 0).put("plannedOverdue", true).put("plannedFocus", 6)
                .put("startedOn", "2026-09-01").put("lastActivity", "2026-09-01T10:00");

        LocalDate today = LocalDate.parse("2026-09-28");

        assertTrue(Workload.parked(parked));
        assertFalse(Workload.overdue(parked, today), "the next step is the customer's");
        assertEquals(0, Workload.remainingHours(parked, 4), 1e-9, "holds none of the developer's capacity");
        assertFalse(Workload.stalable(parked));

        JsonArray flags = Workload.flags(parked, today, RULES, 90, WORKING);

        assertFalse(hasFlag(flags, "Overdue") || hasFlag(flags, "Stale") || hasFlag(flags, "Not started"), flags.encode());
        assertFalse(hasFlag(Workload.flags(parked.copy().put("status", "To Do"), today, RULES, 90, WORKING), "Not started"));

        // back with the developer: the same dates count again; in QA it is handed on, so never Overdue either
        JsonObject back = parked.copy().put("statusName", "In Progress").put("waiting", false);

        assertFalse(Workload.parked(back));
        assertTrue(Workload.overdue(back, today));
        assertTrue(Workload.remainingHours(back, 4) > 0);
        assertFalse(Workload.parked(parked.copy().put("statusName", "In QA")), "QA is not parked");
        assertFalse(Workload.overdue(parked.copy().put("statusName", "In QA"), today), "in QA, a passed Jira due date is not the developer's");
        assertFalse(Workload.parked(parked.copy().put("status", "Done")));
    }

    @Test
    void anOverdueIssueTheDeveloperStillOwesKeepsItsBalance()
    {
        // End Time (Dev) has passed: nothing of the window is ahead, 3 working days are left in the sprint at 6 h
        JsonObject late = new JsonObject().put("key", "A-7").put("status", "In Progress").put("plannedHours", 40)
                .put("plannedLeftHours", 0).put("plannedOverdue", true).put("plannedCarryCap", 18).put("plannedFocus", 6)
                .put("lastActivity", "2026-09-25T10:00");

        assertEquals(1, Workload.remainingHours(late.copy().put("spentHours", 39), 4), 1e-9, "the unlogged balance");
        assertEquals(18, Workload.remainingHours(late.copy().put("spentHours", 10), 4), 1e-9,
                "at most one focus day per working day left in the sprint");
        assertEquals(6, Workload.remainingHours(late, 4), 1e-9, "no time logged: one focus day");
        assertEquals(6, Workload.remainingHours(late.copy().put("intervalHours", 40), 4), 1e-9,
                "interval hours are the Dev window itself, not tracked work: still one focus day");
        assertEquals(40, Workload.remainingHours(late.copy().put("spentHours", 0.5).putNull("plannedCarryCap"), 4) + 0.5, 1e-9,
                "no dated sprint: no cap");
        assertEquals(0, Workload.remainingHours(late.copy().put("spentHours", 40), 4), 1e-9, "logged the whole plan");
        assertEquals(6, Workload.remainingHours(late.copy().put("status", "To Do"), 4), 1e-9, "To Do owes it too");
        assertEquals(0, Workload.remainingHours(late.copy().put("status", "In Review"), 4), 1e-9, "in review: dev work is done");
        assertEquals(0, Workload.remainingHours(late.copy().put("statusName", "In QA"), 4), 1e-9, "in QA");

        LocalDate today = LocalDate.parse("2026-09-28");

        assertTrue(Workload.overdue(late, today), "End Time (Dev) passed");
        assertFalse(Workload.overdue(late.copy().put("status", "In Review"), today), "not on a review");
        assertTrue(Workload.overdue(new JsonObject().put("status", "In Review").put("dueOn", "2026-09-25"), today), "a Jira due date always counts");
        assertFalse(Workload.overdue(late.copy().put("status", "Done"), today));
        assertTrue(Workload.flags(late, today, RULES, 50, WORKING).stream().anyMatch(f -> "Overdue".equals(((JsonArray) f).getString(1))));

        JsonObject live = Workload.live(List.of(late, late.copy().put("key", "A-8").put("status", "In Review")), today,
                LocalDate.parse("2026-09-30"), RULES, 50, WORKING, 4);

        assertEquals(new JsonArray().add("A-7"), live.getJsonArray("overdue"), "the work the developer owes");
    }

    @Test
    void anIssueWaitingOnSomeoneElseNeverCountsAsStaleEvenWhenOverdue()
    {
        LocalDate today = LocalDate.parse("2026-09-28");

        // idle for a week and past its Jira due date: Stale and Overdue for the developer
        JsonObject idle = new JsonObject().put("key", "A-1").put("status", "In Progress").put("dueOn", "2026-09-21")
                .put("startedOn", "2026-09-14").put("lastActivity", "2026-09-18T10:00").put("remainingHours", 6.0);

        JsonObject inQa = idle.copy().put("key", "A-2").put("statusName", "In QA");

        JsonObject waiting = idle.copy().put("key", "A-3").put("statusName", "Awaiting customer").put("waiting", true);

        assertTrue(Workload.waitsOnOthers(inQa));
        assertTrue(Workload.waitsOnOthers(waiting));
        assertFalse(Workload.waitsOnOthers(idle));

        // handed on: neither Overdue nor Stale on its own row, whatever the dates (fair by design)
        JsonArray flags = Workload.flags(inQa, today, RULES, 50, WORKING);

        assertFalse(hasFlag(flags, "Overdue"), flags.encode());
        assertFalse(hasFlag(flags, "Stale"));

        JsonArray waitingFlags = Workload.flags(waiting, today, RULES, 50, WORKING);

        assertFalse(hasFlag(waitingFlags, "Overdue"), waitingFlags.encode());
        assertFalse(hasFlag(waitingFlags, "Stale"));
        assertTrue(hasFlag(Workload.flags(idle, today, RULES, 50, WORKING), "Overdue"), "with the developer: Overdue");

        JsonObject live = Workload.live(List.of(idle, inQa, waiting), today, LocalDate.parse("2026-09-30"), RULES, 50, WORKING, 4);

        assertEquals(new JsonArray().add("A-1"), live.getJsonArray("stale"), "the Stale issues KPI leaves out what waits on others");
        assertEquals(new JsonArray().add("A-1"), live.getJsonArray("overdue"), "so does the Overdue count");
        assertEquals(3, live.getJsonArray("open").size(), "they are still open");
    }
}
