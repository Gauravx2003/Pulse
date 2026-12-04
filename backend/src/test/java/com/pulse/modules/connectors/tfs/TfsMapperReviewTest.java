package com.pulse.modules.connectors.tfs;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Task 4.2 of tfs-live-connector: reviewers and threads. A group reviewer writes no row, system-only threads give
 * no comments, every vote value maps, {@code reviewed_at} comes from the last VoteUpdate, open threads stay
 * unresolved, and {@code first_review_hours} counts the first comment or vote by someone else.
 */
class TfsMapperReviewTest
{
    private static final String CORE_REPO = "5e3a1b7c-9d2f-4a6e-8b0c-1f4d7a2e9c11";

    private static final String PERSON_A = "a1a1a1a1-0000-4000-8000-00000000000a";

    private static final String PERSON_B = "b2b2b2b2-0000-4000-8000-00000000000b";

    private static final String PERSON_D = "d4d4d4d4-0000-4000-8000-00000000000d";

    // ------------------------------------------------------------------ reviewers

    @Test
    void groupReviewerWritesNoRow()
    {
        // PR 101: Person B plus the "[PRJ]\PRJ Team" group.
        JsonArray rows = TfsMapper.reviews(TfsFixtures.json("pr-101.json"), threads("threads-101.json"));

        assertEquals(1, rows.size());

        JsonObject review = rows.getJsonObject(0);

        assertEquals(PERSON_B, review.getString("reviewer_account_id"));

        assertEquals("No vote", review.getString("vote"));

        assertNull(review.getString("reviewed_at"));

        assertEquals("tfs|" + CORE_REPO + "|101|" + PERSON_B, review.getString("external_id"));

        assertEquals("tfs|" + CORE_REPO + "|101",
                review.getJsonObject("pull_request_id").getString("external_id"));
    }

    @Test
    void eachVoteValueMaps()
    {
        assertEquals("Approved", TfsMapper.vote(10));

        assertEquals("Approved with suggestions", TfsMapper.vote(5));

        assertEquals("No vote", TfsMapper.vote(0));

        assertEquals("Waiting for author", TfsMapper.vote(-5));

        assertEquals("Rejected", TfsMapper.vote(-10));

        assertEquals("No vote", TfsMapper.vote(7));

        assertEquals("No vote", TfsMapper.vote(null));
    }

    @Test
    void reviewedAtIsTheLastVoteUpdate()
    {
        JsonArray rows = TfsMapper.reviews(TfsFixtures.json("pr-102.json"), threads("threads-102.json"));

        assertEquals(2, rows.size(), "the group reviewer is dropped");

        JsonObject a = byReviewer(rows, PERSON_A);

        assertEquals("Approved", a.getString("vote"));

        assertEquals("2026-11-26T05:00Z", a.getString("reviewed_at"));

        JsonObject d = byReviewer(rows, PERSON_D);

        assertEquals("Approved with suggestions", d.getString("vote"));

        assertEquals("2026-11-26T06:00Z", d.getString("reviewed_at"));
    }

    @Test
    void laterVoteReplacesEarlier()
    {
        JsonArray threads = new JsonArray()
                .add(voteThread(1, PERSON_A, "2026-11-26T05:00:00Z"))
                .add(voteThread(2, PERSON_A, "2026-11-27T05:00:00Z"))
                .add(voteThread(3, PERSON_A, "2026-11-25T05:00:00Z"));

        assertEquals("2026-11-27T05:00Z", TfsMapper.lastVoteTimes(threads).get(PERSON_A));
    }

    @Test
    void voterFallsBackToCommentAuthor()
    {
        JsonObject thread = voteThread(1, PERSON_A, "2026-11-26T05:00:00Z");

        thread.remove("identities");

        assertEquals(PERSON_A, TfsMapper.voter(thread));
    }

    // ------------------------------------------------------------------ comments

    @Test
    void systemOnlyThreadsGiveNoComments()
    {
        assertTrue(TfsMapper.comments(TfsFixtures.json("pr-201.json"), threads("threads-201.json")).isEmpty());

        assertTrue(TfsMapper.comments(TfsFixtures.json("pr-101.json"), threads("threads-101.json")).isEmpty());
    }

    @Test
    void humanCommentsOnlyAndDeletedThreadsDropped()
    {
        // PR 102: thread 2 (fixed, two comments), thread 3 (active, blocking), thread 4 deleted, the rest system.
        JsonArray rows = TfsMapper.comments(TfsFixtures.json("pr-102.json"), threads("threads-102.json"));

        List<String> ids = rows.stream().map(o -> ((JsonObject) o).getString("external_id")).collect(Collectors.toList());

        String pr = "tfs|" + CORE_REPO + "|102|";

        assertEquals(List.of(pr + "2|1", pr + "2|2", pr + "3|1"), ids);

        JsonObject first = rows.getJsonObject(0);

        assertEquals(PERSON_A, first.getString("author_account_id"));

        assertEquals("Please extract this retry loop into a helper.", first.getString("body"));

        assertEquals("2026-11-25T07:10Z", first.getString("commented_at"));

        assertEquals("tfs|" + CORE_REPO + "|102", first.getJsonObject("pull_request_id").getString("external_id"));
    }

    @Test
    void blockingThreadStateFollowsThreadStatus()
    {
        JsonArray rows = TfsMapper.comments(TfsFixtures.json("pr-102.json"), threads("threads-102.json"));

        assertTrue(rows.getJsonObject(0).getBoolean("is_resolved"), "a fixed thread is resolved");

        assertFalse(rows.getJsonObject(2).getBoolean("is_resolved"), "an active thread is still open");

        JsonArray pending = TfsMapper.comments(TfsFixtures.json("pr-103.json"), threads("threads-103.json"));

        assertFalse(pending.getJsonObject(0).getBoolean("is_resolved"), "a pending thread is still open");

        assertTrue(TfsMapper.isOpen(new JsonObject()));

        assertFalse(TfsMapper.isOpen(new JsonObject().put("status", "wontFix")));

        assertFalse(TfsMapper.isOpen(new JsonObject().put("status", "closed")));
    }

    // ------------------------------------------------------------------ first_review_hours

    @Test
    void firstReviewIsTheEarliestCommentByAnotherPerson()
    {
        // PR 102 by Person B opened 04:00; Person A comments 07:10, then votes later.
        assertEquals(3.2, TfsMapper.firstReviewHours(TfsFixtures.json("pr-102.json"), threads("threads-102.json")));
    }

    @Test
    void firstReviewCountsAVote()
    {
        // PR 201 opened 05:00; Person A's only reaction is a vote at 08:00.
        assertEquals(3.0, TfsMapper.firstReviewHours(TfsFixtures.json("pr-201.json"), threads("threads-201.json")));
    }

    @Test
    void authorsOwnActivityIsNoReview()
    {
        JsonObject pr = TfsFixtures.json("pr-201.json");

        JsonArray threads = new JsonArray().add(voteThread(1, pr.getJsonObject("createdBy").getString("id"),
                "2026-11-24T06:00:00Z"));

        assertNull(TfsMapper.firstReviewHours(pr, threads));

        assertNull(TfsMapper.firstReviewHours(TfsFixtures.json("pr-104.json"), threads("threads-104.json")));
    }

    @Test
    void pullRequestCarriesFirstReviewHours()
    {
        JsonObject row = TfsMapper.pullRequest(TfsFixtures.json("pr-201.json"), new JsonArray(),
                threads("threads-201.json"), "https://tfs.example.local:8443/DefaultCollection");

        assertEquals(3.0, row.getDouble("first_review_hours"));
    }

    // ------------------------------------------------------------------ helpers

    private static JsonObject byReviewer(JsonArray rows, String id)
    {
        return rows.stream().map(o -> (JsonObject) o).filter(r -> id.equals(r.getString("reviewer_account_id")))
                .findFirst().orElseThrow();
    }

    private static JsonObject voteThread(int id, String voter, String at)
    {
        JsonObject typed = new JsonObject().put("$type", "System.String");

        return new JsonObject()
                .put("id", id)
                .put("publishedDate", at)
                .put("isDeleted", false)
                .put("properties", new JsonObject()
                        .put("CodeReviewThreadType", typed.copy().put("$value", "VoteUpdate"))
                        .put("CodeReviewVotedByIdentity", typed.copy().put("$value", "1")))
                .put("identities", new JsonObject().put("1", new JsonObject().put("id", voter)))
                .put("comments", new JsonArray().add(new JsonObject()
                        .put("id", 1)
                        .put("commentType", "system")
                        .put("publishedDate", at)
                        .put("author", new JsonObject().put("id", voter))));
    }

    private static JsonArray threads(String file)
    {
        return TfsFixtures.json(file).getJsonArray("value");
    }
}
