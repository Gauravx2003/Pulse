package com.pulse.modules.pull_requests;

import com.pulse.calc.core.CalcService;
import com.pulse.calc.core.ResultGuard;
import com.pulse.calc.work.BuildHealth;
import com.pulse.calc.work.PrFormulas;
import com.pulse.calc.work.PrStandard;
import com.pulse.modules.work.Reports;
import com.pulse.platform.audit.AuditService;
import com.pulse.platform.http.ApiException;
import com.pulse.platform.module.ModuleContext;
import com.pulse.platform.policy.PolicyService;
import io.vertx.core.Future;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;

import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Build evidence, Dispute / Keep / Remove and Build health (change tfs-build-attribution-and-pr-cleanup, tasks 4.1 to
 * 4.3, design.md decisions 5 and 6, spec work/build-health). The build check and the own-break summary come from calc
 * ({@code work.prDetail}, {@code work.buildHealth}), so the PR, its evidence and Build health never disagree.
 *
 * <ul>
 *   <li><b>Evidence</b> is visible as the PR is: to whoever may see its author and to its reviewers; anyone else gets
 *       403.</li>
 *   <li><b>Dispute:</b> the author or their direct manager, only on an own break with no decision yet.</li>
 *   <li><b>Keep / Remove:</b> the author's direct manager or an all.view holder, never on their own PR (422), with or
 *       without a dispute; a later call replaces the decision.</li>
 *   <li>Every dispute and decision is audited with the state before and after.</li>
 *   <li><b>Nightly regressions</b> are about definitions and branches: no person field is read or returned, and the
 *       PRs merged before a red run are context only.</li>
 * </ul>
 */
final class BuildService
{
    /** Audit event of a dispute raised on an own break. */
    static final String DISPUTED = "build.disputed";

    /** Audit event of a Keep or Remove decision; also the separation-of-duties action refused on one's own PR. */
    static final String DECIDED = "build.decided";

    /** The shortest reason accepted, after trimming. */
    static final int MIN_REASON = 10;

    /** What a removed build may be removed as. */
    static final Set<String> REMOVED_AS = Set.of("infra", "canceled", "flaky");

    /**
     * The messages that show why a build got its category, per category, as {@code BuildFailureClassifier} matches
     * them (the classifier lives in the connector, which modules never import).
     */
    private static final Map<String, List<Pattern>> EVIDENCE = evidencePatterns();

    private final ModuleContext ctx;

    private final PolicyService policy;

    private final CalcService calc;

    BuildService(ModuleContext ctx)
    {
        this.ctx = ctx;

        this.policy = ctx.policy();

        this.calc = ctx.calc();
    }

    // ------------------------------------------------------------------ evidence (4.1)

    /**
     * A PR's build: {@code {pr, check, build, decision, canDispute, canDecide}}. {@code check} is the PR's build check
     * (attribution, category, why); {@code build} the deciding build with its failed steps, failed tests and the
     * evidence of its category, or null when none was captured. 403 when the user can see neither its author nor
     * reviewed it, and for a PR that does not exist.
     */
    Future<JsonObject> evidence(JsonObject user, UUID prId)
    {
        return access(user, prId).compose(detail -> body(user, prId, detail));
    }

    // ------------------------------------------------------------------ dispute, keep, remove (4.2)

    /** Disputes the PR's own break; resolves to the fresh evidence. */
    Future<JsonObject> dispute(JsonObject user, UUID prId, JsonObject request)
    {
        String reason = reason(request);

        return access(user, prId).compose(detail ->
        {
            String author = text(pr(detail).getValue("authorId"));

            return mayDispute(user, author).compose(allowed ->
            {
                if (!allowed)
                {
                    return Future.failedFuture(PolicyService.noAccess());
                }

                if (reason == null)
                {
                    return Future.failedFuture(reasonRequired());
                }

                JsonObject check = check(detail);

                String attribution = text(check.getValue("attribution"));

                if (!PrStandard.OWN_BREAK_ATTRIBUTION.equals(attribution))
                {
                    return Future.failedFuture(BuildHealth.COUNTED.contains(attribution) || "removed".equals(attribution)
                            ? ApiException.conflict("already_decided", "This build is already disputed or decided.")
                            : ApiException.unprocessable("not_own_break", "Only an own PR break can be disputed."));
                }

                return new BuildRepository(ctx.sql()).decidingBuild(prId, true).compose(build ->
                {
                    if (build == null)
                    {
                        return Future.failedFuture(ApiException.unprocessable("no_build", "No failed build was captured for this PR."));
                    }

                    return ctx.sql().inTransaction(tx -> new BuildRepository(tx)
                            .dispute(build.getString("source"), build.getString("externalId"), UUID.fromString(user.getString("id")), reason)
                            .compose(rows -> rows == 0
                                    ? Future.failedFuture(ApiException.conflict("already_decided", "This build is already disputed or decided."))
                                    : AuditService.record(tx, AuditService.entry(user, DISPUTED, "pull_request", prId.toString(), new JsonObject()
                                            .put("build", build.getString("externalId"))
                                            .put("before", new JsonObject().put("state", (String) null).put("attribution", attribution))
                                            .put("after", new JsonObject().put("state", "open").put("attribution", "disputed"))))));
                });
            });
        }).compose(done -> changed(user, prId));
    }

    /**
     * Keeps or removes the PR's failed build ({@code {decision: keep | remove, removed_as?, reason}}); resolves to the
     * fresh evidence. A later decision replaces the earlier one.
     */
    Future<JsonObject> decide(JsonObject user, UUID prId, JsonObject request, JsonObject http)
    {
        return access(user, prId).compose(detail ->
        {
            String author = text(pr(detail).getValue("authorId"));

            return policy.refuseSelf(user, DECIDED, author, null, http)
                    .compose(notSelf -> mayDecide(user, author))
                    .compose(allowed ->
                    {
                        if (!allowed)
                        {
                            return Future.failedFuture(PolicyService.noAccess());
                        }

                        String decision = request == null ? null : request.getValue("decision") instanceof String d ? d : null;

                        if (!"keep".equals(decision) && !"remove".equals(decision))
                        {
                            return Future.failedFuture(ApiException.badRequest("invalid_parameter", "The decision must be keep or remove.")
                                    .field("decision"));
                        }

                        String removedAs = request.getValue("removed_as") instanceof String r && !r.isBlank() ? r.strip() : null;

                        if ("remove".equals(decision) && (removedAs == null || !REMOVED_AS.contains(removedAs)))
                        {
                            return Future.failedFuture(ApiException.unprocessable("removed_as_required",
                                    "Remove needs removed_as: infra, canceled or flaky.").field("removed_as"));
                        }

                        String reason = reason(request);

                        if (reason == null)
                        {
                            return Future.failedFuture(reasonRequired());
                        }

                        String state = "keep".equals(decision) ? "kept" : "removed";

                        String as = "remove".equals(decision) ? removedAs : null;

                        String attribution = text(check(detail).getValue("attribution"));

                        return new BuildRepository(ctx.sql()).decidingBuild(prId, true).compose(build ->
                        {
                            if (build == null)
                            {
                                return Future.failedFuture(ApiException.unprocessable("no_build", "No failed build was captured for this PR."));
                            }

                            String source = build.getString("source");

                            String id = build.getString("externalId");

                            return ctx.sql().inTransaction(tx ->
                            {
                                BuildRepository repo = new BuildRepository(tx);

                                return repo.decision(source, id).compose(before -> repo
                                        .decide(source, id, state, as, UUID.fromString(user.getString("id")), reason)
                                        .compose(rows -> AuditService.record(tx, AuditService.entry(user, DECIDED, "pull_request", prId.toString(),
                                                new JsonObject()
                                                        .put("build", id)
                                                        .put("before", new JsonObject()
                                                                .put("state", before == null ? null : before.getString("state"))
                                                                .put("removedAs", before == null ? null : before.getString("removedAs"))
                                                                .put("attribution", attribution))
                                                        .put("after", new JsonObject()
                                                                .put("state", state)
                                                                .put("removedAs", as)
                                                                .put("attribution", state))))));
                            });
                        });
                    });
        }).compose(done -> changed(user, prId));
    }

    // ------------------------------------------------------------------ build health (4.3)

    /**
     * Build health for {@code from} to {@code to} (ISO dates; the current month by default):
     * {@code {period: {from, to}, ownBreaks, passedBuilds, people, nightly}}; {@code passedBuilds}
     * ({@link BuildHealth#passedBuilds}) is visible as the breaks are. Own breaks are only those of PRs the user can see (their
     * own, their reports', the PRs they reviewed; all for all.view); {@code people} ({@link BuildHealth#people}) covers
     * the authors only (themselves and their reports; all for all.view); nightly regressions are the same for everyone.
     */
    Future<JsonObject> health(JsonObject user, String fromParam, String toParam)
    {
        LocalDate from;

        LocalDate to;

        try
        {
            YearMonth month = YearMonth.from(calc.clock().today());

            from = fromParam == null || fromParam.isBlank() ? month.atDay(1) : LocalDate.parse(fromParam.strip());

            to = toParam == null || toParam.isBlank() ? (fromParam == null || fromParam.isBlank() ? month.atEndOfMonth() : from)
                    : LocalDate.parse(toParam.strip());
        }
        catch (DateTimeParseException e)
        {
            return Future.failedFuture(ApiException.badRequest("invalid_parameter", "Dates are YYYY-MM-DD.").field("from"));
        }

        if (to.isBefore(from))
        {
            return Future.failedFuture(ApiException.badRequest("invalid_parameter", "The end is before the start.").field("to"));
        }

        Future<Set<String>> visible = visibleAuthors(user);

        Future<Object> health = calc.get(PrFormulas.BUILD_HEALTH, new JsonObject().put("from", from.toString()).put("to", to.toString()));

        return Future.all(visible, health).map(all ->
        {
            JsonObject result = (JsonObject) health.result();

            Set<String> authors = visible.result();

            String me = user.getString("personId");

            List<JsonObject> kept = new ArrayList<>();

            // People · Build health: only authors the user may see (not the PRs they merely reviewed), so a row's
            // figures are the person's whole period, never a part of it
            List<JsonObject> ownRows = new ArrayList<>();

            List<JsonObject> judged = new ArrayList<>();

            for (Object item : result.getJsonArray("judged", new JsonArray()))
            {
                JsonObject row = (JsonObject) item;

                String author = text(row.getValue("authorId"));

                if (authors == null || (author != null && authors.contains(author)))
                {
                    judged.add(row);
                }
            }

            for (Object item : result.getJsonArray("breaks", new JsonArray()))
            {
                JsonObject row = (JsonObject) item;

                String author = text(row.getValue("authorId"));

                boolean reviewed = me != null && row.getJsonArray("reviewerIds", new JsonArray()).contains(me);

                boolean own = authors == null || (author != null && authors.contains(author));

                if (own || reviewed)
                {
                    kept.add(row);
                }

                if (own)
                {
                    ownRows.add(row);
                }
            }

            // passed PR builds: visible as the breaks are (own, reports', reviewed; all for all.view)
            List<JsonObject> passed = new ArrayList<>();

            List<JsonObject> ownPassed = new ArrayList<>();

            for (Object item : result.getJsonArray("passed", new JsonArray()))
            {
                JsonObject row = (JsonObject) item;

                String author = text(row.getValue("authorId"));

                boolean reviewed = me != null && row.getJsonArray("reviewerIds", new JsonArray()).contains(me);

                boolean own = authors == null || (author != null && authors.contains(author));

                if (own || reviewed)
                {
                    passed.add(row);
                }

                if (own)
                {
                    ownPassed.add(row);
                }
            }

            JsonObject summary = BuildHealth.ownBreaks(kept);

            return new JsonObject()
                    .put("period", new JsonObject().put("from", from.toString()).put("to", to.toString()))
                    .put("ownBreaks", summary)
                    .put("passedBuilds", BuildHealth.passedBuilds(passed, summary))
                    .put("people", BuildHealth.people(ownRows, judged, ownPassed))
                    .put("nightly", result.getJsonArray("nightly", new JsonArray()));
        });
    }

    /**
     * One nightly or CI run of a definition on a branch: {@code {run, previous, newFailures, sameCommit, context}}.
     * For a red run with new commits since the previous run, {@code context} holds the commit range (an on-demand,
     * cached read from the tool; null with {@code rangeUnavailable} when it cannot be read) and the PRs merged into the
     * branch between the two runs, labelled as context. Same commit, a green run or a first run: no range, no PRs.
     */
    Future<JsonObject> run(String definitionId, String branch, UUID runId)
    {
        BuildRepository repo = new BuildRepository(ctx.sql());

        return repo.nightlyRun(runId, definitionId, branch).compose(run ->
        {
            if (run == null)
            {
                return Future.failedFuture(PolicyService.notFound());
            }

            Future<JsonObject> previous = run.getString("startedAt") == null ? Future.succeededFuture(null) : repo.previousRun(run);

            return previous.compose(prev ->
            {
                boolean red = "failed".equals(run.getString("result"));

                boolean same = BuildHealth.sameCommit(run, prev);

                JsonObject body = new JsonObject()
                        .put("run", run)
                        .put("previous", prev == null ? null : new JsonObject().put("id", prev.getString("id"))
                                .put("result", prev.getString("result")).put("startedAt", prev.getString("startedAt"))
                                .put("commitId", prev.getString("commitId")))
                        .put("newFailures", new JsonArray(BuildHealth.newFailures(run, prev)))
                        .put("sameCommit", same);

                String none = !red ? "not_red" : prev == null ? "first_run" : same ? "same_commit" : null;

                if (none != null)
                {
                    return Future.succeededFuture(body.put("context", new JsonObject().put("context", true).put("reason", none)
                            .put("commitRange", (Object) null).put("prs", new JsonArray())));
                }

                Future<JsonObject> range = run.getString("repositoryId") == null || prev.getString("commitId") == null
                        || run.getString("commitId") == null
                        ? Future.succeededFuture(null)
                        : ctx.liveQueries().query("tfs", "commitRange", new JsonObject()
                                        .put("repositoryId", run.getString("repositoryId"))
                                        .put("fromCommit", prev.getString("commitId"))
                                        .put("toCommit", run.getString("commitId")), true)
                                .recover(error -> Future.succeededFuture(null));

                Future<JsonArray> merged = repo.mergedBetween(run.getString("branch"), prev.getString("startedAt"), run.getString("startedAt"));

                return Future.all(range, merged).map(all -> body.put("context", new JsonObject()
                        .put("context", true)
                        .put("reason", "new_commits")
                        .put("commitRange", range.result())
                        .put("rangeUnavailable", range.result() == null)
                        .put("prs", merged.result())));
            });
        });
    }

    // ------------------------------------------------------------------ helpers

    /**
     * The PR detail from calc after checking the user may see the PR: 403 when it is not visible, and the same 403
     * when it does not exist, so the answer never tells whether a PR exists.
     */
    private Future<JsonObject> access(JsonObject user, UUID prId)
    {
        return calc.get(PrFormulas.DETAIL, new JsonObject().put("pr", prId.toString())).compose(result ->
        {
            if (!(result instanceof JsonObject detail) || ResultGuard.isNotApplicable(detail))
            {
                return Future.failedFuture(PolicyService.noAccess());
            }

            String me = user.getString("personId");

            boolean reviewer = me != null && detail.getJsonArray("reviews", new JsonArray()).stream()
                    .anyMatch(r -> me.equals(text(((JsonObject) r).getValue("reviewerId"))));

            String author = text(pr(detail).getValue("authorId"));

            if (reviewer)
            {
                return Future.succeededFuture(detail);
            }

            return author == null ? Future.failedFuture(PolicyService.noAccess())
                    : policy.requireVisible(user, author, PolicyService.DOMAIN_PERSON).map(scope -> detail)
                    .recover(error -> Future.failedFuture(PolicyService.noAccess()));
        });
    }

    private Future<JsonObject> body(JsonObject user, UUID prId, JsonObject detail)
    {
        JsonObject pr = pr(detail);

        JsonObject check = check(detail);

        String author = text(pr.getValue("authorId"));

        boolean failed = "failed".equals(text(pr.getValue("buildState")));

        BuildRepository repo = new BuildRepository(ctx.sql());

        Future<JsonObject> build = repo.decidingBuild(prId, failed).compose(ref -> ref == null ? Future.succeededFuture(null)
                : repo.evidence(ref.getString("source"), ref.getString("externalId")));

        Future<Boolean> dispute = mayDispute(user, author);

        Future<Boolean> decide = mayDecide(user, author);

        return Future.all(build, dispute, decide).map(all ->
        {
            JsonObject row = build.result();

            String attribution = text(check.getValue("attribution"));

            boolean own = author != null && author.equals(user.getString("personId"));

            JsonObject out = new JsonObject()
                    .put("pr", new JsonObject()
                            .put("id", prId.toString())
                            .put("number", text(pr.getValue("number")))
                            .put("title", text(pr.getValue("title")))
                            .put("repo", text(pr.getValue("repo")))
                            .put("tool", text(pr.getValue("tool")))
                            .put("authorId", author)
                            .put("authorName", text(pr.getValue("authorName")))
                            .put("buildState", text(pr.getValue("buildState"))))
                    .put("check", new JsonObject()
                            .put("ok", check.getValue("ok") instanceof Boolean b ? b : null)
                            .put("na", check.getBoolean("na", false))
                            .put("why", text(check.getValue("why")))
                            .put("attribution", attribution)
                            .put("category", text(check.getValue("category"))));

            JsonObject decision = row == null ? null : row.getJsonObject("decision");

            out.put("build", row == null ? null : evidenceOf(row));

            out.put("decision", decision);

            out.put("canDispute", row != null && dispute.result() && PrStandard.OWN_BREAK_ATTRIBUTION.equals(attribution));

            out.put("canDecide", row != null && failed && !own && decide.result());

            return out;
        });
    }

    /** The build as the PR shows it; the tool link only while the build exists (it was read, so it has a result). */
    static JsonObject evidenceOf(JsonObject row)
    {
        String category = row.getString("category");

        boolean exists = row.getString("result") != null;

        JsonObject preview = row.getValue("preview") instanceof JsonObject p ? p : null;

        JsonObject out = new JsonObject()
                .put("externalId", row.getString("externalId"))
                .put("definitionId", row.getString("definitionId"))
                .put("definitionName", row.getString("definitionName"))
                .put("result", row.getString("result"))
                .put("startedAt", row.getString("startedAt"))
                .put("finishedAt", row.getString("finishedAt"))
                .put("category", category)
                .put("categoryLabel", category == null ? null : "unknown".equals(category) ? "No evidence" : PrStandard.categoryLabel(category))
                .put("policyBlocking", row.getValue("policyBlocking"))
                .put("evaluationStatus", row.getString("evaluationStatus"))
                .put("stale", row.getBoolean("evaluationStale", false))
                .put("detailCaptured", row.getBoolean("detailCaptured", false))
                .put("testsTruncated", row.getBoolean("testsTruncated", false))
                .put("previewOnly", !row.getBoolean("detailCaptured", false))
                .put("preview", preview)
                .put("url", exists ? row.getString("url") : null)
                .put("failedSteps", row.getJsonArray("failedSteps", new JsonArray()))
                .put("failedTests", row.getJsonArray("failedTests", new JsonArray()));

        return out.put("evidence", evidenceMessage(category, out));
    }

    /**
     * The message the category came from: {@code {message, from}} with {@code from} a step name, {@code preview} or a
     * test name; null when none was captured (No evidence).
     */
    static JsonObject evidenceMessage(String category, JsonObject build)
    {
        if (category == null || "unknown".equals(category))
        {
            return null;
        }

        List<String[]> messages = new ArrayList<>();

        for (Object item : build.getJsonArray("failedSteps", new JsonArray()))
        {
            JsonObject step = (JsonObject) item;

            for (Object error : step.getJsonArray("errors", new JsonArray()))
            {
                messages.add(new String[] {String.valueOf(error), step.getString("name")});
            }
        }

        JsonObject preview = build.getJsonObject("preview");

        if (preview != null)
        {
            for (Object error : preview.getJsonArray("errors", new JsonArray()))
            {
                String message = error instanceof JsonObject e ? e.getString("message") : String.valueOf(error);

                if (message != null)
                {
                    messages.add(new String[] {message, "preview"});
                }
            }
        }

        for (Pattern pattern : EVIDENCE.getOrDefault(category, List.of()))
        {
            for (String[] m : messages)
            {
                if (pattern.matcher(m[0]).find())
                {
                    return new JsonObject().put("message", m[0]).put("from", m[1]);
                }
            }
        }

        if ("test".equals(category))
        {
            for (Object item : build.getJsonArray("failedTests", new JsonArray()))
            {
                JsonObject test = (JsonObject) item;

                if (test.getString("message") != null)
                {
                    return new JsonObject().put("message", test.getString("message")).put("from", test.getString("name"));
                }
            }
        }

        return messages.isEmpty() ? null : new JsonObject().put("message", messages.get(0)[0]).put("from", messages.get(0)[1]);
    }

    /** The author or their direct manager. */
    private Future<Boolean> mayDispute(JsonObject user, String author)
    {
        if (author == null)
        {
            return Future.succeededFuture(false);
        }

        if (author.equals(user.getString("personId")))
        {
            return Future.succeededFuture(true);
        }

        return new BuildRepository(ctx.sql()).directManager(UUID.fromString(user.getString("id")), author);
    }

    /** The author's direct manager or an all.view holder (one's own PR is refused before this). */
    private Future<Boolean> mayDecide(JsonObject user, String author)
    {
        if (author == null)
        {
            return Future.succeededFuture(PolicyService.permissions(user).contains("all.view"));
        }

        if (author.equals(user.getString("personId")))
        {
            return Future.succeededFuture(false);
        }

        if (PolicyService.permissions(user).contains("all.view"))
        {
            return Future.succeededFuture(true);
        }

        return new BuildRepository(ctx.sql()).directManager(UUID.fromString(user.getString("id")), author);
    }

    /** The authors whose PR breaks the user may see: null for all.view, else themselves and their reports. */
    private Future<Set<String>> visibleAuthors(JsonObject user)
    {
        if (PolicyService.permissions(user).contains("all.view"))
        {
            return Future.succeededFuture(null);
        }

        return Reports.of(ctx, user).map(reports ->
        {
            Set<String> out = new HashSet<>();

            reports.forEach(r -> out.add(r.getString("id")));

            if (user.getString("personId") != null)
            {
                out.add(user.getString("personId"));
            }

            return out;
        });
    }

    /** After a write: the PR figures are recalculated and the fresh evidence returned. */
    private Future<JsonObject> changed(JsonObject user, UUID prId)
    {
        calc.invalidate(PrFormulas.PULL_REQUESTS);

        CalcService.publish(ctx.vertx(), PrFormulas.PULL_REQUESTS);

        return evidence(user, prId);
    }

    private static JsonObject pr(JsonObject detail)
    {
        return detail.getJsonObject("pr", new JsonObject());
    }

    private static JsonObject check(JsonObject detail)
    {
        return detail.getJsonArray("checks", new JsonArray()).stream().map(c -> (JsonObject) c)
                .filter(c -> "build".equals(c.getString("k"))).findFirst().orElse(new JsonObject());
    }

    /** The trimmed reason of a request; null when missing or shorter than {@value #MIN_REASON} characters. */
    private static String reason(JsonObject request)
    {
        String reason = request == null || !(request.getValue("reason") instanceof String r) ? null : r.strip();

        return reason == null || reason.length() < MIN_REASON ? null : reason;
    }

    private static ApiException reasonRequired()
    {
        return ApiException.badRequest("invalid_parameter", "A reason of " + MIN_REASON + " or more characters is required.").field("reason");
    }

    /** A text field of a calc result; null for a missing one, which the result guard holds as not applicable. */
    private static String text(Object value)
    {
        return value instanceof String s ? s : null;
    }

    private static Map<String, List<Pattern>> evidencePatterns()
    {
        Map<String, List<Pattern>> out = new LinkedHashMap<>();

        out.put("infra", List.of(
                Pattern.compile("ran longer than the maximum time", Pattern.CASE_INSENSITIVE),
                Pattern.compile("lost communication with the server", Pattern.CASE_INSENSITIVE),
                Pattern.compile("agent .* (offline|disconnected|was removed)", Pattern.CASE_INSENSITIVE),
                Pattern.compile("no space left on device", Pattern.CASE_INSENSITIVE),
                Pattern.compile("could not find a pool", Pattern.CASE_INSENSITIVE)));

        out.put("canceled", List.of(Pattern.compile("was canceled by", Pattern.CASE_INSENSITIVE)));

        out.put("test", List.of(Pattern.compile("test failures detected", Pattern.CASE_INSENSITIVE)));

        return out;
    }
}
