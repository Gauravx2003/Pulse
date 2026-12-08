package com.pulse.modules.pull_requests;

import com.pulse.testsupport.RoleMatrix;
import com.pulse.testsupport.TestApi;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.client.HttpResponse;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Change tfs-build-attribution-and-pr-cleanup, tasks 4.1 to 4.3: build evidence, Dispute / Keep / Remove and Build
 * health on a real server with the demo seed, "today" pinned to 28 Sep 2026, and anonymized build fixtures
 * (tfs.example.local, generic test names) written into this class's own schema:
 * <ul>
 *   <li>PR A (the Employee's, not reviewed by the peer): a blocking build that failed on a test, detail captured</li>
 *   <li>PR B (the Employee's, not reviewed by the peer): a build deleted before capture, preview only ("No evidence")</li>
 *   <li>nightly {@code def-n} on master: green on commit X, red on X (flaky), red on Y with a new failure; one PR merged
 *       into master between the two red runs</li>
 *   <li>nightly {@code def-r} on dev: never green</li>
 * </ul>
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class BuildRoutesTest
{
    private static final int PORT = 18_281;

    private static final String API = "/api/v1/pull_requests";

    private static final String TEST_A = "Suite.Orders.CreatesOrder";

    private static final String TEST_B = "Suite.Orders.CancelsOrder";

    private static TestApi api;

    private static String priya;

    private static String prA;

    private static String prB;

    private static String merged;

    private static String runFlaky;

    private static String runNew;

    @BeforeAll
    static void start() throws Exception
    {
        api = TestApi.start(PORT, new JsonObject().put("today", "2026-09-28"), "work", "pull_requests", "bugs", "effort", "progress",
                "action_center");

        priya = api.queryOne("SELECT id FROM people WHERE source = 'seed' AND external_id = 'ps'").getString("id");

        String peer = api.queryOne("""
                SELECT p.id FROM people p JOIN users u ON u.id = p.user_id WHERE u.email = '%s'""".formatted(RoleMatrix.PEER)).getString("id");

        String hidden = """
                SELECT p.id FROM pull_requests p WHERE p.author_id = '%s' AND NOT p.is_draft
                  AND (p.opened_at AT TIME ZONE 'Asia/Kolkata')::date BETWEEN '2026-09-01' AND '2026-09-27'
                  AND NOT EXISTS (SELECT 1 FROM pr_reviews r WHERE r.pull_request_id = p.id AND r.reviewer_id = '%s')
                ORDER BY p.opened_at, p.id""".formatted(priya, peer);

        prA = api.queryOne(hidden + " LIMIT 1").getString("id");

        prB = api.queryOne(hidden + " OFFSET 1 LIMIT 1").getString("id");

        api.exec("UPDATE pull_requests SET build_state = 'failed' WHERE id IN ('" + prA + "', '" + prB + "')");

        api.exec("""
                INSERT INTO build_runs (definition_id, definition_name, reason, branch, commit_id, repository_id, result, started_at,
                                        finished_at, category, preview, detail_captured, url, pull_request_id, policy_blocking,
                                        evaluation_status, source, external_id)
                VALUES ('def-pr', 'PR build', 'pullRequest', 'refs/pull/1/merge', 'c-pr-a', 'repo-1', 'failed',
                        '2026-09-10T05:00:00Z', '2026-09-10T05:20:00Z', 'test', NULL, true,
                        'https://tfs.example.local/build/9001', '%s', true, 'rejected', 'tfs', 'tfs|9001'),
                       ('def-pr', 'PR build', 'pullRequest', 'refs/pull/2/merge', 'c-pr-b', 'repo-1', NULL,
                        '2026-09-11T05:00:00Z', NULL, 'unknown',
                        '{"jobName": "Build", "taskName": "Compile", "errors": []}'::jsonb, false,
                        'https://tfs.example.local/build/9002', '%s', true, 'rejected', 'tfs', 'tfs|9002')""".formatted(prA, prB));

        String a = api.queryOne("SELECT id FROM build_runs WHERE external_id = 'tfs|9001'").getString("id");

        api.exec("""
                INSERT INTO build_failed_steps (build_run_id, record_type, name, result, errors, source, external_id)
                VALUES ('%1$s', 'Job', 'Tests', 'failed', ARRAY['Test failures detected'], 'tfs', 'tfs|9001|job'),
                       ('%1$s', 'Task', 'Publish test results', 'failed', ARRAY['Test failures detected'], 'tfs', 'tfs|9001|task');
                INSERT INTO build_test_failures (build_run_id, test_run_name, automated_test_name, error_message, source, external_id)
                VALUES ('%1$s', 'Unit', '%2$s', 'Expected 2 but was 3', 'tfs', 'tfs|9001|1|1')""".formatted(a, TEST_A));

        nightly("n1", "def-n", "refs/heads/master", "commit-x", "succeeded", "2026-09-01T20:00:00Z");
        nightly("n2", "def-n", "refs/heads/master", "commit-x", "failed", "2026-09-02T20:00:00Z", TEST_A);
        nightly("n3", "def-n", "refs/heads/master", "commit-y", "failed", "2026-09-03T20:00:00Z", TEST_A, TEST_B);
        nightly("r1", "def-r", "refs/heads/dev", "commit-z", "failed", "2026-09-05T20:00:00Z", TEST_B);

        runFlaky = api.queryOne("SELECT id FROM build_runs WHERE external_id = 'tfs|n2'").getString("id");

        runNew = api.queryOne("SELECT id FROM build_runs WHERE external_id = 'tfs|n3'").getString("id");

        merged = api.queryOne("""
                SELECT id FROM pull_requests WHERE id NOT IN ('%s', '%s') ORDER BY opened_at, id LIMIT 1""".formatted(prA, prB)).getString("id");

        api.exec("UPDATE pull_requests SET target_branch = 'master', merged_at = '2026-09-03T06:00:00Z' WHERE id = '" + merged + "'");
    }

    @AfterAll
    static void stop() throws Exception
    {
        api.close();
    }

    private static void nightly(String id, String definition, String branch, String commit, String result, String at, String... tests)
            throws Exception
    {
        api.exec("""
                INSERT INTO build_runs (definition_id, definition_name, reason, branch, commit_id, repository_id, result, started_at,
                                        finished_at, category, detail_captured, url, source, external_id)
                VALUES ('%s', 'Nightly %s', 'schedule', '%s', '%s', 'repo-1', '%s', '%s', '%s'::timestamptz + interval '30 minutes',
                        %s, true, 'https://tfs.example.local/build/%s', 'tfs', 'tfs|%s')"""
                .formatted(definition, definition, branch, commit, result, at, at, "failed".equals(result) ? "'test'" : "NULL", id, id));

        for (String test : tests)
        {
            api.exec("""
                    INSERT INTO build_test_failures (build_run_id, test_run_name, automated_test_name, error_message, source, external_id)
                    SELECT id, 'Nightly', '%s', 'Assertion failed', 'tfs', 'tfs|%s|%s' FROM build_runs WHERE external_id = 'tfs|%s'"""
                    .formatted(test, id, test, id));
        }
    }

    // ------------------------------------------------------------------ 4.1 evidence

    @Test
    @Order(1)
    void theBuildIsVisibleAsThePr() throws Exception
    {
        RoleMatrix.assertRoleMatrix(api, "GET " + API + "/prs/" + prA + "/build", Map.of(
                RoleMatrix.ADMIN, 200,
                RoleMatrix.MANAGER, 200,
                RoleMatrix.EMPLOYEE, 200,
                RoleMatrix.PEER, 403));

        JsonObject body = get(API + "/prs/" + prA + "/build", RoleMatrix.EMPLOYEE);

        assertEquals("own_break", body.getJsonObject("check").getString("attribution"));
        assertEquals("test", body.getJsonObject("check").getString("category"));

        JsonObject build = body.getJsonObject("build");

        assertEquals("Test", build.getString("categoryLabel"));
        assertEquals("https://tfs.example.local/build/9001", build.getString("url"));
        assertFalse(build.getBoolean("previewOnly"));
        assertEquals(2, build.getJsonArray("failedSteps").size());
        assertEquals("Job", build.getJsonArray("failedSteps").getJsonObject(0).getString("recordType"));
        assertEquals(TEST_A, build.getJsonArray("failedTests").getJsonObject(0).getString("name"));
        assertEquals("Test failures detected", build.getJsonObject("evidence").getString("message"));
        assertTrue(body.getBoolean("canDispute"), "the author may dispute");
        assertFalse(body.getBoolean("canDecide"), "never on their own PR");

        JsonObject manager = get(API + "/prs/" + prA + "/build", RoleMatrix.MANAGER);

        assertFalse(manager.getBoolean("canDispute"), "only the author disputes; the manager decides");
        assertTrue(manager.getBoolean("canDecide"));

        assertEquals(403, api.get(API + "/prs/00000000-0000-0000-0000-000000000000/build",
                RoleMatrix.session(api, RoleMatrix.ADMIN)).statusCode());
    }

    @Test
    @Order(2)
    void aDeletedBuildIsPreviewOnlyNoEvidence() throws Exception
    {
        JsonObject body = get(API + "/prs/" + prB + "/build", RoleMatrix.EMPLOYEE);

        assertEquals("no_evidence", body.getJsonObject("check").getString("attribution"));

        JsonObject build = body.getJsonObject("build");

        assertTrue(build.getBoolean("previewOnly"));
        assertEquals("No evidence", build.getString("categoryLabel"));
        assertNull(build.getValue("url"), "no tool link once the build is gone");
        assertEquals("Compile", build.getJsonObject("preview").getString("taskName"));
        assertNull(build.getValue("evidence"));
        assertFalse(body.getBoolean("canDispute"), "only an own break can be disputed");
    }

    // ------------------------------------------------------------------ 4.2 dispute, keep, remove

    @Test
    @Order(3)
    void disputeKeepAndRemoveFollowTheRules() throws Exception
    {
        String dispute = API + "/prs/" + prA + "/build-disputes";

        String decide = API + "/prs/" + prA + "/build-decision";

        JsonObject reason = new JsonObject().put("reason", "test is flaky on the shared agent");

        assertEquals(403, post(dispute, RoleMatrix.PEER, reason).statusCode(), "a peer cannot see it");
        assertEquals(403, post(dispute, RoleMatrix.ADMIN, reason).statusCode(), "all.view is not the author");
        assertEquals(403, post(dispute, RoleMatrix.MANAGER, reason).statusCode(), "the direct manager decides, never disputes");
        assertEquals(400, post(dispute, RoleMatrix.EMPLOYEE, new JsonObject().put("reason", "flaky")).statusCode());

        HttpResponse<Buffer> raised = post(dispute, RoleMatrix.EMPLOYEE, reason);

        assertEquals(200, raised.statusCode(), raised.bodyAsString());
        assertEquals("disputed", raised.bodyAsJsonObject().getJsonObject("check").getString("attribution"));
        assertEquals("open", raised.bodyAsJsonObject().getJsonObject("decision").getString("state"));
        assertEquals(409, post(dispute, RoleMatrix.EMPLOYEE, reason).statusCode(), "already disputed");

        // the manager reads the reason where the break is listed on Build health
        JsonObject listed = get(API + "/build-health?from=2026-09-01&to=2026-09-30", RoleMatrix.MANAGER).getJsonObject("ownBreaks")
                .getJsonArray("breaks").stream().map(b -> (JsonObject) b).filter(b -> prA.toString().equals(b.getString("prId")))
                .findFirst().orElseThrow();

        assertEquals("disputed", listed.getString("attribution"));
        assertEquals("test is flaky on the shared agent", listed.getJsonObject("dispute").getString("reason"));
        assertNotNull(listed.getJsonObject("dispute").getString("raisedByName"), listed.encode());

        // task 5.1: the open dispute is a Medium item for the direct manager and all.view, never for the author
        assertTrue(actionKeys(RoleMatrix.MANAGER).contains("work.build-dispute:tfs|9001"));
        assertTrue(actionKeys(RoleMatrix.ADMIN).contains("work.build-dispute:tfs|9001"));

        JsonObject audit = api.queryOne("SELECT summary FROM audit_log WHERE action = 'build.disputed' AND target_id = '" + prA + "'");

        assertEquals("own_break", new JsonObject(audit.getValue("summary").toString()).getJsonObject("before").getString("attribution"));

        JsonObject remove = new JsonObject().put("decision", "remove").put("reason", "confirmed flaky on the shared agent");

        HttpResponse<Buffer> own = post(decide, RoleMatrix.EMPLOYEE, remove.copy().put("removed_as", "flaky"));

        assertEquals(422, own.statusCode(), "never on their own PR");
        assertEquals("self_action_refused", TestApi.error(own).getString("code"));
        assertEquals(403, post(decide, RoleMatrix.PEER, remove.copy().put("removed_as", "flaky")).statusCode());

        HttpResponse<Buffer> noAs = post(decide, RoleMatrix.MANAGER, remove);

        assertEquals(422, noAs.statusCode(), "Remove needs removed_as");
        assertEquals("removed_as_required", TestApi.error(noAs).getString("code"));

        HttpResponse<Buffer> removed = post(decide, RoleMatrix.MANAGER, remove.copy().put("removed_as", "flaky"));

        assertEquals(200, removed.statusCode(), removed.bodyAsString());
        assertEquals("removed", removed.bodyAsJsonObject().getJsonObject("check").getString("attribution"));
        assertEquals("Removed by a manager as Flaky", removed.bodyAsJsonObject().getJsonObject("check").getString("why"));
        assertFalse(actionKeys(RoleMatrix.MANAGER).contains("work.build-dispute:tfs|9001"), "the decision clears the item");

        HttpResponse<Buffer> kept = post(decide, RoleMatrix.ADMIN, new JsonObject().put("decision", "keep")
                .put("reason", "the test caught a real regression"));

        assertEquals(200, kept.statusCode(), "all.view may decide; a later decision replaces the earlier one");
        assertEquals("kept", kept.bodyAsJsonObject().getJsonObject("check").getString("attribution"));
        assertEquals("kept", kept.bodyAsJsonObject().getJsonObject("decision").getString("state"));

        assertEquals(2L, api.count("SELECT count(*) FROM audit_log WHERE action = 'build.decided' AND outcome = 'success' AND target_id = '" + prA + "'"));

        JsonObject last = api.queryOne("""
                SELECT summary FROM audit_log WHERE action = 'build.decided' AND outcome = 'success' AND target_id = '%s'
                ORDER BY occurred_at DESC, id DESC LIMIT 1""".formatted(prA));

        JsonObject summary = new JsonObject(last.getValue("summary").toString());

        assertEquals("removed", summary.getJsonObject("before").getString("state"));
        assertEquals("kept", summary.getJsonObject("after").getString("state"));
        assertEquals(1L, api.count("SELECT count(*) FROM audit_log WHERE action = 'build.decided' AND outcome = 'refused'"));
    }

    @Test
    @Order(4)
    void aResyncKeepsTheDecision() throws Exception
    {
        // a later sync rewrites the build row (same source and external id); the decision is keyed by that id
        api.exec("UPDATE build_runs SET synced_at = now(), updated_at = now(), version = version + 1 WHERE external_id = 'tfs|9001'");

        JsonObject body = get(API + "/prs/" + prA + "/build", RoleMatrix.MANAGER);

        assertEquals("kept", body.getJsonObject("decision").getString("state"));
        assertEquals("kept", body.getJsonObject("check").getString("attribution"));
    }

    @Test
    @Order(5)
    void keepOnNoEvidenceCountsItAsAnOwnBreak() throws Exception
    {
        HttpResponse<Buffer> kept = post(API + "/prs/" + prB + "/build-decision", RoleMatrix.MANAGER, new JsonObject()
                .put("decision", "keep").put("reason", "confirmed broken compile with the author"));

        assertEquals(200, kept.statusCode(), kept.bodyAsString());
        assertEquals("kept", kept.bodyAsJsonObject().getJsonObject("check").getString("attribution"));
        assertEquals(false, kept.bodyAsJsonObject().getJsonObject("check").getValue("ok"));
    }

    // ------------------------------------------------------------------ 4.3 build health

    @Test
    @Order(6)
    void everyPullRequestsUserGetsBuildHealth() throws Exception
    {
        RoleMatrix.assertRoleMatrix(api, "GET " + API + "/build-health", Map.of(
                RoleMatrix.ADMIN, 200,
                RoleMatrix.MANAGER, 200,
                RoleMatrix.EMPLOYEE, 200,
                RoleMatrix.PEER, 200));

        JsonObject all = get(API + "/build-health?from=2026-09-01&to=2026-09-30", RoleMatrix.ADMIN);

        JsonObject breaks = all.getJsonObject("ownBreaks");

        assertEquals(2, breaks.getInteger("counted"), breaks.encode());
        assertEquals(new JsonObject().put("test", 1).put("unknown", 1), breaks.getJsonObject("byCategory"));
        assertEquals(TEST_A, breaks.getJsonArray("topTests").getJsonObject(0).getString("name"));
        assertEquals(4, breaks.getJsonArray("byReason").size());

        JsonObject employee = get(API + "/build-health?from=2026-09-01&to=2026-09-30", RoleMatrix.EMPLOYEE);

        assertTrue(employee.getJsonObject("ownBreaks").getJsonArray("breaks").stream()
                .allMatch(b -> priya.equals(((JsonObject) b).getString("authorId"))));
        assertEquals(2, employee.getJsonObject("ownBreaks").getJsonArray("breaks").size());
        assertTrue(get(API + "/build-health?from=2026-09-01&to=2026-09-30", RoleMatrix.PEER)
                .getJsonObject("ownBreaks").getJsonArray("breaks").isEmpty(), "the peer neither wrote nor reviewed them");

        // People · Build health: the author's own breaks against their judged PR builds; authors the user may see only
        JsonObject row = all.getJsonArray("people").stream().map(o -> (JsonObject) o)
                .filter(p -> priya.equals(p.getString("personId"))).findFirst().orElseThrow();

        assertEquals(employee.getJsonObject("ownBreaks").getInteger("counted"), row.getInteger("ownBreaks"), row.encode());
        assertTrue(row.getInteger("judged") >= row.getInteger("ownBreaks"), row.encode());
        assertEquals(row.getInteger("judged") - row.getInteger("ownBreaks"), row.getInteger("passed"), "judged = passed + own breaks");

        // passed PR builds, visible as the breaks are; judged is passed plus counted breaks
        JsonObject passed = all.getJsonObject("passedBuilds");

        assertEquals(passed.getJsonArray("builds").size(), passed.getInteger("passed"));
        assertEquals(passed.getInteger("passed") + breaks.getInteger("counted"), passed.getInteger("judged"));
        // an Employee sees their own passes (all of them, as their People row counts) and the PRs they reviewed
        JsonArray mine = employee.getJsonObject("passedBuilds").getJsonArray("builds");

        assertEquals(row.getInteger("passed"), (int) mine.stream().filter(b -> priya.equals(((JsonObject) b).getString("authorId"))).count());
        assertTrue(passed.getJsonArray("builds").getList().containsAll(mine.getList()), "never a build the Admin does not see");
        assertTrue(employee.getJsonArray("people").stream().allMatch(p -> priya.equals(((JsonObject) p).getString("personId"))),
                "an Employee's people are themselves only");
        assertTrue(get(API + "/build-health?from=2026-09-01&to=2026-09-30", RoleMatrix.PEER).getJsonArray("people").stream()
                .noneMatch(p -> priya.equals(((JsonObject) p).getString("personId"))), "reviewing a PR does not list its author");

        assertEquals(400, api.get(API + "/build-health?from=2026-09-30&to=2026-09-01", RoleMatrix.session(api, RoleMatrix.ADMIN)).statusCode());
    }

    @Test
    @Order(7)
    void nightlyRegressionsNameNoPerson() throws Exception
    {
        JsonArray nightly = get(API + "/build-health?from=2026-09-01&to=2026-09-30", RoleMatrix.MANAGER).getJsonArray("nightly");

        String encoded = nightly.encode();

        assertFalse(encoded.contains("author") || encoded.contains("requested") || encoded.contains("personId"), encoded);

        JsonObject master = row(nightly, "def-n");

        assertEquals(2, master.getInteger("redStreak"));
        assertEquals(new JsonArray().add(TEST_A), master.getJsonArray("flaky"), "red on a commit the definition built green");
        assertEquals(new JsonArray().add(TEST_B), master.getJsonArray("newFailures"));
        assertEquals(new JsonObject().put("notApplicable", true), master.getValue("noGreenSince"), "a green run in the period (calc nulls read as not applicable)");
        assertEquals("master", master.getString("branch"));

        JsonObject dev = row(nightly, "def-r");

        assertEquals("2026-09-01", dev.getString("noGreenSince"), "no green run since the period start");
        assertEquals(new JsonArray().add(TEST_B), dev.getJsonArray("failing"));
    }

    @Test
    @Order(8)
    void aSameCommitRedRunHasNoRangeAndNoPrs() throws Exception
    {
        JsonObject same = get(API + "/build-health/def-n/master/runs/" + runFlaky, RoleMatrix.EMPLOYEE);

        assertTrue(same.getBoolean("sameCommit"));
        assertEquals("same_commit", same.getJsonObject("context").getString("reason"));
        assertTrue(same.getJsonObject("context").getJsonArray("prs").isEmpty());

        JsonObject fresh = get(API + "/build-health/def-n/master/runs/" + runNew, RoleMatrix.EMPLOYEE);

        assertFalse(fresh.getBoolean("sameCommit"));
        assertEquals(new JsonArray().add(TEST_B), fresh.getJsonArray("newFailures"));

        JsonObject context = fresh.getJsonObject("context");

        assertTrue(context.getBoolean("context"));
        assertTrue(context.getBoolean("rangeUnavailable"), "TFS is not connected in the test");
        assertEquals(1, context.getJsonArray("prs").size());
        assertEquals(merged, context.getJsonArray("prs").getJsonObject(0).getString("id"));
        assertFalse(context.getJsonArray("prs").getJsonObject(0).containsKey("authorId"), "context only, never an author");

        assertEquals(404, api.get(API + "/build-health/def-r/master/runs/" + runNew, RoleMatrix.session(api, RoleMatrix.EMPLOYEE)).statusCode());
    }

    /** Task 5.1: the test-results scope item is for Admins while the TFS connection's last test warned. */
    @Test
    @Order(9)
    void anUnreadableTestScopeIsAnAdminItemUntilASyncReadsTests() throws Exception
    {
        api.exec("""
                INSERT INTO integration_connections (tool, state, test_warnings, updated_at)
                VALUES ('tfs', 'connected', '[{"code": "tfs_test_results_unreadable", "message": "Test results can''t be read"}]'::jsonb,
                        '2026-09-27T00:00:00Z')""");

        assertTrue(actionKeys(RoleMatrix.ADMIN).contains("work.build-tests-scope:tfs"));
        assertFalse(actionKeys(RoleMatrix.MANAGER).contains("work.build-tests-scope:tfs"), "Admins only");

        api.exec("UPDATE build_test_failures SET synced_at = '2026-09-28T00:00:00Z' WHERE external_id = 'tfs|9001|1|1'");

        assertFalse(actionKeys(RoleMatrix.ADMIN).contains("work.build-tests-scope:tfs"), "a sync that read a failed test clears it");
    }

    // ------------------------------------------------------------------ helpers

    private static java.util.List<String> actionKeys(String email) throws Exception
    {
        return get("/api/v1/action_center/items", email).getJsonArray("items").stream()
                .map(i -> ((JsonObject) i).getString("key")).toList();
    }

    private static JsonObject row(JsonArray nightly, String definition)
    {
        return nightly.stream().map(o -> (JsonObject) o).filter(o -> definition.equals(o.getString("definitionId"))).findFirst()
                .orElseThrow(() -> new AssertionError("no row for " + definition + " in " + nightly.encode()));
    }

    private static JsonObject get(String path, String email) throws Exception
    {
        HttpResponse<Buffer> res = api.get(path, RoleMatrix.session(api, email));

        assertEquals(200, res.statusCode(), path + " -> " + res.bodyAsString());

        assertNotNull(res.bodyAsJsonObject());

        return res.bodyAsJsonObject();
    }

    private static HttpResponse<Buffer> post(String path, String email, JsonObject body) throws Exception
    {
        return api.post(path, RoleMatrix.session(api, email), body);
    }
}
