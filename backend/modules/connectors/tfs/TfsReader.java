package com.pulse.modules.connectors.tfs;

import com.pulse.calc.core.PulseClock;
import com.pulse.platform.live.LiveContext;
import com.pulse.platform.live.LiveHttpException;
import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * One TFS read, {@link TfsConnector#fetchPages} (change tfs-live-connector, task 5.1, design.md decision 1 and Risks).
 *
 * <ol>
 *   <li>The project's repositories, filtered by the {@code repositories} config (names, any case).</li>
 *   <li>Per repository, the pull requests ({@code status=all}, newest first, {@value #PAGE} a page) that are in the
 *       window: created or closed since its start, or still active. Paging stops at an empty page, or at a page
 *       holding no active PR whose every PR was created before the window.</li>
 *   <li>All kept PRs, every repository together, oldest first by creation: detail, threads, iterations, the last
 *       iteration's changes, the {@code Build} policy evaluations, the builds they name with a failed build's
 *       timeline and failed tests ({@link TfsBuildReader}, read once per build) and the size ({@link PrSizer}, skipped
 *       when the stored size was measured at the same head). One page per PR, carrying its creation date as the page cursor,
 *       so an interrupted full read resumes from it (V195). A pause of {@code pauseMs} between PRs.</li>
 *   <li>Commits and pushes of every repository from the day before the window starts (whole company days, so a
 *       day's commit count is never cut), as one {@code commit_days} page.</li>
 *   <li>The completed scheduled and CI builds on the shared branches since a day before the window starts, with the
 *       detail of the failed ones ({@link TfsBuildReader#nightly}), pages without a cursor.</li>
 *   <li>The identities of every PR author, reviewer and commenter seen, {@value #IDENTITY_BATCH} at a time, then
 *       every account through {@code external_accounts} ({@link TfsConnector#resolveAccounts}).</li>
 * </ol>
 *
 * <p>The window starts at {@code since} (the cursor) for an incremental read; for a full read ({@code since} null)
 * {@code backfillDays} from the config, else {@code fullReadDays}, before now. The returned cursor is the latest PR
 * creation or close seen, else {@code since}, so a run that saw nothing keeps the cursor.
 */
final class TfsReader
{
    /** PRs per list page. */
    static final int PAGE = 100;

    /** Commits per list page. */
    static final int COMMIT_PAGE = 1000;

    /** The size columns a PR row carries, stored and read back by {@link LiveContext#lookup}. */
    static final List<String> SIZE_COLUMNS = List.of("lines_changed", "files_changed", "size_approximate", "size_commit_id");

    /** Identity ids per {@code _apis/identities} call. */
    static final int IDENTITY_BATCH = 50;

    private final LiveContext ctx;

    private final long pauseMs;

    private final Clock clock;

    private final int fullReadDays;

    private final Vertx vertx;

    /** Identity references seen on PRs, by id: the fallback when the identities call does not return one. */
    private final Map<String, JsonObject> identities = new LinkedHashMap<>();

    private final JsonArray commits = new JsonArray();

    private final JsonArray pushes = new JsonArray();

    private final TfsBuildReader builds;

    private Instant latest;

    TfsReader(LiveContext ctx, Vertx vertx, long pauseMs, Clock clock, int fullReadDays)
    {
        this.ctx = ctx;
        this.vertx = vertx;
        this.pauseMs = pauseMs;
        this.clock = clock;
        this.fullReadDays = fullReadDays;
        this.builds = new TfsBuildReader(ctx, this::keep);
    }

    Future<JsonObject> read(String since, Function<JsonObject, Future<Void>> sink)
    {
        Instant from = from(since);

        return repositories().compose(repos ->
        {
            List<JsonObject> kept = new ArrayList<>();

            Future<Void> lists = Future.succeededFuture();

            for (JsonObject repo : repos)
            {
                lists = lists.compose(v -> listPrs(repo, from, 0, kept));
            }

            return lists.compose(v ->
            {
                kept.sort(Comparator.comparing((JsonObject pr) -> TfsMapper.iso(pr.getString("creationDate")))
                        .thenComparing(pr -> pr.getInteger("pullRequestId", 0)));

                return prPages(kept, sink);
            }).compose(v ->
            {
                Future<Void> history = Future.succeededFuture();

                for (JsonObject repo : repos)
                {
                    history = history.compose(x -> commits(repo, from, 0)).compose(x -> pushes(repo, from));
                }

                return history;
            }).compose(v -> commitDaysPage(sink))
                    .compose(v -> builds.nightly(from, sink))
                    .compose(v -> identities())
                    .compose(found -> TfsConnector.resolveAccounts(ctx.accounts(), found, commits))
                    .map(accounts -> new JsonObject()
                            .put("cursor", latest == null ? since : latest.toString())
                            .put("pullRequests", kept.size())
                            .put("builds", builds.builds())
                            .put("buildsTestsUnreadable", builds.testsUnreadable())
                            .put("accounts", accounts.size()));
        });
    }

    // ------------------------------------------------------------------ window

    /** The window start: the cursor, else backfill or full-read days before now. */
    Instant from(String since)
    {
        if (since != null)
        {
            Instant cursor = parse(since);

            if (cursor != null)
            {
                return cursor;
            }
        }

        int days = fullReadDays;

        Object backfill = ctx.config().getValue("backfillDays");

        if (backfill != null && !backfill.toString().isBlank())
        {
            try
            {
                days = Math.min(Integer.parseInt(backfill.toString().strip()), TfsConnector.MAX_BACKFILL_DAYS);
            }
            catch (NumberFormatException e)
            {
                // the form's pattern refuses it; keep the full-read window
            }
        }

        return clock.instant().minus(Duration.ofDays(days));
    }

    /** Whether a PR list entry belongs to the window: active, or created or closed since {@code from}. */
    static boolean inWindow(JsonObject pr, Instant from)
    {
        if ("active".equalsIgnoreCase(pr.getString("status")))
        {
            return true;
        }

        Instant created = parse(pr.getString("creationDate"));

        Instant closed = parse(pr.getString("closedDate"));

        return (created != null && !created.isBefore(from)) || (closed != null && !closed.isBefore(from));
    }

    private static Instant parse(String value)
    {
        String iso = TfsMapper.iso(value);

        if (iso == null)
        {
            return null;
        }

        try
        {
            return OffsetDateTime.parse(iso).toInstant();
        }
        catch (RuntimeException e)
        {
            return null;
        }
    }

    /** The first instant of the company day before the one {@code from} falls on. */
    static String historyFrom(Instant from)
    {
        LocalDate day = from.atZone(PulseClock.ZONE).toLocalDate().minusDays(1);

        return day.atStartOfDay(PulseClock.ZONE).toInstant().toString();
    }

    private void seen(Instant at)
    {
        if (at != null && (latest == null || at.isAfter(latest)))
        {
            latest = at;
        }
    }

    // ------------------------------------------------------------------ repositories and lists

    private Future<List<JsonObject>> repositories()
    {
        return ok(TfsConnector.get(ctx, TfsConnector.project(ctx) + "/_apis/git/repositories", null)).map(body ->
        {
            Set<String> wanted = new LinkedHashSet<>();

            ctx.config().getJsonArray("repositories", new JsonArray())
                    .forEach(name -> wanted.add(String.valueOf(name).strip().toLowerCase(Locale.ROOT)));

            wanted.remove("");

            List<JsonObject> out = new ArrayList<>();

            for (Object o : body.getJsonArray("value", new JsonArray()))
            {
                if (o instanceof JsonObject repo && repo.getString("id") != null
                        && (wanted.isEmpty() || wanted.contains(repo.getString("name", "").toLowerCase(Locale.ROOT))))
                {
                    out.add(repo);
                }
            }

            return out;
        });
    }

    private Future<Void> listPrs(JsonObject repo, Instant from, int skip, List<JsonObject> kept)
    {
        Map<String, String> query = new LinkedHashMap<>();

        query.put("searchCriteria.status", "all");
        query.put("$top", String.valueOf(PAGE));
        query.put("$skip", String.valueOf(skip));

        return ok(TfsConnector.get(ctx, repoPath(repo) + "/pullrequests", query)).compose(body ->
        {
            JsonArray page = body.getJsonArray("value", new JsonArray());

            boolean older = true;

            boolean active = false;

            for (Object o : page)
            {
                if (!(o instanceof JsonObject pr))
                {
                    continue;
                }

                if (inWindow(pr, from))
                {
                    kept.add(pr);
                }

                Instant created = parse(pr.getString("creationDate"));

                older &= created != null && created.isBefore(from);

                active |= "active".equalsIgnoreCase(pr.getString("status"));
            }

            if (page.isEmpty() || (older && !active))
            {
                return Future.succeededFuture();
            }

            // the next page starts $top further on, whatever this one held
            return listPrs(repo, from, skip + PAGE, kept);
        });
    }

    // ------------------------------------------------------------------ pull requests

    private Future<Void> prPages(List<JsonObject> prs, Function<JsonObject, Future<Void>> sink)
    {
        if (prs.isEmpty())
        {
            return Future.succeededFuture();
        }

        List<String> ids = prs.stream().map(pr -> TfsMapper.prExternalId(
                pr.getJsonObject("repository", new JsonObject()).getString("id", ""), pr.getInteger("pullRequestId", 0))).toList();

        return ctx.lookup("pull_requests", ids, SIZE_COLUMNS).compose(stored ->
        {
            Map<String, JsonObject> sized = new HashMap<>();

            stored.forEach(row -> sized.put(((JsonObject) row).getString("external_id"), (JsonObject) row));

            Future<Void> chain = Future.succeededFuture();

            for (int i = 0; i < prs.size(); i++)
            {
                JsonObject entry = prs.get(i);

                JsonObject storedSize = sized.get(ids.get(i));

                boolean first = i == 0;

                chain = chain.compose(v -> first ? Future.succeededFuture() : pause())
                        .compose(v -> prPage(entry, storedSize))
                        .compose(page -> page == null ? Future.succeededFuture() : sink.apply(page));
            }

            return chain;
        });
    }

    /** One PR's page: the PR, its reviews and its comments; null when the PR has no usable id. */
    private Future<JsonObject> prPage(JsonObject entry, JsonObject storedSize)
    {
        JsonObject repository = entry.getJsonObject("repository", new JsonObject());

        String prPath = repoPath(repository) + "/pullrequests/" + entry.getInteger("pullRequestId");

        Future<JsonObject> detail = ok(TfsConnector.get(ctx, prPath, null));

        return detail.compose(pr ->
        {
            JsonObject full = pr.copy();

            if (!full.containsKey("repository"))
            {
                full.put("repository", repository);
            }

            Future<JsonArray> threads = ok(TfsConnector.get(ctx, prPath + "/threads", null)).map(b -> b.getJsonArray("value", new JsonArray()));

            return threads.compose(t -> evaluations(full).compose(evaluations -> size(full, prPath, storedSize).compose(size ->
            {
                JsonObject row = TfsMapper.pullRequest(full, evaluations, t, TfsConnector.collection(ctx));

                if (row == null)
                {
                    return Future.<JsonObject>succeededFuture(null);
                }

                row.mergeIn(size);

                remember(full, t);

                seen(parse(full.getString("creationDate")));
                seen(parse(full.getString("closedDate")));

                return builds.withDetail(TfsMapper.buildRuns(full, evaluations, TfsConnector.collection(ctx)), Map.of())
                        .map(buildEntities ->
                        {
                            JsonArray entities = new JsonArray().add(entity("pull_requests", new JsonArray().add(row)));

                            // the build rows after their PR, their steps and tests after them
                            buildEntities.forEach(entities::add);

                            return new JsonObject()
                                    .put("source", TfsConnector.TOOL)
                                    .put("cursor", String.valueOf(parse(full.getString("creationDate"))))
                                    .put("entities", entities
                                            .add(entity("pr_reviews", TfsMapper.reviews(full, t)))
                                            .add(entity("pr_comments", TfsMapper.comments(full, t))));
                        });
            })));
        });
    }

    /** The PR's policy evaluations ({@code value}); an answer other than 200 reads as none. */
    private Future<JsonArray> evaluations(JsonObject pr)
    {
        String projectId = pr.getJsonObject("repository", new JsonObject()).getJsonObject("project", new JsonObject())
                .getString("id");

        if (projectId == null)
        {
            return Future.succeededFuture(new JsonArray());
        }

        Map<String, String> query = Map.of("artifactId",
                "vstfs:///CodeReview/CodeReviewId/" + projectId + "/" + pr.getInteger("pullRequestId"));

        return TfsConnector.get(ctx, TfsConnector.project(ctx) + "/_apis/policy/evaluations", query).map(res ->
                res.getInteger("status") == 200 && res.getValue("body") instanceof JsonObject b
                        ? b.getJsonArray("value", new JsonArray()) : new JsonArray());
    }

    /**
     * The size columns of a PR, measured at its last iteration's head. When the stored size was measured at that same
     * head, the stored columns themselves (the row is written whole, so they go with it), and no iteration, change or
     * item call is made beyond the list.
     */
    private Future<JsonObject> size(JsonObject pr, String prPath, JsonObject storedSize)
    {
        String storedCommit = storedSize == null ? null : storedSize.getString("size_commit_id");

        String head = pr.getJsonObject("lastMergeSourceCommit", new JsonObject()).getString("commitId");

        if (PrSizer.unchanged(storedCommit, head))
        {
            return Future.succeededFuture(stored(storedSize));
        }

        return ok(TfsConnector.get(ctx, prPath + "/iterations", null)).compose(body ->
        {
            JsonArray iterations = body.getJsonArray("value", new JsonArray());

            if (iterations.isEmpty())
            {
                return Future.succeededFuture(new JsonObject().put("lines_changed", 0).put("files_changed", 0)
                        .put("size_approximate", true).put("size_commit_id", head));
            }

            JsonObject last = iterations.getJsonObject(iterations.size() - 1);

            if (PrSizer.unchanged(storedCommit, PrSizer.head(last)))
            {
                return Future.succeededFuture(stored(storedSize));
            }

            return ok(TfsConnector.get(ctx, prPath + "/iterations/" + last.getInteger("id") + "/changes",
                    Map.of("$compareTo", "0")))
                    .compose(changes -> PrSizer.size(ctx, vertx, repoId(pr), last,
                            changes.getJsonArray("changeEntries", new JsonArray())));
        });
    }

    /** The stored size columns, as the row writes them. */
    private static JsonObject stored(JsonObject row)
    {
        JsonObject out = new JsonObject();

        SIZE_COLUMNS.forEach(c -> out.put(c, row.getValue(c)));

        return out;
    }

    /** Keeps every identity reference of the PR: author, reviewers (not groups) and comment authors. */
    private void remember(JsonObject pr, JsonArray threads)
    {
        keep(pr.getJsonObject("createdBy"));

        for (Object o : pr.getJsonArray("reviewers", new JsonArray()))
        {
            if (o instanceof JsonObject r && !r.getBoolean("isContainer", false))
            {
                keep(r);
            }
        }

        for (Object t : threads)
        {
            if (t instanceof JsonObject thread)
            {
                for (Object c : thread.getJsonArray("comments", new JsonArray()))
                {
                    if (c instanceof JsonObject comment && "text".equals(comment.getString("commentType")))
                    {
                        keep(comment.getJsonObject("author"));
                    }
                }
            }
        }
    }

    private void keep(JsonObject identity)
    {
        if (identity != null && identity.getString("id") != null)
        {
            identities.putIfAbsent(identity.getString("id"), identity);
        }
    }

    // ------------------------------------------------------------------ commits

    private Future<Void> commits(JsonObject repo, Instant from, int skip)
    {
        Map<String, String> query = new LinkedHashMap<>();

        query.put("searchCriteria.fromDate", historyFrom(from));
        query.put("$top", String.valueOf(COMMIT_PAGE));
        query.put("$skip", String.valueOf(skip));

        return ok(TfsConnector.get(ctx, repoPath(repo) + "/commits", query)).compose(body ->
        {
            JsonArray page = body.getJsonArray("value", new JsonArray());

            page.forEach(commits::add);

            return page.isEmpty() ? Future.succeededFuture() : commits(repo, from, skip + COMMIT_PAGE);
        });
    }

    private Future<Void> pushes(JsonObject repo, Instant from)
    {
        Map<String, String> query = new LinkedHashMap<>();

        query.put("searchCriteria.fromDate", historyFrom(from));
        query.put("searchCriteria.includeRefUpdates", "true");

        return ok(TfsConnector.get(ctx, repoPath(repo) + "/pushes", query)).map(body ->
        {
            body.getJsonArray("value", new JsonArray()).forEach(pushes::add);

            return null;
        });
    }

    private Future<Void> commitDaysPage(Function<JsonObject, Future<Void>> sink)
    {
        JsonArray days = TfsMapper.commitDays(commits, pushes);

        if (days.isEmpty())
        {
            return Future.succeededFuture();
        }

        return sink.apply(new JsonObject().put("source", TfsConnector.TOOL)
                .put("entities", new JsonArray().add(entity("commit_days", days))));
    }

    // ------------------------------------------------------------------ identities

    /** The identities of every id seen, from {@code _apis/identities}; a reference stands in for one not returned. */
    private Future<JsonArray> identities()
    {
        List<String> ids = new ArrayList<>(identities.keySet());

        JsonArray out = new JsonArray();

        Future<Void> chain = Future.succeededFuture();

        for (int i = 0; i < ids.size(); i += IDENTITY_BATCH)
        {
            List<String> batch = ids.subList(i, Math.min(ids.size(), i + IDENTITY_BATCH));

            chain = chain.compose(v -> TfsConnector.get(ctx, "/_apis/identities",
                    Map.of("identityIds", String.join(",", batch))).map(res ->
            {
                if (res.getInteger("status") == 200 && res.getValue("body") instanceof JsonObject body)
                {
                    body.getJsonArray("value", new JsonArray()).forEach(out::add);
                }

                return null;
            }));
        }

        return chain.map(v ->
        {
            Set<String> returned = new LinkedHashSet<>();

            out.forEach(o -> returned.add(((JsonObject) o).getString("id")));

            identities.forEach((id, ref) ->
            {
                if (!returned.contains(id))
                {
                    out.add(ref);
                }
            });

            return out;
        });
    }

    // ------------------------------------------------------------------ helpers

    private String repoPath(JsonObject repo)
    {
        return TfsConnector.project(ctx) + "/_apis/git/repositories/" + TfsConnector.encode(repo.getString("id", ""));
    }

    private static String repoId(JsonObject pr)
    {
        return pr.getJsonObject("repository", new JsonObject()).getString("id", "");
    }

    private static JsonObject entity(String name, JsonArray records)
    {
        return new JsonObject().put("entity", name).put("records", records);
    }

    /** The JSON body of a 200 answer; any other status fails the read with that status. */
    private static Future<JsonObject> ok(Future<JsonObject> call)
    {
        return call.compose(res ->
        {
            int status = res.getInteger("status");

            if (status == 200 && res.getValue("body") instanceof JsonObject body)
            {
                return Future.succeededFuture(body);
            }

            return Future.failedFuture(status == 200
                    ? LiveHttpException.failed(LiveHttpException.BAD_PAYLOAD, "TFS answered without JSON")
                    : LiveHttpException.status(status, res.getString("reason")));
        });
    }

    /** Waits {@code pauseMs} on the current Vert.x context's timer; never blocks the event loop. */
    private Future<Void> pause()
    {
        Context context = Vertx.currentContext();

        if (pauseMs <= 0 || context == null)
        {
            return Future.succeededFuture();
        }

        return Future.future(done -> context.owner().setTimer(pauseMs, id -> done.complete()));
    }
}
