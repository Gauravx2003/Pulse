package com.pulse.modules.connectors.tfs;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Task 2.1 of tfs-build-attribution-and-pr-cleanup: {@link BuildFailureClassifier}, one case per pattern and per
 * ordering rule. Messages are anonymized from the 2026-12-04 probe (agent, person and path names replaced).
 */
class BuildFailureClassifierTest
{
    private static final String TIMEOUT =
            "The job running on agent Build-Agent-01 ran longer than the maximum time of 120 minutes. "
                    + "For more information, see https://go.microsoft.com/fwlink/?linkid=2077134";

    private static final String CANCELED_BY = "The build was canceled by Person A.";

    private static final String TEST_FAILURES = "There are one or more test failures detected in result files. "
            + "Detailed summary of published test results can be viewed in the Tests tab.";

    private static final String BUILD_FAILED = "Build failed.";

    private static final String EXIT_CODE = "Bash exited with code '1'.";

    // ------------------------------------------------------------------ one case per rule

    @Test
    void agentTimeoutIsInfraEvenThoughTheJobIsCanceled()
    {
        JsonArray records = new JsonArray()
                .add(record("Job", "Build job", "canceled", TIMEOUT))
                .add(record("Stage", "Build", "canceled"));

        JsonObject verdict = BuildFailureClassifier.classify("canceled", records, null, null);

        assertEquals("infra", verdict.getString("category"));

        assertEquals(TIMEOUT, verdict.getString("evidence"));
    }

    @Test
    void eachInfraPatternIsInfra()
    {
        for (String message : new String[] {
                TIMEOUT,
                "We stopped hearing from agent Build-Agent-02. Verify the agent machine is running. "
                        + "The agent lost communication with the server.",
                "The agent Build-Agent-03 is offline.",
                "Agent Build-Agent-04 was disconnected.",
                "The agent Build-Agent-05 was removed from the pool.",
                "System.IO.IOException: No space left on device : '/agent/_work/1/s/out.log'",
                "Could not find a pool with name Pool-A."})
        {
            assertEquals("infra", BuildFailureClassifier.category("failed",
                    new JsonArray().add(record("Task", "Build", "failed", message)), null, null), message);
        }
    }

    @Test
    void personsCancelIsCanceled()
    {
        JsonArray records = new JsonArray().add(record("Job", "Build job", "canceled", CANCELED_BY));

        JsonObject verdict = BuildFailureClassifier.classify("canceled", records, null, null);

        assertEquals("canceled", verdict.getString("category"));

        assertEquals(CANCELED_BY, verdict.getString("evidence"));
    }

    @Test
    void canceledResultAloneIsCanceled()
    {
        assertEquals("canceled", BuildFailureClassifier.category("canceled", new JsonArray(), null, null));
    }

    @Test
    void canceledJobWithoutInfraMessageIsCanceled()
    {
        JsonArray records = new JsonArray().add(record("Job", "Build job", "canceled"));

        assertEquals("canceled", BuildFailureClassifier.category("failed", records, null, null));
    }

    @Test
    void canceledByMessageIsCanceledOnAFailedResult()
    {
        JsonArray records = new JsonArray().add(record("Task", "Deploy", "failed", CANCELED_BY));

        assertEquals("canceled", BuildFailureClassifier.category("failed", records, null, null));
    }

    @Test
    void testFailuresDetectedIsTest()
    {
        JsonArray records = new JsonArray().add(record("Task", "Publish Test Results", "failed", TEST_FAILURES));

        JsonObject verdict = BuildFailureClassifier.classify("failed", records, null, null);

        assertEquals("test", verdict.getString("category"));

        assertEquals(TEST_FAILURES, verdict.getString("evidence"));
    }

    @Test
    void failedTestRunIsTestWithoutAMessage()
    {
        JsonArray runs = new JsonArray().add(new JsonObject().put("totalTests", 8).put("passedTests", 7));

        assertEquals("test", BuildFailureClassifier.category("failed", new JsonArray(), runs, null));
    }

    @Test
    void buildFailedIsBuildScript()
    {
        JsonArray records = new JsonArray().add(record("Task", "Compile service", "failed", BUILD_FAILED));

        JsonObject verdict = BuildFailureClassifier.classify("failed", records, null, null);

        assertEquals("build_script", verdict.getString("category"));

        assertEquals(BUILD_FAILED, verdict.getString("evidence"));
    }

    @Test
    void nonZeroExitOnCustomTaskIsBuildScript()
    {
        JsonArray records = new JsonArray().add(record("Task", "Package UI", "failed", EXIT_CODE));

        assertEquals("build_script", BuildFailureClassifier.category("failed", records, null, null));
    }

    @Test
    void emptyPreviewWithNoBuildIsUnknown()
    {
        JsonObject verdict = BuildFailureClassifier.classify(null, null, null, new JsonObject());

        assertEquals("unknown", verdict.getString("category"));

        assertNull(verdict.getString("evidence"));

        assertEquals("unknown", BuildFailureClassifier.category(null, null, null, null));

        assertEquals("unknown", BuildFailureClassifier.category(null, null, null,
                new JsonObject().put("jobName", "Build job").put("errors", new JsonArray())));
    }

    // ------------------------------------------------------------------ the preview counts as evidence

    @Test
    void deletedBuildClassifiesFromItsPreview()
    {
        assertEquals("infra", BuildFailureClassifier.category(null, null, null, preview(TIMEOUT)));

        assertEquals("test", BuildFailureClassifier.category(null, null, null, preview(TEST_FAILURES)));

        assertEquals("build_script", BuildFailureClassifier.category(null, null, null, preview(BUILD_FAILED)));
    }

    // ------------------------------------------------------------------ ordering

    @Test
    void infraWinsOverTestFailures()
    {
        JsonArray records = new JsonArray()
                .add(record("Task", "Publish Test Results", "failed", TEST_FAILURES))
                .add(record("Job", "Build job", "canceled", TIMEOUT));

        JsonArray runs = new JsonArray().add(new JsonObject().put("totalTests", 8).put("passedTests", 6));

        assertEquals("infra", BuildFailureClassifier.category("failed", records, runs, null));
    }

    @Test
    void canceledWinsOverTestFailures()
    {
        JsonArray records = new JsonArray()
                .add(record("Task", "Publish Test Results", "failed", TEST_FAILURES))
                .add(record("Job", "Build job", "canceled", CANCELED_BY));

        assertEquals("canceled", BuildFailureClassifier.category("canceled", records, null, null));
    }

    @Test
    void testWinsOverBuildScript()
    {
        JsonArray records = new JsonArray()
                .add(record("Task", "Compile service", "failed", BUILD_FAILED))
                .add(record("Task", "Publish Test Results", "failed", TEST_FAILURES));

        assertEquals("test", BuildFailureClassifier.category("failed", records, null, null));
    }

    @Test
    void passingTestRunsDoNotMakeItTest()
    {
        JsonArray records = new JsonArray().add(record("Task", "Compile service", "failed", BUILD_FAILED));

        JsonArray runs = new JsonArray().add(new JsonObject().put("totalTests", 8).put("passedTests", 8));

        assertEquals("build_script", BuildFailureClassifier.category("failed", records, runs, null));
    }

    @Test
    void patternsAreCaseInsensitive()
    {
        assertEquals("infra", BuildFailureClassifier.category("failed",
                new JsonArray().add(record("Job", "Build job", "failed", TIMEOUT.toUpperCase())), null, null));
    }

    @Test
    void successfulBuildHasNoCategory()
    {
        assertNull(BuildFailureClassifier.classify("succeeded", null, null, null));

        assertNull(BuildFailureClassifier.category("partiallySucceeded",
                new JsonArray().add(record("Task", "Lint", "failed", BUILD_FAILED)), null, null));
    }

    // ------------------------------------------------------------------ helpers

    private static JsonObject record(String type, String name, String result, String... errors)
    {
        return new JsonObject()
                .put("record_type", type)
                .put("name", name)
                .put("result", result)
                .put("errors", new JsonArray(List.of(errors)));
    }

    private static JsonObject preview(String message)
    {
        return new JsonObject()
                .put("jobName", "Build job")
                .put("taskName", "Build")
                .put("errors", new JsonArray().add(new JsonObject().put("message", message).put("lineNumber", 12)));
    }
}
