package com.pulse.modules.users;

import com.pulse.platform.audit.AuditService;
import com.pulse.platform.http.ApiException;
import com.pulse.platform.module.ModuleContext;
import com.pulse.platform.policy.PolicyService;
import io.vertx.core.Future;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.pgclient.PgException;

import java.util.Objects;
import java.util.UUID;

/**
 * The department list the Admin keeps (V194). users.all (Admin) adds, renames and deletes departments and may put
 * a user in any of them; a users.team holder (Manager) is offered only their own department and may give a user
 * no other one ({@link #allowed}).
 *
 * <ul>
 *   <li>Names are trimmed, 1–120 characters, unique ignoring case (409 {@code department_name_taken}).</li>
 *   <li>A rename moves every account and profile in the department to the new name, in one transaction.</li>
 *   <li>A department someone is still in cannot be deleted (422 {@code department_in_use}): move them first.</li>
 *   <li>Every change is audited ({@code department.created}, {@code .renamed}, {@code .deleted}).</li>
 * </ul>
 */
final class DepartmentsService
{
    static final String CREATED = "department.created";

    static final String RENAMED = "department.renamed";

    static final String DELETED = "department.deleted";

    static final String MSG_NOT_ALLOWED = "You can only put users in your own department; only Admin can choose another.";

    private static final String UNIQUE_VIOLATION = "23505";

    private final ModuleContext ctx;

    DepartmentsService(ModuleContext ctx)
    {
        this.ctx = ctx;
    }

    static boolean isAdmin(JsonObject user)
    {
        return PolicyService.permissions(user).contains("users.all");
    }

    /** {@code {items: [{id, name, userCount, version}]}}. */
    Future<JsonObject> list()
    {
        return new DepartmentsRepository(ctx.sql()).all().map(items -> new JsonObject().put("items", items));
    }

    /**
     * The departments this caller may choose in the Add / Edit form: all of them for Admin, else only their own
     * (none when they have none). Resolves to {@code {departments: [name], locked}}.
     */
    Future<JsonObject> choices(JsonObject user)
    {
        DepartmentsRepository repo = new DepartmentsRepository(ctx.sql());

        if (isAdmin(user))
        {
            return repo.all().map(rows ->
            {
                JsonArray names = new JsonArray();

                rows.forEach(r -> names.add(((JsonObject) r).getString("name")));

                return new JsonObject().put("departments", names).put("locked", false);
            });
        }

        return repo.ofUser(UUID.fromString(user.getString("id"))).map(own -> new JsonObject()
                .put("departments", own == null || own.isBlank() ? new JsonArray() : new JsonArray().add(own))
                .put("locked", true)
                .put("own", own));
    }

    /**
     * The department to store for a user, checked: Admin may name any listed department (spelled as the list
     * spells it), a manager only their own; keeping the user's current department is always allowed. Empty means
     * none. Fails 400 {@code invalid_field} for a department not in the list, 403 {@code department_not_allowed}
     * for a manager naming another department.
     *
     * @param current the user's department now, null when adding
     */
    Future<String> allowed(JsonObject user, String requested, String current)
    {
        String name = requested == null ? null : requested.strip();

        if (name == null || name.isEmpty())
        {
            return Future.succeededFuture(null);
        }

        if (current != null && current.equalsIgnoreCase(name))
        {
            return Future.succeededFuture(current);
        }

        DepartmentsRepository repo = new DepartmentsRepository(ctx.sql());

        if (isAdmin(user))
        {
            return repo.byName(name).compose(row -> row == null
                    ? Future.failedFuture(ApiException.badRequest("invalid_field", "Choose a department from the list.")
                            .field("department"))
                    : Future.succeededFuture(row.getString("name")));
        }

        return repo.ofUser(UUID.fromString(user.getString("id"))).compose(own ->
                own != null && own.equalsIgnoreCase(name)
                        ? Future.succeededFuture(own)
                        : Future.failedFuture(ApiException.forbidden("department_not_allowed", MSG_NOT_ALLOWED)
                                .field("department")));
    }

    Future<JsonObject> create(JsonObject user, String name)
    {
        String trimmed = clean(name);

        if (trimmed == null)
        {
            return Future.failedFuture(nameMissing());
        }

        return ctx.sql().inTransaction(tx ->
        {
            DepartmentsRepository repo = new DepartmentsRepository(tx);

            return repo.byName(trimmed)
                    .compose(existing -> existing != null ? Future.failedFuture(nameTaken()) : repo.insert(trimmed))
                    .compose(row -> AuditService.record(tx, AuditService.entry(user, CREATED, "department", row.getString("id"),
                                    new JsonObject().put("name", trimmed)))
                            .compose(x -> repo.byId(UUID.fromString(row.getString("id")))));
        }).recover(DepartmentsService::uniqueToTaken);
    }

    Future<JsonObject> rename(JsonObject user, UUID id, String name, int expectedVersion)
    {
        String trimmed = clean(name);

        if (trimmed == null)
        {
            return Future.failedFuture(nameMissing());
        }

        return ctx.sql().inTransaction(tx ->
        {
            DepartmentsRepository repo = new DepartmentsRepository(tx);

            return repo.byId(id).compose(before ->
            {
                if (before == null)
                {
                    return Future.failedFuture(notFound());
                }

                String old = before.getString("name");

                if (Objects.equals(old, trimmed))
                {
                    return Future.succeededFuture(before);
                }

                return repo.byName(trimmed)
                        .compose(other -> other != null && !other.getString("id").equals(before.getString("id"))
                                ? Future.failedFuture(nameTaken())
                                : repo.rename(id, trimmed, expectedVersion))
                        .compose(x -> repo.moveMembers(old, trimmed))
                        .compose(moved -> AuditService.record(tx, AuditService.entry(user, RENAMED, "department", id.toString(),
                                new JsonObject().put("before", old).put("after", trimmed).put("users", moved))))
                        .compose(x -> repo.byId(id));
            });
        }).recover(DepartmentsService::uniqueToTaken);
    }

    Future<Void> delete(JsonObject user, UUID id)
    {
        return ctx.sql().inTransaction(tx ->
        {
            DepartmentsRepository repo = new DepartmentsRepository(tx);

            return repo.byId(id).compose(row ->
            {
                if (row == null)
                {
                    return Future.failedFuture(notFound());
                }

                int users = row.getInteger("userCount", 0);

                if (users > 0)
                {
                    return Future.failedFuture(ApiException.unprocessable("department_in_use",
                            users + (users == 1 ? " user is" : " users are") + " in " + row.getString("name")
                                    + ". Move them to another department first."));
                }

                return repo.delete(id)
                        .compose(x -> AuditService.record(tx, AuditService.entry(user, DELETED, "department", id.toString(),
                                new JsonObject().put("name", row.getString("name")))))
                        .mapEmpty();
            });
        });
    }

    private static String clean(String name)
    {
        String trimmed = name == null ? "" : name.strip();

        return trimmed.isEmpty() ? null : trimmed;
    }

    private static <T> Future<T> uniqueToTaken(Throwable e)
    {
        return Future.failedFuture(e instanceof PgException pg && UNIQUE_VIOLATION.equals(pg.getSqlState()) ? nameTaken() : e);
    }

    private static ApiException nameMissing()
    {
        return ApiException.badRequest("invalid_field", "Enter a department name.").field("name");
    }

    private static ApiException nameTaken()
    {
        return ApiException.conflict("department_name_taken", "A department with this name already exists.").field("name");
    }

    private static ApiException notFound()
    {
        return ApiException.notFound("not_found", "This department no longer exists.");
    }
}
