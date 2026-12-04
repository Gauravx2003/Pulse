package com.pulse.modules.connectors.tfs;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Task 4.1 of tfs-live-connector: {@link TfsMapper#pullRequest} and its parts. Every {@code build_state} row,
 * the work-item key order (title, description, branch) and a draft, from the anonymized fixtures and small
 * inline cases.
 */
class TfsMapperPrTest
{
    private static final String COLLECTION = "https://tfs.example.local:8443/DefaultCollection";

    private static final String CORE_REPO = "5e3a1b7c-9d2f-4a6e-8b0c-1f4d7a2e9c11";

    // ------------------------------------------------------------------ build_state

    @Test
    void noBuildEvaluationIsNa()
    {
        assertEquals("na", TfsMapper.buildState(new JsonArray()));

        assertEquals("na", TfsMapper.buildState(null));
    }

    @Test
    void onlyNonBuildPoliciesIsNa()
    {
        // PR 201 targets a feature branch: only the reviewer policy applies.
        assertEquals("na", TfsMapper.buildState(evaluations("policy-201.json")));
    }

    @Test
    void rejectedBuildIsFailed()
    {
        assertEquals("failed", TfsMapper.buildState(evaluations("policy-103.json")));

        assertEquals("failed", TfsMapper.buildState(new JsonArray()
                .add(build("approved"))
                .add(build("rejected"))));
    }

    @Test
    void allApprovedBuildsArePassed()
    {
        assertEquals("passed", TfsMapper.buildState(evaluations("policy-102.json")));

        assertEquals("passed", TfsMapper.buildState(new JsonArray().add(build("approved")).add(build("approved"))));
    }

    @Test
    void queuedOrRunningBuildIsPending()
    {
        assertEquals("pending", TfsMapper.buildState(evaluations("policy-101.json")));

        assertEquals("pending", TfsMapper.buildState(new JsonArray().add(build("running"))));

        assertEquals("pending", TfsMapper.buildState(new JsonArray().add(build("approved")).add(build("queued"))));
    }

    @Test
    void notApplicableOrDisabledBuildCountsAsNone()
    {
        assertEquals("na", TfsMapper.buildState(new JsonArray().add(build("notApplicable"))));

        JsonObject disabled = build("rejected");

        disabled.getJsonObject("configuration").put("isEnabled", false);

        assertEquals("na", TfsMapper.buildState(new JsonArray().add(disabled)));
    }

    @Test
    void buildPassedFollowsBuildState()
    {
        assertEquals(Boolean.TRUE, TfsMapper.buildPassed("passed"));

        assertEquals(Boolean.FALSE, TfsMapper.buildPassed("failed"));

        assertNull(TfsMapper.buildPassed("pending"));

        assertNull(TfsMapper.buildPassed("na"));
    }

    // ------------------------------------------------------------------ work item key

    @Test
    void keyFromTitleFirst()
    {
        assertEquals("ABC-123", TfsMapper.workItemKey("Product 5.2 | ABC-123 | Alerts | Add check",
                "Fixes ABC-200", "refs/heads/feature/ABC-300-x"));
    }

    @Test
    void keyFromDescriptionWhenTitleHasNone()
    {
        // PR 102: title has no key, the description names ABC-124, the branch ABC-125.
        JsonObject row = TfsMapper.pullRequest(fixture("pr-102.json"), null, COLLECTION);

        assertEquals("ABC-124", row.getString("work_item_key"));
    }

    @Test
    void keyFromBranchWhenTitleAndDescriptionHaveNone()
    {
        assertEquals("ABC-123", TfsMapper.workItemKey("Export fix", "No key here.", "refs/heads/feature/ABC-123-export"));
    }

    @Test
    void noKeyAnywhereIsNull()
    {
        assertNull(TfsMapper.workItemKey("fixed stuff.", "", "refs/heads/feature/split-handlers"));

        assertNull(TfsMapper.workItemKey(null, null, null));
    }

    @Test
    void lowerCaseKeyIsNotAKey()
    {
        assertNull(TfsMapper.workItemKey("abc-123 fix", null, null));
    }

    // ------------------------------------------------------------------ drafts and rows

    @Test
    void draftIsMarked()
    {
        JsonObject row = TfsMapper.pullRequest(fixture("pr-104.json"), evaluations("policy-104.json"), COLLECTION);

        assertTrue(row.getBoolean("is_draft"));

        assertEquals("Active", row.getString("status"));

        assertEquals("na", row.getString("build_state"));

        assertEquals("ABC-130", row.getString("work_item_key"));
    }

    @Test
    void activePrRow()
    {
        JsonObject row = TfsMapper.pullRequest(fixture("pr-101.json"), evaluations("policy-101.json"), COLLECTION);

        assertEquals("tfs|" + CORE_REPO + "|101", row.getString("external_id"));

        assertEquals("!101", row.getString("number"));

        assertEquals("TFS", row.getString("tool"));

        assertEquals("core-service", row.getString("repo"));

        assertEquals("Active", row.getString("status"));

        assertFalse(row.getBoolean("is_draft"));

        assertEquals("a1a1a1a1-0000-4000-8000-00000000000a", row.getString("author_account_id"));

        assertEquals("2026-11-28T06:30Z", row.getString("opened_at"));

        assertNull(row.getString("merged_at"));

        assertEquals("pending", row.getString("build_state"));

        assertNull(row.getValue("build_passed"));

        assertEquals(new JsonArray().add("summary").add("how it was tested"), row.getJsonArray("description_headings"));

        assertEquals("feature/ABC-123-threshold", row.getString("source_branch"));

        assertEquals("master", row.getString("target_branch"));

        assertEquals(COLLECTION + "/PRJ/_git/core-service/pullrequest/101", row.getString("url"));
    }

    @Test
    void completedPrHasMergedAt()
    {
        JsonObject row = TfsMapper.pullRequest(fixture("pr-102.json"), evaluations("policy-102.json"), COLLECTION);

        assertEquals("Completed", row.getString("status"));

        assertEquals("2026-11-26T09:15Z", row.getString("merged_at"));

        assertEquals("passed", row.getString("build_state"));

        assertEquals(Boolean.TRUE, row.getBoolean("build_passed"));

        assertEquals(new JsonArray().add("problem").add("fix"), row.getJsonArray("description_headings"));
    }

    @Test
    void abandonedPrHasNoMergedAt()
    {
        JsonObject row = TfsMapper.pullRequest(fixture("pr-103.json"), evaluations("policy-103.json"), COLLECTION);

        assertEquals("Abandoned", row.getString("status"));

        assertNull(row.getString("merged_at"));

        assertEquals("failed", row.getString("build_state"));

        assertEquals(new JsonArray(), row.getJsonArray("description_headings"));

        assertEquals("ABC-126", row.getString("work_item_key"));
    }

    @Test
    void featureBranchTargetIsNa()
    {
        JsonObject row = TfsMapper.pullRequest(fixture("pr-201.json"), evaluations("policy-201.json"), COLLECTION);

        assertEquals("feature/ABC-127-tiles", row.getString("target_branch"));

        assertEquals("na", row.getString("build_state"));

        assertEquals("web-ui", row.getString("repo"));
    }

    @Test
    void prWithoutIdOrDateIsSkipped()
    {
        assertNull(TfsMapper.pullRequest(new JsonObject(), null, COLLECTION));

        JsonObject pr = fixture("pr-101.json");

        pr.remove("creationDate");

        assertNull(TfsMapper.pullRequest(pr, null, COLLECTION));
    }

    // ------------------------------------------------------------------ parts

    @Test
    void headingsTrimmedLowerCasedAndCrLfSafe()
    {
        assertEquals(new JsonArray().add("summary").add("risk / rollback"),
                TfsMapper.descriptionHeadings("#  Summary  \r\ntext\r\n### Risk / Rollback\r\n#not a heading"));

        assertEquals(new JsonArray(), TfsMapper.descriptionHeadings(null));
    }

    @Test
    void statusMapping()
    {
        assertEquals("Active", TfsMapper.status("active"));

        assertEquals("Completed", TfsMapper.status("completed"));

        assertEquals("Abandoned", TfsMapper.status("abandoned"));

        assertEquals("Active", TfsMapper.status("notSet"));

        assertEquals("Active", TfsMapper.status(null));
    }

    @Test
    void branchStripsRefsHeads()
    {
        assertEquals("feature/x", TfsMapper.branch("refs/heads/feature/x"));

        assertEquals("refs/tags/v1", TfsMapper.branch("refs/tags/v1"));

        assertNull(TfsMapper.branch(null));
    }

    @Test
    void urlEncodesProjectAndRepository()
    {
        JsonObject repository = new JsonObject()
                .put("name", "web ui")
                .put("project", new JsonObject().put("name", "My Project"));

        assertEquals(COLLECTION + "/My%20Project/_git/web%20ui/pullrequest/7", TfsMapper.prUrl(COLLECTION, repository, 7));
    }

    @Test
    void unsetTfsDateIsNull()
    {
        assertNull(TfsMapper.iso("0001-01-01T00:00:00"));

        assertEquals("2026-11-28T06:30:00.123456700Z", TfsMapper.iso("2026-11-28T06:30:00.1234567Z"));
    }

    // ------------------------------------------------------------------ helpers

    private static JsonObject build(String status)
    {
        return new JsonObject()
                .put("configuration", new JsonObject()
                        .put("isEnabled", true)
                        .put("isDeleted", false)
                        .put("type", new JsonObject()
                                .put("id", TfsMapper.BUILD_POLICY_TYPE_ID)
                                .put("displayName", "Build")))
                .put("status", status);
    }

    private static JsonArray evaluations(String file)
    {
        return fixture(file).getJsonArray("value");
    }

    private static JsonObject fixture(String file)
    {
        return TfsFixtures.json(file);
    }
}
