package com.pulse.modules.connectors.tfs;

import com.pulse.platform.accounts.ExternalAccountService;
import com.pulse.platform.live.BaseUrls;
import com.pulse.platform.live.LiveConnector;
import com.pulse.platform.live.LiveContext;
import com.pulse.platform.live.LiveHttpException;
import com.pulse.platform.live.LiveSyncDriver;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.StringJoiner;
import java.util.function.Function;

/**
 * The live, read-only Microsoft TFS / Azure DevOps Server connector, REST API 6.0 (change
 * tfs-live-connector design.md decision 1). Tile id and row source are both {@code tfs}; its rows carry
 * {@code pull_requests.tool = 'TFS'}.
 *
 * <ul>
 *   <li><b>Config.</b> The collection URL (its path, such as {@code /tfs/DefaultCollection}, is the context
 *       path), the project, the repositories to read (empty: all) and a one-time backfill in days.</li>
 *   <li><b>Auth.</b> A personal access token, sent as Basic {@code base64(":" + pat)}: an empty user name.</li>
 *   <li><b>Origin.</b> Exactly the collection URL's scheme, host and port, with its path as the prefix.</li>
 *   <li><b>API version.</b> Every URL carries {@code api-version=6.0}: Server 2020 answers 5.0 to 6.1 and
 *       refuses 7.0. The two preview-only resources, {@code _apis/connectionData} and
 *       {@code _apis/policy/evaluations}, carry {@code 6.0-preview}: the server refuses them a released version
 *       with a 400 ({@code VssInvalidPreviewVersionException}).</li>
 * </ul>
 */
public class TfsConnector implements LiveConnector
{
    public static final String TOOL = "tfs";

    /** The REST API version every call is pinned to. */
    static final String API_VERSION = "6.0";

    /** The version of the preview-only resources ({@link #PREVIEW_RESOURCES}). */
    static final String PREVIEW_API_VERSION = API_VERSION + "-preview";

    /** The path endings of the resources the server serves only as a preview, at {@link #PREVIEW_API_VERSION}. */
    static final List<String> PREVIEW_RESOURCES = List.of("/_apis/connectionData", "/_apis/policy/evaluations");

    static final String PAT = "pat";

    /**
     * The PAT scopes the connector needs, all Read (change tfs-build-attribution-and-pr-cleanup, task 2.5): Test
     * Management for the failed tests of a failed build.
     */
    static final List<String> SCOPES = List.of("Code (Read)", "Build (Read)", "Identity (Read)",
            "Project and Team (Read)", "Test Management (Read)");

    /** The connection test's warning code when test results can't be read. */
    static final String TESTS_UNREADABLE = "tfs_test_results_unreadable";

    /** The connection test's warning when test results can't be read: the token lacks Test Management (Read). */
    static final String TESTS_UNREADABLE_MESSAGE =
            "Test results can't be read: add Test Management (Read) to the token";

    /** The most days a one-time backfill may reach back: the 13-month retention. */
    static final int MAX_BACKFILL_DAYS = 395;

    /**
     * How far back a full read goes without a backfill (design decision 1): closed PRs older than this don't change.
     * 90 days, so one first sync covers a whole quarter (change culture-data-coverage, design.md decision 1).
     */
    static final int FULL_READ_DAYS = 90;

    /** The pause between two pull requests of a read, as Jira's page pause: polite to the server. */
    static final long PAUSE_MS = 500;

    private final long pauseMs;

    private final Clock clock;

    private final int fullReadDays;

    public TfsConnector()
    {
        this(PAUSE_MS, Clock.systemUTC(), FULL_READ_DAYS);
    }

    /** A connector with another pause, clock and full-read window (tests). */
    TfsConnector(long pauseMs, Clock clock, int fullReadDays)
    {
        this.pauseMs = pauseMs;
        this.clock = clock;
        this.fullReadDays = fullReadDays;
    }

    @Override
    public String tool()
    {
        return TOOL;
    }

    @Override
    public String source()
    {
        return TOOL;
    }

    /** TFS sends no webhooks to Pulse: a tool never saved in Settings is polled every 15 minutes (design decision 6). */
    @Override
    public String defaultSyncMode()
    {
        return LiveSyncDriver.QUARTER_HOURLY_MODE;
    }

    // ------------------------------------------------------------------ form

    @Override
    public JsonObject configSchema()
    {
        return new JsonObject().put("fields", new JsonArray()
                .add(field("collectionUrl", "Collection URL", "url", true,
                        "Your Azure DevOps Server collection, e.g. https://tfs.example.local:8443/DefaultCollection."))
                .add(field("project", "Project", "text", true, "The team project whose repositories are read."))
                .add(field("repositories", "Repositories", "list", false,
                        "Only these repositories are read, by name. Empty: every repository of the project."))
                .add(field("backfillDays", "Backfill days (one time)", "text", false,
                        "Optional. The next Sync now reads this many days back instead of the usual " + FULL_READ_DAYS
                                + "-day window, e.g. "
                                + MAX_BACKFILL_DAYS + " on the first connection. Cleared after that sync.")
                        .put("pattern", "[1-9][0-9]{0,2}")));
    }

    private static JsonObject field(String name, String label, String type, boolean required, String help)
    {
        return new JsonObject().put("name", name).put("label", label).put("type", type).put("required", required)
                .put("help", help);
    }

    @Override
    public JsonObject secretSpec()
    {
        return new JsonObject()
                .put("name", "secret")
                .put("label", "Personal access token")
                .put("help", "User settings → Personal access tokens. Read scopes only: Code, Build, Identity, "
                        + "Project and Team, and Test Management. Pulse only reads.")
                .put("authModes", new JsonArray().add(PAT));
    }

    @Override
    public JsonArray allowedOrigins(JsonObject config)
    {
        return new JsonArray().add(BaseUrls.origin(config.getString("collectionUrl")));
    }

    @Override
    public JsonArray requiredScopes()
    {
        return new JsonArray(SCOPES);
    }

    // ------------------------------------------------------------------ requests

    /** The request headers: Basic authorization with an empty user name, and JSON. */
    static JsonObject headers(LiveContext ctx)
    {
        String token = Base64.getEncoder().encodeToString((":" + ctx.secret()).getBytes(StandardCharsets.UTF_8));

        return new JsonObject().put("Authorization", "Basic " + token).put("Accept", "application/json");
    }

    /** The normalized collection URL, with no trailing slash. */
    static String collection(LiveContext ctx)
    {
        return BaseUrls.normalize(ctx.config().getString("collectionUrl"));
    }

    /**
     * The URL of {@code path} under the collection (a path starting with {@code /}, its segments already
     * encoded), with {@code query} and the pinned {@code api-version} last ({@link #apiVersion}). Every call the
     * connector makes is built here, so none goes out without it.
     */
    static String url(LiveContext ctx, String path, Map<String, String> query)
    {
        StringJoiner params = new StringJoiner("&", "?", "");

        if (query != null)
        {
            query.forEach((k, v) -> params.add(encode(k) + "=" + encode(v)));
        }

        params.add("api-version=" + apiVersion(path));

        return collection(ctx) + path + params;
    }

    /** {@code 6.0-preview} for a preview-only resource, else {@code 6.0}. */
    static String apiVersion(String path)
    {
        return PREVIEW_RESOURCES.stream().anyMatch(path::endsWith) ? PREVIEW_API_VERSION : API_VERSION;
    }

    /** {@code /{project}}, the project name encoded as one path segment. */
    static String project(LiveContext ctx)
    {
        return "/" + encode(ctx.config().getString("project", ""));
    }

    /**
     * A GET of {@code path} under the collection with the PAT; resolves to {@link com.pulse.platform.live.GuardedHttp#get}'s
     * answer, its JSON body {@link #withoutNulls without null members}.
     */
    static Future<JsonObject> get(LiveContext ctx, String path, Map<String, String> query)
    {
        return ctx.http().get(url(ctx, path, query), headers(ctx)).map(res ->
        {
            if (res.getValue("body") instanceof JsonObject body)
            {
                withoutNulls(body);
            }

            return res;
        });
    }

    /**
     * Removes every member whose value is {@code null}, at any depth, in place, and returns {@code json}. TFS sends
     * some absent values as an explicit {@code null} (a thread's {@code "properties": null}, seen on the real server in
     * task 10.1), and Vert.x applies a {@code get...(key, default)} default only to a missing key: a present null
     * answers null and the next call throws. With the nulls gone, every default the reader, mapper and sizer give
     * applies as written. Null array elements are kept: no code here reads one as an object without a type check.
     */
    static Object withoutNulls(Object json)
    {
        // a decoded body may hold its nested values as plain maps and lists, wrapped only when read
        Map<?, ?> map = json instanceof JsonObject object ? object.getMap() : json instanceof Map<?, ?> m ? m : null;

        if (map != null)
        {
            map.values().removeIf(java.util.Objects::isNull);

            map.values().forEach(TfsConnector::withoutNulls);
        }
        else
        {
            List<?> list = json instanceof JsonArray array ? array.getList() : json instanceof List<?> l ? l : null;

            if (list != null)
            {
                list.forEach(TfsConnector::withoutNulls);
            }
        }

        return json;
    }

    static String encode(String value)
    {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    // ------------------------------------------------------------------ test connection and reads

    /**
     * {@code GET _apis/connectionData}, then {@code GET {project}/_apis/git/repositories}; ok only when both
     * answer 200. Resolves to the platform's test result with the signed-in account, the server in
     * {@code scopeNote} (TFS reports no token scopes) and the repositories found as proposals for the
     * {@code repositories} field. The same values are also under {@code serverVersion} and {@code repositories}.
     *
     * <p>Then {@code GET {project}/_apis/test/runs} (one run): a 401 or 403 there still passes, with the warning
     * {@value #TESTS_UNREADABLE} ("Test results can't be read: add Test Management (Read) to the token"), since syncs
     * then store failed builds without their failed tests (change tfs-build-attribution-and-pr-cleanup, task 2.5).
     * Any other answer adds nothing: the probe is about the scope only.
     */
    @Override
    public Future<JsonObject> testConnection(LiveContext ctx)
    {
        return get(ctx, "/_apis/connectionData", null).compose(connection ->
        {
            int status = connection.getInteger("status");

            if (status != 200)
            {
                return Future.succeededFuture(result(false, status, null, null, new JsonArray(),
                        connectionHint(status)));
            }

            JsonObject data = connection.getValue("body") instanceof JsonObject b ? b : new JsonObject();

            JsonObject account = account(data.getJsonObject("authenticatedUser", new JsonObject()));

            String server = serverVersion(data);

            return get(ctx, project(ctx) + "/_apis/git/repositories", null).map(repos ->
            {
                int repoStatus = repos.getInteger("status");

                if (repoStatus != 200)
                {
                    return result(false, repoStatus, account, server, new JsonArray(),
                            repositoriesHint(repoStatus, ctx.config().getString("project")));
                }

                JsonObject body = repos.getValue("body") instanceof JsonObject b ? b : new JsonObject();

                return result(true, 200, account, server, repositories(body), null);
            }).compose(result -> !result.getBoolean("ok") ? Future.succeededFuture(result)
                    : get(ctx, project(ctx) + "/_apis/test/runs", Map.of("$top", "1")).map(runs ->
                    {
                        int runsStatus = runs.getInteger("status");

                        if (runsStatus == 401 || runsStatus == 403)
                        {
                            result.getJsonArray("warnings").add(new JsonObject()
                                    .put("code", TESTS_UNREADABLE)
                                    .put("message", TESTS_UNREADABLE_MESSAGE));
                        }

                        return result;
                    }));
        });
    }

    /** {@code {id, displayName, login}} of {@code connectionData.authenticatedUser}. */
    static JsonObject account(JsonObject user)
    {
        JsonObject login = user.getJsonObject("properties", new JsonObject()).getJsonObject("Account", new JsonObject());

        return new JsonObject()
                .put("id", user.getString("id"))
                .put("displayName", user.getString("providerDisplayName"))
                .put("login", login.getString("$value"));
    }

    /**
     * What the connection data says of the server. Its body names no product build, only the deployment type,
     * so this is the deployment and the REST version the server answered.
     */
    static String serverVersion(JsonObject data)
    {
        String product = "onPremises".equalsIgnoreCase(data.getString("deploymentType", ""))
                ? "Azure DevOps Server (on-premises)"
                : "Azure DevOps";

        return product + ", REST API " + API_VERSION;
    }

    /** The repositories' names, in the server's order. */
    static JsonArray repositories(JsonObject body)
    {
        JsonArray names = new JsonArray();

        for (Object o : body.getJsonArray("value", new JsonArray()))
        {
            if (o instanceof JsonObject repo && repo.getString("name") != null)
            {
                names.add(repo.getString("name"));
            }
        }

        return names;
    }

    private static JsonObject result(boolean ok, int status, JsonObject account, String server, JsonArray repositories,
                                     String hint)
    {
        String note = "TFS reports no token scopes. The token needs Code, Build, Identity, Project and Team, and "
                + "Test Management (Read).";

        return new JsonObject()
                .put("ok", ok)
                .put("status", status)
                .put("account", account)
                .put("serverVersion", server)
                .put("repositories", repositories)
                .put("scopes", new JsonArray())
                .put("scopeNote", server == null ? note : server + ". " + note)
                .put("fields", repositories.isEmpty()
                        ? new JsonObject()
                        : new JsonObject().put("repositories", repositories.copy()))
                .putNull("expiresAt")
                .put("hint", hint)
                .put("warnings", new JsonArray());
    }

    static String connectionHint(int status)
    {
        return switch (status)
        {
            case 401 -> "401 Unauthorized: the token is wrong, expired or revoked.";
            case 203 -> "203: the server answered with a sign-in page instead of data. Check the token.";
            case 403 -> "403 Forbidden: the token can't read this collection.";
            case 404 -> "404 Not found: check the collection URL, including its path such as /tfs/DefaultCollection.";
            default -> status + " from TFS: try again later.";
        };
    }

    static String repositoriesHint(int status, String project)
    {
        String code = "The token needs Code (Read) to list the repositories.";

        return switch (status)
        {
            case 404 -> "The repositories call answered 404: check the project name '" + project + "'. " + code;
            default -> "The repositories call answered " + status + ". " + code;
        };
    }

    // ------------------------------------------------------------------ accounts

    /**
     * Records the run's people in {@code external_accounts} (design decision 2), one call per account:
     * <ul>
     *   <li>each identity ({@code GET _apis/identities} answers, or PR identity references) as a {@code tfs}
     *       account: GUID, {@code uniqueName}, {@code Mail}; groups are skipped</li>
     *   <li>each commit author e-mail as a {@code tfs-git} account; merge-only authors are skipped</li>
     * </ul>
     * A new account takes the person whose work e-mail matches its e-mail; one that matches nobody stays unmatched
     * and is listed for an Admin to link. Calls run one after another, so a run never floods the pool.
     *
     * @return the account rows, identities first
     */
    static Future<JsonArray> resolveAccounts(ExternalAccountService accounts, JsonArray identities, JsonArray commits)
    {
        JsonArray rows = new JsonArray();

        Future<Void> chain = Future.succeededFuture();

        for (JsonObject account : TfsMapper.identityAccounts(identities))
        {
            chain = chain.compose(v -> accounts.resolve(TOOL, account).map(row ->
            {
                rows.add(row);

                return null;
            }));
        }

        for (JsonObject account : TfsMapper.gitAccounts(commits))
        {
            chain = chain.compose(v -> accounts.resolve(TfsMapper.GIT_TOOL, account).map(row ->
            {
                rows.add(row);

                return null;
            }));
        }

        return chain.map(v -> rows);
    }

    /** The on-demand question of the commits between two commits of one repository (task 4.3). */
    static final String COMMIT_RANGE = "commitRange";

    /** Most commits a commit range lists; {@code truncated} marks more. */
    static final int COMMIT_RANGE_MAX = 100;

    private static final Pattern REPOSITORY_ID = Pattern.compile("[A-Za-z0-9-]{1,64}");

    private static final Pattern COMMIT_ID = Pattern.compile("[0-9a-fA-F]{7,40}");

    /**
     * {@value #COMMIT_RANGE} {@code {repositoryId, fromCommit, toCommit}} (change tfs-build-attribution-and-pr-cleanup,
     * task 4.3, design.md decision 5): the commits reachable from {@code toCommit} and not from {@code fromCommit}, as
     * {@code {commits: [{commitId, message, date}], truncated}}, newest first, at most {@value #COMMIT_RANGE_MAX}. The
     * message is its first line. No author is returned: a red nightly run's range is context, never attribution. Read
     * with {@code git/commits} (no preview API), one GET.
     */
    @Override
    public Future<JsonObject> query(LiveContext ctx, String name, JsonObject params)
    {
        if (!COMMIT_RANGE.equals(name))
        {
            return LiveConnector.super.query(ctx, name, params);
        }

        String repo = params.getString("repositoryId", "");

        String from = params.getString("fromCommit", "");

        String to = params.getString("toCommit", "");

        if (!REPOSITORY_ID.matcher(repo).matches() || !COMMIT_ID.matcher(from).matches() || !COMMIT_ID.matcher(to).matches())
        {
            return Future.failedFuture(new IllegalArgumentException("commitRange needs a repository id and two commit ids"));
        }

        Map<String, String> query = new LinkedHashMap<>();

        query.put("searchCriteria.itemVersion.version", to);
        query.put("searchCriteria.itemVersion.versionType", "commit");
        query.put("searchCriteria.compareVersion.version", from);
        query.put("searchCriteria.compareVersion.versionType", "commit");
        query.put("searchCriteria.$top", String.valueOf(COMMIT_RANGE_MAX + 1));

        return get(ctx, project(ctx) + "/_apis/git/repositories/" + encode(repo) + "/commits", query).compose(res ->
        {
            if (res.getInteger("status") != 200 || !(res.getValue("body") instanceof JsonObject body))
            {
                return Future.failedFuture(LiveHttpException.status(res.getInteger("status"), res.getString("reason")));
            }

            JsonArray value = body.getJsonArray("value", new JsonArray());

            JsonArray commits = new JsonArray();

            for (int i = 0; i < Math.min(value.size(), COMMIT_RANGE_MAX); i++)
            {
                JsonObject commit = value.getJsonObject(i);

                String comment = commit.getString("comment", "");

                int eol = comment.indexOf('\n');

                String first = (eol < 0 ? comment : comment.substring(0, eol)).strip();

                commits.add(new JsonObject()
                        .put("commitId", commit.getString("commitId"))
                        .put("message", first.length() > 200 ? first.substring(0, 200) : first)
                        .put("date", commit.getJsonObject("committer", new JsonObject()).getString("date")));
            }

            return Future.succeededFuture(new JsonObject().put("commits", commits).put("truncated", value.size() > COMMIT_RANGE_MAX));
        });
    }

    /**
     * Pull requests with their reviews, comments and size, then commit days, then accounts ({@link TfsReader}, task
     * 5.1): one page per PR, oldest first, each with its creation date as the page cursor, then one commit-days page.
     * Resolves to {@code {cursor, pullRequests, accounts}}; the cursor is the latest PR creation or close seen.
     */
    @Override
    public Future<JsonObject> fetchPages(LiveContext ctx, String since, Function<JsonObject, Future<Void>> sink)
    {
        io.vertx.core.Context context = Vertx.currentContext();

        if (context == null)
        {
            return Future.failedFuture(new IllegalStateException("TFS reads run on a Vert.x context"));
        }

        return new TfsReader(ctx, context.owner(), pauseMs, clock, fullReadDays).read(since, sink);
    }
}
