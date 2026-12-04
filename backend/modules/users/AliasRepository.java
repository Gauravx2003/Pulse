package com.pulse.modules.users;

import com.pulse.platform.db.BaseRepository;
import com.pulse.platform.db.SqlExecutor;
import io.vertx.core.Future;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Tuple;

import java.util.UUID;

/**
 * E-mail aliases of people ({@code person_email_aliases}, V196; change tfs-live-connector, task 7.1, design.md decision
 * 7) and the tool-account links an approved alias makes ({@code external_accounts.linked_by_alias}). SQL only; the
 * rules are {@link AliasService}'s.
 */
final class AliasRepository extends BaseRepository
{
    private static final String COLUMNS = """
            a.id, a.person_id AS "personId", a.email, a.status, a.reason,
            a.proposed_by AS "proposedBy", pu.name AS "proposedByName",
            a.decided_by AS "decidedBy", du.name AS "decidedByName",
            to_char(a.decided_at AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS"Z"') AS "decidedAt",
            to_char(a.created_at AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS"Z"') AS "createdAt",
            a.version""";

    private static final String FROM = " FROM person_email_aliases a"
            + " LEFT JOIN users pu ON pu.id = a.proposed_by"
            + " LEFT JOIN users du ON du.id = a.decided_by";

    AliasRepository(SqlExecutor sql)
    {
        super(sql);
    }

    /** A person's aliases, proposals included, newest first. */
    Future<JsonArray> ofPerson(UUID personId)
    {
        return queryList("SELECT " + COLUMNS + FROM + " WHERE a.person_id = $1 ORDER BY a.created_at DESC, a.id",
                Tuple.of(personId));
    }

    Future<JsonObject> byId(UUID id)
    {
        return queryOne("SELECT " + COLUMNS + FROM + " WHERE a.id = $1", Tuple.of(id));
    }

    /** The alias row holding this e-mail, ignoring case, whatever its person or status; null when none. */
    Future<JsonObject> byEmail(String email)
    {
        return queryOne("SELECT " + COLUMNS + FROM + " WHERE lower(a.email) = lower($1)", Tuple.of(email));
    }

    /** The person whose work e-mail (their account's) this is, ignoring case; null when none. */
    Future<JsonObject> workEmailOwner(String email)
    {
        return queryOne("""
                SELECT p.id::text AS "personId" FROM people p JOIN users u ON u.id = p.user_id
                WHERE lower(u.email) = lower($1) AND u.deleted_at IS NULL LIMIT 1""", Tuple.of(email));
    }

    /** The person of a user account; null when the user has no performance profile. */
    Future<JsonObject> personOfUser(UUID userId)
    {
        return queryOne("SELECT id::text AS \"personId\" FROM people WHERE user_id = $1", Tuple.of(userId));
    }

    /** The user account of a person, for the notice; null when the person has none. */
    Future<JsonObject> userOfPerson(UUID personId)
    {
        return queryOne("SELECT user_id::text AS \"userId\", name FROM people WHERE id = $1", Tuple.of(personId));
    }

    /** Inserts an alias: approved (added by HR, decided at once) or proposed. Resolves to its id. */
    Future<UUID> insert(UUID personId, String email, String status, UUID proposedBy, UUID decidedBy, String reason)
    {
        return queryOne("""
                INSERT INTO person_email_aliases (person_id, email, status, proposed_by, decided_by, decided_at, reason)
                VALUES ($1, $2, $3, $4, $5, CASE WHEN $3 = 'proposed' THEN NULL ELSE now() END, $6)
                RETURNING id""", Tuple.of(personId, email, status, proposedBy, decidedBy, reason))
                .map(row -> UUID.fromString(row.getString("id")));
    }

    /** Decides a proposal; resolves to the rows changed (0 when it was already decided or is gone). */
    Future<Integer> decide(UUID id, String status, UUID decidedBy, String reason)
    {
        return execute("""
                UPDATE person_email_aliases
                SET status = $2, decided_by = $3, decided_at = now(), reason = COALESCE($4, reason),
                    updated_at = now(), version = version + 1
                WHERE id = $1 AND status = 'proposed'""", Tuple.of(id, status, decidedBy, reason));
    }

    Future<Integer> delete(UUID id)
    {
        return execute("DELETE FROM person_email_aliases WHERE id = $1", Tuple.of(id));
    }

    /**
     * Links to the person every tool account that reports this e-mail and is linked to nobody, marking the link as the
     * alias's. For a {@code tfs-git} account the account id is the e-mail itself. Resolves to the accounts linked.
     */
    Future<Integer> linkAccounts(UUID personId, String email)
    {
        return execute("""
                UPDATE external_accounts SET person_id = $1, linked_by_alias = true, updated_at = now()
                WHERE person_id IS NULL AND NOT is_bot
                  AND (lower(email) = lower($2) OR (tool = 'tfs-git' AND lower(tool_account_id) = lower($2)))""",
                Tuple.of(personId, email));
    }

    /** Unlinks only the accounts this alias linked; a link an Admin set by hand stays. Resolves to the count. */
    Future<Integer> unlinkAccounts(UUID personId, String email)
    {
        return execute("""
                UPDATE external_accounts SET person_id = NULL, linked_by_alias = false, updated_at = now()
                WHERE person_id = $1 AND linked_by_alias
                  AND (lower(email) = lower($2) OR (tool = 'tfs-git' AND lower(tool_account_id) = lower($2)))""",
                Tuple.of(personId, email));
    }

    /** Every alias of a deleted person (privacy-retention erasure); the accounts are erased by their own hook. */
    Future<Integer> deleteForPerson(UUID personId)
    {
        return execute("DELETE FROM person_email_aliases WHERE person_id = $1", Tuple.of(personId));
    }
}
