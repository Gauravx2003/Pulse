package com.pulse.calc.work;

import com.pulse.calc.core.CalcService;
import com.pulse.calc.core.FormulaRegistry;
import com.pulse.calc.core.PulseClock;
import com.pulse.calc.core.ResultGuard;
import com.pulse.testsupport.TestApi;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.Clock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code work.cultureInputs} on the Jira parameters of change culture-values-real-stack (task 3.1) and the TFS ones
 * (task 3.2): the demo seed for Priya ({@code ps}) in Q3 2026, plus a few live Jira issues written here. Fixtures are
 * anonymized: issues PROJ-n.
 */
class WorkCultureInputsTest
{
    private static final int PORT = 18_291;

    private static final String TODAY = "2026-09-28";

    private static final String QUARTER = "q:2026-Q3";

    private static TestApi api;

    private static String priya;

    @BeforeAll
    static void start() throws Exception
    {
        api = TestApi.start(PORT, new JsonObject().put("today", TODAY), "work", "pull_requests", "bugs", "effort", "progress", "okrs");

        priya = api.queryOne("SELECT id::text AS id FROM people WHERE source = 'seed' AND external_id = 'ps'").getString("id");
    }

    @AfterAll
    static void stop() throws Exception
    {
        if (api != null)
        {
            api.close();
        }
    }

    @Test
    void theKeysAreThoseOfTheParameterTable() throws Exception
    {
        JsonObject inputs = inputs();

        assertEquals(new java.util.TreeSet<>(WorkCultureFormulas.KEYS), new java.util.TreeSet<>(inputs.fieldNames()));
    }

    @Test
    void jiraParametersCountTheQuartersLiveIssues() throws Exception
    {
        JsonObject before = inputs();

        assertTrue(missing(before, "blocker_resolution_days"), "nothing was Blocked in the seed");

        // a done Spike
        issue("PROJ-1", "Spike", "Done", "{}", "{}", "2026-09-10", null);

        // a risk Priya raised, and a move to Blocked before the due date, then back the next day but one
        issue("PROJ-2", "Story", "To Do", "{risk}", "{}", null, null);
        event("PROJ-2", "2026-09-01 10:00", "created", null, null);

        issue("PROJ-3", "Story", "In Progress", "{}", "{}", null, "2026-09-20");
        event("PROJ-3", "2026-09-07 10:00", "transition", "To Do", "In Progress");
        event("PROJ-3", "2026-09-08 10:00", "transition", "In Progress", "Blocked");
        event("PROJ-3", "2026-09-10 10:00", "transition", "Blocked", "In Progress");

        // main component Alarms (2 issues), one done issue in Reports only
        issue("PROJ-4", "Story", "Done", "{}", "{Alarms}", "2026-08-03", null);
        issue("PROJ-5", "Story", "Done", "{}", "{Alarms}", "2026-08-04", null);
        issue("PROJ-6", "Story", "Done", "{template}", "{Reports}", "2026-09-04", null);

        // POC work the way the company labels it, a label variant of reusable work, and a missed automation
        issue("PROJ-7", "Improvement", "Done", "{dev-poc}", "{}", "2026-09-11", null);
        issue("PROJ-8", "Task", "Done", "{POC_Hotfix_8.2.6,Monitor-Template}", "{}", "2026-09-12", null);
        issue("PROJ-9", "Task", "Done", "{Automation_Miss}", "{}", "2026-09-12", null);

        JsonObject after = inputs();

        // change risk-appetite-rm-confirmation: a Spike, a risk label or an early blocker no longer counts on its own,
        // only once the manager confirms it as a Risk Appetite candidate
        assertEquals(0, after.getJsonObject("spikes_pocs_delivered").getInteger("raw"), "the Spike and dev-poc are unconfirmed");

        assertEquals(0, after.getJsonObject("early_risks_raised").getInteger("raw"), "the risk label and the early blocker are unconfirmed");

        assertTrue(after.getJsonObject("blocker_resolution_days").getDouble("raw") > 0, after.encode());

        assertEquals(before.getJsonObject("areas_worked_in").getInteger("raw") + 2,
                after.getJsonObject("areas_worked_in").getInteger("raw"), "Alarms and Reports");

        Object kudosBefore = before.getJsonObject("cross_component_and_kudos").getValue("raw");

        int kudos = kudosBefore instanceof Number n ? n.intValue() : 0;

        assertEquals(kudos + 1, after.getJsonObject("cross_component_and_kudos").getInteger("raw"), "Reports, outside Alarms");

        assertEquals(before.getJsonObject("tests_templates_ci").getInteger("raw") + 2,
                after.getJsonObject("tests_templates_ci").getInteger("raw"), "template and Monitor-Template, not Automation_Miss");
    }

    @Test
    void scopeChurnCountsEstimateAndDateChangesAfterTheSprintStarted() throws Exception
    {
        assertTrue(missing(inputs(), "scope_estimate_churn"), "seed issues have no changelog");

        JsonObject sprint = api.queryOne("SELECT id::text AS id, starts_on::text AS starts FROM sprints"
                + " WHERE ends_on < '" + TODAY + "' ORDER BY ends_on DESC LIMIT 1");

        for (String key : new String[] {"PROJ-21", "PROJ-22"})
        {
            api.exec("INSERT INTO issues (key, summary, issue_type, status, assignee_id, sprint_id, source, external_id)"
                    + " VALUES ('" + key + "', 'Fixture', 'Story', 'Done', '" + priya + "', '" + sprint.getString("id")
                    + "', 'jira', '" + key + "')");
        }

        // PROJ-21's End Time (Dev) moves two days into the sprint; PROJ-22 only gets a comment
        String moved = java.time.LocalDate.parse(sprint.getString("starts")).plusDays(2) + " 11:00";

        api.exec("INSERT INTO issue_events (issue_id, occurred_at, kind, field, from_value, to_value, actor_name, summary,"
                + " source, external_id) SELECT id, '" + moved + "+05:30', 'field_change', 'End Time (Dev)', 'a', 'b',"
                + " 'Person A', 'Fixture', 'jira', 'PROJ-21|churn' FROM issues WHERE key = 'PROJ-21'");

        assertEquals(50, inputs().getJsonObject("scope_estimate_churn").getInteger("raw"), "1 of 2 live issues");
    }

    @Test
    void tfsParametersReadThePullRequestsAndAreSourceNotConnectedWithoutAny() throws Exception
    {
        JsonObject inputs = inputs();

        assertTrue(inputs.getJsonObject("clean_pr_builds").getValue("raw") instanceof Number, inputs.encode());

        assertNull(inputs.getJsonObject("clean_pr_builds").getString("note"));

        JsonObject none = new JsonObject();

        WorkCultureFormulas.prInputs(none, null, null, 2, 1);

        for (String key : WorkCultureFormulas.TFS_KEYS)
        {
            assertNull(none.getJsonObject(key).getValue("raw"), key);

            assertEquals(WorkCultureFormulas.SOURCE, none.getJsonObject(key).getString("note"), key);
        }

        assertEquals(2, none.getJsonObject("automation_prs").getInteger("raw"), "confirmed untracked tools still count");

        assertEquals(1, none.getJsonObject("tests_templates_ci").getInteger("raw"), "labelled Jira issues still count");
    }

    /**
     * Change culture-data-coverage task 6.1: review comment quality is not applicable with note "sample" under 5
     * comments written in the month, and at 5 it is the share to the standard, whatever {@code prMinSample} (10) says.
     */
    @Test
    void reviewCommentQualityNeedsFiveCommentsWritten()
    {
        JsonObject quarter = new JsonObject().put("builds", new JsonObject()).put("kinds", new JsonObject());

        JsonObject four = new JsonObject();

        WorkCultureFormulas.prInputs(four, month(4, 3), quarter, 0, 0);

        assertNull(four.getJsonObject("review_comments_standard").getValue("raw"));
        assertEquals(WorkCultureFormulas.SAMPLE, four.getJsonObject("review_comments_standard").getString("note"));

        JsonObject five = new JsonObject();

        WorkCultureFormulas.prInputs(five, month(5, 4), quarter, 0, 0);

        assertEquals(80, five.getJsonObject("review_comments_standard").getInteger("raw"), "4 of 5 to the standard");
        assertNull(five.getJsonObject("review_comments_standard").getString("note"));
    }

    /**
     * Change culture-data-coverage task 6.1: self-picked bug fixes are not applicable with note "pool" while fewer than
     * 5 Bug or Defect issues were moved from unassigned in the quarter, across the project.
     */
    @Test
    void selfPickedBugFixesNeedFiveBugsUnassignedInTheQuarter() throws Exception
    {
        int seeded = api.queryOne("""
                SELECT count(DISTINCT e.issue_id)::int AS n FROM issue_events e JOIN issues i ON i.id = e.issue_id
                WHERE e.kind = 'assignee_change' AND coalesce(e.from_value, '') = ''
                  AND lower(i.issue_type) IN ('bug', 'defect')
                  AND (e.occurred_at AT TIME ZONE 'Asia/Kolkata')::date BETWEEN '2026-07-01' AND '2026-09-30'""")
                .getInteger("n");

        assertTrue(seeded < 4, "the seed leaves room for the fixture: " + seeded);

        try
        {
            for (int n = seeded + 1; n <= 4; n++)
            {
                unassignedBug("PROJ-5" + n, n % 2 == 0 ? "Defect" : "Bug");
            }

            // a story moved from unassigned and a bug moved between two people are not in the pool
            issue("PROJ-60", "Story", "To Do", "{}", "{}", null, null);
            event("PROJ-60", "2026-08-10 10:00", "assignee_change", null, "person.a");
            issue("PROJ-61", "Bug", "To Do", "{}", "{}", null, null);
            event("PROJ-61", "2026-08-10 10:00", "assignee_change", "person.b", "person.a");

            JsonObject atFour = inputs();

            JsonObject four = atFour.getJsonObject("others_bugs_fixed_proactively");

            assertTrue(missing(atFour, "others_bugs_fixed_proactively"), four.encode());
            assertEquals(WorkCultureFormulas.POOL, four.getString("note"));

            unassignedBug("PROJ-55", "Bug");

            JsonObject five = inputs().getJsonObject("others_bugs_fixed_proactively");

            assertTrue(five.getValue("raw") instanceof Number, five.encode());
            assertNull(five.getString("note"));
        }
        finally
        {
            api.exec("DELETE FROM issue_events WHERE issue_id IN (SELECT id FROM issues WHERE key LIKE 'PROJ-5_' OR key LIKE 'PROJ-6_')");
            api.exec("DELETE FROM issues WHERE key LIKE 'PROJ-5_' OR key LIKE 'PROJ-6_'");
        }
    }

    @Test
    void breadthCountsTheRepositoryOfALivePullRequestLinkedThroughItsTfsAccount() throws Exception
    {
        int before = inputs().getJsonObject("areas_worked_in").getInteger("raw");

        // as the TFS connector stores it: no author_id, only the TFS account, which is linked to Priya
        api.exec("INSERT INTO external_accounts (person_id, tool, tool_account_id, login)"
                + " VALUES ('" + priya + "', 'tfs', 'tfs-acct-ps', 'person.a')");

        api.exec("INSERT INTO pull_requests (number, tool, repo, title, status, opened_at, merged_at, lines_changed,"
                + " author_account_id, source, external_id) VALUES ('9001', 'TFS', 'Fixture-Repo', 'PROJ-30 feat: fixture',"
                + " 'Completed', '2026-09-01 10:00+05:30', '2026-09-02 10:00+05:30', 10, 'tfs-acct-ps', 'tfs', 'pr-9001')");

        assertEquals(before + 1, inputs().getJsonObject("areas_worked_in").getInteger("raw"), "Fixture-Repo, via the account");
    }

    /** A parameter with no data: {@code raw} is null, which {@code CalcService} answers as "not applicable". */
    /**
     * Change culture-data-coverage task 3.3: mid-sprint work and help count pending and confirmed items, never rejected.
     */
    @Test
    void extraWorkCountsPendingAndConfirmedItemsButNotRejectedOnes() throws Exception
    {
        JsonObject before = inputs();

        extraItem("midsprint:PROJ-31", "midsprint", "pending");
        extraItem("midsprint:PROJ-32", "midsprint", "confirmed");
        extraItem("midsprint:PROJ-33", "midsprint", "rejected");
        extraItem("help:PROJ-34", "help", "pending");
        extraItem("help:PROJ-35", "help", "rejected");

        JsonObject after = inputs();

        assertEquals(raw(before, "mid_sprint_work_absorbed") + 2, raw(after, "mid_sprint_work_absorbed"), "pending + confirmed");
        assertEquals(raw(before, "helped_others") + 1, raw(after, "helped_others"), "the rejected help is left out");
    }

    /**
     * Change risk-appetite-rm-confirmation, task 3.1 (spec culture/culture-values "Risk Appetite counts confirmed
     * candidates only"): each Risk Appetite parameter counts the confirmed candidates of its own signal; pending and
     * rejected ones never count, and with only pending ones all three are 0, which their zero policy shows as not
     * applicable.
     */
    @Test
    void riskAppetiteCountsOnlyConfirmedCandidatesOfEachSignal() throws Exception
    {
        riskItem("PROJ-41", "poc", "pending");
        riskItem("PROJ-42", "blocker", "pending");
        riskItem("PR 41", "refactor", "rejected");

        JsonObject pending = inputs();

        for (String key : new String[] {"spikes_pocs_delivered", "early_risks_raised", "refactor_perf_prs"})
        {
            assertEquals(0, pending.getJsonObject(key).getInteger("raw"), key + " with nothing confirmed");
        }

        riskItem("PROJ-43", "poc", "confirmed");
        riskItem("PROJ-44", "poc", "confirmed");
        riskItem("PROJ-45", "blocker", "confirmed");
        riskItem("PR 42", "refactor", "confirmed");

        JsonObject confirmed = inputs();

        assertEquals(2, confirmed.getJsonObject("spikes_pocs_delivered").getInteger("raw"), "two confirmed POCs, not the pending one");
        assertEquals(1, confirmed.getJsonObject("early_risks_raised").getInteger("raw"));
        assertEquals(1, confirmed.getJsonObject("refactor_perf_prs").getInteger("raw"), "not the rejected PR");
        assertNull(confirmed.getJsonObject("refactor_perf_prs").getString("note"), "no longer a TFS-only parameter");

        api.exec("DELETE FROM extra_items WHERE kind = 'risk'");
    }

    /**
     * Change culture-data-coverage task 5.2: Effort predictability is hours ÷ estimate while a done issue has an
     * estimate, else the share of done issues finished by their first End Time (Dev), with {@code basis: "endTime"}.
     */
    @Test
    void effortPredictabilityFallsBackToEndTimeWithoutEstimates() throws Exception
    {
        JsonObject withEstimates = inputs().getJsonObject("logged_vs_estimate");

        assertTrue(withEstimates.getValue("raw") instanceof Number, "the seed has estimates: " + withEstimates.encode());
        assertNull(withEstimates.getString("basis"), "the estimate ratio, as before");

        String last3 = "SELECT id FROM sprints WHERE ends_on < '" + TODAY + "' ORDER BY ends_on DESC LIMIT 3";

        JsonObject sprint = api.queryOne("SELECT id::text AS id, ends_on AS ends FROM sprints WHERE ends_on < '" + TODAY
                + "' ORDER BY ends_on DESC LIMIT 1");

        java.time.LocalDate end = java.time.LocalDate.parse(sprint.getString("ends").substring(0, 10));

        api.exec("CREATE TABLE fixture_estimates AS SELECT id, estimate_hours FROM issues WHERE assignee_id = '" + priya
                + "' AND estimate_hours IS NOT NULL AND sprint_id IN (" + last3 + ")");

        try
        {
            api.exec("UPDATE issues SET estimate_hours = NULL WHERE id IN (SELECT id FROM fixture_estimates)");

            // PROJ-41 and PROJ-42 finish on or before their first End Time, PROJ-43 a day after; PROJ-44 has none
            doneInSprint("PROJ-41", sprint.getString("id"), end.minusDays(2), end.minusDays(2));
            doneInSprint("PROJ-42", sprint.getString("id"), end.minusDays(3), end.minusDays(2));
            doneInSprint("PROJ-43", sprint.getString("id"), end.minusDays(1), end.minusDays(2));
            doneInSprint("PROJ-44", sprint.getString("id"), end.minusDays(1), null);

            JsonObject endTime = inputs().getJsonObject("logged_vs_estimate");

            assertEquals("endTime", endTime.getString("basis"), endTime.encode());
            assertEquals(67, endTime.getInteger("raw"), "2 of the 3 done issues with an End Time");

            api.exec("DELETE FROM issue_slippage WHERE issue_id IN (SELECT id FROM issues WHERE key LIKE 'PROJ-4_')");

            JsonObject nothing = inputs();

            assertTrue(missing(nothing, "logged_vs_estimate"), "neither estimates nor End Time: "
                    + nothing.getJsonObject("logged_vs_estimate").encode());
        }
        finally
        {
            api.exec("DELETE FROM issues WHERE key IN ('PROJ-41', 'PROJ-42', 'PROJ-43', 'PROJ-44')");
            api.exec("UPDATE issues i SET estimate_hours = f.estimate_hours FROM fixture_estimates f WHERE i.id = f.id");
            api.exec("DROP TABLE fixture_estimates");
        }
    }

    private static void doneInSprint(String key, String sprintId, java.time.LocalDate resolved, java.time.LocalDate firstEnd)
            throws Exception
    {
        api.exec("INSERT INTO issues (key, summary, issue_type, status, assignee_id, sprint_id, resolved_on, source, external_id)"
                + " VALUES ('" + key + "', 'Fixture', 'Story', 'Done', '" + priya + "', '" + sprintId + "', '" + resolved
                + "', 'jira', '" + key + "')");

        if (firstEnd != null)
        {
            api.exec("INSERT INTO issue_slippage (issue_id, original_dev_end, current_dev_end) SELECT id, '" + firstEnd
                    + " 18:00+05:30', '" + firstEnd + " 18:00+05:30' FROM issues WHERE key = '" + key + "'");
        }
    }

    /** A {@code work.prStats} month with {@code written} comments, {@code standard} of them to the standard. */
    private static JsonObject month(int written, int standard)
    {
        io.vertx.core.json.JsonArray cm = new io.vertx.core.json.JsonArray();

        for (int i = 0; i < written; i++)
        {
            cm.add("comment " + i);
        }

        return new JsonObject().put("mine", new io.vertx.core.json.JsonArray()).put("rv", new io.vertx.core.json.JsonArray())
                .put("cm", cm).put("std", standard).put("stdPct", null);
    }

    /** A Bug or Defect moved from unassigned to Person A in the quarter. */
    private static void unassignedBug(String key, String type) throws Exception
    {
        issue(key, type, "To Do", "{}", "{}", null, null);

        event(key, "2026-08-05 10:00", "assignee_change", null, "person.a");
    }

    private static void extraItem(String key, String kind, String state) throws Exception
    {
        boolean decided = !"pending".equals(state);

        api.exec("INSERT INTO extra_items (detection_key, person_id, kind, ref, title, requested_by, detection_note,"
                + " evidence_source, occurred_on, is_done, state, decided_at) VALUES ('" + key + ":" + priya + "', '" + priya
                + "', '" + kind + "', '" + key.substring(key.indexOf(':') + 1) + "', 'Fixture', 'Person B', 'Fixture',"
                + " 'Jira', '2026-09-15', true, '" + state + "', " + (decided ? "now()" : "NULL") + ")");
    }

    private static void riskItem(String ref, String signal, String state) throws Exception
    {
        boolean decided = !"pending".equals(state);

        api.exec("INSERT INTO extra_items (detection_key, person_id, kind, signal, ref, title, requested_by, detection_note,"
                + " evidence_source, occurred_on, is_done, values_credited, state, decided_at) VALUES ('risk:" + signal + ":" + ref
                + ":" + priya + "', '" + priya + "', 'risk', '" + signal + "', '" + ref + "', 'Fixture', 'Self-initiated',"
                + " 'Fixture', 'Jira', '2026-09-15', true, '{Risk Appetite}', '" + state + "', " + (decided ? "now()" : "NULL") + ")");
    }

    private static double raw(JsonObject inputs, String key)
    {
        return ((Number) inputs.getJsonObject(key).getValue("raw")).doubleValue();
    }

    private static boolean missing(JsonObject inputs, String key)
    {
        return ResultGuard.isNotApplicable(inputs.getJsonObject(key).getValue("raw"));
    }

    private static JsonObject inputs() throws Exception
    {
        CalcService calc = new CalcService(api.sql(), PulseClock.of(Clock.systemUTC(), TODAY, false), FormulaRegistry.discover());

        return (JsonObject) TestApi.await(calc.get(WorkCultureFormulas.CULTURE_INPUTS,
                new JsonObject().put("person", priya).put("period", QUARTER)));
    }

    private static void issue(String key, String type, String status, String labels, String components, String resolved,
                              String due) throws Exception
    {
        api.exec("INSERT INTO issues (key, summary, issue_type, status, assignee_id, labels, components, resolved_on, due_on,"
                + " source, external_id) VALUES ('" + key + "', 'Fixture', '" + type + "', '" + status + "', '" + priya + "', '"
                + labels + "', '" + components + "', " + quoted(resolved) + ", " + quoted(due) + ", 'jira', '" + key + "')");
    }

    private static void event(String key, String at, String kind, String from, String to) throws Exception
    {
        api.exec("INSERT INTO issue_events (issue_id, occurred_at, kind, field, from_value, to_value, actor_id, actor_name,"
                + " summary, source, external_id) SELECT id, '" + at + "+05:30', '" + kind + "', "
                + ("transition".equals(kind) ? "'status'" : "NULL") + ", " + quoted(from) + ", " + quoted(to) + ", '" + priya
                + "', 'Person A', 'Fixture', 'jira', '" + key + "|" + at + "' FROM issues WHERE key = '" + key + "'");
    }

    private static String quoted(String value)
    {
        return value == null ? "NULL" : "'" + value + "'";
    }
}
