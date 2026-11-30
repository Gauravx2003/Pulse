package com.pulse.calc.work;

import com.pulse.calc.core.RuleCatalogue;
import com.pulse.calc.core.WorkingDays;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Task 1.2 (change phase-dwell-time-tracker): {@link PhaseDwell} against every scenario of spec work/phase-dwell.
 * The week is Monday 21 Sep 2026 to Friday 25 Sep 2026, with the default 10:00-18:00 window; times are
 * Asia/Kolkata. Issues are anonymised ({@code PROJ-*}).
 */
class PhaseDwellTest
{

    private static final LocalDate MON = LocalDate.parse("2026-09-21");

    private static final LocalDate TUE = MON.plusDays(1);

    /** The company calendar: weekdays, no company holidays this week. */
    private static final Predicate<LocalDate> COMPANY = day -> WorkingDays.isWorking(day, Set.of(), null);

    /** How the connector categorised the names issues hold today. */
    private static final JsonObject NAMES = PhaseDwell.nameMap(new JsonArray()
            .add(name("to do", "To Do", false))
            .add(name("in progress", "In Progress", false))
            .add(name("code review", "In Review", false))
            .add(name("in qa", "In Progress", true))
            .add(name("done", "Done", false)));

    // ------------------------------------------------------------------ Phase of a status

    @Test
    void statusNames()
    {
        // To Do → In Progress → Code Review → In QA → Blocked → Done; nobody holds Blocked today
        JsonArray stints = PhaseDwell.stints(events("2026-09-21T10:00", "To Do",
                "2026-09-21T11:00", "In Progress",
                "2026-09-22T10:00", "Code Review",
                "2026-09-23T10:00", "In QA",
                "2026-09-23T14:00", "Blocked",
                "2026-09-24T10:00", "Done"), NAMES);

        assertEquals(Arrays.asList(null, "dev", "review", "qa", "blocked", null), phases(stints));
    }

    @Test
    void unknownStatus()
    {
        assertNull(PhaseDwell.classify("Triage", NAMES), "a name nobody holds, with no review, QA or Waiting name");

        JsonObject dwell = dwell(events("2026-09-21T10:00", "To Do", "2026-09-21T10:00", "Triage",
                "2026-09-22T10:00", "Done"), null, TUE.plusDays(3), "12:00");

        for (String phase : List.of("dev", "review", "qa", "blocked"))
        {
            assertEquals(0.0, hours(dwell, phase), phase);
        }
    }

    @Test
    void reviewNamesAndWaitingNamesNeedNoIssueHoldingThem()
    {
        assertEquals("review", PhaseDwell.classify("In PMG Review", new JsonObject()));

        assertEquals("qa", PhaseDwell.classify(" IN QA ", new JsonObject()));

        assertEquals("blocked", PhaseDwell.classify("Waiting", new JsonObject()));

        assertNull(PhaseDwell.classify("In Progress", new JsonObject()), "Dev needs an issue holding it In Progress");

        assertEquals("blocked", PhaseDwell.classify("On Hold", PhaseDwell.nameMap(new JsonArray()
                .add(name("on hold", "In Progress", true)))), "Waiting on an issue that holds it today");
    }

    // ------------------------------------------------------------------ Dwell time per phase

    @Test
    void reviewAcrossAWeekend()
    {
        JsonObject dwell = dwell(events("2026-09-21T10:00", "To Do", "2026-09-25T16:00", "Code Review",
                "2026-09-28T12:00", "In Progress"), null, LocalDate.parse("2026-09-28"), "13:00");

        assertEquals(4.0, hours(dwell, "review"));

        assertEquals(0.5, days(dwell, "review"));
    }

    @Test
    void twoReviewStints()
    {
        JsonObject dwell = dwell(events("2026-09-21T10:00", "To Do",
                "2026-09-21T10:00", "Code Review",
                "2026-09-21T13:00", "In Progress",
                "2026-09-22T10:00", "Code Review",
                "2026-09-22T15:00", "Done"), null, TUE.plusDays(3), "12:00");

        assertEquals(8.0, hours(dwell, "review"));

        assertEquals(5.0, hours(dwell, "dev"), "13:00-18:00 on Monday");
    }

    @Test
    void assigneeOnLeave()
    {
        // Person A is on leave on Tuesday; the review wait Monday 10:00 to Wednesday 18:00 still counts that day
        JsonObject personA = new JsonObject().put("leave", new JsonArray().add(TUE.toString()));

        Predicate<LocalDate> personal = day -> WorkingDays.isWorking(day, Set.of(), personA);

        JsonArray stints = PhaseDwell.stints(events("2026-09-21T10:00", "To Do", "2026-09-21T10:00", "Code Review",
                "2026-09-23T18:00", "Done"), NAMES);

        Instant now = at("2026-09-25T12:00");

        JsonObject onCompany = PhaseDwell.dwell(stints, null, COMPANY, rules(), MON.plusDays(4), now);

        JsonObject onPerson = PhaseDwell.dwell(stints, null, personal, rules(), MON.plusDays(4), now);

        assertEquals(24.0, hours(onCompany, "review"), "the company calendar: three working days");

        assertEquals(16.0, hours(onPerson, "review"), "the assignee's calendar would drop the leave day");
    }

    // ------------------------------------------------------------------ QA queue and active split

    @Test
    void qaStartedLate()
    {
        JsonObject dwell = dwell(events("2026-09-21T09:00", "In Progress", "2026-09-21T10:00", "In QA",
                "2026-09-23T18:00", "Done"), "2026-09-22T14:00+05:30", MON.plusDays(4), "12:00");

        assertEquals(12.0, hours(dwell, "qaQueue"), "Monday 8 h + Tuesday 10:00-14:00");

        assertEquals(12.0, hours(dwell, "qaActive"), "Tuesday 14:00-18:00 + Wednesday 8 h");

        assertEquals(24.0, hours(dwell, "qa"));
    }

    @Test
    void qaStartBeforeTheStintMakesItAllActive()
    {
        JsonObject dwell = dwell(events("2026-09-21T09:00", "In Progress", "2026-09-21T10:00", "In QA",
                "2026-09-21T16:00", "Done"), "2026-09-18T12:00+05:30", MON.plusDays(4), "12:00");

        assertEquals(0.0, hours(dwell, "qaQueue"));

        assertEquals(6.0, hours(dwell, "qaActive"));
    }

    @Test
    void noQaTimestamps()
    {
        JsonObject dwell = dwell(events("2026-09-21T09:00", "In Progress", "2026-09-21T10:00", "In QA",
                "2026-09-21T16:00", "Done"), null, MON.plusDays(4), "12:00");

        assertEquals(6.0, hours(dwell, "qa"));

        assertFalse(dwell.getJsonObject("phases").containsKey("qaQueue"));

        assertFalse(dwell.getJsonObject("phases").containsKey("qaActive"));
    }

    // ------------------------------------------------------------------ No status history

    @Test
    void noTransitionMeansNoHistory()
    {
        JsonObject dwell = dwell(new JsonArray().add(created("2026-09-21T10:00")), null, MON.plusDays(4), "12:00");

        assertFalse(dwell.getBoolean("hasHistory"));

        assertTrue(dwell.getJsonObject("phases").isEmpty());

        assertNull(dwell.getJsonObject("current"));

        assertNull(PhaseDwell.bottleneck(dwell, "In Review", false, rules()));
    }

    @Test
    void seedIssue()
    {
        // a demo seed issue: only its "Status → In Progress" event, no from value, In Review today
        JsonArray events = new JsonArray().add(new JsonObject().put("kind", "transition")
                .put("occurredAt", "2026-09-21T10:00:00+05:30").putNull("fromValue").put("toValue", "In Progress"));

        JsonObject dwell = dwell(events, null, MON.plusDays(4), "12:00");

        assertEquals(0.0, hours(dwell, "review"));

        assertEquals("dev", dwell.getJsonObject("current").getString("phase"));

        assertNull(PhaseDwell.bottleneck(dwell, "In Review", false, rules()));
    }

    // ------------------------------------------------------------------ Phase bottleneck flags

    @Test
    void reviewPastTheThreshold()
    {
        JsonObject dwell = dwell(events("2026-09-21T09:00", "In Progress", "2026-09-21T10:00", "Code Review"),
                null, LocalDate.parse("2026-09-23"), "14:00");

        JsonObject current = dwell.getJsonObject("current");

        assertEquals("review", current.getString("phase"));

        assertEquals(2.5, current.getDouble("days"));

        assertEquals(new JsonObject().put("flag", "Review wait").put("days", 2.5).put("threshold", 2).put("severity", "Medium"),
                PhaseDwell.bottleneck(dwell, "In Review", false, rules()));
    }

    @Test
    void exactlyAtTheThreshold()
    {
        JsonObject dwell = dwell(events("2026-09-21T09:00", "In Progress", "2026-09-21T10:00", "In QA"),
                null, TUE, "18:00");

        assertEquals(2.0, dwell.getJsonObject("current").getDouble("days"));

        assertNull(PhaseDwell.bottleneck(dwell, "In Progress", false, rules()));
    }

    @Test
    void bouncedBack()
    {
        // review Monday 10:00 to Thursday 10:00 (3 days), Dev until Friday 10:00, review again since (1 day by Monday 10:00)
        JsonObject dwell = dwell(events("2026-09-21T09:00", "In Progress",
                "2026-09-21T10:00", "Code Review",
                "2026-09-24T10:00", "In Progress",
                "2026-09-25T10:00", "Code Review"), null, LocalDate.parse("2026-09-28"), "10:00");

        assertEquals(4.0, days(dwell, "review"));

        assertEquals(1.0, dwell.getJsonObject("current").getDouble("days"));

        assertNull(PhaseDwell.bottleneck(dwell, "In Review", false, rules()));
    }

    @Test
    void dormantIssue()
    {
        // In QA for weeks: a QA wait, unless the issue is Dormant
        JsonObject dwell = dwell(events("2026-08-10T09:00", "In Progress", "2026-08-10T10:00", "In QA"),
                null, LocalDate.parse("2026-09-21"), "12:00");

        assertNull(PhaseDwell.bottleneck(dwell, "In Progress", true, rules()));

        assertEquals("QA wait", PhaseDwell.bottleneck(dwell, "In Progress", false, rules()).getString("flag"));
    }

    @Test
    void highPastTwiceTheThresholdAndNeverOnDone()
    {
        // 4.5 working days in review: past 2 × 2 days
        JsonObject dwell = dwell(events("2026-09-21T09:00", "In Progress", "2026-09-21T10:00", "Code Review"),
                null, LocalDate.parse("2026-09-25"), "14:00");

        assertEquals("High", PhaseDwell.bottleneck(dwell, "In Review", false, rules()).getString("severity"));

        assertNull(PhaseDwell.bottleneck(dwell, "Done", false, rules()));
    }

    @Test
    void ruleEditAppliesToTheFlag()
    {
        // 3 working days In QA: flagged at the default 2, not once qaWaitAlertDays is 4
        JsonObject dwell = dwell(events("2026-09-21T09:00", "In Progress", "2026-09-21T10:00", "In QA"),
                null, LocalDate.parse("2026-09-23"), "18:00");

        assertEquals("QA wait", PhaseDwell.bottleneck(dwell, "In Progress", false, rules()).getString("flag"));

        assertNull(PhaseDwell.bottleneck(dwell, "In Progress", false, rules().put("qaWaitAlertDays", 4)));
    }

    // ------------------------------------------------------------------ helpers

    private static JsonObject dwell(JsonArray events, String qaStart, LocalDate today, String time)
    {
        return PhaseDwell.dwell(PhaseDwell.stints(events, NAMES), qaStart, COMPANY, rules(), today,
                at(today + "T" + time));
    }

    /**
     * A {@code created} event at the first time, then transitions: the first into the first status, each later one
     * from the previous status into the next. Pairs of (time, status).
     */
    private static JsonArray events(String... pairs)
    {
        JsonArray out = new JsonArray().add(created(pairs[0]));

        String from = null;

        for (int i = 0; i < pairs.length; i += 2)
        {
            if (i > 0)
            {
                out.add(new JsonObject().put("kind", "transition").put("occurredAt", pairs[i] + ":00+05:30")
                        .put("fromValue", from).put("toValue", pairs[i + 1]));
            }

            // the first pair is the status at creation: it becomes the first transition's from value
            from = pairs[i + 1];
        }

        return out;
    }

    private static JsonObject created(String time)
    {
        return new JsonObject().put("kind", "created").put("occurredAt", time + ":00+05:30");
    }

    private static JsonObject name(String name, String status, boolean waiting)
    {
        return new JsonObject().put("name", name).put("status", status).put("waiting", waiting);
    }

    private static List<String> phases(JsonArray stints)
    {
        List<String> out = new ArrayList<>();

        stints.forEach(s -> out.add(((JsonObject) s).getString("phase")));

        return out;
    }

    private static double hours(JsonObject dwell, String phase)
    {
        return dwell.getJsonObject("phases").getJsonObject(phase).getDouble("hours");
    }

    private static double days(JsonObject dwell, String phase)
    {
        return dwell.getJsonObject("phases").getJsonObject(phase).getDouble("days");
    }

    private static JsonObject rules()
    {
        return RuleCatalogue.defaults();
    }

    private static Instant at(String local)
    {
        return OffsetDateTime.parse(local + (local.length() == 16 ? ":00" : "") + "+05:30").toInstant();
    }
}
