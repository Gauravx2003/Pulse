package com.pulse.modules.connectors.tfs;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Gives a failed build exactly one failure category (change tfs-build-attribution-and-pr-cleanup, design.md
 * decision 3). Pure: no I/O. The first rule that matches wins:
 * <ol>
 *   <li>{@code infra}: a message says the agent timed out, was lost or ran out of resources</li>
 *   <li>{@code canceled}: the build's result is {@code canceled}, a Job is {@code canceled} with no infra message,
 *       or a message says the build was canceled by someone</li>
 *   <li>{@code test}: a message says test failures were detected, or a test run has fewer passed tests than tests</li>
 *   <li>{@code build_script}: any failed record or the preview carries an error</li>
 *   <li>{@code unknown}: nothing was captured (in practice: the build was deleted before any timeline, test run or
 *       preview error was read)</li>
 * </ol>
 * The messages are the failed records' errors and the policy preview's errors, so a deleted build still classifies
 * from its preview. The patterns are constants, not Rules values: a wrong pattern changes fairness, which needs a
 * code review.
 */
final class BuildFailureClassifier
{
    static final String INFRA = "infra";

    static final String CANCELED = "canceled";

    static final String TEST = "test";

    static final String BUILD_SCRIPT = "build_script";

    static final String UNKNOWN = "unknown";

    /** Agent timeout, lost agent, no resources. */
    static final List<Pattern> INFRA_PATTERNS = List.of(
            Pattern.compile("ran longer than the maximum time", Pattern.CASE_INSENSITIVE),
            Pattern.compile("lost communication with the server", Pattern.CASE_INSENSITIVE),
            Pattern.compile("agent .* (offline|disconnected|was removed)", Pattern.CASE_INSENSITIVE),
            Pattern.compile("no space left on device", Pattern.CASE_INSENSITIVE),
            Pattern.compile("could not find a pool", Pattern.CASE_INSENSITIVE));

    /** A person's (or the system's) cancel. */
    static final Pattern CANCELED_PATTERN = Pattern.compile("was canceled by", Pattern.CASE_INSENSITIVE);

    /** The Publish Test Results task's error when a result file has failed tests. */
    static final Pattern TEST_PATTERN = Pattern.compile("test failures detected", Pattern.CASE_INSENSITIVE);

    private static final String RESULT_CANCELED = "canceled";

    private BuildFailureClassifier()
    {
    }

    /**
     * The category of a failed build, or null for a build that did not fail ({@code succeeded},
     * {@code partiallySucceeded}).
     *
     * @param result        the build's result, or null when unknown (the build was deleted before it was read)
     * @param failedRecords the failed timeline records as {@code build_failed_steps} holds them:
     *                      {@code {record_type, name, result, errors: [message]}}; may be null
     * @param testRuns      the build's test runs, each with {@code totalTests} and {@code passedTests}; may be null
     * @param preview       the policy evaluation's {@code buildOutputPreview}
     *                      ({@code {jobName, taskName, errors: [{message}]}}); may be null
     */
    static String category(String result, JsonArray failedRecords, JsonArray testRuns, JsonObject preview)
    {
        JsonObject verdict = classify(result, failedRecords, testRuns, preview);

        return verdict == null ? null : verdict.getString("category");
    }

    /**
     * {@link #category} with the evidence it came from: {@code {category, evidence}}, where {@code evidence} is the
     * message that matched (null when the rule matched on a result, a Job's state or test-run counts, or for
     * {@code unknown}). Null for a build that did not fail.
     */
    static JsonObject classify(String result, JsonArray failedRecords, JsonArray testRuns, JsonObject preview)
    {
        if (result != null && !isFailedResult(result))
        {
            return null;
        }

        List<String> messages = messages(failedRecords, preview);

        for (String message : messages)
        {
            for (Pattern pattern : INFRA_PATTERNS)
            {
                if (pattern.matcher(message).find())
                {
                    return verdict(INFRA, message);
                }
            }
        }

        if (RESULT_CANCELED.equalsIgnoreCase(result) || hasCanceledJob(failedRecords))
        {
            return verdict(CANCELED, firstMatching(messages, CANCELED_PATTERN));
        }

        String canceledBy = firstMatching(messages, CANCELED_PATTERN);

        if (canceledBy != null)
        {
            return verdict(CANCELED, canceledBy);
        }

        String testMessage = firstMatching(messages, TEST_PATTERN);

        if (testMessage != null || hasFailedTests(testRuns))
        {
            return verdict(TEST, testMessage);
        }

        if (!messages.isEmpty())
        {
            return verdict(BUILD_SCRIPT, messages.get(0));
        }

        return verdict(UNKNOWN, null);
    }

    /** True for a result under which the build failed: {@code failed}, {@code canceled} or {@code none}. */
    private static boolean isFailedResult(String result)
    {
        String r = result.toLowerCase(Locale.ROOT);

        return !"succeeded".equals(r) && !"partiallysucceeded".equals(r);
    }

    /** The failed records' errors, then the preview's, blanks dropped, in order. */
    static List<String> messages(JsonArray failedRecords, JsonObject preview)
    {
        List<String> out = new ArrayList<>();

        if (failedRecords != null)
        {
            for (Object o : failedRecords)
            {
                if (o instanceof JsonObject record)
                {
                    for (Object e : record.getJsonArray("errors", new JsonArray()))
                    {
                        add(out, e instanceof String s ? s : null);
                    }
                }
            }
        }

        if (preview != null)
        {
            for (Object o : preview.getJsonArray("errors", new JsonArray()))
            {
                add(out, o instanceof JsonObject error ? error.getString("message")
                        : o instanceof String s ? s : null);
            }
        }

        return out;
    }

    private static void add(List<String> out, String message)
    {
        if (message != null && !message.isBlank())
        {
            out.add(message);
        }
    }

    private static boolean hasCanceledJob(JsonArray failedRecords)
    {
        if (failedRecords == null)
        {
            return false;
        }

        for (Object o : failedRecords)
        {
            if (o instanceof JsonObject record
                    && "Job".equalsIgnoreCase(record.getString("record_type", ""))
                    && RESULT_CANCELED.equalsIgnoreCase(record.getString("result", "")))
            {
                return true;
            }
        }

        return false;
    }

    private static boolean hasFailedTests(JsonArray testRuns)
    {
        if (testRuns == null)
        {
            return false;
        }

        for (Object o : testRuns)
        {
            if (o instanceof JsonObject run
                    && run.getInteger("totalTests", 0) > run.getInteger("passedTests", 0))
            {
                return true;
            }
        }

        return false;
    }

    private static String firstMatching(List<String> messages, Pattern pattern)
    {
        for (String message : messages)
        {
            if (pattern.matcher(message).find())
            {
                return message;
            }
        }

        return null;
    }

    private static JsonObject verdict(String category, String evidence)
    {
        return new JsonObject().put("category", category).put("evidence", evidence);
    }
}
