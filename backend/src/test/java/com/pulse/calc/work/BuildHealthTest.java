package com.pulse.calc.work;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Change tfs-build-attribution-and-pr-cleanup, task 4.3 (spec work/build-health "Build health summary", "Nightly
 * regressions"): the own-break summary over PR rows as the build check reads them, and the nightly regressions per
 * definition and branch. Pure functions; the route tests cover visibility.
 */
class BuildHealthTest
{
    private static final LocalDate FROM = LocalDate.parse("2026-11-01");

    private static final LocalDate TO = LocalDate.parse("2026-11-30");

    /** The spec's example: 4 test breaks, 2 build/script breaks and 5 agent timeouts give 6 counted and 5 excluded. */
    @Test
    void theSummaryCountsOwnBreaksByCategoryAndExcludesTimeouts()
    {
        List<JsonObject> prs = new ArrayList<>();

        for (int i = 0; i < 4; i++)
        {
            prs.add(pr("t" + i, build("test", null, "Suite.A", i < 2 ? "Suite.B" : null)));
        }

        prs.add(pr("s0", build("build_script", null)));
        prs.add(pr("s1", build("build_script", "open")));

        for (int i = 0; i < 5; i++)
        {
            prs.add(pr("i" + i, build("infra", null)));
        }

        prs.add(pr("passed", null).put("buildState", "passed"));
        prs.add(pr("draft", build("test", null)).put("isDraft", true));

        JsonObject out = BuildHealth.ownBreaks(prs, new JsonObject());

        assertEquals(6, out.getInteger("counted"));
        assertEquals(new JsonObject().put("build_script", 2).put("test", 4), out.getJsonObject("byCategory"));
        assertEquals(5, out.getInteger("excluded"));
        assertEquals(new JsonObject().put("reason", "infra").put("label", "Infra/timeout").put("count", 5),
                out.getJsonArray("byReason").getJsonObject(0));
        assertEquals(1, out.getInteger("openDisputes"));
        assertEquals(11, out.getJsonArray("breaks").size(), "passed builds and drafts are not breaks");
        assertEquals("Suite.A", out.getJsonArray("topTests").getJsonObject(0).getString("name"));
        assertEquals(4, out.getJsonArray("topTests").getJsonObject(0).getInteger("count"));
        assertEquals(2, out.getJsonArray("topTests").getJsonObject(1).getInteger("count"));
        assertFalse(out.getJsonArray("breaks").getJsonObject(0).containsKey("reviewerIds"));
    }

    @Test
    void decisionsMoveBreaksBetweenCountedAndRemoved()
    {
        List<JsonObject> rows = BuildHealth.breaks(List.of(
                pr("kept", build("unknown", "kept")),
                pr("removed", build("test", "removed").put("dispute", new JsonObject().put("state", "removed").put("removedAs", "flaky"))),
                pr("canceled", build("canceled", null))), new JsonObject());

        assertEquals("kept", rows.get(0).getString("attribution"));
        assertTrue(rows.get(0).getBoolean("counted"), "Keep on No evidence counts it");
        assertEquals("removed", rows.get(1).getString("attribution"));
        assertFalse(rows.get(1).getBoolean("counted"));

        JsonObject out = BuildHealth.ownBreaks(rows);

        assertEquals(1, out.getInteger("counted"));
        assertEquals(2, out.getInteger("excluded"));
        assertEquals(1, reason(out, "removed"));
        assertEquals(1, reason(out, "canceled"));
    }

    @Test
    void sameCommitRedMarksTheTestFlaky()
    {
        JsonArray rows = BuildHealth.nightly(List.of(
                run("1", "d1", "x", "succeeded", "2026-11-02"),
                run("2", "d1", "x", "failed", "2026-11-03", "Suite.A")), FROM, TO);

        JsonObject row = rows.getJsonObject(0);

        assertEquals(new JsonArray().add("Suite.A"), row.getJsonArray("flaky"));
        assertEquals(1, row.getInteger("redStreak"));
        assertEquals("1", row.getJsonObject("lastGreen").getString("id"));
        assertNull(row.getValue("noGreenSince"));
        assertTrue(BuildHealth.sameCommit(run("2", "d1", "x", "failed", "2026-11-03"), run("1", "d1", "x", "succeeded", "2026-11-02")));
    }

    @Test
    void aNeverGreenDefinitionShowsNoGreenRunSinceThePeriodStart()
    {
        JsonArray rows = BuildHealth.nightly(List.of(
                run("0", "d2", "a", "succeeded", "2026-10-20"),
                run("1", "d2", "b", "failed", "2026-11-02", "Suite.A"),
                run("2", "d2", "c", "failed", "2026-11-03", "Suite.A", "Suite.B")), FROM, TO);

        JsonObject row = rows.getJsonObject(0);

        assertEquals("2026-11-01", row.getString("noGreenSince"));
        assertEquals("0", row.getJsonObject("lastGreen").getString("id"), "the last green before the period");
        assertEquals(2, row.getInteger("redStreak"));
        assertEquals(new JsonArray().add("Suite.A").add("Suite.B"), row.getJsonArray("failing"));
        assertEquals(new JsonArray().add("Suite.B"), row.getJsonArray("newFailures"));
        assertTrue(row.getJsonArray("flaky").isEmpty());
        assertEquals(2, row.getInteger("runs"), "runs in the period");
        assertFalse(row.encode().contains("author"), "no person field");
    }

    @Test
    void definitionsWithoutARunInThePeriodAreLeftOutAndTheReddestComesFirst()
    {
        JsonArray rows = BuildHealth.nightly(List.of(
                run("0", "old", "a", "failed", "2026-10-20"),
                run("1", "green", "a", "succeeded", "2026-11-02"),
                run("2", "red", "b", "failed", "2026-11-02")), FROM, TO);

        assertEquals(2, rows.size());
        assertEquals("red", rows.getJsonObject(0).getString("definitionId"));
    }

    // ------------------------------------------------------------------ helpers

    /**
     * People · Build health: own breaks split by category, judged PR builds (passed and failed, never N/A, pending or
     * drafts), excluded failures and open disputes per author, most own breaks first.
     */
    @Test
    void peopleRowsCountOwnBreaksAgainstJudgedBuildsPerAuthor()
    {
        List<JsonObject> prs = List.of(
                by("b", "Person B", pr("b1", build("test", null, "Suite.A"))),
                by("b", "Person B", pr("b2", build("build_script", "open"))),
                by("b", "Person B", pr("b3", null).put("buildState", "passed")),
                by("b", "Person B", pr("b4", build("infra", null))),
                by("b", "Person B", pr("b5", build("test", null)).put("isDraft", true)),
                by("a", "Person A", pr("a1", null).put("buildState", "passed")),
                by("a", "Person A", pr("a2", build("unknown", null))),
                by("c", "Person C", pr("c1", build("canceled", null))));

        JsonArray people = BuildHealth.people(BuildHealth.breaks(prs, new JsonObject()), BuildHealth.judged(prs, new JsonObject()),
                BuildHealth.passed(prs, new JsonObject()));

        assertEquals(3, people.size());

        JsonObject b = people.getJsonObject(0);

        assertEquals("b", b.getString("personId"), "most own breaks first");
        assertEquals(2, b.getInteger("ownBreaks"));
        assertEquals(1, b.getInteger("test"));
        assertEquals(1, b.getInteger("buildScript"));
        assertEquals(3, b.getInteger("judged"), "two breaks and a pass; the timeout and the draft are not judged");
        assertEquals(1, b.getInteger("passed"));
        assertEquals(1, b.getInteger("excluded"));
        assertEquals(1, b.getInteger("openDisputes"));

        JsonObject a = people.getJsonObject(1);

        assertEquals("Person A", a.getString("name"), "then by name");
        assertEquals(0, a.getInteger("ownBreaks"));
        assertEquals(1, a.getInteger("judged"));
        assertEquals(1, a.getInteger("passed"), "a passed build, no breaks");
        assertEquals(1, a.getInteger("excluded"), "No evidence is excluded");

        JsonObject c = people.getJsonObject(2);

        assertEquals(0, c.getInteger("judged"));
        assertEquals(1, c.getInteger("excluded"), "a person with only excluded failures is still listed");
    }

    /** Passed PR builds: the PRs whose build check passed, drafts and N/A left out; with counted breaks they are judged. */
    @Test
    void passedBuildsAreThePassingChecksAndCountTowardJudged()
    {
        List<JsonObject> prs = List.of(
                by("a", "Person A", pr("p1", null).put("buildState", "passed")),
                by("a", "Person A", pr("p2", null).put("buildState", "passed").put("isDraft", true)),
                by("a", "Person A", pr("f1", build("test", null))),
                by("b", "Person B", pr("i1", build("infra", null))),
                by("b", "Person B", pr("n1", null).put("buildState", "na")));

        List<JsonObject> passed = BuildHealth.passed(prs, new JsonObject());

        assertEquals(1, passed.size(), "a draft, a failure, an excluded failure and no build policy are not passes");
        assertEquals("p1", passed.get(0).getString("prId"));
        assertEquals("passed", passed.get(0).getString("attribution"));
        assertFalse(passed.get(0).getBoolean("counted"));

        JsonObject summary = BuildHealth.passedBuilds(passed, BuildHealth.ownBreaks(prs, new JsonObject()));

        assertEquals(1, summary.getInteger("passed"));
        assertEquals(2, summary.getInteger("judged"), "one pass and one counted break; the timeout is not judged");
        assertFalse(summary.getJsonArray("builds").getJsonObject(0).containsKey("reviewerIds"));
    }

    /**
     * Every PR build row names its repo, build definition and Jira key, so Build health can tell apart the PRs raised
     * for one ticket in several repos: a break takes its failed build's definition, a pass the PR's latest PR build's.
     */
    @Test
    void buildRowsCarryRepoDefinitionAndJiraKey()
    {
        JsonObject failed = pr("f1", build("test", null).put("definitionName", "Server PR"))
                .put("workItemKey", "ABC-12").put("buildDefinition", "Older definition");
        JsonObject other = pr("f2", build("test", null)).put("repo", "ui").put("workItemKey", "ABC-12").put("buildDefinition", "UI PR");
        JsonObject passed = pr("p1", null).put("buildState", "passed").put("repo", "agent").put("workItemKey", "ABC-12")
                .put("buildDefinition", "Agent PR");

        List<JsonObject> breaks = BuildHealth.breaks(List.of(failed, other, passed), new JsonObject());

        assertEquals("core", breaks.get(0).getString("repo"));
        assertEquals("Server PR", breaks.get(0).getString("definitionName"), "the failed build's own definition");
        assertEquals("ABC-12", breaks.get(0).getString("workItemKey"));
        assertEquals("UI PR", breaks.get(1).getString("definitionName"), "else the PR's latest PR build");
        assertEquals("ui", breaks.get(1).getString("repo"));

        JsonObject pass = BuildHealth.passed(List.of(failed, other, passed), new JsonObject()).get(0);

        assertEquals("agent", pass.getString("repo"));
        assertEquals("Agent PR", pass.getString("definitionName"));
        assertEquals("ABC-12", pass.getString("workItemKey"));
        assertEquals("ABC-12", BuildHealth.ownBreaks(breaks).getJsonArray("breaks").getJsonObject(1).getString("workItemKey"),
                "the summary keeps them for the table");
        assertNull(BuildHealth.breaks(List.of(pr("n1", build("test", null))), new JsonObject()).get(0).getString("workItemKey"));
    }

    /** A disputed break carries the dispute's reason, who raised it and when; a break without a dispute carries null. */
    @Test
    void aDisputedBreakCarriesItsReason()
    {
        JsonObject disputed = build("build_script", null);

        disputed.put("dispute", new JsonObject().put("state", "open").put("reason", "The agent ran out of disk, not my change")
                .put("raisedByName", "Person A").put("raisedAt", "2026-11-20T09:30:00Z"));

        List<JsonObject> rows = BuildHealth.breaks(List.of(pr("d1", disputed), pr("o1", build("test", null))), new JsonObject());

        assertEquals("disputed", rows.get(0).getString("attribution"));
        assertEquals(new JsonObject().put("reason", "The agent ran out of disk, not my change").put("raisedByName", "Person A")
                .put("raisedAt", "2026-11-20T09:30:00Z"), rows.get(0).getJsonObject("dispute"));
        assertNull(rows.get(1).getValue("dispute"));
        assertEquals("The agent ran out of disk, not my change",
                BuildHealth.ownBreaks(rows).getJsonArray("breaks").getJsonObject(0).getJsonObject("dispute").getString("reason"),
                "the summary keeps it for the table");
    }

    private static JsonObject by(String author, String name, JsonObject pr)
    {
        return pr.put("authorId", author).put("authorName", name);
    }

    private static int reason(JsonObject out, String reason)
    {
        return out.getJsonArray("byReason").stream().map(o -> (JsonObject) o).filter(o -> reason.equals(o.getString("reason")))
                .findFirst().orElseThrow().getInteger("count");
    }

    private static JsonObject pr(String id, JsonObject build)
    {
        return new JsonObject().put("id", id).put("number", "!" + id).put("title", "PROJ-1 Change " + id).put("repo", "core")
                .put("tool", "tfs").put("status", "Completed").put("authorId", "a-" + id).put("authorName", "Person A")
                .put("buildState", "failed").put("isDraft", false).put("build", build).put("reviews", new JsonArray());
    }

    private static JsonObject build(String category, String decision, String... tests)
    {
        JsonArray failed = new JsonArray();

        for (String t : tests)
        {
            if (t != null)
            {
                failed.add(new JsonObject().put("name", t).put("message", "Assertion failed"));
            }
        }

        return new JsonObject().put("externalId", "tfs|1").put("category", category).put("result", "failed")
                .put("testsTruncated", false).put("timeout", false).put("failedTests", failed)
                .put("dispute", decision == null ? null : new JsonObject().put("state", decision));
    }

    private static JsonObject run(String id, String definition, String commit, String result, String day, String... tests)
    {
        return new JsonObject().put("id", id).put("definitionId", definition).put("definitionName", "Nightly " + definition)
                .put("branch", "master").put("commitId", commit).put("result", result).put("startedAt", day + "T20:00:00Z")
                .put("failedTests", new JsonArray(List.of((Object[]) tests)));
    }
}
