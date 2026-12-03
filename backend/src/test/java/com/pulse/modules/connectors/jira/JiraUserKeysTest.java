package com.pulse.modules.connectors.jira;

import com.pulse.platform.accounts.InMemoryExternalAccountService;
import com.pulse.platform.live.GuardedHttp;
import com.pulse.platform.live.LiveContext;
import com.pulse.platform.live.testkit.LiveMockServer;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static com.pulse.modules.connectors.jira.JiraConnectorContractTest.SECRET;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Jira mapping 9: a user key in the assignee changelog whose user object comes on a later page (or on none) is
 * asked of Jira by key, so the change and the account read as the username, against
 * {@code live-fixtures/jira-user-keys/}.
 */
class JiraUserKeysTest
{
    private static Vertx vertx;

    private static LiveMockServer mock;

    private InMemoryExternalAccountService accounts;

    @BeforeAll
    static void start() throws Exception
    {
        vertx = Vertx.vertx();

        mock = await(LiveMockServer.start(vertx, "jira-user-keys"));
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
    }

    private static <T> T await(Future<T> future) throws Exception
    {
        return future.toCompletionStage().toCompletableFuture().get(30, TimeUnit.SECONDS);
    }

    /** Every batch of a full read, in order. */
    private List<JsonObject> sync() throws Exception
    {
        JiraConnector connector = new JiraConnector(0);

        JsonObject config = JiraConnectorContractTest.config(mock.baseUrl(), JiraConnector.BASIC);

        GuardedHttp http = new GuardedHttp(vertx, connector.tool(), connector.allowedOrigins(config), new JsonObject(),
                InetAddress::getAllByName);

        List<JsonObject> batches = new ArrayList<>();

        try (LiveContext ctx = LiveContext.of(connector.tool(), config, SECRET, http, accounts))
        {
            await(connector.fetchPages(ctx, null, batch ->
            {
                batches.add(batch);

                return Future.succeededFuture();
            }));
        }

        return batches;
    }

    private static List<JsonObject> assigneeChanges(List<JsonObject> batches)
    {
        List<JsonObject> out = new ArrayList<>();

        for (JsonObject batch : batches)
        {
            for (Object e : batch.getJsonArray("entities"))
            {
                JsonObject entity = (JsonObject) e;

                if ("issue_events".equals(entity.getString("entity")))
                {
                    entity.getJsonArray("records").stream().map(JsonObject.class::cast)
                            .filter(r -> "assignee_change".equals(r.getString("kind"))).forEach(out::add);
                }
            }
        }

        return out;
    }

    @Test
    void aKeyWhoseUserComesOnALaterPageIsAskedOfJiraOnce() throws Exception
    {
        List<JsonObject> changes = assigneeChanges(sync());

        assertEquals(2, changes.size());
        assertEquals("dev.seven", changes.get(0).getString("to_value"), "page 1 already reads the username of page 2's user");
        assertEquals("dev.seven", changes.get(1).getString("from_value"));
        assertEquals("priya.shah", changes.get(1).getString("to_value"), "a key the page's own user objects show needs no call");
        assertEquals("JIRAUSER7999", changes.get(0).getString("from_value"), "a key Jira does not know (404) stays as it is");

        List<String> asked = mock.requests().stream().filter(r -> "/rest/api/2/user".equals(r.getString("path")))
                .map(r -> r.getString("uri")).toList();

        assertEquals(2, asked.size(), "one call per unknown key and run: " + asked);
        assertTrue(asked.stream().anyMatch(u -> u.contains("key=JIRAUSER7001")));
        assertTrue(asked.stream().anyMatch(u -> u.contains("key=JIRAUSER7999")));
    }

    @Test
    void anEmaillessAccountAnOlderSyncRecordedUnderAResolvedKeyIsRemoved() throws Exception
    {
        // what syncs before mapping 8 left behind: accounts under the key, no email, no person
        await(accounts.resolve("jira", new JsonObject().put("accountId", "JIRAUSER7001").put("displayName", "Dev Seven")));
        await(accounts.resolve("jira", new JsonObject().put("accountId", "JIRAUSER7999").put("displayName", "Gone User")));
        await(accounts.resolve("jira", new JsonObject().put("accountId", "JIRAUSER2101").put("email", "kept@example.com")));

        sync();

        Set<String> ids = new HashSet<>();

        accounts.all().forEach(a -> ids.add(((JsonObject) a).getString("accountId")));

        assertTrue(!ids.contains("JIRAUSER7001"), "the resolved key's email-less account is gone: " + ids);
        assertTrue(ids.contains("dev.seven"), "its username account stays: " + ids);
        assertTrue(ids.contains("JIRAUSER7999"), "a key Jira does not know keeps its account: " + ids);
        assertTrue(ids.contains("JIRAUSER2101"), "an account with an email is never removed: " + ids);
    }

    @Test
    void noSecondEmaillessAccountForAResolvedKey() throws Exception
    {
        sync();

        Set<String> ids = new HashSet<>();

        accounts.all().forEach(a -> ids.add(((JsonObject) a).getString("accountId")));

        assertTrue(ids.contains("dev.seven"));
        assertTrue(ids.contains("priya.shah"));
        assertTrue(!ids.contains("JIRAUSER7001") && !ids.contains("JIRAUSER2101"), "no account under a resolved key: " + ids);
    }

    @Test
    void unresolvedKeysAreThoseNeitherKnownNorAUsernameOnThePage()
    {
        JsonObject user = new JsonObject().put("name", "dev.user1").put("key", "JIRAUSER1001");

        JsonObject change = new JsonObject().put("field", "assignee").put("from", "JIRAUSER1001").put("to", "JIRAUSER2002");

        JsonObject other = new JsonObject().put("field", "assignee").put("from", "dev.user1").put("to", "JIRAUSER3003");

        JsonObject hit = new JsonObject()
                .put("fields", new JsonObject().put("assignee", user))
                .put("changelog", new JsonObject().put("histories", new JsonArray()
                        .add(new JsonObject().put("author", user).put("items", new JsonArray().add(change).add(other)))));

        JsonArray issues = new JsonArray().add(hit);

        Map<String, String> known = new HashMap<>(Map.of("JIRAUSER3003", "dev.user3"));

        JiraMapper.rememberUserKeys(issues, known);

        assertEquals("dev.user1", known.get("JIRAUSER1001"));
        assertEquals(Set.of("JIRAUSER2002"), JiraMapper.unresolvedUserKeys(issues, known));
    }
}
