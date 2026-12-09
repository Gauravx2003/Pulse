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
 * Pull request activity resets an issue's last activity (spec work/work-items, "Stale and related flags"): a PR by the
 * assignee that is linked to the issue, by its work item or by the issue's key in its title, counts on the times it
 * was opened or merged and on the comments its author wrote on it. On Thu 26 Nov 2026 (no active sprint, staleDays 2)
 * every issue below is In Progress with Priya's last Jira activity on Thu 19 Nov, so Jira alone makes each Stale:
 *
 * <ul>
 *   <li>PA-1: her PR with work item PA-1, opened Wed 25 Nov: last activity 25 Nov, not Stale.</li>
 *   <li>PA-2: her PR naming the key spaced in its title ("PA - 2"), opened 10 Nov and merged Thu 26 Nov: 26 Nov.</li>
 *   <li>PA-3: her PR for PA-3 opened 2 Nov, with her own reply on Wed 25 Nov (the PR's "update"): 25 Nov.</li>
 *   <li>PA-4: a PR for PA-4 by someone else, opened 25 Nov: not hers, still Stale.</li>
 *   <li>PA-5: her PR whose title names PA-50, opened 25 Nov: another issue, still Stale.</li>
 *   <li>PA-6: her PR for PA-6 opened 2 Nov, with only a reviewer's comment on 26 Nov: still 19 Nov, Stale.</li>
 *   <li>PA-7: her PR naming the key second in its title ("PA-99, PA-7"), with another work item, opened 25 Nov: 25 Nov.</li>
 *   <li>PA-8: a demo seed PR of hers for PA-8, opened 25 Nov: seed PRs never count, still Stale.</li>
 * </ul>
 */
class PrActivityStaleTest
{

    private static final int PORT = 18_398;

    private static final String TODAY = "2026-11-26";

    private static final String JIRA = "priya.pa";

    private static final String TFS = "tfs-priya-pa";

    private static final String OTHER_TFS = "tfs-arjun-pa";

    private static TestApi api;

    private static String priya;

    @BeforeAll
    static void start() throws Exception
    {
        api = TestApi.start(PORT, new JsonObject().put("today", TODAY).put("calc.closePeriods", false), OpenIssuesTest.productModules());

        priya = api.queryOne("SELECT id::text AS id FROM people WHERE source = 'seed' AND external_id = 'ps'").getString("id");

        String arjun = api.queryOne("SELECT id::text AS id FROM people WHERE source = 'seed' AND external_id = 'am'").getString("id");

        api.exec("INSERT INTO external_accounts (tool, tool_account_id, login, person_id) VALUES ('jira', '" + JIRA + "', '" + JIRA
                + "', '" + priya + "'), ('tfs', '" + TFS + "', '" + TFS + "', '" + priya + "'), ('tfs', '" + OTHER_TFS + "', '"
                + OTHER_TFS + "', '" + arjun + "')");

        for (String key : List.of("PA-1", "PA-2", "PA-3", "PA-4", "PA-5", "PA-6", "PA-7", "PA-8"))
        {
            api.exec("INSERT INTO issues (key, summary, status, source, external_id, synced_at, assignee_account_id) VALUES ('" + key
                    + "', 'Live issue " + key + "', 'In Progress', 'jira', '" + key + "', now(), '" + JIRA + "')");

            api.exec("INSERT INTO issue_events (issue_id, occurred_at, kind, actor_name, summary, source, external_id, synced_at,"
                    + " actor_account_id) SELECT id, '2026-11-19 10:00+05:30', 'transition', 'Priya', 'Event', 'jira', '" + key
                    + ":t', now(), '" + JIRA + "' FROM issues WHERE key = '" + key + "'");
        }

        pr("!901", "PA-1", "PA-1 fix(agent): logs lost on restart", TFS, "2026-11-25 11:00", null);
        pr("!902", null, "Product 10.0.3 | PA - 2 | Agent | Fix log loss", TFS, "2026-11-10 11:00", "2026-11-26 09:30");
        pr("!903", "PA-3", "PA-3 fix: retry", TFS, "2026-11-02 11:00", null);
        comment("!903", TFS, "2026-11-25 16:00");
        pr("!904", "PA-4", "PA-4 fix: by someone else", OTHER_TFS, "2026-11-25 11:00", null);
        pr("!905", "PA-50", "PA-50 fix: another issue", TFS, "2026-11-25 11:00", null);
        pr("!906", "PA-6", "PA-6 fix: old", TFS, "2026-11-02 11:00", null);
        comment("!906", OTHER_TFS, "2026-11-26 10:00");
        pr("!907", "PA-99", "Product 10.0.3 | PA-99, PA-7 | Agent | Shared fix", TFS, "2026-11-25 11:00", null);
        pr("!908", "PA-8", "PA-8 fix: a seeded PR", TFS, "2026-11-25 11:00", null);
        api.exec("UPDATE pull_requests SET source = 'seed', external_id = NULL, synced_at = NULL, author_id = '" + priya + "' WHERE number = '!908'");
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
    void aPrByTheAssigneeLinkedByItsWorkItemResetsTheClock() throws Exception
    {
        JsonObject issue = issue("PA-1");

        assertEquals("2026-11-25", day(issue), issue.encode());
        assertFalse(labels(issue).contains("Stale"), issue.encode());
    }

    @Test
    void aSpacedKeyInTheTitleLinksThePrAndItsMergeCounts() throws Exception
    {
        JsonObject issue = issue("PA-2");

        assertEquals("2026-11-26", day(issue), "merged today: " + issue.encode());
        assertFalse(labels(issue).contains("Stale"));
    }

    @Test
    void theAuthorsOwnCommentOnThePrIsItsUpdate() throws Exception
    {
        JsonObject issue = issue("PA-3");

        assertEquals("2026-11-25", day(issue), issue.encode());
        assertFalse(labels(issue).contains("Stale"));
    }

    @Test
    void aKeyAnywhereInTheTitleLinksThePr() throws Exception
    {
        JsonObject issue = issue("PA-7");

        assertEquals("2026-11-25", day(issue), "the second key of the title: " + issue.encode());
        assertFalse(labels(issue).contains("Stale"));
    }

    @Test
    void someoneElsesPrAnotherIssuesPrAReviewersCommentAndASeedPrDoNotCount() throws Exception
    {
        for (String key : List.of("PA-4", "PA-5", "PA-6", "PA-8"))
        {
            JsonObject issue = issue(key);

            assertEquals("2026-11-19", day(issue), key + ": " + issue.encode());
            assertTrue(labels(issue).contains("Stale"), key + " stays Stale: " + issue.encode());
        }
    }

    private static JsonObject issue(String key) throws Exception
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

    private static void pr(String number, String workItem, String title, String account, String opened, String merged) throws Exception
    {
        api.exec("INSERT INTO pull_requests (number, tool, repo, title, work_item_key, status, opened_at, merged_at, lines_changed,"
                + " source, external_id, synced_at, author_account_id) VALUES ('" + number + "', 'TFS', 'repo-pa', '" + title + "', "
                + (workItem == null ? "NULL" : "'" + workItem + "'") + ", '" + (merged == null ? "Active" : "Completed") + "', '"
                + opened + "+05:30', " + (merged == null ? "NULL" : "'" + merged + "+05:30'") + ", 10, 'tfs', 'pa:" + number
                + "', now(), '" + account + "')");
    }

    private static void comment(String number, String account, String at) throws Exception
    {
        api.exec("INSERT INTO pr_comments (pull_request_id, body, commented_at, source, external_id, synced_at, author_account_id)"
                + " SELECT id, 'A reply', '" + at + "+05:30', 'tfs', 'pa:" + number + ":" + at + "', now(), '" + account
                + "' FROM pull_requests WHERE number = '" + number + "'");
    }
}
