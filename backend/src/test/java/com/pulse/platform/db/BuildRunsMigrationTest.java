package com.pulse.platform.db;

import com.pulse.modules.work.WorkModule;
import com.pulse.platform.ingest.IngestService;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.pgclient.PgPool;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowSet;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static com.pulse.platform.db.TestDb.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * V389 (change tfs-build-attribution-and-pr-cleanup, task 1.1): the build evidence tables and the Dispute / Keep / Remove
 * table. On a fresh database V389 runs before V399; on one that already has V399 it is applied out of order. Either
 * way the three ingest tables take a batch through {@link IngestService} (as pulse_app), the view resolves the
 * requesting person, and build_disputes is app-owned. Fixtures are anonymized: Person A and B, ABC-n keys.
 */
class BuildRunsMigrationTest
{
    private static final int V389 = 389;

    private static final int V399 = 399;

    private TestDb db;

    private PgPool owner;

    private ScriptCatalog all;

    @BeforeEach
    void setUp() throws Exception
    {
        db = TestDb.open();

        owner = db.ownerPool();

        all = ScriptCatalog.load(getClass().getClassLoader(), ScriptCatalog.sourcesFor(List.of(new WorkModule())));
    }

    @AfterEach
    void tearDown() throws Exception
    {
        if (db != null)
        {
            db.close();
        }
    }

    @Test
    void aFreshDatabaseAppliesV389BeforeV399AndIngestsABatch() throws Exception
    {
        List<Integer> applied = await(MigrationRunner.migrate(owner, all)).stream().map(SqlScript::version).toList();

        assertTrue(applied.indexOf(V389) >= 0 && applied.indexOf(V389) < applied.indexOf(V399), applied.toString());

        ingestsAndResolves();
    }

    @Test
    void aDatabaseWithV399AppliesV389OutOfOrderAndIngestsABatch() throws Exception
    {
        await(MigrationRunner.migrate(owner, ScriptCatalog.of(all.migrations().stream()
                .filter(s -> s.version() != V389).toList())));

        assertEquals(1L, one("SELECT count(*) AS n FROM pulse_schema_history WHERE kind = 'MIGRATION' AND version = "
                + V399).getLong("n"));

        List<SqlScript> applied = await(MigrationRunner.migrate(owner, all));

        assertEquals(List.of(V389), applied.stream().map(SqlScript::version).toList());

        ingestsAndResolves();
    }

    @Test
    void buildStateKeepsItsV399Values() throws Exception
    {
        await(MigrationRunner.migrate(owner, all));

        // "Not run before merge" is 'pending' on a Completed PR, judged in calc: the check is not widened
        exec("INSERT INTO pull_requests (number, tool, repo, title, status, opened_at, merged_at, lines_changed,"
                + " build_state, source, external_id) VALUES ('!9', 'TFS', 'core', 'ABC-9 | merged', 'Completed',"
                + " now() - interval '1 day', now(), 5, 'pending', 'tfs', 'tfs|r|9')");

        assertThrows(Exception.class, () -> exec("UPDATE pull_requests SET build_state = 'not_run' WHERE number = '!9'"));
    }

    @Test
    void buildDisputesIsAppOwnedAndValidated() throws Exception
    {
        await(MigrationRunner.migrate(owner, all));

        IngestService ingest = new IngestService(new SqlExecutor(db.pool("pulse_app")));

        Exception notIngest = assertThrows(Exception.class, () -> await(ingest.ingest(batch("build_disputes",
                new JsonArray().add(new JsonObject().put("external_id", "x").put("state", "open"))))));

        assertTrue(notIngest.getMessage().contains("not an ingest table"), notIngest.getMessage());

        exec("INSERT INTO users (email, name) VALUES ('a@example.com', 'Person A'), ('b@example.com', 'Person B')");

        String a = "(SELECT id FROM users WHERE email = 'a@example.com')";

        String b = "(SELECT id FROM users WHERE email = 'b@example.com')";

        // the author disputes: open, still counted
        exec("INSERT INTO build_disputes (build_external_id, state, raised_by, raised_at, reason) VALUES"
                + " ('tfs|101', 'open', " + a + ", now(), 'test is flaky on the shared agent')");

        // the manager removes it as flaky: the same row, decided
        exec("UPDATE build_disputes SET state = 'removed', removed_as = 'flaky', decided_by = " + b
                + ", decided_at = now(), decision_reason = 'confirmed flaky on the shared agent'"
                + " WHERE build_external_id = 'tfs|101'");

        // a manager keeps a No evidence failure nobody disputed
        exec("INSERT INTO build_disputes (build_external_id, state, decided_by, decided_at, decision_reason) VALUES"
                + " ('tfs|102', 'kept', " + b + ", now(), 'confirmed broken compile with the author')");

        // one row per build
        assertThrows(Exception.class, () -> exec("INSERT INTO build_disputes (build_external_id, state, raised_by,"
                + " raised_at, reason) VALUES ('tfs|102', 'open', " + a + ", now(), 'a second dispute row')"));

        // Remove needs removed_as
        assertThrows(Exception.class, () -> exec("INSERT INTO build_disputes (build_external_id, state, decided_by,"
                + " decided_at, decision_reason) VALUES ('tfs|103', 'removed', " + b + ", now(), 'no category given')"));

        // a reason of 10 or more characters
        assertThrows(Exception.class, () -> exec("INSERT INTO build_disputes (build_external_id, state, raised_by,"
                + " raised_at, reason) VALUES ('tfs|104', 'open', " + a + ", now(), 'too short')"));

        // an open row is a dispute, so it has who raised it
        assertThrows(Exception.class, () -> exec("INSERT INTO build_disputes (build_external_id, state)"
                + " VALUES ('tfs|105', 'open')"));

        // a decided row has who decided, when and why
        assertThrows(Exception.class, () -> exec("INSERT INTO build_disputes (build_external_id, state, decided_by)"
                + " VALUES ('tfs|106', 'kept', " + b + ")"));

        assertEquals(1L, one("SELECT count(*) AS n FROM build_disputes WHERE state = 'removed'").getLong("n"));
    }

    // ------------------------------------------------------------------ the shared check

    private void ingestsAndResolves() throws Exception
    {
        exec("INSERT INTO people (name, source, external_id) VALUES ('Person A', 'test', 'a'), ('Person B', 'test', 'b')");

        exec("INSERT INTO external_accounts (tool, tool_account_id, login, person_id, is_bot) VALUES"
                + " ('tfs', 'guid-a', 'DOMAIN\\\\person.a', (SELECT id FROM people WHERE external_id = 'a'), false),"
                + " ('tfs', 'guid-bot', 'Build Service', NULL, true)");

        exec("INSERT INTO pull_requests (number, tool, repo, title, status, opened_at, lines_changed, source, external_id)"
                + " VALUES ('!1', 'TFS', 'core', 'ABC-1 | live', 'Active', now(), 10, 'tfs', 'tfs|r|1')");

        IngestService ingest = new IngestService(new SqlExecutor(db.pool("pulse_app")));

        JsonObject first = await(ingest.ingest(sample()));

        JsonObject entities = first.getJsonObject("entities");

        assertEquals(2, entities.getJsonObject("build_runs").getInteger("inserted"));

        assertEquals(2, entities.getJsonObject("build_failed_steps").getInteger("inserted"));

        assertEquals(2, entities.getJsonObject("build_test_failures").getInteger("inserted"));

        // idempotent: the same batch again changes nothing
        JsonObject again = await(ingest.ingest(sample())).getJsonObject("entities");

        assertEquals(2, again.getJsonObject("build_runs").getInteger("unchanged"));

        assertEquals(2, again.getJsonObject("build_failed_steps").getInteger("unchanged"));

        assertEquals(2, again.getJsonObject("build_test_failures").getInteger("unchanged"));

        Row pr = one("SELECT b.category, b.policy_blocking, b.tests_truncated, b.detail_captured, b.preview->>'jobName' AS job,"
                + " p.number FROM build_runs b JOIN pull_requests p ON p.id = b.pull_request_id"
                + " WHERE b.external_id = 'tfs|101'");

        assertEquals("test", pr.getString("category"));

        assertTrue(pr.getBoolean("policy_blocking"));

        assertTrue(pr.getBoolean("tests_truncated"));

        assertTrue(pr.getBoolean("detail_captured"));

        assertEquals("Job 1", pr.getString("job"));

        assertEquals("!1", pr.getString("number"));

        assertEquals(2L, one("SELECT count(*) AS n FROM build_failed_steps s JOIN build_runs b ON b.id = s.build_run_id"
                + " WHERE b.external_id = 'tfs|101' AND cardinality(s.errors) <= 5").getLong("n"));

        assertEquals("ProjectA.Tests.ExportTest.TimesOut", one("SELECT t.automated_test_name FROM build_test_failures t"
                + " JOIN build_runs b ON b.id = t.build_run_id WHERE b.external_id = 'tfs|101' AND t.error_message IS NOT NULL")
                .getString("automated_test_name"));

        // the view: the linked person for a PR build, nobody for a bot-requested nightly build
        assertEquals(one("SELECT id::text AS id FROM people WHERE external_id = 'a'").getString("id"),
                one("SELECT requested_for_id::text AS p FROM build_runs_with_people WHERE external_id = 'tfs|101'")
                        .getString("p"));

        Row nightly = one("SELECT requested_for_id, pull_request_id, reason, category, result FROM build_runs_with_people"
                + " WHERE external_id = 'tfs|202'");

        assertNull(nightly.getValue("requested_for_id"));

        assertNull(nightly.getValue("pull_request_id"));

        assertEquals("schedule", nightly.getString("reason"));

        assertNull(nightly.getString("category"), "a green run has no category");

        assertFalse(one("SELECT evaluation_stale FROM build_runs WHERE external_id = 'tfs|202'").getBoolean("evaluation_stale"));
    }

    private static JsonObject sample()
    {
        JsonObject build = new JsonObject().put("$ref", "build_runs").put("external_id", "tfs|101");

        JsonArray runs = new JsonArray()
                .add(new JsonObject()
                        .put("external_id", "tfs|101")
                        .put("definition_id", "11")
                        .put("definition_name", "ProjectA-PR")
                        .put("reason", "pullRequest")
                        .put("branch", "refs/pull/1/merge")
                        .put("commit_id", "c0ffee1")
                        .put("result", "failed")
                        .put("started_at", "2026-12-01T10:00:00Z")
                        .put("finished_at", "2026-12-01T10:40:00Z")
                        .put("category", "test")
                        .put("preview", new JsonObject().put("jobName", "Job 1").put("taskName", "Publish Test Results")
                                .put("errors", new JsonArray().add(new JsonObject()
                                        .put("message", "There are one or more test failures detected in result files"))))
                        .put("detail_captured", true)
                        .put("tests_truncated", true)
                        .put("requested_for_account_id", "guid-a")
                        .put("url", "https://tfs.example/build/101")
                        .put("pull_request_id", new JsonObject().put("$ref", "pull_requests").put("external_id", "tfs|r|1"))
                        .put("policy_blocking", true)
                        .put("evaluation_status", "rejected")
                        .put("evaluation_stale", false))
                .add(new JsonObject()
                        .put("external_id", "tfs|202")
                        .put("definition_id", "12")
                        .put("definition_name", "ProjectA-Nightly")
                        .put("reason", "schedule")
                        .put("branch", "refs/heads/master")
                        .put("commit_id", "c0ffee2")
                        .put("result", "succeeded")
                        .put("started_at", "2026-12-02T01:00:00Z")
                        .put("finished_at", "2026-12-02T02:00:00Z")
                        .put("requested_for_account_id", "guid-bot"));

        JsonArray steps = new JsonArray()
                .add(new JsonObject()
                        .put("external_id", "tfs|101|rec-job")
                        .put("build_run_id", build)
                        .put("record_type", "Job")
                        .put("name", "Job 1")
                        .put("result", "failed")
                        .put("errors", new JsonArray()))
                .add(new JsonObject()
                        .put("external_id", "tfs|101|rec-task")
                        .put("build_run_id", build)
                        .put("record_type", "Task")
                        .put("name", "Publish Test Results")
                        .put("result", "failed")
                        .put("parent_record_id", "rec-job")
                        .put("errors", new JsonArray().add("There are one or more test failures detected in result files")));

        JsonArray tests = new JsonArray()
                .add(new JsonObject()
                        .put("external_id", "tfs|101|7|100001")
                        .put("build_run_id", build)
                        .put("test_run_name", "ProjectA unit tests")
                        .put("automated_test_name", "ProjectA.Tests.ExportTest.TimesOut")
                        .put("error_message", "Assert.AreEqual failed. Expected:<200>. Actual:<504>."))
                .add(new JsonObject()
                        .put("external_id", "tfs|101|7|100002")
                        .put("build_run_id", build)
                        .put("test_run_name", "ProjectA unit tests")
                        .put("automated_test_name", "ProjectA.Tests.ExportTest.Retries"));

        return new JsonObject().put("source", "tfs").put("entities", new JsonArray()
                .add(new JsonObject().put("entity", "build_runs").put("records", runs))
                .add(new JsonObject().put("entity", "build_failed_steps").put("records", steps))
                .add(new JsonObject().put("entity", "build_test_failures").put("records", tests)));
    }

    // ------------------------------------------------------------------ helpers

    private static JsonObject batch(String entity, JsonArray records)
    {
        return new JsonObject().put("source", "tfs").put("entities", new JsonArray()
                .add(new JsonObject().put("entity", entity).put("records", records)));
    }

    private Row one(String sql) throws Exception
    {
        RowSet<Row> rows = await(owner.query(sql).execute());

        assertEquals(1, rows.size(), sql);

        return rows.iterator().next();
    }

    private void exec(String sql) throws Exception
    {
        await(owner.query(sql).execute());
    }
}
