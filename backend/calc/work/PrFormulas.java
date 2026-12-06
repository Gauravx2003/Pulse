package com.pulse.calc.work;

import com.pulse.calc.core.CalcContext;
import com.pulse.calc.core.CalcService;
import com.pulse.calc.core.Formula;
import com.pulse.calc.core.FormulaModule;
import com.pulse.calc.core.PeriodCalendar;
import io.vertx.core.Future;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Tuple;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * PR standard formulas of {@code calc/work} (tasks 10.1 and 10.2): the loaders around {@link PrStandard}
 * and {@link PrViews}. PRs are
 * read with their reviews and each reviewer's comments; a comment belongs to the review it names, or to
 * its author's review on that PR. The standard (title rule, size limit, approvals, comment length and
 * which checks are on) comes from the rules in force.
 *
 * <p>Rows are read through the {@code *_with_people} views (V399, change tfs-live-connector): a seed row keeps its
 * person columns, a live TFS row resolves its account ids to people through {@code external_accounts}.
 *
 * <p>Each row carries {@code workItemLabels}: the distinct Jira labels of the issues whose key is the PR's
 * {@code work_item_key} (change culture-data-coverage, task 2.1), read by the PR keyword classes.
 */
public final class PrFormulas implements FormulaModule
{

    /**
     * Pull requests, reviews or comments changed (ingest of TFS and GitHub, task 5.4).
     */
    public static final String PULL_REQUESTS = "work.pullRequests";

    public static final String PERSON = "work.prStats";

    public static final String TEAM = "work.prTeam";

    public static final String DETAIL = "work.prDetail";

    /**
     * The Person tab (task 10.2): {@link PrViews#person}.
     */
    public static final String PERSON_VIEW = "work.prPersonView";

    /**
     * The PR standard as Rules has it (task 10.2): every user may read it.
     */
    public static final String STANDARD = "work.prStandard";

    private static final String PR_ROW = """
            SELECT p.id, p.number, p.tool, p.repo, p.url, p.author_id AS "authorId", a.name AS "authorName", p.title,
                   p.suggested_title AS "suggestedTitle",
                   p.work_item_key AS "workItemKey", p.source_branch AS "sourceBranch", p.status,
                   to_char(p.opened_at AT TIME ZONE 'Asia/Kolkata', 'YYYY-MM-DD') AS "openedAt",
                   to_char(p.merged_at AT TIME ZONE 'Asia/Kolkata', 'YYYY-MM-DD') AS "mergedAt",
                   p.lines_changed AS "linesChanged", p.files_changed AS "filesChanged", p.has_summary AS "hasSummary", p.has_testing AS "hasTesting",
                   p.has_risk AS "hasRisk", p.build_passed AS "buildPassed", p.first_review_hours AS "firstReviewHours",
                   p.build_state AS "buildState", p.is_draft AS "isDraft", p.size_approximate AS "sizeApproximate",
                   to_json(p.description_headings) AS "descriptionHeadings",
                   coalesce((SELECT json_agg(DISTINCT l.label ORDER BY l.label)
                             FROM issues i CROSS JOIN LATERAL unnest(i.labels) AS l(label)
                             WHERE i.key = p.work_item_key), '[]'::json) AS "workItemLabels",
                   extract(epoch FROM p.opened_at)::bigint AS "openedEpoch",
                   coalesce((SELECT json_agg(json_build_object(
                                 'reviewerId', r.reviewer_id, 'vote', r.vote,
                                 'reviewedEpoch', extract(epoch FROM r.reviewed_at)::bigint,
                                 'reviewerName', (SELECT v.name FROM people v WHERE v.id = r.reviewer_id),
                                 'comments', coalesce((SELECT json_agg(json_build_object('body', c.body, 'isResolved', c.is_resolved)
                                                                ORDER BY c.commented_at, c.id)
                                                       FROM pr_comments_with_people c
                                                       WHERE c.pull_request_id = p.id
                                                         AND (c.review_id = r.id
                                                              OR (c.review_id IS NULL AND c.author_id = r.reviewer_id))),
                                                      '[]'::json))
                                 ORDER BY r.reviewed_at NULLS LAST, r.id)
                             FROM pr_reviews_with_people r WHERE r.pull_request_id = p.id), '[]'::json) AS reviews
            FROM pull_requests_with_people p LEFT JOIN people a ON a.id = p.author_id
            """;

    @Override
    public String id()
    {
        return "work";
    }

    @Override
    public List<Formula> formulas()
    {
        Set<String> topics = Set.of(PULL_REQUESTS, CalcService.PEOPLE, CalcService.SPRINTS);

        return List.of(
                new Formula(PERSON, Set.of("person", "period"), topics, Set.of(PeriodCalendar.SPRINT), safe(PrFormulas::person)),
                Formula.of(TEAM, Set.of("team", "period"), topics, safe(PrFormulas::team)),
                Formula.of(DETAIL, Set.of("pr"), topics, safe(PrFormulas::detail)),
                Formula.of(PERSON_VIEW, Set.of("person", "period"), topics, safe(PrFormulas::personView)),
                Formula.of(STANDARD, Set.of(), Set.of(), safe(PrFormulas::standard)));
    }

    /**
     * {@code work.prStats {person, period}}: {@link PrStandard#person} over PRs opened in the period
     * ({@code all} for every PR).
     */
    private static Future<Object> person(CalcContext ctx, JsonObject params)
    {
        UUID person = uuid(params, "person");

        return range(ctx, params).compose(range -> personRows(ctx, person, range)
                .map(rows -> (Object) PrStandard.person(person.toString(), list(rows), range[0], range[1], ctx.rules())
                        .put("period", params.getString("period"))));
    }

    /**
     * {@code work.prPersonView {person, period}}: {@link PrViews#person} over the PRs the person wrote or
     * reviewed in the period.
     */
    private static Future<Object> personView(CalcContext ctx, JsonObject params)
    {
        UUID person = uuid(params, "person");

        return range(ctx, params).compose(range -> personRows(ctx, person, range)
                .map(rows -> (Object) PrViews.person(person.toString(), list(rows), ctx.rules())
                        .put("period", params.getString("period"))));
    }

    /**
     * {@code work.prStandard {}}: the checks with whether each is on, and the title pattern, size limit,
     * approvals, required description headings, minimum review sample, comment length, first-review SLA and target
     * of the rules in force.
     */
    private static Future<Object> standard(CalcContext ctx, JsonObject params)
    {
        JsonObject r = ctx.rules();

        JsonArray headings = new JsonArray();

        r.getJsonArray("prDescHeadings", new JsonArray()).forEach(h -> headings.add(PrStandard.headingLabel(String.valueOf(h))));

        int approvals = r.getInteger("prMinAppr", 2);

        JsonArray checks = new JsonArray()
                .add(check("title", "Title follows the standard", true))
                .add(check("item", "Linked work item", r.getBoolean("prItem", true)))
                .add(check("desc", headings.isEmpty() ? "Description template"
                        : "Description headings: " + String.join(" · ", headings.getList()), r.getBoolean("prDesc", true)))
                .add(check("size", "Size within " + r.getInteger("prMaxLines", 400) + " lines", true))
                .add(check("appr", approvals + " approval" + (approvals == 1 ? "" : "s"), true))
                .add(check("build", "Build passed", true))
                .add(check("threads", "Blocking threads resolved", r.getBoolean("prThreads", true)));

        return Future.succeededFuture(new JsonObject()
                .put("checks", checks)
                .put("titlePattern", PrStandard.titleRule(r).pattern())
                .put("maxLines", r.getInteger("prMaxLines", 400))
                .put("minApprovals", approvals)
                .put("descriptionHeadings", headings)
                .put("minSample", r.getInteger("prMinSample", 0))
                .put("commentMin", r.getInteger("prCmtMin", 20))
                .put("firstReviewSlaHours", r.getInteger("prSla", 24))
                .put("target", r.getInteger("prTarget", 85))
                .put("rubberStampLines", PrStandard.RUBBER_STAMP_LINES));
    }

    private static JsonObject check(String key, String label, boolean on)
    {
        return new JsonObject().put("k", key).put("l", label).put("on", on);
    }

    private static Future<JsonArray> personRows(CalcContext ctx, UUID person, LocalDate[] range)
    {
        return WorkSql.rows(ctx, PR_ROW + """
                         WHERE ($1::date IS NULL OR (p.opened_at AT TIME ZONE 'Asia/Kolkata')::date >= $1)
                           AND ($2::date IS NULL OR (p.opened_at AT TIME ZONE 'Asia/Kolkata')::date <= $2)
                           AND (p.author_id = $3 OR EXISTS (SELECT 1 FROM pr_reviews_with_people r
                                                            WHERE r.pull_request_id = p.id AND r.reviewer_id = $3))
                        ORDER BY p.opened_at, p.id""",
                Tuple.tuple().addLocalDate(range[0]).addLocalDate(range[1]).addUUID(person));
    }

    /**
     * {@code work.prTeam {team, period}}: {@link PrStandard#team} over the people of a team
     * ({@code people.department}).
     */
    private static Future<Object> team(CalcContext ctx, JsonObject params)
    {
        String team = params.getString("team");

        if (team == null || team.isBlank())
        {
            throw new IllegalArgumentException("team: A team is required.");
        }

        return range(ctx, params).compose(range ->
        {
            Future<JsonArray> people = WorkSql.rows(ctx, "SELECT id FROM people WHERE department = $1 ORDER BY name, id",
                    Tuple.of(team));

            Future<JsonArray> prs = WorkSql.rows(ctx, PR_ROW + """
                             WHERE ($1::date IS NULL OR (p.opened_at AT TIME ZONE 'Asia/Kolkata')::date >= $1)
                               AND ($2::date IS NULL OR (p.opened_at AT TIME ZONE 'Asia/Kolkata')::date <= $2)
                            ORDER BY p.opened_at, p.id""",
                    Tuple.tuple().addLocalDate(range[0]).addLocalDate(range[1]));

            return Future.all(people, prs).map(all ->
            {
                List<String> ids = new ArrayList<>();

                people.result().forEach(p -> ids.add(((JsonObject) p).getString("id")));

                return (Object) PrStandard.team(ids, list(prs.result()), range[0], range[1], ctx.rules())
                        .put("team", team)
                        .put("period", params.getString("period"));
            });
        });
    }

    /**
     * {@code work.prDetail {pr}}: one PR's checks with their reasons and a {@code state} of pass, fail,
     * pending or na (no build policy; a pending or na check's {@code ok} is null), its score (null for a draft) and each reviewer's
     * comments with their class; null when it does not exist.
     */
    private static Future<Object> detail(CalcContext ctx, JsonObject params)
    {
        UUID id = uuid(params, "pr");

        return WorkSql.row(ctx, PR_ROW + " WHERE p.id = $1", Tuple.of(id)).map(pr ->
        {
            if (pr == null)
            {
                return null;
            }

            JsonObject rules = ctx.rules();

            JsonArray reviews = new JsonArray();

            for (Object item : pr.getJsonArray("reviews", new JsonArray()))
            {
                JsonObject review = ((JsonObject) item).copy();

                JsonArray classed = new JsonArray();

                for (Object c : review.getJsonArray("comments", new JsonArray()))
                {
                    JsonObject comment = (JsonObject) c;

                    classed.add(comment.copy()
                            .put("class", PrStandard.commentClass(comment.getString("body"), rules).getString(1))
                            .put("rewrite", PrViews.commentRewrite(comment.getString("body"), rules)));
                }

                reviews.add(review.put("comments", classed));
            }

            boolean draft = PrStandard.draft(pr);

            boolean stamp = false;

            for (Object item : reviews)
            {
                stamp |= !draft && PrStandard.rubberStamp(pr, (JsonObject) item);
            }

            JsonArray checks = new JsonArray();

            for (Object item : PrStandard.checks(pr, rules))
            {
                JsonObject check = ((JsonObject) item).copy();

                checks.add(check.put("state", PrViews.state(check)));
            }

            return new JsonObject()
                    .put("id", pr.getString("id"))
                    .put("checks", checks)
                    .put("score", draft ? null : (Object) PrStandard.score(pr, rules))
                    .put("titleOk", PrStandard.titleOk(pr.getString("title"), rules))
                    .put("overFirstReviewSla", Workload.orZero(Workload.number(pr, "firstReviewHours"))
                            > rules.getDouble("prSla", 24.0))
                    .put("rubberStamp", stamp)
                    .put("reviews", reviews)
                    .put("pr", new JsonObject()
                            .put("number", pr.getString("number"))
                            .put("tool", pr.getString("tool"))
                            .put("repo", pr.getString("repo"))
                            .put("status", pr.getString("status"))
                            .put("title", pr.getString("title"))
                            .put("authorId", pr.getString("authorId"))
                            .put("authorName", pr.getString("authorName"))
                            .put("openedAt", pr.getString("openedAt"))
                            .put("mergedAt", pr.getString("mergedAt"))
                            .put("linesChanged", pr.getValue("linesChanged"))
                            .put("filesChanged", pr.getValue("filesChanged"))
                            .put("sizeApproximate", PrStandard.approximate(pr))
                            .put("isDraft", draft)
                            .put("buildState", pr.getString("buildState"))
                            .put("firstReviewHours", pr.getValue("firstReviewHours"))
                            .put("workItemKey", pr.getString("workItemKey"))
                            .put("workItemLabels", pr.getJsonArray("workItemLabels"))
                            .put("url", pr.getString("url")))
                    .put("suggestedTitle", PrViews.titleRewrite(pr.getString("title"), pr.getString("workItemKey"),
                            pr.getString("suggestedTitle"), rules));
        });
    }

    // ------------------------------------------------------------------ helpers

    /**
     * [from, to] of the period; both null for {@code all}.
     */
    private static Future<LocalDate[]> range(CalcContext ctx, JsonObject params)
    {
        return ctx.calendar().map(calendar ->
        {
            JsonObject period = calendar.period(params.getString("period"));

            if (PeriodCalendar.ALL.equals(period.getString("kind")))
            {
                return new LocalDate[] {null, null};
            }

            return new LocalDate[] {LocalDate.parse(period.getString("from")), LocalDate.parse(period.getString("to"))};
        });
    }

    private static Formula.Compute safe(Formula.Compute compute)
    {
        return (ctx, params) ->
        {
            try
            {
                return compute.apply(ctx, params);
            }
            catch (IllegalArgumentException e)
            {
                return Future.failedFuture(e);
            }
        };
    }

    private static List<JsonObject> list(JsonArray rows)
    {
        List<JsonObject> out = new ArrayList<>();

        rows.forEach(row -> out.add((JsonObject) row));

        return out;
    }

    private static UUID uuid(JsonObject params, String name)
    {
        String value = params.getString(name);

        if (value == null)
        {
            throw new IllegalArgumentException(name + ": An id is required.");
        }

        try
        {
            return UUID.fromString(value);
        }
        catch (IllegalArgumentException e)
        {
            throw new IllegalArgumentException(name + ": '" + value + "' is not an id.");
        }
    }
}
