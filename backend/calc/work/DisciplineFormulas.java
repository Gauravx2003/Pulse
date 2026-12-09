package com.pulse.calc.work;

import com.pulse.calc.core.CalcContext;
import com.pulse.calc.core.CalcService;
import com.pulse.calc.core.Formula;
import com.pulse.calc.core.FormulaModule;
import com.pulse.calc.core.ResultGuard;
import io.vertx.core.Future;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Tuple;

import java.time.LocalDate;
import java.time.YearMonth;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * The {@code work.disciplineInputs {person}} port of {@code core.discipline} (task 10.2, docs/calc.md
 * section 5): {@code {days, stale, replan, status, block, logSame, bulk, dod, review, standup}} as
 * {@code Discipline.metrics} reads them, null for a person with no Discipline data (the score stays
 * 3.0). The daily-update days come from {@code daily_updates} for a seeded person and are otherwise derived from the
 * Jira history ({@link DailyUpdates}); rules c-g come from {@code discipline_inputs} (V250) and are null, a neutral
 * rule, while that source is not connected; stale tickets are the person's open issues flagged Stale, in any sprint or
 * none, as the Open issues tab counts them ({@code work.openIssues}: In Progress or In Review, never In QA or Waiting,
 * and never a dormant issue); the PR review part of rule g is the person's
 * TFS PR standard this month ({@code prDiscReview}), falling back to the stored value when they have no PRs, and left
 * out for a person with no stored value (live data). {@code jira: {unexcused, unexcusedOther}} feeds rule i (change
 * jira-hygiene-and-slippage, design.md decision 7) from {@code work.jiraHygiene}; null for a person with no Jira data.
 *
 * <p>Rules c and d without a {@code discipline_inputs} row (change culture-data-coverage, design.md decision 4), for
 * a person with Jira data, over the hygiene window:
 * <ul>
 *   <li>{@code replan} = {@code [pushes − late, late]}: the End Time (Dev) pushes on the issues assigned to them
 *       ({@code work.jiraHygiene} slippage);</li>
 *   <li>{@code status} = {@code [wrong, checked]}: the To Do → Done violations neither ignored nor legit, against the
 *       issues they moved to Done (never fewer than the wrong ones).</li>
 * </ul>
 * Either is null, left out, when there is nothing to measure (no push; no move to Done and no skipped move). A
 * stored row still wins.
 */
public final class DisciplineFormulas implements FormulaModule
{

    public static final String INPUTS = "work.disciplineInputs";

    /**
     * Discipline inputs or daily updates changed.
     */
    public static final String DISCIPLINE = "work.discipline";

    @Override
    public String id()
    {
        return "work";
    }

    @Override
    public List<Formula> formulas()
    {
        Set<String> topics = Set.of(DISCIPLINE, WorkloadFormulas.ISSUES, PrFormulas.PULL_REQUESTS, CalcService.PEOPLE,
                CalcService.SPRINTS, JiraHygiene.TOPIC);

        return List.of(Formula.of(INPUTS, Set.of("person"), topics, WorkloadFormulas.safe(DisciplineFormulas::inputs)));
    }

    /**
     * The person's Jira issues that can have been In Progress in the rule a window: assigned to them and not resolved
     * before it starts. Seeded issues never count: a seeded person's days are the stored {@code daily_updates}.
     */
    private static final String WINDOW_ISSUES = """
            SELECT i.id::text AS id, i.status, to_char(i.started_on, 'YYYY-MM-DD') AS "startedOn"
            FROM issues_with_assignee i
            WHERE i.assignee_id = $1 AND i.source = 'jira' AND (i.resolved_on IS NULL OR i.resolved_on >= $2)""";

    /**
     * The days (company time zone) of the person's counted events on their own issues since the window starts: status
     * transitions, comments, worklogs, linked commits and pull requests, never a bot's. A transition counts only as a
     * real status change: the connector's "Updated in Jira" marker (field {@code updated}, written to the assignee when
     * bot and non-assignee edits are not ignored) says only that someone touched the issue.
     */
    private static final String UPDATE_DAYS = """
            SELECT DISTINCT to_char(e.occurred_at AT TIME ZONE 'Asia/Kolkata', 'YYYY-MM-DD') AS day
            FROM issue_events_with_actor e
            JOIN issues_with_assignee i ON i.id = e.issue_id
            WHERE i.assignee_id = $1 AND i.source = 'jira' AND e.actor_id = $1 AND NOT e.is_bot AND e.kind = ANY($2::text[])
              AND (e.kind <> 'transition' OR e.field = 'status')
              AND e.occurred_at >= ($3::date)::timestamp AT TIME ZONE 'Asia/Kolkata'""";

    /**
     * The distinct Jira issues the person moved to Done (company time zone days {@code $2..$3}), never a bot's move;
     * the checked side of rule d.
     */
    private static final String DONE_MOVES = """
            SELECT count(DISTINCT e.issue_id)::int AS moved
            FROM issue_events_with_actor e
            JOIN issues i ON i.id = e.issue_id AND i.source = 'jira'
            WHERE e.actor_id = $1 AND NOT e.is_bot AND e.kind = 'transition' AND coalesce(e.field, 'status') = 'status'
              AND lower(trim(e.to_value)) = 'done' AND lower(trim(coalesce(e.from_value, ''))) <> 'done'
              AND (e.occurred_at AT TIME ZONE 'Asia/Kolkata')::date BETWEEN $2 AND $3""";

    private static Future<Object> inputs(CalcContext ctx, JsonObject params)
    {
        UUID person = WorkloadFormulas.uuid(params, "person");

        Future<JsonObject> row = WorkSql.row(ctx, """
                SELECT replan_proactive AS "replanProactive", replan_late AS "replanLate", status_wrong AS "statusWrong",
                       status_checked AS "statusChecked", log_same_pct AS "logSame", bulk_entries AS bulk,
                       block_early AS "blockEarly", block_raised AS "blockRaised", dod_pct AS dod, review_pct AS review,
                       standup_pct AS standup
                FROM discipline_inputs WHERE person_id = $1""", Tuple.of(person));

        Future<JsonArray> stored = WorkSql.rows(ctx, """
                SELECT to_char(day, 'YYYY-MM-DD') AS day, updated FROM daily_updates
                WHERE person_id = $1 ORDER BY day""", Tuple.of(person));

        return Future.all(row, stored).compose(loaded ->
        {
            // rule a: the stored days of a seeded person, else the days derived from their Jira history
            Future<JsonArray> days = stored.result().isEmpty() ? derivedDays(ctx, person) : Future.succeededFuture(storedDays(stored.result()));

            return days.compose(updates ->
            {
                JsonObject in = row.result();

                // no Discipline data at all: neither process inputs nor a working day with an active ticket
                if (in == null && updates.isEmpty())
                {
                    return Future.succeededFuture(null);
                }

                // rule b counts only issues flagged Stale: In Progress or In Review, never In QA or Waiting (change
                // culture-values-real-stack), over every open issue in any sprint or none, as Open issues shows them:
                // an In Progress issue outside the active sprint is just as stale
                Future<Object> open = ctx.get(WorkloadFormulas.OPEN_ISSUES, params);

                Future<Object> prs = ctx.get(PrFormulas.PERSON, new JsonObject().put("person", person.toString())
                        .put("period", "m:" + YearMonth.from(ctx.today())));

                Future<Object> hygiene = ctx.optional(HygieneFormulas.HYGIENE, new JsonObject().put("person", person.toString()));

                Future<JsonObject> jiraRules = hygiene.compose(h -> in == null ? fromJira(ctx, person, h) : Future.succeededFuture(null));

                return Future.all(open, prs, hygiene, jiraRules).map(all ->
                {
                    int stale = open.result() instanceof JsonObject m ? (int) m.getJsonArray("issues", new JsonArray()).stream()
                            .filter(i -> Workload.hasFlag((JsonObject) i, "Stale")).count() : 0;

                    Object comp = prs.result() instanceof JsonObject s ? s.getValue("comp") : null;

                    // rule i (change jira-hygiene-and-slippage): the person's unexcused Jira violations, when they have Jira data
                    JsonObject jira = hygiene.result() instanceof JsonObject h && !ResultGuard.isNotApplicable(h)
                            ? new JsonObject().put("unexcused", h.getInteger("unexcused", 0))
                                    .put("unexcusedOther", h.getInteger("unexcusedOther", 0))
                            : null;

                    // rules c and d from Jira (change culture-data-coverage) when no discipline_inputs row is stored
                    JsonObject fromJira = jiraRules.result() == null ? new JsonObject() : jiraRules.result();

                    // rules c-g whose source is not connected (no discipline_inputs row) are null: Discipline.metrics
                    // leaves them out, a neutral 0; the PR review part of rule g still comes from the PR data
                    JsonObject p = in == null ? new JsonObject() : in;

                    JsonObject out = new JsonObject()
                            .put("days", updates)
                            .put("stale", stale)
                            .put("replan", in == null ? fromJira.getJsonArray("replan")
                                    : new JsonArray().add(p.getInteger("replanProactive")).add(p.getInteger("replanLate")))
                            .put("status", in == null ? fromJira.getJsonArray("status")
                                    : new JsonArray().add(p.getInteger("statusWrong")).add(p.getInteger("statusChecked")))
                            .put("block", in == null ? null : new JsonArray().add(p.getInteger("blockEarly")).add(p.getInteger("blockRaised")))
                            .put("logSame", p.getInteger("logSame"))
                            .put("bulk", p.getInteger("bulk"))
                            .put("dod", p.getInteger("dod"))
                            .put("review", comp instanceof Number n ? (Object) n : p.getInteger("review"))
                            .put("standup", p.getInteger("standup"));

                    if (jira != null)
                    {
                        out.put("jira", jira);
                    }

                    return (Object) out;
                });
            });
        });
    }

    /**
     * Rules c and d from the person's hygiene pass ({@code work.jiraHygiene}): {@code {replan, status}}, each null when
     * there is nothing to measure; null for a person with no Jira data.
     */
    private static Future<JsonObject> fromJira(CalcContext ctx, UUID person, Object hygiene)
    {
        if (!(hygiene instanceof JsonObject h) || ResultGuard.isNotApplicable(h))
        {
            return Future.succeededFuture(null);
        }

        JsonObject window = h.getJsonObject("window", new JsonObject());

        LocalDate from = LocalDate.parse(window.getString("from"));

        LocalDate to = LocalDate.parse(window.getString("to"));

        return WorkSql.row(ctx, DONE_MOVES, Tuple.of(person, from, to)).map(moves ->
        {
            int moved = moves == null ? 0 : moves.getInteger("moved", 0);

            return jiraRules(h, moved);
        });
    }

    /** {@link #fromJira} from the hygiene value and the issues moved to Done (pure, for tests). */
    static JsonObject jiraRules(JsonObject hygiene, int movedToDone)
    {
        JsonObject slippage = hygiene.getJsonObject("slippage", new JsonObject());

        int pushes = slippage.getInteger("pushes", 0);

        int late = Math.min(pushes, slippage.getInteger("late", 0));

        JsonObject todoDone = hygiene.getJsonObject("counts", new JsonObject()).getJsonObject(JiraHygiene.TODO_DONE, new JsonObject());

        int wrong = todoDone.getInteger("open", 0) + todoDone.getInteger("flagged", 0);

        int checked = Math.max(movedToDone, wrong);

        return new JsonObject()
                .put("replan", pushes == 0 ? null : new JsonArray().add(pushes - late).add(late))
                .put("status", checked == 0 ? null : new JsonArray().add(wrong).add(checked));
    }

    private static JsonArray storedDays(JsonArray rows)
    {
        JsonArray out = new JsonArray();

        for (Object item : rows)
        {
            JsonObject day = (JsonObject) item;

            out.add(new JsonArray().add(day.getString("day")).add(day.getBoolean("updated")));
        }

        return out;
    }

    /** Rule a from the Jira history ({@link DailyUpdates}): the person's issues, their status stints and update days. */
    private static Future<JsonArray> derivedDays(CalcContext ctx, UUID person)
    {
        LocalDate from = DailyUpdates.from(ctx.today());

        Future<JsonArray> issues = WorkSql.rows(ctx, WINDOW_ISSUES, Tuple.of(person, from));

        Future<JsonArray> updates = WorkSql.rows(ctx, UPDATE_DAYS, Tuple.of(person, WorkloadFormulas.activityKinds(), from));

        Future<WorkloadFormulas.Days> days = WorkloadFormulas.days(ctx, person);

        return Future.all(issues, updates, days).compose(all ->
        {
            List<JsonObject> rows = WorkloadFormulas.list(issues.result());

            if (rows.isEmpty())
            {
                return Future.succeededFuture(new JsonArray());
            }

            return PhaseDwell.stintsOf(ctx, rows.stream().map(r -> r.getString("id")).toList()).map(stints ->
            {
                rows.forEach(r -> r.put("stints", stints.getJsonArray(r.getString("id"), new JsonArray())));

                Set<LocalDate> updateDays = new HashSet<>();

                updates.result().forEach(u -> updateDays.add(LocalDate.parse(((JsonObject) u).getString("day"))));

                return DailyUpdates.days(rows, updateDays, days.result().person(), ctx.today(), ctx.now());
            });
        });
    }
}
