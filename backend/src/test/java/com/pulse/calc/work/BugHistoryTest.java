package com.pulse.calc.work;

import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A row of the Bugs &amp; support period table (change bugs-support-live-redesign, design.md decision 6): bugs
 * that are the people's (the fixer's when fixed, else the assignee's) by the date they were created, their fixes
 * by the date they were resolved, tickets by the date they were opened.
 */
class BugHistoryTest
{

    @Test
    void bugsCountByCreationFixesByResolutionAndTicketsByDate()
    {
        List<JsonObject> bugs = List.of(
                // open, assigned to a: created in the period, High, Production
                bug("a", null, false, false, "High", "Production", "2026-09-03", null),
                // open, assigned to a, created before the period
                bug("a", null, false, false, "Medium", "Staging", "2026-08-30", null),
                // fixed by a, self-picked, resolved in the period
                bug("b", "a", true, true, "Low", "Staging", "2026-08-01", "2026-09-10"),
                // fixed by a, resolved before the period
                bug("b", "a", true, false, "Low", "Staging", "2026-08-01", "2026-08-20"),
                // created and fixed by a in the period
                bug("a", "a", true, false, "Low", "Staging", "2026-09-05", "2026-09-06"),
                // closed as Duplicate in the period: no fixer, never resolved for anyone
                bug("a", null, false, false, "Low", "Staging", "2026-08-01", "2026-09-07"),
                // fixed by b in the period, though a once had it: b's
                bug("a", "b", true, false, "High", "Production", "2026-09-02", "2026-09-08"));

        List<JsonObject> tickets = List.of(
                new JsonObject().put("personId", "a").put("openedOn", "2026-09-16").put("hours", 3.0),
                new JsonObject().put("personId", "a").put("openedOn", "2026-09-18").putNull("hours"),
                new JsonObject().put("personId", "b").put("openedOn", "2026-09-17").put("hours", 2.0));

        JsonObject row = BugStats.periodRow(Set.of("a"), bugs, tickets, LocalDate.parse("2026-09-01"), LocalDate.parse("2026-09-30"));

        assertEquals(2, row.getInteger("created"), "the open High bug and the one created and fixed by a");
        assertEquals(1, row.getInteger("high"));
        assertEquals(1, row.getInteger("prod"));
        assertEquals(2, row.getInteger("resolved"), "fixes resolved in the period, any code");
        assertEquals(1, row.getInteger("selfPicked"));
        assertEquals(2, row.getInteger("tickets"));
        assertEquals(3.0, row.getDouble("hours"), 1e-9);

        JsonObject team = BugStats.periodRow(Set.of("a", "b"), bugs, tickets, LocalDate.parse("2026-09-01"), LocalDate.parse("2026-09-30"));

        assertEquals(3, team.getInteger("created"), "each bug once, for its fixer or its assignee");
        assertEquals(3, team.getInteger("resolved"));
        assertEquals(3, team.getInteger("tickets"));
    }

    static JsonObject bug(String assignee, String fixer, boolean fixed, boolean selfPicked, String severity, String env,
                          String reported, String resolved)
    {
        return new JsonObject().put("assigneeId", assignee).put("fixedById", fixer).put("fixed", fixed).put("selfPicked", selfPicked)
                .put("severity", severity).put("environment", env).put("reportedOn", reported).put("resolvedOn", resolved)
                .put("status", resolved == null ? "Open" : "Resolved").put("reopenCount", 0);
    }
}
