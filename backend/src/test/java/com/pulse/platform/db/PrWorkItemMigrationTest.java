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
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * V387: a PR's work item saved before a spaced Jira key in its title ("ABC - 123") was read is re-derived from the
 * title, the first source TfsMapper.workItemKey reads. Fixtures are anonymized: issues PROJ-n, CWE ids.
 */
class PrWorkItemMigrationTest
{

    private static final int V387 = 387;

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
    void reDerivesTheWorkItemFromTheTitle() throws Exception
    {
        // a Phase 1 database without V387, as the PRs were saved before it
        await(MigrationRunner.migrate(owner, only(s -> s.version() % 100 < 89 && s.version() != V387)));

        exec("""
                INSERT INTO pull_requests (number, tool, repo, title, work_item_key, status, opened_at, lines_changed) VALUES
                    ('!1', 'TFS', 'server', 'Product 1.0 | PROJ - 101 | VAPT: fix a path traversal', 'CWE-22', 'Completed', now(), 1),
                    ('!2', 'TFS', 'server', 'Product 1.0 | PROJ -102 | Area | summary', NULL, 'Completed', now(), 1),
                    ('!3', 'TFS', 'server', 'Product 1.0 | PROJ-103 | Area | summary', 'PROJ-999', 'Completed', now(), 1),
                    ('!4', 'TFS', 'server', 'Product 1.0 | PROJ-104 | Area | summary', 'PROJ-104', 'Completed', now(), 1),
                    ('!5', 'TFS', 'server', 'fix the export without a key', 'PROJ-105', 'Completed', now(), 1),
                    ('!6', 'TFS', 'server', 'no key at all', NULL, 'Completed', now(), 1)""");

        await(MigrationRunner.migrate(owner, only(s -> s.version() == V387)));

        // a spaced key in the title wins over the description's CWE id, and fills a missing one, without the spaces
        assertEquals("PROJ-101", pr("!1").getString("work_item_key"));

        assertEquals(2, pr("!1").getInteger("version"));

        assertEquals("PROJ-102", pr("!2").getString("work_item_key"));

        // the title's key comes first, as the mapping reads it
        assertEquals("PROJ-103", pr("!3").getString("work_item_key"));

        // already right: untouched
        assertEquals("PROJ-104", pr("!4").getString("work_item_key"));

        assertEquals(1, pr("!4").getInteger("version"));

        // no key in the title: the description's or branch's key stays, and none stays none
        assertEquals("PROJ-105", pr("!5").getString("work_item_key"));

        assertNull(pr("!6").getString("work_item_key"));
    }

    private ScriptCatalog only(java.util.function.Predicate<SqlScript> keep)
    {
        return ScriptCatalog.of(all.migrations().stream().filter(keep).toList());
    }

    private Row pr(String number) throws Exception
    {
        RowSet<Row> rows = await(owner.query("SELECT work_item_key, version FROM pull_requests WHERE number = '" + number + "'").execute());

        assertEquals(1, rows.size(), number);

        return rows.iterator().next();
    }

    private void exec(String sql) throws Exception
    {
        await(owner.query(sql).execute());
    }
}
