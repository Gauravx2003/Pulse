package com.pulse.modules.rules;

import com.pulse.calc.core.RuleCatalogue;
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

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code GET /api/v1/rules/usage}: which features the workspace uses, so the Rules screen tucks away the rules of
 * unused ones. Through the real server with the demo seed of the modules whose tables it reads.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class RulesUsageTest
{
    private static final int PORT = 18_153;

    private static final List<String> FEATURES = List.of("reviewComments", "githubPrs", "slack", "worklogs",
            "untrackedWork", "proactiveFix", "visits", "training");

    private static TestApi api;

    private static TestApi.Session admin;

    @BeforeAll
    static void start() throws Exception
    {
        api = TestApi.start(PORT, null, "work", "pull_requests", "integrations", "effort", "visits", "reviews",
                "training");

        admin = RoleMatrix.session(api, RoleMatrix.ADMIN);
    }

    @AfterAll
    static void stop() throws Exception
    {
        if (api != null)
        {
            api.close();
        }
    }

    private static JsonObject usage() throws Exception
    {
        HttpResponse<Buffer> res = api.get("/api/v1/rules/usage", admin);

        assertEquals(200, res.statusCode(), res.bodyAsString());

        return res.bodyAsJsonObject();
    }

    private static JsonObject feature(JsonObject usage, String key)
    {
        return usage.getJsonObject("features").getJsonObject(key);
    }

    private static void savePr(JsonObject values) throws Exception
    {
        int version = api.get("/api/v1/rules/groups", admin).bodyAsJsonObject().getInteger("version");
        HttpResponse<Buffer> res = api.put("/api/v1/rules/groups/" + RuleCatalogue.PR_STANDARD, admin,
                new JsonObject().put("values", values).put("version", version));

        assertEquals(200, res.statusCode(), res.bodyAsString());
    }

    @Test
    @Order(1)
    void onlyRuleEditorsReadUsage() throws Exception
    {
        RoleMatrix.assertRoleMatrix(api, "GET /api/v1/rules/usage", Map.of(
                RoleMatrix.ADMIN, 200,
                RoleMatrix.MANAGER, 403,
                RoleMatrix.EMPLOYEE, 403,
                RoleMatrix.PEER, 403));
    }

    @Test
    @Order(2)
    void theDemoSeedUsesEveryFeature() throws Exception
    {
        JsonObject usage = usage();

        for (String key : FEATURES)
        {
            assertTrue(feature(usage, key).getBoolean("used"), key + " is used on the demo seed");
            assertNull(feature(usage, key).getValue("reason"), key + " carries no reason while used");
        }

        JsonArray repos = usage.getJsonArray("repos");

        assertFalse(repos.isEmpty());

        JsonObject repo = repos.getJsonObject(0);

        assertTrue(repo.containsKey("tool") && repo.containsKey("repo"));
        assertTrue(repo.getLong("humanComments") >= repo.getLong("prsWithComments"));
    }

    /** PRs with a human review comment are counted against "Review signals on at", and a forced on wins. */
    @Test
    @Order(3)
    void reviewCommentsFollowTheReviewSignalsThreshold() throws Exception
    {
        long most = usage().getJsonArray("repos").stream()
                .mapToLong(r -> ((JsonObject) r).getLong("prsWithComments"))
                .max()
                .orElse(0);

        assertTrue(most < 50, "the demo's busiest repo stays below the highest threshold");

        savePr(new JsonObject().put("prReviewSignalsMinPrs", 50));

        JsonObject comments = feature(usage(), "reviewComments");

        assertFalse(comments.getBoolean("used"));
        assertEquals("No repo has 50 PRs with a human review comment (most: " + most + ")", comments.getString("reason"));

        savePr(new JsonObject().put("prReviewSignals", "on"));
        assertTrue(feature(usage(), "reviewComments").getBoolean("used"), "review signals forced on keep the rules");

        savePr(new JsonObject().put("prReviewSignals", "auto").put("prReviewSignalsMinPrs", 5));
        assertTrue(feature(usage(), "reviewComments").getBoolean("used"));
    }

    /** Runs last: it empties the tables the features are read from. */
    @Test
    @Order(4)
    void anUnusedFeatureSaysWhy() throws Exception
    {
        api.exec("UPDATE integration_settings SET method = NULL WHERE tool IN ('sl', 'gh')");
        api.exec("UPDATE pull_requests SET tool = 'TFS' WHERE tool = 'GitHub'");
        api.exec("DELETE FROM worklogs");
        api.exec("DELETE FROM extra_items WHERE kind IN ('untracked', 'proactivefix')");
        api.exec("DELETE FROM visits");
        api.exec("DELETE FROM training_assignments");
        api.exec("UPDATE training_plans SET deleted_at = now()");

        JsonObject usage = usage();

        assertEquals(Map.of(
                        "githubPrs", "GitHub is not connected and no GitHub PR is stored",
                        "slack", "Slack is not connected",
                        "worklogs", "No Jira worklogs are stored",
                        "untrackedWork", "No untracked-work extra-mile item was detected or claimed",
                        "proactiveFix", "No proactive-fix extra-mile item was detected or claimed",
                        "visits", "No customer visit is recorded",
                        "training", "No training plan or assignment exists"),
                Map.of(
                        "githubPrs", feature(usage, "githubPrs").getString("reason"),
                        "slack", feature(usage, "slack").getString("reason"),
                        "worklogs", feature(usage, "worklogs").getString("reason"),
                        "untrackedWork", feature(usage, "untrackedWork").getString("reason"),
                        "proactiveFix", feature(usage, "proactiveFix").getString("reason"),
                        "visits", feature(usage, "visits").getString("reason"),
                        "training", feature(usage, "training").getString("reason")));

        for (String key : List.of("githubPrs", "slack", "worklogs", "untrackedWork", "proactiveFix", "visits", "training"))
        {
            assertFalse(feature(usage, key).getBoolean("used"), key);
        }
    }
}
