package com.pulse.modules.connectors.tfs;

import com.pulse.platform.live.LiveContext;
import com.pulse.platform.live.LiveHttpException;
import io.vertx.core.Future;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Build failure evidence, read at sync time before the tool's retention deletes it (change
 * tfs-build-attribution-and-pr-cleanup, tasks 2.3 and 2.4, design.md decision 2). All calls are GETs, through
 * {@link TfsConnector#get}, so each carries the pinned API version.
 *
 * <p><b>Once per build.</b> A {@code build_runs} row whose stored copy is complete ({@link #complete}) gets no call at
 * all. Otherwise:
 * <ul>
 *   <li>a PR build is read with {@code GET build/builds/{id}}; a 404 (deleted) keeps the evaluation's preview, and a
 *       rejected evaluation is then classified from that preview alone, which also marks the row final;</li>
 *   <li>a finished failed build gets its timeline (an empty body is no records), its test runs by {@code buildUri},
 *       and the failed results of each run with failed tests, at most {@value #MAX_TESTS} per build, with
 *       {@code tests_truncated} set when there were more;</li>
 *   <li>a running build is read again at the next sync.</li>
 * </ul>
 *
 * <p><b>Nightly and CI builds</b> ({@link #nightly}): the completed scheduled and CI builds since {@code from − 24 h},
 * kept only on the {@code buildHealthBranches} Rules list (default {@link #DEFAULT_BRANCHES}) and only for those
 * reasons, before any detail is read; the failed ones then get the same detail.
 *
 * <p>Error messages are truncated: a failed step keeps its first {@value #MAX_STEP_ERRORS} errors of at most
 * {@value #STEP_ERROR_LENGTH} characters, a failed test its message of at most {@value #TEST_ERROR_LENGTH}.
 */
final class TfsBuildReader
{
    /** The most failed tests stored per build. */
    static final int MAX_TESTS = 200;

    /** The most error messages stored per failed step. */
    static final int MAX_STEP_ERRORS = 5;

    /** The longest stored step error message, in characters. */
    static final int STEP_ERROR_LENGTH = 500;

    /** The longest stored test error message, in characters. */
    static final int TEST_ERROR_LENGTH = 1000;

    /** Builds per nightly list page. */
    static final int BUILD_PAGE = 200;

    /** Nightly builds per ingest page. */
    static final int INGEST_BATCH = 25;

    /** How far before the window a nightly read starts: ingest is idempotent and complete rows are skipped. */
    static final Duration OVERLAP = Duration.ofHours(24);

    /** The Rules key of the shared branches. */
    static final String BRANCHES_RULE = "buildHealthBranches";

    /** The shared branches while the Rules list is not saved. */
    static final List<String> DEFAULT_BRANCHES = List.of("master", "main", "dev");

    /** The build reasons read for nightly regressions: never manual builds. */
    static final List<String> NIGHTLY_REASONS = List.of("schedule", "individualCI", "batchedCI");

    /** The stored columns that tell whether a row is complete. */
    static final List<String> STORED_COLUMNS = List.of("result", "category", "detail_captured");

    /** The {@code build_runs.result} values, by lower-cased TFS build result. */
    private static final Map<String, String> RESULTS = Map.of(
            "none", "none",
            "succeeded", "succeeded",
            "partiallysucceeded", "partiallySucceeded",
            "failed", "failed",
            "canceled", "canceled");

    /** The timeline record types kept as failed steps. */
    private static final Map<String, String> RECORD_TYPES = Map.of("stage", "Stage", "job", "Job", "task", "Task");

    private final LiveContext ctx;

    private final Consumer<JsonObject> identity;

    private int builds;

    private int testsUnreadable;

    /**
     * @param identity takes every {@code requestedFor} identity seen, so its account is resolved with the PR people
     */
    TfsBuildReader(LiveContext ctx, Consumer<JsonObject> identity)
    {
        this.ctx = ctx;
        this.identity = identity;
    }

    /** Build rows written so far. */
    int builds()
    {
        return builds;
    }

    /** Builds whose test results the token could not read (401 or 403 on test runs): Test Management (Read). */
    int testsUnreadable()
    {
        return testsUnreadable;
    }

    // ------------------------------------------------------------------ detail

    /**
     * The entities {@code build_runs}, {@code build_failed_steps} and {@code build_test_failures} for these rows, in
     * that order (children reference their build). Each row is completed in place from its build: {@code listed}
     * holds builds already read by id (the nightly list), and the rest are read with {@code GET builds/{id}} unless
     * their stored copy is complete.
     */
    Future<JsonArray> withDetail(JsonArray rows, Map<String, JsonObject> listed)
    {
        if (rows.isEmpty())
        {
            return Future.succeededFuture(entities(rows, new JsonArray(), new JsonArray()));
        }

        List<String> ids = new ArrayList<>();

        rows.forEach(r -> ids.add(((JsonObject) r).getString("external_id")));

        return ctx.lookup("build_runs", ids, STORED_COLUMNS).compose(found ->
        {
            Map<String, JsonObject> stored = new HashMap<>();

            found.forEach(r -> stored.put(((JsonObject) r).getString("external_id"), (JsonObject) r));

            JsonArray steps = new JsonArray();

            JsonArray tests = new JsonArray();

            Future<Void> chain = Future.succeededFuture();

            for (Object o : rows)
            {
                JsonObject row = (JsonObject) o;

                String externalId = row.getString("external_id");

                if (complete(stored.get(externalId)))
                {
                    continue;
                }

                JsonObject build = listed.get(externalId);

                chain = chain.compose(v -> (build != null ? Future.succeededFuture(build) : build(externalId))
                        .compose(b -> fill(row, b, steps, tests)));
            }

            return chain.map(v ->
            {
                builds += rows.size();

                return entities(rows, steps, tests);
            });
        });
    }

    /**
     * True when the stored row needs no more reading: its detail was captured, it already has a category (a deleted
     * build classified from its preview), or it finished without failing.
     */
    static boolean complete(JsonObject stored)
    {
        if (stored == null)
        {
            return false;
        }

        String result = stored.getString("result");

        return Boolean.TRUE.equals(stored.getBoolean("detail_captured"))
                || stored.getString("category") != null
                || "succeeded".equals(result) || "partiallySucceeded".equals(result);
    }

    /** {@code GET builds/{id}}; null when the tool no longer has the build (404). */
    private Future<JsonObject> build(String externalId)
    {
        return TfsConnector.get(ctx, buildsPath() + "/" + buildId(externalId), null).compose(res ->
        {
            int status = res.getInteger("status");

            if (status == 404)
            {
                return Future.succeededFuture(null);
            }

            return body(res);
        });
    }

    /** Completes {@code row} from {@code build} (null: deleted), adding a failed build's steps and tests. */
    private Future<Void> fill(JsonObject row, JsonObject build, JsonArray steps, JsonArray tests)
    {
        JsonObject preview = row.getJsonObject("preview");

        if (build == null)
        {
            // deleted before any read: the preview is all there is, and a rejected evaluation is a failed build
            if ("rejected".equals(row.getString("evaluation_status")))
            {
                row.put("category", BuildFailureClassifier.category(null, null, null, preview));
            }

            return Future.succeededFuture();
        }

        remember(build);

        JsonObject read = columns(build, "pullRequest".equals(row.getString("reason")));

        if (row.containsKey("started_at"))
        {
            // the evaluation's start is written on every sync, so it stays the one stored
            read.remove("started_at");
        }

        row.mergeIn(read);

        String result = row.getString("result");

        if (result == null || "succeeded".equals(result) || "partiallySucceeded".equals(result))
        {
            return Future.succeededFuture();
        }

        long buildId = buildId(row.getString("external_id"));

        String uri = build.getString("uri", "vstfs:///Build/Build/" + buildId);

        return timeline(buildId).compose(records -> testRuns(uri).compose(runs ->
        {
            JsonArray failed = failedSteps(row.getString("external_id"), records);

            return failedTests(row.getString("external_id"), runs).map(found ->
            {
                failed.forEach(steps::add);

                found.getJsonArray("records").forEach(tests::add);

                row.put("category", BuildFailureClassifier.category(result, failed, runs, preview))
                        .put("detail_captured", true)
                        .put("tests_truncated", found.getBoolean("truncated"));

                return null;
            });
        }));
    }

    /** The build's timeline records; none for an empty body or a 404. */
    private Future<JsonArray> timeline(long buildId)
    {
        return TfsConnector.get(ctx, buildsPath() + "/" + buildId + "/timeline", null).compose(res ->
        {
            int status = res.getInteger("status");

            if (status == 404 || (status / 100 == 2 && !(res.getValue("body") instanceof JsonObject)))
            {
                return Future.succeededFuture(new JsonArray());
            }

            return body(res).map(b -> b.getJsonArray("records", new JsonArray()));
        });
    }

    /** The build's test runs; none for a 404, and none (counted as unreadable) for a 401 or 403. */
    private Future<JsonArray> testRuns(String buildUri)
    {
        return TfsConnector.get(ctx, TfsConnector.project(ctx) + "/_apis/test/runs", Map.of("buildUri", buildUri))
                .compose(res ->
                {
                    int status = res.getInteger("status");

                    if (status == 401 || status == 403)
                    {
                        testsUnreadable++;

                        return Future.succeededFuture(new JsonArray());
                    }

                    if (status == 404)
                    {
                        return Future.succeededFuture(new JsonArray());
                    }

                    return body(res).map(b -> b.getJsonArray("value", new JsonArray()));
                });
    }

    /**
     * {@code {records, truncated}}: the failed results of every run with failed tests, at most {@value #MAX_TESTS} in
     * all, as {@code build_test_failures} records, and whether more failed than were stored.
     */
    private Future<JsonObject> failedTests(String buildExternalId, JsonArray runs)
    {
        JsonArray records = new JsonArray();

        boolean[] truncated = {false};

        Future<Void> chain = Future.succeededFuture();

        for (Object o : runs)
        {
            if (!(o instanceof JsonObject run) || failedCount(run) <= 0 || run.getValue("id") == null)
            {
                continue;
            }

            chain = chain.compose(v ->
            {
                int room = MAX_TESTS - records.size();

                if (room <= 0)
                {
                    truncated[0] = true;

                    return Future.succeededFuture();
                }

                Map<String, String> query = new LinkedHashMap<>();

                query.put("outcomes", "Failed");
                query.put("$top", String.valueOf(room));

                return TfsConnector.get(ctx, TfsConnector.project(ctx) + "/_apis/test/runs/" + run.getValue("id")
                        + "/results", query).compose(res ->
                {
                    int status = res.getInteger("status");

                    if (status == 401 || status == 403 || status == 404)
                    {
                        return Future.succeededFuture();
                    }

                    return body(res).map(b ->
                    {
                        JsonArray results = b.getJsonArray("value", new JsonArray());

                        int taken = Math.min(room, results.size());

                        for (int i = 0; i < taken; i++)
                        {
                            if (results.getValue(i) instanceof JsonObject result)
                            {
                                records.add(testFailure(buildExternalId, run, result));
                            }
                        }

                        // more than the room came back, or the server stopped at $top while the run counts more
                        truncated[0] |= results.size() > taken || (results.size() >= room && failedCount(run) > taken);

                        return null;
                    });
                });
            });
        }

        return chain.map(v -> new JsonObject().put("records", records).put("truncated", truncated[0]));
    }

    // ------------------------------------------------------------------ nightly and CI builds

    /**
     * Reads the completed scheduled and CI builds since {@code from − 24 h} on the shared branches, oldest finish
     * first, and hands them to {@code sink} with their detail, {@value #INGEST_BATCH} builds a page. The pages carry
     * no cursor: the read's cursor stays the PRs'.
     */
    Future<Void> nightly(Instant from, Function<JsonObject, Future<Void>> sink)
    {
        String minTime = from.minus(OVERLAP).toString();

        return ctx.rules().compose(rules ->
        {
            Set<String> branches = branches(rules);

            List<JsonObject> kept = new ArrayList<>();

            return list(minTime, null, branches, kept).compose(v ->
            {
                Future<Void> chain = Future.succeededFuture();

                for (int i = 0; i < kept.size(); i += INGEST_BATCH)
                {
                    List<JsonObject> batch = kept.subList(i, Math.min(kept.size(), i + INGEST_BATCH));

                    chain = chain.compose(x -> page(batch, sink));
                }

                return chain;
            });
        });
    }

    /** One list page, then the next by continuation token; keeps the builds {@link #shared} on the branches. */
    private Future<Void> list(String minTime, String continuation, Set<String> branches, List<JsonObject> kept)
    {
        Map<String, String> query = new LinkedHashMap<>();

        query.put("reasonFilter", String.join(",", NIGHTLY_REASONS));
        query.put("statusFilter", "completed");
        query.put("minTime", minTime);
        query.put("queryOrder", "finishTimeAscending");
        query.put("$top", String.valueOf(BUILD_PAGE));

        if (continuation != null)
        {
            query.put("continuationToken", continuation);
        }

        return TfsConnector.get(ctx, buildsPath(), query).compose(res -> body(res).compose(b ->
        {
            JsonArray page = b.getJsonArray("value", new JsonArray());

            for (Object o : page)
            {
                if (o instanceof JsonObject build && shared(build, branches))
                {
                    kept.add(build);
                }
            }

            String next = res.getJsonObject("headers", new JsonObject()).getString("x-ms-continuationtoken");

            return next == null || next.isBlank() || page.isEmpty() || next.equals(continuation)
                    ? Future.succeededFuture() : list(minTime, next, branches, kept);
        }));
    }

    private Future<Void> page(List<JsonObject> batch, Function<JsonObject, Future<Void>> sink)
    {
        JsonArray rows = new JsonArray();

        Map<String, JsonObject> listed = new HashMap<>();

        for (JsonObject build : batch)
        {
            JsonObject row = nightlyRow(build, TfsConnector.collection(ctx), ctx.config().getString("project"));

            rows.add(row);

            listed.put(row.getString("external_id"), build);
        }

        return withDetail(rows, listed).compose(entities -> sink.apply(new JsonObject()
                .put("source", TfsConnector.TOOL)
                .put("entities", entities)));
    }

    /** The shared branches: the Rules list, else {@link #DEFAULT_BRANCHES}; lower-cased, without {@code refs/heads/}. */
    static Set<String> branches(JsonObject rules)
    {
        Set<String> out = new LinkedHashSet<>();

        if (rules != null && rules.getValue(BRANCHES_RULE) instanceof JsonArray list)
        {
            list.forEach(b -> out.add(branchName(String.valueOf(b))));
        }

        out.remove("");

        if (out.isEmpty())
        {
            DEFAULT_BRANCHES.forEach(b -> out.add(branchName(b)));
        }

        return out;
    }

    /** True for a scheduled or CI build whose source branch is one of the shared branches. */
    static boolean shared(JsonObject build, Set<String> branches)
    {
        String reason = build.getString("reason", "");

        boolean nightly = NIGHTLY_REASONS.stream().anyMatch(r -> r.equalsIgnoreCase(reason));

        String branch = build.getString("sourceBranch", "");

        return nightly && branch.regionMatches(true, 0, "refs/heads/", 0, "refs/heads/".length())
                && branches.contains(branchName(branch));
    }

    private static String branchName(String value)
    {
        String s = value.strip();

        if (s.regionMatches(true, 0, "refs/heads/", 0, "refs/heads/".length()))
        {
            s = s.substring("refs/heads/".length());
        }

        return s.toLowerCase(Locale.ROOT);
    }

    // ------------------------------------------------------------------ mapping

    /** A nightly or CI build's {@code build_runs} row from its list entry, before its detail. */
    static JsonObject nightlyRow(JsonObject build, String collection, String project)
    {
        long id = build.getLong("id");

        String reason = NIGHTLY_REASONS.stream().filter(r -> r.equalsIgnoreCase(build.getString("reason", "")))
                .findFirst().orElseThrow();

        JsonObject row = new JsonObject()
                .put("external_id", TfsMapper.buildExternalId(id))
                .put("reason", reason)
                .put("url", TfsMapper.buildUrl(collection, project, id));

        return row.mergeIn(columns(build, false));
    }

    /** Hands the build's requester to {@link #identity}, so its account is resolved. */
    private void remember(JsonObject build)
    {
        JsonObject requester = build.getJsonObject("requestedFor");

        if (requester != null && identity != null)
        {
            identity.accept(requester);
        }
    }

    /**
     * The columns read from a build: definition, branch, commit, repository, times, requester and, once completed,
     * the result. A PR build's definition and reason come from its evaluation, so they are left out for it.
     */
    static JsonObject columns(JsonObject build, boolean pullRequest)
    {
        JsonObject out = new JsonObject();

        if (!pullRequest)
        {
            JsonObject definition = build.getJsonObject("definition", new JsonObject());

            if (definition.getValue("id") != null)
            {
                out.put("definition_id", String.valueOf(definition.getValue("id")));
            }

            putIf(out, "definition_name", definition.getString("name"));
        }

        putIf(out, "branch", build.getString("sourceBranch"));
        putIf(out, "commit_id", build.getString("sourceVersion"));
        putIf(out, "repository_id", build.getJsonObject("repository", new JsonObject()).getString("id"));
        putIf(out, "started_at", TfsMapper.iso(build.getString("startTime")));
        putIf(out, "requested_for_account_id", build.getJsonObject("requestedFor", new JsonObject()).getString("id"));

        if ("completed".equalsIgnoreCase(build.getString("status", "")))
        {
            putIf(out, "finished_at", TfsMapper.iso(build.getString("finishTime")));
            putIf(out, "result", RESULTS.get(build.getString("result", "").toLowerCase(Locale.ROOT)));
        }

        return out;
    }

    /**
     * The failed timeline records (a stage, job or task with result {@code failed} or {@code canceled}) as
     * {@code build_failed_steps} records, each with its first error messages, truncated.
     */
    static JsonArray failedSteps(String buildExternalId, JsonArray records)
    {
        JsonArray out = new JsonArray();

        for (Object o : records)
        {
            if (!(o instanceof JsonObject record))
            {
                continue;
            }

            String type = RECORD_TYPES.get(record.getString("type", "").toLowerCase(Locale.ROOT));

            String result = record.getString("result", "").toLowerCase(Locale.ROOT);

            String name = record.getString("name");

            if (type == null || name == null || name.isBlank() || record.getString("id") == null
                    || !("failed".equals(result) || "canceled".equals(result)))
            {
                continue;
            }

            JsonArray errors = new JsonArray();

            for (Object i : record.getJsonArray("issues", new JsonArray()))
            {
                if (errors.size() < MAX_STEP_ERRORS && i instanceof JsonObject issue
                        && "error".equalsIgnoreCase(issue.getString("type", ""))
                        && issue.getString("message") != null && !issue.getString("message").isBlank())
                {
                    errors.add(truncate(issue.getString("message"), STEP_ERROR_LENGTH));
                }
            }

            JsonObject step = new JsonObject()
                    .put("external_id", buildExternalId + "|" + record.getString("id"))
                    .put("build_run_id", TfsMapper.ref("build_runs", buildExternalId))
                    .put("record_type", type)
                    .put("name", name)
                    .put("result", result)
                    .put("errors", errors);

            putIf(step, "parent_record_id", record.getString("parentId"));

            out.add(step);
        }

        return out;
    }

    /** A failed test result as a {@code build_test_failures} record. */
    static JsonObject testFailure(String buildExternalId, JsonObject run, JsonObject result)
    {
        String name = result.getString("automatedTestName");

        if (name == null || name.isBlank())
        {
            name = result.getString("testCaseTitle", "(unnamed test)");
        }

        JsonObject out = new JsonObject()
                .put("external_id", buildExternalId + "|" + run.getValue("id") + "|" + result.getValue("id"))
                .put("build_run_id", TfsMapper.ref("build_runs", buildExternalId))
                .put("automated_test_name", name);

        putIf(out, "test_run_name", run.getString("name"));
        putIf(out, "error_message", truncate(result.getString("errorMessage"), TEST_ERROR_LENGTH));

        return out;
    }

    /** A run's failed tests: total less passed, not applicable and incomplete; never negative. */
    static int failedCount(JsonObject run)
    {
        return Math.max(0, run.getInteger("totalTests", 0) - run.getInteger("passedTests", 0)
                - run.getInteger("notApplicableTests", 0) - run.getInteger("incompleteTests", 0));
    }

    /** At most {@code max} characters, never splitting a surrogate pair; null stays null. */
    static String truncate(String s, int max)
    {
        if (s == null || s.length() <= max)
        {
            return s;
        }

        int end = Character.isHighSurrogate(s.charAt(max - 1)) ? max - 1 : max;

        return s.substring(0, end);
    }

    // ------------------------------------------------------------------ helpers

    private String buildsPath()
    {
        return TfsConnector.project(ctx) + "/_apis/build/builds";
    }

    private static long buildId(String externalId)
    {
        return Long.parseLong(externalId.substring(externalId.lastIndexOf('|') + 1));
    }

    private static JsonArray entities(JsonArray runs, JsonArray steps, JsonArray tests)
    {
        return new JsonArray()
                .add(new JsonObject().put("entity", "build_runs").put("records", runs))
                .add(new JsonObject().put("entity", "build_failed_steps").put("records", steps))
                .add(new JsonObject().put("entity", "build_test_failures").put("records", tests));
    }

    private static void putIf(JsonObject out, String key, Object value)
    {
        if (value != null)
        {
            out.put(key, value);
        }
    }

    /** The JSON body of a 200 answer; any other status fails the read with that status. */
    private static Future<JsonObject> body(JsonObject res)
    {
        int status = res.getInteger("status");

        if (status == 200 && res.getValue("body") instanceof JsonObject b)
        {
            return Future.succeededFuture(b);
        }

        return Future.failedFuture(status == 200
                ? LiveHttpException.failed(LiveHttpException.BAD_PAYLOAD, "TFS answered without JSON")
                : LiveHttpException.status(status, res.getString("reason")));
    }
}
