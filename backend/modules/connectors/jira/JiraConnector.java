package com.pulse.modules.connectors.jira;

import com.pulse.platform.live.BaseUrls;
import com.pulse.platform.live.LiveConnector;
import com.pulse.platform.live.LiveContext;
import com.pulse.platform.live.LiveHttpException;
import com.pulse.platform.live.WebhookCapable;
import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The live, read-only Jira Server / Data Center connector, REST API v2 (task 26.2, change
 * pulse-v2-live-connectors design.md decision 6). Tile id and row source are both {@code jira}, so the
 * read views of V290 and V292 match its accounts.
 *
 * <ul>
 *   <li><b>Auth.</b> Basic {@code base64(username:password)} by default, or Bearer with a Data Center
 *       personal access token.</li>
 *   <li><b>Origin.</b> Exactly the base URL's scheme, host and port (and its context path).</li>
 *   <li><b>Test connection.</b> {@code /rest/api/2/myself}, then {@code /rest/api/2/field} for the story
 *       points and sprint field proposals; ok only when both answer 200.</li>
 *   <li><b>Fetch.</b> {@code /rest/api/2/search} by project and {@code updated}, 100 per page with the
 *       changelog, until {@code startAt + issues >= total}. Each page becomes one batch of sprints,
 *       issues and issue events. The cursor is the greatest {@code updated} seen; the next run asks
 *       from one minute before it (JQL has minute precision) and the upsert absorbs the repeats.</li>
 *   <li><b>Webhooks.</b> {@link WebhookCapable}: an authentic Jira webhook delivery only names its event
 *       (change jira-scheduled-sync-and-webhooks decision 3); the sync it requests reads Jira as above, so
 *       nothing here maps the payload.</li>
 * </ul>
 */
public class JiraConnector implements LiveConnector, WebhookCapable
{
    public static final String TOOL = "jira";

    static final String BASIC = "basic";

    static final String BEARER = "bearer";

    /**
     * Issues per search page. 50, not Jira's maximum of 100: a 100-issue page with its changelogs took
     * 6-17 s on the internal Jira Server, at the edge of {@code GuardedHttp}'s 15 s read timeout, and a
     * full read failed with {@code timeout} after 13 minutes. Jira builds the same issues either way.
     */
    static final int PAGE_SIZE = 50;

    /**
     * Pause before each next page, so twice the pages do not mean twice the request rate on the Jira
     * server. Pages are already read one at a time, each only after the previous one is stored.
     */
    static final long PAGE_PAUSE_MS = 1_500;

    static final String UNAUTHORIZED_HINT = "401 Unauthorized, check the username and password or token.";

    private static final Logger log = LoggerFactory.getLogger(JiraConnector.class);

    private static final Pattern PROJECT_KEY = Pattern.compile("[A-Z][A-Z0-9_]{0,49}");

    private static final List<String> STORY_POINT_NAMES = List.of("story points", "story point estimate");

    private static final String SPRINT_SCHEMA = "com.pyxis.greenhopper.jira:gh-sprint";

    /** Datetime custom field names (lower case) and the Start/End config field each is proposed for. */
    private static final Map<String, String> TIME_FIELD_NAMES = Map.of(
            "start time (dev)", "devStartField",
            "end time (dev)", "devEndField",
            "start time (qa)", "qaStartField",
            "end time (qa)", "qaEndField");

    /** The custom field name (lower case) proposed for the Target end deadline, a date or datetime. */
    private static final String TARGET_END_NAME = "target end";

    /** Config fields holding custom field ids that are added to {@code fields=}. */
    private static final List<String> CONFIGURED_FIELDS = List.of("storyPointsField", "sprintField", "devStartField",
            "devEndField", "qaStartField", "qaEndField", "targetEndField");

    /** Issue fields the mapping reads; the configured custom fields are added. */
    private static final List<String> FIELDS = List.of("summary", "issuetype", "status", "assignee", "creator",
            "reporter", "created", "updated", "duedate", "resolutiondate", "timeoriginalestimate", "timeestimate",
            "timespent", "description", "comment", "worklog");

    private final long pauseMs;

    /**
     * Overrides {@link #PAGE_PAUSE_MS} in milliseconds, for scripts/replay.sh: a local replay of recorded
     * Jira answers needs no pause. Unset or invalid: the default.
     */
    static final String PAGE_PAUSE_ENV = "PULSE_JIRA_PAGE_PAUSE_MS";

    public JiraConnector()
    {
        this(pauseFrom(System.getenv(PAGE_PAUSE_ENV)));
    }

    /** The page pause from {@link #PAGE_PAUSE_ENV}: a whole number of ms at or above 0, else the default. */
    static long pauseFrom(String raw)
    {
        try
        {
            long ms = raw == null ? PAGE_PAUSE_MS : Long.parseLong(raw.strip());

            return ms >= 0 ? ms : PAGE_PAUSE_MS;
        }
        catch (NumberFormatException e)
        {
            return PAGE_PAUSE_MS;
        }
    }

    /** With another pause between pages; tests pass 0. */
    JiraConnector(long pauseMs)
    {
        this.pauseMs = pauseMs;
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

    /**
     * 2: issues carry their deadline from the Start/End fields (jira-open-issue-flags decision 1) and
     * {@code waiting} from the Waiting statuses. 3: issues carry Jira's own {@code status_name}. 4: a waiting
     * issue has no End Time (Dev) deadline, and Blocked is a default Waiting status. Rows of an older version
     * are re-mapped on the next (full) sync. 5: a Done issue without Jira's Resolution date is resolved at
     * its last status change into its current status. 6: work intervals carry their End field as
     * {@code deadline_at} (V299), so On-time delivery knows an issue resolved before its End had one. 7: custom-field
     * changelog items carry their field id from the field catalogue (V291, jira-hygiene-and-slippage decision 1).
     * 8: an assignee changelog item's Jira Server user key ({@code JIRAUSER10113}) is read as the username, so
     * take-overs and the work intervals it credits match the linked person ({@link JiraMapper#withUserNames}).
     * 9: a user key whose user comes on a later page (or on none) is asked of Jira by key, instead of
     * staying a key that matches nobody and shows up as a second, email-less account.
     */
    static final int MAPPING_VERSION = 9;

    @Override
    public int mappingVersion()
    {
        return MAPPING_VERSION;
    }

    // ------------------------------------------------------------------ form

    @Override
    public JsonObject configSchema()
    {
        JsonObject basicOnly = new JsonObject().put("field", "authMode").put("value", BASIC);

        return new JsonObject().put("fields", new JsonArray()
                .add(field("baseUrl", "Base URL", "url", true,
                        "Your Jira Server address, e.g. http://172.16.10.6:8080. Use https where you can: over http the "
                                + "password travels unencrypted."))
                .add(field("authMode", "Authentication", "choice", true,
                        "Basic: username and password. Bearer: a Jira Data Center personal access token.")
                        .put("options", new JsonArray()
                                .add(new JsonObject().put("value", BASIC).put("label", "Username and password"))
                                .add(new JsonObject().put("value", BEARER).put("label", "Personal access token")))
                        .put("default", BASIC))
                .add(field("username", "Username", "text", false, "The read-only Jira user Pulse signs in as.")
                        .put("dependsOn", basicOnly))
                .add(field("projectKeys", "Project keys", "list", true, "Only issues of these projects are read, e.g. PUL, OPS.")
                        .put("pattern", PROJECT_KEY.pattern()))
                .add(field("storyPointsField", "Story points field", "text", false,
                        "Proposed by Test connection, e.g. customfield_10106. Empty: story points are not read.")
                        .put("pattern", "customfield_[0-9]+"))
                .add(field("sprintField", "Sprint field", "text", false,
                        "Proposed by Test connection, e.g. customfield_10108. Empty: sprints are not read.")
                        .put("pattern", "customfield_[0-9]+"))
                .add(timeField("devStartField", "Start Time (Dev) field"))
                .add(timeField("devEndField", "End Time (Dev) field"))
                .add(timeField("qaStartField", "Start Time (QA) field"))
                .add(timeField("qaEndField", "End Time (QA) field"))
                .add(field("targetEndField", "Target end field", "text", false,
                        "Proposed by Test connection. An issue's due date is Jira's Due date, else this field, else the "
                                + "End Time of its phase (QA once Start Time (QA) is set, else Dev). Empty: not read.")
                        .put("pattern", "customfield_[0-9]+"))
                .add(field("waitingStatuses", "Waiting statuses", "list", false,
                        "Jira statuses where the next step is someone else's, e.g. In QA, Blocked. An issue in one is "
                                + "never flagged Stale or Not started, and its End Time (Dev) is not its deadline. Empty: " + String.join(", ", JiraMapper.DEFAULT_WAITING_STATUSES) + ".")
                        .put("default", new JsonArray(JiraMapper.DEFAULT_WAITING_STATUSES)))
                .add(field("expiresOn", "Password or token expires on", "date", false,
                        "Optional. Jira does not report it; Pulse reminds you before this date."))
                .add(field("ignoreBotEdits", "Ignore edits by bots and non-assignees", "boolean", false,
                        "Last activity then comes from the assignee's own changes, not Jira's updated time.")
                        .put("default", true)));
    }

    /** An optional Start/End datetime field id; when either id of a pair is empty, that pair is off. */
    private static JsonObject timeField(String name, String label)
    {
        return field(name, label, "text", false,
                "Proposed by Test connection. Used for hours on issues without Jira time tracking; leave empty to "
                        + "turn this Dev or QA pair off.")
                .put("pattern", "customfield_[0-9]+");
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
                .put("label", "Password / Token")
                .put("help", "Basic: the Jira user's password. Bearer: a personal access token (Profile → Personal "
                        + "Access Tokens). Use a read-only user; Pulse only reads.")
                .put("authModes", new JsonArray().add(BASIC).add(BEARER));
    }

    @Override
    public JsonArray allowedOrigins(JsonObject config)
    {
        return new JsonArray().add(BaseUrls.origin(config.getString("baseUrl")));
    }

    @Override
    public JsonArray requiredScopes()
    {
        return new JsonArray();
    }

    // ------------------------------------------------------------------ requests

    /** The request headers: Basic or Bearer authorization and JSON. */
    static JsonObject headers(LiveContext ctx)
    {
        JsonObject config = ctx.config();

        String authorization = BEARER.equals(config.getString("authMode"))
                ? "Bearer " + ctx.secret()
                : "Basic " + Base64.getEncoder().encodeToString(
                        (config.getString("username", "") + ":" + ctx.secret()).getBytes(StandardCharsets.UTF_8));

        return new JsonObject().put("Authorization", authorization).put("Accept", "application/json");
    }

    private static String base(LiveContext ctx)
    {
        return BaseUrls.normalize(ctx.config().getString("baseUrl"));
    }

    private static String encode(String value)
    {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    // ------------------------------------------------------------------ test connection

    @Override
    public Future<JsonObject> testConnection(LiveContext ctx)
    {
        String base = base(ctx);

        JsonObject headers = headers(ctx);

        String expires = ctx.config().getString("expiresOn");

        return ctx.http().get(base + "/rest/api/2/myself", headers).compose(myself ->
        {
            int status = myself.getInteger("status");

            if (status != 200)
            {
                return Future.succeededFuture(result(false, status, null, new JsonObject(), expires, hint(status)));
            }

            JsonObject user = myself.getValue("body") instanceof JsonObject b ? b : new JsonObject();

            JsonObject account = new JsonObject()
                    .put("username", user.getString("name"))
                    .put("displayName", user.getString("displayName"))
                    .put("email", user.getString("emailAddress"));

            return ctx.http().get(base + "/rest/api/2/field", headers).map(fields ->
            {
                int fieldStatus = fields.getInteger("status");

                JsonArray all = fields.getValue("body") instanceof JsonArray a ? a : new JsonArray();

                return result(fieldStatus == 200, fieldStatus, account, proposals(all), expires, hint(fieldStatus));
            });
        });
    }

    private static JsonObject result(boolean ok, int status, JsonObject account, JsonObject fields, String expires, String hint)
    {
        return new JsonObject()
                .put("ok", ok)
                .put("status", status)
                .put("account", account)
                .put("scopes", new JsonArray())
                .put("scopeNote", "Jira Server reports no scopes: use a read-only user.")
                .put("fields", fields)
                .put("expiresAt", expires)
                .put("hint", hint);
    }

    private static String hint(int status)
    {
        return switch (status)
        {
            case 200 -> null;
            case 401 -> UNAUTHORIZED_HINT;
            case 403 -> "403 Forbidden: the user can't use the REST API (CAPTCHA after failed logins, or no access).";
            case 404 -> "404 Not found: check the base URL and its context path.";
            default -> status + " from Jira: try again later.";
        };
    }

    /**
     * Field proposals keyed by config field: {@code {storyPointsField: [{id, name}], sprintField: [{id, name}]}},
     * the Dev and QA Start/End fields and {@code targetEndField}, best candidate first.
     */
    static JsonObject proposals(JsonArray fields)
    {
        JsonArray storyPoints = new JsonArray();

        JsonArray sprint = new JsonArray();

        Map<String, JsonArray> times = new LinkedHashMap<>();

        JsonArray targetEnd = new JsonArray();

        for (Object item : fields)
        {
            if (!(item instanceof JsonObject field) || !Boolean.TRUE.equals(field.getBoolean("custom", true)))
            {
                continue;
            }

            String name = field.getString("name", "");

            String custom = field.getJsonObject("schema", new JsonObject()).getString("custom", "");

            JsonObject proposal = new JsonObject().put("id", field.getString("id")).put("name", name);

            if (STORY_POINT_NAMES.contains(name.toLowerCase(Locale.ROOT)))
            {
                storyPoints.add(proposal);
            }

            if (SPRINT_SCHEMA.equals(custom))
            {
                sprint.add(proposal);
            }

            String type = field.getJsonObject("schema", new JsonObject()).getString("type", "");

            String time = TIME_FIELD_NAMES.get(name.toLowerCase(Locale.ROOT));

            if ("datetime".equals(type) && time != null)
            {
                times.computeIfAbsent(time, k -> new JsonArray()).add(proposal);
            }

            if (("date".equals(type) || "datetime".equals(type)) && TARGET_END_NAME.equals(name.strip().toLowerCase(Locale.ROOT)))
            {
                targetEnd.add(proposal);
            }
        }

        JsonObject out = new JsonObject().put("storyPointsField", storyPoints).put("sprintField", sprint)
                .put("targetEndField", targetEnd);

        for (String name : TIME_FIELD_NAMES.values())
        {
            out.put(name, times.getOrDefault(name, new JsonArray()));
        }

        return out;
    }

    // ------------------------------------------------------------------ fetch

    /** The issue search JQL: the configured projects, updated since one minute before the cursor. */
    static String jql(JsonObject config, String since)
    {
        StringBuilder projects = new StringBuilder();

        for (Object key : config.getJsonArray("projectKeys", new JsonArray()))
        {
            String text = String.valueOf(key).strip().toUpperCase(Locale.ROOT);

            if (!PROJECT_KEY.matcher(text).matches())
            {
                throw new IllegalArgumentException("Invalid project key: " + text);
            }

            projects.append(projects.isEmpty() ? "" : ", ").append('"').append(text).append('"');
        }

        if (projects.isEmpty())
        {
            throw new IllegalArgumentException("No project keys configured");
        }

        String scope = "project in (" + projects + ")";

        return (since == null ? scope : scope + " AND updated >= \"" + JiraMapper.jqlSince(since) + "\"") + " ORDER BY updated ASC";
    }

    private static String fieldList(JsonObject config)
    {
        StringBuilder out = new StringBuilder(String.join(",", FIELDS));

        for (String name : CONFIGURED_FIELDS)
        {
            String id = config.getString(name);

            if (id != null && !id.isBlank())
            {
                out.append(',').append(id.strip());
            }
        }

        return out.toString();
    }

    @Override
    public Future<JsonObject> fetchPages(LiveContext ctx, String since, Function<JsonObject, Future<Void>> sink)
    {
        JsonObject config = ctx.config();

        String query;

        try
        {
            query = "/rest/api/2/search?jql=" + encode(jql(config, since)) + "&maxResults=" + PAGE_SIZE
                    + "&expand=changelog&fields=" + encode(fieldList(config));
        }
        catch (RuntimeException e)
        {
            return Future.failedFuture(LiveHttpException.failed(LiveHttpException.BAD_PAYLOAD, e.getMessage()));
        }

        return page(ctx, base(ctx) + query, headers(ctx), 0, since, new AtomicInteger(), new AtomicReference<>(), new LinkedHashMap<>(),
                sink);
    }

    /**
     * One search page, then the next. Resolves to {@code {cursor, truncatedWorklogs}}: the number of issues
     * whose worklogs the search answer did not embed in full (jira-derived-hours decision 2).
     */
    private Future<JsonObject> page(LiveContext ctx, String url, JsonObject headers, int startAt, String cursor,
                                    AtomicInteger truncated, AtomicReference<JsonObject> fieldIds,
                                    Map<String, String> userNames, Function<JsonObject, Future<Void>> sink)
    {
        return ctx.http().getOk(url + "&startAt=" + startAt, headers).compose(res ->
        {
            JsonObject body = res.getValue("body") instanceof JsonObject b ? b : null;

            JsonArray issues = body == null ? null : body.getJsonArray("issues");

            if (issues == null)
            {
                return Future.failedFuture(LiveHttpException.failed(LiveHttpException.BAD_PAYLOAD,
                        "The search answer has no issues array"));
            }

            int total = body.getInteger("total", 0);

            String latest = cursor;

            for (Object item : issues)
            {
                JsonObject issueFields = ((JsonObject) item).getJsonObject("fields", new JsonObject());

                if (JiraMapper.truncatedWorklogs(issueFields))
                {
                    truncated.incrementAndGet();
                }

                String updated = JiraMapper.iso(issueFields.getString("updated"));

                if (updated != null && (latest == null || OffsetDateTime.parse(updated).isAfter(OffsetDateTime.parse(latest))))
                {
                    latest = updated;
                }
            }

            String next = latest;

            int nextStart = startAt + issues.size();

            boolean more = !issues.isEmpty() && nextStart < total;

            // Jira Server's changelog names reassigned users by their key (JIRAUSER10113), every other place
            // by username: the keys become usernames first, so accounts, events and intervals all match people.
            // A key no user object of the sync has shown yet is asked of Jira, whatever page the user comes on.
            JiraMapper.rememberUserKeys(issues, userNames);

            Future<Void> written = issues.isEmpty()
                    ? Future.succeededFuture()
                    : lookUpUserKeys(ctx, headers, JiraMapper.unresolvedUserKeys(issues, userNames), userNames)
                            .compose(k -> customFieldIds(ctx, headers, fieldIds))
                            .compose(ids ->
                            {
                                JsonArray named = JiraMapper.withUserNames(issues, userNames);

                                return resolveAccounts(ctx, named).compose(v -> sink.apply(batch(ctx.config(), base(ctx), named, ids)));
                            });

            return written.compose(v -> more
                    ? pause().compose(p -> page(ctx, url, headers, nextStart, next, truncated, fieldIds, userNames, sink))
                    : Future.succeededFuture(new JsonObject().put("cursor", next).put("truncatedWorklogs", truncated.get())));
        });
    }

    /**
     * The custom-field ids of the field catalogue by name ({@link JiraMapper#customFieldIds}), read once per run
     * and kept in {@code memo}: after the first search page, so the run still starts with the search. A
     * catalogue that can't be read gives no ids (jira-hygiene-and-slippage decision 1); the run goes on.
     */
    private static Future<JsonObject> customFieldIds(LiveContext ctx, JsonObject headers, AtomicReference<JsonObject> memo)
    {
        if (memo.get() != null)
        {
            return Future.succeededFuture(memo.get());
        }

        return ctx.http().get(base(ctx) + "/rest/api/2/field", headers)
                .map(res ->
                {
                    int status = res.getInteger("status", 0);

                    if (status == 200 && res.getValue("body") instanceof JsonArray all)
                    {
                        return JiraMapper.customFieldIds(all);
                    }

                    log.warn("Jira field catalogue answered {}: changelog items are stored without field ids", status);

                    return new JsonObject();
                })
                .recover(e ->
                {
                    log.warn("Jira field catalogue failed ({}): changelog items are stored without field ids", e.getMessage());

                    return Future.succeededFuture(new JsonObject());
                })
                .onSuccess(memo::set);
    }

    /**
     * Asks Jira for each user key ({@code GET /rest/api/2/user?key=}) one after another and adds
     * {@code key -> username} to {@code known}. A key Jira does not answer for (a deleted user, a refused or
     * failed call) is kept as its own value, so the run asks only once and the changelog keeps the key.
     */
    private static Future<Void> lookUpUserKeys(LiveContext ctx, JsonObject headers, Set<String> keys, Map<String, String> known)
    {
        Future<Void> chain = Future.succeededFuture();

        for (String key : keys)
        {
            chain = chain.compose(v -> ctx.http().get(base(ctx) + "/rest/api/2/user?key=" + encode(key), headers)
                    .map(res ->
                    {
                        String name = res.getInteger("status", 0) == 200 && res.getValue("body") instanceof JsonObject user
                                ? user.getString("name") : null;

                        if (name == null || name.isBlank())
                        {
                            log.warn("Jira user key {} answered {}: its assignee changes keep the key", key, res.getInteger("status", 0));
                        }

                        known.put(key, name == null || name.isBlank() ? key : name);

                        return (Void) null;
                    })
                    .recover(e ->
                    {
                        log.warn("Jira user key {} failed ({}): its assignee changes keep the key", key, e.getMessage());

                        known.put(key, key);

                        return Future.succeededFuture();
                    }));
        }

        return chain;
    }

    /** Waits {@link #pauseMs} on the current Vert.x context's timer; never blocks the event loop. */
    private Future<Void> pause()
    {
        Context context = Vertx.currentContext();

        if (pauseMs <= 0 || context == null)
        {
            return Future.succeededFuture();
        }

        return Future.future(done -> context.owner().setTimer(pauseMs, id -> done.complete()));
    }

    /** Records every user of the page once in external_accounts (assignees, changelog and comment authors). */
    private static Future<Void> resolveAccounts(LiveContext ctx, JsonArray issues)
    {
        Map<String, JsonObject> users = new LinkedHashMap<>();

        for (Object item : issues)
        {
            for (Object user : JiraMapper.users((JsonObject) item))
            {
                JsonObject account = JiraMapper.account((JsonObject) user);

                if (account != null)
                {
                    users.merge(account.getString("accountId"), account,
                            (a, b) -> a.getString("email") != null ? a : b);
                }
            }
        }

        Future<Void> chain = Future.succeededFuture();

        for (JsonObject account : users.values())
        {
            chain = chain.compose(v -> ctx.accounts().resolve(TOOL, account).mapEmpty());
        }

        return chain;
    }

    /**
     * One normalized batch, parents first: the dated sprints, the issues, their events, worklogs and
     * Start/End work intervals.
     */
    static JsonObject batch(JsonObject config, String baseUrl, JsonArray issues)
    {
        return batch(config, baseUrl, issues, new JsonObject());
    }

    /**
     * {@link #batch(JsonObject, String, JsonArray)} with the custom-field ids by name of the field catalogue, which
     * changelog items carry as {@code field_id}.
     */
    static JsonObject batch(JsonObject config, String baseUrl, JsonArray issues, JsonObject fieldIds)
    {
        String sprintField = config.getString("sprintField");

        boolean ignoreBotEdits = config.getBoolean("ignoreBotEdits", true);

        Map<String, JsonObject> sprints = new LinkedHashMap<>();

        JsonArray issueRecords = new JsonArray();

        JsonArray events = new JsonArray();

        JsonArray worklogs = new JsonArray();

        JsonArray intervals = new JsonArray();

        for (Object item : issues)
        {
            JsonObject hit = (JsonObject) item;

            JsonArray issueSprints = JiraMapper.sprints(hit.getJsonObject("fields", new JsonObject()), sprintField);

            JsonObject current = null;

            for (Object s : issueSprints)
            {
                JsonObject record = JiraMapper.sprintRecord((JsonObject) s);

                if (record != null)
                {
                    sprints.putIfAbsent(record.getString("external_id"), record);
                }

                current = record;
            }

            issueRecords.add(JiraMapper.issue(hit, baseUrl, config, current, issueSprints.size()));

            events.addAll(JiraMapper.events(hit, ignoreBotEdits, fieldIds));

            worklogs.addAll(JiraMapper.worklogs(hit));

            intervals.addAll(JiraMapper.intervals(hit, config));
        }

        JsonArray entities = new JsonArray();

        if (!sprints.isEmpty())
        {
            entities.add(new JsonObject().put("entity", "sprints").put("records", new JsonArray(List.copyOf(sprints.values()))));
        }

        entities.add(new JsonObject().put("entity", "issues").put("records", issueRecords));
        entities.add(new JsonObject().put("entity", "issue_events").put("records", events));

        if (!worklogs.isEmpty())
        {
            entities.add(new JsonObject().put("entity", "worklogs").put("records", worklogs));
        }

        if (!intervals.isEmpty())
        {
            entities.add(new JsonObject().put("entity", "issue_work_intervals").put("records", intervals));
        }

        return new JsonObject().put("source", TOOL).put("entities", entities);
    }

    // ------------------------------------------------------------------ webhooks

    /** The header Jira sends the delivery id in, when it sends one (lower case, as the platform passes headers). */
    static final String WEBHOOK_ID_HEADER = "x-atlassian-webhook-identifier";

    /** The header that carries {@code sha256=<hex HMAC>} of the body when a secret is set in Jira. */
    static final String SIGNATURE_HEADER = "X-Hub-Signature";

    /**
     * {@code {eventId, type}} of an authentic Jira webhook delivery (change jira-scheduled-sync-and-webhooks
     * decision 3). The id is the {@value #WEBHOOK_ID_HEADER} header when Jira sends one; otherwise the hex
     * SHA-256 of {@code webhookEvent|timestamp|issue.id|changelog.id|worklog.id|comment.id}, an absent part
     * being empty, since Jira Server does not always send the header. A retried delivery carries the same
     * parts, so it gets the same id; two changes differ in one of them. The type is {@code webhookEvent}.
     * A body that is not a JSON object with a {@code webhookEvent} is not a Jira event and is refused.
     * Pure: no I/O, and nothing of the body is logged.
     */
    @Override
    public JsonObject webhookEvent(JsonObject headers, Buffer body)
    {
        JsonObject event = new JsonObject(body);

        String type = event.getValue("webhookEvent") instanceof String s && !s.isBlank() ? s.strip() : null;

        if (type == null)
        {
            throw new IllegalArgumentException("Not a Jira webhook event: no webhookEvent");
        }

        String header = headers == null ? null : headers.getString(WEBHOOK_ID_HEADER);

        String eventId = header != null && !header.isBlank()
                ? header.strip()
                : sha256(String.join("|", type, part(event.getValue("timestamp")), id(event, "issue"),
                        id(event, "changelog"), id(event, "worklog"), id(event, "comment")));

        return new JsonObject().put("eventId", eventId).put("type", type);
    }

    @Override
    public String signatureHeader()
    {
        return SIGNATURE_HEADER;
    }

    /** The {@code id} of the payload's {@code name} object, or empty when the delivery has none. */
    private static String id(JsonObject event, String name)
    {
        return event.getValue(name) instanceof JsonObject object ? part(object.getValue("id")) : "";
    }

    private static String part(Object value)
    {
        return value == null ? "" : String.valueOf(value);
    }

    private static String sha256(String text)
    {
        try
        {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        }
        catch (NoSuchAlgorithmException e)
        {
            throw new IllegalStateException(e);
        }
    }
}
