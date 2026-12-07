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

    // Change tfs-build-attribution-and-pr-cleanup task 2.2: blocking policies decide; optional ones only when the
    // PR has no blocking Build policy. No expectation above moved: their evaluations are all blocking (the fixtures
    // set isBlocking true, and the inline helper leaves it out, which counts as blocking).

    @Test
    void blockingApprovedWithOptionalQueuedIsPassed()
    {
        assertEquals("passed", TfsMapper.buildState(new JsonArray()
                .add(build("approved"))
                .add(optional("queued"))));
    }

    @Test
    void blockingApprovedWithOptionalRejectedIsPassed()
    {
        assertEquals("passed", TfsMapper.buildState(new JsonArray()
                .add(optional("rejected"))
                .add(build("approved"))));
    }

    @Test
    void blockingQueuedOnCompletedPrStaysPending()
    {
        // Judged not_run ("Not run before merge") by PrStandard (task 3.2), not here.
        JsonArray evaluations = new JsonArray().add(build("queued")).add(optional("approved"));

        JsonObject row = TfsMapper.pullRequest(fixture("pr-102.json"), evaluations, COLLECTION);

        assertEquals("Completed", row.getString("status"));

        assertEquals("pending", row.getString("build_state"));

        assertNull(row.getValue("build_passed"));
    }

    @Test
    void optionalOnlyIsJudgedAsBefore()
    {
        assertEquals("failed", TfsMapper.buildState(new JsonArray().add(optional("approved")).add(optional("rejected"))));

        assertEquals("passed", TfsMapper.buildState(new JsonArray().add(optional("approved")).add(optional("approved"))));

        assertEquals("pending", TfsMapper.buildState(new JsonArray().add(optional("approved")).add(optional("queued"))));
    }

    @Test
    void notApplicableBlockingLeavesOptionalToDecide()
    {
        assertEquals("failed", TfsMapper.buildState(new JsonArray()
                .add(build("notApplicable"))
                .add(optional("rejected"))));
    }

    // ------------------------------------------------------------------ build_runs (task 2.2)

    @Test
    void rejectedEvaluationGivesBuildRun()
    {
        JsonObject preview = new JsonObject()
                .put("jobName", "Build job")
                .put("taskName", "Publish Test Results")
                .put("errors", new JsonArray().add(new JsonObject()
                        .put("message", "There are one or more test failures detected in result files.")
                        .put("lineNumber", 1)));

        JsonArray evaluations = evaluations("policy-103.json").copy();

        JsonObject context = evaluations.getJsonObject(0).getJsonObject("context");

        context.put("buildStartedUtc", "2026-11-25T04:06:00Z").put("buildOutputPreview", preview);

        JsonArray runs = TfsMapper.buildRuns(fixture("pr-103.json"), evaluations, COLLECTION);

        assertEquals(1, runs.size());

        JsonObject run = runs.getJsonObject(0);

        assertEquals("tfs|9103", run.getString("external_id"));

        assertEquals("7", run.getString("definition_id"));

        assertEquals("core-service-ci", run.getString("definition_name"));

        assertEquals("pullRequest", run.getString("reason"));

        assertEquals(CORE_REPO, run.getString("repository_id"));

        assertEquals(TfsMapper.ref("pull_requests", "tfs|" + CORE_REPO + "|103"), run.getJsonObject("pull_request_id"));

        assertTrue(run.getBoolean("policy_blocking"));

        assertEquals("rejected", run.getString("evaluation_status"));

        assertFalse(run.getBoolean("evaluation_stale"));

        assertEquals("2026-11-25T04:06Z", run.getString("started_at"));

        assertEquals(preview, run.getJsonObject("preview"));

        assertTrue(run.getString("url").startsWith(COLLECTION + "/"));

        assertTrue(run.getString("url").endsWith("/_build/results?buildId=9103"));

        // Read from the build itself (task 2.3), so never written from the evaluation.
        for (String column : new String[] {"result", "category", "branch", "commit_id", "detail_captured",
                "requested_for_account_id", "tests_truncated"})
        {
            assertFalse(run.containsKey(column), column);
        }
    }

    @Test
    void evaluationWithoutPreviewOrStartLeavesThemUnwritten()
    {
        JsonObject run = TfsMapper.buildRuns(fixture("pr-101.json"), evaluations("policy-101.json"), COLLECTION)
                .getJsonObject(0);

        assertEquals("queued", run.getString("evaluation_status"));

        assertFalse(run.containsKey("preview"));

        assertFalse(run.containsKey("started_at"));
    }

    @Test
    void staleWhenExpiredOrNotCurrent()
    {
        JsonObject expired = withBuild(optional("approved"), 501);

        expired.getJsonObject("context").put("isExpired", true);

        JsonObject notCurrent = withBuild(build("rejected"), 502);

        notCurrent.getJsonObject("context").put("buildIsNotCurrent", true);

        JsonArray runs = TfsMapper.buildRuns(fixture("pr-101.json"),
                new JsonArray().add(expired).add(notCurrent).add(withBuild(build("running"), 503)), COLLECTION);

        assertEquals(3, runs.size());

        assertTrue(runs.getJsonObject(0).getBoolean("evaluation_stale"));

        assertFalse(runs.getJsonObject(0).getBoolean("policy_blocking"));

        assertTrue(runs.getJsonObject(1).getBoolean("evaluation_stale"));

        assertFalse(runs.getJsonObject(2).getBoolean("evaluation_stale"));

        assertEquals("running", runs.getJsonObject(2).getString("evaluation_status"));
    }

    @Test
    void onlyBuildEvaluationsWithABuildGiveRuns()
    {
        // PR 201: only the reviewer policy. A disabled build policy and one with no build yet give nothing either.
        assertTrue(TfsMapper.buildRuns(fixture("pr-201.json"), evaluations("policy-201.json"), COLLECTION).isEmpty());

        JsonObject disabled = withBuild(build("rejected"), 601);

        disabled.getJsonObject("configuration").put("isEnabled", false);

        JsonArray runs = TfsMapper.buildRuns(fixture("pr-101.json"),
                new JsonArray().add(disabled).add(build("queued")), COLLECTION);

        assertTrue(runs.isEmpty());

        assertTrue(TfsMapper.buildRuns(fixture("pr-101.json"), null, COLLECTION).isEmpty());
    }

    @Test
    void notApplicableEvaluationStatusIsKept()
    {
        JsonObject run = TfsMapper.buildRuns(fixture("pr-101.json"),
                new JsonArray().add(withBuild(build("notApplicable"), 701)), COLLECTION).getJsonObject(0);

        assertEquals("notApplicable", run.getString("evaluation_status"));
    }

    @Test
    void buildNamedTwiceIsOneRunBlockingWhenEitherBlocks()
    {
        JsonArray runs = TfsMapper.buildRuns(fixture("pr-101.json"),
                new JsonArray().add(withBuild(optional("approved"), 801)).add(withBuild(build("approved"), 801)),
                COLLECTION);

        assertEquals(1, runs.size());

        assertTrue(runs.getJsonObject(0).getBoolean("policy_blocking"));
    }

    @Test
    void definitionIdFallsBackToPolicySettings()
    {
        JsonObject evaluation = build("rejected").put("context", new JsonObject().put("buildId", 901));

        evaluation.getJsonObject("configuration").put("settings", new JsonObject().put("buildDefinitionId", 12));

        JsonObject run = TfsMapper.buildRuns(fixture("pr-101.json"), new JsonArray().add(evaluation), COLLECTION)
                .getJsonObject(0);

        assertEquals("12", run.getString("definition_id"));

        assertNull(TfsMapper.buildUrl(null, "Project", 901));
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

    /** Spaces around the hyphen are dropped, and win over a later strict key (a CWE id in the description). */
    @Test
    void aKeyWithSpacesAroundItsHyphenIsNormalized()
    {
        assertEquals("ABC-10647", TfsMapper.workItemKey("Product 10.0.3 | ABC - 10647 | Security: fix path traversal",
                "Fixes CWE-22", "refs/heads/feature/security"));
        assertEquals("ABC-12", TfsMapper.workItemKey("Product 10.0.3 | ABC -12 | Area | x", null, null));
        assertEquals("ABC-12", TfsMapper.workItemKey("Product 10.0.3 | ABC\t-  12 | Area | x", null, null));
    }

    /** A key never spans two lines: a heading followed by a "- 3 items" bullet is not a key. */
    @Test
    void aKeyDoesNotSpanLines()
    {
        assertNull(TfsMapper.workItemKey("Export fix", "SUMMARY\n- 3 items changed", null));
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

    private static JsonObject optional(String status)
    {
        JsonObject evaluation = build(status);

        evaluation.getJsonObject("configuration").put("isBlocking", false);

        return evaluation;
    }

    private static JsonObject withBuild(JsonObject evaluation, int buildId)
    {
        return evaluation.put("context", new JsonObject()
                .put("buildId", buildId)
                .put("buildDefinitionId", 7)
                .put("buildDefinitionName", "core-service-ci"));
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
