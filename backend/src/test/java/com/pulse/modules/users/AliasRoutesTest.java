package com.pulse.modules.users;

import com.pulse.platform.accounts.SqlExternalAccountService;
import com.pulse.testsupport.RoleMatrix;
import com.pulse.testsupport.TestApi;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.client.HttpResponse;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * E-mail aliases (change tfs-live-connector, tasks 7.1–7.3; spec admin/integrations-connectors "E-mail aliases" and
 * "Alias proposals"), through the routes and the database. Fixtures are anonymized: example.com addresses.
 */
class AliasRoutesTest
{
    private static final int PORT = 18_461;

    private static TestApi api;

    private static TestApi.Session admin;

    private static TestApi.Session employee;

    private static String priya;

    private static String arjun;

    @BeforeAll
    static void start() throws Exception
    {
        api = TestApi.start(PORT, new JsonObject().put("http.userPerMinute", 100_000), "users", "work");

        admin = RoleMatrix.session(api, RoleMatrix.ADMIN);

        employee = RoleMatrix.session(api, RoleMatrix.EMPLOYEE);

        priya = person("priya@pulse.demo");

        arjun = person("arjun@pulse.demo");
    }

    @AfterAll
    static void stop() throws Exception
    {
        if (api != null)
        {
            api.close();
        }
    }

    @Test
    void approvalLinksPastCommitDaysWhichCountFromTheNextRead() throws Exception
    {
        String email = "priya.git@example.com";

        // commits seen before the alias existed: an unmatched tfs-git account and its commit day
        account("tfs-git", email, email, null, false);

        api.exec("INSERT INTO commit_days (account_id, commit_date, commit_count, source, external_id)"
                + " VALUES ('" + email + "', '2026-11-03', 4, 'tfs', 'tfs|" + email + "|2026-11-03')");

        assertNull(commitPerson(email), "nobody's yet");

        // Priya proposes it; a pending proposal changes nothing
        HttpResponse<Buffer> proposed = api.post("/api/v1/users/me/aliases", employee, new JsonObject().put("email", email));

        assertEquals(201, proposed.statusCode(), proposed.bodyAsString());

        assertEquals("proposed", proposed.bodyAsJsonObject().getString("status"));

        assertNull(commitPerson(email), "a proposal has no effect");

        // HR approves: the account is linked by the alias, the commit day counts for Priya, the decision is audited
        HttpResponse<Buffer> approved = api.put("/api/v1/users/aliases/" + proposed.bodyAsJsonObject().getString("id")
                + "/decision", admin, new JsonObject().put("decision", "approve"));

        assertEquals(200, approved.statusCode(), approved.bodyAsString());

        assertEquals("approved", approved.bodyAsJsonObject().getString("status"));

        assertEquals(1, approved.bodyAsJsonObject().getInteger("accountsLinked"));

        assertEquals(priya, commitPerson(email));

        assertTrue(api.queryOne("SELECT linked_by_alias FROM external_accounts WHERE tool = 'tfs-git' AND tool_account_id = '"
                + email + "'").getBoolean("linked_by_alias"));

        assertEquals(1L, api.count("SELECT count(*) FROM audit_log WHERE action = 'alias.approved'"));

        assertTrue(api.count("SELECT count(*) FROM notifications n JOIN people p ON p.user_id = n.user_id WHERE n.kind = 'alias'"
                + " AND p.id = '" + priya + "'") > 0, "Priya is notified");

        // deciding it again is refused
        assertEquals(409, api.put("/api/v1/users/aliases/" + proposed.bodyAsJsonObject().getString("id") + "/decision", admin,
                new JsonObject().put("decision", "reject")).statusCode());
    }

    @Test
    void anAliasAlreadyUsedBySomeoneElseIs409() throws Exception
    {
        String email = "shared.git@example.com";

        assertEquals(201, addAlias(arjun, email).statusCode());

        HttpResponse<Buffer> taken = addAlias(priya, email.toUpperCase());

        assertEquals(409, taken.statusCode(), taken.bodyAsString());

        assertEquals("alias_taken", taken.bodyAsJsonObject().getJsonObject("error").getString("code"));

        assertFalse(taken.bodyAsString().contains("Arjun"), "names no one");

        // another person's work e-mail is taken too
        assertEquals(409, addAlias(priya, "arjun@pulse.demo").statusCode());

        // a proposal of a held address as well
        assertEquals(409, api.post("/api/v1/users/me/aliases", employee, new JsonObject().put("email", email)).statusCode());
    }

    @Test
    void aSelfProposalForSomeoneElseIs403() throws Exception
    {
        HttpResponse<Buffer> res = api.post("/api/v1/users/me/aliases", employee,
                new JsonObject().put("email", "not.mine@example.com").put("personId", arjun));

        assertEquals(403, res.statusCode(), res.bodyAsString());

        assertEquals(0L, api.count("SELECT count(*) FROM person_email_aliases WHERE email = 'not.mine@example.com'"));
    }

    @Test
    void removingAnAliasKeepsALinkAnAdminSetByHand() throws Exception
    {
        String email = "arjun.home@example.com";

        // one account the Admin linked by hand, one unlinked: the alias links only the second
        account("tfs-git", email, email, arjun, false);

        account("tfs", "guid-arjun-home", "EXAMPLE\\arjun.home", null, false);

        api.exec("UPDATE external_accounts SET email = '" + email + "' WHERE tool_account_id = 'guid-arjun-home'");

        HttpResponse<Buffer> added = addAlias(arjun, email);

        assertEquals(201, added.statusCode(), added.bodyAsString());

        assertEquals(1, added.bodyAsJsonObject().getInteger("accountsLinked"), "the hand-linked one was linked already");

        HttpResponse<Buffer> removed = api.delete("/api/v1/users/people/" + arjun + "/aliases/"
                + added.bodyAsJsonObject().getString("id"), admin);

        assertEquals(204, removed.statusCode(), removed.bodyAsString());

        assertEquals(arjun, linkedPerson("tfs-git", email), "the hand link stays");

        assertNull(linkedPerson("tfs", "guid-arjun-home"), "the alias's link goes");
    }

    @Test
    void theProposerCannotDecideTheirOwnProposal() throws Exception
    {
        String hr = api.queryOne("SELECT id::text AS id FROM users WHERE email = 'hr@pulse.demo'").getString("id");

        String id = api.queryOne("INSERT INTO person_email_aliases (person_id, email, status, proposed_by) VALUES ('" + priya
                + "', 'self.decided@example.com', 'proposed', '" + hr + "') RETURNING id::text AS id").getString("id");

        HttpResponse<Buffer> res = api.put("/api/v1/users/aliases/" + id + "/decision", admin,
                new JsonObject().put("decision", "approve"));

        assertEquals(403, res.statusCode(), res.bodyAsString());
    }

    @Test
    void aTfsGitAccountUnderAnApprovedAliasIsLinkedOnFirstSight() throws Exception
    {
        String email = "priya.laptop@example.com";

        assertEquals(201, addAlias(priya, email).statusCode());

        // 7.2: the account appears only now, after the alias
        JsonObject row = TestApi.await(new SqlExternalAccountService(api.sql()).resolve("tfs-git",
                new JsonObject().put("accountId", email).put("login", email).put("email", email)));

        assertEquals(priya, row.getString("personId"), row.encode());

        assertTrue(api.queryOne("SELECT linked_by_alias FROM external_accounts WHERE tool = 'tfs-git' AND tool_account_id = '"
                + email + "'").getBoolean("linked_by_alias"));

        // a work e-mail still matches as before, not by alias
        JsonObject work = TestApi.await(new SqlExternalAccountService(api.sql()).resolve("tfs-git",
                new JsonObject().put("accountId", "priya@pulse.demo").put("login", "priya@pulse.demo").put("email", "priya@pulse.demo")));

        assertEquals(priya, work.getString("personId"));

        assertFalse(api.queryOne("SELECT linked_by_alias FROM external_accounts WHERE tool = 'tfs-git' AND tool_account_id = "
                + "'priya@pulse.demo'").getBoolean("linked_by_alias"));
    }

    @Test
    void anEmployeeSeesOwnAliasesAndHrSeesAPersonsList() throws Exception
    {
        assertEquals(201, api.post("/api/v1/users/me/aliases", employee, new JsonObject().put("email", "priya.list@example.com"))
                .statusCode());

        assertTrue(api.get("/api/v1/users/me/aliases", employee).bodyAsJsonObject().getJsonArray("items").stream()
                .anyMatch(a -> "priya.list@example.com".equals(((JsonObject) a).getString("email"))));

        assertTrue(api.get("/api/v1/users/people/" + priya + "/aliases", admin).bodyAsJsonObject().getJsonArray("items").stream()
                .anyMatch(a -> "proposed".equals(((JsonObject) a).getString("status"))));

        assertEquals(400, api.post("/api/v1/users/me/aliases", employee, new JsonObject().put("email", "not an email")).statusCode());
    }

    @Test
    void aDeletedPersonsAliasesAreErased() throws Exception
    {
        String sara = person("sara@pulse.demo");

        assertEquals(201, addAlias(sara, "sara.home@example.com").statusCode());

        TestApi.await(new UsersModule().erasePersonalData(api.sql(), new JsonObject().put("personId", sara)));

        assertEquals(0L, api.count("SELECT count(*) FROM person_email_aliases WHERE person_id = '" + sara + "'"));
    }

    // ------------------------------------------------------------------ helpers

    private static HttpResponse<Buffer> addAlias(String person, String email) throws Exception
    {
        return api.post("/api/v1/users/people/" + person + "/aliases", admin, new JsonObject().put("email", email));
    }

    private static String person(String email) throws Exception
    {
        return api.queryOne("SELECT p.id::text AS id FROM people p JOIN users u ON u.id = p.user_id WHERE u.email = '" + email + "'")
                .getString("id");
    }

    private static void account(String tool, String id, String login, String person, boolean bot) throws Exception
    {
        api.exec("INSERT INTO external_accounts (tool, tool_account_id, login, email, person_id, is_bot) VALUES ('" + tool + "', '"
                + id + "', '" + login.replace("\\", "\\\\") + "', " + (id.contains("@") ? "'" + id + "'" : "NULL") + ", "
                + (person == null ? "NULL" : "'" + person + "'") + ", " + bot + ")");
    }

    private static String commitPerson(String email) throws Exception
    {
        Object p = api.queryOne("SELECT person_id::text AS p FROM commit_days_with_people WHERE account_id = '" + email + "'")
                .getValue("p");

        return p == null ? null : p.toString();
    }

    private static String linkedPerson(String tool, String id) throws Exception
    {
        Object p = api.queryOne("SELECT person_id::text AS p FROM external_accounts WHERE tool = '" + tool
                + "' AND tool_account_id = '" + id + "'").getValue("p");

        return p == null ? null : p.toString();
    }
}
