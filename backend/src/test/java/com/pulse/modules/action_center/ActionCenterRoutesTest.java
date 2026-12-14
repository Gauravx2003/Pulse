package com.pulse.modules.action_center;

import com.pulse.testsupport.RoleMatrix;
import com.pulse.testsupport.TestApi;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.client.HttpResponse;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Task 13.1: the Action center on a real server with the Track 2 demo seed, Track 3's visits module and
 * "today" pinned to 28 Sep 2026: the role matrix, Track 2's providers, the order, the High count behind
 * the menu badge, the Admin-only integration items, and a provider from Track 3 (customer visits)
 * appearing with no change to Track 2 code.
 */
class ActionCenterRoutesTest
{

    private static final int PORT = 18_270;

    private static final String API = "/api/v1/action_center/items";

    private static TestApi api;

    @BeforeAll
    static void start() throws Exception
    {
        api = TestApi.start(PORT, new JsonObject().put("today", "2026-09-28"), "work", "pull_requests", "bugs", "effort", "progress",
                "okrs", "roadmap", "integrations", "visits", "action_center");
    }

    @AfterAll
    static void stop() throws Exception
    {
        api.close();
    }

    @Test
    void theActionCenterIsForManagersAndAdmins() throws Exception
    {
        RoleMatrix.assertRoleMatrix(api, "GET " + API, Map.of(
                RoleMatrix.ADMIN, 200,
                RoleMatrix.MANAGER, 200,
                RoleMatrix.EMPLOYEE, 403,
                RoleMatrix.PEER, 403));
    }

    @Test
    void aManagerGetsOneSortedListFromEveryModule() throws Exception
    {
        JsonObject body = get(RoleMatrix.MANAGER);

        JsonArray items = body.getJsonArray("items");

        List<Integer> ranks = items.stream().map(i -> ActionItems.rank(((JsonObject) i).getString("priority"))).toList();

        for (int i = 1; i < ranks.size(); i++)
        {
            assertTrue(ranks.get(i - 1) <= ranks.get(i), "sorted High, Medium, Low");
        }

        assertTrue(body.getJsonArray("unavailable").isEmpty(), body.encode());

        // the prototype's actionItems() as rahul@ on the same seed reads exactly these Track 2 items
        assertItem(items, "work.stale", "Medium", "Priya Shah", "3 issues need attention: 1 overdue, 2 stale (PLAT-2198, PLAT-2217, PLAT-2271)");
        assertItem(items, "progress.low-pulse", "High", "Priya Shah",
                "Weekly pulse: mood 2/5, workload 5/5 \u2014 \u201cSprint feels overloaded; customer visit next week too\u201d");
        assertItem(items, "progress.low-pulse", "High", "Neha Joshi",
                "Weekly pulse: mood 2/5, workload 2/5 \u2014 \u201cNot sure I am improving on Jira updates\u201d");
        assertItem(items, "effort.to-confirm", "Medium", "Team", "16 done items waiting for your confirmation");
        assertItem(items, "bugs.high-severity", "Medium", "Team", "2 high-severity bugs open (BUG-4101, BUG-4102)");
        // change tfs-live-connector: rubber-stamps count only from reviewers who gave at least prMinSample (10) reviews,
        // and every seeded reviewer gave fewer this sprint, so the item (2 approvals before) is gone; its text is
        // covered by RubberStampActionProviderTest
        assertTrue(items.stream().map(i -> (JsonObject) i).noneMatch(i -> "pull_requests.rubber-stamp".equals(i.getString("key"))),
                "no reviewer reaches the review minimum");

        JsonObject staleTarget = find(items, "work.stale", "Priya Shah").getJsonObject("target");

        assertEquals("work-items", staleTarget.getString("module"));
        assertEquals("open", staleTarget.getString("view"), "the stale issues are listed in the open view");
        assertEquals(new JsonArray().add("PLAT-2198").add("PLAT-2217").add("PLAT-2271"), staleTarget.getJsonArray("keys"),
                "Open lists only the issues the row names");

        assertTrue(items.stream().map(i -> (JsonObject) i).noneMatch(i -> "integrations.health".equals(i.getString("key"))),
                "integration items are for Admins");
    }

    /**
     * Change risk-appetite-rm-confirmation, task 4.1 (spec insight/action-center "Risk Appetite candidates to
     * confirm"): each pending Risk Appetite candidate of a report is its own Medium item with in-place Confirm and
     * Reject, and it is not counted again in the extra-mile item awaiting confirmation.
     */
    @Test
    void eachRiskAppetiteCandidateIsItsOwnItemWithConfirmAndReject() throws Exception
    {
        api.exec("""
                INSERT INTO extra_items (detection_key, person_id, kind, signal, ref, title, requested_by, detection_note,
                                         evidence_source, occurred_on, is_done, values_credited)
                SELECT 'risk:blocker:PLAT-9901:' || p.id, p.id, 'risk', 'blocker', 'PLAT-9901', 'Collector sync design',
                       'Self-initiated', 'Jira changelog: moved to Blocked', 'Jira', '2026-09-20', true, '{Risk Appetite}'
                FROM people p WHERE p.source = 'seed' AND p.external_id = 'ps'""");

        try
        {
            JsonArray items = get(RoleMatrix.MANAGER).getJsonArray("items");

            JsonObject item = items.stream().map(i -> (JsonObject) i)
                    .filter(i -> i.getString("key").startsWith("effort.risk-candidate:") && i.getString("text").contains("PLAT-9901"))
                    .findFirst().orElseThrow(() -> new AssertionError(items.encode()));

            assertEquals("Medium", item.getString("priority"));
            assertEquals("Priya Shah", item.getString("personName"));
            assertEquals("Risk Appetite candidate · Raised early: PLAT-9901 · Collector sync design", item.getString("text"));
            assertEquals("effort", item.getJsonObject("target").getString("module"));
            // PLAT-9901 is not a synced issue: no link, so the button opens the person's Effort tab
            assertEquals("Open", item.getString("button"));
            assertFalse(item.getJsonObject("target").containsKey("url"), item.encode());

            JsonArray actions = item.getJsonArray("actions");

            assertEquals(List.of("confirm", "reject"), actions.stream().map(a -> ((JsonObject) a).getString("id")).toList());
            assertEquals(1, actions.getJsonObject(0).getInteger("version"));
            assertTrue(actions.getJsonObject(0).getString("item").matches("[0-9a-f-]{36}"), actions.encode());

            assertItem(items, "effort.to-confirm", "Medium", "Team", "16 done items waiting for your confirmation");
        }
        finally
        {
            api.exec("DELETE FROM extra_items WHERE ref = 'PLAT-9901'");
        }
    }

    /**
     * A Risk Appetite candidate whose ref is a synced Jira issue opens it in Jira, and one whose ref is a pull request
     * opens the PR: the button carries the link in {@code target.url} instead of sending the manager to Effort.
     */
    @Test
    void aRiskAppetiteCandidateOpensItsJiraIssueOrPullRequest() throws Exception
    {
        api.exec("""
                UPDATE issues SET html_url = 'https://jira.example.local/browse/' || key
                WHERE key = (SELECT min(key) FROM issues WHERE html_url IS NULL)""");
        api.exec("""
                UPDATE pull_requests SET url = 'https://tfs.example.local/pullrequest/' || number
                WHERE id = (SELECT id FROM pull_requests WHERE url IS NULL ORDER BY number LIMIT 1)""");
        api.exec("""
                INSERT INTO extra_items (detection_key, person_id, kind, signal, ref, title, requested_by, detection_note,
                                         evidence_source, occurred_on, is_done, values_credited)
                SELECT 'risk:' || s.signal || ':' || s.ref || ':' || p.id, p.id, 'risk', s.signal, s.ref, 'Link test ' || s.signal,
                       'Self-initiated', 'test', 'Jira', '2026-09-21', true, '{Risk Appetite}'
                FROM people p,
                     (SELECT 'poc' AS signal, (SELECT key FROM issues WHERE html_url LIKE 'https://jira.example.local/browse/%') AS ref
                      UNION ALL
                      SELECT 'refactor', 'PR ' || (SELECT number FROM pull_requests WHERE url LIKE 'https://tfs.example.local/%')) s
                WHERE p.source = 'seed' AND p.external_id = 'ps'""");

        // both rows had no link before; the finally block puts them back to none
        try
        {
            JsonArray items = get(RoleMatrix.MANAGER).getJsonArray("items");

            JsonObject jira = riskItem(items, "Link test poc");
            JsonObject pr = riskItem(items, "Link test refactor");

            assertEquals("Open in Jira", jira.getString("button"));
            assertTrue(jira.getJsonObject("target").getString("url").startsWith("https://jira.example.local/browse/"), jira.encode());
            assertEquals("Open PR", pr.getString("button"));
            assertTrue(pr.getJsonObject("target").getString("url").startsWith("https://tfs.example.local/pullrequest/"), pr.encode());
        }
        finally
        {
            api.exec("DELETE FROM extra_items WHERE title LIKE 'Link test %'");
            api.exec("UPDATE issues SET html_url = NULL WHERE html_url LIKE 'https://jira.example.local/browse/%'");
            api.exec("UPDATE pull_requests SET url = NULL WHERE url LIKE 'https://tfs.example.local/pullrequest/%'");
        }
    }

    private static JsonObject riskItem(JsonArray items, String title)
    {
        return items.stream().map(i -> (JsonObject) i)
                .filter(i -> i.getString("key").startsWith("effort.risk-candidate:") && i.getString("text").endsWith(title))
                .findFirst().orElseThrow(() -> new AssertionError(items.encode()));
    }

    @Test
    void aTrack3ProviderAppearsWithoutTrack2Code() throws Exception
    {
        JsonArray items = get(RoleMatrix.MANAGER).getJsonArray("items");

        assertTrue(items.stream().map(i -> (JsonObject) i).anyMatch(i -> "Customer visits".equals(i.getString("source"))), items.encode());
    }

    @Test
    void anAdminSeesTheSlackTokenNearExpiry() throws Exception
    {
        JsonObject slack = find(get(RoleMatrix.ADMIN).getJsonArray("items"), "integrations.health", "Slack");

        assertEquals("Low", slack.getString("priority"));
        assertEquals("Token expires in 3 days", slack.getString("text"));
        assertEquals("Fix", slack.getString("button"));
    }

    @Test
    void theMenuBadgeCountsTheHighItems() throws Exception
    {
        JsonObject body = get(RoleMatrix.MANAGER);

        HttpResponse<Buffer> badges = api.get("/api/v1/notifications/badges", RoleMatrix.session(api, RoleMatrix.MANAGER));

        assertEquals(200, badges.statusCode(), badges.bodyAsString());
        assertEquals(body.getJsonObject("counts").getInteger("High"), badges.bodyAsJsonObject().getJsonObject("badges").getInteger("actions", 0),
                badges.bodyAsString());
    }

    @Test
    void everyOverloadItemIsHighWithRebalance() throws Exception
    {
        for (Object item : get(RoleMatrix.ADMIN).getJsonArray("items"))
        {
            JsonObject i = (JsonObject) item;

            if ("work.overload".equals(i.getString("key")))
            {
                assertEquals("High", i.getString("priority"));
                assertEquals("Rebalance", i.getString("button"));
                assertFalse(i.getString("text").isBlank());
            }
        }
    }

    private static void assertItem(JsonArray items, String key, String priority, String personName, String text)
    {
        JsonObject item = find(items, key, personName);

        assertEquals(priority, item.getString("priority"), key);
        assertEquals(text, item.getString("text"), key);
    }

    private static JsonObject find(JsonArray items, String key, String personName)
    {
        return items.stream().map(i -> (JsonObject) i)
                .filter(i -> key.equals(i.getString("key")) && personName.equals(i.getString("personName")))
                .findFirst()
                .orElseThrow(() -> new AssertionError(key + " for " + personName + " in " + items.encode()));
    }

    private static JsonObject get(String email) throws Exception
    {
        HttpResponse<Buffer> res = api.get(API, RoleMatrix.session(api, email));

        assertEquals(200, res.statusCode(), res.bodyAsString());

        return res.bodyAsJsonObject();
    }
}
