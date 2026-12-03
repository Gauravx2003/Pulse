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

        assertEquals(2, after.getJsonObject("spikes_pocs_delivered").getInteger("raw"), "the Spike and dev-poc, not POC_Hotfix");

        assertEquals(2, after.getJsonObject("early_risks_raised").getInteger("raw"), "the risk label and the early blocker");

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

    /** A parameter with no data: {@code raw} is null, which {@code CalcService} answers as "not applicable". */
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
