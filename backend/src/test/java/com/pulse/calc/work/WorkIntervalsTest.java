package com.pulse.calc.work;

import com.pulse.calc.core.RuleCatalogue;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.Test;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.Set;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Task 3.1 (change jira-derived-hours): {@link WorkIntervals} against every scenario of spec
 * work/effort-extra-mile "Hours from work intervals", plus a window change. The week is Monday 21 Sep 2026 to
 * Friday 25 Sep 2026; Monday 28 Sep is a company holiday in the weekend-and-holiday case. Times are Asia/Kolkata.
 */
class WorkIntervalsTest
{

    private static final LocalDate MON = LocalDate.parse("2026-09-21");

    private static final LocalDate TUE = MON.plusDays(1);

    private static final LocalDate WED = MON.plusDays(2);

    private static final LocalDate FRI = MON.plusDays(4);

    private static final LocalDate NEXT_MON = MON.plusDays(7);

    /** Weekdays are working days; nothing else is off. */
    private static final Predicate<LocalDate> WEEKDAYS = day -> day.getDayOfWeek() != DayOfWeek.SATURDAY
            && day.getDayOfWeek() != DayOfWeek.SUNDAY;

    /** Long after every interval: closed intervals are not clipped by now. */
    private static final LocalDate LATER = LocalDate.parse("2026-11-26");

    @Test
    void intervalOverTwoWorkingDays()
    {
        JsonObject hours = hours(list(interval("2026-09-21T14:00+05:30", "2026-09-22T12:00+05:30")), LATER, at(LATER, "12:00"));

        assertEquals(new JsonObject().put(MON.toString(), 4.0).put(TUE.toString(), 2.0), hours);
    }

    @Test
    void weekendAndHolidaySkipped()
    {
        Set<LocalDate> holidays = Set.of(NEXT_MON);

        JsonObject hours = WorkIntervals.hours(list(interval("2026-09-25T10:00+05:30", "2026-09-28T18:00+05:30")),
                MON, NEXT_MON, day -> WEEKDAYS.test(day) && !holidays.contains(day), defaults(), LATER, at(LATER, "12:00"));

        assertEquals(new JsonObject().put(FRI.toString(), 8.0), hours, "only Friday counts, with 8 hours");
    }

    @Test
    void leaveAndVisitDaysAreNotWorkingDays()
    {
        // the loader passes the person's working days: a leave or visit day is not one
        JsonObject hours = WorkIntervals.hours(list(interval("2026-09-21T10:00+05:30", "2026-09-23T18:00+05:30")),
                MON, FRI, day -> WEEKDAYS.test(day) && !day.equals(TUE), defaults(), LATER, at(LATER, "12:00"));

        assertEquals(new JsonObject().put(MON.toString(), 8.0).put(WED.toString(), 8.0), hours);
    }

    @Test
    void openIntervalCountsUpToNowAndNeverAfterToday()
    {
        // started yesterday (Tuesday) 10:00, no end; today (Wednesday) at 13:00 the window has 3 hours behind it
        JsonObject hours = hours(list(interval("2026-09-22T10:00+05:30", null)), WED, at(WED, "13:00"));

        assertEquals(new JsonObject().put(TUE.toString(), 8.0).put(WED.toString(), 3.0), hours);

        // a "now" past today (a pinned today) still stops at the end of today
        JsonObject pinned = hours(list(interval("2026-09-22T10:00+05:30", null)), WED, at(FRI, "13:00"));

        assertEquals(new JsonObject().put(TUE.toString(), 8.0).put(WED.toString(), 8.0), pinned);

        // an End set in the future is clipped the same way
        JsonObject future = hours(list(interval("2026-09-22T10:00+05:30", "2026-09-25T18:00+05:30")), WED, at(WED, "13:00"));

        assertEquals(new JsonObject().put(TUE.toString(), 8.0).put(WED.toString(), 3.0), future);
    }

    @Test
    void openIntervalOfAResolvedIssueEndsAtItsResolution()
    {
        // the connector stores the resolution time (yesterday 12:00) as the end of an interval with no End field
        JsonObject hours = hours(list(interval("2026-09-21T10:00+05:30", "2026-09-22T12:00+05:30")), WED, at(WED, "15:00"));

        assertEquals(new JsonObject().put(MON.toString(), 8.0).put(TUE.toString(), 2.0), hours, "no hours today");
    }

    @Test
    void devAndQaOverlapForOnePersonCountEachHourOnceAndTheDayIsCapped()
    {
        JsonArray overlap = list(interval("2026-09-21T10:00+05:30", "2026-09-21T16:00+05:30"),
                interval("2026-09-21T12:00+05:30", "2026-09-21T18:00+05:30"));

        assertEquals(new JsonObject().put(MON.toString(), 8.0), hours(overlap, LATER, at(LATER, "12:00")),
                "10:00-18:00 once, not 6 + 6");

        // a window longer than dayHours still gives at most dayHours
        JsonObject wide = defaults().put("workday", new JsonObject().put("start", "08:00").put("end", "20:00"));

        JsonObject capped = WorkIntervals.hours(list(interval("2026-09-21T08:00+05:30", "2026-09-21T20:00+05:30")), MON, FRI,
                WEEKDAYS, wide, LATER, at(LATER, "12:00"));

        assertEquals(new JsonObject().put(MON.toString(), 8.0), capped);

        // two pieces that do not overlap add up
        JsonArray apart = list(interval("2026-09-21T10:00+05:30", "2026-09-21T11:00+05:30"),
                interval("2026-09-21T15:00+05:30", "2026-09-21T17:30+05:30"));

        assertEquals(new JsonObject().put(MON.toString(), 3.5), hours(apart, LATER, at(LATER, "12:00")));
    }

    @Test
    void invalidAndClearedIntervalsCountNothing()
    {
        JsonArray rows = list(interval("2026-09-22T12:00+05:30", "2026-09-21T14:00+05:30"),
                interval(null, "2026-09-22T12:00+05:30"),
                interval("2026-09-21T19:00+05:30", "2026-09-21T23:00+05:30"),
                interval("2026-09-26T10:00+05:30", "2026-09-27T18:00+05:30"));

        assertTrue(hours(rows, LATER, at(LATER, "12:00")).isEmpty(),
                "end before start, no start, outside the window, a weekend: nothing");
    }

    @Test
    void aWindowChangeChangesTheHours()
    {
        JsonObject later = defaults().put("workday", new JsonObject().put("start", "09:30").put("end", "18:30"));

        JsonObject hours = WorkIntervals.hours(list(interval("2026-09-21T14:00+05:30", "2026-09-22T12:00+05:30")), MON, FRI,
                WEEKDAYS, later, LATER, at(LATER, "12:00"));

        assertEquals(new JsonObject().put(MON.toString(), 4.5).put(TUE.toString(), 2.5), hours);
    }

    @Test
    void onlyDaysOfThePeriodAreReturnedAndOffsetsAreReadInKolkata()
    {
        // 08:30Z is 14:00 in Kolkata; the period is Tuesday only
        JsonObject hours = WorkIntervals.hours(list(interval("2026-09-21T08:30:00Z", "2026-09-22T06:30:00Z")), TUE, TUE,
                WEEKDAYS, defaults(), LATER, at(LATER, "12:00"));

        assertEquals(new JsonObject().put(TUE.toString(), 2.0), hours);
        assertEquals(2.0, WorkIntervals.total(hours));
    }

    // ------------------------------------------------------------------ helpers

    // ------------------------------------------------------------------ load: concurrent issues summed

    @Test
    void twoIssuesInProgressAllDayMakeADoubleLoadButOneDayOfHours()
    {
        JsonArray intervals = list(
                interval("2026-09-21T10:00+05:30", "2026-09-21T18:00+05:30").put("issueId", "A"),
                interval("2026-09-21T10:00+05:30", "2026-09-21T18:00+05:30").put("issueId", "B"));

        assertEquals(new JsonObject().put(MON.toString(), 8.0), hours(intervals, LATER, at(LATER, "12:00")),
                "hours logged stay the time covered");
        assertEquals(new JsonObject().put(MON.toString(), 16.0), load(intervals), "the load sums the two issues");
    }

    @Test
    void oneIssueKeepsItsOwnOverlapsMerged()
    {
        // a Dev and a QA interval of the same issue overlapping 14:00-16:00
        JsonArray intervals = list(
                interval("2026-09-21T10:00+05:30", "2026-09-21T16:00+05:30").put("issueId", "A"),
                interval("2026-09-21T14:00+05:30", "2026-09-21T18:00+05:30").put("issueId", "A"));

        assertEquals(new JsonObject().put(MON.toString(), 8.0), load(intervals), "one issue is never more than its day");
    }

    @Test
    void partlyOverlappingIssuesSumTheirOwnHours()
    {
        JsonArray intervals = list(
                interval("2026-09-21T10:00+05:30", "2026-09-21T14:00+05:30").put("issueId", "A"),
                interval("2026-09-21T12:00+05:30", "2026-09-22T12:00+05:30").put("issueId", "B"),
                interval("2026-09-22T10:00+05:30", "2026-09-22T11:00+05:30"));

        // Monday: A 4 h + B 6 h (hours: 10:00-18:00 = 8); Tuesday: B 2 h + an interval without an issue 1 h
        assertEquals(new JsonObject().put(MON.toString(), 10.0).put(TUE.toString(), 3.0), load(intervals));
        assertEquals(new JsonObject().put(MON.toString(), 8.0).put(TUE.toString(), 2.0), hours(intervals, LATER, at(LATER, "12:00")));
    }

    // ------------------------------------------------------------------ load: sub-tasks not summed

    @Test
    void aSubTaskInProgressWithItsParentDoesNotAddToTheLoad()
    {
        // a Story and three of its sub-tasks all In Progress all day: 400% before, one day's load now
        JsonArray intervals = list(
                interval("2026-09-21T10:00+05:30", "2026-09-21T18:00+05:30").put("issueId", "STORY").put("issueType", "Story"),
                interval("2026-09-21T10:00+05:30", "2026-09-21T18:00+05:30").put("issueId", "ST-1").put("issueType", "Sub-task"),
                interval("2026-09-21T10:00+05:30", "2026-09-21T18:00+05:30").put("issueId", "ST-2").put("issueType", "Sub-task"),
                interval("2026-09-21T10:00+05:30", "2026-09-21T18:00+05:30").put("issueId", "ST-3").put("issueType", "Sub-task"));

        assertEquals(new JsonObject().put(MON.toString(), 8.0), load(intervals));
    }

    @Test
    void subTaskOnlyWorkKeepsTheTimeItCovers()
    {
        // two sub-tasks and no parent interval: their time is kept, merged, never summed
        JsonArray intervals = list(
                interval("2026-09-21T10:00+05:30", "2026-09-21T14:00+05:30").put("issueId", "ST-1").put("issueType", "Sub-task"),
                interval("2026-09-21T12:00+05:30", "2026-09-21T16:00+05:30").put("issueId", "ST-2").put("issueType", "subtask"));

        assertEquals(new JsonObject().put(MON.toString(), 6.0), load(intervals), "10:00-16:00 covered");
    }

    @Test
    void separateParentIssuesStillSum()
    {
        // two Tasks at once stay 200%, with a sub-task alongside adding nothing
        JsonArray intervals = list(
                interval("2026-09-21T10:00+05:30", "2026-09-21T18:00+05:30").put("issueId", "T-1").put("issueType", "Task"),
                interval("2026-09-21T10:00+05:30", "2026-09-21T18:00+05:30").put("issueId", "T-2").put("issueType", "Story"),
                interval("2026-09-21T10:00+05:30", "2026-09-21T18:00+05:30").put("issueId", "ST-1").put("issueType", "Sub Task"));

        assertEquals(new JsonObject().put(MON.toString(), 16.0), load(intervals));
    }

    @Test
    void subTaskTypesAreReadAsJiraHygieneReadsThem()
    {
        assertTrue(WorkIntervals.subTask("Sub-task"));
        assertTrue(WorkIntervals.subTask("SUBTASK"));
        assertTrue(WorkIntervals.subTask("Sub Task"));
        assertFalse(WorkIntervals.subTask("Task"));
        assertFalse(WorkIntervals.subTask(null));
    }

    @Test
    void aDaysLoadIsCappedAt200PercentOfTheDay()
    {
        // six separate Improvements in progress all day: 48 h summed, capped at 200% of dayHours
        JsonArray intervals = new JsonArray();

        for (int i = 1; i <= 6; i++)
        {
            intervals.add(interval("2026-09-21T10:00+05:30", "2026-09-21T18:00+05:30").put("issueId", "IMP-" + i).put("issueType", "Improvement"));
        }

        double dayHours = defaults().getDouble("dayHours");

        assertEquals(new JsonObject().put(MON.toString(), 2 * dayHours), load(intervals));
        assertEquals(new JsonObject().put(MON.toString(), 8.0), hours(intervals, LATER, at(LATER, "12:00")), "the time covered is not capped");
    }

    @Test
    void noIntervalsNoLoad()
    {
        assertEquals(new JsonObject(), load(new JsonArray()));
        assertEquals(new JsonObject(), WorkIntervals.load(null, MON, NEXT_MON, WEEKDAYS, defaults(), LATER, at(LATER, "12:00")));
    }

    @Test
    void anOpenDevWindowIsWeightedByIssueTypeNotAWholeDay()
    {
        // Mon 10:30 to Fri 22:20: five working days, the first 7.5 h covered and the others 8 h
        JsonObject task = typed("Improvement", "In Progress", "2026-09-21T10:30+05:30", "2026-09-25T22:20+05:30");

        JsonObject effort = effort(list(task));

        assertEquals(5 * 3.0, WorkIntervals.total(effort), 1e-9, "3 h a working day, not 8 h");
        assertEquals(3.0, effort.getDouble(MON.toString()), 1e-9);
        assertEquals(5 * 2.0, WorkIntervals.total(effort(list(task.copy().put("issueType", "Bug")))), 1e-9, "a Bug: 2 h");
        assertEquals(5 * 2.0, WorkIntervals.total(effort(list(task.copy().put("issueType", "Sub-task")))), 1e-9, "a Sub-task: 2 h");

        // a day the window barely covers counts that time, not the daily rate
        assertEquals(1.0, effort(list(typed("Task", "In Progress", "2026-09-21T17:00+05:30", "2026-09-22T18:00+05:30")))
                .getDouble(MON.toString()), 1e-9);
    }

    @Test
    void aSameDayWindowCountsItsDurationAtMostSixHoursOrTwoHours()
    {
        assertEquals(new JsonObject().put(MON.toString(), 1.5),
                effort(list(typed("Bug", "Done", "2026-09-21T10:00+05:30", "2026-09-21T11:20+05:30"))), "1 h 20 m rounds to 1.5 h");
        assertEquals(new JsonObject().put(MON.toString(), 6.0),
                effort(list(typed("Task", "Done", "2026-09-21T10:00+05:30", "2026-09-21T18:00+05:30"))), "8 h: one focus day, 6 h");
        assertEquals(new JsonObject().put(MON.toString(), 6.0),
                effort(list(typed("Task", "Done", "2026-09-21T10:40+05:30", "2026-09-21T21:00+05:30"))),
                "a longer window never counts less than a shorter one");
        assertEquals(new JsonObject().put(MON.toString(), 2.0),
                effort(list(typed("Task", "Done", "2026-09-21T00:00+05:30", "2026-09-21T00:00+05:30"))), "dates without a time: 2 h");
        assertEquals(new JsonObject(),
                effort(list(typed("Task", "Done", "2026-09-26T10:00+05:30", "2026-09-26T12:00+05:30"))), "a Saturday: not a working day");
    }

    @Test
    void aToDoIssueLogsNothingFromItsWindow()
    {
        assertEquals(new JsonObject(), effort(list(typed("Task", "To Do", "2026-09-21T10:00+05:30", "2026-09-25T18:00+05:30"))));
        assertEquals(new JsonObject(), effort(list(typed("Bug", "To Do", "2026-09-21T10:00+05:30", "2026-09-21T12:00+05:30"))));
    }

    @Test
    void threeSmallFixesInADayAreLessThanOneDayOfLoad()
    {
        JsonArray fixes = list(
                typed("Bug", "Done", "2026-09-21T10:00+05:30", "2026-09-21T11:00+05:30").put("issueId", "a"),
                typed("Bug", "Done", "2026-09-21T11:00+05:30", "2026-09-21T12:30+05:30").put("issueId", "b"),
                typed("Sub-task", "In Review", "2026-09-21T14:00+05:30", "2026-09-21T16:00+05:30").put("issueId", "c"));

        JsonObject days = WorkIntervals.effort(fixes, MON, NEXT_MON, WEEKDAYS, defaults(), LATER, at(LATER, "12:00"));

        assertEquals(4.5, days.getJsonObject("hours").getDouble(MON.toString()), 1e-9);
        assertEquals(4.5, days.getJsonObject("load").getDouble(MON.toString()), 1e-9, "never below the hours of every issue");

        // two parallel Tasks over the week: 6 h a day, one focus day, not 200%
        JsonArray parallel = list(
                typed("Task", "In Progress", "2026-09-21T10:00+05:30", "2026-09-25T18:00+05:30").put("issueId", "a"),
                typed("Task", "In Progress", "2026-09-21T10:00+05:30", "2026-09-25T18:00+05:30").put("issueId", "b"));

        JsonObject week = WorkIntervals.effort(parallel, MON, NEXT_MON, WEEKDAYS, defaults(), LATER, at(LATER, "12:00"));

        assertEquals(6.0, week.getJsonObject("load").getDouble(WED.toString()), 1e-9);
        assertEquals(6.0, week.getJsonObject("hours").getDouble(WED.toString()), 1e-9);
    }

    // ------------------------------------------------------------------ active dev status (status history)

    @Test
    void timeParkedInWaitingIsNotLoadEvenInsideTheDevWindow()
    {
        // Dev window Mon 10:00, still open; In Progress Mon 10:00, Waiting Tue 12:00, back In Progress Thu 10:00
        JsonObject window = typed("Improvement", "In Progress", "2026-09-21T10:00+05:30", null).put("issueId", "a");

        JsonObject stints = new JsonObject().put("a", new JsonArray()
                .add(stint(PhaseDwell.DEV, "2026-09-21T10:00+05:30", "2026-09-22T12:00+05:30"))
                .add(stint(PhaseDwell.BLOCKED, "2026-09-22T12:00+05:30", "2026-09-24T10:00+05:30"))
                .add(stint(PhaseDwell.DEV, "2026-09-24T10:00+05:30", null)));

        JsonObject effort = effort(WorkIntervals.withActive(list(window), stints));

        assertEquals(new JsonObject().put(MON.toString(), 3.0).put(TUE.toString(), 2.0)
                        .put(WED.plusDays(1).toString(), 3.0).put(FRI.toString(), 3.0).put(NEXT_MON.toString(), 3.0), effort,
                "Tuesday counts 10:00-12:00 only, Wednesday (all Waiting) nothing; still In Progress the next Monday");
    }

    @Test
    void inReviewIsActiveWhileQaBlockedAndToDoAreNot()
    {
        JsonObject window = typed("Task", "Done", "2026-09-21T10:00+05:30", "2026-09-25T18:00+05:30").put("issueId", "a");

        JsonObject stints = new JsonObject().put("a", new JsonArray()
                .add(stint(null, "2026-09-20T10:00+05:30", "2026-09-21T18:00+05:30"))                // To Do on Monday
                .add(stint(PhaseDwell.DEV, "2026-09-21T18:00+05:30", "2026-09-22T18:00+05:30"))      // Tuesday
                .add(stint(PhaseDwell.REVIEW, "2026-09-22T18:00+05:30", "2026-09-23T18:00+05:30"))   // Wednesday
                .add(stint(PhaseDwell.QA, "2026-09-23T18:00+05:30", "2026-09-24T18:00+05:30"))       // Thursday
                .add(stint(PhaseDwell.BLOCKED, "2026-09-24T18:00+05:30", "2026-09-25T18:00+05:30"))); // Friday

        assertEquals(new JsonObject().put(TUE.toString(), 3.0).put(WED.toString(), 3.0),
                effort(WorkIntervals.withActive(list(window), stints)));
    }

    @Test
    void aSameDayWindowCountsOnlyItsActiveShare()
    {
        // 10:00-14:00 (4 h), In Progress until 12:00 then Waiting: half of it
        JsonObject window = typed("Task", "Done", "2026-09-21T10:00+05:30", "2026-09-21T14:00+05:30").put("issueId", "a");

        JsonObject half = new JsonObject().put("a", new JsonArray()
                .add(stint(PhaseDwell.DEV, "2026-09-21T09:00+05:30", "2026-09-21T12:00+05:30"))
                .add(stint(PhaseDwell.BLOCKED, "2026-09-21T12:00+05:30", null)));

        assertEquals(new JsonObject().put(MON.toString(), 2.0), effort(WorkIntervals.withActive(list(window), half)));

        JsonObject never = new JsonObject().put("a", new JsonArray().add(stint(PhaseDwell.BLOCKED, "2026-09-20T09:00+05:30", null)));

        assertEquals(new JsonObject(), effort(WorkIntervals.withActive(list(window), never)), "waiting the whole time: nothing");
    }

    @Test
    void withoutStatusHistoryTheStatusTodayDecides()
    {
        String start = "2026-09-21T10:00+05:30";
        String end = "2026-09-22T18:00+05:30";

        JsonObject waiting = typed("Task", "In Progress", start, end).put("issueId", "a").put("waiting", true);
        JsonObject inQa = typed("Task", "In Progress", start, end).put("issueId", "b").put("statusName", "In QA");
        JsonObject review = typed("Task", "In Review", start, end).put("issueId", "c");

        JsonObject noHistory = new JsonObject().put("a", new JsonArray()).put("b", new JsonArray());

        JsonArray marked = WorkIntervals.withActive(list(waiting, inQa, review), noHistory);

        assertFalse(marked.getJsonObject(0).containsKey("active"), "no stints: no active periods");
        assertEquals(new JsonObject(), effort(list(marked.getJsonObject(0))), "Waiting today");
        assertEquals(new JsonObject(), effort(list(marked.getJsonObject(1))), "In QA today");
        assertEquals(new JsonObject().put(MON.toString(), 3.0).put(TUE.toString(), 3.0), effort(list(marked.getJsonObject(2))),
                "In Review is dev work");
    }

    @Test
    void stintsFromTheStatusEventsDriveTheLoad()
    {
        JsonObject names = PhaseDwell.nameMap(new JsonArray()
                .add(new JsonObject().put("name", "in progress").put("status", "In Progress").put("waiting", false))
                .add(new JsonObject().put("name", "waiting").put("status", "In Progress").put("waiting", true)));

        JsonArray events = new JsonArray()
                .add(new JsonObject().put("kind", "created").put("occurredAt", "2026-09-18T10:00+05:30"))
                .add(transition("2026-09-21T10:00+05:30", "To Do", "In Progress"))
                .add(transition("2026-09-21T14:00+05:30", "In Progress", "Waiting"))
                .add(transition("2026-09-23T10:00+05:30", "Waiting", "In Review"));

        JsonObject window = typed("Task", "In Review", "2026-09-21T10:00+05:30", null).put("issueId", "a");

        JsonObject effort = effort(WorkIntervals.withActive(list(window),
                new JsonObject().put("a", PhaseDwell.stints(events, names))));

        assertEquals(3.0, effort.getDouble(MON.toString()), 1e-9, "10:00-14:00 In Progress");
        assertFalse(effort.containsKey(TUE.toString()), "Tuesday in Waiting");
        assertEquals(3.0, effort.getDouble(WED.toString()), 1e-9, "In Review from Wednesday");
    }

    @Test
    void aTicketLoggedAfterTheWorkCountsItsWindowFromBeforeItExisted()
    {
        // worked 13:00-16:00, the ticket created at 17:51 and moved In Progress > Done at 18:23
        JsonObject window = typed("Support", "Done", "2026-09-21T13:00+05:30", "2026-09-21T16:00+05:30").put("issueId", "a");

        JsonObject stints = new JsonObject().put("a", new JsonArray()
                .add(stint(null, "2026-09-21T17:51+05:30", "2026-09-21T18:23+05:30"))
                .add(stint(PhaseDwell.DEV, "2026-09-21T18:23+05:30", "2026-09-21T18:23:30+05:30"))
                .add(stint(null, "2026-09-21T18:23:30+05:30", null)));

        assertEquals(new JsonObject().put(MON.toString(), 3.0), effort(WorkIntervals.withActive(list(window), stints)));

    }

    @Test
    void anExplicitlyLoggedWindowCountsItsTimeWhileTheTicketWaitsOnTheCustomer()
    {
        // a support ticket: To Do > Waiting at 12:57, then Start and End Time (Dev) logged as 15:50-16:15
        JsonObject parked = new JsonObject().put("b", new JsonArray()
                .add(stint(null, "2026-09-21T12:57+05:30", "2026-09-21T12:57:30+05:30"))
                .add(stint(PhaseDwell.BLOCKED, "2026-09-21T12:57:30+05:30", null)));

        JsonObject logged = typed("Support", "In Progress", "2026-09-21T15:50+05:30", "2026-09-21T16:15+05:30")
                .put("issueId", "b").put("waiting", true).put("endSource", WorkIntervals.END_FROM_FIELD);

        JsonArray marked = WorkIntervals.withActive(list(logged), parked);

        assertFalse(marked.getJsonObject(0).containsKey("active"), "an explicit window is not cut by the status history");
        assertEquals(new JsonObject().put(MON.toString(), 0.4), effort(marked), "25 min is 0.4 h, not the 2 h default");

        // the same window ended by the resolution (End Time blank) is open-ended: the time in Waiting adds nothing
        JsonObject resolved = logged.copy().put("endSource", "resolution");

        assertEquals(new JsonObject(), effort(WorkIntervals.withActive(list(resolved), parked)));
        assertEquals(new JsonObject(), effort(list(resolved)),
                "without history either: open-ended and waiting today");
    }

    @Test
    void explicitWindowsKeepTheirRulesOtherwise()
    {
        JsonObject tenMinutes = typed("Bug", "Done", "2026-09-21T10:00+05:30", "2026-09-21T10:10+05:30").put("endSource", "field");
        JsonObject dateOnly = typed("Task", "Done", "2026-09-21T00:00+05:30", "2026-09-21T00:00+05:30").put("endSource", "field");
        JsonObject hourAndHalf = typed("Bug", "Done", "2026-09-21T10:00+05:30", "2026-09-21T11:20+05:30").put("endSource", "field");
        JsonObject planned = typed("Task", "To Do", "2026-09-21T10:00+05:30", "2026-09-21T10:20+05:30").put("endSource", "field");

        assertEquals(new JsonObject().put(MON.toString(), 0.2), effort(list(tenMinutes)), "10 min to the tenth of an hour");
        assertEquals(new JsonObject().put(MON.toString(), 2.0), effort(list(dateOnly)), "a date without a time keeps 2 h");
        assertEquals(new JsonObject().put(MON.toString(), 1.5), effort(list(hourAndHalf)), "half an hour and more: half-hour steps");
        assertEquals(new JsonObject(), effort(list(planned)), "a window on a To Do issue is a plan");

        // several days, both fields set, but Waiting all along: a span the issue sat in, not load
        JsonObject week = typed("Improvement", "In Progress", "2026-09-21T10:00+05:30", "2026-09-22T18:00+05:30")
                .put("issueId", "a").put("waiting", true).put("endSource", "field");

        JsonObject stints = new JsonObject().put("a", new JsonArray().add(stint(PhaseDwell.BLOCKED, "2026-09-20T10:00+05:30", null)));

        assertEquals(new JsonObject(), effort(WorkIntervals.withActive(list(week), stints)));
        assertEquals(new JsonObject(), effort(list(week)), "without history either: waiting today");
    }

    @Test
    void aBatchGivenAWideDevWindowCountsOnlyOnceItLeavesToDo()
    {
        // created and left in To Do, the window set from Monday 10:00 to Wednesday 11:40, then moved In Progress at
        // 11:54, In Review at 12:02 and In QA at 12:05 on Wednesday: nothing of the window was dev work by status
        JsonObject window = typed("Task", "In Progress", "2026-09-21T10:00+05:30", "2026-09-23T11:40+05:30")
                .put("issueId", "a").put("statusName", "In QA").put("waiting", true).put("endSource", "field");

        JsonObject stints = new JsonObject().put("a", new JsonArray()
                .add(stint(null, "2026-09-18T13:20+05:30", "2026-09-23T11:54+05:30"))
                .add(stint(PhaseDwell.DEV, "2026-09-23T11:54+05:30", "2026-09-23T12:02+05:30"))
                .add(stint(PhaseDwell.REVIEW, "2026-09-23T12:02+05:30", "2026-09-23T12:05+05:30"))
                .add(stint(PhaseDwell.QA, "2026-09-23T12:05+05:30", null)));

        JsonArray marked = WorkIntervals.withActive(list(window), stints);

        assertTrue(marked.getJsonObject(0).containsKey("active"), "a window over several days is cut by the status history");
        assertEquals(new JsonObject(), effort(marked), "To Do the whole window: no 3 h a day for two days, nothing on Wednesday");

        // the same ticket created only after the window (logged after the work): the window counts, up to the creation
        JsonObject late = new JsonObject().put("a", new JsonArray()
                .add(stint(null, "2026-09-23T11:51+05:30", "2026-09-23T11:54+05:30"))
                .add(stint(PhaseDwell.DEV, "2026-09-23T11:54+05:30", "2026-09-23T12:05+05:30"))
                .add(stint(PhaseDwell.QA, "2026-09-23T12:05+05:30", null)));

        JsonObject logged = effort(WorkIntervals.withActive(list(window), late));

        assertEquals(3.0, logged.getDouble(MON.toString()), 1e-9);
        assertEquals(3.0, logged.getDouble(TUE.toString()), 1e-9);
        assertEquals(1.67, logged.getDouble(WED.toString()), 0.01, "10:00-11:40");
    }

    private static JsonObject stint(String phase, String start, String end)
    {
        return new JsonObject().put("phase", phase).put("startsAt", start).put("endsAt", end);
    }

    private static JsonObject transition(String at, String from, String to)
    {
        return new JsonObject().put("kind", "transition").put("occurredAt", at).put("fromValue", from).put("toValue", to);
    }

    private static JsonObject effort(JsonArray intervals)
    {
        return WorkIntervals.issueEffort(intervals, MON, NEXT_MON, WEEKDAYS, defaults(), LATER, at(LATER, "12:00"));
    }

    private static JsonObject typed(String type, String status, String start, String end)
    {
        return interval(start, end).put("issueType", type).put("status", status);
    }

    private static JsonObject load(JsonArray intervals)
    {
        return WorkIntervals.load(intervals, MON, NEXT_MON, WEEKDAYS, defaults(), LATER, at(LATER, "12:00"));
    }

    private static JsonObject hours(JsonArray intervals, LocalDate today, Instant now)
    {
        return WorkIntervals.hours(intervals, MON, NEXT_MON, WEEKDAYS, defaults(), today, now);
    }

    private static JsonObject defaults()
    {
        return RuleCatalogue.defaults();
    }

    private static JsonObject interval(String start, String end)
    {
        return new JsonObject().put("startsAt", start).put("endsAt", end);
    }

    private static JsonArray list(JsonObject... intervals)
    {
        JsonArray out = new JsonArray();

        for (JsonObject interval : intervals)
        {
            out.add(interval);
        }

        return out;
    }

    private static Instant at(LocalDate day, String time)
    {
        return OffsetDateTime.parse(day + "T" + time + "+05:30").toInstant();
    }
}
