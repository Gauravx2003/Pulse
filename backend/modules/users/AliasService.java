package com.pulse.modules.users;

import com.pulse.platform.audit.AuditService;
import com.pulse.platform.db.SqlExecutor;
import com.pulse.platform.http.ApiException;
import com.pulse.platform.module.ModuleContext;
import com.pulse.platform.policy.PolicyService;
import io.vertx.core.Future;
import io.vertx.core.json.JsonObject;
import io.vertx.pgclient.PgException;

import java.util.Locale;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * E-mail aliases (change tfs-live-connector, task 7.1, design.md decision 7; spec admin/integrations-connectors
 * "E-mail aliases" and "Alias proposals"). A person may commit under several e-mails, such as a work address and a
 * personal Git address.
 *
 * <ul>
 *   <li><b>HR</b> ({@code users.all}) adds and removes aliases. An added alias is approved at once.</li>
 *   <li><b>An employee</b> proposes an alias for their own person only (403 otherwise). It stays {@code proposed},
 *       with no effect on any figure, until HR decides.</li>
 *   <li><b>A decision</b> is made by a {@code users.all} holder who is not the proposer (403), on a proposal only
 *       (409 {@code alias_decided} otherwise).</li>
 *   <li><b>Approving</b> (or adding) links every unlinked tool account with that e-mail to the person, marked
 *       {@code linked_by_alias}, so past commits count from the next read. <b>Rejecting or removing</b> unlinks only
 *       those accounts; a link an Admin set by hand stays.</li>
 *   <li>An e-mail is unique across people: an alias already held, or another person's work e-mail, is refused with
 *       409 {@code alias_taken}, naming no one.</li>
 *   <li>Every change is audited; the person is notified of an alias added, and the proposer of the decision.</li>
 * </ul>
 * Each operation runs in one transaction.
 */
final class AliasService
{
    static final String ADDED = "alias.added";

    static final String REMOVED = "alias.removed";

    static final String PROPOSED = "alias.proposed";

    static final String APPROVED = "alias.approved";

    static final String REJECTED = "alias.rejected";

    /** The notice kind of an alias change. */
    static final String NOTICE = "alias";

    private static final String UNIQUE_VIOLATION = "23505";

    /** Something that reads as one e-mail address: no spaces, one @, a dot in the domain. */
    private static final Pattern EMAIL = Pattern.compile("^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$");

    private final ModuleContext ctx;

    AliasService(ModuleContext ctx)
    {
        this.ctx = ctx;
    }

    /** {@code {items: [alias]}} of a person, proposals and rejected ones included. */
    Future<JsonObject> list(UUID personId)
    {
        return new AliasRepository(ctx.sql()).ofPerson(personId).map(items -> new JsonObject().put("items", items));
    }

    /** The signed-in user's own aliases and proposals; an empty list for an account with no performance profile. */
    Future<JsonObject> mine(JsonObject user)
    {
        AliasRepository repo = new AliasRepository(ctx.sql());

        return repo.personOfUser(userId(user)).compose(person -> person == null
                ? Future.succeededFuture(new JsonObject().put("items", new io.vertx.core.json.JsonArray()))
                : list(UUID.fromString(person.getString("personId"))));
    }

    /** HR adds an approved alias to a person and links the accounts that already report it. */
    Future<JsonObject> add(JsonObject user, UUID personId, String email, String reason)
    {
        String address;

        try
        {
            address = clean(email);
        }
        catch (ApiException e)
        {
            return Future.failedFuture(e);
        }

        return ctx.sql().inTransaction(tx ->
        {
            AliasRepository repo = new AliasRepository(tx);

            return repo.userOfPerson(personId).compose(person ->
            {
                if (person == null)
                {
                    return Future.failedFuture(ApiException.notFound("person_not_found", "No such person."));
                }

                return free(repo, address, personId)
                        .compose(v -> repo.insert(personId, address, "approved", userId(user), userId(user), reason))
                        .compose(id -> repo.linkAccounts(personId, address).compose(linked ->
                                AuditService.record(tx, AuditService.entry(user, ADDED, "person", personId.toString(),
                                                new JsonObject().put("aliasId", id.toString()).put("accountsLinked", linked)))
                                        .compose(x -> notify(tx, person.getString("userId"),
                                                "An e-mail alias was added to your account. Activity under it now counts for you."))
                                        .compose(x -> repo.byId(id))
                                        .map(row -> row.put("accountsLinked", linked))));
            });
        }).recover(AliasService::uniqueToTaken);
    }

    /** HR removes an alias; the accounts it linked are unlinked, links made by hand stay. */
    Future<Void> remove(JsonObject user, UUID personId, UUID aliasId)
    {
        return ctx.sql().inTransaction(tx ->
        {
            AliasRepository repo = new AliasRepository(tx);

            return repo.byId(aliasId).compose(alias ->
            {
                if (alias == null || !personId.toString().equals(alias.getString("personId")))
                {
                    return Future.failedFuture(notFound());
                }

                return repo.unlinkAccounts(personId, alias.getString("email"))
                        .compose(unlinked -> repo.delete(aliasId).compose(n -> AuditService.record(tx,
                                AuditService.entry(user, REMOVED, "person", personId.toString(),
                                        new JsonObject().put("aliasId", aliasId.toString()).put("accountsUnlinked", unlinked)))));
            });
        });
    }

    /**
     * An employee proposes an alias for their own person. {@code personId}, when given, must be their own (403
     * {@code alias_not_own}); an account with no performance profile has nothing to propose for (422).
     */
    Future<JsonObject> propose(JsonObject user, String requestedPersonId, String email, String reason)
    {
        String address;

        try
        {
            address = clean(email);
        }
        catch (ApiException e)
        {
            return Future.failedFuture(e);
        }

        return ctx.sql().inTransaction(tx ->
        {
            AliasRepository repo = new AliasRepository(tx);

            return repo.personOfUser(userId(user)).compose(own ->
            {
                if (requestedPersonId != null && (own == null || !requestedPersonId.equals(own.getString("personId"))))
                {
                    return Future.failedFuture(ApiException.forbidden("alias_not_own",
                            "You can propose an e-mail alias for your own account only."));
                }

                if (own == null)
                {
                    return Future.failedFuture(ApiException.unprocessable("no_profile",
                            "Your account has no performance profile to add an alias to."));
                }

                UUID personId = UUID.fromString(own.getString("personId"));

                return free(repo, address, personId)
                        .compose(v -> repo.insert(personId, address, "proposed", userId(user), null, reason))
                        .compose(id -> AuditService.record(tx, AuditService.entry(user, PROPOSED, "person", personId.toString(),
                                        new JsonObject().put("aliasId", id.toString())))
                                .compose(x -> repo.byId(id)));
            });
        }).recover(AliasService::uniqueToTaken);
    }

    /**
     * A {@code users.all} holder approves or rejects a proposal. The proposer may not decide their own (403
     * {@code alias_self_decision}); a decided alias cannot be decided again (409 {@code alias_decided}).
     */
    Future<JsonObject> decide(JsonObject user, UUID aliasId, boolean approve, String reason)
    {
        return ctx.sql().inTransaction(tx ->
        {
            AliasRepository repo = new AliasRepository(tx);

            return repo.byId(aliasId).compose(alias ->
            {
                if (alias == null)
                {
                    return Future.failedFuture(notFound());
                }

                if (user.getString("id").equals(alias.getString("proposedBy")))
                {
                    return Future.failedFuture(ApiException.forbidden("alias_self_decision",
                            "You can't decide your own proposal. Ask another admin."));
                }

                if (!"proposed".equals(alias.getString("status")))
                {
                    return Future.failedFuture(ApiException.conflict("alias_decided", "This proposal was already decided."));
                }

                UUID personId = UUID.fromString(alias.getString("personId"));

                String email = alias.getString("email");

                return repo.decide(aliasId, approve ? "approved" : "rejected", userId(user), reason).compose(changed ->
                {
                    if (changed == 0)
                    {
                        return Future.failedFuture(ApiException.conflict("alias_decided", "This proposal was already decided."));
                    }

                    Future<Integer> links = approve ? repo.linkAccounts(personId, email) : Future.succeededFuture(0);

                    return links.compose(linked -> AuditService.record(tx, AuditService.entry(user, approve ? APPROVED : REJECTED,
                                    "person", personId.toString(), new JsonObject().put("aliasId", aliasId.toString())
                                            .put("accountsLinked", linked)))
                            .compose(x -> notify(tx, alias.getString("proposedBy"), approve
                                    ? "Your proposed e-mail alias was approved. Activity under it now counts for you."
                                    : "Your proposed e-mail alias was not approved."))
                            .compose(x -> repo.byId(aliasId))
                            .map(row -> row.put("accountsLinked", linked)));
                });
            });
        });
    }

    /** Privacy-retention erasure of a deleted person: their aliases go. */
    static Future<Void> erase(SqlExecutor tx, UUID personId)
    {
        return new AliasRepository(tx).deleteForPerson(personId).mapEmpty();
    }

    // ------------------------------------------------------------------ helpers

    /** Refuses an address another person holds, as an alias (any status) or as their work e-mail. */
    private static Future<Void> free(AliasRepository repo, String email, UUID personId)
    {
        return repo.byEmail(email).compose(alias ->
        {
            if (alias != null)
            {
                return Future.failedFuture(taken());
            }

            return repo.workEmailOwner(email).compose(owner -> owner != null
                    ? Future.failedFuture(personId.toString().equals(owner.getString("personId"))
                            ? ApiException.unprocessable("alias_is_work_email", "This is already the person's work e-mail.").field("email")
                            : taken())
                    : Future.succeededFuture());
        });
    }

    private Future<Void> notify(SqlExecutor tx, String userId, String text)
    {
        if (userId == null)
        {
            return Future.succeededFuture();
        }

        return ctx.notifications().notify(tx, new JsonObject().put("userId", userId).put("kind", NOTICE).put("text", text)
                .put("link", "/profile")).mapEmpty();
    }

    /** The trimmed, lower-case address; 400 when it does not read as one e-mail. */
    static String clean(String email)
    {
        String address = email == null ? "" : email.strip().toLowerCase(Locale.ROOT);

        if (address.length() > 254 || !EMAIL.matcher(address).matches())
        {
            throw ApiException.badRequest("invalid_field", "Enter one e-mail address.").field("email");
        }

        return address;
    }

    private static UUID userId(JsonObject user)
    {
        return UUID.fromString(user.getString("id"));
    }

    static boolean isAdmin(JsonObject user)
    {
        return PolicyService.permissions(user).contains("users.all");
    }

    private static ApiException taken()
    {
        return ApiException.conflict("alias_taken", "This e-mail address already belongs to someone.").field("email");
    }

    private static ApiException notFound()
    {
        return ApiException.notFound("alias_not_found", "No such alias.");
    }

    private static <T> Future<T> uniqueToTaken(Throwable e)
    {
        return Future.failedFuture(e instanceof PgException pg && UNIQUE_VIOLATION.equals(pg.getSqlState()) ? taken() : e);
    }
}
