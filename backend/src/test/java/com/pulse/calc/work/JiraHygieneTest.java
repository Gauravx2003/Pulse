package com.pulse.calc.work;

import com.pulse.calc.core.RuleCatalogue;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Task 2.1 (change jira-hygiene-and-slippage): {@link JiraHygiene} against each detection scenario of spec
 * work/jira-hygiene, plus an End Time that fails to parse, a holiday inside the grace period and a burst straddling
 * the burst window's edge. March 2026: Monday 2, 9 and 16 Mar; times are Asia/Kolkata. People are Person A–D, keys
 * {@code PROJ-*}; Jira accounts are {@code person.a} .. {@code person.d}.
 */
class JiraHygieneTest
{
    private static final String START_ID = "customfield_10200";

    private static final String END_ID = "customfield_10201";

    private static final String A = "person-a";

    private static final String B = "person-b";

    private static final String C = "person-c";

    private static final String D = "person-d";

    /** Long after every case: graces have ended. */
    private static final LocalDate LATER = LocalDate.parse("2026-03-20");

    private final List<JsonObject> issues = new ArrayList<>();

    private final List<JsonObject> events = new ArrayList<>();

    private final JsonArray holidays = new JsonArray();

    private int seq;

    // ------------------------------------------------------------------ end-date slippage

    @Test
    void movedEarlierIsNoPush()
    {
        issue("i12", "PROJ-12", A);

        end("i12", "2026-03-05T10:00", null, "17/Mar/26 11:00 PM", "person.a");
        end("i12", "2026-03-06T10:00", "17/Mar/26 11:00 PM", "15/Mar/26 11:00 PM", "person.a");

        JsonObject slip = slippage(detect(), "i12");

        assertEquals(0, slip.getInteger("pushCount"));
        assertTrue(rows(detect(), JiraHygiene.END_PUSH).isEmpty());
    }

    @Test
    void clearedAndSetAgainIsOnePush()
    {
        issue("i12", "PROJ-12", A);

        end("i12", "2026-03-05T10:00", "10/Mar/26 11:00 PM", "", "person.a");
        end("i12", "2026-03-06T10:00", null, "14/Mar/26 11:00 PM", "person.a");

        JsonObject slip = slippage(detect(), "i12");

        assertEquals(1, slip.getInteger("pushCount"));
        assertEquals(4, slip.getLong("daysPushed"));
        assertEquals("2026-03-10T23:00+05:30", slip.getString("originalDevEnd"));

        JsonObject push = slip.getJsonArray("pushes").getJsonObject(0);

        assertEquals("2026-03-10T23:00+05:30", push.getString("from"));
        assertEquals("2026-03-14T23:00+05:30", push.getString("to"));
    }

    /** Pulled in from 7 Dec to 9 Nov, then out to 23 Nov: still within the promised 7 Dec, so a re-plan, not a push. */
    @Test
    void aReplanWithinThePromisedDateIsNoPush()
    {
        issue("i12", "PROJ-12", A);

        end("i12", "2026-11-17T10:06", null, "07/Dec/26 10:06 PM", "person.a");
        end("i12", "2026-11-18T12:22", "07/Dec/26 10:06 PM", "09/Nov/26 10:06 PM", "person.a");
        end("i12", "2026-11-18T12:25", "09/Nov/26 10:06 PM", "23/Nov/26 10:06 PM", "person.a");

        JsonObject slip = slippage(detect(), "i12");

        assertEquals(0, slip.getInteger("pushCount"));
        assertEquals(0, slip.getLong("daysPushed"));
        assertTrue(slip.getJsonArray("pushes").isEmpty());
        assertEquals("2026-12-07T22:06+05:30", slip.getString("originalDevEnd"));
        assertEquals("2026-11-23T22:06+05:30", slip.getString("currentDevEnd"));
        assertTrue(rows(detect(), JiraHygiene.END_PUSH).isEmpty());
    }

    /** Past the latest date promised, the push counts from that date, not from the pulled-in value before it. */
    @Test
    void aPushPastThePromisedDateCountsFromIt()
    {
        issue("i12", "PROJ-12", A);

        end("i12", "2026-11-17T10:06", null, "07/Dec/26 10:06 PM", "person.a");
        end("i12", "2026-11-18T12:22", "07/Dec/26 10:06 PM", "09/Nov/26 10:06 PM", "person.a");
        end("i12", "2026-11-18T12:25", "09/Nov/26 10:06 PM", "14/Dec/26 10:06 PM", "person.a");

        JsonObject slip = slippage(detect(), "i12");

        assertEquals(1, slip.getInteger("pushCount"));
        assertEquals(7, slip.getLong("daysPushed"));

        JsonObject push = slip.getJsonArray("pushes").getJsonObject(0);

        assertEquals("2026-12-07T22:06+05:30", push.getString("from"));
        assertEquals("2026-12-14T22:06+05:30", push.getString("to"));

        // before the promised 7 Dec: not late; no comment that day: silent
        assertFalse(push.getBoolean("late"));
        assertTrue(push.getBoolean("silent"));
    }

    /** A first date entered after it had passed was never a deadline: pushing from it is not late. */
    @Test
    void aDateAlreadyPastWhenEnteredCannotMakeThePushLate()
    {
        issue("i12", "PROJ-12", A);

        end("i12", "2026-03-05T10:00", null, "01/Mar/26 11:00 PM", "person.a");
        end("i12", "2026-03-06T10:00", "01/Mar/26 11:00 PM", "10/Mar/26 11:00 PM", "person.a");
        comment("i12", "2026-03-06T11:00", "person.a");

        JsonObject slip = slippage(detect(), "i12");

        assertEquals(1, slip.getInteger("pushCount"));
        assertEquals(0, slip.getInteger("latePushCount"));

        JsonObject push = slip.getJsonArray("pushes").getJsonObject(0);

        assertFalse(push.getBoolean("late"));
        assertTrue(push.getBoolean("fromPastWhenEntered"));

        // with a comment that day it is neither late nor silent, and still a violation
        JsonObject row = only(rows(detect(), JiraHygiene.END_PUSH));

        assertFalse(row.getJsonObject("detail").getBoolean("late"), "a push is a violation, commented or not");
        assertFalse(row.getJsonObject("detail").getBoolean("silent"));
    }

    /** A date that was still ahead when entered and then passed makes the next push late, as before. */
    @Test
    void aDateThatPassedAfterItWasEnteredStillMakesThePushLate()
    {
        issue("i12", "PROJ-12", A);

        end("i12", "2026-03-02T10:00", null, "05/Mar/26 11:00 PM", "person.a");
        end("i12", "2026-03-09T10:00", "05/Mar/26 11:00 PM", "12/Mar/26 11:00 PM", "person.a");

        JsonObject push = slippage(detect(), "i12").getJsonArray("pushes").getJsonObject(0);

        assertTrue(push.getBoolean("late"));
        assertFalse(push.containsKey("fromPastWhenEntered"));
    }

    /** An ignored year typo does not raise the promised date: the corrected later push counts from the real one. */
    @Test
    void anIgnoredTypoDoesNotRaiseThePromisedDate()
    {
        issue("i12", "PROJ-12", A);

        end("i12", "2026-03-02T10:00", null, "10/Mar/26 11:00 PM", "person.a");
        end("i12", "2026-03-03T10:00", "10/Mar/26 11:00 PM", "10/Mar/27 11:00 PM", "person.a");
        end("i12", "2026-03-03T10:05", "10/Mar/27 11:00 PM", "10/Mar/26 11:00 PM", "person.a");
        end("i12", "2026-03-04T10:00", "10/Mar/26 11:00 PM", "14/Mar/26 11:00 PM", "person.a");

        JsonObject slip = slippage(detect(), "i12");

        assertEquals(1, slip.getInteger("ignoredPushCount"));
        assertEquals(1, slip.getInteger("pushCount"));
        assertEquals(4, slip.getLong("daysPushed"));
        assertEquals("2026-03-10T23:00+05:30", slip.getJsonArray("pushes").getJsonObject(1).getString("from"));
    }

    @Test
    void lateAndSilentPush()
    {
        issue("i12", "PROJ-12", A);

        end("i12", "2026-03-12T10:00", "10/Mar/26 11:00 PM", "17/Mar/26 11:00 PM", "person.a");
        comment("i12", "2026-03-13T10:00", "person.a");

        JsonObject out = detect();

        JsonObject slip = slippage(out, "i12");

        assertEquals("2026-03-10T23:00+05:30", slip.getString("originalDevEnd"));
        assertEquals(1, slip.getInteger("pushCount"));
        assertEquals(7, slip.getLong("daysPushed"));
        assertEquals(1, slip.getInteger("latePushCount"));
        assertEquals(1, slip.getInteger("silentPushCount"));

        JsonObject row = only(rows(out, JiraHygiene.END_PUSH));

        assertEquals(A, row.getString("personId"));
        assertEquals("person.a", row.getString("actorAccountId"));
        assertEquals("2026-03-12", row.getString("day"));
        assertTrue(row.getString("occurrenceKey").startsWith("end_push:PROJ-12|"));
        assertNull(row.getString("ignoredReason"));

        JsonObject detail = row.getJsonObject("detail");

        assertTrue(detail.getBoolean("late"));
        assertTrue(detail.getBoolean("silent"));
        assertEquals(7, detail.getLong("days"));
        assertEquals(1, detail.getInteger("pushNo"));
    }

    @Test
    void pushWithAReasonIsStillAViolation()
    {
        issue("i12", "PROJ-12", A);

        end("i12", "2026-03-08T11:00", "10/Mar/26 11:00 PM", "13/Mar/26 11:00 PM", "person.a");
        comment("i12", "2026-03-08T16:00", "person.a", "Waiting on the API team");

        JsonObject out = detect();

        JsonObject slip = slippage(out, "i12");

        assertEquals(1, slip.getInteger("pushCount"));
        assertEquals(0, slip.getInteger("latePushCount"));
        assertEquals(0, slip.getInteger("silentPushCount"));

        JsonObject push = slip.getJsonArray("pushes").getJsonObject(0);

        assertFalse(push.getBoolean("late"));
        assertFalse(push.getBoolean("silent"));
        assertEquals("Waiting on the API team", push.getString("comment"), "the comment is the reason");
        JsonObject row = only(rows(out, JiraHygiene.END_PUSH));

        assertEquals("Waiting on the API team", row.getJsonObject("detail").getString("comment"),
                "an on-time push with a comment is still a violation; its comment shows as the reason");
        assertNull(row.getString("ignoredReason"), "it counts");
    }

    @Test
    void aCommentBySomeoneElseOrAnotherDayLeavesThePushSilent()
    {
        issue("i12", "PROJ-12", A);

        end("i12", "2026-03-08T11:00", "10/Mar/26 11:00 PM", "13/Mar/26 11:00 PM", "person.a");
        comment("i12", "2026-03-08T12:00", "person.b");
        comment("i12", "2026-03-09T00:30", "person.a");

        assertEquals(1, slippage(detect(), "i12").getInteger("silentPushCount"));
    }

    @Test
    void pushedTwiceSumsTheDays()
    {
        issue("i120", "PROJ-120", A);

        end("i120", "2026-03-09T10:00", "10/Mar/26 11:00 PM", "17/Mar/26 11:00 PM", "person.a");
        comment("i120", "2026-03-09T10:05", "person.a");
        end("i120", "2026-03-16T10:00", "17/Mar/26 11:00 PM", "24/Mar/26 11:00 PM", "person.a");
        comment("i120", "2026-03-16T10:05", "person.a");

        JsonObject slip = slippage(detect(), "i120");

        assertEquals(2, slip.getInteger("pushCount"));
        assertEquals(14, slip.getLong("daysPushed"));
        assertEquals("2026-03-10T23:00+05:30", slip.getString("originalDevEnd"));
        assertEquals("2026-03-24T23:00+05:30", slip.getString("currentDevEnd"));
        assertEquals(2, slip.getJsonArray("pushes").getJsonObject(1).getInteger("pushNo"));
    }

    @Test
    void yearTypoIsIgnored()
    {
        issue("i103", "PROJ-103", A);

        end("i103", "2026-03-05T10:00", "13/Jan/26 11:00 PM", "13/Jan/27 11:00 PM", "person.a");

        JsonObject out = detect();

        JsonObject slip = slippage(out, "i103");

        assertEquals(0, slip.getInteger("pushCount"), "adds no push");
        assertEquals(0, slip.getLong("daysPushed"), "adds no days");
        assertEquals(1, slip.getInteger("ignoredPushCount"));
        assertEquals(JiraHygiene.TYPO, slip.getJsonArray("pushes").getJsonObject(0).getString("ignoredReason"));

        // the push was silent: it is listed, marked ignored
        assertEquals(JiraHygiene.TYPO, only(rows(out, JiraHygiene.END_PUSH)).getString("ignoredReason"));
    }

    @Test
    void anEndTimeThatFailsToParseIsSkippedAndReported()
    {
        issue("i12", "PROJ-12", A);

        end("i12", "2026-03-05T10:00", "10/Mar/26 11:00 PM", "sometime next week", "person.a");
        end("i12", "2026-03-06T10:00", "sometime next week", "12/Mar/26 11:00 PM", "person.a");

        JsonObject out = detect();

        JsonObject slip = slippage(out, "i12");

        assertEquals(1, slip.getInteger("pushCount"), "compared with the last value that parsed");
        assertEquals(2, slip.getLong("daysPushed"));
        assertEquals(2, out.getJsonArray("unparsed").size(), out.encode());
    }

    // ------------------------------------------------------------------ bursts

    @Test
    void bulkCleanupIsIgnored()
    {
        for (int n = 40; n <= 43; n++)
        {
            issue("i" + n, "PROJ-" + n, B);

            status("i" + n, "2026-03-11T10:31:0" + (n - 40), "To Do", "In Progress", "person.b");
            status("i" + n, "2026-03-11T10:31:1" + (n - 40), "In Progress", "Done", "person.b");
        }

        JsonObject out = detect();

        JsonArray violations = out.getJsonArray("violations");

        assertFalse(violations.isEmpty(), "the moves are listed");

        for (Object v : violations)
        {
            JsonObject row = (JsonObject) v;

            assertEquals(JiraHygiene.BURST, row.getString("ignoredReason"), row.encode());
        }

        assertTrue(rows(out, JiraHygiene.WIP_EXCESS).isEmpty(), "burst moves never count toward WIP");
    }

    @Test
    void aBurstStraddlingTheWindowEdge()
    {
        // Person B touches 4 issues at 0 s, 30 s, 60 s (inclusive edge) and 75 s: [0..60] holds 3 issues, and
        // [30..75] holds 3 too, so the change at 75 s, outside the first window, is in the burst as well
        String[] at = {"10:00:00", "10:00:30", "10:01:00", "10:01:15"};

        for (int n = 0; n < at.length; n++)
        {
            issue("b" + n, "PROJ-5" + n, B);

            status("b" + n, "2026-03-11T" + at[n], "In Progress", "Done", "person.b");
        }

        // Person C touches 3 issues at 0 s, 40 s and 61 s: no window of 60 s holds 3, so no burst
        String[] spread = {"10:00:00", "10:00:40", "10:01:01"};

        for (int n = 0; n < spread.length; n++)
        {
            issue("c" + n, "PROJ-6" + n, C);

            status("c" + n, "2026-03-11T" + spread[n], "In Progress", "Done", "person.c");
        }

        JsonObject out = detect();

        for (JsonObject row : rows(out, JiraHygiene.END_MISSING))
        {
            String expected = row.getString("personId").equals(B) ? JiraHygiene.BURST : null;

            assertEquals(expected, row.getString("ignoredReason"), row.encode());
        }

        assertEquals(7, rows(out, JiraHygiene.END_MISSING).size());
    }

    // ------------------------------------------------------------------ Missing Start / End Time

    @Test
    void startFilledWithinGraceRaisesNothing()
    {
        issue("i7", "PROJ-7", A);

        status("i7", "2026-03-09T10:00", "To Do", "In Progress", "person.a");
        start("i7", "2026-03-10T09:30", null, "09/Mar/26 10:00 AM", "person.a");

        assertTrue(rows(detect(), JiraHygiene.START_MISSING).isEmpty());
    }

    @Test
    void startNeverFilledIsRaisedAfterTheGrace()
    {
        issue("i7", "PROJ-7", A);

        status("i7", "2026-03-09T10:00", "To Do", "In Progress", "person.a");

        // Tuesday: the grace (1 working day, Tuesday) still runs
        assertTrue(rows(detect(LocalDate.parse("2026-03-10"), "17:00"), JiraHygiene.START_MISSING).isEmpty());

        // Wednesday: still empty, raised for the move, by the next recompute without any sync
        JsonObject row = only(rows(detect(LocalDate.parse("2026-03-11"), "09:00"), JiraHygiene.START_MISSING));

        assertEquals(A, row.getString("personId"));
        assertEquals("2026-03-09", row.getString("day"));
        assertEquals("2026-03-11T00:00+05:30", row.getJsonObject("detail").getString("graceUntil"));
    }

    @Test
    void aHolidayInsideTheGraceExtendsIt()
    {
        holidays.add(new JsonObject().put("date", "2026-03-10").put("name", "Holiday"));

        issue("i7", "PROJ-7", A);

        status("i7", "2026-03-09T10:00", "To Do", "In Progress", "person.a");

        // Tuesday is a holiday, so the grace day is Wednesday
        assertTrue(rows(detect(LocalDate.parse("2026-03-11"), "17:00"), JiraHygiene.START_MISSING).isEmpty());

        JsonObject row = only(rows(detect(LocalDate.parse("2026-03-12"), "09:00"), JiraHygiene.START_MISSING));

        assertEquals("2026-03-12T00:00+05:30", row.getJsonObject("detail").getString("graceUntil"));
    }

    @Test
    void aStartFilledAfterTheViolationRemovesIt()
    {
        issue("i7", "PROJ-7", A);

        status("i7", "2026-03-09T10:00", "To Do", "In Progress", "person.a");
        start("i7", "2026-03-13T10:00", null, "09/Mar/26 10:00 AM", "person.a");

        assertTrue(rows(detect(), JiraHygiene.START_MISSING).isEmpty());
    }

    @Test
    void doneWithoutEndTime()
    {
        issue("i8", "PROJ-8", A);

        status("i8", "2026-03-06T10:00", "In Review", "Done", "person.a");

        JsonObject row = only(rows(detect(), JiraHygiene.END_MISSING));

        assertEquals("In Review", row.getJsonObject("detail").getString("from"));
        assertEquals("Done", row.getJsonObject("detail").getString("to"));
    }

    @Test
    void anEndSavedWithTheTransitionRaisesNothing()
    {
        // Jira saves the transition screen's End Time (Dev) as its own changelog entry, a moment after the status
        issue("i8", "PROJ-8", A);

        status("i8", "2026-03-06T12:07:40.363", "In Progress", "Done", "person.a");
        end("i8", "2026-03-06T12:07:40.658", null, "06/Mar/26 12:07 PM", "person.a");

        assertTrue(rows(detect(), JiraHygiene.END_MISSING).isEmpty());
    }

    @Test
    void anEndFilledWithinFifteenMinutesRaisesNothingEvenIfClearedLater()
    {
        issue("i8", "PROJ-8", A);

        status("i8", "2026-03-06T10:00", "In Progress", "In QA", "person.a");
        end("i8", "2026-03-06T10:14:59", null, "06/Mar/26 10:00 AM", "person.a");
        end("i8", "2026-03-09T10:00", "06/Mar/26 10:00 AM", null, "person.b");

        assertTrue(rows(detect(), JiraHygiene.END_MISSING).isEmpty(), "filled within the grace of the move");
    }

    @Test
    void anEndFilledAfterTheGraceAndClearedAgainIsRaised()
    {
        issue("i8", "PROJ-8", A);

        status("i8", "2026-03-06T10:00", "In Progress", "Done", "person.a");
        end("i8", "2026-03-06T10:16", null, "06/Mar/26 10:00 AM", "person.a");
        end("i8", "2026-03-09T10:00", "06/Mar/26 10:00 AM", null, "person.b");

        JsonObject row = only(rows(detect(), JiraHygiene.END_MISSING));

        assertEquals(A, row.getString("personId"));
        assertEquals("2026-03-06", row.getString("day"));
    }

    @Test
    void anEndFilledLaterRemovesTheViolation()
    {
        // filled two days after the move, in the changelog only, or only on the issue (its Dev interval)
        issue("i8", "PROJ-8", A);

        status("i8", "2026-03-06T10:00", "In Progress", "Done", "person.a");
        end("i8", "2026-03-09T10:00", null, "06/Mar/26 10:00 AM", "person.a");

        issue("i9", "PROJ-9", A, null, "2026-03-06T10:00+05:30");

        status("i9", "2026-03-06T10:00", "In Progress", "Done", "person.a");
        end("i9", "2026-03-06T09:00", "05/Mar/26 06:00 PM", null, "person.a");

        assertTrue(rows(detect(), JiraHygiene.END_MISSING).isEmpty());
    }

    @Test
    void aStartSavedWithTheTransitionRaisesNothing()
    {
        issue("i7", "PROJ-7", A);

        status("i7", "2026-03-09T12:07:39.825", "To Do", "In Progress", "person.a");
        start("i7", "2026-03-09T12:07:40.060", null, "09/Mar/26 12:02 PM", "person.a");

        assertTrue(rows(detect(LocalDate.parse("2026-03-09"), "12:10"), JiraHygiene.START_MISSING).isEmpty(), "during the grace");
        assertTrue(rows(detect(), JiraHygiene.START_MISSING).isEmpty(), "after it");
    }

    @Test
    void fromAbortedOrWithAnEndRaisesNoMissingEnd()
    {
        issue("i8", "PROJ-8", A);

        status("i8", "2026-03-06T10:00", "Aborted", "Done", "person.a");

        issue("i9", "PROJ-9", A, null, "2026-03-10T23:00+05:30");

        status("i9", "2026-03-06T10:00", "In Progress", "In QA", "person.a");

        assertTrue(rows(detect(), JiraHygiene.END_MISSING).isEmpty());
    }

    @Test
    void aValueSetAtCreationIsTheValueAtTheMove()
    {
        // created with a Start Time that the changelog never changed: the current value is the value at the move
        issue("i9", "PROJ-9", A, "2026-03-09T10:00+05:30", null);

        status("i9", "2026-03-09T10:00", "To Do", "In Progress", "person.a");

        // and a Start Time changed later: its old value was there at creation
        issue("i10", "PROJ-10", A);

        status("i10", "2026-03-09T10:00", "To Do", "In Progress", "person.a");
        start("i10", "2026-03-12T10:00", "09/Mar/26 10:00 AM", "09/Mar/26 11:00 AM", "person.a");

        assertTrue(rows(detect(), JiraHygiene.START_MISSING).isEmpty());
    }

    @Test
    void aFieldWithoutAnIdIsMatchedByItsDisplayName()
    {
        issue("i12", "PROJ-12", A);

        events.add(event("i12", "2026-03-12T10:00", "field_change", JiraHygiene.DEV_END_NAME, null,
                "10/Mar/26 11:00 PM", "17/Mar/26 11:00 PM", "person.a"));

        // an item with another field's id is not End Time (Dev), whatever its name
        events.add(event("i12", "2026-03-13T10:00", "field_change", JiraHygiene.DEV_END_NAME, "customfield_99999",
                "17/Mar/26 11:00 PM", "27/Mar/26 11:00 PM", "person.a"));

        assertEquals(1, slippage(detect(), "i12").getInteger("pushCount"));
    }

    // ------------------------------------------------------------------ workflow anomalies

    @Test
    void toDoToDone()
    {
        issue("i111", "PROJ-111", D, null, "2026-03-04T18:00+05:30");

        status("i111", "2026-03-04T18:05", "To Do", "Done", "person.d");

        JsonObject out = detect();

        assertEquals(D, only(rows(out, JiraHygiene.TODO_DONE)).getString("personId"));
        assertTrue(rows(out, JiraHygiene.END_MISSING).isEmpty(), "End was set");
    }

    @Test
    void reopenedIsNotASendBack()
    {
        issue("i20", "PROJ-20", A, "2026-03-02T10:00+05:30", "2026-03-10T23:00+05:30");

        status("i20", "2026-03-05T10:00", "In Progress", "Done", "person.a");
        status("i20", "2026-03-09T10:00", "Done", "In Progress", "person.a");

        JsonObject out = detect();

        assertEquals(1, rows(out, JiraHygiene.REOPENED).size());
        assertTrue(rows(out, JiraHygiene.QA_SEND_BACK).isEmpty());
    }

    @Test
    void aMoveToReopenedOrOutOfResolvedIsReopened()
    {
        issue("i23", "PROJ-23", A, "2026-03-02T10:00+05:30", "2026-03-10T23:00+05:30");

        status("i23", "2026-03-05T10:00", "In QA", "Reopened", "person.a");
        status("i23", "2026-03-06T10:00", "Resolved", "To Do", "person.a");
        status("i23", "2026-03-07T10:00", "Done", "Aborted", "person.a");

        assertEquals(2, rows(detect(), JiraHygiene.REOPENED).size(), "→ Aborted is not a reopen");
    }

    @Test
    void qaSendBackIsNotReopened()
    {
        issue("i21", "PROJ-21", A, "2026-03-02T10:00+05:30", "2026-03-10T23:00+05:30");

        status("i21", "2026-03-06T10:00", "In QA", "In Progress", "person.a");

        JsonObject out = detect();

        assertEquals(1, rows(out, JiraHygiene.QA_SEND_BACK).size());
        assertTrue(rows(out, JiraHygiene.REOPENED).isEmpty());
    }

    @Test
    void waitingWithACommentRaisesNothing()
    {
        issue("i22", "PROJ-22", A);

        status("i22", "2026-03-02T15:00", "In Progress", "Waiting", "person.a");
        comment("i22", "2026-03-02T18:00", "person.a");

        assertTrue(rows(detect(), JiraHygiene.BLOCKED_NO_COMMENT).isEmpty());
    }

    @Test
    void waitingWithTheOnlyCommentOutside24HoursIsRaised()
    {
        issue("i114", "PROJ-114", A);

        status("i114", "2026-03-02T15:00", "In Progress", "Waiting", "person.a");
        comment("i114", "2026-03-04T16:00", "person.a");

        assertEquals(1, rows(detect(), JiraHygiene.BLOCKED_NO_COMMENT).size());
    }

    // ------------------------------------------------------------------ WIP

    @Test
    void aRunOfDaysIsOneViolation()
    {
        // 4 stories In Progress Monday to Wednesday; two leave on Wednesday evening, so Thursday has 2 (a stay
        // counts on every day it touches)
        for (int n = 1; n <= 4; n++)
        {
            issue("w" + n, "PROJ-11" + n, C);

            status("w" + n, "2026-03-09T09:0" + n, "To Do", "In Progress", "person.c");
        }

        status("w1", "2026-03-11T18:00", "In Progress", "In QA", "person.c");
        status("w2", "2026-03-11T19:00", "In Progress", "In QA", "person.c");

        JsonObject row = only(rows(detect(LocalDate.parse("2026-03-12"), "17:00"), JiraHygiene.WIP_EXCESS));

        assertEquals(C, row.getString("personId"));
        assertEquals("wip_excess:" + C + ":2026-03-09", row.getString("occurrenceKey"));
        assertNull(row.getString("issueId"));

        JsonObject detail = row.getJsonObject("detail");

        assertEquals("2026-03-09", detail.getString("firstDay"));
        assertEquals("2026-03-11", detail.getString("lastDay"));
        assertEquals(4, detail.getInteger("peak"));
        assertEquals(new JsonArray().add("PROJ-111").add("PROJ-112").add("PROJ-113").add("PROJ-114"),
                detail.getJsonArray("keys"));
    }

    @Test
    void aWeekendDoesNotBreakARun()
    {
        for (int n = 1; n <= 3; n++)
        {
            issue("w" + n, "PROJ-11" + n, C);

            status("w" + n, "2026-03-12T09:0" + n, "To Do", "In Progress", "person.c");
            status("w" + n, "2026-03-16T18:00", "In Progress", "In QA", "person.c");
        }

        JsonObject detail = only(rows(detect(), JiraHygiene.WIP_EXCESS)).getJsonObject("detail");

        assertEquals("2026-03-12", detail.getString("firstDay"));
        assertEquals("2026-03-16", detail.getString("lastDay"), "Thursday, Friday and Monday");
    }

    @Test
    void subTasksNeverCount()
    {
        issue("s1", "PROJ-131", C);
        issue("s2", "PROJ-132", C);

        for (int n = 3; n <= 7; n++)
        {
            issues.add(issueRow("s" + n, "PROJ-13" + n, C, null, null).put("issueType", "Sub-task"));
        }

        for (int n = 1; n <= 7; n++)
        {
            status("s" + n, "2026-03-09T09:0" + n, "To Do", "In Progress", "person.c");
        }

        assertTrue(rows(detect(LocalDate.parse("2026-03-09"), "17:00"), JiraHygiene.WIP_EXCESS).isEmpty());
    }

    @Test
    void anOpenStayCountsUpToToday()
    {
        for (int n = 1; n <= 3; n++)
        {
            issue("w" + n, "PROJ-11" + n, C);

            status("w" + n, "2026-03-09T09:0" + n, "To Do", "In Progress", "person.c");
        }

        JsonObject detail = only(rows(detect(LocalDate.parse("2026-03-10"), "17:00"), JiraHygiene.WIP_EXCESS))
                .getJsonObject("detail");

        assertEquals("2026-03-10", detail.getString("lastDay"), "nothing after today");
    }

    @Test
    void aChangedIssueSetStartsANewRowWithOnlyItsOwnKeys()
    {
        // PROJ-111..113 Monday to Wednesday (9-11 Mar); PROJ-113 moves on Wednesday evening and PROJ-114 comes in on
        // Thursday, so Thursday and Friday hold another set
        for (int n = 1; n <= 3; n++)
        {
            issue("w" + n, "PROJ-11" + n, C);

            status("w" + n, "2026-03-09T09:0" + n, "To Do", "In Progress", "person.c");
        }

        status("w3", "2026-03-11T18:00", "In Progress", "In QA", "person.c");
        issue("w4", "PROJ-114", C);
        status("w4", "2026-03-12T09:00", "To Do", "In Progress", "person.c");

        status("w1", "2026-03-13T18:00", "In Progress", "In QA", "person.c");

        List<JsonObject> out = rows(detect(LocalDate.parse("2026-03-16"), "17:00"), JiraHygiene.WIP_EXCESS);

        assertEquals(2, out.size(), out.toString());

        JsonObject first = detail(out, "2026-03-09");

        assertEquals("2026-03-11", first.getString("lastDay"));
        assertEquals(3, first.getInteger("peak"));
        assertEquals(new JsonArray().add("PROJ-111").add("PROJ-112").add("PROJ-113"), first.getJsonArray("keys"));

        JsonObject second = detail(out, "2026-03-12");

        assertEquals("2026-03-13", second.getString("lastDay"));
        assertEquals(new JsonArray().add("PROJ-111").add("PROJ-112").add("PROJ-114"), second.getJsonArray("keys"));
    }

    @Test
    void theKeysAreAlwaysThoseOfTheRowsDaysNeverTheWholeHistory()
    {
        // 3 issues held all along, a fourth for one day in the middle: three rows, none listing more than its peak
        for (int n = 1; n <= 3; n++)
        {
            issue("w" + n, "PROJ-11" + n, C);

            status("w" + n, "2026-03-09T09:0" + n, "To Do", "In Progress", "person.c");
        }

        issue("w4", "PROJ-114", C);
        status("w4", "2026-03-10T09:00", "To Do", "In Progress", "person.c");
        status("w4", "2026-03-10T18:00", "In Progress", "In QA", "person.c");

        List<JsonObject> out = rows(detect(LocalDate.parse("2026-03-11"), "17:00"), JiraHygiene.WIP_EXCESS);

        assertEquals(3, out.size(), out.toString());

        for (JsonObject row : out)
        {
            JsonObject d = row.getJsonObject("detail");

            assertEquals(d.getInteger("peak"), d.getJsonArray("keys").size(), d.encode());
        }

        assertEquals(4, detail(out, "2026-03-10").getInteger("peak"));
    }

    @Test
    void aDipUnderTheLimitEndsARowEvenForTheSameIssues()
    {
        for (int n = 1; n <= 3; n++)
        {
            issue("w" + n, "PROJ-11" + n, C);

            status("w" + n, "2026-03-09T09:0" + n, "To Do", "In Progress", "person.c");
        }

        // PROJ-113 out on Tuesday only
        status("w3", "2026-03-09T19:00", "In Progress", "In QA", "person.c");
        status("w3", "2026-03-11T09:00", "In QA", "In Progress", "person.c");

        assertEquals(2, rows(detect(LocalDate.parse("2026-03-11"), "17:00"), JiraHygiene.WIP_EXCESS).size());
    }

    @Test
    void aStreakIsSplitAtTheMonthSoOldHistoryNeverFoldsIntoOneRow()
    {
        // the same 3 issues from Thursday 26 Feb to Tuesday 3 Mar
        for (int n = 1; n <= 3; n++)
        {
            issue("w" + n, "PROJ-11" + n, C);

            status("w" + n, "2026-02-26T09:0" + n, "To Do", "In Progress", "person.c");
        }

        List<JsonObject> out = rows(detect(LocalDate.parse("2026-03-03"), "17:00"), JiraHygiene.WIP_EXCESS);

        assertEquals(2, out.size(), out.toString());
        assertEquals("2026-02-27", detail(out, "2026-02-26").getString("lastDay"));
        assertEquals("2026-03-03", detail(out, "2026-03-02").getString("lastDay"));
    }

    private static JsonObject detail(List<JsonObject> rows, String firstDay)
    {
        return rows.stream().map(r -> r.getJsonObject("detail")).filter(d -> firstDay.equals(d.getString("firstDay")))
                .findFirst().orElseThrow(() -> new AssertionError("no row from " + firstDay + ": " + rows));
    }

    // ------------------------------------------------------------------ attribution

    @Test
    void aPushStaysWithTheAssigneeAtTheTime()
    {
        issue("i30", "PROJ-30", B);

        end("i30", "2026-03-11T10:00", "10/Mar/26 11:00 PM", "18/Mar/26 11:00 PM", "person.a");
        assign("i30", "2026-03-12T10:00", A, B);

        JsonObject row = only(rows(detect(), JiraHygiene.END_PUSH));

        assertEquals(A, row.getString("personId"), "Person A held it at the push");
        assertEquals("person.a", row.getString("actorAccountId"));
    }

    @Test
    void anUnmatchedAssigneeRaisesNothing()
    {
        issue("i31", "PROJ-31", "someone-unlinked");

        status("i31", "2026-03-04T18:05", "To Do", "Done", "person.x");

        assertTrue(detect().getJsonArray("violations").isEmpty());
    }

    @Test
    void theHygieneRulesReadTheirDefaultsOnAnOldRuleVersion()
    {
        JsonObject h = JiraHygiene.hygieneRules(new JsonObject().put("staleDays", 2));

        assertEquals(3, h.getInteger("wipLimit"));
        assertEquals(1, h.getInteger("startGraceDays"));
        assertEquals(60, h.getInteger("burstSeconds"));
    }

    // ------------------------------------------------------------------ helpers

    private JsonObject detect()
    {
        return detect(LATER, "12:00");
    }

    private JsonObject detect(LocalDate today, String time)
    {
        JsonObject people = new JsonObject();

        for (String p : List.of(A, B, C, D))
        {
            people.put(p, new JsonObject());
        }

        JsonObject data = new JsonObject()
                .put("issues", new JsonArray(new ArrayList<>(issues)))
                .put("events", new JsonArray(new ArrayList<>(events)))
                .put("people", people)
                .put("holidays", holidays)
                .put("fields", new JsonObject().put("devStart", START_ID).put("devEnd", END_ID));

        Instant now = LocalDateTime.parse(today + "T" + time).atZone(JiraHygiene.ZONE).toInstant();

        return JiraHygiene.detect(data, RuleCatalogue.defaults(), today, now);
    }

    private static List<JsonObject> rows(JsonObject out, String rule)
    {
        List<JsonObject> list = new ArrayList<>();

        for (Object v : out.getJsonArray("violations"))
        {
            if (rule.equals(((JsonObject) v).getString("rule")))
            {
                list.add((JsonObject) v);
            }
        }

        return list;
    }

    private static JsonObject only(List<JsonObject> rows)
    {
        assertEquals(1, rows.size(), rows.toString());

        return rows.get(0);
    }

    private static JsonObject slippage(JsonObject out, String issueId)
    {
        for (Object s : out.getJsonArray("slippage"))
        {
            if (issueId.equals(((JsonObject) s).getString("issueId")))
            {
                return (JsonObject) s;
            }
        }

        assertNotNull(null, "no slippage for " + issueId + ": " + out.encode());

        return null;
    }

    private void issue(String id, String key, String assignee)
    {
        issue(id, key, assignee, null, null);
    }

    private void issue(String id, String key, String assignee, String devStart, String devEnd)
    {
        issues.add(issueRow(id, key, assignee, devStart, devEnd));
    }

    private static JsonObject issueRow(String id, String key, String assignee, String devStart, String devEnd)
    {
        return new JsonObject()
                .put("id", id)
                .put("key", key)
                .put("issueType", "Story")
                .put("assigneeId", assignee)
                .put("devStart", devStart)
                .put("devEnd", devEnd);
    }

    private void status(String issue, String at, String from, String to, String actor)
    {
        events.add(event(issue, at, "transition", "status", null, from, to, actor));
    }

    private void end(String issue, String at, String from, String to, String actor)
    {
        events.add(event(issue, at, "field_change", JiraHygiene.DEV_END_NAME, END_ID, from, to, actor));
    }

    private void start(String issue, String at, String from, String to, String actor)
    {
        events.add(event(issue, at, "field_change", JiraHygiene.DEV_START_NAME, START_ID, from, to, actor));
    }

    private void comment(String issue, String at, String actor)
    {
        comment(issue, at, actor, "An update");
    }

    private void comment(String issue, String at, String actor, String body)
    {
        events.add(event(issue, at, "comment", null, null, null, body, actor));
    }

    private void assign(String issue, String at, String fromPerson, String toPerson)
    {
        events.add(event(issue, at, "assignee_change", "assignee", null, null, null, "person.a")
                .put("fromPerson", fromPerson)
                .put("toPerson", toPerson));
    }

    private JsonObject event(String issue, String at, String kind, String field, String fieldId, String from, String to,
                             String actor)
    {
        String key = issues.stream().filter(i -> i.getString("id").equals(issue)).findFirst()
                .map(i -> i.getString("key")).orElse(issue);

        seq++;

        return new JsonObject()
                .put("id", "e" + seq)
                .put("issueId", issue)
                .put("externalId", key + "|h" + seq + ".0")
                .put("occurredAt", (at.length() == 16 ? at + ":00" : at) + "+05:30")
                .put("kind", kind)
                .put("field", field)
                .put("fieldId", fieldId)
                .put("fromValue", from)
                .put("toValue", to)
                .put("actorAccountId", actor);
    }
}
