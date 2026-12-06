package com.pulse.modules.work;

import com.pulse.platform.db.BaseRepository;
import com.pulse.platform.db.SqlExecutor;
import io.vertx.core.Future;
import io.vertx.core.json.JsonArray;
import io.vertx.sqlclient.Tuple;

import java.util.UUID;

/**
 * Reads of {@link BuildHealthActionProvider} (change tfs-build-attribution-and-pr-cleanup, task 5.1): open build
 * disputes and the TFS test-results scope warning. SQL only.
 */
final class BuildActionRepository extends BaseRepository
{
    /** The connector's warning code when the token lacks Test Management (Read) ({@code TfsConnector.TESTS_UNREADABLE}). */
    static final String TESTS_UNREADABLE = "tfs_test_results_unreadable";

    BuildActionRepository(SqlExecutor sql)
    {
        super(sql);
    }

    /**
     * Open disputes on PR builds, oldest first: {@code [{build, prId, number, title, authorId, authorName}]}. With
     * {@code everyone} (all.view) all of them, else those whose author's current direct manager is {@code manager};
     * never the user's own PRs ({@code personId}).
     */
    Future<JsonArray> openDisputes(boolean everyone, UUID manager, UUID personId)
    {
        return queryList("""
                SELECT d.build_external_id AS build, p.id AS "prId", p.number, p.title, p.author_id AS "authorId",
                       a.name AS "authorName"
                FROM build_disputes d
                JOIN build_runs b ON b.source = d.build_source AND b.external_id = d.build_external_id
                JOIN pull_requests_with_people p ON p.id = b.pull_request_id
                LEFT JOIN people a ON a.id = p.author_id
                WHERE d.state = 'open'
                  AND p.author_id IS DISTINCT FROM $3
                  AND ($1 OR EXISTS (SELECT 1 FROM reporting_lines rl JOIN people x ON x.user_id = rl.user_id
                                     WHERE x.id = p.author_id AND rl.manager_id = $2 AND rl.valid_to IS NULL))
                ORDER BY d.raised_at, d.id""", Tuple.of(everyone, manager, personId));
    }

    /**
     * The live connections whose last saved test warned that test results can't be read, and that no sync has read a
     * failed test since (a sync that stores one clears the warning): {@code [{tool}]}.
     */
    Future<JsonArray> testsUnreadable()
    {
        return queryList("""
                SELECT c.tool FROM integration_connections c
                WHERE c.tool = 'tfs' AND c.state = 'connected'
                  AND c.test_warnings @> jsonb_build_array(jsonb_build_object('code', $1::text))
                  AND NOT EXISTS (SELECT 1 FROM build_test_failures t WHERE t.source = c.tool AND t.synced_at > c.updated_at)
                ORDER BY c.tool""", Tuple.of(TESTS_UNREADABLE));
    }
}
