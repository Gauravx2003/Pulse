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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * V399 (change tfs-live-connector, task 1.2): the TFS columns and the *_with_people views. A seed row keeps its stored
 * person; a live row resolves through its account in external_accounts (tool 'tfs' for identities, 'tfs-git' for
 * commit e-mails); an unlinked or bot account resolves to nobody. Fixtures are anonymized: Person A and B, ABC-n keys.
 */
class TfsPullRequestsMigrationTest
{
    private TestDb db;

    private PgPool owner;

    @BeforeEach
    void setUp() throws Exception
    {
        db = TestDb.open();

        owner = db.ownerPool();

        ScriptCatalog all = ScriptCatalog.load(getClass().getClassLoader(), ScriptCatalog.sourcesFor(List.of(new WorkModule())));

        await(MigrationRunner.migrate(owner, all));

        exec("INSERT INTO people (name, source, external_id) VALUES ('Person A', 'test', 'a'), ('Person B', 'test', 'b')");

        exec("INSERT INTO external_accounts (tool, tool_account_id, login, person_id, is_bot) VALUES"
                + " ('tfs', 'guid-b', 'DOMAIN\\\\person.b', (SELECT id FROM people WHERE external_id = 'b'), false),"
                + " ('tfs', 'guid-bot', 'Build Service', NULL, true),"
                + " ('tfs-git', 'person.b@example.com', 'person.b@example.com', (SELECT id FROM people WHERE external_id = 'b'), false)");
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
    void aSeedRowKeepsItsPersonAndALiveRowResolvesThroughItsAccount() throws Exception
    {
        exec("INSERT INTO pull_requests (number, tool, repo, title, author_id, status, opened_at, lines_changed, source, external_id)"
                + " SELECT '!1', 'TFS', 'core', 'ABC-1 | seed', id, 'Completed', now(), 10, 'seed', 'seed-1' FROM people WHERE external_id = 'a'");

        exec("INSERT INTO pull_requests (number, tool, repo, title, author_account_id, status, opened_at, lines_changed, is_draft,"
                + " build_state, description_headings, source, external_id) VALUES"
                + " ('!2', 'TFS', 'core', 'ABC-2 | live', 'guid-b', 'Active', now(), 0, true, 'na', '{summary}', 'tfs', 'tfs|r|2'),"
                + " ('!3', 'TFS', 'core', 'ABC-3 | unlinked', 'guid-x', 'Active', now(), 0, false, 'pending', NULL, 'tfs', 'tfs|r|3'),"
                + " ('!4', 'TFS', 'core', 'ABC-4 | bot', 'guid-bot', 'Active', now(), 0, false, 'passed', NULL, 'tfs', 'tfs|r|4')");

        assertEquals(person("a"), author("!1"), "seed row keeps its person");

        assertEquals(person("b"), author("!2"), "live row: the linked person");

        assertNull(author("!3"), "unlinked account: nobody yet");

        assertNull(author("!4"), "a bot is nobody");

        Row live = one("SELECT is_draft, size_approximate, build_state, array_to_string(description_headings, ',') AS h"
                + " FROM pull_requests_with_people WHERE number = '!2'");

        assertTrue(live.getBoolean("is_draft"));

        assertFalse(live.getBoolean("size_approximate"));

        assertEquals("na", live.getString("build_state"));

        assertEquals("summary", live.getString("h"));

        // reviews and comments resolve the same way
        exec("INSERT INTO pr_reviews (pull_request_id, reviewer_account_id, vote, source, external_id)"
                + " SELECT id, 'guid-b', 'Approved', 'tfs', 'tfs|r|1|guid-b' FROM pull_requests WHERE number = '!1'");

        exec("INSERT INTO pr_comments (pull_request_id, author_account_id, body, commented_at, source, external_id)"
                + " SELECT id, 'guid-b', 'nit: rename', now(), 'tfs', 'tfs|r|1|t|c' FROM pull_requests WHERE number = '!1'");

        assertEquals(person("b"), one("SELECT reviewer_id::text AS p FROM pr_reviews_with_people").getString("p"));

        assertEquals(person("b"), one("SELECT author_id::text AS p FROM pr_comments_with_people").getString("p"));
    }

    @Test
    void commitDaysResolveThroughTheCommitEmailAccount() throws Exception
    {
        exec("INSERT INTO commit_days (person_id, commit_date, source, external_id)"
                + " SELECT id, '2026-11-02', 'seed', 'seed|a' FROM people WHERE external_id = 'a'");

        exec("INSERT INTO commit_days (account_id, commit_date, commit_count, issue_keys, source, external_id) VALUES"
                + " ('person.b@example.com', '2026-11-03', 3, '{ABC-1}', 'tfs', 'tfs|person.b@example.com|2026-11-03'),"
                + " ('guid-b', '2026-11-04', 1, '{}', 'tfs', 'tfs|guid-b|2026-11-04')");

        assertEquals(person("a"), one("SELECT person_id::text AS p FROM commit_days_with_people WHERE commit_date = '2026-11-02'")
                .getString("p"));

        assertEquals(person("b"), one("SELECT person_id::text AS p FROM commit_days_with_people WHERE commit_date = '2026-11-03'")
                .getString("p"));

        // a commit account is a tfs-git e-mail, never a tfs identity id
        assertNull(one("SELECT person_id FROM commit_days_with_people WHERE commit_date = '2026-11-04'").getValue("person_id"));
    }

    private String person(String key) throws Exception
    {
        return one("SELECT id::text AS id FROM people WHERE external_id = '" + key + "'").getString("id");
    }

    private String author(String number) throws Exception
    {
        return one("SELECT author_id::text AS p FROM pull_requests_with_people WHERE number = '" + number + "'").getString("p");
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
