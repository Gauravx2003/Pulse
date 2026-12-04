package com.pulse.modules.connectors.jira;

import com.pulse.calc.work.Workload;
import com.pulse.calc.work.WorkloadFormulas;
import com.pulse.platform.accounts.InMemoryExternalAccountService;
import com.pulse.platform.http.ApiException;
import com.pulse.platform.live.BaseUrls;
import com.pulse.platform.live.GuardedHttp;
import com.pulse.platform.live.LiveConfig;
import com.pulse.platform.live.LiveContext;
import com.pulse.platform.live.WebhookCapable;
import com.pulse.platform.live.testkit.LiveMockServer;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static com.pulse.modules.connectors.jira.JiraConnectorContractTest.SECRET;
import static com.pulse.modules.connectors.jira.JiraConnectorContractTest.USERNAME;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Task 26.2: the Jira-specific Verify points beyond the shared contract test (auth headers, incremental
 * JQL, hidden-email assignee, bot edits, unknown story points field, refused base URLs) and the mapping
 * onto Pulse's rows, against {@code live-fixtures/jira/}.
 */
class JiraConnectorTest
{
    private static Vertx vertx;

    private static LiveMockServer mock;

    private InMemoryExternalAccountService accounts;

    @BeforeAll
    static void start() throws Exception
    {
        vertx = Vertx.vertx();

        mock = await(LiveMockServer.start(vertx, "jira"));
    }

    @AfterAll
    static void stop() throws Exception
    {
        mock.close();

        await(vertx.close());
    }

    @BeforeEach
    void reset()
    {
        mock.reset();

        accounts = new InMemoryExternalAccountService();

        accounts.person(UUID.randomUUID(), "Dev User 1", "dev.user1@example.com");
        accounts.person(UUID.randomUUID(), "Dev User 3", "dev.user3@example.com");
    }

    private static <T> T await(Future<T> future) throws Exception
    {
        return future.toCompletionStage().toCompletableFuture().get(30, TimeUnit.SECONDS);
    }

    private LiveContext context(JsonObject config, String secret)
    {
        JiraConnector connector = new JiraConnector();

        GuardedHttp http = new GuardedHttp(vertx, connector.tool(), connector.allowedOrigins(config), new JsonObject(),
                InetAddress::getAllByName);

        return LiveContext.of(connector.tool(), config, secret, http, accounts);
    }

    private static JsonObject config()
    {
        return JiraConnectorContractTest.config(mock.baseUrl(), JiraConnector.BASIC);
    }

    /** A full read into entity -> external_id -> record, like IngestService's upsert. */
    private Map<String, Map<String, JsonObject>> sync(JsonObject config, String since) throws Exception
    {
        Map<String, Map<String, JsonObject>> store = new LinkedHashMap<>();

        try (LiveContext ctx = context(config, SECRET))
        {
            // no pause between pages here; pauseBetweenPagesOnly covers it
            await(new JiraConnector(0).fetchPages(ctx, since, batch ->
            {
                for (Object e : batch.getJsonArray("entities"))
                {
                    JsonObject entity = (JsonObject) e;

                    Map<String, JsonObject> rows = store.computeIfAbsent(entity.getString("entity"), k -> new LinkedHashMap<>());

                    entity.getJsonArray("records").forEach(r -> rows.put(((JsonObject) r).getString("external_id"), (JsonObject) r));
                }

                return Future.succeededFuture();
            }));
        }

        return store;
    }

    // ------------------------------------------------------------------ auth

    @Test
    void basicSendsBase64OfUsernameAndPassword() throws Exception
    {
        try (LiveContext ctx = context(config(), SECRET))
        {
            await(new JiraConnector().testConnection(ctx));
        }

        String expected = "Basic " + Base64.getEncoder().encodeToString((USERNAME + ":" + SECRET).getBytes(StandardCharsets.UTF_8));

        assertFalse(mock.requests().isEmpty());

        mock.requests().forEach(r -> assertEquals(expected, r.getJsonObject("headers").getString("authorization")));
    }

    @Test
    void bearerSendsThePersonalAccessToken() throws Exception
    {
        JsonObject config = JiraConnectorContractTest.config(mock.baseUrl(), JiraConnector.BEARER).put("username", null);

        try (LiveContext ctx = context(config, "pat-token-55aa"))
        {
            await(new JiraConnector().testConnection(ctx));
        }

        assertFalse(mock.requests().isEmpty());

        mock.requests().forEach(r -> assertEquals("Bearer pat-token-55aa", r.getJsonObject("headers").getString("authorization")));
    }

    // ------------------------------------------------------------------ test connection

    @Test
    void testConnectionShowsTheUserAndProposesFields() throws Exception
    {
        JsonObject result;

        try (LiveContext ctx = context(config().put("expiresOn", "2027-03-31"), SECRET))
        {
            result = await(new JiraConnector().testConnection(ctx));
        }

        assertTrue(result.getBoolean("ok"));
        assertEquals("pulse.readonly", result.getJsonObject("account").getString("username"));
        assertEquals("Pulse Read-only", result.getJsonObject("account").getString("displayName"));
        assertEquals("2027-03-31", result.getString("expiresAt"));

        JsonObject fields = result.getJsonObject("fields");

        assertEquals("customfield_10111", fields.getJsonArray("storyPointsField").getJsonObject(0).getString("id"));
        assertEquals(1, fields.getJsonArray("storyPointsField").size(), "\"Original story points\" is not proposed");
        assertEquals("customfield_10108", fields.getJsonArray("sprintField").getJsonObject(0).getString("id"));

        assertEquals(List.of("/rest/api/2/myself", "/rest/api/2/field"), mock.requests().stream().map(r -> r.getString("path")).toList());
    }

    @Test
    void testConnectionFailsOn401WithTheHint() throws Exception
    {
        mock.faultOn("/rest/api/2/myself", LiveMockServer.status(401));

        JsonObject result;

        try (LiveContext ctx = context(config(), SECRET))
        {
            result = await(new JiraConnector().testConnection(ctx));
        }

        assertFalse(result.getBoolean("ok"));
        assertEquals(401, result.getInteger("status"));
        assertEquals(JiraConnector.UNAUTHORIZED_HINT, result.getString("hint"));
        assertEquals(1, mock.requests().size(), "no field discovery after a failed sign-in");
    }

    // ------------------------------------------------------------------ fetch

    @Test
    void pauseBetweenPagesOnly() throws Exception
    {
        long pause = 400;

        List<Long> pages = new ArrayList<>();

        try (LiveContext ctx = context(config(), SECRET))
        {
            await(new JiraConnector(pause).fetchPages(ctx, null, batch ->
            {
                if (!"sprints".equals(batch.getJsonArray("entities").getJsonObject(0).getString("entity"))
                        || batch.getJsonArray("entities").size() > 1)
                {
                    pages.add(System.nanoTime());
                }

                return Future.succeededFuture();
            }));
        }

        long afterLast = (System.nanoTime() - pages.get(1)) / 1_000_000;

        // the boards' sprints first (change jira-future-sprints) and the project's versions (jira-fix-versions),
        // then two search pages: one pause between them, none after the last; the field catalogue is read once,
        // after the first page (jira-hygiene-and-slippage decision 1)
        assertEquals(List.of("/rest/agile/1.0/board", "/rest/agile/1.0/board/1/sprint", "/rest/api/2/project/PROJ/versions",
                        "/rest/api/2/search",
                        "/rest/api/2/field", "/rest/api/2/search"),
                mock.requests().stream().map(r -> r.getString("path")).toList());
        assertEquals(2, pages.size());
        assertTrue((pages.get(1) - pages.get(0)) / 1_000_000 >= pause, "the second page waits for the pause");
        assertTrue(afterLast < pause, "no pause after the last page: " + afterLast + " ms");
        assertEquals(1_500, JiraConnector.PAGE_PAUSE_MS);
    }

    @Test
    void incrementalRunAsksFromOneMinuteBeforeTheCursor() throws Exception
    {
        Map<String, Map<String, JsonObject>> full = sync(config(), null);

        JsonObject firstSearch = mock.requests().stream().filter(r -> "/rest/api/2/search".equals(r.getString("path")))
                .findFirst().orElseThrow().getJsonObject("query");

        assertEquals("project in (\"PROJ\") ORDER BY updated ASC", firstSearch.getString("jql"), "a full read has no time bound");
        assertEquals("changelog", firstSearch.getString("expand"));
        assertEquals("50", firstSearch.getString("maxResults"), "50 per page keeps each answer well under the read timeout");
        assertTrue(firstSearch.getString("fields").contains("customfield_10111"));

        mock.reset();

        Map<String, Map<String, JsonObject>> again = sync(config(), "2026-11-25T23:45:12+05:30");

        // every search (the field catalogue read has no JQL)
        for (JsonObject request : mock.requests().stream().filter(r -> "/rest/api/2/search".equals(r.getString("path"))).toList())
        {
            assertEquals("project in (\"PROJ\") AND updated >= \"2026-11-25 23:44\" ORDER BY updated ASC",
                    request.getJsonObject("query").getString("jql"));
        }

        assertEquals(full.get("issues").keySet(), again.get("issues").keySet(), "repeated issues upsert, never duplicate");
        assertEquals(15, full.get("issues").size());
    }

    @Test
    void cursorIsTheLatestUpdated() throws Exception
    {
        JsonObject result;

        try (LiveContext ctx = context(config(), SECRET))
        {
            result = await(new JiraConnector().fetchPages(ctx, null, b -> Future.succeededFuture()));
        }

        assertEquals(OffsetDateTime.parse("2026-11-26T10:00:20+05:30"), OffsetDateTime.parse(result.getString("cursor")),
                "PROJ-10720 is the latest update (its QA Start/End, jira-derived-hours fixtures)");
    }

    @Test
    void assigneeWithoutEmailIsUnmatchedUnderTheUsername() throws Exception
    {
        sync(config(), null);

        JsonObject hidden = null;

        for (Object o : accounts.all())
        {
            JsonObject row = (JsonObject) o;

            if ("dev.user7".equals(row.getString("accountId")))
            {
                hidden = row;
            }
        }

        assertTrue(hidden != null, "dev.user7 is recorded");
        assertEquals("jira", hidden.getString("tool"));
        assertEquals("dev.user7", hidden.getString("login"));
        assertNull(hidden.getString("email"));
        assertNull(hidden.getString("personId"));

        JsonObject linked = accounts.all().stream().map(o -> (JsonObject) o)
                .filter(r -> "dev.user1".equals(r.getString("accountId"))).findFirst().orElseThrow();

        assertTrue(linked.getString("personId") != null, "an email match links the account");
    }

    /** Change culture-values-real-stack, task 2.1: labels and component names land on the issue row (V397). */
    @Test
    void anIssueKeepsItsLabelsAndComponentNames() throws Exception
    {
        Map<String, Map<String, JsonObject>> store = sync(config(), null);

        JsonObject issue = store.get("issues").get("PROJ-10730");

        assertEquals(new JsonArray().add("App").add("UI").add("apm").add("improvement"), issue.getJsonArray("labels"));

        assertEquals(new JsonArray().add("APM").add("App").add("UI"), issue.getJsonArray("components"));

        assertEquals(new JsonArray(), JiraMapper.labels(new JsonObject()), "no labels field: none");

        assertEquals(new JsonArray().add("Core"), JiraMapper.components(new JsonObject().put("components",
                new JsonArray().add(new JsonObject().put("name", " Core ")).add(new JsonObject().put("name", "")))),
                "names trimmed, blanks dropped");
    }

    @Test
    void botOnlyEditLeavesLastActivityUnchanged() throws Exception
    {
        Map<String, Map<String, JsonObject>> store = sync(config(), null);

        JsonObject issue = store.get("issues").get("PROJ-10721");

        String withBot = lastActivity(issue, store.get("issue_events").values());

        List<JsonObject> withoutBot = new ArrayList<>();

        for (JsonObject event : store.get("issue_events").values())
        {
            if (!"svc.automation".equals(event.getString("actor_account_id")))
            {
                withoutBot.add(event);
            }
        }

        assertEquals("2026-11-25T15:41:05+05:30", withBot, "the assignee's own last change, not the bot's");
        assertEquals(withBot, lastActivity(issue, withoutBot), "the bot edit does not move last activity");

        Map<String, Map<String, JsonObject>> switchedOff = sync(config().put("ignoreBotEdits", false), null);

        assertEquals("2026-11-25T23:45:12+05:30",
                lastActivity(switchedOff.get("issues").get("PROJ-10721"), switchedOff.get("issue_events").values()),
                "with the switch off Jira's updated time counts");
    }

    /** Last activity as calc/work reads it: the latest counted event by the issue's assignee. */
    private static String lastActivity(JsonObject issue, Iterable<JsonObject> events)
    {
        String latest = null;

        for (JsonObject e : events)
        {
            boolean mine = e.getJsonObject("issue_id").getString("external_id").equals(issue.getString("external_id"));

            if (mine && WorkloadFormulas.COUNTED_ACTIVITY.contains(e.getString("kind"))
                    && issue.getString("assignee_account_id").equals(e.getString("actor_account_id"))
                    && (latest == null || OffsetDateTime.parse(e.getString("occurred_at")).isAfter(OffsetDateTime.parse(latest))))
            {
                latest = e.getString("occurred_at");
            }
        }

        return latest;
    }

    @Test
    void unknownStoryPointsFieldIsStoredAsNull() throws Exception
    {
        Map<String, Map<String, JsonObject>> known = sync(config(), null);

        assertEquals(5.0, known.get("issues").get("PROJ-10730").getDouble("story_points"));

        Map<String, Map<String, JsonObject>> unknown = sync(config().put("storyPointsField", "customfield_99999"), null);

        unknown.get("issues").values().forEach(i -> assertNull(i.getValue("story_points"), i.getString("key")));
    }

    @Test
    void refusesUserInfoAndMetadataBaseUrls()
    {
        assertFalse(BaseUrls.validate("http://admin:secret@jira.example.local:8080", false).getBoolean("valid"));
        assertFalse(BaseUrls.validate("http://169.254.169.254", false).getBoolean("valid"));
        assertTrue(BaseUrls.validate("http://172.16.10.6:8080", false).getBoolean("valid"), "a LAN base URL is allowed");

        assertThrows(IllegalArgumentException.class,
                () -> new JiraConnector().allowedOrigins(new JsonObject().put("baseUrl", "not a url")));
    }

    /**
     * On save: the Test connection and Save routes (24.5) check the submitted values with
     * {@link LiveConfig#validate} against this connector's own schema, before any request leaves.
     */
    @Test
    void saveRefusesUserInfoAndMetadataBaseUrlsWithJirasSchema()
    {
        JiraConnector connector = new JiraConnector();

        for (String bad : List.of("http://admin:secret@jira.example.local:8080", "http://169.254.169.254"))
        {
            JsonObject config = JiraConnectorContractTest.config(bad, JiraConnector.BASIC);

            ApiException refused = assertThrows(ApiException.class,
                    () -> LiveConfig.validate(connector, config, SECRET, false), bad);

            assertEquals("config.baseUrl", refused.details().getString("field"), bad);
            assertFalse(refused.getMessage().contains("secret"), "the refusal does not echo the user info");
        }

        JsonObject lan = LiveConfig.validate(connector, JiraConnectorContractTest.config("http://172.16.10.6:8080/",
                JiraConnector.BASIC), SECRET, false);

        assertEquals("http://172.16.10.6:8080", lan.getJsonObject("config").getString("baseUrl"));
        assertFalse(lan.getJsonArray("warnings").isEmpty(), "http shows the unencrypted warning");
    }

    @Test
    void refusesProjectKeysThatCouldInjectJql()
    {
        JsonObject bad = new JsonObject().put("projectKeys", new JsonArray().add("PROJ) OR (1=1"));

        assertThrows(IllegalArgumentException.class, () -> JiraConnector.jql(bad, null));
    }

    // ------------------------------------------------------------------ mapping

    @Test
    void mapsIssuesOntoPulseRows() throws Exception
    {
        Map<String, Map<String, JsonObject>> store = sync(config(), null);

        JsonObject sized = store.get("issues").get("PROJ-10730");

        assertEquals("In Progress", sized.getString("status"), "\"In QA\" is in progress; its name has no review");
        assertEquals(16.0, sized.getDouble("estimate_hours"));
        assertEquals(4.0, sized.getDouble("remaining_hours"));
        assertEquals(12.0, sized.getDouble("spent_hours"));
        assertEquals("dev.user1", sized.getString("assignee_account_id"));
        assertNull(sized.getValue("assignee_id"), "live rows resolve their person through the view");
        assertEquals(mock.baseUrl() + "/browse/PROJ-10730", sized.getString("html_url"));
        assertEquals("147", sized.getJsonObject("sprint_id").getString("external_id"));
        assertTrue(sized.getString("description").startsWith("h3. Problem\nSample problem description for issue 1"),
                "wiki markup stored as is, with no ADF parsing");

        JsonObject sprint = store.get("sprints").get("147");

        assertEquals("J147", sprint.getString("key"), "Jira sprints are keyed apart from the seed (25.4 review)");
        assertEquals("2026-11-23", sprint.getString("starts_on"));
        assertEquals("2026-12-04", sprint.getString("work_ends_on"));
        assertEquals("2026-12-06", sprint.getString("ends_on"), "the Sunday after the last working day");
        assertEquals(Set.of("145", "146", "147", "148", "149", "150", "151"), store.get("sprints").keySet(),
                "the string and object forms of sprint 147 give one row, as do those of 149; the board adds 146 and "
                        + "151, which no issue names, and the future sprints without dates (145, 148, 150, 151) are kept");

        JsonObject objectForm = store.get("issues").get("PROJ-10723");

        assertEquals("147", objectForm.getJsonObject("sprint_id").getString("external_id"), "object form parsed");
        assertEquals(8.0, objectForm.getDouble("story_points"));

        JsonObject carried = store.get("issues").get("PROJ-10729");

        assertTrue(carried.getBoolean("carried_over"));
        assertEquals("148", carried.getJsonObject("sprint_id").getString("external_id"),
                "its current sprint (148) has not started and has no dates, and the issue stays in it");

        assertNull(store.get("issues").get("PROJ-10719").getValue("assignee_account_id"), "unassigned");

        JsonObject botEvent = store.get("issue_events").get("PROJ-10721|h310103.0");

        assertEquals("svc.automation", botEvent.getString("actor_account_id"));
        assertEquals("field_change", botEvent.getString("kind"));
        assertEquals("PROJ-10721", botEvent.getJsonObject("issue_id").getString("external_id"));
    }

    // ------------------------------------------------------------------ deadline (change jira-open-issue-flags 1.1)

    /** The day of the "Jira deadline" scenarios of specs/admin/integrations-connectors. */
    private static final LocalDate DEADLINE_TODAY = LocalDate.parse("2026-11-26");

    /** Workload's Overdue flag for an open issue with this due date, on 26 Nov 2026. */
    private static boolean overdue(JsonObject issue)
    {
        JsonObject flagged = new JsonObject()
                .put("status", issue.getString("status"))
                .put("dueOn", issue.getString("due_on"))
                .put("lastActivity", DEADLINE_TODAY.toString());

        return Workload.flags(flagged, DEADLINE_TODAY, new JsonObject(), 0, d -> true).stream()
                .anyMatch(f -> "Overdue".equals(((JsonArray) f).getString(1)));
    }

    @Test
    void plannedDevEndIsTheDueDate() throws Exception
    {
        JsonObject issue = sync(config(), null).get("issues").get("PROJ-10731");

        assertEquals("2026-11-20", issue.getString("due_on"), "End Time (Dev) 20 Nov 18:00, no Start Time (QA)");
        assertTrue(overdue(issue), "open and past its planned Dev end on 26 Nov");
    }

    @Test
    void qaPhaseIsJudgedByTheQaEnd() throws Exception
    {
        JsonObject issue = sync(config(), null).get("issues").get("PROJ-10732");

        assertEquals("2026-11-28", issue.getString("due_on"), "Start Time (QA) is set: End Time (QA), not the Dev End of 10 Nov");
        assertFalse(overdue(issue));
    }

    @Test
    void jiraDueDateWins() throws Exception
    {
        JsonObject issue = sync(config(), null).get("issues").get("PROJ-10733");

        assertEquals("2026-11-30", issue.getString("due_on"), "Jira's Due date before End Time (Dev) 20 Nov");
        assertFalse(overdue(issue));
    }

    @Test
    void noDeadlineFieldMeansNoDueDate() throws Exception
    {
        JsonObject issue = sync(config(), null).get("issues").get("PROJ-10722");

        assertNull(issue.getValue("due_on"), "no Due date, no Target end, no End field");
        assertFalse(overdue(issue));
    }

    @Test
    void withoutFieldIdsTheDueDateIsJirasAsBefore() throws Exception
    {
        JsonObject none = config();

        List.of("devStartField", "devEndField", "qaStartField", "qaEndField", "targetEndField").forEach(none::remove);

        Map<String, JsonObject> issues = sync(none, null).get("issues");

        assertNull(issues.get("PROJ-10731").getValue("due_on"), "End Time (Dev) is not read without its id");
        assertEquals("2026-11-30", issues.get("PROJ-10733").getString("due_on"));
    }

    @Test
    void targetEndComesAfterTheDueDateAndBeforeThePhaseEnd()
    {
        JsonObject config = config().put("targetEndField", "customfield_10103");

        JsonObject fields = new JsonObject()
                .put("customfield_10201", "2026-11-20T18:00:00.000+0530")
                .put("customfield_10103", "2026-11-24");

        assertEquals("2026-11-24", JiraMapper.dueOn(fields, config, false), "Target end before End Time (Dev)");

        fields.put("duedate", "2026-11-30");

        assertEquals("2026-11-30", JiraMapper.dueOn(fields, config, false), "Jira's Due date before Target end");

        fields.remove("duedate");
        fields.put("customfield_10103", "2026-11-23T20:30:00.000+0000");

        assertEquals("2026-11-24", JiraMapper.dueOn(fields, config, false), "a datetime Target end is its date in Asia/Kolkata");

        assertEquals("2026-11-20", JiraMapper.dueOn(fields, config().put("targetEndField", ""), false), "empty id: not read");
    }

    @Test
    void phaseEndIsTheDateInAsiaKolkata()
    {
        JsonObject fields = new JsonObject().put("customfield_10201", "2026-11-20T20:00:00.000+0000");

        assertEquals("2026-11-21", JiraMapper.dueOn(fields, config(), false), "20 Nov 20:00 UTC is 21 Nov 01:30 in Asia/Kolkata");
    }

    @Test
    void qaStartWithoutQaEndGivesNoDueDate()
    {
        JsonObject fields = new JsonObject()
                .put("customfield_10201", "2026-11-10T18:00:00.000+0530")
                .put("customfield_11000", "2026-11-12T10:00:00.000+0530");

        assertNull(JiraMapper.dueOn(fields, config(), false), "in QA phase with no QA End: the Dev End no longer applies");
    }

    @Test
    void aDoneIssueWithoutAResolutionDateIsResolvedWhenItMovedIntoItsStatus()
    {
        JsonObject hit = new JsonObject().put("key", "PROJ-1")
                .put("fields", new JsonObject().put("status", status("Done", "done")))
                .put("changelog", new JsonObject().put("histories", new JsonArray()
                        .add(history("2026-11-03T10:00:00.000+0530", "In Progress"))
                        .add(history("2026-11-12T18:30:00.000+0530", "Done"))
                        .add(history("2026-11-14T09:00:00.000+0530", "In Progress"))
                        .add(history("2026-11-20T23:30:00.000+0530", "Done"))));

        assertEquals("2026-11-20", JiraMapper.resolvedTime(hit).toLocalDate().toString(), "the last move into Done, after a reopen");

        hit.getJsonObject("fields").put("resolutiondate", "2026-11-21T11:00:00.000+0530");

        assertEquals("2026-11-21", JiraMapper.resolvedTime(hit).toLocalDate().toString(), "Jira's Resolution date wins");

        JsonObject open = hit.copy();

        open.getJsonObject("fields").remove("resolutiondate");
        open.getJsonObject("fields").put("status", status("In Progress", "indeterminate"));

        assertNull(JiraMapper.resolvedTime(open), "not done: not resolved");

        JsonObject renamed = hit.copy();

        renamed.getJsonObject("fields").remove("resolutiondate");
        renamed.getJsonObject("fields").put("status", status("Closed", "done"));

        assertEquals("2026-11-20", JiraMapper.resolvedTime(renamed).toLocalDate().toString(),
                "no move into Closed in the changelog: the last status change");
    }

    private static JsonObject history(String created, String to)
    {
        return new JsonObject().put("created", created).put("items", new JsonArray()
                .add(new JsonObject().put("field", "status").put("toString", to)));
    }

    @Test
    void thePagePauseCanBeOverriddenForAReplay()
    {
        assertEquals(JiraConnector.PAGE_PAUSE_MS, JiraConnector.pauseFrom(null));
        assertEquals(0, JiraConnector.pauseFrom(" 0 "));
        assertEquals(JiraConnector.PAGE_PAUSE_MS, JiraConnector.pauseFrom("-5"));
        assertEquals(JiraConnector.PAGE_PAUSE_MS, JiraConnector.pauseFrom("fast"));
    }

    @Test
    void aWaitingIssueHasNoDevDeadline()
    {
        // handed to QA after its Dev End passed, no QA dates yet in Jira
        JsonObject fields = new JsonObject().put("customfield_10201", "2026-11-10T18:00:00.000+0530");

        assertEquals("2026-11-10", JiraMapper.dueOn(fields, config(), false), "In Progress / In Review: the Dev End");
        assertNull(JiraMapper.dueOn(fields, config(), true), "In QA, Waiting, Blocked: no Dev deadline");

        fields.put("customfield_10701", "2026-11-28T18:00:00.000+0530");

        assertEquals("2026-11-28", JiraMapper.dueOn(fields, config(), true), "a QA End set without QA Start still applies");

        fields.put("duedate", "2026-11-26");

        assertEquals("2026-11-26", JiraMapper.dueOn(fields, config(), true), "Jira's Due date always applies");
    }

    @Test
    void testConnectionProposesTheTargetEndField() throws Exception
    {
        JsonObject result;

        try (LiveContext ctx = context(config(), SECRET))
        {
            result = await(new JiraConnector().testConnection(ctx));
        }

        JsonArray proposed = result.getJsonObject("fields").getJsonArray("targetEndField");

        assertEquals(1, proposed.size(), "only \"Target end\", not \"Target start\": " + proposed);
        assertEquals("customfield_10103", proposed.getJsonObject(0).getString("id"));
        assertEquals("Target end", proposed.getJsonObject(0).getString("name"));

        JsonArray datetime = JiraConnector.proposals(new JsonArray()
                .add(new JsonObject().put("id", "customfield_12000").put("name", "TARGET END").put("custom", true)
                        .put("schema", new JsonObject().put("type", "datetime")))
                .add(new JsonObject().put("id", "customfield_12001").put("name", "Target end").put("custom", true)
                        .put("schema", new JsonObject().put("type", "string"))))
                .getJsonArray("targetEndField");

        assertEquals(1, datetime.size(), "a text field named Target end is not proposed");
        assertEquals("customfield_12000", datetime.getJsonObject(0).getString("id"), "a datetime field, name ignoring case");
    }

    @Test
    void targetEndFieldIsOptionalAndAskedForWhenSet() throws Exception
    {
        JsonObject field = new JiraConnector().configSchema().getJsonArray("fields").stream().map(o -> (JsonObject) o)
                .filter(f -> "targetEndField".equals(f.getString("name"))).findFirst().orElseThrow();

        assertFalse(field.getBoolean("required"));
        assertEquals("customfield_[0-9]+", field.getString("pattern"));

        sync(config().put("targetEndField", "customfield_10103"), null);

        assertTrue(List.of(mock.requests().stream().filter(r -> "/rest/api/2/search".equals(r.getString("path"))).findFirst()
                .orElseThrow().getJsonObject("query").getString("fields").split(",")).contains("customfield_10103"));
    }

    // ------------------------------------------------------------------ sprint names (change jira-sprint-names 3.1)

    @Test
    void sprintNamesAreStoredFromBothForms() throws Exception
    {
        JsonObject named = JiraMapper.sprintRecord(JiraMapper.sprints(new JsonObject().put("customfield_10108", new JsonArray()
                .add("com.atlassian.greenhopper.service.sprint.Sprint@1a[id=142,rapidViewId=1,state=ACTIVE,name=  Atlas 2.4.1 ,"
                        + "startDate=2026-11-09T10:00:00.000+05:30,endDate=2026-11-20T19:00:00.000+05:30,goal=<null>]")),
                "customfield_10108").getJsonObject(0));

        assertEquals("Atlas 2.4.1", named.getString("name"), "string form, trimmed");

        JsonObject object = JiraMapper.sprintRecord(JiraMapper.sprints(new JsonObject().put("customfield_10108", new JsonArray()
                .add(new JsonObject().put("id", 142).put("name", "Atlas 2.4.1").put("state", "ACTIVE")
                        .put("startDate", "2026-11-09T10:00:00.000+05:30").put("endDate", "2026-11-20T19:00:00.000+05:30"))),
                "customfield_10108").getJsonObject(0));

        assertEquals("Atlas 2.4.1", object.getString("name"), "object form");
        assertEquals("J142", object.getString("key"), "the key does not change with the name");
    }

    @Test
    void renamedSprintUpdatesItsRowInPlace() throws Exception
    {
        Map<String, Map<String, JsonObject>> store = sync(config(), null);

        // page 1 reads sprint 147 as "SprintRelease 10.0.3"; page 2 reads it after its rename, in both forms
        assertEquals("SprintRelease 10.0.3.1", store.get("sprints").get("147").getString("name"));
        assertEquals(1, store.get("sprints").keySet().stream().filter("147"::equals).count(), "no second row");

        List<String> pageOne = new ArrayList<>();

        // a board with no sprints answer (404, skipped), so page 1 carries the issues' own view of sprint 147
        try (LiveContext ctx = context(config().put("boardIds", new JsonArray().add("99")), SECRET))
        {
            await(new JiraConnector().fetchPages(ctx, null, batch ->
            {
                if (pageOne.isEmpty())
                {
                    for (Object e : batch.getJsonArray("entities"))
                    {
                        JsonObject entity = (JsonObject) e;

                        if ("sprints".equals(entity.getString("entity")))
                        {
                            entity.getJsonArray("records").forEach(r -> pageOne.add(((JsonObject) r).getString("name")));
                        }
                    }
                }

                return Future.succeededFuture();
            }));
        }

        assertTrue(pageOne.contains("SprintRelease 10.0.3"), "the first page still had the old name: " + pageOne);
    }

    @Test
    void sprintWithoutANameIsStoredWithNone() throws Exception
    {
        JsonObject unnamed = sync(config(), null).get("sprints").get("149");

        assertNull(unnamed.getValue("name"), "an empty Jira name is stored as null");
        assertEquals("J149", unnamed.getString("key"));
        assertEquals(149, unnamed.getInteger("number"), "the number stays the fallback label");
        assertNull(JiraMapper.sprintName("   "));
        assertNull(JiraMapper.sprintName(null));
    }

    @Test
    void statusCategoriesMapOntoSeedStatuses()
    {
        assertEquals("To Do", JiraMapper.status(status("Open", "new")));
        assertEquals("In Progress", JiraMapper.status(status("In Progress", "indeterminate")));
        assertEquals("In Review", JiraMapper.status(status("Code Review", "indeterminate")));
        assertEquals("Done", JiraMapper.status(status("Closed", "done")));
    }

    @Test
    void waitingStatusesComeFromTheConfigElseInQaAndWaiting()
    {
        JsonObject none = new JsonObject();

        assertTrue(JiraMapper.waiting(status("In QA", "indeterminate"), none));
        assertTrue(JiraMapper.waiting(status("Blocked", "new"), none));
        assertTrue(JiraMapper.waiting(status(" waiting ", "indeterminate"), none), "case and spaces are ignored");
        assertFalse(JiraMapper.waiting(status("In Progress", "indeterminate"), none));
        assertFalse(JiraMapper.waiting(null, none));

        JsonObject custom = new JsonObject().put("waitingStatuses", new JsonArray().add("Blocked by customer"));

        assertTrue(JiraMapper.waiting(status("Blocked by customer", "indeterminate"), custom));
        assertFalse(JiraMapper.waiting(status("In QA", "indeterminate"), custom), "a configured list replaces the default");
        assertTrue(JiraMapper.waiting(status("In QA", "indeterminate"), new JsonObject().put("waitingStatuses", new JsonArray())),
                "an empty list falls back to the default");
    }

    @Test
    void theMappingVersionCoversDeadlinesWaitingStatusNamesAndFieldIds()
    {
        assertEquals(16, new JiraConnector().mappingVersion(),
                "16: a release keeps only Jira's own dates and its archived flag, rewritten by the full sync");
    }

    // ------------------------------------------------------------------ future sprints (change jira-future-sprints)

    @Test
    void boardSprintsAreReadFirstAndKeepFutureSprintsWithoutDates() throws Exception
    {
        Map<String, Map<String, JsonObject>> store = sync(config(), null);

        JsonObject board = mock.requests().get(0).getJsonObject("query");

        assertEquals("/rest/agile/1.0/board", mock.requests().get(0).getString("path"), "the boards come first");
        assertEquals("PROJ", board.getString("projectKeyOrId"));
        assertEquals("scrum", board.getString("type"));
        assertEquals("/rest/agile/1.0/board/1/sprint", mock.requests().get(1).getString("path"));
        assertEquals("active,future,closed", mock.requests().get(1).getJsonObject("query").getString("state"));

        JsonObject planned = store.get("sprints").get("150");

        assertEquals("ObserveOps 10.0.3", planned.getString("name"));
        assertEquals("future", planned.getString("state"));
        assertEquals("1", planned.getString("board_id"));
        assertFalse(planned.containsKey("starts_on") || planned.containsKey("work_ends_on") || planned.containsKey("ends_on"),
                "no date column written, so a window set in Pulse survives the sync");

        assertEquals("150", store.get("issues").get("PROJ-10720").getJsonObject("sprint_id").getString("external_id"),
                "the issue planned into the future sprint stays linked to it");

        JsonObject untouched = store.get("sprints").get("151");

        assertEquals("ObserveOps 8.2.10", untouched.getString("name"), "a sprint no issue names still syncs");

        JsonObject closed = store.get("sprints").get("146");

        assertEquals("closed", closed.getString("state"));
        assertEquals("2026-11-09", closed.getString("starts_on"));
        assertEquals("2026-11-22", closed.getString("ends_on"));

        assertEquals("active", store.get("sprints").get("147").getString("state"));
    }

    @Test
    void configuredBoardsReplaceTheProjectBoards() throws Exception
    {
        sync(config().put("boardIds", new JsonArray().add("1").add("1").add("x")), null);

        List<String> agile = mock.requests().stream().map(r -> r.getString("path")).filter(p -> p.startsWith("/rest/agile")).toList();

        assertEquals(List.of("/rest/agile/1.0/board/1/sprint"), agile, "no board lookup, each board once, invalid ids dropped");
    }

    @Test
    void aBoardJiraRefusesNeverFailsTheSync() throws Exception
    {
        mock.faultOn("/rest/agile/1.0/board/1/sprint", LiveMockServer.status(500));

        Map<String, Map<String, JsonObject>> store = sync(config(), null);

        assertEquals(15, store.get("issues").size(), "the issues still sync");
        assertTrue(store.get("sprints").containsKey("147"), "sprints still come from the issues");
        assertFalse(store.get("sprints").containsKey("151"), "only the board names sprint 151");
    }

    // ------------------------------------------------------------------ fix versions (jira-fix-versions)

    @Test
    void theProjectsVersionsBecomeReleasesAndAnIssueTakesItsFixVersion() throws Exception
    {
        Map<String, Map<String, JsonObject>> store = sync(config(), null);

        Map<String, JsonObject> releases = store.get("releases");

        assertEquals(Set.of("13900", "14100", "14200", "14300"), releases.keySet(), "every version of the project");

        JsonObject shipped = releases.get("14100");

        assertEquals("10.0.2", shipped.getString("key"));
        assertEquals("10.0.2", shipped.getString("name"));
        assertEquals("2026-10-26", shipped.getString("starts_on"));
        assertEquals("2026-11-20", shipped.getString("ends_on"));
        assertEquals("2026-11-20", shipped.getString("release_date"));
        assertEquals("Released", shipped.getString("status"));

        JsonObject next = releases.get("14200");

        assertEquals("10.0.3", next.getString("key"), "the name, trimmed, is the key");
        assertNull(next.getString("starts_on"), "no start date in Jira: none made up");
        assertEquals("2026-12-18", next.getString("ends_on"));
        assertTrue(releases.get("13900").getBoolean("archived"), "Jira's archived flag");
        assertEquals("In progress", next.getString("status"));

        assertEquals("14200", store.get("issues").get("PROJ-10730").getJsonObject("release_id").getString("external_id"));
        assertEquals("14200", store.get("issues").get("PROJ-10725").getJsonObject("release_id").getString("external_id"),
                "of two unreleased fix versions, the one released last (10.0.3 on 18 Dec, not 8.2.10 on 5 Dec)");
        assertNull(store.get("issues").get("PROJ-10722").getValue("release_id"), "no fix version, no release");
        assertTrue(store.get("issues").get("PROJ-10722").containsKey("release_id"), "written as null, so a removed one unlinks");
    }

    @Test
    void theVersionsGoWithTheFirstPageBeforeItsIssues() throws Exception
    {
        List<JsonArray> batches = new ArrayList<>();

        try (LiveContext ctx = context(config(), SECRET))
        {
            await(new JiraConnector(0).fetchPages(ctx, null, batch ->
            {
                batches.add(batch.getJsonArray("entities"));

                return Future.succeededFuture();
            }));
        }

        List<String> first = batches.get(0).stream().map(e -> ((JsonObject) e).getString("entity")).toList();

        assertTrue(first.indexOf("releases") >= 0 && first.indexOf("releases") < first.indexOf("issues"), first.toString());
        assertEquals(4, ((JsonObject) batches.get(0).getValue(first.indexOf("releases"))).getJsonArray("records").size());

        List<String> second = batches.get(1).stream().map(e -> ((JsonObject) e).getString("entity")).toList();

        JsonArray later = ((JsonObject) batches.get(1).getValue(second.indexOf("releases"))).getJsonArray("records");

        assertEquals(Set.of("14200", "14300"), later.stream().map(r -> ((JsonObject) r).getString("external_id"))
                .collect(java.util.stream.Collectors.toSet()), "a later page writes only its issues' versions");
        assertEquals("2026-12-18", later.stream().map(r -> (JsonObject) r).filter(r -> "14200".equals(r.getString("external_id")))
                .findFirst().orElseThrow().getString("ends_on"), "with the project's dates, not the issue's dateless copy");
    }

    @Test
    void versionsJiraRefusesNeverFailTheSync() throws Exception
    {
        mock.faultOn("/rest/api/2/project/PROJ/versions", LiveMockServer.status(500));

        Map<String, Map<String, JsonObject>> store = sync(config(), null);

        assertEquals(15, store.get("issues").size(), "the issues still sync");
        assertEquals(Set.of("14200", "14300"), store.get("releases").keySet(), "releases still come from the fix versions");
        assertEquals("14200", store.get("issues").get("PROJ-10730").getJsonObject("release_id").getString("external_id"));
    }

    @Test
    void aReleaseKeepsOnlyJirasOwnDates()
    {
        List<JsonObject> records = JiraMapper.releaseRecords(new JsonArray()
                .add(version("1", "7.9", true, null, null).put("archived", true))
                .add(version("2", "8.0", true, "2026-09-01", "2026-09-30"))
                .add(version("3", "9.0", false, null, "2026-12-20"))
                .add(version("4", "   ", false, null, null))
                .add(version("x", "bad id", false, null, null))
                .add(version("5", "9.2", false, "2026-12-01", "2026-11-01"))
                .add(version("6", "9.3", false, "not a date", null))
                .add("not a version"));

        assertEquals(List.of("7.9", "8.0", "9.0", "9.2", "9.3"), records.stream().map(r -> r.getString("key")).toList(),
                "no name or no numeric id: no release");

        assertWindow(records.get(0), null, null, "no dates in Jira: none made up (release_windows dates it)");
        assertTrue(records.get(0).containsKey("starts_on") && records.get(0).containsKey("ends_on"),
                "written as null, so a date removed in Jira is cleared");
        assertTrue(records.get(0).getBoolean("archived"));
        assertFalse(records.get(1).getBoolean("archived"));
        assertWindow(records.get(1), "2026-09-01", "2026-09-30", "Jira's dates");
        assertEquals("2026-09-30", records.get(1).getString("release_date"));
        assertEquals("Released", records.get(1).getString("status"));
        assertWindow(records.get(2), null, "2026-12-20", "a release date only");
        assertEquals("In progress", records.get(2).getString("status"));
        assertWindow(records.get(3), null, "2026-11-01", "a start after the release counts as none");
        assertWindow(records.get(4), null, null, "an unreadable date counts as none");
    }

    @Test
    void theFixVersionIsTheLatestUnreleasedElseTheLatestReleased()
    {
        JsonObject a = version("1", "8.0", true, null, "2026-09-30");
        JsonObject b = version("2", "8.1", true, null, "2026-10-30");
        JsonObject c = version("3", "8.2.1", false, null, "2026-12-20");
        JsonObject d = version("4", "9.0", false, null, null);

        assertEquals("2", fix(Map.of(), a, b), "the latest released");
        assertEquals("3", fix(Map.of(), a, c, b), "an unreleased one wins over any released one");
        assertEquals("4", fix(Map.of(), c, d), "an unreleased one without a date comes after the dated ones");
        assertEquals("2", fix(Map.of("1", new JsonObject().put("status", "Released").put("release_date", "2026-08-01")),
                a, b), "the project's record gives the dates");
        assertEquals("1", fix(Map.of("1", new JsonObject().put("status", "In progress").put("release_date", "2026-12-01")),
                a, b), "and whether it is released");
        assertNull(JiraMapper.fixVersion(new JsonObject(), Map.of()));
        assertNull(JiraMapper.fixVersion(new JsonObject().put("fixVersions", new JsonArray().add(new JsonObject().put("name", "x"))),
                Map.of()), "a version without an id");
    }

    private static String fix(Map<String, JsonObject> releases, JsonObject... versions)
    {
        JsonObject fields = new JsonObject().put("fixVersions", new JsonArray(List.of((Object[]) versions)));

        return JiraMapper.fixVersion(fields, releases).getString("id");
    }

    private static JsonObject version(String id, String name, boolean released, String start, String release)
    {
        return new JsonObject().put("id", id).put("name", name).put("released", released)
                .put("startDate", start).put("releaseDate", release);
    }

    private static void assertWindow(JsonObject record, String from, String to, String why)
    {
        assertEquals(from + " to " + to, record.getString("starts_on") + " to " + record.getString("ends_on"), why);
    }

    // ------------------------------------------------------------------ changelog field ids (jira-hygiene-and-slippage 1.1)

    @Test
    void changelogItemsOfCustomFieldsCarryTheirCatalogueId() throws Exception
    {
        Map<String, JsonObject> events = sync(config(), null).get("issue_events");

        List<JsonObject> devEnd = events.values().stream().filter(e -> "End Time (Dev)".equals(e.getString("field"))).toList();

        assertFalse(devEnd.isEmpty());
        devEnd.forEach(e -> assertEquals("customfield_10201", e.getString("field_id"), e.encode()));

        List<JsonObject> status = events.values().stream().filter(e -> "status".equals(e.getString("field"))).toList();

        assertFalse(status.isEmpty());
        status.forEach(e -> assertNull(e.getString("field_id"), "a system field has no id"));

        assertEquals(1, mock.requests().stream().filter(r -> "/rest/api/2/field".equals(r.getString("path"))).count(),
                "the catalogue is read once per run");
    }

    @Test
    void aFailingFieldCatalogueLeavesTheIdsEmptyAndTheSyncGoesOn() throws Exception
    {
        mock.faultOn("/rest/api/2/field", LiveMockServer.status(500));

        Map<String, JsonObject> events = sync(config(), null).get("issue_events");

        assertFalse(events.isEmpty());
        events.values().forEach(e -> assertNull(e.getString("field_id")));
    }

    @Test
    void customFieldIdsSkipSystemFieldsAndSharedNames()
    {
        JsonArray catalogue = new JsonArray()
                .add(new JsonObject().put("id", "customfield_10201").put("name", "End Time (Dev)").put("custom", true))
                .add(new JsonObject().put("id", "status").put("name", "Status").put("custom", false))
                .add(new JsonObject().put("id", "customfield_10300").put("name", "Team").put("custom", true))
                .add(new JsonObject().put("id", "customfield_10301").put("name", "Team").put("custom", true));

        JsonObject ids = JiraMapper.customFieldIds(catalogue);

        assertEquals(new JsonObject().put("End Time (Dev)", "customfield_10201"), ids);

        assertEquals("customfield_10201", JiraMapper.fieldId(new JsonObject().put("field", "End Time (Dev)").put("fieldtype", "custom"), ids));
        assertNull(JiraMapper.fieldId(new JsonObject().put("field", "Team").put("fieldtype", "custom"), ids), "a shared name");
        assertNull(JiraMapper.fieldId(new JsonObject().put("field", "Unknown").put("fieldtype", "custom"), ids), "not in the catalogue");
        assertNull(JiraMapper.fieldId(new JsonObject().put("field", "Status").put("fieldtype", "jira"), ids), "a system item");
    }

    @Test
    void theJiraStatusNameIsKeptBesideThePulseStatus()
    {
        assertEquals("In QA", JiraMapper.statusName(status(" In QA ", "indeterminate")));
        assertNull(JiraMapper.statusName(status("  ", "indeterminate")));
        assertNull(JiraMapper.statusName(null));
    }

    private static JsonObject status(String name, String category)
    {
        return new JsonObject().put("name", name).put("statusCategory", new JsonObject().put("key", category));
    }

    @Test
    void parsesJiraServerSprintStrings()
    {
        JsonObject sprint = JiraMapper.parseSprint("com.atlassian.greenhopper.service.sprint.Sprint@500eaaba[id=147,rapidViewId=1,"
                + "state=ACTIVE,name=Sprint, with comma,startDate=2026-11-23T10:00:00.000+05:30,endDate=<null>,goal=]");

        assertEquals("147", sprint.getString("id"));
        assertEquals("Sprint, with comma", sprint.getString("name"));
        assertEquals("2026-11-23T10:00:00.000+05:30", sprint.getString("startDate"));
        assertNull(sprint.getString("endDate"));
        assertNotEquals(null, sprint.getString("goal"));
        assertNull(JiraMapper.parseSprint("not a sprint"));
    }

    // ------------------------------------------------------------------ webhooks (change jira-scheduled-sync-and-webhooks 5.1)

    private static final List<String> WEBHOOK_FIXTURES = List.of("issue-updated.json", "worklog-created.json",
            "comment-created.json", "sprint-started.json", "issue-deleted.json");

    /** A delivery body from {@code live-fixtures/jira-webhooks/}. */
    private static Buffer webhook(String file) throws IOException
    {
        try (InputStream in = Thread.currentThread().getContextClassLoader()
                .getResourceAsStream(LiveMockServer.FIXTURES_ROOT + "jira-webhooks/" + file))
        {
            assertTrue(in != null, "fixture " + file);

            return Buffer.buffer(in.readAllBytes());
        }
    }

    @Test
    void jiraIsWebhookCapableWithTheHubSignature()
    {
        WebhookCapable hooks = assertInstanceOf(WebhookCapable.class, new JiraConnector());

        assertEquals("X-Hub-Signature", hooks.signatureHeader());
    }

    @Test
    void webhookTypeIsTheJiraEventName() throws Exception
    {
        JiraConnector connector = new JiraConnector();

        Map<String, String> types = Map.of("issue-updated.json", "jira:issue_updated", "worklog-created.json",
                "worklog_created", "comment-created.json", "comment_created", "sprint-started.json", "sprint_started",
                "issue-deleted.json", "jira:issue_deleted");

        types.forEach((file, type) ->
        {
            try
            {
                assertEquals(type, connector.webhookEvent(new JsonObject(), webhook(file)).getString("type"), file);
            }
            catch (IOException e)
            {
                throw new IllegalStateException(e);
            }
        });
    }

    @Test
    void sameDeliveryGivesTheSameIdAndDifferentChangesDifferentIds() throws Exception
    {
        JiraConnector connector = new JiraConnector();

        Set<String> ids = new HashSet<>();

        for (String file : WEBHOOK_FIXTURES)
        {
            String first = connector.webhookEvent(new JsonObject(), webhook(file)).getString("eventId");

            String retried = connector.webhookEvent(new JsonObject(), webhook(file)).getString("eventId");

            assertEquals(first, retried, file + ": a retried delivery keeps its id");
            assertTrue(first.matches("[0-9a-f]{64}"), file + ": the SHA-256 of the parts, in hex");

            ids.add(first);
        }

        assertEquals(WEBHOOK_FIXTURES.size(), ids.size(), "five different changes, five ids");

        // the same issue changed again (another changelog id) is another event
        JsonObject again = new JsonObject(webhook("issue-updated.json"));

        again.getJsonObject("changelog").put("id", "331002");

        assertNotEquals(connector.webhookEvent(new JsonObject(), webhook("issue-updated.json")).getString("eventId"),
                connector.webhookEvent(new JsonObject(), again.toBuffer()).getString("eventId"));

        // the formatting of the body does not matter, only the parts of the id
        assertEquals(connector.webhookEvent(new JsonObject(), webhook("worklog-created.json")).getString("eventId"),
                connector.webhookEvent(new JsonObject(), new JsonObject(webhook("worklog-created.json")).toBuffer())
                        .getString("eventId"));
    }

    @Test
    void theIdentifierHeaderWinsWhenJiraSendsIt() throws Exception
    {
        JiraConnector connector = new JiraConnector();

        JsonObject headers = new JsonObject().put("x-atlassian-webhook-identifier", "  wh-6f2c1a  ");

        JsonObject event = connector.webhookEvent(headers, webhook("issue-updated.json"));

        assertEquals("wh-6f2c1a", event.getString("eventId"));
        assertEquals("jira:issue_updated", event.getString("type"));

        assertEquals(connector.webhookEvent(new JsonObject(), webhook("issue-updated.json")).getString("eventId"),
                connector.webhookEvent(new JsonObject().put("x-atlassian-webhook-identifier", " "),
                        webhook("issue-updated.json")).getString("eventId"),
                "a blank header falls back to the hash");
    }

    @Test
    void aBodyThatIsNotAJiraEventIsRefused()
    {
        JiraConnector connector = new JiraConnector();

        assertThrows(RuntimeException.class, () -> connector.webhookEvent(new JsonObject(), Buffer.buffer("not json")));
        assertThrows(RuntimeException.class, () -> connector.webhookEvent(new JsonObject(), Buffer.buffer("[1, 2]")));
        assertThrows(IllegalArgumentException.class,
                () -> connector.webhookEvent(new JsonObject(), new JsonObject().put("timestamp", 1).toBuffer()));
    }
}
