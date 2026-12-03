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
 * rule, while that source is not connected; stale tickets are the live sprint's issues flagged Stale (In Progress or
 * In Review, never In QA or Waiting: change culture-values-real-stack); the PR review part of rule g is the person's
 * TFS PR standard this month ({@code prDiscReview}), falling back to the stored value when they have no PRs, and left
 * out for a person with no stored value (live data). {@code jira: {unexcused}} feeds rule i (change jira-hygiene-and-slippage, design.md decision 7)
 * from {@code work.jiraHygiene}; null for a person with no Jira data.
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
                // culture-values-real-stack); the live sprint's signal list also holds Overdue and Not started
                Future<Object> live = ctx.get(WorkViewFormulas.LIVE_ISSUES, params);

                Future<Object> prs = ctx.get(PrFormulas.PERSON, new JsonObject().put("person", person.toString())
                        .put("period", "m:" + YearMonth.from(ctx.today())));

                Future<Object> hygiene = ctx.optional(HygieneFormulas.HYGIENE, new JsonObject().put("person", person.toString()));

                return Future.all(live, prs, hygiene).map(all ->
                {
                    int stale = live.result() instanceof JsonObject m ? (int) m.getJsonArray("items", new JsonArray()).stream()
                            .filter(i -> Workload.hasFlag((JsonObject) i, "Stale")).count() : 0;

                    Object comp = prs.result() instanceof JsonObject s ? s.getValue("comp") : null;

                    // rule i (change jira-hygiene-and-slippage): the person's unexcused Jira violations, when they have Jira data
                    JsonObject jira = hygiene.result() instanceof JsonObject h && !ResultGuard.isNotApplicable(h)
                            ? new JsonObject().put("unexcused", h.getInteger("unexcused", 0))
                            : null;

                    // rules c-g whose source is not connected (no discipline_inputs row) are null: Discipline.metrics
                    // leaves them out, a neutral 0; the PR review part of rule g still comes from the PR data
                    JsonObject p = in == null ? new JsonObject() : in;

                    JsonObject out = new JsonObject()
                            .put("days", updates)
                            .put("stale", stale)
                            .put("replan", in == null ? null : new JsonArray().add(p.getInteger("replanProactive")).add(p.getInteger("replanLate")))
                            .put("status", in == null ? null : new JsonArray().add(p.getInteger("statusWrong")).add(p.getInteger("statusChecked")))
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
