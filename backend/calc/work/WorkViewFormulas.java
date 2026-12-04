package com.pulse.calc.work;

import com.pulse.calc.core.CalcContext;
import com.pulse.calc.core.CalcService;
import com.pulse.calc.core.Formula;
import com.pulse.calc.core.FormulaModule;
import com.pulse.calc.core.PeriodCalendar;
import com.pulse.calc.core.WorkingDays;
import io.vertx.core.Future;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Tuple;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * The Overview and Work items formulas of {@code calc/work} (task 8.2): the active sprint's issues with
 * their signals, a period's issues, the daily load, utilization by sprint, the sprints of a period, the
 * release card and the overview alert. Onboarding comes from Track 3's optional port
 * {@code people.onboarding {person}} ({@code {plan, progress, mentor}} while on an active onboarding
 * plan, null otherwise); until it exists nobody is on onboarding.
 */
public final class WorkViewFormulas implements FormulaModule
{

    public static final String LIVE_ISSUES = "work.liveIssues";

    public static final String PERIOD_ISSUES = "work.periodIssues";

    public static final String DAILY_LOAD = "work.dailyLoad";

    public static final String UTILIZATION_TREND = "work.utilizationTrend";

    public static final String SPRINT_BREAKDOWN = "work.sprintBreakdown";

    public static final String RELEASE_CARD = "work.releaseCard";

    public static final String LIVE_ALERT = "work.liveAlert";

    public static final String ONBOARDING = "work.onboarding";

    /**
     * Whether managers may nudge the assignee of a stale issue: the Rules &amp; thresholds switch
     * "Slack nudges" (rule {@code nudge}, task 8.3).
     */
    public static final String NUDGE_ENABLED = "work.nudgeEnabled";

    /**
     * One person's row of the Team utilization heatmap (task 9.1): {@code {cells, now, onboarding}}.
     */
    public static final String HEATMAP_ROW = "work.heatmapRow";

    /**
     * The band [tone, label] of a person's utilization in a period (task 8.4: the closed-period KPI).
     */
    public static final String UTILIZATION_BAND = "work.utilizationBand";

    /**
     * Sprints shown in "Utilization by sprint" (the prototype's last 8).
     */
    public static final int TREND_SPRINTS = 8;

    @Override
    public String id()
    {
        return "work";
    }

    @Override
    public List<Formula> formulas()
    {
        Set<String> topics = Set.of(WorkloadFormulas.ISSUES, WorkloadFormulas.WORKLOGS, CalcService.PEOPLE, CalcService.SPRINTS,
                WorkFormulas.HOLIDAYS, CalcService.importTopic("holidays"), CalcService.importTopic("attendance"),
                CalcService.importTopic("visits"));

        return List.of(
                Formula.of(LIVE_ISSUES, Set.of("person"), topics, WorkloadFormulas.safe(WorkViewFormulas::liveIssues)),
                Formula.of(PERIOD_ISSUES, Set.of("person", "period"), topics, WorkloadFormulas.safe(WorkViewFormulas::periodIssues)),
                Formula.of(DAILY_LOAD, Set.of("person"), topics, WorkloadFormulas.safe(WorkViewFormulas::dailyLoad)),
                Formula.of(UTILIZATION_TREND, Set.of("person"), topics, WorkloadFormulas.safe(WorkViewFormulas::utilizationTrend)),
                Formula.of(SPRINT_BREAKDOWN, Set.of("person", "period"), topics, WorkloadFormulas.safe(WorkViewFormulas::sprintBreakdown)),
                Formula.of(RELEASE_CARD, Set.of("person", "period"), topics, WorkloadFormulas.safe(WorkViewFormulas::releaseCard)),
                Formula.of(LIVE_ALERT, Set.of("person"), topics, WorkloadFormulas.safe(WorkViewFormulas::liveAlert)),
                Formula.of(ONBOARDING, Set.of("person"), topics, WorkloadFormulas.safe(WorkViewFormulas::onboarding)),
                Formula.of(HEATMAP_ROW, Set.of("person"), topics, WorkloadFormulas.safe(WorkViewFormulas::heatmapRow)),
                Formula.of(UTILIZATION_BAND, Set.of("person", "period"), topics, WorkloadFormulas.safe((ctx, params) ->
                        ctx.get(WorkloadFormulas.UTILIZATION, params)
                                .map(util -> util instanceof Number n ? (Object) Workload.band(n.doubleValue(), ctx.rules()) : null))),
                Formula.of(NUDGE_ENABLED, Set.of(), Set.of(), (ctx, params) ->
                {
                    return Future.succeededFuture(ctx.rules().getBoolean("nudge", true));
                }));
    }

    // ------------------------------------------------------------------ formulas

    /**
     * {@code work.liveIssues {person}}: the active sprint's issues of the person with their {@code phase}
     * ({@link PhaseDwell#withPhase}), flags, "no estimate", remaining hours (with the fallback chain), last activity and idle working days, plus the
     * sprint's elapsed % and the company working days left; {@code items} is empty with no active sprint.
     */
    private static Future<Object> liveIssues(CalcContext ctx, JsonObject params)
    {
        UUID person = WorkloadFormulas.uuid(params, "person");

        return ctx.calendar().compose(calendar ->
        {
            JsonObject sprint = calendar.activeSprint();

            if (sprint == null)
            {
                return Future.succeededFuture(new JsonObject().putNull("sprint").put("items", new JsonArray()));
            }

            Future<JsonArray> rows = WorkSql.rows(ctx, WorkloadFormulas.ISSUE_ROW + " WHERE i.assignee_id = $2 AND s.key = $3 ORDER BY i.key",
                    Tuple.of(WorkloadFormulas.activityKinds(), person, sprint.getString("key").substring(2)));

            Future<WorkloadFormulas.Days> days = WorkloadFormulas.days(ctx, person);

            Future<Object> perPoint = ctx.get(WorkloadFormulas.HOURS_PER_POINT, params);

            Future<List<JsonObject>> logged = rows.compose(r -> WorkloadFormulas.withIntervalHours(ctx, person,
                    WorkloadFormulas.list(r))).compose(r -> PhaseDwell.withPhase(ctx, r));

            return Future.all(logged, days, perPoint).map(all ->
            {
                LocalDate today = ctx.today();

                LocalDate workEnd = LocalDate.parse(sprint.getString("end"));

                int elapsed = Workload.sprintElapsedPct(LocalDate.parse(sprint.getString("from")), workEnd, today,
                        days.result().company());

                double hoursPerPoint = perPoint.result() instanceof Number n ? n.doubleValue() : 0;

                JsonArray items = new JsonArray();

                for (JsonObject row : logged.result())
                {
                    LocalDate last = LocalDate.parse(row.getString("lastActivity").substring(0, 10));

                    items.add(row
                            .put("flags", Workload.flags(row, today, ctx.rules(), elapsed, days.result().person()))
                            .put("noEstimate", Workload.noEstimate(row))
                            .put("remainingHours", Workload.remainingHours(row, hoursPerPoint))
                            .put("idleDays", Workload.idleDays(last, today, days.result().person())));
                }

                return (Object) new JsonObject()
                        .put("sprint", sprint.getString("key"))
                        .put("elapsedPct", elapsed)
                        .put("workingDaysLeft", Workload.count(today, workEnd, days.result().company()))
                        .put("items", items);
            });
        });
    }

    /**
     * {@code work.periodIssues {person, period}}: the person's issues of a sprint, month or release (the
     * prototype's {@code issuesIn}) with cycle time, whether they belong to the active sprint and whether
     * they went stale; {@code intervalHours} on an issue without time spent
     * ({@link WorkloadFormulas#withIntervalHours}).
     */
    private static Future<Object> periodIssues(CalcContext ctx, JsonObject params)
    {
        UUID person = WorkloadFormulas.uuid(params, "person");

        return WorkloadFormulas.period(ctx, params).compose(period -> ctx.calendar().compose(calendar ->
        {
            JsonObject active = calendar.activeSprint();

            String activeKey = active == null ? null : active.getString("key").substring(2);

            // intervalHours: Estimate → Logged falls back to the issue's work interval hours without worklogs
            Future<List<JsonObject>> rows = WorkloadFormulas.issuesIn(ctx, person, period, active)
                    .compose(r -> WorkloadFormulas.withIntervalHours(ctx, person, WorkloadFormulas.list(r)));

            Future<WorkloadFormulas.Days> days = WorkloadFormulas.days(ctx, person);

            return Future.all(rows, days).map(all ->
            {
                int elapsed = active == null ? 0 : Workload.sprintElapsedPct(LocalDate.parse(active.getString("from")),
                        LocalDate.parse(active.getString("end")), ctx.today(), days.result().company());

                JsonArray items = new JsonArray();

                for (JsonObject row : rows.result())
                {
                    boolean live = activeKey != null && activeKey.equals(row.getString("sprintKey"));

                    boolean done = "Done".equals(row.getString("status"));

                    Integer cycle = done ? SprintMetrics.cycleDays(WorkloadFormulas.date(row, "startedOn"),
                            WorkloadFormulas.date(row, "resolvedOn"), days.result().company()) : null;

                    boolean stale = live
                            ? Workload.flags(row, ctx.today(), ctx.rules(), elapsed, days.result().person()).stream()
                                    .anyMatch(f -> "Stale".equals(((JsonArray) f).getString(1)))
                            : row.getBoolean("wasStale", false);

                    items.add(row.copy().put("sprintName", calendar.sprintName(row.getString("sprintKey"))).put("cycle", cycle)
                            .put("live", live).put("wasStale", stale));
                }

                return (Object) new JsonObject().put("period", period.getString("key")).put("items", items);
            });
        }));
    }

    /**
     * {@code work.dailyLoad {person}}: {@link WorkViews#dailyLoad} of the active sprint; null with none.
     */
    private static Future<Object> dailyLoad(CalcContext ctx, JsonObject params)
    {
        UUID person = WorkloadFormulas.uuid(params, "person");

        return ctx.calendar().compose(calendar ->
        {
            JsonObject sprint = calendar.activeSprint();

            if (sprint == null)
            {
                return Future.succeededFuture(null);
            }

            LocalDate from = LocalDate.parse(sprint.getString("from"));

            LocalDate workEnd = LocalDate.parse(sprint.getString("end"));

            Future<WorkloadFormulas.Days> days = WorkloadFormulas.days(ctx, person);

            Future<JsonArray> logged = WorkSql.rows(ctx, """
                    SELECT work_date AS day, sum(hours) AS hours FROM worklogs_with_person
                    WHERE person_id = $1 AND work_date BETWEEN $2 AND $3 GROUP BY work_date""", Tuple.of(person, from, workEnd));

            Future<Object> live = ctx.get(WorkloadFormulas.LIVE_SPRINT, params);

            Future<WorkloadFormulas.IntervalDays> intervals = days.compose(d -> WorkloadFormulas.intervalHours(ctx, person, from, workEnd, d));

            return Future.all(days, logged, live, intervals).map(all ->
            {
                Map<String, Double> hours = new HashMap<>();

                for (JsonObject row : WorkloadFormulas.list(logged.result()))
                {
                    hours.put(row.getString("day"), Workload.orZero(Workload.number(row, "hours")));
                }

                WorkloadFormulas.addIntervalHours(hours, intervals.result().load());

                List<LocalDate> sprintDays = new ArrayList<>();

                for (LocalDate day = from; !day.isAfter(workEnd); day = day.plusDays(1))
                {
                    if (days.result().company().test(day))
                    {
                        sprintDays.add(day);
                    }
                }

                JsonObject profile = days.result().profile();

                Set<String> leave = new HashSet<>();

                profile.getJsonArray("leave").forEach(d -> leave.add(String.valueOf(d)));

                JsonObject metrics = (JsonObject) live.result();

                return (Object) new JsonObject()
                        .put("sprint", sprint.getString("key"))
                        .put("focus", ctx.rules().getDouble("focus", 6.0))
                        .put("days", WorkViews.dailyLoad(sprintDays, ctx.today(), hours, intervals.result().load(), metrics.getDouble("rem"),
                                metrics.getInteger("cap"), days.result().person(), leave, visitDays(profile.getJsonArray("visits")), ctx.rules()));
            });
        });
    }

    /**
     * {@code work.utilizationTrend {person}}: {@link WorkViews#utilizationTrend} over the last 8 sprints,
     * leaving out sprints that ended before the person joined.
     */
    private static Future<Object> utilizationTrend(CalcContext ctx, JsonObject params)
    {
        UUID person = WorkloadFormulas.uuid(params, "person");

        Future<PeriodCalendar> calendar = ctx.calendar();

        Future<WorkloadFormulas.Days> days = WorkloadFormulas.days(ctx, person);

        return Future.all(calendar, days).compose(all ->
        {
            String joined = days.result().profile().getString("joinedOn");

            JsonArray sprints = calendar.result().sprints();

            List<JsonObject> chosen = new ArrayList<>();

            for (int i = 0; i < Math.min(TREND_SPRINTS, sprints.size()); i++)
            {
                JsonObject sprint = sprints.getJsonObject(i);

                if (joined == null || !LocalDate.parse(sprint.getString("end")).isBefore(LocalDate.parse(joined)))
                {
                    chosen.add(0, sprint);
                }
            }

            List<Future<Object>> utils = new ArrayList<>();

            for (JsonObject sprint : chosen)
            {
                utils.add(ctx.get(WorkloadFormulas.UTILIZATION, params.copy().put("period", sprint.getString("key"))));
            }

            return Future.all(utils).map(done ->
            {
                JsonArray rows = new JsonArray();

                for (int i = 0; i < chosen.size(); i++)
                {
                    JsonObject sprint = chosen.get(i);

                    rows.add(new JsonObject()
                            .put("period", sprint.getString("key"))
                            .put("short", sprint.getString("short"))
                            .put("util", utils.get(i).result())
                            .put("live", sprint.getBoolean("live", false)));
                }

                return (Object) WorkViews.utilizationTrend(rows, ctx.rules());
            });
        });
    }

    /**
     * {@code work.sprintBreakdown {person, period}}: one row per sprint of the period (the sprint
     * itself, the sprints of a release, or those overlapping a month), newest first: issues, committed,
     * done, commitment, carried over, hours logged, utilization and the sprint's release.
     *
     * <p>For a release the rows add up to the person's issues of the release: {@code issues} counts only the
     * release's issues in each sprint, any other sprint holding them is listed too (a planned sprint first, with
     * {@code planned}), and the release's issues in no sprint make a last row {@code {short, noSprint: true, live,
     * issues}} with no period. Committed, done and the other figures stay the sprint's own.
     */
    private static Future<Object> sprintBreakdown(CalcContext ctx, JsonObject params)
    {
        Future<JsonObject> period = WorkloadFormulas.period(ctx, params);

        Future<PeriodCalendar> calendar = ctx.calendar();

        Future<JsonArray> releases = WorkSql.rows(ctx, RELEASE_SPRINTS);

        Future<Object> ofRelease = period.compose(p -> PeriodCalendar.RELEASE.equals(p.getString("kind"))
                ? ctx.get(PERIOD_ISSUES, params) : Future.succeededFuture(null));

        return Future.all(period, calendar, releases, ofRelease).compose(all ->
        {
            List<JsonObject> sprints = sprintsOf(period.result(), calendar.result().sprints(), releases.result());

            // a release: its issues by sprint key ("" for none), and every sprint holding them
            Map<String, Integer> bySprint = ofRelease.result() instanceof JsonObject r ? countBySprint(r.getJsonArray("items")) : null;

            if (bySprint != null)
            {
                sprints = releaseSprints(sprints, calendar.result(), bySprint.keySet());
            }

            List<JsonObject> listed = sprints;

            List<Future<Object>> metrics = new ArrayList<>();

            List<Future<Object>> utils = new ArrayList<>();

            List<Future<Object>> issues = new ArrayList<>();

            for (JsonObject sprint : sprints)
            {
                JsonObject p = params.copy().put("period", sprint.getString("key"));

                metrics.add(ctx.get(WorkloadFormulas.SPRINT_METRICS, p));

                utils.add(ctx.get(WorkloadFormulas.UTILIZATION, p));

                issues.add(ctx.get(PERIOD_ISSUES, p));
            }

            List<Future<Object>> everything = new ArrayList<>(metrics);

            everything.addAll(utils);

            everything.addAll(issues);

            return Future.all(everything).map(done ->
            {
                JsonArray rows = new JsonArray();

                for (int i = 0; i < listed.size(); i++)
                {
                    JsonObject sprint = listed.get(i);

                    JsonObject m = (JsonObject) metrics.get(i).result();

                    JsonArray list = ((JsonObject) issues.get(i).result()).getJsonArray("items");

                    double carriedPoints = 0;

                    for (Object item : list)
                    {
                        JsonObject issue = (JsonObject) item;

                        if (issue.getBoolean("carriedOver", false))
                        {
                            carriedPoints += Workload.orZero(Workload.number(issue, "storyPoints"));
                        }
                    }

                    JsonObject row = new JsonObject()
                            .put("period", sprint.getString("key"))
                            .put("short", sprint.getString("short"))
                            .put("from", sprint.getString("from"))
                            .put("end", sprint.getString("end"))
                            .put("live", sprint.getBoolean("live", false))
                            .put("release", releaseOf(sprint, releases.result()))
                            .put("issues", bySprint == null ? list.size()
                                    : bySprint.getOrDefault(sprint.getString("key").substring(2), 0))
                            .put("committed", m.getValue("com"))
                            .put("done", m.getValue("dsp"))
                            .put("commitment", m.getValue("commit"))
                            .put("unit", m.getString("unit", SprintMetrics.POINTS))
                            .put("carried", m.getJsonArray("carry").size())
                            .put("carriedPoints", carriedPoints)
                            .put("logged", m.getValue("logged"))
                            .put("util", utils.get(i).result());

                    // a sprint that has not started: its utilization is the planned load
                    if (sprint.getBoolean("planned", false))
                    {
                        row.put("planned", true);
                    }

                    rows.add(row);
                }

                // no period: the row only counts the release's issues in no sprint
                if (bySprint != null && bySprint.containsKey(""))
                {
                    rows.add(new JsonObject().put("short", "No sprint").put("noSprint", true).put("live", false)
                            .put("issues", bySprint.get("")));
                }

                return (Object) new JsonObject().put("period", period.result().getString("key")).put("sprints", rows);
            });
        });
    }

    /** Issues per sprint key, {@code ""} for those in no sprint. */
    static Map<String, Integer> countBySprint(JsonArray items)
    {
        Map<String, Integer> out = new HashMap<>();

        for (Object item : items)
        {
            String key = ((JsonObject) item).getString("sprintKey");

            out.merge(key == null ? "" : key, 1, Integer::sum);
        }

        return out;
    }

    /**
     * The rows of a release's breakdown: its sprints ({@code listed}) and every other sprint of the calendar that holds
     * its issues ({@code holding}, stored keys), in the order of the sprint dropdown: planned sprints first, then the
     * dated ones newest first. A key the calendar does not know is left out of the rows (its issues still count in the
     * release's total).
     */
    static List<JsonObject> releaseSprints(List<JsonObject> listed, PeriodCalendar calendar, Set<String> holding)
    {
        Set<String> keys = new HashSet<>();

        listed.forEach(s -> keys.add(s.getString("key")));

        holding.forEach(k -> keys.add("s:" + k));

        List<JsonObject> out = new ArrayList<>();

        for (Object item : calendar.allSprints())
        {
            JsonObject sprint = (JsonObject) item;

            if (keys.contains(sprint.getString("key")))
            {
                out.add(sprint);
            }
        }

        return out;
    }

    /**
     * {@code work.releaseCard {person, period}} for a release: its name, dates and status, working days
     * left until the release date, its sprints, the person's and the team's story points done and the
     * person's share; null for any other period.
     */
    private static Future<Object> releaseCard(CalcContext ctx, JsonObject params)
    {
        UUID person = WorkloadFormulas.uuid(params, "person");

        return WorkloadFormulas.period(ctx, params).compose(period ->
        {
            if (!PeriodCalendar.RELEASE.equals(period.getString("kind")))
            {
                return Future.succeededFuture(null);
            }

            String key = period.getString("key").substring(2);

            Future<JsonObject> release = WorkSql.row(ctx, """
                    SELECT key, name, starts_on AS "from", ends_on AS "to", release_date AS "releaseDate", status,
                           to_json(sprint_keys) AS "sprintKeys"
                    FROM release_windows WHERE key = $1 AND starts_on IS NOT NULL AND ends_on IS NOT NULL
                    ORDER BY (source = 'jira') DESC, archived, external_id LIMIT 1""", Tuple.of(key));

            Future<JsonArray> team = WorkSql.rows(ctx, """
                    SELECT t.id FROM people t JOIN people p ON p.id = $1
                    WHERE t.department IS NOT DISTINCT FROM p.department ORDER BY t.name, t.id""", Tuple.of(person));

            Future<PeriodCalendar> calendar = ctx.calendar();

            Future<WorkloadFormulas.Days> days = WorkloadFormulas.days(ctx, null);

            return Future.all(release, team, calendar, days).compose(all ->
            {
                List<Future<Object>> metrics = new ArrayList<>();

                for (JsonObject member : WorkloadFormulas.list(team.result()))
                {
                    metrics.add(ctx.get(WorkloadFormulas.SPRINT_METRICS, new JsonObject().put("person", member.getString("id"))
                            .put("period", period.getString("key"))));
                }

                return Future.all(metrics).map(done ->
                {
                    double teamDone = 0;

                    double mine = 0;

                    List<JsonObject> members = WorkloadFormulas.list(team.result());

                    for (int i = 0; i < members.size(); i++)
                    {
                        double points = Workload.orZero(Workload.number((JsonObject) metrics.get(i).result(), "dsp"));

                        teamDone += points;

                        if (person.toString().equals(members.get(i).getString("id")))
                        {
                            mine = points;
                        }
                    }

                    JsonObject r = release.result();

                    JsonArray sprints = new JsonArray();

                    JsonArray names = new JsonArray();

                    for (JsonObject sprint : sprintsOf(period, calendar.result().sprints(),
                            new JsonArray().add(new JsonObject().put("key", r.getString("key")).put("sprints", r.getValue("sprintKeys")))))
                    {
                        sprints.add(sprint.getString("key"));

                        names.add(new JsonObject().put("key", sprint.getString("key")).put("name", sprint.getString("short")));
                    }

                    boolean released = "Released".equals(r.getString("status"));

                    LocalDate releaseDate = r.getString("releaseDate") == null ? LocalDate.parse(r.getString("to"))
                            : LocalDate.parse(r.getString("releaseDate"));

                    r.remove("sprintKeys");

                    return (Object) r.copy()
                            .put("workingDaysLeft", released ? 0 : Workload.count(ctx.today(), releaseDate, days.result().company()))
                            // not marked released in Jira, and its window is over (work V397 dates it from its sprints)
                            .put("ended", !released && LocalDate.parse(r.getString("to")).isBefore(ctx.today()))
                            .put("sprints", new JsonArray(sprints.getList().reversed()))
                            .put("sprintNames", new JsonArray(names.getList().reversed()))
                            .put("personDone", mine)
                            .put("teamDone", teamDone)
                            .put("share", WorkViews.releaseShare(mine, teamDone));
                });
            });
        });
    }

    /**
     * {@code work.liveAlert {person}}: {@link WorkViews#alert} for the active sprint, with the person's
     * upcoming leave and the biggest To Do issue; null when no alert applies or no sprint is active.
     */
    private static Future<Object> liveAlert(CalcContext ctx, JsonObject params)
    {
        UUID person = WorkloadFormulas.uuid(params, "person");

        Future<Object> live = ctx.get(WorkloadFormulas.LIVE_SPRINT, params);

        Future<Object> issues = ctx.get(LIVE_ISSUES, params);

        Future<Object> onboarding = ctx.get(ONBOARDING, params);

        Future<WorkloadFormulas.Days> days = WorkloadFormulas.days(ctx, person);

        return Future.all(live, issues, onboarding, days).map(all ->
        {
            if (!(live.result() instanceof JsonObject metrics))
            {
                return null;
            }

            List<String> leave = new ArrayList<>();

            for (Object day : days.result().profile().getJsonArray("leave"))
            {
                if (!LocalDate.parse(String.valueOf(day)).isBefore(ctx.today()))
                {
                    leave.add(String.valueOf(day));
                }
            }

            leave.sort(null);

            JsonObject biggest = WorkloadFormulas.list(((JsonObject) issues.result()).getJsonArray("items")).stream()
                    .filter(issue -> "To Do".equals(issue.getString("status")))
                    .max(Comparator.comparingDouble(issue -> issue.getDouble("remainingHours")))
                    .map(issue -> new JsonObject()
                            .put("key", issue.getString("key"))
                            .put("storyPoints", issue.getValue("storyPoints"))
                            .put("remainingHours", issue.getValue("remainingHours")))
                    .orElse(null);

            JsonObject plan = onboarding.result() instanceof JsonObject o ? o : null;

            return WorkViews.alert(metrics, plan, leave, biggest, ctx.rules());
        });
    }

    /**
     * {@code work.onboarding {person}}: Track 3's onboarding plan of the person, or null.
     */
    private static Future<Object> onboarding(CalcContext ctx, JsonObject params)
    {
        return ctx.optional("people.onboarding", params).map(plan -> plan instanceof JsonObject o ? o : null);
    }

    /**
     * {@code work.heatmapRow {person}}: {@link TeamViews#heatmapRow} over the person's daily load, with the
     * live utilization ("Now", none while onboarding); null without an active sprint. Each past cell carries its
     * {@code breakdown} ({@link TeamViews#withDayBreakdown}: the parts of the % and the issues behind them), and the
     * row its {@code forecast} ({@link TeamViews#forecast}: remaining ÷ capacity left and the open issues), which the
     * cells from today onward show; no forecast while onboarding.
     */
    private static Future<Object> heatmapRow(CalcContext ctx, JsonObject params)
    {
        UUID person = WorkloadFormulas.uuid(params, "person");

        Future<Object> load = ctx.get(DAILY_LOAD, params);

        Future<Object> live = ctx.get(WorkloadFormulas.LIVE_SPRINT, params);

        Future<Object> onboarding = ctx.get(ONBOARDING, params);

        Future<Object> issues = ctx.get(LIVE_ISSUES, params);

        Future<JsonObject> joined = WorkSql.row(ctx, "SELECT joined_on AS \"joinedOn\" FROM people WHERE id = $1", Tuple.of(person));

        Future<WorkloadFormulas.Days> days = WorkloadFormulas.days(ctx, person);

        Future<PeriodCalendar> calendar = ctx.calendar();

        // the issues behind each past day of the active sprint
        Future<JsonObject> dayIssues = Future.all(calendar, days).compose(all ->
        {
            JsonObject sprint = calendar.result().activeSprint();

            if (sprint == null)
            {
                return Future.succeededFuture(new JsonObject());
            }

            LocalDate from = LocalDate.parse(sprint.getString("from"));

            LocalDate end = LocalDate.parse(sprint.getString("end"));

            LocalDate lastPast = ctx.today().minusDays(1).isBefore(end) ? ctx.today().minusDays(1) : end;

            return lastPast.isBefore(from) ? Future.succeededFuture(new JsonObject())
                    : WorkloadFormulas.dayIssues(ctx, person, from, lastPast, days.result());
        });

        return Future.all(List.of(load, live, onboarding, joined, issues, dayIssues)).map(all ->
        {
            if (!(load.result() instanceof JsonObject daily) || daily.getJsonArray("days") == null)
            {
                return null;
            }

            boolean onPlan = onboarding.result() instanceof JsonObject plan && !plan.getBoolean("notApplicable", false);

            Integer util = live.result() instanceof JsonObject metrics && metrics.getValue("util") instanceof Number n
                    ? (Integer) (int) Math.round(n.doubleValue())
                    : null;

            String joinedOn = joined.result() == null ? null : joined.result().getString("joinedOn");

            JsonArray cells = TeamViews.withDayBreakdown(
                    TeamViews.heatmapRow(daily.getJsonArray("days"), joinedOn, onPlan, util, ctx.rules()),
                    daily.getJsonArray("days"), dayIssues.result(), ctx.rules());

            JsonObject forecast = null;

            JsonObject sprint = calendar.result().activeSprint();

            if (!onPlan && sprint != null && live.result() instanceof JsonObject metrics)
            {
                JsonArray items = issues.result() instanceof JsonObject list ? list.getJsonArray("items", new JsonArray()) : new JsonArray();

                forecast = TeamViews.forecast(metrics, items,
                        excludedDays(ctx.today(), LocalDate.parse(sprint.getString("end")), days.result()), ctx.rules());
            }

            return (Object) new JsonObject()
                    .put("cells", cells)
                    .put("now", onPlan ? null : util)
                    .put("onboarding", onPlan)
                    .put("forecast", forecast);
        });
    }

    /**
     * The company working days from {@code from} to {@code to} the person does not work, {@code [{date, reason}]}
     * with reason {@link WorkingDays#LEAVE}, {@link WorkingDays#VISIT} or another {@link WorkingDays#status}: the days
     * the live capacity leaves out.
     */
    static JsonArray excludedDays(LocalDate from, LocalDate to, WorkloadFormulas.Days days)
    {
        JsonArray out = new JsonArray();

        for (LocalDate day = from; !day.isAfter(to); day = day.plusDays(1))
        {
            if (days.company().test(day) && !days.person().test(day))
            {
                out.add(new JsonObject()
                        .put("date", day.toString())
                        .put("reason", WorkingDays.status(day, days.holidays(), days.profile())));
            }
        }

        return out;
    }

    // ------------------------------------------------------------------ helpers

    /**
     * The releases with their sprints, as {@link #sprintsOf} and {@link #releaseOf} read them: {@code {key, sprints}},
     * {@code sprints} the release's sprint keys of the view {@code release_windows} (work V397), the sprints holding
     * its issues inside its window, or every sprint inside a release Jira or the seed dates.
     */
    static final String RELEASE_SPRINTS = """
            SELECT key, to_json(sprint_keys) AS sprints FROM release_windows
            WHERE NOT archived AND starts_on IS NOT NULL AND ends_on IS NOT NULL ORDER BY starts_on, key""";

    /**
     * The sprints of a period, newest first: the sprint itself, the sprints of a release ({@link #RELEASE_SPRINTS}),
     * or the sprints overlapping a month.
     */
    static List<JsonObject> sprintsOf(JsonObject period, JsonArray sprints, JsonArray releases)
    {
        String kind = period.getString("kind");

        List<JsonObject> out = new ArrayList<>();

        for (Object item : sprints)
        {
            JsonObject sprint = (JsonObject) item;

            if (PeriodCalendar.SPRINT.equals(kind))
            {
                if (sprint.getString("key").equals(period.getString("key")))
                {
                    out.add(sprint);
                }
            }
            else if (PeriodCalendar.RELEASE.equals(kind))
            {
                if (sprintsOf(period.getString("key").substring(2), releases).contains(sprint.getString("key").substring(2)))
                {
                    out.add(sprint);
                }
            }
            else if (!LocalDate.parse(sprint.getString("from")).isAfter(LocalDate.parse(period.getString("to")))
                    && !LocalDate.parse(sprint.getString("to")).isBefore(LocalDate.parse(period.getString("from"))))
            {
                out.add(sprint);
            }
        }

        out.sort(Comparator.comparing((JsonObject s) -> s.getString("from")).reversed());

        return out;
    }

    /**
     * The release a sprint belongs to: the latest whose sprints ({@link #RELEASE_SPRINTS}) hold it, else null.
     */
    private static String releaseOf(JsonObject sprint, JsonArray releases)
    {
        String key = sprint.getString("key").substring(2);

        String found = null;

        for (Object item : releases)
        {
            JsonObject release = (JsonObject) item;

            // the latest release the sprint worked on (releases come oldest first)
            if (release.getValue("sprints") instanceof JsonArray keys && keys.contains(key))
            {
                found = release.getString("key");
            }
        }

        return found;
    }

    /** The sprint keys of release {@code key} in {@code releases} ({@link #RELEASE_SPRINTS}), empty when unknown. */
    private static List<Object> sprintsOf(String key, JsonArray releases)
    {
        for (Object item : releases)
        {
            JsonObject release = (JsonObject) item;

            if (key.equals(release.getString("key")) && release.getValue("sprints") instanceof JsonArray keys)
            {
                return keys.getList();
            }
        }

        return List.of();
    }

    private static Set<String> visitDays(JsonArray visits)
    {
        Set<String> out = new HashSet<>();

        for (Object item : visits)
        {
            JsonObject visit = (JsonObject) item;

            for (LocalDate day = LocalDate.parse(visit.getString("from")); !day.isAfter(LocalDate.parse(visit.getString("to")));
                 day = day.plusDays(1))
            {
                out.add(day.toString());
            }
        }

        return out;
    }
}
