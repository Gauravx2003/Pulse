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

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;

/**
 * Workload formulas of {@code calc/work} (task 8.1): the data loaders around {@link Workload},
 * {@link PeriodWork}, {@link SprintMetrics} and {@link BugStats}. They read the Track 2 tables (V200),
 * the holidays and the person's joining date, and two optional Track 3 ports for the working-day
 * calendar; until Track 3 registers them they read as "no leave" and "no visits":
 * <ul>
 *   <li>{@code people.leaveDays {person}}: leave and absence dates, {@code ["2026-09-30", ...]};</li>
 *   <li>{@code people.visitDays {person}}: customer visits, {@code [{from, to, hours?}]}, where
 *       {@code hours} is the on-site time per day when a visit report exists.</li>
 * </ul>
 *
 * <p>Last activity of an issue is the latest transition, worklog, comment, commit or PR event by its
 * assignee, never a bot or planning event (spec work/work-items). An issue nobody has worked on yet is
 * idle since it was created or assigned; without those events, since work started, else since the first
 * day of its sprint.
 */
public final class WorkloadFormulas implements FormulaModule
{

    /**
     * Issues or their activity changed (ingest of Jira and GitHub, task 5.4).
     */
    public static final String ISSUES = "work.issues";

    /**
     * Worklogs or commit days changed.
     */
    public static final String WORKLOGS = "work.worklogs";

    /**
     * Bugs or support tickets changed.
     */
    public static final String BUGS = "work.bugs";

    public static final String LIVE_SPRINT = "work.liveSprint";

    public static final String ISSUE = "work.issue";

    /**
     * Every open issue of a person, in any sprint or none (change jira-open-issue-flags decision 3).
     */
    public static final String OPEN_ISSUES = "work.openIssues";

    public static final String PERIOD_WORK = "work.periodWork";

    public static final String SPRINT_METRICS = "work.sprintMetrics";

    /**
     * The culture inputs of a sprint that are never frozen: {@code {cycles, doneBugs, period}}.
     */
    public static final String SPRINT_CULTURE_FACTS = "work.sprintCultureFacts";

    public static final String UTILIZATION = "work.utilization";

    /**
     * The planned load of a sprint that has not started (change jira-future-sprints): {@code {person, period}}.
     */
    public static final String PLANNED_LOAD = "work.plannedLoad";

    public static final String BUG_STATS = "work.bugStats";

    /**
     * A person's support tickets, newest first, with hours that fall back to the work intervals when the tool
     * logged none (change bugs-support-live-redesign decision 4): {@code {person}}.
     */
    public static final String SUPPORT_TICKETS = "work.supportTickets";

    /**
     * The Quality pillar from bugs ({@link QualityPillar}, change bugs-support-live-redesign decision 7):
     * {@code {person, period (quarter)}}; null when the person's team has no synced bug reported in the quarter.
     */
    public static final String QUALITY_PILLAR = "work.qualityPillar";

    /**
     * The Bugs &amp; support period table (task 12.2): {@code {people, period}}.
     */
    public static final String BUG_HISTORY = "work.bugHistory";

    /**
     * Rows of the period table: the chosen sprint or month and the ones before it.
     */
    public static final int BUG_HISTORY_PERIODS = 6;

    public static final String HOURS_PER_POINT = "work.hoursPerPoint";

    /**
     * Closed sprints the hours-per-point calibration looks back over (reference section 12).
     */
    public static final int CALIBRATION_SPRINTS = 3;

    /**
     * Event kinds that count as the assignee's activity (spec work/work-items); bots never count.
     */
    public static final Set<String> COUNTED_ACTIVITY = Set.of("transition", "worklog", "comment", "commit", "pull_request");

    /**
     * The assignee's latest pull request activity on issue {@code i} (a timestamp, null for none): the times a PR they
     * authored was opened or merged, and the comments and replies they wrote on it (TFS keeps no PR "last updated"
     * time; Pulse's own row times only say when a sync touched it). A PR is the issue's when its work item is the
     * issue's key or its title names the key anywhere, a spaced key ("ABC - 123") too. Drafts and abandoned PRs
     * count: they are work on the issue all the same. Only PRs a connector synced count (not seed rows, and
     * {@code synced_at} set): the demo seed's PRs keep the seeded figures, and the reference prototype they are
     * checked against, as they were.
     */
    static final String PR_ACTIVITY = """
            (SELECT max(a.at) FROM pull_requests_with_people p
             CROSS JOIN LATERAL (SELECT p.opened_at AS at
                                 UNION ALL SELECT p.merged_at
                                 UNION ALL SELECT c.commented_at FROM pr_comments_with_people c
                                           WHERE c.pull_request_id = p.id AND c.author_id = p.author_id) a
             WHERE p.author_id = i.assignee_id AND p.source <> 'seed' AND p.synced_at IS NOT NULL
               AND (upper(p.work_item_key) = upper(i.key)
                    -- the key's number in the title first: a cheap test that spares the pattern most titles
                    OR (strpos(p.title, split_part(i.key, '-', 2)) > 0
                        AND EXISTS (SELECT 1 FROM regexp_matches(p.title, '\\y([A-Z][A-Z0-9]+)[ \\t]*-[ \\t]*([0-9]+)\\y', 'g') m
                                    WHERE upper(m[1] || '-' || m[2]) = upper(i.key)))))""";

    /**
     * The latest counted activity ({@code $1} kinds, by anyone but a bot) on the child issues of Epic {@code i} (a
     * timestamp, null for none or when {@code i} is no Epic). Pulse keeps no parent column: an Epic's children are
     * read from its own {@code Epic Child} events, where Jira records an added child as the new value and a removed
     * one as the old value, so a child counts while its latest such event on the Epic adds it. Children are matched
     * by key within the Epic's source.
     */
    static final String EPIC_CHILD_ACTIVITY = """
            CASE WHEN lower(i.issue_type) = 'epic' THEN
                (SELECT max(ce.occurred_at)
                 FROM (SELECT DISTINCT ON (m.child) m.child, m.added
                       FROM issue_events ee
                       CROSS JOIN LATERAL (SELECT coalesce(nullif(ee.to_value, ''), ee.from_value) AS child,
                                                  coalesce(ee.to_value, '') <> '' AS added) m
                       WHERE ee.issue_id = i.id AND ee.field = 'Epic Child' AND m.child IS NOT NULL
                       ORDER BY m.child, ee.occurred_at DESC) k
                 JOIN issues c ON c.key = k.child AND c.source = i.source
                 JOIN issue_events_with_actor ce ON ce.issue_id = c.id
                 WHERE k.added AND NOT ce.is_bot AND ce.kind = ANY($1::text[]))
            END""";

    /**
     * One issue row with its sprint, release and last activity. Issues are read through the view
     * {@code issues_with_assignee} (V290): seed rows keep their stored assignee, live rows take the person
     * linked to their tool account, or none while it is unmatched; activity comes from
     * {@code issue_events_with_actor} (V292), whose live authors are matched the same way. No formula changes
     * with them. Each row carries its {@code source} (seed, jira) and the tool link {@code htmlUrl} (null for
     * seed rows).
     *
     * <p>{@code lastActivity} is the assignee's latest counted event on the issue or, when later, their latest
     * {@linkplain #PR_ACTIVITY pull request activity} for it; without either, the issue's creation or (re)assignment,
     * else its start. An Epic's also takes the latest {@linkplain #EPIC_CHILD_ACTIVITY counted activity on its child
     * issues}, so it shows when work inside the Epic last moved. Stale and the idle days read it.
     */
    static final String ISSUE_ROW = """
            SELECT i.id, i.key, i.summary, i.status, i.issue_type AS "issueType", i.assignee_id AS "assigneeId",
                   i.story_points AS "storyPoints", i.estimate_hours AS "estimateHours", i.spent_hours AS "spentHours",
                   i.remaining_hours AS "remainingHours", i.due_on AS "dueOn", i.started_on AS "startedOn",
                   i.resolved_on AS "resolvedOn", i.carried_over AS "carriedOver", i.was_stale AS "wasStale",
                   i.reopened, s.key AS "sprintKey", s.work_ends_on AS "sprintWorkEnd", r.key AS "releaseKey",
                   i.source, i.html_url AS "htmlUrl", i.waiting, i.status_name AS "statusName",
                   to_char(coalesce(
                       greatest(
                           (SELECT max(e.occurred_at) FROM issue_events_with_actor e
                            WHERE e.issue_id = i.id AND e.actor_id = i.assignee_id AND NOT e.is_bot
                              AND e.kind = ANY($1::text[])),
                           """ + PR_ACTIVITY + ",\n" + EPIC_CHILD_ACTIVITY + """
                       ) AT TIME ZONE 'Asia/Kolkata',
                       (SELECT max(e.occurred_at) FROM issue_events_with_actor e
                        WHERE e.issue_id = i.id AND e.kind IN ('created', 'assignee_change')) AT TIME ZONE 'Asia/Kolkata',
                       coalesce(i.started_on, s.starts_on, i.created_at::date)::timestamp),
                       'YYYY-MM-DD"T"HH24:MI') AS "lastActivity"
            FROM issues_with_assignee i
            LEFT JOIN sprints s ON s.id = i.sprint_id
            LEFT JOIN releases r ON r.id = i.release_id
            """;

    @Override
    public String id()
    {
        return "work";
    }

    @Override
    public List<Formula> formulas()
    {
        Set<String> calendar = calendarTopics();

        Set<String> work = workTopics();

        return List.of(
                Formula.of(HOURS_PER_POINT, Set.of("person"), Set.of(ISSUES, CalcService.SPRINTS), safe(WorkloadFormulas::hoursPerPoint)),
                Formula.of(LIVE_SPRINT, Set.of("person"), work, safe(WorkloadFormulas::liveSprint)),
                Formula.of(PLANNED_LOAD, Set.of("person", "period"), work, safe(WorkloadFormulas::plannedLoad)),
                Formula.of(ISSUE, Set.of("issue"), work, safe(WorkloadFormulas::issue)),
                Formula.of(OPEN_ISSUES, Set.of("person"), work, safe(WorkloadFormulas::openIssues)),
                new Formula(PERIOD_WORK, Set.of("person", "period"), work,
                        Set.of(PeriodCalendar.SPRINT), safe(WorkloadFormulas::periodWork)),
                new Formula(SPRINT_METRICS, Set.of("person", "period"), work,
                        Set.of(PeriodCalendar.SPRINT), safe(WorkloadFormulas::sprintMetrics)),
                Formula.of(SPRINT_CULTURE_FACTS, Set.of("person", "period"), work, safe(WorkloadFormulas::sprintCultureFacts)),
                new Formula(UTILIZATION, Set.of("person", "period"), work,
                        Set.of(PeriodCalendar.SPRINT), safe(WorkloadFormulas::utilization)),
                Formula.of(SUPPORT_TICKETS, Set.of("person"), union(work, Set.of(BUGS)), safe(WorkloadFormulas::supportTickets)),
                Formula.of(BUG_STATS, Set.of("person", "period"), union(work, Set.of(BUGS)), safe(WorkloadFormulas::bugStats)),
                Formula.of(BUG_HISTORY, Set.of("people", "period"), union(work, Set.of(BUGS)), safe(WorkloadFormulas::bugHistory)),
                Formula.of(QUALITY_PILLAR, Set.of("person", "period"), union(work, Set.of(BUGS)), safe(WorkloadFormulas::qualityPillar)));
    }

    /** The topics of the working-day calendar: people, sprints, holidays, leave and visits. */
    static Set<String> calendarTopics()
    {
        return Set.of(CalcService.PEOPLE, CalcService.SPRINTS, WorkFormulas.HOLIDAYS, CalcService.importTopic("holidays"),
                CalcService.importTopic("attendance"), CalcService.importTopic("visits"));
    }

    /**
     * The topics of {@code work.issue}, {@code work.liveSprint} and {@code work.openIssues}: the calendar, issues,
     * worklogs and pull requests (a PR resets an issue's last activity). A sync or a calendar change refreshes
     * everything that reads them.
     */
    static Set<String> workTopics()
    {
        return union(calendarTopics(), Set.of(ISSUES, WORKLOGS, PrFormulas.PULL_REQUESTS));
    }

    /**
     * Turns a bad parameter thrown while reading {@code params} into a failed future (answered as 400).
     */
    static Formula.Compute safe(Formula.Compute compute)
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

    // ------------------------------------------------------------------ formulas

    /**
     * {@code work.hoursPerPoint {person}}: hours spent per story point over the person's done issues of
     * the last 3 closed sprints, or null without any (remaining hours then fall back to 0).
     */
    private static Future<Object> hoursPerPoint(CalcContext ctx, JsonObject params)
    {
        UUID person = uuid(params, "person");

        return WorkSql.row(ctx, """
                SELECT sum(i.spent_hours) AS spent, sum(i.story_points) AS points
                FROM issues_with_assignee i JOIN sprints s ON s.id = i.sprint_id
                WHERE i.assignee_id = $1 AND i.status = 'Done' AND i.story_points > 0
                  AND s.id IN (SELECT id FROM sprints WHERE ends_on < $2 ORDER BY ends_on DESC LIMIT $3)""",
                        Tuple.of(person, ctx.today(), CALIBRATION_SPRINTS))
                .map(row ->
                {
                    Double points = row == null ? null : Workload.number(row, "points");

                    return points == null || points == 0 ? null : Workload.orZero(Workload.number(row, "spent")) / points;
                });
    }

    /**
     * {@code work.liveSprint {person}}: {@link Workload#live} for the active sprint, with the sprint key,
     * the % of the sprint elapsed, the hours per point used, the focus hours and the stale threshold
     * ({@code staleAfter}, working days) in force; null when no sprint is active.
     */
    private static Future<Object> liveSprint(CalcContext ctx, JsonObject params)
    {
        UUID person = uuid(params, "person");

        return ctx.calendar().compose(calendar ->
        {
            JsonObject sprint = calendar.activeSprint();

            if (sprint == null)
            {
                return Future.succeededFuture(null);
            }

            String sprintKey = sprint.getString("key").substring(2);

            Future<Days> days = days(ctx, person);

            // the rows of the issue lists (logged and Dev-window hours), so remaining work matches on every screen
            Future<List<JsonObject>> issues = WorkSql.rows(ctx, ISSUE_ROW + " WHERE i.assignee_id = $2 AND s.key = $3 ORDER BY i.key",
                    Tuple.of(activityKinds(), person, sprintKey)).compose(r -> withIntervalHours(ctx, person, list(r)))
                    .compose(r -> PhaseDwell.withPhase(ctx, r));

            Future<Object> perPoint = ctx.get(HOURS_PER_POINT, params);

            return Future.all(days, issues, perPoint).map(all ->
            {
                LocalDate start = LocalDate.parse(sprint.getString("from"));

                LocalDate workEnd = LocalDate.parse(sprint.getString("end"));

                int elapsed = Workload.sprintElapsedPct(start, workEnd, ctx.today(), days.result().company());

                double hoursPerPoint = perPoint.result() instanceof Number n ? n.doubleValue() : 0;

                return (Object) Workload.live(issues.result(), ctx.today(), workEnd, ctx.rules(), elapsed,
                                days.result().person(), hoursPerPoint)
                        .put("openIssues", Workload.openIssues(issues.result(), hoursPerPoint))
                        .put("staleFlags", staleFlags(issues.result(), ctx, elapsed, days.result()))
                        .put("sprint", sprint.getString("key"))
                        .put("sprintName", sprint.getString("short"))
                        .put("elapsedPct", elapsed)
                        .put("hoursPerPoint", hoursPerPoint)
                        .put("focus", ctx.rules().getDouble("focus", 6.0))
                        .put("staleAfter", ctx.rules().getInteger("staleDays", 2));
            });
        });
    }

    /**
     * {@code work.plannedLoad {person, period}}: {@link Workload#planned} of the person's issues in a sprint that has
     * not started ({@link PeriodCalendar#isPlanned}), over the sprint's window (the default two-week window when it has
     * no dates), plus {@code period}, {@code hoursPerPoint} and {@code focus}; null for any other period.
     */
    private static Future<Object> plannedLoad(CalcContext ctx, JsonObject params)
    {
        UUID person = uuid(params, "person");

        return period(ctx, params).compose(period ->
        {
            if (!PeriodCalendar.isPlanned(period))
            {
                return Future.succeededFuture(null);
            }

            Future<Days> days = days(ctx, person);

            // an issue without a Jira estimate counts the planned hours of its Dev window
            Future<List<JsonObject>> issues = WorkSql.rows(ctx, ISSUE_ROW + " WHERE i.assignee_id = $2 AND s.key = $3 ORDER BY i.key",
                    Tuple.of(activityKinds(), person, period.getString("key").substring(2))).compose(r -> withIntervalHours(ctx, person, list(r)));

            Future<Object> perPoint = ctx.get(HOURS_PER_POINT, new JsonObject().put("person", person.toString()));

            return Future.all(days, issues, perPoint).map(all ->
            {
                double hoursPerPoint = perPoint.result() instanceof Number n ? n.doubleValue() : 0;

                return (Object) Workload.planned(issues.result(), LocalDate.parse(period.getString("from")),
                                LocalDate.parse(period.getString("end")), ctx.rules(), days.result().person(), hoursPerPoint)
                        .put("period", period.getString("key"))
                        .put("hoursPerPoint", hoursPerPoint)
                        .put("focus", ctx.rules().getDouble("focus", 6.0));
            });
        });
    }

    /**
     * The reasons each issue of {@code stale} is on it, {@code {key: ["Overdue", "Stale", "Not started"]}} (a subset, in
     * that order), so the Action center can say why the issues need attention.
     */
    private static JsonObject staleFlags(List<JsonObject> issues, CalcContext ctx, int elapsed, Days days)
    {
        JsonObject out = new JsonObject();

        for (JsonObject issue : issues)
        {
            JsonArray reasons = new JsonArray();

            Workload.flags(issue, ctx.today(), ctx.rules(), elapsed, days.person()).forEach(f ->
            {
                String label = ((JsonArray) f).getString(1);

                if ("Overdue".equals(label) || "Stale".equals(label) || "Not started".equals(label))
                {
                    reasons.add(label);
                }
            });

            if (!reasons.isEmpty())
            {
                out.put(issue.getString("key"), reasons);
            }
        }

        return out;
    }

    /**
     * {@code work.openIssues {person}}: every issue of the person that is not Done, in any sprint or none
     * (change jira-open-issue-flags decision 3), as {@code {issues, counts, activityDays, staleAfter}}. Each
     * issue is an {@link #ISSUE_ROW} row with {@code lastActivity} (the assignee's), {@code lastAnyActivity}
     * (the latest event by anyone but a bot), {@code remainingHours}, {@code noEstimate}, {@code idleDays} (as the
     * live list) and {@link Workload#openIssue}'s {@code flags}, {@code dormant} and {@code idle}; {@code counts}
     * is {@link Workload#openIssueCounts}.
     */
    private static Future<Object> openIssues(CalcContext ctx, JsonObject params)
    {
        UUID person = uuid(params, "person");

        Future<Days> days = days(ctx, person);

        Future<JsonArray> rows = WorkSql.rows(ctx, """
                SELECT o.*, to_char(greatest(
                           (SELECT max(e.occurred_at) FROM issue_events_with_actor e
                            WHERE e.issue_id = o.id AND NOT e.is_bot) AT TIME ZONE 'Asia/Kolkata',
                           o."lastActivity"::timestamp),
                           'YYYY-MM-DD"T"HH24:MI') AS "lastAnyActivity"
                FROM (""" + ISSUE_ROW + " WHERE i.assignee_id = $2 AND i.status <> 'Done') o ORDER BY o.key",
                Tuple.of(activityKinds(), person));

        Future<Object> perPoint = ctx.get(HOURS_PER_POINT, params);

        Future<List<JsonObject>> logged = rows.compose(r -> withIntervalHours(ctx, person, list(r)))
                .compose(r -> PhaseDwell.withPhase(ctx, r));

        return Future.all(days, logged, perPoint).map(all ->
        {
            double hoursPerPoint = perPoint.result() instanceof Number n ? n.doubleValue() : 0;

            List<JsonObject> issues = new ArrayList<>();

            for (JsonObject row : logged.result())
            {
                JsonObject issue = Workload.openIssue(row, ctx.today(), ctx.rules(), days.result().person());

                issues.add(issue
                        .put("remainingHours", Workload.remainingHours(row, hoursPerPoint))
                        .put("noEstimate", Workload.noEstimate(row))
                        .put("idleDays", issue.getValue("idle")));
            }

            return (Object) new JsonObject()
                    .put("issues", new JsonArray(new ArrayList<>(issues)))
                    .put("counts", Workload.openIssueCounts(issues))
                    .put("activityDays", ctx.rules().getInteger("activityDays", 30))
                    .put("staleAfter", ctx.rules().getInteger("staleDays", 2));
        });
    }

    /**
     * {@code work.issue {issue}}: one issue's signals for Work items and the issue drawer:
     * {@code {key, flags, noEstimate, checks, remainingHours, loggedHours, plannedHours, lastActivity, idle, phase}}
     * ({@code phase}: {@link PhaseDwell#withPhase}):
     * {@code loggedHours} is the time spent, or the issue's work interval hours when Jira tracks none
     * ({@link Workload#loggedHours}); {@code plannedHours}, without an original estimate, the working hours from
     * Start Time (Dev) to End Time (Dev) ({@link #plannedHoursByIssue}), else null;
     * null when it does not exist.
     */
    private static Future<Object> issue(CalcContext ctx, JsonObject params)
    {
        UUID id = uuid(params, "issue");

        return WorkSql.row(ctx, ISSUE_ROW + " WHERE i.id = $2", Tuple.of(activityKinds(), id))
                .compose(row ->
                {
                    if (row == null)
                    {
                        return Future.succeededFuture(null);
                    }

                    UUID assignee = row.getString("assigneeId") == null ? null : UUID.fromString(row.getString("assigneeId"));

                    Future<Days> days = days(ctx, assignee);

                    Future<PeriodCalendar> calendar = ctx.calendar();

                    Future<Object> perPoint = assignee == null ? Future.succeededFuture(null)
                            : ctx.get(HOURS_PER_POINT, new JsonObject().put("person", assignee.toString()));

                    Future<List<JsonObject>> logged = withIntervalHours(ctx, assignee, List.of(row))
                            .compose(r -> PhaseDwell.withPhase(ctx, r));

                    return Future.all(days, calendar, perPoint, logged).map(all ->
                    {
                        JsonObject issue = logged.result().get(0);

                        int elapsed = elapsedOf(calendar.result(), row, ctx.today(), days.result().company());

                        double hoursPerPoint = perPoint.result() instanceof Number n ? n.doubleValue() : 0;

                        // the drawer shows the remaining work every list and total counts (Workload#remainingHours)
                        double remaining = Workload.remainingHours(issue, hoursPerPoint);

                        return (Object) new JsonObject()
                                .put("key", row.getString("key"))
                                .put("flags", Workload.flags(issue, ctx.today(), ctx.rules(), elapsed, days.result().person()))
                                .put("noEstimate", Workload.noEstimate(row))
                                .put("checks", Workload.checks(issue, ctx.today(), ctx.rules(), days.result().person(), remaining))
                                .put("remainingHours", remaining)
                                .put("loggedHours", Workload.loggedHours(issue))
                                .put("loggedSource", Workload.loggedSource(issue))
                                .put("plannedHours", issue.getValue("plannedHours"))
                                .put("lastActivity", row.getString("lastActivity"))
                                .put("idle", Workload.idle(row, ctx.today(), days.result().person()))
                                .put("phase", issue.getValue("phase"));
                    });
                });
    }

    /**
     * {@code work.periodWork {person, period}}: {@link PeriodWork#stats} from the day facts of the period.
     */
    private static Future<Object> periodWork(CalcContext ctx, JsonObject params)
    {
        UUID person = uuid(params, "person");

        return period(ctx, params).compose(period -> dayFacts(ctx, person, period)
                .map(facts -> (Object) PeriodWork.stats(facts, ctx.today(), ctx.rules())
                        .put("period", period.getString("key"))));
    }

    /**
     * {@code work.sprintMetrics {person, period}}: {@link SprintMetrics#of} over the person's issues of a
     * sprint, month or release, plus {@code reopenRate}. A closed sprint answers from its frozen snapshot,
     * so a key added here later is missing from the sprints frozen before it: inputs that must exist for
     * every sprint belong in {@link #SPRINT_CULTURE_FACTS}, which is never frozen.
     */
    private static Future<Object> sprintMetrics(CalcContext ctx, JsonObject params)
    {
        return period(ctx, params).compose(period ->
        {
            Future<List<JsonObject>> issues = sprintIssues(ctx, params, period);

            Future<Object> work = ctx.get(PERIOD_WORK, params);

            return Future.all(issues, work).map(all -> (Object) SprintMetrics.of(issues.result(), (JsonObject) work.result())
                    .put("reopenRate", SprintMetrics.reopenRate(issues.result()))
                    .put("period", period.getString("key")));
        });
    }

    /**
     * {@code work.sprintCultureFacts {person, period}}: {@code {cycles, doneBugs, est, endTime, period}} of the
     * person's issues of a sprint, the inputs {@code work.cultureInputs} reads for "Median cycle time", "Bugs
     * fixed without reopening" and "Effort predictability" ({@code endTime}: {@link JiraCulture#endTimeShare}). Not a periodic formula: it is computed from the issues for closed sprints
     * too, so it never depends on the shape of a snapshot frozen earlier.
     */
    private static Future<Object> sprintCultureFacts(CalcContext ctx, JsonObject params)
    {
        UUID person = uuid(params, "person");

        return period(ctx, params).compose(period -> sprintIssues(ctx, params, period)
                .compose(issues -> withIntervalHours(ctx, person, issues))
                .compose(issues -> Future.all(firstQaDays(ctx, issues), days(ctx, null), firstDevEnds(ctx, issues)).map(all ->
                {
                    JsonObject qaOn = all.resultAt(0);

                    Days days = all.resultAt(1);

                    JsonObject firstEnd = all.resultAt(2);

                    // change culture-values-real-stack: a cycle ends at the first move into QA (or at resolution),
                    // and an issue with no time in the tool counts its work-interval hours against its estimate
                    return (Object) new JsonObject()
                            .put("cycles", JiraCulture.cycles(issues, qaOn, days.company()))
                            .put("doneBugs", SprintMetrics.doneBugs(issues))
                            .put("est", JiraCulture.effortAccuracy(issues))
                            .put("endTime", JiraCulture.endTimeShare(issues, qaOn, firstEnd))
                            .put("period", period.getString("key"));
                })));
    }

    /**
     * Each done issue's first End Time (Dev) day, Asia/Kolkata, from the stored slippage summary
     * ({@code issue_slippage.original_dev_end}): {@code {issueId: date}}; issues without one are absent.
     */
    private static Future<JsonObject> firstDevEnds(CalcContext ctx, List<JsonObject> issues)
    {
        UUID[] ids = issues.stream().filter(i -> "Done".equals(i.getString("status")))
                .map(i -> UUID.fromString(i.getString("id"))).toArray(UUID[]::new);

        if (ids.length == 0)
        {
            return Future.succeededFuture(new JsonObject());
        }

        return WorkSql.rows(ctx, """
                SELECT issue_id::text AS "issueId",
                       to_char(original_dev_end AT TIME ZONE 'Asia/Kolkata', 'YYYY-MM-DD') AS "firstEnd"
                FROM issue_slippage
                WHERE original_dev_end IS NOT NULL AND issue_id = ANY($1::uuid[])""", Tuple.of((Object) ids)).map(rows ->
        {
            JsonObject out = new JsonObject();

            rows.forEach(r -> out.put(((JsonObject) r).getString("issueId"), ((JsonObject) r).getString("firstEnd")));

            return out;
        });
    }

    /** Each done issue's first day in a QA status ({@link PhaseDwell#QA_STATUSES}), Asia/Kolkata: {@code {issueId: date}}. */
    private static Future<JsonObject> firstQaDays(CalcContext ctx, List<JsonObject> issues)
    {
        UUID[] ids = issues.stream().filter(i -> "Done".equals(i.getString("status")))
                .map(i -> UUID.fromString(i.getString("id"))).toArray(UUID[]::new);

        if (ids.length == 0)
        {
            return Future.succeededFuture(new JsonObject());
        }

        return WorkSql.rows(ctx, """
                SELECT issue_id::text AS "issueId",
                       to_char(min(occurred_at AT TIME ZONE 'Asia/Kolkata'), 'YYYY-MM-DD') AS "qaOn"
                FROM issue_events
                WHERE kind = 'transition' AND field = 'status' AND lower(to_value) = ANY($2::text[])
                  AND issue_id = ANY($1::uuid[])
                GROUP BY issue_id""", Tuple.of((Object) ids, (Object) PhaseDwell.QA_STATUSES)).map(rows ->
        {
            JsonObject out = new JsonObject();

            rows.forEach(r -> out.put(((JsonObject) r).getString("issueId"), ((JsonObject) r).getString("qaOn")));

            return out;
        });
    }

    /**
     * The person's issues of a period with {@code cycle}, {@code live} and {@code wasStale} set, as
     * {@link SprintMetrics} reads them.
     */
    private static Future<List<JsonObject>> sprintIssues(CalcContext ctx, JsonObject params, JsonObject period)
    {
        UUID person = uuid(params, "person");

        return ctx.calendar().compose(calendar ->
        {
            JsonObject active = calendar.activeSprint();

            String activeKey = active == null ? null : active.getString("key").substring(2);

            Future<List<JsonObject>> rows = issuesIn(ctx, person, period, active).compose(r -> withDevDelivery(ctx, list(r)))
                    .compose(r -> liveWithPhase(ctx, r, activeKey));

            Future<Days> days = days(ctx, person);

            return Future.all(rows, days).map(all ->
            {
                int elapsed = active == null ? 0 : Workload.sprintElapsedPct(LocalDate.parse(active.getString("from")),
                        LocalDate.parse(active.getString("end")), ctx.today(), days.result().company());

                List<JsonObject> issues = new ArrayList<>();

                for (JsonObject row : rows.result())
                {
                    boolean live = activeKey != null && activeKey.equals(row.getString("sprintKey"));

                    boolean done = "Done".equals(row.getString("status"));

                    Integer cycle = done ? SprintMetrics.cycleDays(date(row, "startedOn"), date(row, "resolvedOn"),
                            days.result().company()) : null;

                    boolean stale = live
                            ? Workload.flags(row, ctx.today(), ctx.rules(), elapsed, days.result().person()).stream()
                                    .anyMatch(f -> "Stale".equals(((JsonArray) f).getString(1)))
                            : row.getBoolean("wasStale", false);

                    issues.add(row.copy().put("cycle", cycle).put("live", live).put("wasStale", stale));
                }

                return issues;
            });
        });
    }

    /**
     * The rows with {@code phase} ({@link PhaseDwell#withPhase}) on those of the active sprint, whose Stale is
     * computed live, so it matches the live sprint list; other rows are left as they are.
     */
    private static Future<List<JsonObject>> liveWithPhase(CalcContext ctx, List<JsonObject> rows, String activeKey)
    {
        if (activeKey == null)
        {
            return Future.succeededFuture(rows);
        }

        List<JsonObject> live = rows.stream().filter(r -> activeKey.equals(r.getString("sprintKey"))).toList();

        return PhaseDwell.withPhase(ctx, live).map(done -> rows);
    }

    /**
     * {@code work.utilization {person, period}}: the prototype's {@code utilOf}: the live sprint's
     * utilization for the active sprint, the planned load ({@link #PLANNED_LOAD}) for a sprint that has not
     * started, otherwise hours logged / (working days x day hours).
     */
    private static Future<Object> utilization(CalcContext ctx, JsonObject params)
    {
        return period(ctx, params).compose(period ->
        {
            if (PeriodCalendar.SPRINT.equals(period.getString("kind")) && period.getBoolean("active", false))
            {
                return ctx.get(LIVE_SPRINT, new JsonObject().put("person", params.getString("person")))
                        .map(live -> live instanceof JsonObject l ? l.getValue("util") : null);
            }

            if (PeriodCalendar.isPlanned(period))
            {
                return ctx.get(PLANNED_LOAD, params).map(load -> load instanceof JsonObject l ? l.getValue("util") : null);
            }

            return ctx.get(PERIOD_WORK, params).map(work -> ((JsonObject) work).getValue("cover"));
        });
    }

    /**
     * One bug row for {@link BugStats}: counted by assignee and fixer, with whether it was fixed, self-picked
     * and reopened.
     */
    private static final String BUG_ROW = """
            SELECT key, status, severity, environment, assignee_id AS "assigneeId", fixed_by_id AS "fixedById", fixed,
                   self_picked AS "selfPicked", reopen_count AS "reopenCount", reported_on AS "reportedOn",
                   resolved_on AS "resolvedOn"
            FROM bugs_current
            """;

    /**
     * {@code work.supportTickets {person}}: the person's tickets from {@code support_tickets_current}, newest
     * first. A ticket the tool logged no time on takes its issue's hours from the person's work intervals
     * ({@link #intervalHoursByIssue}), the same hours Effort and Team utilization count, so the three agree.
     * {@code selfPicked} is also true for a seeded ticket taken from the queue; {@code issueId} is the issue the
     * ticket was synced from (null for seed rows), {@code statusName} its Jira status and {@code waiting} true while
     * an open ticket sits in a Waiting status (Waiting on the customer: never Overdue, holds no capacity).
     */
    private static Future<Object> supportTickets(CalcContext ctx, JsonObject params)
    {
        UUID person = uuid(params, "person");

        return WorkSql.rows(ctx, """
                        SELECT t.key, t.title, t.customer, t.priority, t.person_id AS "personId", t.how_taken AS "howTaken",
                               t.hours, t.status, t.opened_on AS "openedOn", t.resolved_on AS "resolvedOn", t.csat,
                               t.resolution_note AS "resolutionNote", t.source, t.html_url AS "htmlUrl",
                               (t.self_picked OR coalesce(t.how_taken, '') ~* '^self-picked') AS "selfPicked",
                               t.sprint_planned AS "sprintPlanned",
                               i.id::text AS "issueId", i.status_name AS "statusName",
                               (t.status <> 'Resolved' AND coalesce(i.waiting, false)) AS waiting
                        FROM support_tickets_current t
                        LEFT JOIN LATERAL (SELECT x.id, x.status_name, x.waiting FROM issues x
                                           WHERE x.source = t.source AND x.external_id = t.external_id
                                             AND x.issue_type = 'Support'
                                           LIMIT 1) i ON true
                        WHERE t.person_id = $1
                        ORDER BY t.opened_on DESC, t.key""", Tuple.of(person))
                .compose(rows ->
                {
                    Set<String> untracked = new HashSet<>();

                    for (JsonObject row : list(rows))
                    {
                        if (row.getValue("hours") == null && row.getString("issueId") != null)
                        {
                            untracked.add(row.getString("issueId"));
                        }
                    }

                    return intervalHoursByIssue(ctx, person, untracked).map(hours ->
                    {
                        for (JsonObject row : list(rows))
                        {
                            // where the hours come from: the tool's logged time, else the Dev window, else none
                            if (row.getValue("hours") != null)
                            {
                                row.put("hoursSource", "logged");
                            }
                            else if (hours.containsKey(row.getString("issueId")))
                            {
                                row.put("hours", hours.get(row.getString("issueId"))).put("hoursSource", "devWindow");
                            }
                        }

                        return (Object) rows;
                    });
                });
    }

    /**
     * {@code work.bugStats {person, period}}: {@link BugStats#of} with the person's bugs (assigned or fixed by
     * them; resolved ones count this quarter) and their {@code work.supportTickets} (the period's opened ones
     * for {@code supM} and {@code supH}).
     */
    private static Future<Object> bugStats(CalcContext ctx, JsonObject params)
    {
        UUID person = uuid(params, "person");

        return period(ctx, params).compose(period ->
        {
            Future<JsonArray> bugs = WorkSql.rows(ctx, BUG_ROW + "WHERE assignee_id = $1 OR fixed_by_id = $1", Tuple.of(person));

            Future<Object> tickets = ctx.get(SUPPORT_TICKETS, new JsonObject().put("person", person.toString()));

            return Future.all(bugs, tickets).map(all ->
            {
                LocalDate today = ctx.today();

                LocalDate quarterStart = LocalDate.of(today.getYear(), (today.getMonthValue() - 1) / 3 * 3 + 1, 1);

                return (Object) BugStats.of(person.toString(), list(bugs.result()), list((JsonArray) tickets.result()), quarterStart,
                                LocalDate.parse(period.getString("from")), LocalDate.parse(period.getString("to")))
                        .put("period", period.getString("key"));
            });
        });
    }

    /**
     * {@code work.qualityPillar {person, period}}: {@link QualityPillar#of} over the quarter's synced bugs (seed rows
     * left out, so a seeded team keeps its seeded Quality) of the person's team: the person and everyone reporting to
     * the same manager; with no manager, the people reporting to them; with neither, the person alone.
     */
    private static Future<Object> qualityPillar(CalcContext ctx, JsonObject params)
    {
        UUID person = uuid(params, "person");

        return period(ctx, params).compose(period ->
        {
            if (!PeriodCalendar.QUARTER.equals(period.getString("kind")))
            {
                return Future.failedFuture(new IllegalArgumentException("period: '" + params.getString("period")
                        + "' is not a quarter; the Quality pillar is quarterly."));
            }

            return WorkSql.rows(ctx, """
                            WITH me AS (SELECT p.user_id FROM people p WHERE p.id = $1),
                                 boss AS (SELECT l.manager_id FROM reporting_lines l JOIN me ON l.user_id = me.user_id
                                          WHERE l.valid_to IS NULL)
                            SELECT p.id::text AS id FROM people p
                            WHERE p.id = $1
                               OR p.user_id IN (SELECT l.user_id FROM reporting_lines l
                                                WHERE l.valid_to IS NULL AND l.manager_id IN (SELECT manager_id FROM boss))
                               OR (NOT EXISTS (SELECT 1 FROM boss)
                                   AND p.user_id IN (SELECT l.user_id FROM reporting_lines l JOIN me ON l.manager_id = me.user_id
                                                     WHERE l.valid_to IS NULL))""", Tuple.of(person))
                    .compose(rows ->
                    {
                        UUID[] team = list(rows).stream().map(r -> UUID.fromString(r.getString("id"))).toArray(UUID[]::new);

                        return WorkSql.rows(ctx, BUG_ROW + """
                                WHERE source <> 'seed' AND (assignee_id = ANY($1) OR fixed_by_id = ANY($1))
                                  AND (reported_on BETWEEN $2 AND $3 OR resolved_on BETWEEN $2 AND $3)""",
                                Tuple.of(team, LocalDate.parse(period.getString("from")), LocalDate.parse(period.getString("to"))))
                                .map(bugs -> (Object) QualityPillar.of(person.toString(),
                                        Set.of(Arrays.stream(team).map(UUID::toString).toArray(String[]::new)),
                                        list(bugs), LocalDate.parse(period.getString("from")), LocalDate.parse(period.getString("to")),
                                        ctx.rules().getJsonObject("quality")));
                    });
        });
    }

    /**
     * {@code work.bugHistory {people, period}}: {@link BugStats#periodRow} for the chosen sprint or month
     * and the {@value #BUG_HISTORY_PERIODS} - 1 before it, newest first; {@code people} is comma-separated
     * ids. Tickets are each person's {@code work.supportTickets}, so their hours match Bugs &amp; support.
     */
    private static Future<Object> bugHistory(CalcContext ctx, JsonObject params)
    {
        String value = params.getString("people");

        if (value == null)
        {
            throw new IllegalArgumentException("people: A list of ids is required.");
        }

        Set<String> people = new HashSet<>();

        List<UUID> ids = new ArrayList<>();

        for (String part : value.split(","))
        {
            if (!part.isBlank())
            {
                UUID id = uuid(new JsonObject().put("person", part.strip()), "person");

                if (people.add(id.toString()))
                {
                    ids.add(id);
                }
            }
        }

        UUID[] array = ids.toArray(UUID[]::new);

        return ctx.calendar().compose(calendar ->
        {
            JsonObject chosen = calendar.period(params.getString("period"));

            JsonArray list = PeriodCalendar.SPRINT.equals(chosen.getString("kind")) ? calendar.sprints() : calendar.months(24);

            List<JsonObject> periods = new ArrayList<>();

            boolean found = false;

            for (Object item : list)
            {
                JsonObject p = (JsonObject) item;

                found |= p.getString("key").equals(chosen.getString("key"));

                if (found && periods.size() < BUG_HISTORY_PERIODS)
                {
                    periods.add(p);
                }
            }

            if (periods.isEmpty())
            {
                periods.add(chosen);
            }

            Future<JsonArray> bugs = WorkSql.rows(ctx, BUG_ROW + "WHERE assignee_id = ANY($1) OR fixed_by_id = ANY($1)", Tuple.of(array));

            List<Future<Object>> perPerson = ids.stream()
                    .map(id -> ctx.get(SUPPORT_TICKETS, new JsonObject().put("person", id.toString())))
                    .toList();

            List<Future<?>> waits = new ArrayList<>(perPerson);

            waits.add(bugs);

            return Future.all(waits).map(all ->
            {
                List<JsonObject> tickets = new ArrayList<>();

                perPerson.forEach(f -> tickets.addAll(list((JsonArray) f.result())));

                JsonArray out = new JsonArray();

                for (JsonObject p : periods)
                {
                    out.add(BugStats.periodRow(people, list(bugs.result()), tickets, LocalDate.parse(p.getString("from")),
                                    LocalDate.parse(p.getString("to")))
                            .put("period", p.getString("key"))
                            .put("short", p.getString("short"))
                            .put("from", p.getString("from"))
                            .put("end", p.getString("end")));
                }

                return (Object) out;
            });
        });
    }

    // ------------------------------------------------------------------ loaders

    /**
     * The person's and the company's working-day predicates.
     */
    record Days(Predicate<LocalDate> person, Predicate<LocalDate> company, JsonObject profile, Set<LocalDate> holidays)
    {
    }

    static Future<Days> days(CalcContext ctx, UUID person)
    {
        Future<JsonArray> holidays = WorkSql.rows(ctx, "SELECT holiday_on AS date, name, location FROM holidays");

        Future<JsonObject> row = person == null ? Future.succeededFuture(null)
                : WorkSql.row(ctx, "SELECT joined_on AS \"joinedOn\" FROM people WHERE id = $1", Tuple.of(person));

        JsonObject ref = new JsonObject().put("person", person == null ? null : person.toString());

        Future<Object> leave = person == null ? Future.succeededFuture(null) : ctx.optional("people.leaveDays", ref);

        Future<Object> visits = person == null ? Future.succeededFuture(null) : ctx.optional("people.visitDays", ref);

        return Future.all(holidays, row, leave, visits).map(all ->
        {
            Set<LocalDate> company = WorkingDays.holidays(holidays.result(), null);

            JsonObject profile = new JsonObject()
                    .put("joinedOn", row.result() == null ? null : row.result().getString("joinedOn"))
                    .put("leave", leave.result() instanceof JsonArray l ? l : new JsonArray())
                    .put("visits", visits.result() instanceof JsonArray v ? v : new JsonArray());

            Predicate<LocalDate> personal = day -> WorkingDays.isWorking(day, company, profile);

            Predicate<LocalDate> companyWide = day -> WorkingDays.isWorking(day, company, null);

            return new Days(person == null ? companyWide : personal, companyWide, profile, company);
        });
    }

    /**
     * The work intervals credited to a person ({@code $1}) that count: with a start, on an issue without any
     * worklog (Jira time tracking takes precedence, design.md decision 2), with the issue's type, which
     * {@link WorkIntervals#load} reads to leave sub-tasks out of the sum.
     */
    private static final String INTERVAL_ROW = """
            SELECT iv.issue_id::text AS "issueId", iv.starts_at AS "startsAt", iv.ends_at AS "endsAt", iv.end_source AS "endSource",
                   i.issue_type AS "issueType", i.status, i.status_name AS "statusName", i.waiting
            FROM issue_work_intervals_with_person iv
            LEFT JOIN issues i ON i.id = iv.issue_id
            WHERE iv.person_id = $1 AND iv.starts_at IS NOT NULL
              AND NOT EXISTS (SELECT 1 FROM worklogs w WHERE w.issue_id = iv.issue_id)""";

    /**
     * The interval rows with {@code active}, the periods each issue was In Progress or In Review read from its status
     * history ({@link PhaseDwell#stintsOf}, {@link WorkIntervals#withActive}), so the hours they count leave out the
     * time an issue was To Do, waiting (Waiting, Blocked) or in QA, even when it moved in and out of those statuses.
     */
    static Future<JsonArray> withActive(CalcContext ctx, JsonArray rows)
    {
        Set<String> ids = new java.util.LinkedHashSet<>();

        for (JsonObject row : list(rows))
        {
            if (row.getString("issueId") != null)
            {
                ids.add(row.getString("issueId"));
            }
        }

        return PhaseDwell.stintsOf(ctx, new ArrayList<>(ids)).map(stints -> WorkIntervals.withActive(rows, stints));
    }

    /**
     * One fact per day of the period, as {@link PeriodWork} reads them. {@code hours} is worklogs plus the
     * work interval load: the hours of each issue in progress that day summed ({@link WorkIntervals#load}), so
     * concurrent issues add up and hours logged / capacity (period utilization) can pass 100%.
     * {@code intervalHours} and {@code intervalLoad}, present when above 0, are that interval part.
     */
    static Future<JsonArray> dayFacts(CalcContext ctx, UUID person, JsonObject period)
    {
        LocalDate from = LocalDate.parse(period.getString("from"));

        LocalDate to = LocalDate.parse(period.getString("to"));

        Future<Days> days = days(ctx, person);

        Future<JsonArray> worklogs = WorkSql.rows(ctx, """
                SELECT work_date AS day, sum(hours) AS hours FROM worklogs_with_person
                WHERE person_id = $1 AND work_date BETWEEN $2 AND $3 GROUP BY work_date""", Tuple.of(person, from, to));

        Future<JsonArray> commits = WorkSql.rows(ctx, """
                SELECT commit_date AS day FROM commit_days_with_people
                WHERE person_id = $1 AND commit_date BETWEEN $2 AND $3 AND commit_count > 0""", Tuple.of(person, from, to));

        Future<IntervalDays> intervals = days.compose(d -> intervalHours(ctx, person, from, to, d));

        return Future.all(days, worklogs, commits, intervals).map(all ->
        {
            Map<String, Double> hours = new HashMap<>();

            for (JsonObject w : list(worklogs.result()))
            {
                hours.put(w.getString("day"), Workload.orZero(Workload.number(w, "hours")));
            }

            // hours logged read the issues in progress summed, not merged (jira-derived-hours design.md
            // decision 9): two issues in progress all day are 16 h, so period utilization can pass 100%
            JsonObject intervalLoad = intervals.result().load();

            addIntervalHours(hours, intervalLoad);

            Set<String> committed = new HashSet<>();

            for (JsonObject c : list(commits.result()))
            {
                committed.add(c.getString("day"));
            }

            JsonObject profile = days.result().profile();

            LocalDate joined = profile.getString("joinedOn") == null ? null : LocalDate.parse(profile.getString("joinedOn"));

            JsonArray out = new JsonArray();

            for (LocalDate day = from; !day.isAfter(to); day = day.plusDays(1))
            {
                String key = day.toString();

                JsonObject visit = visitOn(profile.getJsonArray("visits"), day);

                double logged = hours.getOrDefault(key, 0.0);

                // the part of the day's hours read from work intervals rather than worklogs (TeamViews.dayUtilization)
                double load = intervalLoad.getDouble(key, 0.0);

                if (visit != null && visit.getValue("hours") instanceof Number onSite)
                {
                    logged = onSite.doubleValue();

                    load = 0;
                }

                JsonObject fact = new JsonObject()
                        .put("date", key)
                        .put("weekday", day.getDayOfWeek() != DayOfWeek.SATURDAY && day.getDayOfWeek() != DayOfWeek.SUNDAY)
                        .put("holiday", days.result().holidays().contains(day))
                        .put("leave", profile.getJsonArray("leave").contains(key))
                        .put("visit", visit != null)
                        .put("beforeJoining", joined != null && day.isBefore(joined))
                        .put("hours", logged)
                        .put("commits", committed.contains(key));

                if (load > 0)
                {
                    fact.put("intervalHours", load).put("intervalLoad", load);
                }

                out.add(fact);
            }

            return out;
        });
    }

    /**
     * The person's hours per day from {@code from} to {@code to} from Jira work intervals (change
     * jira-derived-hours, design.md decisions 2 and 5): {@link WorkIntervals#hours} over the intervals credited to
     * the person through {@code issue_work_intervals_with_person}, on the person's working days. Each issue takes
     * one source: an issue with any worklog counts its worklogs only, so its intervals are left out here.
     */
    static Future<IntervalDays> intervalHours(CalcContext ctx, UUID person, LocalDate from, LocalDate to, Days days)
    {
        return WorkSql.rows(ctx, INTERVAL_ROW + """
                  AND iv.starts_at < (($3::date + 1)::timestamp AT TIME ZONE 'Asia/Kolkata')
                  AND (iv.ends_at IS NULL OR iv.ends_at > ($2::date::timestamp AT TIME ZONE 'Asia/Kolkata'))""",
                        Tuple.of(person, from, to))
                .compose(rows -> withActive(ctx, rows))
                .map(rows ->
                {
                    JsonObject effort = WorkIntervals.effort(rows, from, to, days.person(), ctx.rules(), ctx.today(), ctx.now());

                    return new IntervalDays(effort.getJsonObject("hours"), effort.getJsonObject("load"));
                });
    }

    /**
     * The issues behind each of the person's days from {@code from} to {@code to}, for the heatmap breakdown
     * ({@link TeamViews#dayIssues}): each issue's weighted interval effort, as {@link #intervalHours} counts it, and
     * its worklog hours.
     */
    static Future<JsonObject> dayIssues(CalcContext ctx, UUID person, LocalDate from, LocalDate to, Days days)
    {
        Future<JsonArray> intervals = WorkSql.rows(ctx, INTERVAL_ROW + """
                  AND iv.starts_at < (($3::date + 1)::timestamp AT TIME ZONE 'Asia/Kolkata')
                  AND (iv.ends_at IS NULL OR iv.ends_at > ($2::date::timestamp AT TIME ZONE 'Asia/Kolkata'))""",
                Tuple.of(person, from, to)).compose(rows -> withActive(ctx, rows));

        Future<JsonArray> worklogs = WorkSql.rows(ctx, """
                SELECT w.work_date AS day, w.issue_id::text AS "issueId", i.key, i.summary, i.status,
                       i.status_name AS "statusName", sum(w.hours) AS hours
                FROM worklogs_with_person w LEFT JOIN issues i ON i.id = w.issue_id
                WHERE w.person_id = $1 AND w.work_date BETWEEN $2 AND $3
                GROUP BY w.work_date, w.issue_id, i.key, i.summary, i.status, i.status_name""", Tuple.of(person, from, to));

        return Future.all(intervals, worklogs).compose(all ->
        {
            Map<String, JsonObject> effort = WorkIntervals.effortByIssue(intervals.result(), from, to, days.person(),
                    ctx.rules(), ctx.today(), ctx.now());

            List<String> ids = new ArrayList<>();

            for (String id : effort.keySet())
            {
                if (!id.startsWith("row:"))
                {
                    ids.add(id);
                }
            }

            Future<JsonArray> info = ids.isEmpty() ? Future.succeededFuture(new JsonArray()) : WorkSql.rows(ctx, """
                    SELECT id::text AS id, key, summary, status, status_name AS "statusName", issue_type AS "issueType"
                    FROM issues WHERE id = ANY($1)""", Tuple.of(ids.stream().map(UUID::fromString).toArray(UUID[]::new)));

            return info.map(rows ->
            {
                Map<String, JsonObject> byId = new HashMap<>();

                for (JsonObject row : list(rows))
                {
                    byId.put(row.getString("id"), row);
                }

                return TeamViews.dayIssues(effort, byId, worklogs.result());
            });
        });
    }

    /**
     * A person's work interval days: {@code hours}, the time covered ({@link WorkIntervals#hours}, overlaps
     * merged), and {@code load}, the issues summed ({@link WorkIntervals#load}, for the utilization heatmap).
     */
    record IntervalDays(JsonObject hours, JsonObject load)
    {
    }

    /**
     * Each issue's own hours from the person's work intervals, all time up to today, for Effort item hours
     * (design.md decision 5: the issue's clipped hours before the merge with the person's other issues).
     * Issue id -> hours; issues with any worklog are left out, as in {@link #intervalHours}.
     */
    static Future<Map<String, Double>> intervalHoursByIssue(CalcContext ctx, UUID person, Set<String> issueIds)
    {
        if (issueIds.isEmpty())
        {
            return Future.succeededFuture(Map.of());
        }

        Future<Days> days = days(ctx, person);

        Future<JsonArray> rows = WorkSql.rows(ctx, INTERVAL_ROW + " AND iv.issue_id = ANY($2::uuid[])",
                Tuple.of(person, (Object) issueIds.stream().map(UUID::fromString).toArray(UUID[]::new)))
                .compose(found -> withActive(ctx, found));

        return Future.all(days, rows).map(all ->
        {
            Map<String, JsonArray> byIssue = new HashMap<>();

            for (JsonObject row : list(rows.result()))
            {
                byIssue.computeIfAbsent(row.getString("issueId"), k -> new JsonArray()).add(row);
            }

            Map<String, Double> out = new HashMap<>();

            byIssue.forEach((issue, intervals) -> out.put(issue, WorkIntervals.total(WorkIntervals.issueEffort(intervals,
                    LocalDate.MIN, ctx.today(), days.result().person(), ctx.rules(), ctx.today(), ctx.now()))));

            return out;
        });
    }

    /**
     * Dev on-time delivery facts of issues: {@code devDue}, the date of End Time (Dev) as set in Jira
     * ({@code deadline_at}, V299; an issue without one has no deadline and is left out), and {@code devDone},
     * when Dev finished: the
     * first move to a QA status ({@link PhaseDwell#QA_STATUSES}), or the resolution date when that comes first or
     * the issue never went to QA.
     * Dates in Asia/Kolkata; only issues with a Dev deadline are returned.
     */
    private static final String DEV_DELIVERY = """
            SELECT iv.issue_id::text AS "issueId", (iv.deadline_at AT TIME ZONE 'Asia/Kolkata')::date AS "devDue",
                   LEAST((SELECT (min(e.occurred_at) AT TIME ZONE 'Asia/Kolkata')::date FROM issue_events e
                          WHERE e.issue_id = iv.issue_id AND e.kind = 'transition' AND e.field = 'status'
                            AND lower(e.to_value) = ANY($2)), i.resolved_on) AS "devDone"
            FROM issue_work_intervals_with_person iv JOIN issues i ON i.id = iv.issue_id
            WHERE iv.kind = 'dev' AND iv.deadline_at IS NOT NULL AND iv.issue_id = ANY($1::uuid[])""";

    /**
     * Copies of {@code rows} with {@code devDue} and {@code devDone} ({@link #DEV_DELIVERY}) on the done issues
     * that have them, for {@link SprintMetrics}' On-time delivery.
     */
    static Future<List<JsonObject>> withDevDelivery(CalcContext ctx, List<JsonObject> rows)
    {
        UUID[] ids = rows.stream().filter(r -> "Done".equals(r.getString("status")) && r.getString("id") != null)
                .map(r -> UUID.fromString(r.getString("id"))).toArray(UUID[]::new);

        if (ids.length == 0)
        {
            return Future.succeededFuture(rows);
        }

        return WorkSql.rows(ctx, DEV_DELIVERY, Tuple.of((Object) ids, (Object) PhaseDwell.QA_STATUSES)).map(found ->
        {
            Map<String, JsonObject> byIssue = new HashMap<>();

            for (JsonObject row : list(found))
            {
                byIssue.put(row.getString("issueId"), row);
            }

            List<JsonObject> out = new ArrayList<>();

            for (JsonObject row : rows)
            {
                JsonObject dev = byIssue.get(row.getString("id"));

                out.add(dev == null || dev.getValue("devDone") == null ? row
                        : row.copy().put("devDue", dev.getValue("devDue")).put("devDone", dev.getValue("devDone")));
            }

            return out;
        });
    }

    /**
     * Copies of {@link #ISSUE_ROW} rows with {@code intervalHours}: each issue's hours from {@code person}'s work
     * intervals ({@link #intervalHoursByIssue}), for "Low logged time" and Estimate → Logged on issues the tool
     * tracks no time on. Only issues without time spent are looked up (an issue with Start Time (Dev) need not
     * have a started date); the others, and every row when {@code person} is null, are copied as they are.
     */
    static Future<List<JsonObject>> withIntervalHours(CalcContext ctx, UUID person, List<JsonObject> rows)
    {
        Set<String> ids = new HashSet<>();

        Set<String> unestimated = new HashSet<>();

        if (person != null)
        {
            for (JsonObject row : rows)
            {
                if (Workload.orZero(Workload.number(row, "spentHours")) == 0)
                {
                    ids.add(row.getString("id"));
                }

                if (Workload.orZero(Workload.number(row, "estimateHours")) == 0)
                {
                    unestimated.add(row.getString("id"));
                }
            }
        }

        Future<Map<String, Double>> logged = intervalHoursByIssue(ctx, person, ids);

        Future<Map<String, Planned>> planned = plannedHoursByIssue(ctx, person, unestimated);

        return Future.all(logged, planned).map(all ->
        {
            List<JsonObject> out = new ArrayList<>();

            for (JsonObject row : rows)
            {
                Double h = logged.result().get(row.getString("id"));

                Planned p = planned.result().get(row.getString("id"));

                JsonObject copy = h == null ? row.copy() : row.copy().put("intervalHours", h);

                if (p != null)
                {
                    // Planned shows only a window with working hours; the hours left cap remaining work either way
                    copy.put("plannedHours", p.hours() > 0 ? p.hours() : null).put("plannedLeftHours", p.left())
                            .put("plannedOverdue", p.overdue()).put("plannedCarryCap", p.carryCap()).put("plannedFocus", p.focus());
                }

                out.add(copy);
            }

            return out;
        });
    }

    /**
     * The Dev window of an issue without a Jira estimate (change jira-future-sprints): {@code hours}, its planned hours
     * (Estimate → Logged's estimate), {@code left}, the hours of the window still ahead, which cap
     * {@link Workload#remainingHours}, and for an End Time (Dev) before today ({@code overdue}) what an unfinished issue
     * carries: at most {@code carryCap} hours ({@code focus} per working day left in its sprint; null without a dated
     * sprint) and at least {@code focus} hours when no time was logged on it. {@code focus} is the issue's own daily
     * allocation ({@link Workload#unestimatedDailyHours}, or its same-day hours), not a whole focus day.
     */
    record Planned(double hours, double left, boolean overdue, Double carryCap, double focus)
    {
    }

    /**
     * Each issue's Dev window ({@link Planned}), from Start Time (Dev) to End Time (Dev) ({@code deadline_at}, V299),
     * weighted so an unestimated ticket never counts as a whole focus day:
     * <ul>
     *   <li>Start and End on the same day: {@link Workload#sameDayHours} (the exact duration, at most
     *       {@value Workload#SAME_DAY_MAX_HOURS}; under half an hour {@value Workload#SAME_DAY_DEFAULT_HOURS}), left in full while that day is today or later and inside the
     *       issue's sprint;</li>
     *   <li>over several days: {@link Workload#unestimatedDailyHours} (by issue type) per working day of the person,
     *       for {@code hours} over the whole window, for {@code left} from today (or Start Time (Dev), when later) to
     *       End Time (Dev) or the end of the issue's sprint, whichever comes first, so a window that ended before today
     *       leaves nothing and a span of months never lands in one sprint;</li>
     *   <li>End Time (Dev) without Start Time (Dev): the person's working days from today (or the issue's start date,
     *       when later), to End Time (Dev) for {@code hours} and to the sprint's end as well for {@code left}, at the
     *       issue type's daily hours, or {@value Workload#SAME_DAY_DEFAULT_HOURS} when that is a single day.</li>
     * </ul>
     * Issue id -> window; issues without End Time (Dev) are left out, and a full window wins over one with End Time
     * (Dev) only.
     */
    static Future<Map<String, Planned>> plannedHoursByIssue(CalcContext ctx, UUID person, Set<String> issueIds)
    {
        if (issueIds.isEmpty())
        {
            return Future.succeededFuture(Map.of());
        }

        Future<Days> days = days(ctx, person);

        Future<JsonArray> rows = WorkSql.rows(ctx, """
                SELECT iv.issue_id::text AS "issueId", iv.starts_at AS "startsAt", iv.deadline_at AS "endsAt",
                       i.started_on AS "startedOn", i.issue_type AS "issueType", s.work_ends_on AS "sprintEnd"
                FROM issue_work_intervals_with_person iv
                JOIN issues i ON i.id = iv.issue_id
                LEFT JOIN sprints s ON s.id = i.sprint_id
                WHERE iv.kind = 'dev' AND iv.deadline_at IS NOT NULL
                  AND iv.issue_id = ANY($1::uuid[])""",
                Tuple.of((Object) issueIds.stream().map(UUID::fromString).toArray(UUID[]::new)));

        return Future.all(days, rows).map(all ->
        {
            Map<String, Planned> out = new HashMap<>();

            Map<String, Planned> endOnly = new HashMap<>();

            for (JsonObject row : list(rows.result()))
            {
                Planned planned = planned(row, ctx.today(), days.result().person());

                (row.getValue("startsAt") == null ? endOnly : out).put(row.getString("issueId"), planned);
            }

            endOnly.forEach(out::putIfAbsent);

            return out;
        });
    }

    /**
     * One Dev window row ({@code startsAt} may be null, {@code endsAt}, {@code startedOn}, {@code issueType},
     * {@code sprintEnd}) as {@link Planned}; see {@link #plannedHoursByIssue}.
     */
    static Planned planned(JsonObject row, LocalDate today, Predicate<LocalDate> working)
    {
        Instant end = WorkIntervals.instant(row.getValue("endsAt"));

        LocalDate last = end.atZone(WorkIntervals.ZONE).toLocalDate();

        LocalDate sprintEnd = row.getString("sprintEnd") == null ? null : LocalDate.parse(row.getString("sprintEnd"));

        LocalDate lastLeft = sprintEnd != null && sprintEnd.isBefore(last) ? sprintEnd : last;

        boolean overdue = last.isBefore(today);

        int sprintDaysLeft = sprintEnd == null ? -1 : Workload.count(today, sprintEnd, working);

        double daily = Workload.unestimatedDailyHours(row.getString("issueType"));

        if (row.getValue("startsAt") == null)
        {
            LocalDate started = row.getString("startedOn") == null ? null : LocalDate.parse(row.getString("startedOn"));

            LocalDate from = started != null && started.isAfter(today) ? started : today;

            double rate = from.equals(last) ? Workload.SAME_DAY_DEFAULT_HOURS : daily;

            return new Planned(Workload.count(from, last, working) * rate, Workload.count(from, lastLeft, working) * rate,
                    overdue, sprintDaysLeft < 0 ? null : sprintDaysLeft * rate, rate);
        }

        Instant start = WorkIntervals.instant(row.getValue("startsAt"));

        LocalDate first = start.atZone(WorkIntervals.ZONE).toLocalDate();

        if (!first.isBefore(last))
        {
            double hours = Workload.sameDayHours(start, end);

            boolean ahead = !last.isBefore(today) && (sprintEnd == null || !last.isAfter(sprintEnd));

            return new Planned(hours, ahead ? hours : 0, overdue, sprintDaysLeft < 0 ? null : sprintDaysLeft * hours, hours);
        }

        LocalDate leftFrom = first.isAfter(today) ? first : today;

        return new Planned(Workload.count(first, last, working) * daily, Workload.count(leftFrom, lastLeft, working) * daily,
                overdue, sprintDaysLeft < 0 ? null : sprintDaysLeft * daily, daily);
    }

    /** Adds interval hours ({@code {date: hours}}) to worklog hours per day. */
    static void addIntervalHours(Map<String, Double> hours, JsonObject intervals)
    {
        for (String day : intervals.fieldNames())
        {
            hours.merge(day, intervals.getDouble(day), Double::sum);
        }
    }

    /**
     * The person's issues in a sprint, a release or a month. A month holds the issues resolved in it,
     * those of closed sprints ending in it that were never resolved, and every issue of the active
     * sprint when the month overlaps it (the prototype's {@code issuesIn}). The current month (one that has
     * not ended) also holds the open issues in no sprint that were worked on in it: a worklog dated in the
     * month, or a work interval overlapping it, so sprintless work in progress is not missing from it.
     */
    static Future<JsonArray> issuesIn(CalcContext ctx, UUID person, JsonObject period, JsonObject active)
    {
        String kind = period.getString("kind");

        String key = period.getString("key").substring(2);

        if (PeriodCalendar.SPRINT.equals(kind))
        {
            return WorkSql.rows(ctx, ISSUE_ROW + " WHERE i.assignee_id = $2 AND s.key = $3 ORDER BY i.key",
                    Tuple.of(activityKinds(), person, key));
        }

        if (PeriodCalendar.RELEASE.equals(kind))
        {
            return WorkSql.rows(ctx, ISSUE_ROW + " WHERE i.assignee_id = $2 AND r.key = $3 ORDER BY i.key",
                    Tuple.of(activityKinds(), person, key));
        }

        LocalDate from = LocalDate.parse(period.getString("from"));

        LocalDate to = LocalDate.parse(period.getString("to"));

        String activeKey = active == null ? null : active.getString("key").substring(2);

        boolean overlapsActive = active != null && !LocalDate.parse(active.getString("from")).isAfter(to)
                && !LocalDate.parse(active.getString("to")).isBefore(from);

        boolean current = !to.isBefore(ctx.today());

        return WorkSql.rows(ctx, ISSUE_ROW + """
                 WHERE i.assignee_id = $2
                   AND ((s.key IS DISTINCT FROM $5 AND coalesce(i.resolved_on, s.work_ends_on) BETWEEN $3 AND $4)
                        OR ($6 AND s.key = $5)
                        OR ($7 AND i.sprint_id IS NULL AND i.status <> 'Done'
                            AND (EXISTS (SELECT 1 FROM worklogs w WHERE w.issue_id = i.id AND w.work_date BETWEEN $3 AND $4)
                                 OR EXISTS (SELECT 1 FROM issue_work_intervals iv WHERE iv.issue_id = i.id
                                            AND iv.starts_at < (($4::date + 1)::timestamp AT TIME ZONE 'Asia/Kolkata')
                                            AND (iv.ends_at IS NULL
                                                 OR iv.ends_at > ($3::date::timestamp AT TIME ZONE 'Asia/Kolkata'))))))
                ORDER BY i.key""",
                Tuple.of(activityKinds(), person, from, to).addString(activeKey).addBoolean(overlapsActive)
                        .addBoolean(current));
    }

    // ------------------------------------------------------------------ helpers

    private static int elapsedOf(PeriodCalendar calendar, JsonObject issue, LocalDate today, Predicate<LocalDate> company)
    {
        JsonObject sprint = calendar.activeSprint();

        if (sprint == null || !sprint.getString("key").substring(2).equals(issue.getString("sprintKey")))
        {
            return 0;
        }

        return Workload.sprintElapsedPct(LocalDate.parse(sprint.getString("from")), LocalDate.parse(sprint.getString("end")),
                today, company);
    }

    static Future<JsonObject> period(CalcContext ctx, JsonObject params)
    {
        return ctx.calendar().map(calendar -> calendar.period(params.getString("period")));
    }

    private static JsonObject visitOn(JsonArray visits, LocalDate day)
    {
        for (Object item : visits)
        {
            JsonObject visit = (JsonObject) item;

            if (!day.isBefore(LocalDate.parse(visit.getString("from"))) && !day.isAfter(LocalDate.parse(visit.getString("to"))))
            {
                return visit;
            }
        }

        return null;
    }

    static String[] activityKinds()
    {
        return COUNTED_ACTIVITY.toArray(String[]::new);
    }

    static List<JsonObject> list(JsonArray rows)
    {
        List<JsonObject> out = new ArrayList<>();

        rows.forEach(row -> out.add((JsonObject) row));

        return out;
    }

    static LocalDate date(JsonObject row, String key)
    {
        String value = row.getString(key);

        return value == null ? null : LocalDate.parse(value.substring(0, 10));
    }

    private static Set<String> union(Set<String> a, Set<String> b)
    {
        Set<String> out = new HashSet<>(a);

        out.addAll(b);

        return out;
    }

    static UUID uuid(JsonObject params, String name)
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
