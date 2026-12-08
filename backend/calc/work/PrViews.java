package com.pulse.calc.work;

import com.pulse.calc.core.RuleCatalogue;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Pull request views and rewrite suggestions (task 10.2, spec work/pull-requests): the Person tab's PR
 * list with a dot per check, the pass share of each check, the person's own comment mix with a
 * suggested rewrite for each comment below the standard, and the reviews they gave. The title rewrite
 * is the seeded suggestion when it meets the standard, otherwise one built from the title; the comment
 * rewrite is the prototype's {@code cmtFix}.
 */
public final class PrViews
{

    /**
     * The work item placeholder of a title rewrite when the PR links none.
     */
    public static final String NO_WORK_ITEM = "WORKITEM";

    private static final Pattern PREFIX = Pattern.compile(
            "^\\s*(?:[A-Z]+-\\d+\\s+)?(?:(feat|fix|refactor|perf|test|docs|chore)(?:\\([a-z0-9-]+\\))?:\\s*)?(.*)$",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern FIX = Pattern.compile("\\b(fix|fixed|fixes|bug|crash|error|broken|wrong|fail)", Pattern.CASE_INSENSITIVE);

    private static final Pattern FEAT = Pattern.compile("\\b(add|adds|added|new|implement|support|introduce|enable)", Pattern.CASE_INSENSITIVE);

    private static final Pattern REFACTOR = Pattern.compile("\\b(refactor|clean|rename|move|extract|simplif)", Pattern.CASE_INSENSITIVE);

    private static final Pattern PERF = Pattern.compile("\\b(perf|faster|speed|slow|latency|cache)", Pattern.CASE_INSENSITIVE);

    private static final Pattern TEST = Pattern.compile("\\btests?\\b", Pattern.CASE_INSENSITIVE);

    private static final Pattern DOCS = Pattern.compile("\\b(doc|docs|readme|comment)", Pattern.CASE_INSENSITIVE);

    private static final Pattern LGTM = Pattern.compile("^lgtm|^ok$", Pattern.CASE_INSENSITIVE);

    private static final Pattern QUESTION = Pattern.compile("why|\\?\\?", Pattern.CASE_INSENSITIVE);

    private static final Pattern NIT = Pattern.compile("^nit", Pattern.CASE_INSENSITIVE);

    private static final Pattern NEEDS_WHY = Pattern.compile("^(issue|suggestion|todo):\\s*(.*)$", Pattern.CASE_INSENSITIVE);

    private static final int MIN_SUMMARY = 9;

    private static final int MAX_SUMMARY = 71;

    private PrViews()
    {
    }

    /** A Jira issue key anywhere in a title, with optional spaces around the hyphen ({@code ABC - 12}). */
    private static final Pattern JIRA_KEY = Pattern.compile("\\b[A-Z][A-Z0-9]+[ \\t]*-[ \\t]*\\d+\\b");

    /** The placeholders of a team-convention rewrite for a part that is not known. */
    public static final String NO_PRODUCT = "<Product>";

    public static final String NO_RELEASE = "<ver>";

    public static final String NO_KEY = "<KEY>";

    /** A team-convention title, tried against the title rule to tell whether the team convention is in force. */
    private static final String TEAM_SAMPLE = "Product 1.0.0 | ABC-1 | Area | Summary of the change";

    /** The separators of the team convention: {@code |} and {@code ||}. */
    private static final Pattern PIPES = Pattern.compile("\\s*\\|\\|?\\s*");

    /** The product: the leading word of a team title, before a space, {@code -}, {@code :-} or {@code |}. */
    private static final Pattern PRODUCT = Pattern.compile("^\\s*([A-Za-z][A-Za-z0-9]*)(?=\\s|-|:-|\\||$)");

    /**
     * The release of a PR: the first match of the Rules release pattern ({@code prReleasePattern}) in its title, or
     * null when the title has none (change tfs-build-attribution-and-pr-cleanup, task 3.6). A pattern that does not
     * compile reads the default.
     */
    public static String release(String title, JsonObject rules)
    {
        if (title == null)
        {
            return null;
        }

        Pattern pattern;

        try
        {
            pattern = Pattern.compile(rules.getString("prReleasePattern", RuleCatalogue.PR_RELEASE_DEFAULT));
        }
        catch (PatternSyntaxException e)
        {
            pattern = Pattern.compile(RuleCatalogue.PR_RELEASE_DEFAULT);
        }

        Matcher m = pattern.matcher(title);

        return m.find() ? m.group() : null;
    }

    /**
     * The product of a team-convention title: the leading word of its first part ({@code ObserveOps} in
     * {@code ObserveOps 10.0.3 | KEY | Area | summary}); null for a title with no {@code |} or one that starts with a
     * Jira key.
     */
    public static String product(String title)
    {
        if (title == null || !title.contains("|"))
        {
            return null;
        }

        String head = PIPES.split(title.strip(), 2)[0];

        if (head.isBlank() || JIRA_KEY.matcher(head).lookingAt())
        {
            return null;
        }

        Matcher m = PRODUCT.matcher(head);

        return m.find() ? m.group(1) : null;
    }

    /**
     * Each repo's most common product among the passing titles of the given PRs ({@code {repo, title}}), the first
     * alphabetically on a tie: the product of a rewrite whose title names none (task 3.5).
     */
    public static JsonObject repoProducts(List<JsonObject> prs, JsonObject rules)
    {
        Map<String, Map<String, Integer>> counts = new LinkedHashMap<>();

        for (JsonObject pr : prs)
        {
            String title = pr.getString("title");

            String product = product(title);

            if (product != null && PrStandard.titleOk(title, rules))
            {
                counts.computeIfAbsent(String.valueOf(pr.getString("repo")), r -> new TreeMap<>()).merge(product, 1, Integer::sum);
            }
        }

        JsonObject out = new JsonObject();

        counts.forEach((repo, byProduct) -> out.put(repo, byProduct.entrySet().stream()
                .max(Map.Entry.<String, Integer>comparingByValue().thenComparing(Map.Entry.comparingByKey(Comparator.reverseOrder())))
                .map(Map.Entry::getKey)
                .orElse(null)));

        return out;
    }

    /** {@link #titleRewrite(String, String, String, String, JsonObject)} with no repo product known. */
    public static String titleRewrite(String title, String workItemKey, String suggested, JsonObject rules)
    {
        return titleRewrite(title, workItemKey, suggested, null, rules);
    }

    /**
     * A title that meets the standard for one that does not, or null when it already does: the seeded suggestion when
     * it meets the standard. Then:
     * <ul>
     *   <li>while the title rule accepts the team convention (the shipped default), a rewrite in it (change
     *       tfs-build-attribution-and-pr-cleanup, task 3.5, design.md decision 7):
     *       {@code Product release | KEY | Area | summary}. The product is the title's own, else {@code repoProduct}
     *       (the repo's most common in the period), else {@value #NO_PRODUCT}; the release is the title's, else
     *       {@value #NO_RELEASE}; the key is the linked work item (from the title, description or branch), else
     *       {@value #NO_KEY}; area and summary are the title's remaining parts;</li>
     *   <li>otherwise (the prototype's rule) {@code WORKITEM type: summary} with the linked work item (or
     *       {@value #NO_WORK_ITEM}), a type read from the words of the title, and the summary without a full stop,
     *       padded or cut to 10–72 characters.</li>
     * </ul>
     */
    public static String titleRewrite(String title, String workItemKey, String suggested, String repoProduct, JsonObject rules)
    {
        String text = title == null ? "" : title;

        if (PrStandard.titleOk(text, rules))
        {
            return null;
        }

        if (suggested != null && PrStandard.titleOk(suggested, rules))
        {
            return suggested;
        }

        if (PrStandard.titleOk(TEAM_SAMPLE, rules))
        {
            return teamRewrite(text, workItemKey, repoProduct, rules);
        }

        Matcher m = PREFIX.matcher(text);

        String type = m.matches() && m.group(1) != null ? m.group(1).toLowerCase(Locale.ROOT) : null;

        String summary = (m.matches() ? m.group(2) : text).strip().replaceAll("[.\\s]+$", "");

        if (type == null)
        {
            type = FIX.matcher(summary).find() ? "fix" : FEAT.matcher(summary).find() ? "feat"
                    : REFACTOR.matcher(summary).find() ? "refactor" : PERF.matcher(summary).find() ? "perf"
                    : TEST.matcher(summary).find() ? "test" : DOCS.matcher(summary).find() ? "docs" : "chore";
        }

        if (summary.length() < MIN_SUMMARY)
        {
            summary = (summary.isEmpty() ? "" : summary + " ") + "<what changed and why>";
        }

        if (summary.length() > MAX_SUMMARY)
        {
            summary = summary.substring(0, MAX_SUMMARY).strip().replaceAll("[.\\s]+$", "");
        }

        String key = workItemKey == null || workItemKey.isBlank() ? NO_WORK_ITEM : workItemKey;

        return key + " " + type + ": " + summary;
    }

    private static String teamRewrite(String title, String workItemKey, String repoProduct, JsonObject rules)
    {
        String own = product(title);

        String release = release(title, rules);

        String key = workItemKey == null || workItemKey.isBlank() ? NO_KEY : workItemKey;

        List<String> rest = new ArrayList<>();

        if (own != null)
        {
            String[] parts = PIPES.split(title.strip());

            for (int i = 1; i < parts.length; i++)
            {
                String part = parts[i].strip();

                if (!part.isEmpty() && !part.replaceAll("[ \\t]*-[ \\t]*", "-").equals(workItemKey) && !JIRA_KEY.matcher(part).matches())
                {
                    rest.add(part);
                }
            }
        }
        else
        {
            String summary = title.strip();

            if (workItemKey != null && !workItemKey.isBlank())
            {
                // the key as written, spaces around its hyphen included ("ABC - 12" for ABC-12)
                String written = Pattern.quote(workItemKey).replace("-", "\\E[ \t]*-[ \t]*\\Q");

                summary = summary.replaceFirst(written, "").strip().replaceAll("^[\\s|:-]+", "").strip();
            }

            if (!summary.isEmpty())
            {
                rest.add(summary);
            }
        }

        String product = own != null ? own : repoProduct != null && !repoProduct.isBlank() ? repoProduct : NO_PRODUCT;

        StringBuilder out = new StringBuilder(product).append(' ').append(release == null ? NO_RELEASE : release)
                .append(" | ").append(key);

        rest.forEach(part -> out.append(" | ").append(part));

        return out.toString();
    }

    /**
     * {@code cmtFix}: a rewrite for a comment below the standard, or null for a Standard one.
     */
    public static String commentRewrite(String text, JsonObject rules)
    {
        String body = text == null ? "" : text;

        if (PrStandard.STANDARD.equals(PrStandard.commentClass(body, rules).getString(1)))
        {
            return null;
        }

        if (LGTM.matcher(body).find())
        {
            return "praise: <what was done well> — or approve without a comment";
        }

        if (QUESTION.matcher(body).find())
        {
            return "question: <what is unclear and why it matters>";
        }

        if (NIT.matcher(body).find())
        {
            return "nitpick (non-blocking): <the change and why>";
        }

        Matcher m = NEEDS_WHY.matcher(body);

        if (m.matches())
        {
            return m.group(1).toLowerCase(Locale.ROOT) + ": " + m.group(2) + " — because <reason / impact>";
        }

        return "issue: <what is wrong> because <impact>, or suggestion: <change> because <reason>";
    }

    /**
     * The Person tab of one person over the period's PRs (authored or reviewed):
     * {@code {prs, checkShare, comments: {classes, items}, reviews}}. {@code prs} are the person's own PRs,
     * oldest first, each with its checks as {@code {k, l, state}}, score and a title rewrite when its
     * title fails; {@code checkShare} is each check's pass share over the judged ones.
     */
    public static JsonObject person(String personId, List<JsonObject> prs, JsonObject rules)
    {
        return person(personId, prs, rules, Set.of(), new JsonObject());
    }

    /**
     * {@link #person(String, List, JsonObject)} with review signals off for the repos in {@code signalsOff} (their
     * comments are left out of the comment mix, task 3.3) and the repos' products for the title rewrite
     * ({@code products}, repo → product, task 3.5). Each PR row carries its {@code release} and {@code targetBranch}
     * (task 3.6).
     */
    public static JsonObject person(String personId, List<JsonObject> prs, JsonObject rules, Set<String> signalsOff,
                                    JsonObject products)
    {
        JsonArray mine = new JsonArray();

        Map<String, int[]> share = new LinkedHashMap<>();

        Map<String, String> labels = new LinkedHashMap<>();

        JsonObject classes = new JsonObject();

        JsonArray comments = new JsonArray();

        JsonArray reviews = new JsonArray();

        for (JsonObject pr : prs)
        {
            boolean draft = PrStandard.draft(pr);

            if (personId.equals(pr.getString("authorId")) && draft)
            {
                // listed with a Draft badge, never scored (change tfs-live-connector)
                mine.add(row(pr, rules).put("checks", new JsonArray()).put("score", (Object) null).put("suggestedTitle", (Object) null));
            }
            else if (personId.equals(pr.getString("authorId")))
            {
                JsonArray dots = new JsonArray();

                // an Abandoned PR is listed with its dots but, as in PrStandard.person, counts toward no share
                boolean counted = !"Abandoned".equals(pr.getString("status"));

                for (Object item : PrStandard.checks(pr, rules))
                {
                    JsonObject check = (JsonObject) item;

                    Boolean ok = check.getBoolean("ok");

                    String key = check.getString("k");

                    labels.putIfAbsent(key, check.getString("l"));

                    int[] counts = share.computeIfAbsent(key, k -> new int[2]);

                    if (ok != null && counted)
                    {
                        counts[1]++;

                        counts[0] += ok ? 1 : 0;
                    }

                    String state = state(check);

                    JsonObject dot = new JsonObject().put("k", key).put("l", check.getString("l")).put("state", state);

                    // an N/A or advisory dot carries its reason, so the dot's name says why (change
                    // tfs-build-attribution-and-pr-cleanup: "Infra/timeout (agent timeout)", "Not run before merge" ...)
                    if (("na".equals(state) || "advisory".equals(state)) && check.getString("why") != null)
                    {
                        dot.put("why", check.getString("why"));
                    }

                    dots.add(dot);
                }

                mine.add(row(pr, rules)
                        .put("checks", dots)
                        .put("score", PrStandard.score(pr, rules))
                        .put("suggestedTitle", titleRewrite(pr.getString("title"), pr.getString("workItemKey"),
                                pr.getString("suggestedTitle"), products.getString(String.valueOf(pr.getString("repo"))), rules)));
            }

            for (Object item : pr.getJsonArray("reviews", new JsonArray()))
            {
                JsonObject review = (JsonObject) item;

                if (draft || !personId.equals(review.getString("reviewerId")))
                {
                    continue;
                }

                JsonArray written = review.getJsonArray("comments", new JsonArray());

                boolean signals = !signalsOff.contains(String.valueOf(pr.getString("repo")));

                for (Object c : signals ? written : new JsonArray())
                {
                    String body = ((JsonObject) c).getString("body", "");

                    String label = PrStandard.commentClass(body, rules).getString(1);

                    classes.put(label, classes.getInteger(label, 0) + 1);

                    comments.add(new JsonObject()
                            .put("prId", pr.getString("id"))
                            .put("number", pr.getString("number"))
                            .put("body", body)
                            .put("class", label)
                            .put("rewrite", commentRewrite(body, rules)));
                }

                reviews.add(row(pr, rules)
                        .put("authorId", pr.getString("authorId"))
                        .put("vote", review.getString("vote"))
                        .put("comments", written.size()));
            }
        }

        JsonArray checkShare = new JsonArray();

        share.forEach((key, counts) -> checkShare.add(new JsonObject()
                .put("k", key)
                .put("l", labels.get(key))
                .put("passed", counts[0])
                .put("judged", counts[1])
                .put("pct", counts[1] == 0 ? null : (Integer) (int) Math.round(counts[0] * 100.0 / counts[1]))));

        return new JsonObject()
                .put("prs", mine)
                .put("checkShare", checkShare)
                .put("comments", new JsonObject().put("classes", classes).put("items", comments))
                .put("reviews", reviews);
    }

    /**
     * A check's state: pass, fail, pending, na when it does not apply (a build with no build policy, or a build failure
     * that is not the author's), or advisory (a description check shown but not counted).
     */
    public static String state(JsonObject check)
    {
        Boolean ok = check.getBoolean("ok");

        if (ok == null)
        {
            return check.getBoolean("advisory", false) ? "advisory" : check.getBoolean("na", false) ? "na" : "pending";
        }

        return ok ? "pass" : "fail";
    }

    private static JsonObject row(JsonObject pr, JsonObject rules)
    {
        return new JsonObject()
                .put("release", release(pr.getString("title"), rules))
                .put("targetBranch", pr.getString("targetBranch"))
                .put("id", pr.getString("id"))
                .put("number", pr.getString("number"))
                .put("tool", pr.getString("tool"))
                .put("repo", pr.getString("repo"))
                .put("title", pr.getString("title"))
                .put("status", pr.getString("status"))
                .put("openedAt", pr.getString("openedAt"))
                .put("linesChanged", pr.getValue("linesChanged"))
                .put("filesChanged", pr.getValue("filesChanged"))
                .put("sizeApproximate", PrStandard.approximate(pr))
                .put("isDraft", PrStandard.draft(pr))
                .put("buildState", pr.getString("buildState"))
                .put("approvals", PrStandard.approvals(pr))
                .put("url", pr.getString("url"));
    }
}
