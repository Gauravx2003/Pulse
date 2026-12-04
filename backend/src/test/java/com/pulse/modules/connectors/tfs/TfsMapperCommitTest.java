package com.pulse.modules.connectors.tfs;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.Test;

import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Task 4.3 of tfs-live-connector: commits to commit days. Merge commits are dropped, days follow the company
 * time zone, and a key that appears only in the pushed branch name still reaches {@code issue_keys}.
 */
class TfsMapperCommitTest
{
    @Test
    void mergeCommitsAreDropped()
    {
        assertTrue(TfsMapper.isMerge("Merge branch 'master' into feature/ABC-123-threshold"));

        assertTrue(TfsMapper.isMerge("Merged PR 102: Fix login timeout on slow networks"));

        assertTrue(TfsMapper.isMerge("Merge remote-tracking branch 'origin/master'"));

        assertFalse(TfsMapper.isMerge("Mergeable check added"));

        assertFalse(TfsMapper.isMerge("ABC-1 Merge sort fix"));

        assertFalse(TfsMapper.isMerge(null));

        // Person A has three commits on 28 Nov UTC, one a merge; Person B's only 26 Nov commit is "Merged PR".
        JsonArray days = fixtureDays();

        assertFalse(byId(days).containsKey("tfs|person.b@example.com|2026-11-26"), "a merge-only day has no row");

        assertEquals(1, byId(days).get("tfs|person.a@example.com|2026-11-28").getInteger("commit_count"));
    }

    @Test
    void dayBoundaryFollowsTheCompanyZone()
    {
        // 2026-11-28T19:30Z is 01:00 on 29 Nov in Asia/Kolkata: a day of its own.
        Map<String, JsonObject> days = byId(fixtureDays());

        JsonObject late = days.get("tfs|person.a@example.com|2026-11-29");

        assertEquals(1, late.getInteger("commit_count"));

        assertEquals("2026-11-29", late.getString("commit_date"));

        assertEquals("2026-11-28T19:30:00Z", late.getString("first_commit_at"));

        // The same commits in UTC fall on one day.
        JsonArray utc = TfsMapper.commitDays(allCommits(), allPushes(), ZoneOffset.UTC);

        assertEquals(2, byId(utc).get("tfs|person.a@example.com|2026-11-28").getInteger("commit_count"));
    }

    @Test
    void keyOnlyInTheBranchIsKept()
    {
        // "raise the login timeout" names no key; push 501 carried it on feature/ABC-125-login.
        JsonObject day = byId(fixtureDays()).get("tfs|person.b@example.com|2026-11-25");

        assertEquals(new JsonArray().add("ABC-125"), day.getJsonArray("issue_keys"));
    }

    @Test
    void messageAndBranchKeysAreUnited()
    {
        JsonArray commits = new JsonArray()
                .add(commit("c1", "person.c@example.com", "2026-11-27T04:00:00Z", "ABC-200 first part"))
                .add(commit("c2", "person.c@example.com", "2026-11-27T06:00:00Z", "ABC-201 second part"));

        JsonArray pushes = new JsonArray().add(new JsonObject()
                .put("refUpdates", new JsonArray().add(new JsonObject()
                        .put("name", "refs/heads/feature/ABC-300-work")
                        .put("newObjectId", "c2")))
                .put("commits", new JsonArray().add(new JsonObject().put("commitId", "c1"))));

        JsonObject day = TfsMapper.commitDays(commits, pushes).getJsonObject(0);

        assertEquals(new JsonArray().add("ABC-200").add("ABC-201").add("ABC-300"), day.getJsonArray("issue_keys"));

        assertEquals(2, day.getInteger("commit_count"));

        assertEquals("2026-11-27T04:00:00Z", day.getString("first_commit_at"));

        assertEquals("2026-11-27T06:00:00Z", day.getString("last_commit_at"));
    }

    @Test
    void emailIsTheAccountAndLowerCased()
    {
        JsonArray commits = new JsonArray()
                .add(commit("c1", "Person.C@Example.com", "2026-11-27T04:00:00Z", "one"))
                .add(commit("c2", "person.c@example.com", "2026-11-27T05:00:00Z", "two"))
                .add(commit("c2", "person.c@example.com", "2026-11-27T05:00:00Z", "two"));

        JsonArray days = TfsMapper.commitDays(commits, new JsonArray());

        assertEquals(1, days.size());

        JsonObject day = days.getJsonObject(0);

        assertEquals("person.c@example.com", day.getString("account_id"));

        assertEquals(2, day.getInteger("commit_count"), "the same commit read twice counts once");

        assertEquals(new JsonArray(), day.getJsonArray("issue_keys"));
    }

    @Test
    void fixtureDaysAcrossRepositories()
    {
        Map<String, JsonObject> days = byId(fixtureDays());

        assertEquals(Set.of(
                "tfs|person.a@example.com|2026-11-28",
                "tfs|person.a@example.com|2026-11-29",
                "tfs|person.b@example.com|2026-11-25",
                "tfs|b.personal@mail.example|2026-11-25",
                "tfs|person.d@example.com|2026-11-24"), days.keySet());

        assertEquals(new JsonArray().add("ABC-123"),
                days.get("tfs|person.a@example.com|2026-11-28").getJsonArray("issue_keys"));

        assertEquals(new JsonArray().add("ABC-127"),
                days.get("tfs|person.d@example.com|2026-11-24").getJsonArray("issue_keys"));
    }

    // ------------------------------------------------------------------ helpers

    private static JsonArray fixtureDays()
    {
        return TfsMapper.commitDays(allCommits(), allPushes());
    }

    private static JsonArray allCommits()
    {
        JsonArray out = new JsonArray();

        for (String f : List.of("commits-core-service.json", "commits-web-ui.json"))
        {
            out.addAll(TfsFixtures.json(f).getJsonArray("value"));
        }

        return out;
    }

    private static JsonArray allPushes()
    {
        JsonArray out = new JsonArray();

        for (String f : List.of("pushes-core-service.json", "pushes-web-ui.json"))
        {
            out.addAll(TfsFixtures.json(f).getJsonArray("value"));
        }

        return out;
    }

    private static Map<String, JsonObject> byId(JsonArray rows)
    {
        return rows.stream().map(o -> (JsonObject) o)
                .collect(Collectors.toMap(r -> r.getString("external_id"), r -> r));
    }

    private static JsonObject commit(String id, String email, String date, String message)
    {
        return new JsonObject()
                .put("commitId", id)
                .put("author", new JsonObject().put("email", email).put("date", date))
                .put("comment", message);
    }
}
