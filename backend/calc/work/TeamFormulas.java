package com.pulse.calc.work;

import com.pulse.calc.core.Appraisal;
import com.pulse.calc.core.CalcContext;
import com.pulse.calc.core.CalcService;
import com.pulse.calc.core.CoreThresholds;
import com.pulse.calc.core.Formula;
import com.pulse.calc.core.FormulaModule;
import com.pulse.calc.core.PeriodCalendar;
import io.vertx.core.Future;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Tuple;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Team utilization formulas of {@code calc/work} (task 9.1): the loaders around {@link TeamViews}. The
 * caller passes the people the viewer may see as {@code people}, comma-separated ids; the formulas
 * never widen that set.
 * <ul>
 *   <li>{@code work.teamLive {people}}: the active sprint's KPIs, rebalance suggestion, heatmap and
 *       people table, plus {@code unassigned}, the sprint's live issues that count for no person
 *       ({@link TeamViews#unassigned}, in the team's open issues), and {@code staleIssues}, the open issues the
 *       Stale issues KPI counts ({@link TeamViews#staleIssues}); null without an active sprint;</li>
 *   <li>{@code work.teamPeriod {people, period}}: a closed sprint, a month or a release: KPIs, people
 *       table, the release card and team utilization by sprint. For a sprint that has not started
 *       ({@link PeriodCalendar#isPlanned}) each person's utilization is their planned load
 *       ({@link WorkloadFormulas#PLANNED_LOAD}), the KPIs carry {@code planned: true} and the team's planned load,
 *       and {@code unassigned} lists the sprint's issues that count for no person;</li>
 *   <li>{@code work.sprintUnassigned {period}}: {@link TeamViews#unassigned} of a sprint's live issues that count
 *       for no person: no Jira assignee, or one not linked to a person yet (bots never count).</li>
 * </ul>
 */
public final class TeamFormulas implements FormulaModule
{

    public static final String TEAM_LIVE = "work.teamLive";

    public static final String TEAM_PERIOD = "work.teamPeriod";

    public static final String SPRINT_UNASSIGNED = "work.sprintUnassigned";

    /**
     * Skills matrix changed (Road map, task 15.2): drops the rebalance match.
     */
    public static final String SKILLS = "work.skills";

    /**
     * A joiner counts as new (never under-used in a closed period) for this many months
     * ({@link CoreThresholds#NEW_JOINER_MONTHS}).
     */
    public static final int NEW_JOINER_MONTHS = CoreThresholds.NEW_JOINER_MONTHS;

    @Override
    public String id()
    {
        return "work";
    }

    @Override
    public List<Formula> formulas()
    {
        Set<String> topics = Set.of(WorkloadFormulas.ISSUES, WorkloadFormulas.WORKLOGS, PrFormulas.PULL_REQUESTS, CalcService.PEOPLE,
                CalcService.SPRINTS,
                WorkFormulas.HOLIDAYS, CalcService.importTopic("holidays"), CalcService.importTopic("attendance"),
                CalcService.importTopic("visits"), SKILLS);

        return List.of(
                Formula.of(TEAM_LIVE, Set.of("people"), topics, WorkloadFormulas.safe(TeamFormulas::teamLive)),
                Formula.of(TEAM_PERIOD, Set.of("people", "period"), topics, WorkloadFormulas.safe(TeamFormulas::teamPeriod)),
                Formula.of(SPRINT_UNASSIGNED, Set.of("period"), topics, WorkloadFormulas.safe(TeamFormulas::sprintUnassigned)));
    }

    // ------------------------------------------------------------------ live sprint

    private static Future<Object> teamLive(CalcContext ctx, JsonObject params)
    {
        List<UUID> ids = ids(params);

        return ctx.calendar().compose(calendar ->
        {
            JsonObject sprint = calendar.activeSprint();

            if (sprint == null)
            {
                return Future.succeededFuture(null);
            }

            String quarter = "q:Q" + ((ctx.today().getMonthValue() - 1) / 3 + 1);

            Future<Map<String, JsonObject>> people = people(ctx, ids);

            List<Future<Object>> live = new ArrayList<>();

            List<Future<Object>> onboarding = new ArrayList<>();

            List<Future<Object>> heat = new ArrayList<>();

            List<Future<Object>> issues = new ArrayList<>();

            List<Future<Object>> discipline = new ArrayList<>();

            List<Future<Object>> index = new ArrayList<>();

            for (UUID id : ids)
            {
                JsonObject person = new JsonObject().put("person", id.toString());

                live.add(ctx.get(WorkloadFormulas.LIVE_SPRINT, person));

                onboarding.add(ctx.get(WorkViewFormulas.ONBOARDING, person));

                heat.add(ctx.get(WorkViewFormulas.HEATMAP_ROW, person));

                issues.add(ctx.get(WorkViewFormulas.LIVE_ISSUES, person));

                discipline.add(ctx.optional("core.discipline", person));

                index.add(ctx.optional("core.index", person.copy().put("period", quarter)));
            }

            List<Future<?>> everything = new ArrayList<>(List.of(people));

            everything.addAll(live);

            everything.addAll(onboarding);

            everything.addAll(heat);

            everything.addAll(issues);

            everything.addAll(discipline);

            everything.addAll(index);

            // live issues of the sprint that count for no person: an unlinked or missing Jira assignee (not a bot)
            Future<Object> unassigned = ctx.get(SPRINT_UNASSIGNED, new JsonObject().put("period", sprint.getString("key")));

            everything.add(unassigned);

            return Future.all(everything).map(done ->
            {
                JsonObject rules = ctx.rules();

                JsonObject loose = (JsonObject) unassigned.result();

                List<JsonObject> rows = new ArrayList<>();

                Map<String, List<JsonObject>> toDo = new HashMap<>();

                Map<String, JsonObject> heatRows = new HashMap<>();

                Map<String, JsonObject> extras = new HashMap<>();

                List<JsonObject> staleIssues = new ArrayList<>();

                for (int i = 0; i < ids.size(); i++)
                {
                    String id = ids.get(i).toString();

                    JsonObject person = people.result().getOrDefault(id, new JsonObject().put("id", id));

                    JsonObject metrics = object(live.get(i).result());

                    if (metrics == null)
                    {
                        continue;
                    }

                    boolean onPlan = object(onboarding.get(i).result()) != null;

                    JsonObject list = object(issues.get(i).result());

                    // the table's Stale column counts only the Stale flag (Overdue has its own column); the row's
                    // "stale" stays the wider signal list the Stale issues KPI, its drawer and the alert count
                    int staleFlagged = (int) (list == null ? new JsonArray() : list.getJsonArray("items", new JsonArray())).stream()
                            .filter(item -> Workload.hasFlag((JsonObject) item, "Stale"))
                            .count();

                    rows.add(person.copy()
                            .put("util", metrics.getValue("util"))
                            .put("work", metrics.getValue("work"))
                            .put("cap", metrics.getValue("cap"))
                            .put("band", metrics.getValue("band"))
                            .put("open", metrics.getJsonArray("open", new JsonArray()).size())
                            .put("stale", metrics.getJsonArray("stale", new JsonArray()).size())
                            .put("overdue", metrics.getJsonArray("overdue", new JsonArray()).size())
                            .put("staleFlagged", staleFlagged)
                            .put("onboarding", onPlan));

                    List<JsonObject> waiting = new ArrayList<>();

                    for (Object item : list == null ? new JsonArray() : list.getJsonArray("items", new JsonArray()))
                    {
                        JsonObject issue = (JsonObject) item;

                        if ("To Do".equals(issue.getString("status")))
                        {
                            waiting.add(new JsonObject()
                                    .put("key", issue.getString("key"))
                                    .put("summary", issue.getString("summary"))
                                    .put("remainingHours", issue.getValue("remainingHours"))
                                    .put("htmlUrl", issue.getValue("htmlUrl")));
                        }
                    }

                    toDo.put(id, waiting);

                    staleIssues.addAll(TeamViews.staleIssues(person, metrics.getJsonArray("stale", new JsonArray()),
                            list == null ? new JsonArray() : list.getJsonArray("items", new JsonArray())));

                    JsonObject row = object(heat.get(i).result());

                    if (row != null)
                    {
                        heatRows.put(id, row);
                    }

                    JsonObject disc = object(discipline.get(i).result());

                    JsonObject discMetrics = disc == null ? null : object(disc.getValue("metrics"));

                    extras.put(id, new JsonObject()
                            .put("dailyUpdates", discMetrics == null ? null : number(discMetrics.getValue("compliance")))
                            .put("discipline", disc == null ? null : number(disc.getValue("score")))
                            .put("index", number(index.get(i).result())));
                }

                List<JsonObject> sorted = TeamViews.byUtilization(rows);

                JsonArray table = new JsonArray();

                JsonArray heatmap = new JsonArray();

                JsonArray days = new JsonArray();

                for (JsonObject row : sorted)
                {
                    String id = row.getString("id");

                    table.add(new JsonObject()
                            .put("id", id)
                            .put("name", row.getString("name"))
                            .put("title", row.getString("title"))
                            .put("level", row.getString("level"))
                            .put("open", row.getInteger("open"))
                            .put("stale", row.getInteger("staleFlagged"))
                            .put("overdue", row.getInteger("overdue"))
                            .put("work", row.getValue("work"))
                            .put("capacity", row.getValue("cap"))
                            .put("utilization", row.getValue("util"))
                            .put("band", row.getValue("band"))
                            .put("onboarding", row.getBoolean("onboarding"))
                            .put("forecast", heatRows.containsKey(id) ? heatRows.get(id).getValue("forecast") : null)
                            .mergeIn(extras.get(id)));

                    JsonObject cells = heatRows.get(id);

                    if (cells != null)
                    {
                        if (days.isEmpty())
                        {
                            cells.getJsonArray("cells").forEach(cell -> days.add(((JsonObject) cell).getString("date")));
                        }

                        heatmap.add(new JsonObject()
                                .put("id", id)
                                .put("name", row.getString("name"))
                                .put("cells", cells.getJsonArray("cells"))
                                .put("now", cells.getValue("now"))
                                .put("onboarding", cells.getBoolean("onboarding"))
                                .put("forecast", cells.getValue("forecast")));
                    }
                }

                return (Object) new JsonObject()
                        .put("sprint", sprint.getString("key"))
                        .put("kpis", TeamViews.liveKpis(rows, rules, loose.getInteger("open")))
                        .put("unassigned", loose)
                        .put("staleIssues", new JsonObject().put("items", TeamViews.byIdle(staleIssues)))
                        .put("suggestion", TeamViews.rebalance(rows, toDo, TeamViews::skillsMatch, rules))
                        .put("heatmap", new JsonObject()
                                .put("days", days)
                                .put("today", ctx.today().toString())
                                .put("rows", heatmap))
                        .put("people", table);
            });
        });
    }

    /**
     * {@code work.sprintUnassigned {period}}: the sprint's live issues that count for no person, as
     * {@link TeamViews#unassigned}; an empty one for a period that is not a sprint.
     */
    private static Future<Object> sprintUnassigned(CalcContext ctx, JsonObject params)
    {
        return WorkloadFormulas.period(ctx, params).compose(period ->
        {
            if (!PeriodCalendar.SPRINT.equals(period.getString("kind")))
            {
                return Future.succeededFuture((Object) TeamViews.unassigned(List.of()));
            }

            return WorkSql.rows(ctx, """
                    SELECT i.key, i.summary, i.status, i.status_name AS "statusName", i.waiting,
                           i.story_points AS "storyPoints", i.estimate_hours AS "estimateHours",
                           i.spent_hours AS "spentHours", i.remaining_hours AS "remainingHours", i.html_url AS "htmlUrl"
                    FROM issues_with_assignee i
                    JOIN sprints s ON s.id = i.sprint_id
                    LEFT JOIN external_accounts a ON a.tool = i.source AND a.tool_account_id = i.assignee_account_id
                    WHERE s.key = $1 AND i.source <> 'seed' AND i.assignee_id IS NULL AND NOT coalesce(a.is_bot, false)""",
                    Tuple.of(period.getString("key").substring(2)))
                    .map(rows -> (Object) TeamViews.unassigned(WorkloadFormulas.list(rows)));
        });
    }

    // ------------------------------------------------------------------ closed sprint, month, release

    private static Future<Object> teamPeriod(CalcContext ctx, JsonObject params)
    {
        List<UUID> all = ids(params);

        Future<JsonObject> period = WorkloadFormulas.period(ctx, params);

        Future<Map<String, JsonObject>> people = people(ctx, all);

        Future<PeriodCalendar> calendar = ctx.calendar();

        Future<JsonArray> releases = WorkSql.rows(ctx, WorkViewFormulas.RELEASE_SPRINTS);

        return Future.all(period, people, calendar, releases).compose(loaded ->
        {
            JsonObject p = period.result();

            String key = p.getString("key");

            boolean planned = PeriodCalendar.isPlanned(p);

            LocalDate end = LocalDate.parse(p.getString("to"));

            List<JsonObject> members = new ArrayList<>();

            for (UUID id : all)
            {
                JsonObject person = people.result().get(id.toString());

                String joinedOn = person == null ? null : person.getString("joinedOn");

                if (person != null && (joinedOn == null || !end.isBefore(LocalDate.parse(joinedOn))))
                {
                    members.add(person);
                }
            }

            List<Future<Object>> metrics = new ArrayList<>();

            List<Future<Object>> utils = new ArrayList<>();

            List<Future<Object>> issues = new ArrayList<>();

            // the daily heatmap of a closed sprint or a month (a release spans too many days to read; a planned
            // sprint has no logged day yet)
            boolean daily = !PeriodCalendar.RELEASE.equals(p.getString("kind")) && !planned;

            List<Future<Object>> loads = new ArrayList<>();

            List<Future<JsonArray>> facts = new ArrayList<>();

            List<Future<JsonObject>> dayIssues = new ArrayList<>();

            for (JsonObject member : members)
            {
                JsonObject withPeriod = new JsonObject().put("person", member.getString("id")).put("period", key);

                facts.add(daily ? WorkloadFormulas.dayFacts(ctx, UUID.fromString(member.getString("id")), p)
                        : Future.succeededFuture(new JsonArray()));

                dayIssues.add(daily ? periodDayIssues(ctx, UUID.fromString(member.getString("id")), p)
                        : Future.succeededFuture(new JsonObject()));

                metrics.add(ctx.get(WorkloadFormulas.SPRINT_METRICS, withPeriod));

                utils.add(ctx.get(WorkloadFormulas.UTILIZATION, withPeriod));

                issues.add(ctx.get(WorkViewFormulas.PERIOD_ISSUES, withPeriod));

                loads.add(planned ? ctx.get(WorkloadFormulas.PLANNED_LOAD, withPeriod) : Future.succeededFuture(null));
            }

            Future<Object> unassigned = planned
                    ? ctx.get(SPRINT_UNASSIGNED, new JsonObject().put("period", key))
                    : Future.succeededFuture(null);

            List<JsonObject> sprints = WorkViewFormulas.sprintsOf(p, calendar.result().sprints(), releases.result()).reversed();

            Future<JsonArray> chart = sprints.size() > 1 ? sprintChart(ctx, members, sprints) : Future.succeededFuture(new JsonArray());

            Future<Object> release = PeriodCalendar.RELEASE.equals(p.getString("kind")) && !members.isEmpty()
                    ? ctx.get(WorkViewFormulas.RELEASE_CARD, new JsonObject().put("person", members.get(0).getString("id")).put("period", key))
                    : Future.succeededFuture(null);

            List<Future<?>> everything = new ArrayList<>(metrics);

            everything.addAll(utils);

            everything.addAll(issues);

            everything.addAll(facts);

            everything.addAll(dayIssues);

            everything.add(chart);

            everything.add(release);

            everything.addAll(loads);

            everything.add(unassigned);

            return Future.all(everything).map(done ->
            {
                JsonObject rules = ctx.rules();

                List<JsonObject> rows = new ArrayList<>();

                for (int i = 0; i < members.size(); i++)
                {
                    JsonObject member = members.get(i);

                    JsonObject m = object(metrics.get(i).result());

                    JsonObject list = object(issues.get(i).result());

                    JsonArray items = list == null ? new JsonArray() : list.getJsonArray("items", new JsonArray());

                    long doneIssues = items.stream().filter(item -> "Done".equals(((JsonObject) item).getString("status"))).count();

                    Double util = number(utils.get(i).result());

                    JsonObject load = object(loads.get(i).result());

                    String joinedOn = member.getString("joinedOn");

                    boolean newJoiner = joinedOn != null
                            && Appraisal.monthsBetween(LocalDate.parse(joinedOn), ctx.today()) < NEW_JOINER_MONTHS;

                    rows.add(member.copy()
                            .put("issues", items.size())
                            .put("issuesDone", doneIssues)
                            .put("com", m == null ? null : m.getValue("com"))
                            .put("dsp", m == null ? null : m.getValue("dsp"))
                            .put("commit", m == null ? null : m.getValue("commit"))
                            .put("unit", unitOf(m))
                            .put("comSp", m == null ? null : m.getValue("comSp"))
                            .put("dspSp", m == null ? null : m.getValue("dspSp"))
                            .put("issuesCommitted", m == null ? null : m.getValue("issues"))
                            .put("doneIssues", m == null ? null : m.getValue("doneIssues"))
                            .put("onTime", m == null ? null : m.getValue("onTime"))
                            .put("withDeadline", m == null ? null : m.getValue("withDeadline"))
                            .put("carry", m == null ? 0 : m.getJsonArray("carry", new JsonArray()).size())
                            .put("logged", m == null ? null : m.getValue("logged"))
                            .put("work", m == null ? null : m.getValue("work"))
                            .put("util", util == null ? 0.0 : util)
                            .put("newJoiner", newJoiner)
                            .put("open", load == null ? null : load.getJsonArray("open", new JsonArray()).size())
                            .put("planWork", load == null ? null : load.getValue("work"))
                            .put("cap", load == null ? null : load.getValue("cap")));
                }

                JsonObject kpis = TeamViews.closedKpis(rows, rules);

                JsonObject loose = object(unassigned.result());

                if (planned)
                {
                    kpis.mergeIn(TeamViews.plannedKpis(rows, rules, loose == null ? 0 : loose.getInteger("open", 0)));
                }

                JsonArray table = new JsonArray();

                Map<String, Integer> index = new HashMap<>();

                for (int i = 0; i < members.size(); i++)
                {
                    index.put(members.get(i).getString("id"), i);
                }

                for (JsonObject row : TeamViews.byUtilization(rows))
                {
                    int util = (int) Math.round(row.getDouble("util"));

                    int at = index.get(row.getString("id"));

                    table.add(new JsonObject()
                            .put("id", row.getString("id"))
                            .put("name", row.getString("name"))
                            .put("title", row.getString("title"))
                            .put("level", row.getString("level"))
                            .put("issuesDone", row.getLong("issuesDone"))
                            .put("issues", row.getInteger("issues"))
                            .put("storyPointsDone", row.getValue("dsp"))
                            .put("committed", row.getValue("com"))
                            .put("commitment", row.getValue("commit"))
                            .put("unit", row.getString("unit"))
                            .put("onTime", row.getValue("onTime"))
                            .put("withDeadline", row.getValue("withDeadline"))
                            .put("carriedOver", row.getInteger("carry"))
                            .put("logged", row.getValue("logged"))
                            .put("utilization", util)
                            .put("band", Workload.band(util, rules))
                            .put("newJoiner", row.getBoolean("newJoiner")));

                    if (!planned)
                    {
                        // the calculation behind Utilization: the figures shown, today's, and the issues behind them
                        table.getJsonObject(table.size() - 1).put("breakdown", TeamViews.periodBreakdown(
                                new JsonObject().put("logged", row.getValue("logged")).put("work", row.getValue("work"))
                                        .put("cover", util),
                                facts.get(at).result(), dayIssues.get(at).result(), ctx.today(), rules));
                    }

                    if (planned)
                    {
                        table.getJsonObject(table.size() - 1)
                                .put("open", row.getValue("open"))
                                .put("work", row.getValue("planWork"))
                                .put("capacity", row.getValue("cap"));
                    }
                }

                JsonArray heatRows = new JsonArray();

                JsonArray heatDays = new JsonArray();

                if (daily)
                {
                    for (JsonObject row : TeamViews.byUtilization(rows))
                    {
                        int at = index.get(row.getString("id"));

                        JsonArray cells = TeamViews.withDayBreakdown(TeamViews.periodHeatmapRow(facts.get(at).result(), ctx.today(), rules),
                                facts.get(at).result(), dayIssues.get(at).result(), rules);

                        if (heatDays.isEmpty())
                        {
                            cells.forEach(cell -> heatDays.add(((JsonObject) cell).getString("date")));
                        }

                        heatRows.add(new JsonObject()
                                .put("id", row.getString("id"))
                                .put("name", row.getString("name"))
                                .put("cells", cells)
                                .put("now", (int) Math.round(row.getDouble("util")))
                                // Avg: the mean of the working-day cells shown, not the period utilization (People table)
                                .put("avg", TeamViews.heatmapAverage(cells))
                                .put("onboarding", false));
                    }
                }

                JsonObject card = object(release.result());

                if (card != null)
                {
                    card = card.copy();

                    card.remove("personDone");

                    card.remove("share");

                    card.put("teamDone", kpis.getValue("storyPointsDone")).put("committed", kpis.getValue("committed"));
                }

                return (Object) new JsonObject()
                        .put("kpis", kpis)
                        .put("planned", planned)
                        .put("unassigned", planned ? loose : null)
                        .put("people", table)
                        .put("release", card)
                        .put("sprints", chart.result())
                        .put("heatmap", daily ? new JsonObject()
                                .put("days", heatDays)
                                .put("today", ctx.today().toString())
                                .put("rows", heatRows) : null);
            });
        });
    }

    /**
     * Team utilization by sprint, oldest first: the active sprint as the average live utilization (a
     * forecast), the others as hours logged over working days × {@code dayHours}.
     */
    private static Future<JsonArray> sprintChart(CalcContext ctx, List<JsonObject> members, List<JsonObject> sprints)
    {
        List<Future<Object>> cells = new ArrayList<>();

        for (JsonObject sprint : sprints)
        {
            boolean live = sprint.getBoolean("active", false);

            for (JsonObject member : members)
            {
                JsonObject person = new JsonObject().put("person", member.getString("id"));

                cells.add(live
                        ? ctx.get(WorkloadFormulas.LIVE_SPRINT, person)
                        : ctx.get(WorkloadFormulas.PERIOD_WORK, person.put("period", sprint.getString("key"))));
            }
        }

        return Future.all(cells).map(done ->
        {
            JsonObject rules = ctx.rules();

            JsonArray out = new JsonArray();

            int i = 0;

            for (JsonObject sprint : sprints)
            {
                boolean live = sprint.getBoolean("active", false);

                List<Double> liveUtils = new ArrayList<>();

                double logged = 0;

                double work = 0;

                for (int m = 0; m < members.size(); m++, i++)
                {
                    JsonObject result = object(cells.get(i).result());

                    if (result == null)
                    {
                        continue;
                    }

                    if (live)
                    {
                        Double util = number(result.getValue("util"));

                        liveUtils.add(util == null ? 0.0 : util);
                    }
                    else
                    {
                        logged += Workload.orZero(Workload.number(result, "logged"));

                        work += Workload.orZero(Workload.number(result, "work"));
                    }
                }

                int util = TeamViews.sprintUtilization(live, liveUtils, logged, work, rules);

                out.add(new JsonObject()
                        .put("period", sprint.getString("key"))
                        .put("short", sprint.getString("short"))
                        .put("live", live)
                        .put("utilization", util)
                        .put("band", Workload.band(util, rules)));
            }

            return out;
        });
    }

    // ------------------------------------------------------------------ helpers

    /**
     * The issues behind each day of a closed sprint or a month up to yesterday ({@link WorkloadFormulas#dayIssues}),
     * for the heatmap breakdown; none for a period that starts today or later.
     */
    private static Future<JsonObject> periodDayIssues(CalcContext ctx, UUID person, JsonObject period)
    {
        LocalDate from = LocalDate.parse(period.getString("from"));

        LocalDate to = LocalDate.parse(period.getString("to"));

        LocalDate last = to.isBefore(ctx.today()) ? to : ctx.today();

        return last.isBefore(from) ? Future.succeededFuture(new JsonObject())
                : WorkloadFormulas.days(ctx, person).compose(days -> WorkloadFormulas.dayIssues(ctx, person, from, last, days));
    }

    /**
     * {@code people}: comma-separated person ids, none for an empty team; duplicates are dropped.
     */
    static List<UUID> ids(JsonObject params)
    {
        String value = params.getString("people");

        if (value == null)
        {
            throw new IllegalArgumentException("people: A list of ids is required.");
        }

        Set<UUID> out = new LinkedHashSet<>();

        for (String part : value.split(","))
        {
            if (!part.isBlank())
            {
                out.add(WorkloadFormulas.uuid(new JsonObject().put("person", part.strip()), "person"));
            }
        }

        return List.copyOf(out);
    }

    /**
     * Id to {@code {id, name, title, level, team, joinedOn, skills}}.
     */
    private static Future<Map<String, JsonObject>> people(CalcContext ctx, List<UUID> ids)
    {
        UUID[] array = ids.toArray(UUID[]::new);

        Future<JsonArray> rows = WorkSql.rows(ctx, """
                SELECT id, name, title, level, department AS team, joined_on AS "joinedOn"
                FROM people WHERE id = ANY($1)""", Tuple.of(array));

        Future<JsonArray> skills = WorkSql.rows(ctx, """
                SELECT person_id AS "personId", skill, current_level AS current
                FROM skills_matrix WHERE person_id = ANY($1) ORDER BY person_id, sort_order""", Tuple.of(array));

        return Future.all(rows, skills).map(all ->
        {
            Map<String, JsonObject> out = new HashMap<>();

            for (JsonObject row : WorkloadFormulas.list(rows.result()))
            {
                out.put(row.getString("id"), row.put("skills", new JsonArray()));
            }

            for (JsonObject skill : WorkloadFormulas.list(skills.result()))
            {
                JsonObject person = out.get(skill.getString("personId"));

                if (person != null)
                {
                    person.getJsonArray("skills").add(new JsonObject()
                            .put("skill", skill.getString("skill"))
                            .put("current", skill.getInteger("current")));
                }
            }

            return out;
        });
    }

    /**
     * A result that is an object and not "not applicable"; null otherwise.
     */
    private static JsonObject object(Object value)
    {
        return value instanceof JsonObject o && !o.getBoolean("notApplicable", false) ? o : null;
    }

    private static Double number(Object value)
    {
        return value instanceof Number n ? n.doubleValue() : null;
    }

    /**
     * The unit of a person's sprint metrics: theirs, or, for a period frozen before the metrics carried one, story
     * points only when some were committed (no story points committed reads in issues, as {@link SprintMetrics} does).
     */
    static String unitOf(JsonObject m)
    {
        if (m == null)
        {
            return SprintMetrics.ISSUES;
        }

        String unit = m.getString("unit");

        if (unit != null)
        {
            return unit;
        }

        return m.getValue("com") instanceof Number n && n.doubleValue() > 0 ? SprintMetrics.POINTS : SprintMetrics.ISSUES;
    }
}
