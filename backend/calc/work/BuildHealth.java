package com.pulse.calc.work;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Build health (change tfs-build-attribution-and-pr-cleanup, task 4.3, design.md decision 5, spec work/build-health):
 * the summary of own PR breaks and the nightly regressions per definition and shared branch. Pure functions over plain
 * rows; the pull requests module loads the rows and applies visibility.
 *
 * <p>Own PR breaks come from PR rows as {@link PrStandard#checks} reads them ({@code buildState}, {@code status} and
 * {@code build}), so the summary and each PR's build check never disagree. Nightly regressions are about definitions
 * and branches, never people: no person field is read or written.
 */
public final class BuildHealth
{
    /** Attributions of the build check that count against the author. */
    public static final Set<String> COUNTED = Set.of(PrStandard.OWN_BREAK_ATTRIBUTION, "disputed", "kept");

    /** Attributions of a failed build that is left out of the score, with the label of its reason. */
    public static final Map<String, String> EXCLUDED = orderedOf(
            "infra", "Infra/timeout",
            "canceled", "Canceled",
            "no_evidence", "No evidence",
            "removed", "Removed");

    /** The most frequent failing tests listed. */
    public static final int TOP_TESTS = 10;

    /** A build result that counts as green, and as red. */
    private static final String GREEN = "succeeded";

    private static final String RED = "failed";

    private BuildHealth()
    {
    }

    /**
     * The failed builds of the given PR rows (as {@link PrStandard#checks} reads them), one row each, oldest first:
     * <pre>{@code {prId, number, title, repo, definitionName, workItemKey, tool, openedAt, authorId, authorName, reviewerIds: [personId],
     *   attribution, counted, category, why, failedTests: [name], dispute: {reason, raisedByName, raisedAt} | null}}</pre>
     * {@code dispute} is the author's dispute of the break (open, kept or removed since), so a manager reads its reason
     * where the break is listed.
     * Only failed builds are listed: a passed, pending or N/A ("no build policy") build is not a break; drafts are
     * left out. The rows carry who may see them, so the caller can keep the visible ones before
     * {@link #ownBreaks(List)}.
     */
    public static List<JsonObject> breaks(List<JsonObject> prs, JsonObject rules)
    {
        List<JsonObject> out = new ArrayList<>();

        for (JsonObject pr : prs)
        {
            if (PrStandard.draft(pr) || !RED.equals(pr.getString("buildState")))
            {
                continue;
            }

            JsonObject check = build(pr, rules);

            String attribution = check.getString("attribution");

            if (attribution == null)
            {
                continue;
            }

            JsonArray tests = new JsonArray();

            check.getJsonArray("failedTests", new JsonArray()).forEach(t -> tests.add(((JsonObject) t).getString("name")));

            JsonArray reviewers = new JsonArray();

            pr.getJsonArray("reviews", new JsonArray()).stream()
                    .map(r -> ((JsonObject) r).getString("reviewerId"))
                    .filter(id -> id != null && !reviewers.contains(id))
                    .forEach(reviewers::add);

            out.add(new JsonObject()
                    .put("prId", pr.getString("id"))
                    .put("number", pr.getString("number"))
                    .put("title", pr.getString("title"))
                    .put("repo", pr.getString("repo"))
                    .put("definitionName", definitionName(pr))
                    .put("workItemKey", pr.getString("workItemKey"))
                    .put("tool", pr.getString("tool"))
                    .put("openedAt", pr.getString("openedAt"))
                    .put("authorId", pr.getString("authorId"))
                    .put("authorName", pr.getString("authorName"))
                    .put("reviewerIds", reviewers)
                    .put("attribution", attribution)
                    .put("counted", COUNTED.contains(attribution))
                    .put("category", check.getString("category", "unknown"))
                    .put("why", check.getString("why"))
                    .put("failedTests", tests)
                    .put("dispute", dispute(pr)));
        }

        return out;
    }

    /**
     * The passed PR builds of the given PR rows (as {@link PrStandard#checks} reads them): the PRs whose build check
     * passed, drafts left out, oldest first, in the row shape of {@link #breaks} with {@code attribution "passed"}:
     * <pre>{@code {prId, number, title, repo, definitionName, workItemKey, tool, openedAt, authorId, authorName, reviewerIds: [personId],
     *   attribution: "passed", counted: false, category: null, why: null}}</pre>
     * With the counted breaks they are the judged PR builds; excluded failures (N/A) are neither.
     */
    public static List<JsonObject> passed(List<JsonObject> prs, JsonObject rules)
    {
        List<JsonObject> out = new ArrayList<>();

        for (JsonObject pr : prs)
        {
            if (PrStandard.draft(pr) || !Boolean.TRUE.equals(build(pr, rules).getValue("ok")))
            {
                continue;
            }

            JsonArray reviewers = new JsonArray();

            pr.getJsonArray("reviews", new JsonArray()).stream()
                    .map(r -> ((JsonObject) r).getString("reviewerId"))
                    .filter(id -> id != null && !reviewers.contains(id))
                    .forEach(reviewers::add);

            out.add(new JsonObject()
                    .put("prId", pr.getString("id"))
                    .put("number", pr.getString("number"))
                    .put("title", pr.getString("title"))
                    .put("repo", pr.getString("repo"))
                    .put("definitionName", definitionName(pr))
                    .put("workItemKey", pr.getString("workItemKey"))
                    .put("tool", pr.getString("tool"))
                    .put("openedAt", pr.getString("openedAt"))
                    .put("authorId", pr.getString("authorId"))
                    .put("authorName", pr.getString("authorName"))
                    .put("reviewerIds", reviewers)
                    .put("attribution", "passed")
                    .put("counted", false)
                    .putNull("category")
                    .putNull("why"));
        }

        return out;
    }

    /**
     * The passed PR builds summary of {@link #passed} rows and the {@link #ownBreaks} summary of the same user's breaks:
     * <pre>{@code {passed, judged, builds: [row without reviewerIds]}}</pre>
     * {@code judged} is passed plus counted breaks: excluded failures are not judged.
     */
    public static JsonObject passedBuilds(List<JsonObject> passed, JsonObject ownBreaks)
    {
        JsonArray builds = new JsonArray();

        passed.forEach(row ->
        {
            JsonObject item = row.copy();

            item.remove("reviewerIds");

            builds.add(item);
        });

        return new JsonObject()
                .put("passed", passed.size())
                .put("judged", passed.size() + ownBreaks.getInteger("counted", 0))
                .put("builds", builds);
    }

    /** {@link #ownBreaks(List)} over {@link #breaks} of the given PR rows. */
    public static JsonObject ownBreaks(List<JsonObject> prs, JsonObject rules)
    {
        return ownBreaks(breaks(prs, rules));
    }

    /**
     * The own PR breaks summary of {@link #breaks} rows (already limited to the ones the user can see):
     * <pre>{@code {counted, byCategory: {test, build_script, ...}, excluded, byReason: [{reason, label, count}],
     *   openDisputes, breaks: [{prId, number, title, repo, tool, openedAt, authorId, authorName, attribution, counted,
     *   category, why}], topTests: [{name, count, prs: [prId]}]}}</pre>
     * Counted breaks are grouped by category, excluded ones by reason (Infra/timeout, Canceled, No evidence, Removed,
     * always all four); the top tests are those of counted breaks, most frequent first.
     */
    public static JsonObject ownBreaks(List<JsonObject> breaks)
    {
        Map<String, Integer> byCategory = new TreeMap<>();

        Map<String, Integer> byReason = new LinkedHashMap<>();

        EXCLUDED.keySet().forEach(k -> byReason.put(k, 0));

        Map<String, Integer> testCounts = new LinkedHashMap<>();

        Map<String, Set<String>> testPrs = new LinkedHashMap<>();

        JsonArray listed = new JsonArray();

        int counted = 0;

        int excluded = 0;

        int disputes = 0;

        for (JsonObject row : breaks)
        {
            String attribution = row.getString("attribution");

            if (COUNTED.contains(attribution))
            {
                counted++;

                byCategory.merge(row.getString("category"), 1, Integer::sum);

                disputes += "disputed".equals(attribution) ? 1 : 0;

                for (Object name : row.getJsonArray("failedTests", new JsonArray()))
                {
                    testCounts.merge(String.valueOf(name), 1, Integer::sum);

                    testPrs.computeIfAbsent(String.valueOf(name), n -> new LinkedHashSet<>()).add(row.getString("prId"));
                }
            }
            else if (EXCLUDED.containsKey(attribution))
            {
                excluded++;

                byReason.merge(attribution, 1, Integer::sum);
            }

            JsonObject item = row.copy();

            item.remove("reviewerIds");

            item.remove("failedTests");

            listed.add(item);
        }

        JsonArray reasons = new JsonArray();

        byReason.forEach((reason, n) -> reasons.add(new JsonObject().put("reason", reason).put("label", EXCLUDED.get(reason)).put("count", n)));

        JsonArray top = new JsonArray();

        testCounts.entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed().thenComparing(Map.Entry.comparingByKey()))
                .limit(TOP_TESTS)
                .forEach(e -> top.add(new JsonObject().put("name", e.getKey()).put("count", e.getValue())
                        .put("prs", new JsonArray(new ArrayList<>(testPrs.get(e.getKey()))))));

        JsonObject categories = new JsonObject();

        byCategory.forEach(categories::put);

        return new JsonObject()
                .put("counted", counted)
                .put("byCategory", categories)
                .put("excluded", excluded)
                .put("byReason", reasons)
                .put("openDisputes", disputes)
                .put("breaks", listed)
                .put("topTests", top);
    }

    /**
     * The judged PR builds per author of the given PR rows (as {@link PrStandard#checks} reads them): a build is judged
     * when its check passed or failed, so an N/A build (no policy, Infra/timeout, Canceled, No evidence, Removed) or a
     * pending one is not, and drafts are left out, as in "Clean PR builds". One row per author with a PR, first seen
     * first: <pre>{@code {authorId, authorName, judged}}</pre>
     */
    public static List<JsonObject> judged(List<JsonObject> prs, JsonObject rules)
    {
        Map<String, JsonObject> out = new LinkedHashMap<>();

        for (JsonObject pr : prs)
        {
            String author = pr.getString("authorId");

            if (author == null || PrStandard.draft(pr))
            {
                continue;
            }

            JsonObject row = out.computeIfAbsent(author, a -> new JsonObject().put("authorId", a)
                    .put("authorName", pr.getString("authorName")).put("judged", 0));

            if (build(pr, rules).getValue("ok") instanceof Boolean)
            {
                row.put("judged", row.getInteger("judged") + 1);
            }
        }

        return new ArrayList<>(out.values());
    }

    /**
     * People · Build health: one row per author with a judged PR build or a failed one, over {@link #breaks} rows and
     * {@link #judged} rows (both already limited to the authors the user may see), most own breaks first, then by name:
     * <pre>{@code {personId, name, passed, ownBreaks, test, buildScript, judged, excluded, openDisputes}}</pre>
     * {@code passed} counts the person's {@link #passed} rows.
     * Own breaks are the counted ones ({@link #COUNTED}): {@code test} and {@code buildScript} split them by category
     * (a Keep on No evidence counts in neither). Excluded failures are the ones left out of the score.
     */
    public static JsonArray people(List<JsonObject> breaks, List<JsonObject> judged, List<JsonObject> passed)
    {
        Map<String, JsonObject> rows = new LinkedHashMap<>();

        for (JsonObject j : judged)
        {
            JsonObject row = person(rows, j.getString("authorId"), j.getString("authorName"));

            if (row != null)
            {
                row.put("judged", j.getInteger("judged", 0));
            }
        }

        for (JsonObject p : passed)
        {
            JsonObject row = person(rows, p.getString("authorId"), p.getString("authorName"));

            if (row != null)
            {
                row.put("passed", row.getInteger("passed") + 1);
            }
        }

        for (JsonObject b : breaks)
        {
            JsonObject row = person(rows, b.getString("authorId"), b.getString("authorName"));

            if (row == null)
            {
                continue;
            }

            String attribution = b.getString("attribution");

            if (COUNTED.contains(attribution))
            {
                row.put("ownBreaks", row.getInteger("ownBreaks") + 1);

                String category = b.getString("category");

                if ("test".equals(category))
                {
                    row.put("test", row.getInteger("test") + 1);
                }
                else if ("build_script".equals(category))
                {
                    row.put("buildScript", row.getInteger("buildScript") + 1);
                }

                if ("disputed".equals(attribution))
                {
                    row.put("openDisputes", row.getInteger("openDisputes") + 1);
                }
            }
            else if (EXCLUDED.containsKey(attribution))
            {
                row.put("excluded", row.getInteger("excluded") + 1);
            }
        }

        JsonArray out = new JsonArray();

        rows.values().stream()
                .filter(r -> r.getInteger("judged") > 0 || r.getInteger("ownBreaks") > 0 || r.getInteger("excluded") > 0)
                .sorted(Comparator.comparing((JsonObject r) -> -r.getInteger("ownBreaks"))
                        .thenComparing(r -> String.valueOf(r.getString("name")).toLowerCase())
                        .thenComparing(r -> r.getString("personId")))
                .forEach(out::add);

        return out;
    }

    private static JsonObject person(Map<String, JsonObject> rows, String id, String name)
    {
        if (id == null)
        {
            return null;
        }

        return rows.computeIfAbsent(id, k -> new JsonObject().put("personId", k).put("name", name)
                .put("passed", 0).put("ownBreaks", 0).put("test", 0).put("buildScript", 0).put("judged", 0).put("excluded", 0).put("openDisputes", 0));
    }

    /**
     * The build definition of the PR's build: the deciding failed build's when there is one, else the PR's latest PR
     * build ({@code buildDefinition} of the row); null when neither was read.
     */
    static String definitionName(JsonObject pr)
    {
        JsonObject build = pr.getValue("build") instanceof JsonObject b ? b : null;

        String failed = build == null ? null : build.getString("definitionName");

        return failed != null ? failed : pr.getString("buildDefinition");
    }

    /** The dispute raised on the PR's deciding build ({@code {reason, raisedByName, raisedAt}}), or null when none was. */
    static JsonObject dispute(JsonObject pr)
    {
        JsonObject build = pr.getValue("build") instanceof JsonObject b ? b : null;

        JsonObject dispute = build == null || !(build.getValue("dispute") instanceof JsonObject d) ? null : d;

        if (dispute == null || dispute.getString("reason") == null)
        {
            return null;
        }

        return new JsonObject()
                .put("reason", dispute.getString("reason"))
                .put("raisedByName", dispute.getString("raisedByName"))
                .put("raisedAt", dispute.getString("raisedAt"));
    }

    /** The build check of a PR row. */
    static JsonObject build(JsonObject pr, JsonObject rules)
    {
        return PrStandard.checks(pr, rules).stream().map(c -> (JsonObject) c)
                .filter(c -> "build".equals(c.getString("k"))).findFirst().orElse(new JsonObject());
    }

    /**
     * Nightly regressions: one row per definition and shared branch that ran in the period ({@code from} to {@code to},
     * by start date), over {@code runs} of those definitions oldest first, each {@code {id, definitionId,
     * definitionName, branch, commitId, result, startedAt (ISO), failedTests: [name]}}; runs before the period give the
     * last green and the flaky marks. A row:
     * <pre>{@code {definitionId, definitionName, branch, lastGreen: {id, startedAt, commitId} | null, noGreenSince,
     *   redStreak, latest: {id, result, startedAt, commitId}, failing: [name], newFailures: [name], flaky: [name],
     *   failingCount, flakyCount, runs}}</pre>
     * {@code noGreenSince} is the period start when no run was green in the period, else null. A test is flaky when it
     * failed on a commit the same definition also built green.
     */
    public static JsonArray nightly(List<JsonObject> runs, LocalDate from, LocalDate to)
    {
        Map<String, List<JsonObject>> groups = new LinkedHashMap<>();

        for (JsonObject run : runs)
        {
            groups.computeIfAbsent(run.getString("definitionId") + "\u0000" + run.getString("branch"), k -> new ArrayList<>()).add(run);
        }

        JsonArray out = new JsonArray();

        for (List<JsonObject> group : groups.values())
        {
            group.sort(Comparator.comparing((JsonObject r) -> r.getString("startedAt", "")).thenComparing(r -> r.getString("id")));

            List<JsonObject> upTo = group.stream().filter(r -> !after(r, to) && r.getString("result") != null).toList();

            if (upTo.stream().noneMatch(r -> !before(r, from)))
            {
                continue;
            }

            JsonObject latest = upTo.get(upTo.size() - 1);

            JsonObject previous = upTo.size() > 1 ? upTo.get(upTo.size() - 2) : null;

            JsonObject lastGreen = null;

            int streak = 0;

            boolean counting = true;

            for (int i = upTo.size() - 1; i >= 0; i--)
            {
                JsonObject run = upTo.get(i);

                if (counting && RED.equals(run.getString("result")))
                {
                    streak++;
                }
                else
                {
                    counting = false;
                }

                if (lastGreen == null && GREEN.equals(run.getString("result")))
                {
                    lastGreen = run;
                }
            }

            Set<String> greenCommits = new HashSet<>();

            upTo.stream().filter(r -> GREEN.equals(r.getString("result")) && r.getString("commitId") != null)
                    .forEach(r -> greenCommits.add(r.getString("commitId")));

            Set<String> flaky = new TreeSet<>();

            for (JsonObject run : upTo)
            {
                if (RED.equals(run.getString("result")) && greenCommits.contains(run.getString("commitId")))
                {
                    run.getJsonArray("failedTests", new JsonArray()).forEach(t -> flaky.add(String.valueOf(t)));
                }
            }

            List<String> failing = names(latest);

            List<String> fresh = newFailures(latest, previous);

            JsonObject first = upTo.get(0);

            boolean greenInPeriod = lastGreen != null && !before(lastGreen, from);

            out.add(new JsonObject()
                    .put("definitionId", latest.getString("definitionId"))
                    .put("definitionName", latest.getString("definitionName", first.getString("definitionName")))
                    .put("branch", latest.getString("branch"))
                    .put("lastGreen", lastGreen == null ? null : runRef(lastGreen))
                    .put("noGreenSince", greenInPeriod ? null : from == null ? null : from.toString())
                    .put("redStreak", streak)
                    .put("latest", runRef(latest).put("result", latest.getString("result")))
                    .put("failing", new JsonArray(failing))
                    .put("newFailures", new JsonArray(fresh))
                    .put("flaky", new JsonArray(new ArrayList<>(flaky)))
                    .put("failingCount", failing.size())
                    .put("flakyCount", flaky.size())
                    .put("runs", (int) upTo.stream().filter(r -> !before(r, from)).count()));
        }

        out.getList().sort(Comparator.comparing((Object o) -> -((JsonObject) o).getInteger("redStreak"))
                .thenComparing(o -> String.valueOf(((JsonObject) o).getString("definitionName")))
                .thenComparing(o -> String.valueOf(((JsonObject) o).getString("branch"))));

        return out;
    }

    /** The tests that failed in {@code run} and not in {@code previous} (all of them when there is no previous run). */
    public static List<String> newFailures(JsonObject run, JsonObject previous)
    {
        Set<String> before = previous == null ? Set.of() : new HashSet<>(names(previous));

        return names(run).stream().filter(t -> !before.contains(t)).toList();
    }

    /** Whether a red run built the same commit as the run before it: no commit range, no PRs (design.md decision 5). */
    public static boolean sameCommit(JsonObject run, JsonObject previous)
    {
        return previous != null && run.getString("commitId") != null && run.getString("commitId").equals(previous.getString("commitId"));
    }

    private static List<String> names(JsonObject run)
    {
        List<String> out = new ArrayList<>();

        run.getJsonArray("failedTests", new JsonArray()).forEach(t -> out.add(String.valueOf(t)));

        return out.stream().distinct().sorted().toList();
    }

    private static JsonObject runRef(JsonObject run)
    {
        return new JsonObject().put("id", run.getString("id")).put("startedAt", run.getString("startedAt"))
                .put("commitId", run.getString("commitId"));
    }

    private static boolean before(JsonObject run, LocalDate day)
    {
        return day != null && run.getString("startedAt") != null && LocalDate.parse(run.getString("startedAt").substring(0, 10)).isBefore(day);
    }

    private static boolean after(JsonObject run, LocalDate day)
    {
        return day != null && run.getString("startedAt") != null && LocalDate.parse(run.getString("startedAt").substring(0, 10)).isAfter(day);
    }

    private static Map<String, String> orderedOf(String... pairs)
    {
        Map<String, String> out = new LinkedHashMap<>();

        for (int i = 0; i < pairs.length; i += 2)
        {
            out.put(pairs[i], pairs[i + 1]);
        }

        return Collections.unmodifiableMap(out);
    }
}
