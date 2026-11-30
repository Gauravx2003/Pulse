package com.pulse.calc.work;

import com.pulse.calc.core.CalcContext;
import com.pulse.calc.core.Formula;
import com.pulse.calc.core.FormulaModule;
import io.vertx.core.Future;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Tuple;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Phase dwell formulas (change phase-dwell-time-tracker, design.md decision 5) around {@link PhaseDwell}. They use
 * the topics of {@code work.issue}, so a sync, a calendar change or a rule save refreshes them as it does the other
 * issue flags.
 */
public final class PhaseFormulas implements FormulaModule
{

    /** {@code work.phaseDwell {issue}}: one issue's phase dwell with its bottleneck, for tests and the drawer. */
    public static final String PHASE_DWELL = "work.phaseDwell";

    /**
     * {@code work.phaseBottlenecks {people, period}}: the Team card (design.md decision 8): average time per phase of
     * the issues done in the period and the issues stalled in review or QA now.
     */
    public static final String PHASE_BOTTLENECKS = "work.phaseBottlenecks";

    /** The issues of the people that reached Done in the period. */
    private static final String RESOLVED = """
            SELECT i.id::text AS id FROM issues_with_assignee i
            WHERE i.assignee_id = ANY($1) AND i.status = 'Done' AND i.resolved_on BETWEEN $2 AND $3""";

    /** The people's names, for the stalled assignees. */
    private static final String NAMES = "SELECT id::text AS id, name FROM people WHERE id = ANY($1)";

    /** One issue's status and the latest event by anyone but a bot, for {@link PhaseDwell#bottleneck}. */
    private static final String ISSUE = """
            SELECT i.id::text AS id, i.status, to_char(
                       (SELECT max(e.occurred_at) FROM issue_events_with_actor e WHERE e.issue_id = i.id AND NOT e.is_bot)
                       AT TIME ZONE 'Asia/Kolkata', 'YYYY-MM-DD"T"HH24:MI') AS "lastAnyActivity"
            FROM issues_with_assignee i WHERE i.id = $1""";

    @Override
    public String id()
    {
        return "work";
    }

    @Override
    public List<Formula> formulas()
    {
        Set<String> topics = WorkloadFormulas.workTopics();

        return List.of(Formula.of(PHASE_DWELL, Set.of("issue"), topics, WorkloadFormulas.safe(PhaseFormulas::phaseDwell)),
                Formula.of(PHASE_BOTTLENECKS, Set.of("people", "period"), topics,
                        WorkloadFormulas.safe(PhaseFormulas::phaseBottlenecks)));
    }

    /**
     * {@code work.phaseDwell {issue}}: {@link PhaseDwell#dwell} of the issue with its {@code bottleneck}; null when
     * the issue does not exist.
     */
    private static Future<Object> phaseDwell(CalcContext ctx, JsonObject params)
    {
        UUID id = WorkloadFormulas.uuid(params, "issue");

        return WorkSql.row(ctx, ISSUE, Tuple.of(id)).compose(row ->
        {
            if (row == null)
            {
                return Future.succeededFuture(null);
            }

            return PhaseDwell.withPhase(ctx, List.of(row)).map(rows -> (Object) rows.get(0).getJsonObject("phase"));
        });
    }

    /**
     * {@code work.phaseBottlenecks {people, period}} (design.md decision 8; spec work/team-utilization "Phase
     * bottlenecks card"):
     * <ul>
     *   <li>{@code averages}: {@link PhaseDwell#averages} of the people's issues that reached Done in the period,
     *       up to today (the live sprint counts the issues done so far);</li>
     *   <li>{@code stalled}: {@link PhaseDwell#stalled} over each person's {@code work.openIssues}.</li>
     * </ul>
     *
     * @return {@code {period: {key, short}, averages: {n, phases}, stalled: {items, total}}}
     */
    private static Future<Object> phaseBottlenecks(CalcContext ctx, JsonObject params)
    {
        List<UUID> ids = TeamFormulas.ids(params);

        UUID[] people = ids.toArray(UUID[]::new);

        return WorkloadFormulas.period(ctx, params).compose(period ->
        {
            LocalDate from = LocalDate.parse(period.getString("from"));

            LocalDate to = LocalDate.parse(period.getString("to"));

            LocalDate until = to.isAfter(ctx.today()) ? ctx.today() : to;

            Future<JsonObject> done = WorkSql.rows(ctx, RESOLVED, Tuple.of(people, from, until))
                    .compose(rows -> PhaseDwell.load(ctx, idsOf(rows)));

            Future<JsonArray> names = WorkSql.rows(ctx, NAMES, Tuple.of((Object) people));

            List<Future<Object>> open = new ArrayList<>();

            for (UUID id : ids)
            {
                open.add(ctx.get(WorkloadFormulas.OPEN_ISSUES, new JsonObject().put("person", id.toString())));
            }

            List<Future<?>> everything = new ArrayList<>(open);

            everything.add(done);

            everything.add(names);

            return Future.all(everything).map(all ->
            {
                List<JsonObject> dwells = new ArrayList<>();

                for (String id : done.result().fieldNames())
                {
                    dwells.add(done.result().getJsonObject(id));
                }

                Map<String, String> byId = new HashMap<>();

                for (Object item : names.result())
                {
                    JsonObject row = (JsonObject) item;

                    byId.put(row.getString("id"), row.getString("name"));
                }

                List<JsonObject> issues = new ArrayList<>();

                for (Future<Object> person : open)
                {
                    if (person.result() instanceof JsonObject result)
                    {
                        issues.addAll(WorkloadFormulas.list(result.getJsonArray("issues", new JsonArray())));
                    }
                }

                return (Object) new JsonObject()
                        .put("period", new JsonObject().put("key", period.getString("key")).put("short", period.getString("short")))
                        .put("averages", PhaseDwell.averages(dwells, ctx.rules()))
                        .put("stalled", PhaseDwell.stalled(issues, byId));
            });
        });
    }

    private static List<String> idsOf(JsonArray rows)
    {
        List<String> out = new ArrayList<>();

        for (Object item : rows)
        {
            out.add(((JsonObject) item).getString("id"));
        }

        return out;
    }
}
