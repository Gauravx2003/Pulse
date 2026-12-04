package com.pulse.modules.users;

import com.pulse.platform.db.SqlExecutor;
import com.pulse.platform.module.ModuleContext;
import com.pulse.platform.module.PulseModule;
import io.vertx.core.Future;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.Router;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Users and Roles &amp; permissions (Track 1, task 5.1), and people's e-mail aliases (change tfs-live-connector 7). Uses the platform tables (users, roles,
 * role_permissions, people, reporting_lines; V130 adds the lifecycle columns and the deletion record) and
 * the platform audit events for users and roles. It adds two separation-of-duties actions: nobody edits
 * or deletes their own account through the directory.
 */
public class UsersModule implements PulseModule
{
    @Override
    public String id()
    {
        return "users";
    }

    /** The refused self-edit and self-delete, and the department list's changes, are audited under these names. */
    @Override
    public List<String> auditEvents()
    {
        return List.of(UsersService.ACTION_EDIT, UsersService.ACTION_DELETE, DepartmentsService.CREATED,
                DepartmentsService.RENAMED, DepartmentsService.DELETED, AliasService.ADDED, AliasService.REMOVED,
                AliasService.PROPOSED, AliasService.APPROVED, AliasService.REJECTED);
    }

    /** A deleted person's e-mail aliases (change tfs-live-connector 7.1): personal addresses, so they go. */
    @Override
    public Future<Void> erasePersonalData(SqlExecutor tx, JsonObject subject)
    {
        String personId = subject.getString("personId");

        return personId == null ? Future.succeededFuture() : AliasService.erase(tx, UUID.fromString(personId));
    }

    @Override
    public Map<String, String> selfRefusedActions()
    {
        return Map.of(
                UsersService.ACTION_EDIT, "You can't edit your own account here. Ask another admin.",
                UsersService.ACTION_DELETE, "You can't delete your own account.");
    }

    @Override
    public void routes(Router router, ModuleContext ctx)
    {
        new UsersRoutes(ctx).mount(router);
    }
}
