package com.pulse.calc.work;

import com.pulse.calc.core.RuleCatalogue;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * The PR standard and the review comment standard (task 10.1, spec work/pull-requests, reference
 * section 7.3), ported from the prototype's {@code titleRe}, {@code cmtClass}, {@code prChecks},
 * {@code prScore}, {@code prStats} and the aggregation of {@code prTeam}, {@code checkBars} and
 * {@code cmtBreak} (app.js ~1524-1590). Pure functions over plain data.
 *
 * <p>A pull request is {@code {id, authorId, title, suggestedTitle, workItemKey, status, openedAt,
 * linesChanged, filesChanged, hasSummary, hasTesting, hasRisk, buildPassed, buildState, isDraft, sizeApproximate,
 * descriptionHeadings, firstReviewHours, reviews: [{reviewerId, vote, comments: [{body, isResolved}]}]}};
 * {@code buildPassed} null means no build result yet. Rules are {@code prTitle}, {@code prMaxLines},
 * {@code prMinAppr}, {@code prCmtMin}, {@code prItem}, {@code prDesc}, {@code prDescHeadings}, {@code prMinSample}
 * and {@code prThreads} ({@code prThreadsTfs} for TFS PRs, default off: see {@link RuleCatalogue#threadsOn}).
 *
 * <p>Change tfs-live-connector (design.md decision 8) adds live TFS rows:
 * <ul>
 *   <li>a draft ({@code isDraft}) is left out of every figure;</li>
 *   <li>{@code buildState} {@code na} (no build policy on the target branch) makes the build check N/A: {@code ok}
 *       null like Pending, marked {@code na}, and left out of the score;</li>
 *   <li>an approximate size ({@code sizeApproximate}, more files than the counting cap) fails the size check and
 *       counts as big for rubber-stamp;</li>
 *   <li>the description check reads {@code descriptionHeadings} against {@code prDescHeadings}; a seed row has no
 *       headings and is judged on its booleans as the headings summary, how it was tested and risk / rollback;</li>
 *   <li>below {@code prMinSample} comments written the comment mix, and below it reviews given the rubber-stamp
 *       count, read "insufficient" and feed no figure.</li>
 * </ul>
 * A rule missing from the rule set reads the prototype's behaviour (the three-part template, no minimum sample), so
 * the prototype oracle still holds; a rule set from the database always carries the catalogue defaults
 * ({@code RuleCatalogue.withDefaults}).
 */
public final class PrStandard
{

    /**
     * The title rule used when the configured pattern is not a valid regular expression.
     */
    public static final String DEFAULT_TITLE = "^[A-Z]+-\\d+ (feat|fix|refactor|perf|test|docs|chore)(\\([a-z0-9-]+\\))?: \\S.{8,70}[^.]$";

    /**
     * An approval without comments on a PR bigger than this is a rubber-stamp.
     */
    public static final int RUBBER_STAMP_LINES = 200;

    public static final String STANDARD = "Standard";

    /**
     * An issue, suggestion or todo shorter than {@code prCmtMin} after its label (spec work/pull-requests
     * "Short issue comment"; the prototype calls it "Needs a reason").
     */
    public static final String TOO_SHORT = "Too short";

    private static final Pattern LABELLED = Pattern.compile(
            "^(praise|suggestion|issue|question|nitpick|todo|thought|chore)(\\s*\\((blocking|non-blocking|if-minor)\\))?:\\s*(.+)$",
            Pattern.CASE_INSENSITIVE);

    /** Splits text into the words of the PR keyword classes: runs of letters and digits. */
    private static final Pattern NON_WORD = Pattern.compile("[^a-z0-9]+");

    private static final Pattern NEEDS_LENGTH = Pattern.compile("^(issue|suggestion|todo)$", Pattern.CASE_INSENSITIVE);

    private static final Pattern BLOCKING = Pattern.compile("^(issue|todo)|\\(blocking\\)", Pattern.CASE_INSENSITIVE);

    /** The prototype's description template, read when a rule set has no {@code prDescHeadings}. */
    private static final JsonArray TEMPLATE_HEADINGS = new JsonArray().add("summary").add("how it was tested").add("risk|rollback");

    /** {@code buildState} of a PR whose target branch has no build policy. */
    public static final String BUILD_NA = "na";

    /** {@code state} of a minimum-sample figure below the minimum. */
    public static final String INSUFFICIENT = "insufficient";

    /** Vote of a reviewer who has not voted: not a review given. */
    private static final String NO_VOTE = "No vote";

    private PrStandard()
    {
    }

    /**
     * {@code titleRe}: the configured title rule, or the default when it does not compile.
     */
    public static Pattern titleRule(JsonObject rules)
    {
        try
        {
            return Pattern.compile(rules.getString("prTitle", DEFAULT_TITLE));
        }
        catch (PatternSyntaxException e)
        {
            return Pattern.compile(DEFAULT_TITLE);
        }
    }

    public static boolean titleOk(String title, JsonObject rules)
    {
        return title != null && titleRule(rules).matcher(title).find();
    }

    /**
     * {@code cmtClass}: [tone, class] of a review comment: Standard, No label, Too short · no label, or
     * Too short (an issue, suggestion or todo shorter than {@code prCmtMin} after its label). Deviation:
     * the prototype names the last class "Needs a reason"; the spec's scenario and the product decision
     * name it "Too short".
     */
    public static JsonArray commentClass(String text, JsonObject rules)
    {
        int min = rules.getInteger("prCmtMin", 20);

        Matcher m = LABELLED.matcher(text);

        if (!m.matches())
        {
            return text.length() < min
                    ? new JsonArray().add("danger").add("Too short · no label")
                    : new JsonArray().add("accent").add("No label");
        }

        if (NEEDS_LENGTH.matcher(m.group(1)).matches() && m.group(4).length() < min)
        {
            return new JsonArray().add("accent").add(TOO_SHORT);
        }

        return new JsonArray().add("ok").add(STANDARD);
    }

    /**
     * {@code prChecks}: one {@code {k, l, ok, why}} per check that is switched on. {@code ok} is null
     * (Pending) when the check cannot be judged yet: approvals and threads of an open PR, and its build
     * until a result exists.
     */
    public static JsonArray checks(JsonObject pr, JsonObject rules)
    {
        boolean active = "Active".equals(pr.getString("status"));

        int approvals = approvals(pr);

        int openBlocking = 0;

        for (JsonObject comment : comments(pr))
        {
            if (!comment.getBoolean("isResolved", false) && BLOCKING.matcher(comment.getString("body", "")).find())
            {
                openBlocking++;
            }
        }

        List<String> missing = missingHeadings(pr, rules);

        int maxLines = rules.getInteger("prMaxLines", 400);

        int minApprovals = rules.getInteger("prMinAppr", 2);

        int lines = pr.getInteger("linesChanged", 0);

        Boolean build = buildResult(pr);

        JsonArray out = new JsonArray();

        out.add(check("title", "Title follows the standard", titleOk(pr.getString("title"), rules),
                "Suggested: " + pr.getString("suggestedTitle")));

        if (rules.getBoolean("prItem", true))
        {
            String item = pr.getString("workItemKey");

            out.add(check("item", "Linked work item", item != null && !item.isEmpty(),
                    "Link the Jira / TFS work item so the PR counts toward the task"));
        }

        String descMode = RuleCatalogue.descMode(rules, pr.getString("tool"));

        if ("required".equals(descMode))
        {
            out.add(check("desc", "Description template complete", missing.isEmpty(), "Missing: " + String.join(", ", missing)));
        }
        else if ("advisory".equals(descMode))
        {
            out.add(advisoryDescription(pr, rules));
        }

        if (approximate(pr))
        {
            int files = pr.getInteger("filesChanged", 0);

            out.add(check("size", "Size ≤ " + maxLines + " lines", false, indian(files) + " files — size approximate: "
                    + "more files than Pulse counts lines for. Split into smaller PRs"));
        }
        else
        {
            out.add(check("size", "Size ≤ " + maxLines + " lines", lines <= maxLines, indian(lines) + " lines — split into smaller PRs"));
        }

        out.add(check("appr", "≥ " + minApprovals + " approval" + (minApprovals > 1 ? "s" : ""),
                active ? null : approvals >= minApprovals,
                active ? "In review" : approvals + " approval" + (approvals == 1 ? "" : "s") + " before merge"));

        out.add(buildCheck(pr, active, build));

        if (RuleCatalogue.threadsOn(rules, pr.getString("tool")))
        {
            out.add(check("threads", "Blocking threads resolved before merge", active ? null : openBlocking == 0,
                    openBlocking + " blocking thread" + (openBlocking == 1 ? "" : "s") + " still open at merge"));
        }

        return out;
    }

    /**
     * {@code prScore}: passed / judged checks (Pending left out); 1 when nothing can be judged.
     */
    public static double score(JsonObject pr, JsonObject rules)
    {
        int judged = 0;

        int passed = 0;

        for (Object item : checks(pr, rules))
        {
            Boolean ok = ((JsonObject) item).getBoolean("ok");

            if (ok != null)
            {
                judged++;

                if (ok)
                {
                    passed++;
                }
            }
        }

        return judged == 0 ? 1 : (double) passed / judged;
    }

    /**
     * {@code prStats} of one person over PRs opened between {@code from} and {@code to} (null for All):
     * {@code {mine, merged, active, comp, title, size, big, rv, cm, std, stdPct, stamps, firstRev}} where
     * {@code mine} and {@code rv} (PRs they reviewed) are PR ids and {@code cm} the comments they wrote.
     * Abandoned PRs are not theirs to count but still count as reviewed. Drafts count nowhere.
     *
     * <p>{@code commentSample} and {@code stampSample} are {@code {state, count, min, unit}}: comments written and
     * reviews given (votes on others' PRs) against {@code prMinSample}. Below it the state is
     * {@value #INSUFFICIENT}: {@code stdPct} is null (the comment mix feeds no score) and the rubber-stamp count
     * is not to be shown, though {@code stamps} still holds it.
     */
    public static JsonObject person(String personId, Collection<JsonObject> prs, LocalDate from, LocalDate to, JsonObject rules)
    {
        return person(personId, prs, from, to, rules, Set.of());
    }

    /**
     * {@link #person(String, Collection, LocalDate, LocalDate, JsonObject)} with review signals off for the repos in
     * {@code signalsOff} (change tfs-build-attribution-and-pr-cleanup, task 3.3): a review on a PR of such a repo still
     * counts as reviewed, but its comments and approval feed neither the comment mix ({@code cm}, {@code stdPct},
     * {@code commentSample}) nor rubber-stamp ({@code stamps}, {@code stampSample}), so nothing downstream
     * (Collaboration, appraisal evidence, achievements, the Action center) reads them.
     */
    public static JsonObject person(String personId, Collection<JsonObject> prs, LocalDate from, LocalDate to, JsonObject rules,
                                    Set<String> signalsOff)
    {
        List<JsonObject> mine = new ArrayList<>();

        JsonArray reviewed = new JsonArray();

        JsonArray written = new JsonArray();

        int stamps = 0;

        int given = 0;

        List<Double> turnaround = new ArrayList<>();

        for (JsonObject pr : prs)
        {
            if (draft(pr) || !within(pr, from, to))
            {
                continue;
            }

            if (personId.equals(pr.getString("authorId")) && !"Abandoned".equals(pr.getString("status")))
            {
                mine.add(pr);
            }

            for (Object item : pr.getJsonArray("reviews", new JsonArray()))
            {
                JsonObject review = (JsonObject) item;

                if (!personId.equals(review.getString("reviewerId")))
                {
                    continue;
                }

                reviewed.add(pr.getString("id"));

                Long opened = pr.getLong("openedEpoch");

                Long decided = review.getLong("reviewedEpoch");

                if (opened != null && decided != null && decided >= opened)
                {
                    turnaround.add((decided - opened) / 3600.0);
                }

                if (signalsOff.contains(String.valueOf(pr.getString("repo"))))
                {
                    continue;
                }

                if (!personId.equals(pr.getString("authorId")) && voted(review))
                {
                    given++;
                }

                JsonArray comments = review.getJsonArray("comments", new JsonArray());

                comments.forEach(c -> written.add(((JsonObject) c).getString("body")));

                if (rubberStamp(pr, review))
                {
                    stamps++;
                }
            }
        }

        int standard = countStandard(written, rules);

        JsonObject commentSample = sample(written.size(), rules, "comments");

        boolean enoughComments = !INSUFFICIENT.equals(commentSample.getString("state"));

        int maxLines = rules.getInteger("prMaxLines", 400);

        return new JsonObject()
                .put("mine", ids(mine))
                .put("merged", count(mine, "Completed"))
                .put("active", count(mine, "Active"))
                .put("comp", compliance(mine, rules))
                .put("title", (int) mine.stream().filter(pr -> titleOk(pr.getString("title"), rules)).count())
                .put("size", SprintMetrics.median(numbers(mine.stream().filter(pr -> !approximate(pr)).toList(), "linesChanged")))
                .put("big", (int) mine.stream().filter(pr -> big(pr, maxLines)).count())
                .put("rv", reviewed)
                .put("cm", written)
                .put("std", standard)
                .put("stdPct", written.isEmpty() || !enoughComments ? null : (int) Math.round(standard * 100.0 / written.size()))
                .put("stamps", stamps)
                .put("commentSample", commentSample)
                .put("stampSample", sample(given, rules, "reviews"))
                .put("firstRev", SprintMetrics.median(numbers(mine, "firstReviewHours")))
                .put("turnaround", turnaround.isEmpty() ? null : Math.round(SprintMetrics.median(turnaround) * 10) / 10.0)
                .put("builds", builds(mine))
                .put("kinds", kinds(mine))
                .put("repos", repos(mine))
                .put("noWorkItem", (int) mine.stream()
                        .filter(pr -> "Completed".equals(pr.getString("status")))
                        .filter(pr -> pr.getString("workItemKey") == null || pr.getString("workItemKey").isBlank())
                        .count())
                .put("automation", (int) mine.stream()
                        .filter(pr -> "Completed".equals(pr.getString("status")))
                        .filter(PrStandard::automation)
                        .count())
                .put("tests", (int) mine.stream()
                        .filter(pr -> "Completed".equals(pr.getString("status")))
                        .filter(PrStandard::tests)
                        .count());
    }

    /**
     * Words of the automation class ("Internal tools, scripts & automation PRs"), looked for in the title, source branch
     * and repository (change culture-data-coverage, design decision 2).
     */
    public static final Set<String> AUTOMATION_WORDS = Set.of("pipeline", "ci", "script", "automation", "infra");

    /** Words of the refactor/perf class ("Core refactoring / perf PRs"), looked for in the title and linked labels. */
    public static final Set<String> REFACTOR_PERF_WORDS = Set.of("refactor", "perf", "performance");

    /**
     * Words of the tests class ("Reusable templates & test coverage"), looked for in the title and linked labels;
     * {@code testing} so that a label such as "Automation-Testing" counts.
     */
    public static final Set<String> TEST_WORDS = Set.of("test", "testing", "junit", "pytest", "template");

    /**
     * The words of the texts in lower case, split on anything but letters and digits ("QA Pipeline" → qa, pipeline;
     * "feature/ci-fix" → feature, ci, fix). A word ending in s is also kept without it, so a plural matches its
     * singular ("scripts" → script).
     */
    static Set<String> words(Collection<String> texts)
    {
        Set<String> out = new HashSet<>();

        for (String text : texts)
        {
            if (text == null)
            {
                continue;
            }

            for (String word : NON_WORD.split(text.toLowerCase(Locale.ROOT)))
            {
                if (word.isEmpty())
                {
                    continue;
                }

                out.add(word);

                if (word.length() > 2 && word.endsWith("s"))
                {
                    out.add(word.substring(0, word.length() - 1));
                }
            }
        }

        return out;
    }

    /** Whether the PR's title, source branch or repository holds a word of {@link #AUTOMATION_WORDS}. */
    public static boolean automation(JsonObject pr)
    {
        return hasAny(words(Arrays.asList(pr.getString("title"), pr.getString("sourceBranch"), pr.getString("repo"))),
                AUTOMATION_WORDS);
    }

    /** Whether the PR's title or linked Jira labels hold a word of {@link #TEST_WORDS}. */
    public static boolean tests(JsonObject pr)
    {
        return hasAny(titleAndLabels(pr), TEST_WORDS);
    }

    /**
     * {@code refactor} or {@code perf} when the PR's title or linked Jira labels hold a word of
     * {@link #REFACTOR_PERF_WORDS} (refactor first, so a PR counts once), else null.
     */
    public static String refactorPerf(JsonObject pr)
    {
        Set<String> words = titleAndLabels(pr);

        if (words.contains("refactor"))
        {
            return "refactor";
        }

        return words.contains("perf") || words.contains("performance") ? "perf" : null;
    }

    private static Set<String> titleAndLabels(JsonObject pr)
    {
        List<String> texts = new ArrayList<>();

        texts.add(pr.getString("title"));

        pr.getJsonArray("workItemLabels", new JsonArray()).forEach(label -> texts.add(String.valueOf(label)));

        return words(texts);
    }

    private static boolean hasAny(Set<String> words, Set<String> keywords)
    {
        for (String keyword : keywords)
        {
            if (words.contains(keyword))
            {
                return true;
            }
        }

        return false;
    }

    /**
     * {@code {judged, clean}}: own PRs whose build check is judged, and those whose build passed ("Clean PR builds"). A
     * build failure that is not the author's (N/A) is not judged (change tfs-build-attribution-and-pr-cleanup).
     */
    private static JsonObject builds(List<JsonObject> mine)
    {
        int judged = 0;

        int clean = 0;

        for (JsonObject pr : mine)
        {
            Boolean passed = pr.getString("buildState") == null ? buildResult(pr)
                    : buildCheck(pr, "Active".equals(pr.getString("status")), buildResult(pr)).getBoolean("ok");

            if (passed != null)
            {
                judged++;

                clean += passed ? 1 : 0;
            }
        }

        return new JsonObject().put("judged", judged).put("clean", clean);
    }

    /** Merged own PRs as {@code {refactor, perf}} by {@link #refactorPerf}; a PR of neither class is not counted. */
    private static JsonObject kinds(List<JsonObject> mine)
    {
        JsonObject out = new JsonObject();

        for (JsonObject pr : mine)
        {
            String type = "Completed".equals(pr.getString("status")) ? refactorPerf(pr) : null;

            if (type != null)
            {
                out.put(type, out.getInteger(type, 0) + 1);
            }
        }

        return out;
    }

    /** The distinct repositories of merged own PRs, sorted. */
    private static JsonArray repos(List<JsonObject> mine)
    {
        return new JsonArray(mine.stream()
                .filter(pr -> "Completed".equals(pr.getString("status")) && pr.getString("repo") != null)
                .map(pr -> pr.getString("repo"))
                .distinct()
                .sorted()
                .toList());
    }

    /**
     * The team view of {@code prTeam} over the given people: PRs and merged, PR standard %, titles to
     * the standard, comments written and to the standard, rubber-stamps, each check's pass count
     * ({@code checkBars}), the comment classes ({@code cmtBreak}) and the merged PRs below the standard,
     * lowest score first (at most 8). People with no PRs and no reviews are left out. Comments count only from
     * people with enough comments written, and rubber-stamps only from people with enough reviews given
     * ({@code prMinSample}).
     */
    public static JsonObject team(Collection<String> personIds, Collection<JsonObject> prs, LocalDate from, LocalDate to,
                                  JsonObject rules)
    {
        return team(personIds, prs, from, to, rules, Set.of());
    }

    /** {@link #team(Collection, Collection, LocalDate, LocalDate, JsonObject)} with review signals off for some repos. */
    public static JsonObject team(Collection<String> personIds, Collection<JsonObject> prs, LocalDate from, LocalDate to,
                                  JsonObject rules, Set<String> signalsOff)
    {
        List<JsonObject> all = new ArrayList<>();

        JsonArray comments = new JsonArray();

        int stamps = 0;

        JsonArray people = new JsonArray();

        Map<String, JsonObject> byId = new LinkedHashMap<>();

        prs.forEach(pr -> byId.put(pr.getString("id"), pr));

        for (String id : personIds)
        {
            JsonObject stats = person(id, prs, from, to, rules, signalsOff);

            if (stats.getJsonArray("mine").isEmpty() && stats.getJsonArray("rv").isEmpty())
            {
                continue;
            }

            people.add(stats.copy().put("person", id));

            stats.getJsonArray("mine").forEach(prId -> all.add(byId.get((String) prId)));

            if (!INSUFFICIENT.equals(stats.getJsonObject("commentSample").getString("state")))
            {
                stats.getJsonArray("cm").forEach(comments::add);
            }

            if (!INSUFFICIENT.equals(stats.getJsonObject("stampSample").getString("state")))
            {
                stamps += stats.getInteger("stamps");
            }
        }

        int titles = (int) all.stream().filter(pr -> titleOk(pr.getString("title"), rules)).count();

        int standard = countStandard(comments, rules);

        Map<String, JsonObject> checks = new LinkedHashMap<>();

        for (JsonObject pr : all)
        {
            for (Object item : checks(pr, rules))
            {
                JsonObject c = (JsonObject) item;

                if (c.getBoolean("ok") == null)
                {
                    continue;
                }

                JsonObject bar = checks.computeIfAbsent(c.getString("k"),
                        k -> new JsonObject().put("k", k).put("l", c.getString("l")).put("p", 0).put("n", 0));

                bar.put("n", bar.getInteger("n") + 1);

                if (c.getBoolean("ok"))
                {
                    bar.put("p", bar.getInteger("p") + 1);
                }
            }
        }

        JsonObject classes = new JsonObject();

        for (Object text : comments)
        {
            String label = commentClass((String) text, rules).getString(1);

            classes.put(label, classes.getInteger(label, 0) + 1);
        }

        List<JsonObject> below = new ArrayList<>();

        for (JsonObject pr : all)
        {
            boolean failed = checks(pr, rules).stream().anyMatch(c -> Boolean.FALSE.equals(((JsonObject) c).getBoolean("ok"))
                    || ((JsonObject) c).getBoolean("belowStandard", false));

            if ("Completed".equals(pr.getString("status")) && failed)
            {
                below.add(pr);
            }
        }

        below.sort(Comparator.comparingDouble(pr -> score(pr, rules)));

        return new JsonObject()
                .put("people", people)
                .put("prs", all.size())
                .put("merged", count(all, "Completed"))
                .put("comp", compliance(all, rules))
                .put("titles", titles)
                .put("titlePct", all.isEmpty() ? null : (int) Math.round(titles * 100.0 / all.size()))
                .put("comments", comments.size())
                .put("stdPct", comments.isEmpty() ? null : (int) Math.round(standard * 100.0 / comments.size()))
                .put("stamps", stamps)
                .put("checks", new JsonArray(new ArrayList<>(checks.values())))
                .put("commentClasses", classes)
                .put("belowStandard", ids(below.subList(0, Math.min(8, below.size()))));
    }

    // ------------------------------------------------------------------ review signals

    /**
     * Review signals per repo for a period (change tfs-build-attribution-and-pr-cleanup, task 3.3, design.md decision
     * 7): one {@code {repo, on, humanComments, prsWithComments}} per repo of the given PRs ({@code {repo, isDraft,
     * humanComments}}, the period's PRs of every author), drafts left out. {@code prReviewSignals} {@code on} and
     * {@code off} force every repo; {@code auto} (and a rule set without it) turns a repo on when at least
     * {@code prReviewSignalsMinPrs} (default 5) of its PRs have a human review comment: PRs are counted, not comments,
     * so many comments on a few PRs keep it off. A rule set without {@code prReviewSignals} (the prototype's) reads
     * {@code on}.
     */
    public static JsonArray reviewSignals(Collection<JsonObject> prs, JsonObject rules)
    {
        String mode = rules.getString("prReviewSignals", "on");

        int min = rules.getInteger("prReviewSignalsMinPrs", 5);

        Map<String, int[]> byRepo = new java.util.TreeMap<>();

        for (JsonObject pr : prs)
        {
            if (draft(pr))
            {
                continue;
            }

            int[] counts = byRepo.computeIfAbsent(String.valueOf(pr.getString("repo")), r -> new int[2]);

            int comments = pr.getInteger("humanComments", 0);

            counts[0] += comments;

            counts[1] += comments > 0 ? 1 : 0;
        }

        JsonArray out = new JsonArray();

        byRepo.forEach((repo, counts) -> out.add(new JsonObject()
                .put("repo", repo)
                .put("on", "on".equals(mode) || !"off".equals(mode) && counts[1] >= min)
                .put("humanComments", counts[0])
                .put("prsWithComments", counts[1])));

        return out;
    }

    /** The repos whose review signals are off, from {@link #reviewSignals}. */
    public static Set<String> signalsOff(JsonArray signals)
    {
        Set<String> off = new HashSet<>();

        if (signals != null)
        {
            signals.forEach(item ->
            {
                JsonObject repo = (JsonObject) item;

                if (!repo.getBoolean("on", true))
                {
                    off.add(repo.getString("repo"));
                }
            });
        }

        return off;
    }

    // ------------------------------------------------------------------ the build check

    /** A failed build's category that is the author's own PR break (design.md decision 4). */
    public static final Set<String> OWN_BREAK = Set.of("test", "build_script");

    /** {@code attribution} of the build check: the badge the PR detail and Build health show as is. */
    public static final String OWN_BREAK_ATTRIBUTION = "own_break";

    /**
     * The build check (change tfs-build-attribution-and-pr-cleanup, task 3.2, design.md decision 4):
     * <ul>
     *   <li>{@code na}: no build policy on the target branch, N/A;</li>
     *   <li>{@code pending} on a Completed PR: its deciding build never finished, N/A "Not run before merge",
     *       {@code not_run}, and the PR is merged without the standard ({@code belowStandard});</li>
     *   <li>{@code failed}: the latest deciding failed build ({@code build} on the row). A manager's decision applies
     *       first: {@code kept} fails, {@code removed} is N/A with {@code removedAs}. Otherwise {@code test} and
     *       {@code build_script} fail as an own PR break ({@code disputed} while a dispute is open), and
     *       {@code infra}, {@code canceled} and {@code unknown} (or no captured build) are N/A with the reason;</li>
     *   <li>a seed row (no {@code buildState}) keeps the prototype's rule on {@code buildPassed}, with no
     *       attribution, so the oracle still holds.</li>
     * </ul>
     * A failing check carries {@code attribution}, {@code category} and {@code failedTests}; an N/A one its
     * {@code attribution} and reason.
     */
    static JsonObject buildCheck(JsonObject pr, boolean active, Boolean build)
    {
        String label = "Build / pipeline passed";

        String state = pr.getString("buildState");

        if (state == null)
        {
            return check("build", label, active && (build == null || build) ? null : Boolean.TRUE.equals(build),
                    "Merged with a failed or skipped build");
        }

        if (BUILD_NA.equals(state))
        {
            return check("build", label, null, "No build policy on the target branch").put("na", true);
        }

        if ("passed".equals(state))
        {
            return check("build", label, true, "");
        }

        if (!"failed".equals(state))
        {
            if ("Completed".equals(pr.getString("status")))
            {
                return na(label, "not_run", "Not run before merge").put("belowStandard", true);
            }

            return check("build", label, null, "Build still running");
        }

        JsonObject run = pr.getJsonObject("build");

        String category = run == null || run.getString("category") == null ? "unknown" : run.getString("category");

        JsonObject dispute = run == null ? null : run.getJsonObject("dispute");

        String decision = dispute == null ? null : dispute.getString("state");

        if ("removed".equals(decision))
        {
            String as = dispute.getString("removedAs");

            return na(label, "removed", "Removed by a manager as " + removedLabel(as)).put("removedAs", as).put("category", category);
        }

        if ("kept".equals(decision) || OWN_BREAK.contains(category))
        {
            String attribution = "kept".equals(decision) ? "kept" : "open".equals(decision) ? "disputed" : OWN_BREAK_ATTRIBUTION;

            JsonArray tests = run == null ? new JsonArray() : run.getJsonArray("failedTests", new JsonArray());

            String why = "Own PR break: " + categoryLabel(category) + (tests.isEmpty() ? ""
                    : " · " + tests.size() + (run.getBoolean("testsTruncated", false) ? "+" : "") + " failed test"
                    + (tests.size() == 1 ? "" : "s"));

            return check("build", label, false, why)
                    .put("attribution", attribution)
                    .put("category", category)
                    .put("failedTests", tests);
        }

        return switch (category)
        {
            case "infra" -> na(label, "infra", "Infra/timeout" + (run != null && run.getBoolean("timeout", false)
                    ? " (agent timeout)" : "")).put("category", category);
            case "canceled" -> na(label, "canceled", "Canceled").put("category", category);
            default -> na(label, "no_evidence", "No evidence: build deleted before capture").put("category", "unknown");
        };
    }

    /** The UI label of a failure category. */
    public static String categoryLabel(String category)
    {
        return switch (category == null ? "" : category)
        {
            case "test" -> "Test";
            case "build_script" -> "Build/script";
            case "infra" -> "Infra/timeout";
            case "canceled" -> "Canceled";
            default -> "No evidence";
        };
    }

    private static String removedLabel(String removedAs)
    {
        return "flaky".equals(removedAs) ? "Flaky" : categoryLabel(removedAs);
    }

    private static JsonObject na(String label, String attribution, String why)
    {
        return check("build", label, null, why).put("na", true).put("attribution", attribution);
    }

    /**
     * The description check in advisory mode (task 3.4): shown with the headings found, never judged ({@code ok}
     * null, state {@code advisory}), so it is not counted in PR standard %.
     */
    private static JsonObject advisoryDescription(JsonObject pr, JsonObject rules)
    {
        List<String> missing = new ArrayList<>();

        for (Object item : rules.getJsonArray("prDescHeadings", TEMPLATE_HEADINGS))
        {
            String required = String.valueOf(item);

            if (missingHeadings(pr, new JsonObject().put("prDescHeadings", new JsonArray().add(required))).isEmpty())
            {
                continue;
            }

            missing.add(String.join(" or ", Arrays.stream(required.split("\\|"))
                    .map(String::strip)
                    .filter(h -> !h.isEmpty())
                    .map(h -> Character.toUpperCase(h.charAt(0)) + h.substring(1))
                    .toList()));
        }

        JsonArray found = pr.getJsonArray("descriptionHeadings", new JsonArray());

        String why = missing.isEmpty()
                ? "Advisory: headings found" + (found.isEmpty() ? "" : ": " + String.join(", ", found.stream().map(String::valueOf).toList()))
                : "Advisory: no " + String.join(" heading, no ", missing) + " heading";

        return check("desc", "Description template", null, why).put("advisory", true).put("headings", found.copy());
    }

    // ------------------------------------------------------------------ helpers

    private static JsonObject check(String key, String label, Boolean ok, String why)
    {
        return new JsonObject().put("k", key).put("l", label).put("ok", ok).put("why", why);
    }

    private static boolean approved(JsonObject review)
    {
        return review.getString("vote", "").startsWith("Approved");
    }

    private static boolean voted(JsonObject review)
    {
        String vote = review.getString("vote");

        return vote != null && !vote.isBlank() && !NO_VOTE.equals(vote);
    }

    /** A draft PR: listed, never scored. */
    public static boolean draft(JsonObject pr)
    {
        return pr.getBoolean("isDraft", false);
    }

    /** The PR's lines could not be counted in full: it is sized by its file count. */
    public static boolean approximate(JsonObject pr)
    {
        return pr.getBoolean("sizeApproximate", false);
    }

    /** More than {@code lines} lines changed, or an approximate size (far more in practice). */
    public static boolean big(JsonObject pr, int lines)
    {
        return approximate(pr) || pr.getInteger("linesChanged", 0) > lines;
    }

    /** An approval without comments on a PR bigger than {@link #RUBBER_STAMP_LINES}. */
    public static boolean rubberStamp(JsonObject pr, JsonObject review)
    {
        return approved(review) && review.getJsonArray("comments", new JsonArray()).isEmpty() && big(pr, RUBBER_STAMP_LINES);
    }

    /**
     * The build result: from {@code buildState} on a live row (passed, failed, or null while pending or N/A), else
     * the seeded {@code buildPassed}.
     */
    static Boolean buildResult(JsonObject pr)
    {
        String state = pr.getString("buildState");

        if (state == null)
        {
            return pr.getBoolean("buildPassed");
        }

        return switch (state)
        {
            case "passed" -> Boolean.TRUE;
            case "failed" -> Boolean.FALSE;
            default -> null;
        };
    }

    /**
     * The required headings ({@code prDescHeadings}, each {@code a|b} meaning any of) the description lacks, as
     * labels ("Summary / problem"). A row with no {@code descriptionHeadings} (seed) is read from its booleans as the
     * headings summary, how it was tested, risk and rollback.
     */
    static List<String> missingHeadings(JsonObject pr, JsonObject rules)
    {
        Set<String> present = new HashSet<>();

        JsonArray headings = pr.getJsonArray("descriptionHeadings");

        if (headings != null)
        {
            headings.forEach(h -> present.add(heading(String.valueOf(h))));
        }
        else
        {
            if (pr.getBoolean("hasSummary", false))
            {
                present.add("summary");
            }

            if (pr.getBoolean("hasTesting", false))
            {
                present.add("how it was tested");
            }

            if (pr.getBoolean("hasRisk", false))
            {
                present.add("risk");
                present.add("rollback");
            }
        }

        List<String> missing = new ArrayList<>();

        for (Object item : rules.getJsonArray("prDescHeadings", TEMPLATE_HEADINGS))
        {
            String required = String.valueOf(item);

            boolean met = false;

            for (String option : required.split("\\|"))
            {
                met |= present.contains(heading(option));
            }

            if (!met)
            {
                missing.add(headingLabel(required));
            }
        }

        return missing;
    }

    /** A heading as compared: trimmed, lower case, without a trailing colon. */
    private static String heading(String text)
    {
        return text.strip().toLowerCase(Locale.ROOT).replaceAll("\\s*:$", "");
    }

    /** {@code "risk|rollback"} → {@code "Risk / rollback"}: the template's wording. */
    static String headingLabel(String required)
    {
        String label = String.join(" / ", Arrays.stream(required.split("\\|"))
                .map(String::strip)
                .filter(h -> !h.isEmpty())
                .toList());

        return label.isEmpty() ? label : Character.toUpperCase(label.charAt(0)) + label.substring(1);
    }

    /**
     * {@code {state, count, min, unit}} of a minimum-sample figure: {@value #INSUFFICIENT} when {@code count} is below
     * {@code prMinSample} (0 or no rule: never), else {@code ok}.
     */
    static JsonObject sample(int count, JsonObject rules, String unit)
    {
        int min = rules.getInteger("prMinSample", 0);

        return new JsonObject()
                .put("state", min > 0 && count < min ? INSUFFICIENT : "ok")
                .put("count", count)
                .put("min", min)
                .put("unit", unit);
    }

    static int approvals(JsonObject pr)
    {
        int n = 0;

        for (Object item : pr.getJsonArray("reviews", new JsonArray()))
        {
            if (approved((JsonObject) item))
            {
                n++;
            }
        }

        return n;
    }

    private static List<JsonObject> comments(JsonObject pr)
    {
        List<JsonObject> out = new ArrayList<>();

        for (Object review : pr.getJsonArray("reviews", new JsonArray()))
        {
            ((JsonObject) review).getJsonArray("comments", new JsonArray()).forEach(c -> out.add((JsonObject) c));
        }

        return out;
    }

    private static Integer compliance(List<JsonObject> prs, JsonObject rules)
    {
        if (prs.isEmpty())
        {
            return null;
        }

        double sum = 0;

        for (JsonObject pr : prs)
        {
            sum += score(pr, rules);
        }

        return (int) Math.round(sum / prs.size() * 100);
    }

    private static int countStandard(JsonArray comments, JsonObject rules)
    {
        int n = 0;

        for (Object text : comments)
        {
            if (STANDARD.equals(commentClass((String) text, rules).getString(1)))
            {
                n++;
            }
        }

        return n;
    }

    private static boolean within(JsonObject pr, LocalDate from, LocalDate to)
    {
        if (from == null && to == null)
        {
            return true;
        }

        LocalDate opened = LocalDate.parse(pr.getString("openedAt").substring(0, 10));

        return (from == null || !opened.isBefore(from)) && (to == null || !opened.isAfter(to));
    }

    private static int count(List<JsonObject> prs, String status)
    {
        return (int) prs.stream().filter(pr -> status.equals(pr.getString("status"))).count();
    }

    private static JsonArray ids(List<JsonObject> prs)
    {
        JsonArray out = new JsonArray();

        prs.forEach(pr -> out.add(pr.getString("id")));

        return out;
    }

    private static List<Double> numbers(List<JsonObject> prs, String key)
    {
        List<Double> out = new ArrayList<>();

        prs.forEach(pr -> out.add(Workload.orZero(Workload.number(pr, key))));

        return out;
    }

    /**
     * A whole number grouped the Indian way, as {@code toLocaleString('en-IN')}: 1,234 and 1,23,456.
     */
    static String indian(int value)
    {
        String digits = Integer.toString(Math.abs(value));

        if (digits.length() <= 3)
        {
            return (value < 0 ? "-" : "") + digits;
        }

        StringBuilder head = new StringBuilder(digits.substring(0, digits.length() - 3));

        String tail = digits.substring(digits.length() - 3);

        for (int i = head.length() - 2; i > 0; i -= 2)
        {
            head.insert(i, ',');
        }

        return (value < 0 ? "-" : "") + head + "," + tail;
    }
}
