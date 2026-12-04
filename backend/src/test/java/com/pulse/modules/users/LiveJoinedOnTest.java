package com.pulse.modules.users;

import com.pulse.platform.module.ModuleRegistry;
import com.pulse.platform.module.PulseModule;
import com.pulse.testsupport.RoleMatrix;
import com.pulse.testsupport.TestApi;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.client.HttpResponse;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Joining dates of Employees added in Pulse: without a date a new profile has none (no "not here yet" days),
 * and linking a tool account, by hand or by email when the profile is created, pulls the date back to the
 * account's earliest live activity, so the history it brings shows at once.
 */
class LiveJoinedOnTest
{
    private static final int PORT = 18_249;

    private static TestApi api;

    private static TestApi.Session admin;

    @BeforeAll
    static void start() throws Exception
    {
        api = TestApi.start(PORT, new JsonObject().put("http.userPerMinute", 100_000).put("calc.closePeriods", false),
                productModules());

        admin = RoleMatrix.session(api, RoleMatrix.ADMIN);
    }

    @AfterAll
    static void stop() throws Exception
    {
        if (api != null)
        {
            api.close();
        }
    }

    private static String addEmployee(String name, String email) throws Exception
    {
        String role = api.queryOne("SELECT id FROM roles WHERE name = 'Employee' AND built_in").getString("id");

        HttpResponse<Buffer> res = api.post("/api/v1/users/items", admin, new JsonObject().put("name", name).put("email", email)
                .put("roleId", role).put("title", "Engineer").put("department", "Engineering · Platform").put("level", "L2"));

        assertEquals(201, res.statusCode(), res.bodyAsString());

        return res.bodyAsJsonObject().getString("id");
    }

    private static String joinedOn(String email) throws Exception
    {
        return api.queryOne("SELECT p.joined_on::text AS d FROM people p JOIN users u ON u.id = p.user_id WHERE u.email = '"
                + email + "'").getString("d");
    }

    /** A Jira account with one issue and its own status change at {@code at}; returns the account id. */
    private static String account(String login, String email, String at) throws Exception
    {
        String id = api.queryOne("INSERT INTO external_accounts (tool, tool_account_id, login, display_name, email) VALUES "
                + "('jira', '" + login + "', '" + login + "', '" + login + "', " + (email == null ? "NULL" : "'" + email + "'")
                + ") RETURNING id::text AS id").getString("id");

        String key = "JOIN-" + login.hashCode();

        api.exec("INSERT INTO issues (key, summary, status, source, external_id, synced_at, html_url, assignee_account_id) VALUES ('"
                + key + "', 'Joined-on fixture', 'In Progress', 'jira', '" + key + "', now(), 'http://jira.test/browse/" + key
                + "', '" + login + "')");

        api.exec("INSERT INTO issue_events (issue_id, occurred_at, kind, field, from_value, to_value, actor_name, summary, source,"
                + " external_id, synced_at, actor_account_id) SELECT id, '" + at + "', 'transition', 'status', 'To Do',"
                + " 'In Progress', '" + login + "', 'Status → In Progress', 'jira', '" + key + "|h0.0', now(), '" + login
                + "' FROM issues WHERE external_id = '" + key + "'");

        return id;
    }

    private static void link(String accountId, String email) throws Exception
    {
        String person = api.queryOne("SELECT p.id::text AS id FROM people p JOIN users u ON u.id = p.user_id WHERE u.email = '"
                + email + "'").getString("id");

        HttpResponse<Buffer> res = api.put("/api/v1/integrations/accounts/" + accountId + "/link", admin,
                new JsonObject().put("personId", person));

        assertEquals(200, res.statusCode(), res.bodyAsString());
    }

    @Test
    void aManualLinkPullsAnOpenOrLaterJoiningDateBackToTheFirstActivity() throws Exception
    {
        addEmployee("Neel Joshi", "neel.j@pulse.demo");

        assertNull(joinedOn("neel.j@pulse.demo"), "no date given: no \"not here yet\" days");

        // 23:30 UTC on 9 March is 10 March in the company's time zone
        link(account("neel.j", null, "2025-03-09 23:30+00"), "neel.j@pulse.demo");

        assertEquals("2025-03-10", joinedOn("neel.j@pulse.demo"));

        // a later account never moves the date forward; an earlier one moves it back again
        link(account("neel.old", null, "2025-06-01 10:00+05:30"), "neel.j@pulse.demo");

        assertEquals("2025-03-10", joinedOn("neel.j@pulse.demo"));

        link(account("neel.older", null, "2024-11-05 10:00+05:30"), "neel.j@pulse.demo");

        assertEquals("2024-11-05", joinedOn("neel.j@pulse.demo"));
    }

    @Test
    void aNewEmployeeLinkedByEmailStartsOnTheirFirstActivity() throws Exception
    {
        account("asha.v", "Asha.V@Pulse.Demo", "2025-05-02 11:00+05:30");

        addEmployee("Asha Varma", "asha.v@pulse.demo");

        assertEquals("2025-05-02", joinedOn("asha.v@pulse.demo"));
    }

    @Test
    void aBotsEventsDoNotCountAsActivity() throws Exception
    {
        String bot = account("ci.bot", null, "2023-01-01 10:00+05:30");

        api.exec("UPDATE external_accounts SET is_bot = true WHERE id = '" + bot + "'");

        addEmployee("Omar Shaikh", "omar.s@pulse.demo");

        api.exec("UPDATE external_accounts SET person_id = (SELECT p.id FROM people p JOIN users u ON u.id = p.user_id "
                + "WHERE u.email = 'omar.s@pulse.demo') WHERE id = '" + bot + "'");

        link(account("omar.s", null, "2025-07-07 10:00+05:30"), "omar.s@pulse.demo");

        assertEquals("2025-07-07", joinedOn("omar.s@pulse.demo"));
    }

    private static String[] productModules()
    {
        return ModuleRegistry.discover().modules().stream()
                .filter(m -> Files.isDirectory(Path.of("modules", m.id())))
                .map(PulseModule::id)
                .toArray(String[]::new);
    }
}
