package com.pulse.modules.users;

import com.pulse.testsupport.RoleMatrix;
import com.pulse.testsupport.TestApi;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.client.HttpResponse;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The department list (V194, {@link DepartmentsService}) through the real server with the demo seed: Admin adds,
 * renames and deletes departments and may put a user in any of them; a manager (rahul@, Engineering · Platform) is
 * offered only their own department and is refused any other. Each test works on departments and accounts it
 * creates, under a unique suffix, so the tests do not depend on each other's order.
 */
class DepartmentsRoutesTest
{
    private static final int PORT = 18_152;

    private static final String OWN = "Engineering · Platform";

    private static TestApi api;

    private static TestApi.Session admin;

    private static TestApi.Session manager;

    @BeforeAll
    static void start() throws Exception
    {
        api = TestApi.start(PORT, null);

        admin = RoleMatrix.session(api, RoleMatrix.ADMIN);
        manager = RoleMatrix.session(api, RoleMatrix.MANAGER);
    }

    @AfterAll
    static void stop() throws Exception
    {
        if (api != null)
        {
            api.close();
        }
    }

    private static String unique(String name)
    {
        return name + " " + UUID.randomUUID().toString().substring(0, 8);
    }

    private static JsonObject addDepartment(String name) throws Exception
    {
        HttpResponse<Buffer> res = api.post("/api/v1/users/departments", admin, new JsonObject().put("name", name));

        assertEquals(201, res.statusCode(), res.bodyAsString());

        return res.bodyAsJsonObject();
    }

    private static HttpResponse<Buffer> addUser(TestApi.Session session, String department) throws Exception
    {
        JsonObject body = new JsonObject()
                .put("name", "Dept Test")
                .put("email", "dept." + UUID.randomUUID().toString().substring(0, 8) + "@pulse.demo");

        if (department != null)
        {
            body.put("department", department);
        }

        return api.post("/api/v1/users/items", session, body);
    }

    @Test
    void theSeedsDepartmentsAreListedForAdminWithTheirUserCounts() throws Exception
    {
        HttpResponse<Buffer> res = api.get("/api/v1/users/departments", admin);

        assertEquals(200, res.statusCode());

        JsonObject platform = res.bodyAsJsonObject().getJsonArray("items").stream().map(JsonObject.class::cast)
                .filter(d -> OWN.equals(d.getString("name"))).findFirst().orElseThrow();

        assertTrue(platform.getInteger("userCount") >= 9, platform.encode());

        assertEquals(403, api.get("/api/v1/users/departments", manager).statusCode(), "the list is Admin's");
        assertEquals(403, api.post("/api/v1/users/departments", manager, new JsonObject().put("name", "X")).statusCode());
    }

    @Test
    void aManagersFormOffersOnlyTheirOwnDepartmentAndAdminsAll() throws Exception
    {
        JsonObject mine = api.get("/api/v1/users/options", manager).bodyAsJsonObject();

        assertEquals(new JsonArray().add(OWN), mine.getJsonArray("departments"));
        assertTrue(mine.getBoolean("departmentLocked"));

        JsonObject all = api.get("/api/v1/users/options", admin).bodyAsJsonObject();

        assertFalse(all.getBoolean("departmentLocked"));
        assertTrue(all.getJsonArray("departments").contains(OWN));
        assertTrue(all.getJsonArray("departments").contains("QA"));
    }

    @Test
    void aManagerAddsUsersOnlyToTheirOwnDepartment() throws Exception
    {
        HttpResponse<Buffer> own = addUser(manager, OWN);

        assertEquals(201, own.statusCode(), own.bodyAsString());
        assertEquals(OWN, own.bodyAsJsonObject().getString("department"));

        HttpResponse<Buffer> other = addUser(manager, "QA");

        assertEquals(403, other.statusCode(), other.bodyAsString());
        assertEquals("department_not_allowed", TestApi.error(other).getString("code"));

        // and cannot move one of their users to another department either
        JsonObject added = own.bodyAsJsonObject();

        HttpResponse<Buffer> move = api.put("/api/v1/users/items/" + added.getString("id"), manager,
                new JsonObject().put("department", "QA").put("version", added.getInteger("version")));

        assertEquals(403, move.statusCode(), move.bodyAsString());
    }

    @Test
    void adminPutsAUserInAnyListedDepartmentButNoUnknownOne() throws Exception
    {
        HttpResponse<Buffer> qa = addUser(admin, "qa");

        assertEquals(201, qa.statusCode(), qa.bodyAsString());
        assertEquals("QA", qa.bodyAsJsonObject().getString("department"), "stored as the list spells it");

        HttpResponse<Buffer> unknown = addUser(admin, unique("Nowhere"));

        assertEquals(400, unknown.statusCode());
        assertEquals("department", TestApi.error(unknown).getString("field"));
    }

    @Test
    void adminAddsRenamesAndDeletesADepartment() throws Exception
    {
        String name = unique("Research");

        JsonObject dept = addDepartment(name);

        assertEquals(0, dept.getInteger("userCount"));

        HttpResponse<Buffer> taken = api.post("/api/v1/users/departments", admin, new JsonObject().put("name", name.toUpperCase()));

        assertEquals(409, taken.statusCode(), "unique ignoring case");

        HttpResponse<Buffer> member = addUser(admin, name);

        assertEquals(201, member.statusCode(), member.bodyAsString());

        String renamed = unique("Applied Research");

        HttpResponse<Buffer> rename = api.put("/api/v1/users/departments/" + dept.getString("id"), admin,
                new JsonObject().put("name", renamed).put("version", dept.getInteger("version")));

        assertEquals(200, rename.statusCode(), rename.bodyAsString());
        assertEquals(1, rename.bodyAsJsonObject().getInteger("userCount"), "its user moved with it");
        assertEquals(renamed, api.queryOne("SELECT department FROM users WHERE id = '"
                + member.bodyAsJsonObject().getString("id") + "'").getString("department"));

        HttpResponse<Buffer> inUse = api.delete("/api/v1/users/departments/" + dept.getString("id"), admin);

        assertEquals(422, inUse.statusCode());
        assertEquals("department_in_use", TestApi.error(inUse).getString("code"));

        api.exec("UPDATE users SET department = NULL WHERE id = '" + member.bodyAsJsonObject().getString("id") + "'");

        assertEquals(204, api.delete("/api/v1/users/departments/" + dept.getString("id"), admin).statusCode());
        assertEquals(0, api.count("SELECT count(*) FROM departments WHERE id = '" + dept.getString("id") + "'"));
        assertEquals(3, api.count("SELECT count(*) FROM audit_log WHERE target_id = '" + dept.getString("id")
                + "' AND action LIKE 'department.%'"));
    }
}
