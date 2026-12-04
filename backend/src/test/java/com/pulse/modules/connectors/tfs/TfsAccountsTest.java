package com.pulse.modules.connectors.tfs;

import com.pulse.platform.accounts.ExternalAccountService;
import com.pulse.platform.accounts.SqlExternalAccountService;
import com.pulse.testsupport.RoleMatrix;
import com.pulse.testsupport.TestApi;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Task 4.4 of tfs-live-connector, against the database: {@link TfsConnector#resolveAccounts} records identities as
 * {@code tfs} accounts and commit e-mails as {@code tfs-git} accounts through {@link ExternalAccountService}. An
 * identity whose {@code Mail} is a work e-mail is linked on first sight; an unknown one is listed unmatched.
 */
class TfsAccountsTest
{
    private static final int PORT = 18_444;

    private static TestApi api;

    private static ExternalAccountService accounts;

    @BeforeAll
    static void start() throws Exception
    {
        api = TestApi.start(PORT, new JsonObject(), "integrations");

        accounts = new SqlExternalAccountService(api.sql());
    }

    @AfterAll
    static void stop() throws Exception
    {
        if (api != null)
        {
            api.close();
        }
    }

    private static String personOf(String email) throws Exception
    {
        return api.queryOne("SELECT p.id FROM people p JOIN users u ON u.id = p.user_id WHERE u.email = '"
                + email + "'").getString("id");
    }

    /** An identity as {@code GET _apis/identities} returns it, with a fresh GUID. */
    private static JsonObject identity(String name, String account, String mail)
    {
        return new JsonObject()
                .put("id", UUID.randomUUID().toString())
                .put("providerDisplayName", name)
                .put("isContainer", false)
                .put("properties", new JsonObject()
                        .put("Account", new JsonObject().put("$type", "System.String").put("$value", account))
                        .put("Mail", new JsonObject().put("$type", "System.String").put("$value", mail)));
    }

    private static JsonObject commit(String email, String comment)
    {
        return new JsonObject().put("comment", comment)
                .put("author", new JsonObject().put("name", "Someone").put("email", email)
                        .put("date", "2026-11-28T06:00:00Z"));
    }

    private static boolean unmatched(String tool, String accountId) throws Exception
    {
        JsonArray items = TestApi.await(accounts.listUnmatched(tool)).getJsonArray("items");

        return items.stream().anyMatch(o -> accountId.equals(((JsonObject) o).getString("accountId")));
    }

    @Test
    void identityWithWorkMailIsLinkedOnFirstSight() throws Exception
    {
        JsonObject known = identity("Person A", "EXAMPLE\\person.a", RoleMatrix.EMPLOYEE.toUpperCase());

        JsonArray rows = TestApi.await(TfsConnector.resolveAccounts(accounts, new JsonArray().add(known), null));

        assertEquals(1, rows.size());

        JsonObject row = rows.getJsonObject(0);

        assertEquals("tfs", row.getString("tool"));

        assertEquals(known.getString("id"), row.getString("accountId"), "the identity GUID is the account id");

        assertEquals("EXAMPLE\\person.a", row.getString("login"));

        assertEquals(personOf(RoleMatrix.EMPLOYEE), row.getString("personId"), "matched on Mail, case ignored");

        assertFalse(unmatched("tfs", known.getString("id")));
    }

    @Test
    void unknownIdentityIsListedUnmatched() throws Exception
    {
        JsonObject stranger = identity("Person D", "EXAMPLE\\person.d",
                "person.d-" + UUID.randomUUID().toString().substring(0, 8) + "@example.com");

        JsonObject group = identity("[PRJ]\\PRJ Team", "PRJ Team", "").put("isContainer", true);

        JsonArray rows = TestApi.await(TfsConnector.resolveAccounts(accounts,
                new JsonArray().add(stranger).add(group), null));

        assertEquals(1, rows.size(), "no account for the group");

        assertNull(rows.getJsonObject(0).getString("personId"));

        assertTrue(unmatched("tfs", stranger.getString("id")));

        assertFalse(unmatched("tfs", group.getString("id")));
    }

    @Test
    void commitEmailsBecomeGitAccounts() throws Exception
    {
        String stranger = "dev-" + UUID.randomUUID().toString().substring(0, 8) + "@mail.example";

        String mergeOnly = "merger-" + UUID.randomUUID().toString().substring(0, 8) + "@mail.example";

        JsonArray commits = new JsonArray()
                .add(commit(RoleMatrix.EMPLOYEE.toUpperCase(), "ABC-123 add threshold check"))
                .add(commit(stranger, "ABC-124 null check"))
                .add(commit(mergeOnly, "Merged PR 102: Fix login timeout"));

        JsonArray rows = TestApi.await(TfsConnector.resolveAccounts(accounts, null, commits));

        assertEquals(2, rows.size(), "the merge-only author leaves no account: " + rows);

        JsonObject work = rows.getJsonObject(0);

        assertEquals("tfs-git", work.getString("tool"));

        assertEquals(RoleMatrix.EMPLOYEE, work.getString("accountId"), "the lower-cased commit e-mail");

        assertEquals(personOf(RoleMatrix.EMPLOYEE), work.getString("personId"));

        assertNull(rows.getJsonObject(1).getString("personId"));

        assertTrue(unmatched("tfs-git", stranger));

        assertFalse(unmatched("tfs-git", mergeOnly));

        // a second sight changes nothing and keeps the link
        JsonArray again = TestApi.await(TfsConnector.resolveAccounts(accounts, null, commits));

        assertEquals(work.getString("id"), again.getJsonObject(0).getString("id"));

        assertEquals(work.getString("personId"), again.getJsonObject(0).getString("personId"));
    }
}
