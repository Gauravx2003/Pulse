package com.pulse.modules.work;

import com.pulse.calc.core.CalcService;
import com.pulse.calc.core.FormulaRegistry;
import com.pulse.calc.core.PulseClock;
import com.pulse.calc.core.ResultGuard;
import com.pulse.calc.work.WorkloadFormulas;
import com.pulse.testsupport.TestApi;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An Epic is a tracking container (spec work/work-items, "Stale and related flags"): it is never Stale nor Low logged
 * time, and its last activity is the later of its own counted activity and the latest counted activity on its child
 * issues, read from the Epic's {@code Epic Child} events. On Thu 26 Nov 2026 (no active sprint, staleDays 2), all
 * In Progress and assigned to Priya, whose own last counted activity on each is Thu 19 Nov:
 *
 * <ul>
 *   <li>EP-1, an Epic with children EP-2 and EP-3 (Epic Child events): EP-2 was commented on by someone else on
 *       Wed 25 Nov, EP-3 transitioned Mon 23 Nov: last activity 25 Nov, and no Stale or Low logged time flag.</li>
 *   <li>EP-4, an Epic whose only child EP-5 was removed on 20 Nov (the Epic Child event's old value) and then got a
 *       comment on 25 Nov: that comment is not the Epic's, which stays at 19 Nov, and still never Stale.</li>
 *   <li>EP-6, a Story that names EP-2 in an Epic Child event: only Epics read children, so it stays 19 Nov and Stale.</li>
 * </ul>
 */
class EpicActivityTest
{

    private static final int PORT = 18_472;

    private static final String TODAY = "2026-11-26";

    private static final String JIRA = "priya.ep";

    private static final String OTHER = "arjun.ep";

    private static TestApi api;

    private static String priya;

    @BeforeAll
    static void start() throws Exception
    {
        api = TestApi.start(PORT, new JsonObject().put("today", TODAY).put("calc.closePeriods", false), OpenIssuesTest.productModules());

        priya = api.queryOne("SELECT id::text AS id FROM people WHERE source = 'seed' AND external_id = 'ps'").getString("id");

        String arjun = api.queryOne("SELECT id::text AS id FROM people WHERE source = 'seed' AND external_id = 'am'").getString("id");

        api.exec("INSERT INTO external_accounts (tool, tool_account_id, login, person_id) VALUES ('jira', '" + JIRA + "', '" + JIRA
                + "', '" + priya + "'), ('jira', '" + OTHER + "', '" + OTHER + "', '" + arjun + "')");

        issue("EP-1", "Epic", JIRA);
        issue("EP-2", "Story", OTHER);
        issue("EP-3", "Task", OTHER);
        issue("EP-4", "Epic", JIRA);
        issue("EP-5", "Story", OTHER);
        issue("EP-6", "Story", JIRA);

        for (String key : List.of("EP-1", "EP-4", "EP-6"))
        {
            event(key, "2026-11-19 10:00", "transition", null, null, null, JIRA);
        }

        event("EP-1", "2026-11-02 10:00", "field_change", "Epic Child", "", "EP-2", JIRA);
        event("EP-1", "2026-11-02 10:01", "field_change", "Epic Child", "", "EP-3", JIRA);
        event("EP-2", "2026-11-25 15:00", "comment", null, null, null, OTHER);
        event("EP-3", "2026-11-23 11:00", "transition", null, null, null, OTHER);

        event("EP-4", "2026-11-02 10:00", "field_change", "Epic Child", "", "EP-5", JIRA);
        event("EP-4", "2026-11-20 10:00", "field_change", "Epic Child", "EP-5", "", JIRA);
        event("EP-5", "2026-11-25 15:00", "comment", null, null, null, OTHER);

        event("EP-6", "2026-11-02 10:00", "field_change", "Epic Child", "", "EP-2", JIRA);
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
    void anEpicsLastActivityIsTheLatestOnItsChildren() throws Exception
    {
        JsonObject epic = open("EP-1");

        assertEquals("2026-11-25", day(epic), epic.encode());
        assertFalse(labels(epic).contains("Stale"), epic.encode());
        assertFalse(labels(epic).contains("Low logged time"), epic.encode());
    }

    @Test
    void aRemovedChildNoLongerCountsAndTheEpicIsStillNeverStale() throws Exception
    {
        JsonObject epic = open("EP-4");

        assertEquals("2026-11-19", day(epic), epic.encode());
        assertFalse(labels(epic).contains("Stale"), "an Epic is never Stale: " + epic.encode());
    }

    @Test
    void onlyAnEpicReadsItsChildren() throws Exception
    {
        JsonObject story = open("EP-6");

        assertEquals("2026-11-19", day(story), story.encode());
        assertTrue(labels(story).contains("Stale"), story.encode());
    }

    private static JsonObject open(String key) throws Exception
    {
        CalcService calc = new CalcService(api.sql(), PulseClock.of(Clock.systemUTC(), TODAY, false), FormulaRegistry.discover());

        JsonObject open = (JsonObject) ResultGuard.unguard(TestApi.await(calc.get(WorkloadFormulas.OPEN_ISSUES,
                new JsonObject().put("person", priya))));

        return open.getJsonArray("issues").stream().map(JsonObject.class::cast).filter(i -> key.equals(i.getString("key")))
                .findFirst().orElseThrow(() -> new AssertionError(key + " not in " + open.encode()));
    }

    private static String day(JsonObject issue)
    {
        return issue.getString("lastActivity").substring(0, 10);
    }

    private static List<String> labels(JsonObject issue)
    {
        return issue.getJsonArray("flags").stream().map(f -> ((JsonArray) f).getString(1)).toList();
    }

    private static void issue(String key, String type, String account) throws Exception
    {
        api.exec("INSERT INTO issues (key, summary, issue_type, status, started_on, source, external_id, synced_at, assignee_account_id)"
                + " VALUES ('" + key + "', 'Live issue " + key + "', '" + type + "', 'In Progress', '2026-11-02', 'jira', '" + key
                + "', now(), '" + account + "')");
    }

    private static void event(String key, String at, String kind, String field, String from, String to, String account) throws Exception
    {
        api.exec("INSERT INTO issue_events (issue_id, occurred_at, kind, field, from_value, to_value, actor_name, summary, source,"
                + " external_id, synced_at, actor_account_id) SELECT id, '" + at + "+05:30', '" + kind + "', "
                + (field == null ? "NULL" : "'" + field + "'") + ", " + (from == null ? "NULL" : "'" + from + "'") + ", "
                + (to == null ? "NULL" : "'" + to + "'") + ", 'Actor', 'Event', 'jira', '" + key + ":" + at + ":" + kind
                + "', now(), '" + account + "' FROM issues WHERE key = '" + key + "'");
    }
}
