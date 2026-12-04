package com.pulse.modules.work;

import com.pulse.calc.core.CalcService;
import com.pulse.modules.connectors.jira.JiraMapperAccess;
import com.pulse.platform.ingest.IngestService;
import com.pulse.testsupport.RoleMatrix;
import com.pulse.testsupport.TestApi;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.client.HttpResponse;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Change jira-fix-versions: a synced Jira issue's fix version becomes a {@code releases} row and the issue's
 * {@code release_id}, so the release is a period of {@code GET /periods} and its Work items list the issue. The
 * current month also lists the open issues in no sprint that were worked on in it (a worklog dated in it or a work
 * interval overlapping it); a closed month and an issue not worked on in the month do not.
 *
 * <p>Work V398: a release Jira gives no dates is dated by the view {@code release_windows} from the sprints holding its
 * issues, and lists only those sprints; the period list leaves out archived releases, releases nothing dates and
 * releases that ended over 6 months ago (still periods by key), lists the live releases first, and a release past its
 * window that Jira never marked released is "ended". A release's sprint breakdown adds up to its issues (every sprint
 * holding them, and a "No sprint" row), and its Open now chip counts every issue not Done, in the live sprint or not.
 */
class LiveReleasesTest
{
    private static final int PORT = 18_397;

    private static final String API = "/api/v1/work";

    private static final String BASE = "http://jira.test";

    /** In release 10.0.3, in no sprint, not worked on in September. */
    private static final String IN_RELEASE = "JIRA-601";

    /** Open, in no sprint, a worklog on 22 Sep. */
    private static final String LOGGED = "JIRA-602";

    /** Open, in no sprint, a Dev interval from 25 Sep, still open. */
    private static final String IN_PROGRESS = "JIRA-603";

    /** Open, in no sprint, worked on in August only. */
    private static final String AUGUST = "JIRA-604";

    /** Done, in no sprint, a worklog on 22 Sep, never resolved in September: not open, so not added. */
    private static final String DONE = "JIRA-605";

    /** Release 9.9, no Jira dates: two issues in S35 (1-14 Jun), one in S36 (15-28 Jun). */
    private static final String[] UNDATED = {"JIRA-611", "JIRA-612", "JIRA-613"};

    private static TestApi api;

    private static TestApi.Session admin;

    private static String priya;

    @BeforeAll
    static void start() throws Exception
    {
        api = TestApi.start(PORT, new JsonObject().put("today", "2026-09-28"), "work", "pull_requests", "bugs", "effort",
                "progress", "integrations");

        admin = RoleMatrix.session(api, RoleMatrix.ADMIN);

        priya = api.queryOne("SELECT id::text AS id FROM people WHERE source = 'seed' AND external_id = 'ps'").getString("id");

        api.exec("INSERT INTO external_accounts (tool, tool_account_id, login, person_id) VALUES ('jira', 'priya.shah',"
                + " 'priya.shah', '" + priya + "')");

        JsonObject release = new JsonObject().put("id", "9001").put("name", "10.0.3").put("released", false)
                .put("startDate", "2026-09-14").put("releaseDate", "2026-10-09");

        JsonArray issues = new JsonArray()
                .add(hit(IN_RELEASE, "In Progress", "indeterminate").put("fields", fields(IN_RELEASE, "In Progress", "indeterminate")
                        .put("fixVersions", new JsonArray().add(release))))
                .add(hit(LOGGED, "In Progress", "indeterminate"))
                .add(hit(IN_PROGRESS, "In Progress", "indeterminate"))
                .add(hit(AUGUST, "In Progress", "indeterminate"))
                .add(hit(DONE, "Done", "done"))
                .add(fixed(UNDATED[0], version("9002", "9.9", false, null, null)))
                .add(fixed(UNDATED[1], version("9002", "9.9", false, null, null)))
                .add(fixed(UNDATED[2], version("9002", "9.9", false, null, null)))
                .add(fixed("JIRA-621", version("9003", "7.0", true, "2025-01-01", "2025-02-01")))
                .add(fixed("JIRA-622", version("9004", "9.8", true, "2026-08-01", "2026-08-30").put("archived", true)))
                .add(fixed("JIRA-623", version("9005", "9.7", false, null, null)));

        TestApi.await(new IngestService(api.sql()).ingest(JiraMapperAccess.batch(new JsonObject(), BASE, issues)));

        api.exec("UPDATE issues SET sprint_id = (SELECT id FROM sprints WHERE key = 'S35') WHERE key IN ('" + UNDATED[0] + "', '"
                + UNDATED[1] + "')");
        api.exec("UPDATE issues SET sprint_id = (SELECT id FROM sprints WHERE key = 'S36') WHERE key = '" + UNDATED[2] + "'");

        worklog(LOGGED, "2026-09-22");
        worklog(AUGUST, "2026-08-20");
        worklog(DONE, "2026-09-22");

        api.exec("INSERT INTO issue_work_intervals (issue_id, kind, starts_at, ends_at, account_id, source, external_id)"
                + " SELECT id, 'dev', '2026-09-25 10:00+05:30', NULL, 'priya.shah', 'jira', key || '|dev' FROM issues"
                + " WHERE key = '" + IN_PROGRESS + "'");
        api.exec("INSERT INTO issue_work_intervals (issue_id, kind, starts_at, ends_at, account_id, source, external_id)"
                + " SELECT id, 'dev', '2026-08-03 10:00+05:30', '2026-08-28 18:00+05:30', 'priya.shah', 'jira', key || '|dev'"
                + " FROM issues WHERE key = '" + AUGUST + "'");

        api.vertx().eventBus().publish(CalcService.INVALIDATE_ADDRESS, new JsonObject().put("topics", new JsonArray().add(CalcService.ALL)));
    }

    @AfterAll
    static void stop() throws Exception
    {
        if (api != null)
        {
            api.close();
        }
    }

    @Test
    void theFixVersionIsAReleaseRowAndTheIssuesReleaseId() throws Exception
    {
        JsonObject row = api.queryOne("SELECT r.key, r.name, r.starts_on::text AS \"from\", r.ends_on::text AS \"to\","
                + " r.release_date::text AS \"releaseDate\", r.status, r.source, r.external_id AS \"externalId\""
                + " FROM issues i JOIN releases r ON r.id = i.release_id WHERE i.key = '" + IN_RELEASE + "'");

        assertEquals(new JsonObject().put("key", "10.0.3").put("name", "10.0.3").put("from", "2026-09-14").put("to", "2026-10-09")
                .put("releaseDate", "2026-10-09").put("status", "In progress").put("source", "jira").put("externalId", "9001"), row);
        assertEquals(0, api.queryOne("SELECT count(*) AS n FROM issues WHERE release_id IS NOT NULL AND key IN ('" + LOGGED + "', '"
                + IN_PROGRESS + "', '" + AUGUST + "', '" + DONE + "')").getLong("n"), "an issue without a fix version has no release");
    }

    @Test
    void theReleaseIsAPeriodAndItsWorkItemsListTheIssue() throws Exception
    {
        JsonObject period = release("r:10.0.3");

        assertTrue(period.getString("label").startsWith("Release 10.0.3 · "), period.encode());
        assertTrue(period.getBoolean("live"), "not released before today");

        assertEquals(List.of(IN_RELEASE), keys(get(API + "/people/" + priya + "/work-items?period=r:10.0.3&source=jira")));
    }

    @Test
    void theCurrentMonthListsTheOpenSprintlessIssuesWorkedOnInIt() throws Exception
    {
        List<String> september = keys(get(API + "/people/" + priya + "/work-items?period=m:2026-09&source=jira"));

        assertTrue(september.contains(LOGGED), "a worklog in the month: " + september);
        assertTrue(september.contains(IN_PROGRESS), "a Dev interval running in the month: " + september);
        assertFalse(september.contains(AUGUST), "worked on in August only: " + september);
        assertFalse(september.contains(IN_RELEASE), "not worked on in the month: " + september);
        assertFalse(september.contains(DONE), "done, and not resolved in the month: " + september);

        List<String> august = keys(get(API + "/people/" + priya + "/work-items?period=m:2026-08&source=jira"));

        assertFalse(august.contains(AUGUST), "a closed month keeps its issues as they were: " + august);
    }

    @Test
    void aReleaseWithoutJiraDatesIsDatedByItsSprints() throws Exception
    {
        JsonObject window = api.queryOne("SELECT r.starts_on::text AS stored, w.starts_on::text AS \"from\", w.ends_on::text AS \"to\","
                + " array_to_string(w.sprint_keys, ',') AS sprints FROM releases r JOIN release_windows w ON w.id = r.id"
                + " WHERE r.external_id = '9002'");

        assertEquals(new JsonObject().putNull("stored").put("from", "2026-06-01").put("to", "2026-06-28").put("sprints", "S35"),
                window, "no date is stored; the window runs over its issues' sprints, which list S35 (2 issues), not S36 (1)");

        JsonObject period = release("r:9.9");

        assertTrue(period.getString("label").endsWith("(ended)"), "never released, its sprints are over: " + period.encode());
        assertFalse(period.getBoolean("live"));

        JsonObject card = get(API + "/people/" + priya + "/overview?period=r:9.9").getJsonObject("release");

        assertEquals("2026-06-28", card.getString("to"), card.encode());
        assertTrue(card.getBoolean("ended"), card.encode());
        assertEquals(new JsonArray().add("s:S35"), new JsonArray(card.getJsonArray("sprints").stream().toList()),
                "the card lists the release's own sprints");
    }

    @Test
    void theReleaseListLeavesOutArchivedUndatedAndOldReleases() throws Exception
    {
        List<String> listed = get("/api/v1/periods").getJsonArray("releases").stream()
                .map(r -> ((JsonObject) r).getString("key")).toList();

        assertTrue(listed.contains("r:10.0.3") && listed.contains("r:9.9"), listed.toString());
        assertFalse(listed.contains("r:9.8"), "archived in Jira: " + listed);
        assertFalse(listed.contains("r:9.7"), "nothing dates it (no Jira date, no sprint, nothing resolved): " + listed);
        assertFalse(listed.contains("r:7.0"), "ended over 6 months ago: " + listed);

        assertEquals(List.of("JIRA-621"), keys(get(API + "/people/" + priya + "/work-items?period=r:7.0&source=jira")),
                "an old release is still a period by its key");
    }

    @Test
    void theReleaseListPutsTheLiveReleasesFirstThenTheLatestEnded() throws Exception
    {
        List<String> listed = get("/api/v1/periods").getJsonArray("releases").stream()
                .map(r -> ((JsonObject) r).getString("key")).toList();

        // today 28 Sep: 10.0.3 is due 9 Oct and seed 8.3 on 13 Nov; 8.2, 8.1, 9.9 and 8.0 ended, latest first
        assertEquals(List.of("r:10.0.3", "r:8.3", "r:8.2", "r:8.1", "r:9.9", "r:8.0"), listed);
    }

    @Test
    void theReleaseBreakdownAddsUpToTheReleasesIssues() throws Exception
    {
        // 9.9 lists S35 only (S36 holds one issue): S36 is a row too, so the rows count all three issues
        JsonObject body = get(API + "/people/" + priya + "/work-items?period=r:9.9");

        JsonArray rows = body.getJsonArray("sprints");

        assertEquals(List.of("s:S36", "s:S35"), rows.stream().map(r -> ((JsonObject) r).getString("period")).toList(), rows.encode());
        assertEquals(List.of(1, 2), rows.stream().map(r -> ((JsonObject) r).getInteger("issues")).toList(), rows.encode());
        assertEquals(body.getJsonObject("chips").getInteger("all"), sum(rows));

        // 10.0.3's issue is in no sprint: a "No sprint" row with no period holds it
        JsonObject release = get(API + "/people/" + priya + "/work-items?period=r:10.0.3");

        JsonObject last = release.getJsonArray("sprints").getJsonObject(release.getJsonArray("sprints").size() - 1);

        assertTrue(last.getBoolean("noSprint"), last.encode());
        assertFalse(last.getValue("period") instanceof String, "no period to open: " + last.encode());
        assertEquals(release.getJsonObject("chips").getInteger("all"), sum(release.getJsonArray("sprints")));
    }

    @Test
    void openNowCountsEveryIssueNotDoneOutsideTheLiveSprint() throws Exception
    {
        JsonObject body = get(API + "/people/" + priya + "/work-items?period=r:9.9&source=jira");

        assertEquals(3, body.getJsonObject("chips").getInteger("open"), "three open issues of closed sprints: " + body.getJsonObject("chips"));
        assertEquals(3, get(API + "/people/" + priya + "/work-items?period=r:9.9&source=jira&filter=open").getJsonArray("items").size());
    }

    // ------------------------------------------------------------------ helpers

    private static int sum(JsonArray rows)
    {
        return rows.stream().mapToInt(r -> ((JsonObject) r).getInteger("issues")).sum();
    }

    private static JsonObject release(String key) throws Exception
    {
        JsonArray releases = get("/api/v1/periods").getJsonArray("releases");

        return releases.stream().map(JsonObject.class::cast).filter(r -> key.equals(r.getString("key"))).findFirst()
                .orElseThrow(() -> new AssertionError(key + " not in " + releases.encode()));
    }

    private static JsonObject fixed(String key, JsonObject version)
    {
        return new JsonObject().put("key", key).put("fields", fields(key, "In Progress", "indeterminate")
                .put("fixVersions", new JsonArray().add(version)));
    }

    private static JsonObject version(String id, String name, boolean released, String start, String release)
    {
        return new JsonObject().put("id", id).put("name", name).put("released", released).put("startDate", start)
                .put("releaseDate", release);
    }

    private static JsonObject hit(String key, String status, String category)
    {
        return new JsonObject().put("key", key).put("fields", fields(key, status, category));
    }

    private static JsonObject fields(String key, String status, String category)
    {
        return new JsonObject()
                .put("summary", "Release check " + key)
                .put("issuetype", new JsonObject().put("name", "Story"))
                .put("status", new JsonObject().put("name", status).put("statusCategory", new JsonObject().put("key", category)))
                .put("created", "2026-08-01T10:00:00.000+0530")
                .put("updated", "2026-09-25T10:00:00.000+0530")
                .put("assignee", new JsonObject().put("name", "priya.shah").put("displayName", "priya.shah"));
    }

    private static void worklog(String key, String day) throws Exception
    {
        api.exec("INSERT INTO worklogs (issue_id, work_date, hours, account_id, source, external_id)"
                + " SELECT id, '" + day + "', 3, 'priya.shah', 'jira', key || '|" + day + "' FROM issues WHERE key = '" + key + "'");
    }

    private static JsonObject get(String path) throws Exception
    {
        HttpResponse<Buffer> res = api.get(path, admin);

        assertEquals(200, res.statusCode(), res.bodyAsString());

        return res.bodyAsJsonObject();
    }

    private static List<String> keys(JsonObject body)
    {
        JsonArray items = body.getJsonArray("items");

        assertTrue(items != null, body.encode());

        return items.stream().map(i -> ((JsonObject) i).getString("key")).toList();
    }
}
