package com.pulse.platform.db;

import com.pulse.modules.work.WorkModule;
import io.vertx.pgclient.PgPool;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowSet;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static com.pulse.platform.db.TestDb.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * V397 (change culture-values-real-stack, task 1.1): {@code issues.labels} and {@code issues.components}, empty for
 * issues that existed before, written as arrays, and read through {@code issues_with_assignee}. Fixtures are
 * anonymized: issues PROJ-n.
 */
class IssueLabelsMigrationTest
{

    private static final int V397 = 397;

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
    void existingIssuesGetEmptyLabelsAndTheViewReadsThem() throws Exception
    {
        await(MigrationRunner.migrate(owner, ScriptCatalog.of(all.migrations().stream()
                .filter(s -> s.version() < V397).toList())));

        exec("INSERT INTO issues (key, summary, issue_type, status, source, external_id)"
                + " VALUES ('PROJ-1', 'Before V397', 'Story', 'To Do', 'jira', 'PROJ-1')");

        List<SqlScript> applied = await(MigrationRunner.migrate(owner, all));

        assertTrue(applied.stream().anyMatch(s -> s.version() == V397));

        Row before = one("SELECT cardinality(labels) AS l, cardinality(components) AS c FROM issues_with_assignee"
                + " WHERE key = 'PROJ-1'");

        assertEquals(0, before.getInteger("l"));

        assertEquals(0, before.getInteger("c"));

        exec("INSERT INTO issues (key, summary, issue_type, status, labels, components, source, external_id)"
                + " VALUES ('PROJ-2', 'After V397', 'Spike', 'Done', '{risk,template}', '{Alarms}', 'jira', 'PROJ-2')");

        Row after = one("SELECT array_to_string(labels, ',') AS l, array_to_string(components, ',') AS c"
                + " FROM issues_with_assignee WHERE key = 'PROJ-2'");

        assertEquals("risk,template", after.getString("l"));

        assertEquals("Alarms", after.getString("c"));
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
