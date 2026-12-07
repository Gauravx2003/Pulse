package com.pulse.modules.connectors.tfs;

import com.pulse.calc.core.PulseClock;
import com.pulse.platform.ingest.IngestService;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Maps Azure DevOps Server 2020 REST 6.0 answers onto Pulse's ingest records (change tfs-live-connector design.md
 * decision 2). Pure functions over {@link JsonObject}: no I/O, no model classes. {@link TfsConnector} calls them
 * for every pull request it reads.
 *
 * <ul>
 *   <li>A PR's {@code external_id} is {@code tfs|{repoId}|{prId}}; its creator's identity GUID goes to
 *       {@code author_account_id}, resolved to a person at read time ({@code pull_requests_with_people}).</li>
 *   <li>TFS {@code active | completed | abandoned} map onto Active, Completed and Abandoned; {@code isDraft}
 *       becomes {@code is_draft}.</li>
 *   <li>The work item is the first Jira key in the title, then the description, then the source branch.</li>
 *   <li>{@code build_state} comes from the {@code Build} policy evaluations only, blocking ones first; each
 *       evaluation that names a build also gives a {@code build_runs} record.</li>
 *   <li>{@code description_headings} are the description's markdown headings, trimmed and lower-cased.</li>
 *   <li>Reviewers become {@code pr_reviews} (group reviewers dropped), human thread comments {@code pr_comments};
 *       system threads only give {@code reviewed_at} and {@code first_review_hours}.</li>
 *   <li>Commits become {@code commit_days} per (lower-cased e-mail, company-zone author date), merges dropped,
 *       keyed by the commit e-mail as a {@code tfs-git} account.</li>
 * </ul>
 *
 * Size ({@code lines_changed}, {@code files_changed}, {@code size_approximate}, {@code size_commit_id}) is
 * {@code PrSizer}'s.
 */
final class TfsMapper
{
    /** The row value of {@code pull_requests.tool}. */
    static final String TOOL_NAME = "TFS";

    /** A Jira issue key, e.g. {@code ABC-123}. */
    static final Pattern ISSUE_KEY = Pattern.compile("\\b([A-Z][A-Z0-9]+)[ \\t]*-[ \\t]*(\\d+)\\b");

    /** A markdown ATX heading; group 1 is its text. */
    static final Pattern HEADING = Pattern.compile("^#{1,6}\\s+(.+)$", Pattern.MULTILINE);

    /** The policy type id of a TFS build validation policy, the same on every server. */
    static final String BUILD_POLICY_TYPE_ID = "0609b952-1397-4640-95ec-e00a01b2c241";

    static final String BUILD_PASSED = "passed";

    static final String BUILD_FAILED = "failed";

    static final String BUILD_PENDING = "pending";

    static final String BUILD_NA = "na";

    private static final Map<String, String> STATUS = Map.of(
            "active", "Active",
            "completed", "Completed",
            "abandoned", "Abandoned");

    private static final String HEADS = "refs/heads/";

    /** The TFS vote values and their {@code pr_reviews.vote}. */
    private static final Map<Integer, String> VOTES = Map.of(
            10, "Approved",
            5, "Approved with suggestions",
            0, "No vote",
            -5, "Waiting for author",
            -10, "Rejected");

    static final String NO_VOTE = "No vote";

    static final String VOTE_UPDATE = "VoteUpdate";

    /** Thread statuses under which a thread is still open. */
    private static final Set<String> OPEN_THREAD = Set.of("active", "pending", "unknown");

    /** A merge commit's message: Git's "Merge branch …" / "Merge remote-tracking …" and TFS's "Merged PR 12: …". */
    static final Pattern MERGE_MESSAGE = Pattern.compile("^(Merge\\b|Merged PR\\b)");

    /** The tool id of commit-author accounts, keyed by lower-cased e-mail; apart from {@code tfs} identity GUIDs. */
    static final String GIT_TOOL = "tfs-git";

    private TfsMapper()
    {
    }

    // ------------------------------------------------------------------ pull requests

    /**
     * The {@code pull_requests} record of one PR (a list entry or the PR detail), or null when it has no id,
     * repository or creation date.
     *
     * @param pr          the PR as {@code GET …/pullrequests} or {@code GET …/pullrequests/{id}} returns it
     * @param evaluations the {@code value} of {@code GET _apis/policy/evaluations} for this PR, or null
     * @param collection  the normalized collection URL, the base of the "Open in TFS" link
     */
    static JsonObject pullRequest(JsonObject pr, JsonArray evaluations, String collection)
    {
        JsonObject repository = pr.getJsonObject("repository", new JsonObject());

        Integer prId = pr.getInteger("pullRequestId");

        String repoId = repository.getString("id");

        String opened = iso(pr.getString("creationDate"));

        if (prId == null || repoId == null || opened == null)
        {
            return null;
        }

        String status = status(pr.getString("status"));

        String title = pr.getString("title", "");

        String description = pr.getString("description", "");

        String sourceRef = pr.getString("sourceRefName");

        String buildState = buildState(evaluations);

        JsonObject createdBy = pr.getJsonObject("createdBy", new JsonObject());

        return new JsonObject()
                .put("external_id", prExternalId(repoId, prId))
                .put("number", "!" + prId)
                .put("tool", TOOL_NAME)
                .put("repo", repository.getString("name", repoId))
                .put("title", title.isBlank() ? "!" + prId : title)
                .put("author_account_id", createdBy.getString("id"))
                .put("work_item_key", workItemKey(title, description, sourceRef))
                .put("status", status)
                .put("is_draft", pr.getBoolean("isDraft", false))
                .put("opened_at", opened)
                .put("merged_at", "Completed".equals(status) ? iso(pr.getString("closedDate")) : null)
                .put("build_state", buildState)
                .put("build_passed", buildPassed(buildState))
                .put("description_headings", descriptionHeadings(description))
                .put("source_branch", branch(sourceRef))
                .put("target_branch", branch(pr.getString("targetRefName")))
                .put("url", prUrl(collection, repository, prId));
    }

    /**
     * {@link #pullRequest(JsonObject, JsonArray, String)} with {@code first_review_hours} from the PR's threads.
     */
    static JsonObject pullRequest(JsonObject pr, JsonArray evaluations, JsonArray threads, String collection)
    {
        JsonObject row = pullRequest(pr, evaluations, collection);

        if (row != null)
        {
            row.put("first_review_hours", firstReviewHours(pr, threads));
        }

        return row;
    }

    /** The {@code external_id} of a PR: {@code tfs|{repoId}|{prId}}. */
    static String prExternalId(String repoId, int prId)
    {
        return TfsConnector.TOOL + "|" + repoId + "|" + prId;
    }

    /** Pulse's status of a TFS PR status; anything else ({@code notSet}, missing) counts as Active. */
    static String status(String tfs)
    {
        return tfs == null ? "Active" : STATUS.getOrDefault(tfs.toLowerCase(Locale.ROOT), "Active");
    }

    /**
     * The PR's work item: the first Jira key in the title, then in the description, then in the source branch.
     * Null when none has one. TFS work-item links are never used.
     */
    static String workItemKey(String title, String description, String sourceRef)
    {
        for (String text : new String[] {title, description, branch(sourceRef)})
        {
            String key = firstKey(text);

            if (key != null)
            {
                return key;
            }
        }

        return null;
    }

    /**
     * The first Jira key in {@code text}, or null. Spaces around the hyphen are allowed and dropped, so
     * {@code ABC - 10647} reads {@code ABC-10647}; only spaces and tabs, so a key never spans two lines.
     */
    static String firstKey(String text)
    {
        if (text == null || text.isEmpty())
        {
            return null;
        }

        Matcher m = ISSUE_KEY.matcher(text);

        return m.find() ? m.group(1) + "-" + m.group(2) : null;
    }

    /**
     * The PR's build state from its deciding {@code Build} policy evaluations ({@link #decidingEvaluations}):
     * <ul>
     *   <li>none (no build policy on the target branch, or none that applies) → {@code na}</li>
     *   <li>any {@code rejected} → {@code failed}</li>
     *   <li>all {@code approved} → {@code passed}</li>
     *   <li>otherwise ({@code queued}, {@code running}, {@code broken}) → {@code pending}</li>
     * </ul>
     * A completed PR whose deciding build never finished keeps {@code pending}: its build can no longer finish, and
     * calc reads {@code pending} on a Completed PR as {@code not_run} ("Not run before merge", change
     * tfs-build-attribution-and-pr-cleanup design.md decisions 1 and 4).
     */
    static String buildState(JsonArray evaluations)
    {
        List<JsonObject> deciding = decidingEvaluations(evaluations);

        if (deciding.isEmpty())
        {
            return BUILD_NA;
        }

        boolean allApproved = true;

        for (JsonObject evaluation : deciding)
        {
            String status = evaluation.getString("status", "").toLowerCase(Locale.ROOT);

            if ("rejected".equals(status))
            {
                return BUILD_FAILED;
            }

            allApproved &= "approved".equals(status);
        }

        return allApproved ? BUILD_PASSED : BUILD_PENDING;
    }

    /**
     * The evaluations that decide the PR's build check: those of blocking {@code Build} policies, or, when the PR has
     * none, those of optional ones. An evaluation whose status is {@code notApplicable} (the policy's path filter
     * skipped this PR) or whose policy is disabled or deleted counts as no evaluation.
     */
    static List<JsonObject> decidingEvaluations(JsonArray evaluations)
    {
        List<JsonObject> blocking = new ArrayList<>();

        List<JsonObject> optional = new ArrayList<>();

        if (evaluations != null)
        {
            for (Object o : evaluations)
            {
                if (!(o instanceof JsonObject evaluation) || !isBuildEvaluation(evaluation)
                        || "notapplicable".equalsIgnoreCase(evaluation.getString("status", "")))
                {
                    continue;
                }

                (isBlocking(evaluation) ? blocking : optional).add(evaluation);
            }
        }

        return blocking.isEmpty() ? optional : blocking;
    }

    /** True when the evaluation's policy blocks completion; a policy without the flag counts as blocking. */
    static boolean isBlocking(JsonObject evaluation)
    {
        return evaluation.getJsonObject("configuration", new JsonObject()).getBoolean("isBlocking", true);
    }

    // ------------------------------------------------------------------ build runs

    /** {@code build_runs.evaluation_status} values, by lower-cased TFS policy evaluation status. */
    private static final Map<String, String> EVALUATION_STATUS = Map.of(
            "queued", "queued",
            "running", "running",
            "approved", "approved",
            "rejected", "rejected",
            "notapplicable", "notApplicable",
            "broken", "broken");

    /** The {@code external_id} of a build: {@code tfs|{buildId}}. */
    static String buildExternalId(long buildId)
    {
        return TfsConnector.TOOL + "|" + buildId;
    }

    /**
     * The {@code build_runs} records of a PR's builds, one per enabled {@code Build} policy evaluation that names a
     * build, from the evaluation alone (change tfs-build-attribution-and-pr-cleanup design.md decisions 1 and 2):
     * build id, definition, start time, whether the policy is blocking, the evaluation's status, whether it is
     * stale (expired, or the build is not current), the output preview and the PR it belongs to.
     *
     * <p>The build's result, branch, commit, requester, category and detail come from reading the build itself, so
     * they are not written here, and an ingest of these records never clears them. The preview and start time are
     * written only when the evaluation carries them, so a later evaluation without them keeps the stored ones.
     * A build named by two evaluations is written once, as blocking when either policy blocks.
     *
     * @param pr          the PR detail (its repository and id link the build to the PR)
     * @param evaluations the {@code value} of {@code GET _apis/policy/evaluations} for this PR, or null
     * @param collection  the normalized collection URL, the base of the build's link
     */
    static JsonArray buildRuns(JsonObject pr, JsonArray evaluations, String collection)
    {
        Map<String, JsonObject> byBuild = new LinkedHashMap<>();

        String prExternalId = prExternalId(pr);

        if (prExternalId == null || evaluations == null)
        {
            return new JsonArray();
        }

        JsonObject repository = pr.getJsonObject("repository", new JsonObject());

        String project = repository.getJsonObject("project", new JsonObject()).getString("name");

        for (Object o : evaluations)
        {
            if (!(o instanceof JsonObject evaluation) || !isBuildEvaluation(evaluation))
            {
                continue;
            }

            JsonObject context = evaluation.getJsonObject("context", new JsonObject());

            Long buildId = number(context.getValue("buildId"));

            String definitionId = definitionId(evaluation);

            if (buildId == null || definitionId == null)
            {
                continue;
            }

            String externalId = buildExternalId(buildId);

            JsonObject existing = byBuild.get(externalId);

            if (existing != null)
            {
                existing.put("policy_blocking", existing.getBoolean("policy_blocking") || isBlocking(evaluation));

                continue;
            }

            JsonObject row = new JsonObject()
                    .put("external_id", externalId)
                    .put("definition_id", definitionId)
                    .put("definition_name", context.getString("buildDefinitionName"))
                    .put("reason", "pullRequest")
                    .put("repository_id", repository.getString("id"))
                    .put("pull_request_id", ref("pull_requests", prExternalId))
                    .put("policy_blocking", isBlocking(evaluation))
                    .put("evaluation_status",
                            EVALUATION_STATUS.get(evaluation.getString("status", "").toLowerCase(Locale.ROOT)))
                    .put("evaluation_stale", context.getBoolean("isExpired", false)
                            || context.getBoolean("buildIsNotCurrent", false))
                    .put("url", buildUrl(collection, project, buildId));

            String started = iso(context.getString("buildStartedUtc"));

            if (started != null)
            {
                row.put("started_at", started);
            }

            if (context.getValue("buildOutputPreview") instanceof JsonObject preview)
            {
                row.put("preview", preview);
            }

            byBuild.put(externalId, row);
        }

        return new JsonArray(new ArrayList<>(byBuild.values()));
    }

    /** The evaluation's build definition id: its context's, else its policy settings'. Null when neither has one. */
    private static String definitionId(JsonObject evaluation)
    {
        Object id = evaluation.getJsonObject("context", new JsonObject()).getValue("buildDefinitionId");

        if (id == null)
        {
            id = evaluation.getJsonObject("configuration", new JsonObject())
                    .getJsonObject("settings", new JsonObject()).getValue("buildDefinitionId");
        }

        return id == null ? null : String.valueOf(id);
    }

    private static Long number(Object value)
    {
        if (value instanceof Number n)
        {
            return n.longValue();
        }

        if (value instanceof String s && s.matches("\\d+"))
        {
            return Long.parseLong(s);
        }

        return null;
    }

    /**
     * The build's page in TFS: {@code {collection}/{project}/_build/results?buildId={id}}, built from the configured
     * collection URL. Null when the collection or project is unknown.
     */
    static String buildUrl(String collection, String project, long buildId)
    {
        if (collection == null || project == null)
        {
            return null;
        }

        return collection + "/" + segment(project) + "/_build/results?buildId=" + buildId;
    }

    /** True for an enabled, not deleted {@code Build} policy's evaluation, by type id or display name. */
    private static boolean isBuildEvaluation(JsonObject evaluation)
    {
        JsonObject configuration = evaluation.getJsonObject("configuration", new JsonObject());

        if (!configuration.getBoolean("isEnabled", true) || configuration.getBoolean("isDeleted", false))
        {
            return false;
        }

        JsonObject type = configuration.getJsonObject("type", new JsonObject());

        return BUILD_POLICY_TYPE_ID.equalsIgnoreCase(type.getString("id", ""))
                || "Build".equalsIgnoreCase(type.getString("displayName", ""));
    }

    /** {@code build_passed}, kept for the seed and older readers: true, false, or null while pending or N/A. */
    static Boolean buildPassed(String buildState)
    {
        return switch (buildState)
        {
            case BUILD_PASSED -> true;
            case BUILD_FAILED -> false;
            default -> null;
        };
    }

    /** The description's markdown headings ({@code # …} to {@code ###### …}), trimmed and lower-cased, in order. */
    static JsonArray descriptionHeadings(String description)
    {
        Set<String> headings = new LinkedHashSet<>();

        if (description != null)
        {
            Matcher m = HEADING.matcher(description.replace("\r\n", "\n"));

            while (m.find())
            {
                String heading = m.group(1).trim().toLowerCase(Locale.ROOT);

                if (!heading.isEmpty())
                {
                    headings.add(heading);
                }
            }
        }

        return new JsonArray(headings.stream().toList());
    }

    /** A branch name without {@code refs/heads/}, or null. */
    static String branch(String refName)
    {
        if (refName == null || refName.isBlank())
        {
            return null;
        }

        return refName.startsWith(HEADS) ? refName.substring(HEADS.length()) : refName;
    }

    /**
     * The PR's page in TFS: {@code {collection}/{project}/_git/{repository}/pullrequest/{id}}, built from the
     * configured collection URL so the link never points at a host the Admin did not enter.
     */
    static String prUrl(String collection, JsonObject repository, int prId)
    {
        String project = repository.getJsonObject("project", new JsonObject()).getString("name");

        String name = repository.getString("name");

        if (collection == null || project == null || name == null)
        {
            return null;
        }

        return collection + "/" + segment(project) + "/_git/" + segment(name) + "/pullrequest/" + prId;
    }

    private static String segment(String value)
    {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    // ------------------------------------------------------------------ reviewers and threads

    /**
     * The {@code pr_reviews} records of a PR: one per person reviewer, group reviewers ({@code isContainer})
     * dropped. The vote maps one-to-one; {@code reviewed_at} is the {@code publishedDate} of that reviewer's last
     * {@code VoteUpdate} thread, null when they never voted. External id {@code tfs|{repoId}|{prId}|{reviewerId}}.
     */
    static JsonArray reviews(JsonObject pr, JsonArray threads)
    {
        JsonArray rows = new JsonArray();

        String prExternalId = prExternalId(pr);

        if (prExternalId == null)
        {
            return rows;
        }

        Map<String, String> lastVote = lastVoteTimes(threads);

        for (Object o : pr.getJsonArray("reviewers", new JsonArray()))
        {
            if (!(o instanceof JsonObject reviewer) || reviewer.getBoolean("isContainer", false))
            {
                continue;
            }

            String id = reviewer.getString("id");

            if (id == null)
            {
                continue;
            }

            rows.add(new JsonObject()
                    .put("external_id", prExternalId + "|" + id)
                    .put("pull_request_id", ref("pull_requests", prExternalId))
                    .put("reviewer_account_id", id)
                    .put("vote", vote(reviewer.getValue("vote")))
                    .put("reviewed_at", lastVote.get(id)));
        }

        return rows;
    }

    /** {@code pr_reviews.vote} of a TFS vote; an unknown value is No vote. */
    static String vote(Object tfs)
    {
        return tfs instanceof Number n ? VOTES.getOrDefault(n.intValue(), NO_VOTE) : NO_VOTE;
    }

    /** Voter identity id → the {@code publishedDate} (ISO) of their latest VoteUpdate thread. */
    static Map<String, String> lastVoteTimes(JsonArray threads)
    {
        Map<String, OffsetDateTime> latest = new HashMap<>();

        for (JsonObject thread : liveThreads(threads))
        {
            if (!VOTE_UPDATE.equals(threadType(thread)))
            {
                continue;
            }

            String voter = voter(thread);

            OffsetDateTime at = time(thread.getString("publishedDate"));

            if (voter != null && at != null)
            {
                latest.merge(voter, at, (a, b) -> a.isAfter(b) ? a : b);
            }
        }

        Map<String, String> out = new HashMap<>();

        latest.forEach((k, v) -> out.put(k, v.toString()));

        return out;
    }

    /**
     * Who cast a VoteUpdate thread's vote: the identity its {@code CodeReviewVotedByIdentity} property points to
     * in the thread's {@code identities}, else the author of its first comment.
     */
    static String voter(JsonObject thread)
    {
        String index = property(thread, "CodeReviewVotedByIdentity");

        JsonObject identities = thread.getJsonObject("identities", new JsonObject());

        if (index != null && identities.getJsonObject(index) != null)
        {
            String id = identities.getJsonObject(index).getString("id");

            if (id != null)
            {
                return id;
            }
        }

        JsonArray comments = thread.getJsonArray("comments", new JsonArray());

        return comments.isEmpty() || !(comments.getValue(0) instanceof JsonObject first)
                ? null
                : first.getJsonObject("author", new JsonObject()).getString("id");
    }

    /**
     * The {@code pr_comments} records of a PR: every human comment ({@code commentType == "text"}, not deleted)
     * in a thread that is not deleted. System comments are never written. {@code is_resolved} is false while the
     * thread is {@code active} or {@code pending} (or has no status), so the PR standard's blocking rule sees an
     * open blocking thread as unresolved. External id {@code tfs|{repoId}|{prId}|{threadId}|{commentId}}.
     */
    static JsonArray comments(JsonObject pr, JsonArray threads)
    {
        JsonArray rows = new JsonArray();

        String prExternalId = prExternalId(pr);

        if (prExternalId == null)
        {
            return rows;
        }

        for (JsonObject thread : liveThreads(threads))
        {
            boolean resolved = !isOpen(thread);

            for (JsonObject comment : humanComments(thread))
            {
                String at = iso(comment.getString("publishedDate"));

                String body = comment.getString("content", "");

                if (at == null || body.isBlank())
                {
                    continue;
                }

                rows.add(new JsonObject()
                        .put("external_id", prExternalId + "|" + thread.getValue("id") + "|" + comment.getValue("id"))
                        .put("pull_request_id", ref("pull_requests", prExternalId))
                        .put("author_account_id", comment.getJsonObject("author", new JsonObject()).getString("id"))
                        .put("body", body)
                        .put("is_resolved", resolved)
                        .put("commented_at", at));
            }
        }

        return rows;
    }

    /** True while a thread is open: status {@code active}, {@code pending}, {@code unknown} or none. */
    static boolean isOpen(JsonObject thread)
    {
        String status = thread.getString("status");

        return status == null || OPEN_THREAD.contains(status.toLowerCase(Locale.ROOT));
    }

    /**
     * Hours from PR creation to its first review: the earliest human comment or VoteUpdate by someone other than
     * the PR's author, to one decimal. Null when nobody else has commented or voted yet.
     */
    static Double firstReviewHours(JsonObject pr, JsonArray threads)
    {
        OffsetDateTime opened = time(pr.getString("creationDate"));

        if (opened == null)
        {
            return null;
        }

        String author = pr.getJsonObject("createdBy", new JsonObject()).getString("id");

        OffsetDateTime first = null;

        for (JsonObject thread : liveThreads(threads))
        {
            if (VOTE_UPDATE.equals(threadType(thread)))
            {
                String voter = voter(thread);

                if (voter != null && !voter.equals(author))
                {
                    first = earliest(first, time(thread.getString("publishedDate")));
                }

                continue;
            }

            for (JsonObject comment : humanComments(thread))
            {
                String by = comment.getJsonObject("author", new JsonObject()).getString("id");

                if (by != null && !by.equals(author))
                {
                    first = earliest(first, time(comment.getString("publishedDate")));
                }
            }
        }

        if (first == null)
        {
            return null;
        }

        long seconds = Math.max(0, Duration.between(opened, first).getSeconds());

        return BigDecimal.valueOf(seconds / 3600.0).setScale(1, RoundingMode.HALF_UP).doubleValue();
    }

    private static OffsetDateTime earliest(OffsetDateTime a, OffsetDateTime b)
    {
        if (b == null)
        {
            return a;
        }

        return a == null || b.isBefore(a) ? b : a;
    }

    /** The threads that are not deleted. */
    private static List<JsonObject> liveThreads(JsonArray threads)
    {
        List<JsonObject> out = new ArrayList<>();

        if (threads != null)
        {
            for (Object o : threads)
            {
                if (o instanceof JsonObject thread && !thread.getBoolean("isDeleted", false))
                {
                    out.add(thread);
                }
            }
        }

        return out;
    }

    /** A thread's comments that a person wrote: {@code commentType == "text"} and not deleted. */
    private static List<JsonObject> humanComments(JsonObject thread)
    {
        List<JsonObject> out = new ArrayList<>();

        for (Object o : thread.getJsonArray("comments", new JsonArray()))
        {
            if (o instanceof JsonObject comment
                    && "text".equalsIgnoreCase(comment.getString("commentType", ""))
                    && !comment.getBoolean("isDeleted", false))
            {
                out.add(comment);
            }
        }

        return out;
    }

    /** A thread's {@code CodeReviewThreadType}, e.g. VoteUpdate, or null for a human thread. */
    static String threadType(JsonObject thread)
    {
        return property(thread, "CodeReviewThreadType");
    }

    private static String property(JsonObject thread, String name)
    {
        Object value = thread.getJsonObject("properties", new JsonObject()).getValue(name);

        if (value instanceof JsonObject typed)
        {
            Object inner = typed.getValue("$value");

            return inner == null ? null : String.valueOf(inner);
        }

        return value == null ? null : String.valueOf(value);
    }

    /** The PR's external id from its repository and id, or null. */
    private static String prExternalId(JsonObject pr)
    {
        String repoId = pr.getJsonObject("repository", new JsonObject()).getString("id");

        Integer prId = pr.getInteger("pullRequestId");

        return repoId == null || prId == null ? null : prExternalId(repoId, prId);
    }

    static JsonObject ref(String entity, String externalId)
    {
        return new JsonObject().put(IngestService.REF, entity).put("external_id", externalId);
    }

    // ------------------------------------------------------------------ commits

    /**
     * Commit id → the branch names that pushes carried it on: each push's ref updates name the branch whose new
     * tip it is, and a push that lists its {@code commits} (the push detail) names every one of them.
     * Only {@code refs/heads/} branches count.
     */
    static Map<String, Set<String>> branchesByCommit(JsonArray pushes)
    {
        Map<String, Set<String>> out = new HashMap<>();

        if (pushes == null)
        {
            return out;
        }

        for (Object o : pushes)
        {
            if (!(o instanceof JsonObject push))
            {
                continue;
            }

            Set<String> branches = new LinkedHashSet<>();

            for (Object r : push.getJsonArray("refUpdates", new JsonArray()))
            {
                if (r instanceof JsonObject update && update.getString("name", "").startsWith(HEADS))
                {
                    String branch = branch(update.getString("name"));

                    branches.add(branch);

                    String tip = update.getString("newObjectId");

                    if (tip != null)
                    {
                        out.computeIfAbsent(tip, k -> new LinkedHashSet<>()).add(branch);
                    }
                }
            }

            for (Object c : push.getJsonArray("commits", new JsonArray()))
            {
                if (c instanceof JsonObject commit && commit.getString("commitId") != null)
                {
                    out.computeIfAbsent(commit.getString("commitId"), k -> new LinkedHashSet<>()).addAll(branches);
                }
            }
        }

        return out;
    }

    /** True for a merge commit's message: it starts with {@code Merge} or {@code Merged PR}. */
    static boolean isMerge(String message)
    {
        return message != null && MERGE_MESSAGE.matcher(message.stripLeading()).find();
    }

    /** {@link #commitDays(JsonArray, JsonArray, ZoneId)} in the company time zone. */
    static JsonArray commitDays(JsonArray commits, JsonArray pushes)
    {
        return commitDays(commits, pushes, PulseClock.ZONE);
    }

    /**
     * The {@code commit_days} records of a set of commits, from every repository read (one row per e-mail and day
     * across repositories, so the caller passes them all at once):
     * <ul>
     *   <li>merge commits ({@link #isMerge}) are dropped first, and a commit seen twice counts once</li>
     *   <li>grouped by the author's lower-cased e-mail and the author date in {@code zone}</li>
     *   <li>{@code issue_keys}: the Jira keys in the messages plus those in the branch names that pushes carried
     *       the commits on ({@link #branchesByCommit}), sorted</li>
     *   <li>{@code account_id} is the e-mail, a {@code tfs-git} account; external id {@code tfs|{email}|{date}}</li>
     * </ul>
     */
    static JsonArray commitDays(JsonArray commits, JsonArray pushes, ZoneId zone)
    {
        Map<String, Set<String>> branches = branchesByCommit(pushes);

        Map<String, JsonObject> days = new LinkedHashMap<>();

        Map<String, Set<String>> keys = new HashMap<>();

        Set<String> seen = new HashSet<>();

        if (commits == null)
        {
            return new JsonArray();
        }

        for (Object o : commits)
        {
            if (!(o instanceof JsonObject commit) || isMerge(commit.getString("comment")))
            {
                continue;
            }

            String commitId = commit.getString("commitId");

            if (commitId != null && !seen.add(commitId))
            {
                continue;
            }

            JsonObject author = commit.getJsonObject("author", new JsonObject());

            String rawEmail = author.getString("email");

            OffsetDateTime at = time(author.getString("date"));

            if (rawEmail == null || rawEmail.isBlank() || at == null)
            {
                continue;
            }

            String email = rawEmail.trim().toLowerCase(Locale.ROOT);

            String date = at.atZoneSameInstant(zone).toLocalDate().toString();

            String externalId = TfsConnector.TOOL + "|" + email + "|" + date;

            JsonObject day = days.computeIfAbsent(externalId, id -> new JsonObject()
                    .put("external_id", id)
                    .put("account_id", email)
                    .put("commit_date", date)
                    .put("commit_count", 0));

            day.put("commit_count", day.getInteger("commit_count") + 1);

            String instant = at.toInstant().toString();

            if (day.getString("first_commit_at") == null || instant.compareTo(day.getString("first_commit_at")) < 0)
            {
                day.put("first_commit_at", instant);
            }

            if (day.getString("last_commit_at") == null || instant.compareTo(day.getString("last_commit_at")) > 0)
            {
                day.put("last_commit_at", instant);
            }

            Set<String> dayKeys = keys.computeIfAbsent(externalId, k -> new TreeSet<>());

            dayKeys.addAll(allKeys(commit.getString("comment")));

            for (String branch : branches.getOrDefault(commitId, Set.of()))
            {
                dayKeys.addAll(allKeys(branch));
            }
        }

        JsonArray rows = new JsonArray();

        days.forEach((id, day) -> rows.add(day.put("issue_keys", new JsonArray(List.copyOf(keys.get(id))))));

        return rows;
    }

    /** Every Jira key in {@code text}, in order of first appearance. */
    static Set<String> allKeys(String text)
    {
        Set<String> out = new LinkedHashSet<>();

        if (text != null)
        {
            Matcher m = ISSUE_KEY.matcher(text);

            while (m.find())
            {
                out.add(m.group());
            }
        }

        return out;
    }

    // ------------------------------------------------------------------ accounts

    /**
     * The {@code tfs} account of one identity, in the shape {@code ExternalAccountService.resolve} takes, or null
     * for a group ({@code isContainer}) or an identity with no id. Reads both shapes TFS returns:
     * <ul>
     *   <li>{@code GET _apis/identities}: login from {@code properties.Account}, e-mail from {@code properties.Mail},
     *       name from {@code providerDisplayName}</li>
     *   <li>an identity reference on a PR ({@code createdBy}, a reviewer): login from {@code uniqueName}, name from
     *       {@code displayName}, and no e-mail</li>
     * </ul>
     * {@code accountId} is the identity GUID exactly as TFS sends it, as the PR, review and comment rows store it.
     */
    static JsonObject identityAccount(JsonObject identity)
    {
        if (identity == null || Boolean.TRUE.equals(identity.getBoolean("isContainer")))
        {
            return null;
        }

        String id = blankToNull(identity.getString("id"));

        if (id == null)
        {
            return null;
        }

        JsonObject properties = identity.getJsonObject("properties", new JsonObject());

        String login = blankToNull(propertyValue(properties, "Account"));

        if (login == null)
        {
            login = blankToNull(identity.getString("uniqueName"));
        }

        String name = blankToNull(identity.getString("providerDisplayName"));

        if (name == null)
        {
            name = blankToNull(identity.getString("displayName"));
        }

        return new JsonObject()
                .put("accountId", id)
                .put("login", login)
                .put("displayName", name)
                .put("email", blankToNull(propertyValue(properties, "Mail")));
    }

    /**
     * The {@code tfs} accounts of a set of identities, one per GUID, groups dropped. When a GUID appears twice, the
     * entry with an e-mail wins, so an identities answer is never overwritten by a PR's e-mail-less reference.
     */
    static List<JsonObject> identityAccounts(JsonArray identities)
    {
        Map<String, JsonObject> out = new LinkedHashMap<>();

        if (identities == null)
        {
            return List.of();
        }

        for (Object o : identities)
        {
            JsonObject account = o instanceof JsonObject identity ? identityAccount(identity) : null;

            if (account != null)
            {
                out.merge(account.getString("accountId"), account,
                        (a, b) -> a.getString("email") != null ? a : b);
            }
        }

        return List.copyOf(out.values());
    }

    /**
     * The {@code tfs-git} accounts of a set of commits: one per lower-cased author e-mail, which is both the account
     * id and the e-mail, with the author name. Merge commits are skipped, as {@link #commitDays} skips them, so an
     * author whose only commits are merges leaves no unmatched account.
     */
    static List<JsonObject> gitAccounts(JsonArray commits)
    {
        Map<String, JsonObject> out = new LinkedHashMap<>();

        if (commits == null)
        {
            return List.of();
        }

        for (Object o : commits)
        {
            if (!(o instanceof JsonObject commit) || isMerge(commit.getString("comment")))
            {
                continue;
            }

            JsonObject author = commit.getJsonObject("author", new JsonObject());

            String raw = blankToNull(author.getString("email"));

            if (raw == null)
            {
                continue;
            }

            String email = raw.toLowerCase(Locale.ROOT);

            String name = blankToNull(author.getString("name"));

            JsonObject account = out.computeIfAbsent(email, e -> new JsonObject()
                    .put("accountId", e)
                    .put("login", e)
                    .put("email", e));

            if (account.getString("displayName") == null && name != null)
            {
                account.put("displayName", name);
            }
        }

        return List.copyOf(out.values());
    }

    /** {@code properties.<name>.$value} of an identity, or null. */
    private static String propertyValue(JsonObject properties, String name)
    {
        Object value = properties.getValue(name);

        if (value instanceof JsonObject wrapped)
        {
            value = wrapped.getValue("$value");
        }

        return value == null ? null : String.valueOf(value);
    }

    /** The trimmed text, or null when absent or blank. */
    private static String blankToNull(String value)
    {
        if (value == null)
        {
            return null;
        }

        String s = value.strip();

        return s.isEmpty() ? null : s;
    }

    // ------------------------------------------------------------------ time

    /** A TFS date-time (ISO-8601, UTC) as stored, or null when missing or unparseable. */
    static String iso(String tfs)
    {
        OffsetDateTime t = time(tfs);

        return t == null ? null : t.toString();
    }

    /** A TFS date-time, or null when missing or unparseable (TFS writes {@code 0001-01-01T00:00:00} for unset). */
    static OffsetDateTime time(String tfs)
    {
        if (tfs == null || tfs.isBlank())
        {
            return null;
        }

        try
        {
            return OffsetDateTime.parse(tfs);
        }
        catch (RuntimeException e)
        {
            return null;
        }
    }
}
