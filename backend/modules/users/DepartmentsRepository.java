package com.pulse.modules.users;

import com.pulse.platform.db.BaseRepository;
import com.pulse.platform.db.SqlExecutor;
import io.vertx.core.Future;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Tuple;

import java.util.UUID;

/** SQL of the department list (V194): the departments, how many live accounts each holds, and renames. */
final class DepartmentsRepository extends BaseRepository
{
    private static final String ROW = "SELECT d.id, d.name, d.version, "
            + "(SELECT count(*) FROM users u WHERE lower(u.department) = lower(d.name) AND u.deleted_at IS NULL)::int AS \"userCount\" "
            + "FROM departments d";

    DepartmentsRepository(SqlExecutor sql)
    {
        super(sql);
    }

    /** Every department by name, with its user count. */
    Future<JsonArray> all()
    {
        return queryList(ROW + " ORDER BY lower(d.name)", Tuple.tuple());
    }

    Future<JsonObject> byId(UUID id)
    {
        return queryOne(ROW + " WHERE d.id = $1", Tuple.of(id));
    }

    /** The department of that name, ignoring case and outer spaces, or null. */
    Future<JsonObject> byName(String name)
    {
        return queryOne(ROW + " WHERE lower(d.name) = lower(btrim($1))", Tuple.of(name));
    }

    Future<JsonObject> insert(String name)
    {
        return queryOne("INSERT INTO departments (name) VALUES ($1) RETURNING id", Tuple.of(name));
    }

    Future<JsonObject> rename(UUID id, String name, int expectedVersion)
    {
        return updateVersioned("departments", "name = $1", Tuple.of(name), id, expectedVersion);
    }

    /** Moves every account and profile from the old name to the new one; resolves to the accounts moved. */
    Future<Integer> moveMembers(String from, String to)
    {
        return execute("UPDATE people SET department = $2, updated_at = now() WHERE lower(department) = lower($1)",
                Tuple.of(from, to))
                .compose(x -> execute("UPDATE users SET department = $2, updated_at = now() WHERE lower(department) = lower($1)",
                        Tuple.of(from, to)));
    }

    Future<Integer> delete(UUID id)
    {
        return execute("DELETE FROM departments WHERE id = $1", Tuple.of(id));
    }

    /** The department of an account, or null. */
    Future<String> ofUser(UUID userId)
    {
        return queryOne("SELECT department FROM users WHERE id = $1", Tuple.of(userId))
                .map(row -> row == null ? null : row.getString("department"));
    }
}
