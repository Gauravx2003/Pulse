package com.pulse.calc.work;

import com.pulse.calc.core.CalcContext;
import com.pulse.calc.core.CalcService;
import com.pulse.calc.core.CultureParameters;
import com.pulse.calc.core.CultureScore;
import com.pulse.calc.core.Formula;
import com.pulse.calc.core.FormulaModule;
import com.pulse.calc.core.PeriodCalendar;
import io.vertx.core.Future;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Tuple;

import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Effort and extra-mile formulas of {@code calc/work} (task 11.1): the loaders around {@link Effort}.
 * Items come from {@code extra_items}; a visit item's points come from Track 3's optional port
 * {@code people.visitPointsByRef {person}} ({@code {"VIS-101": 2.5}}), and read as 0 until it exists.
 * It is not Track 3's per-visit {@code people.visitPoints {visit}}, which takes a visit id.
 *
 * <p>Detection ({@code work.extraDetected}) reads the Track 2 tables with these event conventions,
 * which ingest (task 5.4) follows: a {@code sprint_change} event's {@code to_value} is the sprint key
 * ({@code S43}, a Jira sprint {@code J147}); an {@code assignee_change} event's {@code from_value} and
 * {@code to_value} are the people ids when matched, otherwise the names, and a live event's are Jira
 * usernames, read as people through {@code from_person} and {@code to_person} of
 * {@code issue_events_with_actor} (V294). Bot events never count.
 *
 * <p>A takeover is a reassignment to the person while the issue was In Progress or In Review (its last status move
 * before the reassignment), not back to someone who held it before, and not part of a bulk edit: the same actor
 * reassigning another issue within {@value #BULK_EDIT_SECONDS} seconds. A mid-sprint addition is a sprint change
 * after the sprint started that is not part of a bulk edit (the same actor moving another issue's sprint within that
 * window). Each counts once per issue in the period (change culture-data-coverage).
 */
public final class EffortFormulas implements FormulaModule
{

    /**
     * Extra-mile items changed (detection, confirm or reject, task 11.2).
     */
    public static final String EXTRA_ITEMS = "work.extraItems";

    public static final String EFFORT = "work.effort";

    public static final String TEAM = "work.effortTeam";

    /**
     * {@code work.effortTotals {people, period}}: the totals of these people's effort in one period
     * ({@link Effort#teamTotals}); {@code people} is a comma-separated list of ids.
     */
    public static final String TOTALS = "work.effortTotals";

    public static final String CULTURE_ITEMS = "work.extraMileItems";

    public static final String DETECTED = "work.extraDetected";

    /**
     * Changes of the same kind by the same actor on other issues within this many seconds are a bulk edit (triage or
     * sprint planning): never a takeover or a mid-sprint addition (change culture-data-coverage).
     */
    static final int BULK_EDIT_SECONDS = 60;

    /**
     * The Daily log calendar of a person's period (task 11.3).
     */
    public static final String DAILY_LOG = "work.dailyLog";

    /**
     * "Culture value updates from extra work" (task 11.3): per credited value this quarter.
     */
    public static final String CULTURE_UPDATES = "work.cultureUpdates";

    private static final String ITEM_ROW = """
            SELECT x.id, x.detection_key AS "detectionKey", x.kind, x.signal, x.ref, x.title, x.requested_by AS "requestedBy",
                   x.detection_note AS "detectionNote", x.evidence_source AS "evidenceSource", x.occurred_on AS "occurredOn",
                   x.hours, x.is_done AS "isDone", x.values_credited AS "valuesCredited", x.state,
                   x.decided_at AS "decidedAt", x.version, x.person_id AS "personId",
                   coalesce((SELECT i.html_url FROM issues i WHERE i.key = x.ref AND i.html_url IS NOT NULL
                             ORDER BY i.updated_at DESC LIMIT 1),
                            (SELECT p.url FROM pull_requests p WHERE x.kind = 'risk' AND 'PR ' || p.number = x.ref
                             AND p.url IS NOT NULL ORDER BY p.merged_at DESC NULLS LAST LIMIT 1)) AS "url"
            FROM extra_items x
            """;

    /**
     * Untracked useful work ({@code $1} person, {@code $2}..{@code $3} the period): the person's PRs merged in the
     * period with no work item key, oldest first. Detection makes one item of each; the Person tab lists them.
     */
    static final String UNTRACKED_PRS = """
            SELECT p.number, p.title, p.tool, p.repo, p.url, (p.merged_at AT TIME ZONE 'Asia/Kolkata')::date AS merged
            FROM pull_requests_with_people p
            WHERE p.author_id = $1 AND p.status = 'Completed' AND coalesce(p.work_item_key, '') = ''
              AND p.merged_at IS NOT NULL
              AND (p.merged_at AT TIME ZONE 'Asia/Kolkata')::date BETWEEN $2 AND $3
            ORDER BY p.merged_at, p.number""";

    /**
     * Risk Appetite candidates, signal blocker (change risk-appetite-rm-confirmation, design.md decision 2; {@code $1}
     * person, {@code $2}..{@code $3} the period): the first move of an own issue into a Blocked or Waiting status, or
     * the first "is blocked by" link added to it, made by the person, before the issue's first End Time (Dev), or its
     * due date when it has none. An issue with neither date gives nothing. Once per issue.
     */
    static final String RISK_BLOCKERS = """
            SELECT DISTINCT ON (i.id)
                   i.key, i.summary, to_char((e.occurred_at AT TIME ZONE 'Asia/Kolkata')::date, 'YYYY-MM-DD') AS day,
                   CASE WHEN e.kind = 'transition' THEN 'status' ELSE 'link' END AS how, e.to_value AS "toValue",
                   to_char(coalesce((s.original_dev_end AT TIME ZONE 'Asia/Kolkata')::date, i.due_on), 'YYYY-MM-DD') AS deadline,
                   CASE WHEN s.original_dev_end IS NOT NULL THEN 'End Time (Dev)' ELSE 'the due date' END AS "deadlineKind"
            FROM issue_events_with_actor e JOIN issues_with_assignee i ON i.id = e.issue_id
            LEFT JOIN issue_slippage s ON s.issue_id = i.id
            WHERE i.assignee_id = $1 AND e.actor_id = $1 AND NOT e.is_bot
              AND ((e.kind = 'transition' AND (lower(e.to_value) LIKE '%block%' OR lower(e.to_value) LIKE '%wait%'))
                   OR (e.kind = 'field_change' AND lower(e.field) = 'link' AND lower(e.to_value) LIKE '%is blocked by%'))
              AND (e.occurred_at AT TIME ZONE 'Asia/Kolkata')::date BETWEEN $2 AND $3
              AND (e.occurred_at AT TIME ZONE 'Asia/Kolkata')::date
                  < coalesce((s.original_dev_end AT TIME ZONE 'Asia/Kolkata')::date, i.due_on)
            ORDER BY i.id, e.occurred_at""";

    /**
     * Risk Appetite candidates, signal poc ({@code $1} person, {@code $2}..{@code $3} the period, {@code $4} the spike
     * issue types): own issues resolved Done in the period of a spike type, with POC or R&amp;D as a word in the summary,
     * or with a POC label, and which of these matched first ({@code why}).
     */
    static final String RISK_POCS = """
            SELECT i.key, i.summary, i.issue_type AS "issueType", to_char(i.resolved_on, 'YYYY-MM-DD') AS "resolvedOn",
                   CASE WHEN lower(i.issue_type) = ANY($4::text[]) THEN 'type'
                        WHEN i.summary ~* '(\\mpoc\\M|\\mr&d\\M)' THEN 'summary' ELSE 'label' END AS why
            FROM issues_with_assignee i
            WHERE i.assignee_id = $1 AND i.status = 'Done' AND i.resolved_on BETWEEN $2 AND $3
              AND (lower(i.issue_type) = ANY($4::text[])
                   OR i.summary ~* '(\\mpoc\\M|\\mr&d\\M)'
                   OR EXISTS (SELECT 1 FROM unnest(i.labels) x, lower(x) l WHERE {poc}))
            ORDER BY i.resolved_on, i.key""".replace("{poc}", JiraCulture.POC_LABEL);

    /**
     * Risk Appetite candidates, signal refactor ({@code $1} person, {@code $2}..{@code $3} the period): own pull
     * requests merged in the period with refactor (refactoring, refactored) or perf / performance as a word in the
     * title. The linked Jira issue's labels are not read.
     */
    static final String RISK_REFACTORS = """
            SELECT p.number, p.title, p.tool, to_char((p.merged_at AT TIME ZONE 'Asia/Kolkata')::date, 'YYYY-MM-DD') AS merged
            FROM pull_requests_with_people p
            WHERE p.author_id = $1 AND p.status = 'Completed' AND p.merged_at IS NOT NULL
              AND (p.merged_at AT TIME ZONE 'Asia/Kolkata')::date BETWEEN $2 AND $3
              AND p.title ~* '(\\mrefactor|\\mperf(ormance)?\\M)'
            ORDER BY p.merged_at, p.number""";

    /**
     * Reviews for others ({@code $1} person, {@code $2}..{@code $3} the period): one row per review by the person
     * on a PR someone else authored and opened in the period, with the PR's first-review turnaround
     * ({@code hours}). Detection counts them into one item; the Person tab lists them.
     */
    static final String REVIEWS_FOR_OTHERS = """
            SELECT p.number, p.title, p.tool, p.repo, p.url, a.name AS author, r.vote,
                   (p.opened_at AT TIME ZONE 'Asia/Kolkata')::date AS opened,
                   (r.reviewed_at AT TIME ZONE 'Asia/Kolkata')::date AS reviewed, p.first_review_hours AS hours
            FROM pr_reviews_with_people r JOIN pull_requests_with_people p ON p.id = r.pull_request_id
            LEFT JOIN people a ON a.id = p.author_id
            WHERE r.reviewer_id = $1 AND p.author_id IS DISTINCT FROM $1
              AND (p.opened_at AT TIME ZONE 'Asia/Kolkata')::date BETWEEN $2 AND $3
            ORDER BY p.opened_at, p.number""";

    @Override
    public String id()
    {
        return "work";
    }

    @Override
    public List<Formula> formulas()
    {
        Set<String> topics = Set.of(EXTRA_ITEMS, WorkloadFormulas.ISSUES, WorkloadFormulas.WORKLOGS, WorkloadFormulas.BUGS,
                PrFormulas.PULL_REQUESTS, CalcService.PEOPLE, CalcService.SPRINTS, CalcService.importTopic("visits"));

        return List.of(
                new Formula(EFFORT, Set.of("person", "period"), topics, Set.of(PeriodCalendar.SPRINT), safe(EffortFormulas::effort)),
                Formula.of(TEAM, Set.of("team", "period"), topics, safe(EffortFormulas::team)),
                Formula.of(TOTALS, Set.of("people", "period"), topics, safe(EffortFormulas::totals)),
                Formula.of(CULTURE_ITEMS, Set.of("person", "period"), topics, safe(EffortFormulas::cultureItems)),
                Formula.of(DETECTED, Set.of("person", "period", "includeSaved"), topics, safe(EffortFormulas::detected)),
                Formula.of(DAILY_LOG, Set.of("person", "period"), topics, safe(EffortFormulas::dailyLog)),
                Formula.of(CULTURE_UPDATES, Set.of("person"), Set.of(EXTRA_ITEMS, CalcService.PERFORMANCE), safe(EffortFormulas::cultureUpdates)));
    }

    // ------------------------------------------------------------------ formulas

    /**
     * {@code work.effort {person, period}}: the period's time ({@code work.periodWork}), its items, the
     * effort totals of {@link Effort#totals}, the planning signal and who gave the unplanned work.
     */
    private static Future<Object> effort(CalcContext ctx, JsonObject params)
    {
        UUID person = uuid(params, "person");

        return period(ctx, params).compose(period ->
        {
            Future<Object> work = ctx.get(WorkloadFormulas.PERIOD_WORK, params);

            Future<JsonArray> items = WorkSql.rows(ctx, ITEM_ROW + " WHERE x.person_id = $1 AND x.occurred_on BETWEEN $2 AND $3 "
                    + "ORDER BY x.occurred_on, x.id", Tuple.of(person, from(period), to(period)));

            // an item stores its issue's hours over all time (a ticket carried in from earlier sprints brings them all):
            // the period counts only the hours worked on it inside the period
            Future<Map<String, Double>> inPeriod = items.compose(rows -> itemHoursInPeriod(ctx, person, from(period), to(period),
                    list(rows)));

            Future<Object> visits = ctx.optional("people.visitPointsByRef", new JsonObject().put("person", person.toString()));

            // a sprint period has a start, so its items tell planned from unplanned; any other period falls back
            boolean sprint = "sprint".equals(period.getString("kind"));

            Future<JsonObject> fallback = sprint ? Future.succeededFuture(null) : fallbackUnplanned(ctx, person, period);

            // work with no hours to show: listed and counted on the Person tab, never a share of the hour bar
            Tuple range = Tuple.of(person, from(period), to(period));

            Future<JsonArray> untracked = WorkSql.rows(ctx, UNTRACKED_PRS, range);

            Future<JsonArray> reviews = WorkSql.rows(ctx, REVIEWS_FOR_OTHERS, range);

            return Future.all(List.of(work, items, inPeriod, visits, fallback, untracked, reviews)).map(all ->
            {
                JsonObject time = (JsonObject) work.result();

                JsonObject visitPoints = visits.result() instanceof JsonObject v ? v : null;

                List<JsonObject> list = Effort.inPeriod(list(items.result()), inPeriod.result());

                JsonObject totals = Effort.totals(list, time.getDouble("logged"), ctx.rules(), visitPoints);

                if (fallback.result() != null)
                {
                    totals = Effort.withUnplanned(totals, fallback.result().getDouble("hours"), time.getDouble("logged"))
                            .put("unplannedFallback", fallback.result());
                }

                JsonArray withPoints = new JsonArray();

                for (JsonObject item : list)
                {
                    withPoints.add(item.copy().put("points", Effort.points(item, ctx.rules(), visitPoints)));
                }

                return (Object) time.copy().mergeIn(totals)
                        .put("items", withPoints)
                        .put("planning", Effort.planningSignal(totals.getInteger("share"), ctx.rules()))
                        .put("requesters", Effort.requesters(list))
                        .put("untrackedPrs", untracked.result())
                        .put("reviewsForOthers", reviews.result());
            });
        });
    }

    private static Future<Object> totals(CalcContext ctx, JsonObject params)
    {
        List<Future<Object>> efforts = new ArrayList<>();

        for (UUID id : TeamFormulas.ids(params))
        {
            efforts.add(ctx.get(EFFORT, new JsonObject().put("person", id.toString()).put("period", params.getString("period"))));
        }

        return Future.all(efforts).map(all -> (Object) Effort.teamTotals(
                efforts.stream().map(f -> f.result() instanceof JsonObject o ? o : null).toList(), ctx.rules()));
    }

    /**
     * {@code work.effortTeam {team, period}}: one row per person of the team
     * ({@code people.department}) with the team totals, the items awaiting review and who gives
     * unplanned work across the team.
     */
    private static Future<Object> team(CalcContext ctx, JsonObject params)
    {
        String team = params.getString("team");

        if (team == null || team.isBlank())
        {
            throw new IllegalArgumentException("team: A team is required.");
        }

        return WorkSql.rows(ctx, "SELECT id, name FROM people WHERE department = $1 ORDER BY name, id", Tuple.of(team))
                .compose(people ->
                {
                    List<Future<Object>> rows = new ArrayList<>();

                    for (Object p : people)
                    {
                        rows.add(ctx.get(EFFORT, new JsonObject().put("person", ((JsonObject) p).getString("id"))
                                .put("period", params.getString("period"))));
                    }

                    return Future.all(rows).map(all ->
                    {
                        JsonArray out = new JsonArray();

                        List<JsonObject> items = new ArrayList<>();

                        double logged = 0;

                        double unplanned = 0;

                        for (int i = 0; i < rows.size(); i++)
                        {
                            JsonObject effort = (JsonObject) rows.get(i).result();

                            JsonObject who = people.getJsonObject(i);

                            logged += effort.getDouble("logged");

                            unplanned += effort.getDouble("unplanned") + effort.getDouble("untracked");

                            effort.getJsonArray("items").forEach(it -> items.add((JsonObject) it));

                            out.add(new JsonObject()
                                    .put("person", who.getString("id"))
                                    .put("name", who.getString("name"))
                                    .put("logged", effort.getValue("logged"))
                                    .put("daysWorked", effort.getValue("daysWorked"))
                                    .put("active", effort.getValue("active"))
                                    .put("work", effort.getValue("work"))
                                    .put("codeOnly", effort.getValue("codeOnly"))
                                    .put("share", effort.getValue("share"))
                                    .put("items", effort.getJsonArray("items").size())
                                    .put("ptsConf", effort.getValue("ptsConf"))
                                    .put("ptsPend", effort.getValue("ptsPend")));
                        }

                        return (Object) new JsonObject()
                                .put("people", out)
                                .put("logged", logged)
                                .put("personDays", logged / ctx.rules().getDouble("dayHours", 8.0))
                                .put("share", Effort.share(unplanned, logged))
                                .put("items", items.size())
                                .put("done", (int) items.stream().filter(it -> it.getBoolean("isDone", false)).count())
                                .put("pending", (int) items.stream().filter(it -> "pending".equals(it.getString("state"))).count())
                                .put("requesters", Effort.requesters(items));
                    });
                });
    }

    /**
     * {@code work.extraMileItems {person, period}}: the input port of {@code core.culture}: every item of
     * the quarter as {@code {state, points, values, capped}}, confirmed points already within the monthly
     * caps ({@link Effort#scored}); the bonus per point and its 0.3 cap per value are core's.
     */
    private static Future<Object> cultureItems(CalcContext ctx, JsonObject params)
    {
        UUID person = uuid(params, "person");

        return period(ctx, params).compose(period ->
        {
            Future<JsonArray> items = WorkSql.rows(ctx, ITEM_ROW + " WHERE x.person_id = $1 AND x.occurred_on BETWEEN $2 AND $3 "
                    + "ORDER BY x.occurred_on, x.id", Tuple.of(person, from(period), to(period)));

            Future<Object> visits = ctx.optional("people.visitPointsByRef", new JsonObject().put("person", person.toString()));

            return Future.all(items, visits).map(all ->
            {
                JsonObject visitPoints = visits.result() instanceof JsonObject v ? v : null;

                return (Object) Effort.scored(list(items.result()), ctx.rules(), visitPoints);
            });
        });
    }

    /**
     * {@code work.dailyLog {person, period}}: {@link Effort#dailyLog} over the period's day facts.
     */
    private static Future<Object> dailyLog(CalcContext ctx, JsonObject params)
    {
        UUID person = uuid(params, "person");

        return period(ctx, params).compose(period -> WorkloadFormulas.dayFacts(ctx, person, period)
                .map(facts -> (Object) new JsonObject()
                        .put("period", period.getString("key"))
                        .put("dayHours", ctx.rules().getDouble("dayHours", 8.0))
                        .put("days", Effort.dailyLog(facts, ctx.today(), ctx.rules()))));
    }

    /**
     * {@code work.cultureUpdates {person}}: this quarter's culture values that extra work credited, each
     * as {@code {value, rating360, bonus, score}}: the combined 360 rating, the extra-mile bonus within its
     * caps ({@code CultureScore.valueBonus} over {@code work.extraMileItems}) and the score shown
     * ({@code core.culture}, null without 360 ratings).
     */
    private static Future<Object> cultureUpdates(CalcContext ctx, JsonObject params)
    {
        UUID person = uuid(params, "person");

        LocalDate today = ctx.today();

        int q = (today.getMonthValue() - 1) / 3 + 1;

        JsonObject withQuarter = new JsonObject().put("person", person.toString()).put("period", "q:" + today.getYear() + "-Q" + q);

        Future<Object> items = ctx.get(CULTURE_ITEMS, withQuarter);

        Future<Object> scores = ctx.optional("core.culture", withQuarter);

        Future<JsonArray> ratings = WorkSql.rows(ctx, """
                SELECT value_name AS value, rating FROM culture_ratings
                WHERE person_id = $1 AND quarter = $2 AND rater_group = 'Combined'""", Tuple.of(person, today.getYear() + "-Q" + q));

        return Future.all(items, scores, ratings).map(all ->
        {
            JsonArray bonus = CultureScore.valueBonus(items.result() instanceof JsonArray a ? a : new JsonArray(), ctx.rules());

            JsonArray score = scores.result() instanceof JsonArray s ? s : null;

            JsonArray out = new JsonArray();

            for (int i = 0; i < CultureParameters.VALUES.size(); i++)
            {
                double b = bonus.getDouble(i);

                if (b <= 0)
                {
                    continue;
                }

                String value = CultureParameters.VALUES.get(i);

                Object rating = null;

                for (Object r : ratings.result())
                {
                    if (value.equals(((JsonObject) r).getString("value")))
                    {
                        rating = ((JsonObject) r).getValue("rating");
                    }
                }

                out.add(new JsonObject()
                        .put("value", value)
                        .put("rating360", rating)
                        .put("bonus", b)
                        .put("score", score == null ? null : score.getValue(i)));
            }

            return (Object) out;
        });
    }

    /**
     * {@code work.extraDetected {person, period, includeSaved?}}: unplanned and extra work found in the period's
     * data that is not an extra-mile item yet, each with its {@code detectionKey}, points and evidence. With
     * {@code includeSaved: true} the items already saved are listed too, so the detection job
     * ({@code effort.detect-extra}) can refresh a pending item's done flag. Visits are Track 3's and are not
     * detected here.
     */
    private static Future<Object> detected(CalcContext ctx, JsonObject params)
    {
        UUID person = uuid(params, "person");

        boolean includeSaved = Boolean.TRUE.equals(params.getValue("includeSaved"));

        return period(ctx, params).compose(period ->
        {
            LocalDate from = from(period);

            LocalDate to = to(period);

            Tuple range = Tuple.of(person, from, to);

            Future<JsonObject> who = WorkSql.row(ctx, """
                    SELECT p.name,
                           (SELECT u.name FROM reporting_lines l JOIN users u ON u.id = l.manager_id
                            WHERE l.user_id = p.user_id AND l.valid_to IS NULL) AS manager
                    FROM people p WHERE p.id = $1""", Tuple.of(person));

            // once per issue, and never a bulk edit (change culture-data-coverage): the same actor moving another issue's
            // sprint within the burst window is sprint planning, not work absorbed mid-sprint
            Future<JsonArray> midSprint = WorkSql.rows(ctx, """
                    SELECT DISTINCT ON (i.id)
                           i.key, i.summary, i.status, s.key AS "sprintKey", s.number, s.starts_on AS "sprintStart",
                           e.occurred_at AS "at",
                           coalesce((SELECT a.name FROM people a WHERE a.id = e.actor_id), e.actor_name) AS "actorName",
                           e.actor_id::text AS "actorId",
                           coalesce((SELECT sum(w.hours) FROM worklogs_with_person w WHERE w.issue_id = i.id AND w.person_id = $1), 0) AS hours,
                           i.id::text AS "issueId", EXISTS (SELECT 1 FROM worklogs w WHERE w.issue_id = i.id) AS tracked
                    FROM issue_events_with_actor e JOIN issues_with_assignee i ON i.id = e.issue_id
                    JOIN sprints s ON s.key = e.to_value
                    WHERE i.assignee_id = $1 AND e.kind = 'sprint_change' AND NOT e.is_bot
                      AND i.issue_type IS DISTINCT FROM 'Support'
                      AND (e.occurred_at AT TIME ZONE 'Asia/Kolkata')::date > s.starts_on
                      AND (e.occurred_at AT TIME ZONE 'Asia/Kolkata')::date BETWEEN $2 AND $3
                      AND NOT EXISTS (SELECT 1 FROM issue_events y
                                      WHERE y.kind = 'sprint_change' AND y.issue_id <> e.issue_id
                                        AND y.actor_name = e.actor_name
                                        AND y.occurred_at BETWEEN e.occurred_at - make_interval(secs => $4)
                                                              AND e.occurred_at + make_interval(secs => $4))
                    ORDER BY i.id, e.occurred_at""", Tuple.of(person, from, to, BULK_EDIT_SECONDS));

            // genuine mid-work takeovers only (change culture-data-coverage): reassigned while In Progress or In Review,
            // never back to someone who held the issue before, never inside a bulk-edit burst, and once per issue
            Future<JsonArray> takeovers = WorkSql.rows(ctx, """
                    SELECT DISTINCT ON (i.id)
                           i.key, i.summary, i.status, e.occurred_at AS "at",
                           coalesce((SELECT a.name FROM people a WHERE a.id = e.actor_id), e.actor_name) AS "actorName",
                           e.actor_id::text AS "actorId",
                           coalesce((SELECT name FROM people WHERE id::text = e.from_person), e.from_value) AS "fromName",
                           coalesce((SELECT sum(w.hours) FROM worklogs_with_person w WHERE w.issue_id = i.id AND w.person_id = $1), 0) AS hours,
                           i.id::text AS "issueId", EXISTS (SELECT 1 FROM worklogs w WHERE w.issue_id = i.id) AS tracked
                    FROM issue_events_with_actor e JOIN issues_with_assignee i ON i.id = e.issue_id
                    LEFT JOIN sprints s ON s.id = i.sprint_id
                    WHERE e.kind = 'assignee_change' AND e.to_person = $1::text AND NOT e.is_bot
                      AND i.issue_type IS DISTINCT FROM 'Support'
                      AND NOT (i.issue_type = 'Bug' AND coalesce(e.from_value, '') = '' AND e.actor_id = $1)
                      AND (s.starts_on IS NULL OR (e.occurred_at AT TIME ZONE 'Asia/Kolkata')::date > s.starts_on)
                      AND (e.occurred_at AT TIME ZONE 'Asia/Kolkata')::date BETWEEN $2 AND $3
                      AND lower((SELECT t.to_value FROM issue_events t
                                 WHERE t.issue_id = e.issue_id AND t.kind = 'transition' AND t.occurred_at <= e.occurred_at
                                 ORDER BY t.occurred_at DESC LIMIT 1)) = ANY($4::text[])
                      AND NOT EXISTS (SELECT 1 FROM issue_events_with_actor b
                                      WHERE b.issue_id = e.issue_id AND b.kind = 'assignee_change'
                                        AND b.occurred_at < e.occurred_at AND b.from_person = $1::text)
                      AND NOT EXISTS (SELECT 1 FROM issue_events y
                                      WHERE y.kind = 'assignee_change' AND y.issue_id <> e.issue_id
                                        AND y.actor_name = e.actor_name
                                        AND y.occurred_at BETWEEN e.occurred_at - make_interval(secs => $5)
                                                              AND e.occurred_at + make_interval(secs => $5))
                    ORDER BY i.id, e.occurred_at""", Tuple.of(person, from, to,
                    Effort.STARTED_STATUSES.toArray(String[]::new), BULK_EDIT_SECONDS));

            Future<JsonArray> help = WorkSql.rows(ctx, """
                    SELECT i.key, i.summary, a.name AS assignee, sum(c.commit_count) AS commits, max(c.commit_date) AS day,
                           coalesce((SELECT sum(w.hours) FROM worklogs_with_person w WHERE w.issue_id = i.id AND w.person_id = $1), 0) AS hours,
                           i.id::text AS "issueId", EXISTS (SELECT 1 FROM worklogs w WHERE w.issue_id = i.id) AS tracked
                    FROM commit_days_with_people c CROSS JOIN LATERAL unnest(c.issue_keys) AS k(key)
                    JOIN issues_with_assignee i ON i.key = k.key JOIN people a ON a.id = i.assignee_id
                    WHERE c.person_id = $1 AND c.commit_date BETWEEN $2 AND $3 AND i.assignee_id <> $1
                    GROUP BY i.id, i.key, i.summary, a.name""", range);

            Future<JsonArray> untracked = WorkSql.rows(ctx, UNTRACKED_PRS, range);

            Future<JsonArray> reviews = WorkSql.rows(ctx, REVIEWS_FOR_OTHERS, range);

            // the person's tickets with the same hours Bugs & support and utilization show (work.supportTickets)
            Future<Object> support = ctx.get(WorkloadFormulas.SUPPORT_TICKETS, new JsonObject().put("person", person.toString()));

            // a self-picked bug this person fixed, resolved in the period
            Future<JsonArray> proactive = WorkSql.rows(ctx, """
                    SELECT b.key, b.title, b.status, b.reported_on AS "reportedOn", b.resolved_on AS "resolvedOn"
                    FROM bugs_current b
                    WHERE b.fixed_by_id = $1 AND b.fixed AND b.self_picked
                      AND b.status = 'Resolved' AND b.resolved_on BETWEEN $2 AND $3""", range);

            Future<JsonArray> incidents = WorkSql.rows(ctx, """
                    SELECT i.key, i.summary, i.status, i.started_on AS "startedOn", i.resolved_on AS "resolvedOn", i.spent_hours AS hours,
                           (SELECT p.number FROM pull_requests p WHERE p.work_item_key = i.key AND p.status = 'Completed'
                            ORDER BY p.merged_at LIMIT 1) AS pr
                    FROM issues_with_assignee i
                    WHERE i.assignee_id = $1 AND i.issue_type = 'Incident'
                      AND coalesce(i.resolved_on, i.started_on) BETWEEN $2 AND $3""", range);

            Future<JsonArray> riskBlockers = WorkSql.rows(ctx, RISK_BLOCKERS, range);

            Future<JsonArray> riskPocs = WorkSql.rows(ctx, RISK_POCS, Tuple.of(person, from, to,
                    JiraCulture.SPIKE_TYPES.toArray(String[]::new)));

            Future<JsonArray> riskRefactors = WorkSql.rows(ctx, RISK_REFACTORS, range);

            Future<JsonArray> known = WorkSql.rows(ctx, "SELECT detection_key AS key FROM extra_items WHERE person_id = $1",
                    Tuple.of(person));

            // an issue without Jira time tracking takes its own hours from the person's work intervals
            Future<Map<String, Double>> intervalHours = Future.all(midSprint, takeovers, help)
                    .compose(x -> WorkloadFormulas.intervalHoursByIssue(ctx, person,
                            untrackedIssues(midSprint.result(), takeovers.result(), help.result())));

            Future<PeriodCalendar> calendar = ctx.calendar();

            return Future.all(List.of(who, midSprint, takeovers, help, untracked, reviews, support, proactive, incidents, known,
                            intervalHours, calendar, riskBlockers, riskPocs, riskRefactors))
                    .map(all ->
                    {
                        withIntervalHours(intervalHours.result(), midSprint.result(), takeovers.result(), help.result());

                        String name = who.result() == null ? "" : who.result().getString("name", "");

                        String manager = who.result() == null ? null : who.result().getString("manager");

                        List<JsonObject> found = new ArrayList<>();

                        for (JsonObject r : list(midSprint.result()))
                        {
                            // no work logged or tracked on it: nothing absorbed, so no extra-mile candidate
                            if (number(r, "hours") <= 0)
                            {
                                continue;
                            }

                            // the person put it in the sprint themself: not work given by anyone
                            String by = person.toString().equals(r.getString("actorId")) ? Effort.SELF_ADDED
                                    : requester(r.getString("actorName"), manager);

                            String sprint = calendar.result().sprintName(r.getString("sprintKey"));

                            found.add(Effort.midSprint(r, sprint == null ? "Sprint " + r.getInteger("number") : sprint,
                                    LocalDate.parse(r.getString("sprintStart")),
                                    instant(r.getString("at")), by, number(r, "hours")));
                        }

                        for (JsonObject r : list(takeovers.result()))
                        {
                            // the person reassigned it to themself: picked up, not given by anyone
                            String by = person.toString().equals(r.getString("actorId")) ? Effort.SELF_PICKED
                                    : requester(r.getString("actorName"), manager);

                            found.add(Effort.takeover(r, r.getString("fromName"), name, instant(r.getString("at")), by,
                                    number(r, "hours")));
                        }

                        for (JsonObject r : list(help.result()))
                        {
                            found.add(Effort.help(r, first(name), r.getString("assignee"), (int) number(r, "commits"),
                                    LocalDate.parse(r.getString("day")), number(r, "hours")));
                        }

                        for (JsonObject r : list(untracked.result()))
                        {
                            found.add(Effort.untracked(r, LocalDate.parse(r.getString("merged")), 0));
                        }

                        if (!reviews.result().isEmpty())
                        {
                            List<Double> hours = new ArrayList<>();

                            reviews.result().forEach(h -> hours.add(Workload.orZero(Workload.number((JsonObject) h, "hours"))));

                            LocalDate day = to.isAfter(ctx.today()) ? ctx.today() : to;

                            found.add(Effort.reviews(reviews.result().size(), SprintMetrics.median(hours), day, 0));
                        }

                        for (JsonObject r : list((JsonArray) support.result()))
                        {
                            if (extraTicket(r, from, to))
                            {
                                found.add(Effort.support(r));
                            }
                        }

                        for (JsonObject r : list(proactive.result()))
                        {
                            found.add(Effort.proactiveFix(r, 0));
                        }

                        for (JsonObject r : list(incidents.result()))
                        {
                            found.add(Effort.incident(r, r.getString("pr"), number(r, "hours")));
                        }

                        for (JsonObject r : list(riskBlockers.result()))
                        {
                            found.add(Effort.riskBlocker(r));
                        }

                        for (JsonObject r : list(riskPocs.result()))
                        {
                            found.add(Effort.riskPoc(r));
                        }

                        for (JsonObject r : list(riskRefactors.result()))
                        {
                            found.add(Effort.riskRefactor(r));
                        }

                        Set<String> existing = new HashSet<>();

                        known.result().forEach(k -> existing.add(((JsonObject) k).getString("key")));

                        JsonArray out = new JsonArray();

                        for (JsonObject item : found)
                        {
                            String ref = Effort.REVIEWS.equals(item.getString("kind")) ? period.getString("key") : item.getString("ref");

                            String key = Effort.detectionKey(item, ref, person);

                            if (includeSaved || !existing.contains(key))
                            {
                                out.add(item.put("detectionKey", key).put("points", Effort.points(item, ctx.rules(), null)));
                            }
                        }

                        return (Object) out;
                    });
        });
    }

    /**
     * The issues a person worked on in a period, by worklogs or work intervals, with what
     * {@link Effort#fallbackUnplanned} needs: the Jira created day (the {@code created} event) and the
     * first day in the period the issue was reassigned to the person while In Progress or In
     * Review (the status of the last transition before the reassignment). Their hours per day come from the
     * person's worklogs, or, on an issue without any worklog, from the person's work intervals.
     */
    private static Future<JsonObject> fallbackUnplanned(CalcContext ctx, UUID person, JsonObject period)
    {
        LocalDate from = from(period);

        LocalDate to = to(period);

        Tuple range = Tuple.of(person, from, to);

        String started = Effort.STARTED_STATUSES.stream().map(s -> "'" + s + "'").collect(java.util.stream.Collectors.joining(", "));

        Future<JsonArray> issues = WorkSql.rows(ctx, """
                WITH worked AS (
                    SELECT issue_id FROM worklogs_with_person WHERE person_id = $1 AND work_date BETWEEN $2 AND $3
                    UNION
                    SELECT iv.issue_id FROM issue_work_intervals_with_person iv
                    WHERE iv.person_id = $1 AND iv.starts_at IS NOT NULL
                      AND iv.starts_at < (($3::date + 1)::timestamp AT TIME ZONE 'Asia/Kolkata')
                      AND (iv.ends_at IS NULL OR iv.ends_at > ($2::date::timestamp AT TIME ZONE 'Asia/Kolkata')))
                SELECT i.id::text AS "issueId", i.key, i.issue_type AS "issueType", i.summary AS title, i.html_url AS url,
                       (SELECT min((c.occurred_at AT TIME ZONE 'Asia/Kolkata')::date) FROM issue_events c
                        WHERE c.issue_id = i.id AND c.kind = 'created') AS "createdOn",
                       (SELECT min((a.occurred_at AT TIME ZONE 'Asia/Kolkata')::date) FROM issue_events_with_actor a
                        WHERE a.issue_id = i.id AND a.kind = 'assignee_change' AND a.to_person = $1::text AND NOT a.is_bot
                          AND (a.occurred_at AT TIME ZONE 'Asia/Kolkata')::date BETWEEN $2 AND $3
                          AND lower((SELECT t.to_value FROM issue_events t
                                     WHERE t.issue_id = i.id AND t.kind = 'transition' AND t.occurred_at <= a.occurred_at
                                     ORDER BY t.occurred_at DESC LIMIT 1)) IN (%s)) AS "takenOverOn"
                FROM issues i WHERE i.id IN (SELECT issue_id FROM worked)""".formatted(started), range);

        Future<Map<String, JsonObject>> hours = issueHoursInPeriod(ctx, person, from, to);

        return Future.all(issues, hours).map(all -> Effort.fallbackUnplanned(list(issues.result()), hours.result(), from, to));
    }

    /**
     * The hours the person worked inside {@code from}..{@code to} on the issues behind the given items, by issue key
     * ({@link #issueHoursInPeriod}). Only an item whose ref is an issue with tracked time (any worklog, or a work interval
     * of the person) is in the map, at 0 when none of that time falls in the period; untracked PRs, reviews and visits,
     * and refs that are no issue, never are and keep their stored hours.
     */
    private static Future<Map<String, Double>> itemHoursInPeriod(CalcContext ctx, UUID person, LocalDate from, LocalDate to,
                                                                 List<JsonObject> items)
    {
        Set<String> refs = new HashSet<>();

        for (JsonObject item : items)
        {
            if (Effort.issueBacked(item))
            {
                refs.add(item.getString("ref"));
            }
        }

        if (refs.isEmpty())
        {
            return Future.succeededFuture(Map.of());
        }

        Future<JsonArray> issues = WorkSql.rows(ctx, """
                SELECT i.key, i.id::text AS "issueId"
                FROM issues i
                WHERE i.key = ANY($2::text[])
                  AND (EXISTS (SELECT 1 FROM worklogs w WHERE w.issue_id = i.id)
                       OR EXISTS (SELECT 1 FROM issue_work_intervals_with_person iv
                                  WHERE iv.issue_id = i.id AND iv.person_id = $1 AND iv.starts_at IS NOT NULL))""",
                Tuple.of(person, (Object) refs.toArray(String[]::new)));

        Future<Map<String, JsonObject>> hours = issueHoursInPeriod(ctx, person, from, to);

        return Future.all(issues, hours).map(all ->
        {
            Map<String, Double> out = new HashMap<>();

            for (JsonObject issue : list(issues.result()))
            {
                double sum = 0;

                JsonObject days = hours.result().get(issue.getString("issueId"));

                if (days != null)
                {
                    for (String day : days.fieldNames())
                    {
                        sum += Workload.orZero(Workload.number(days, day));
                    }
                }

                out.merge(issue.getString("key"), sum, Double::sum);
            }

            return out;
        });
    }

    /**
     * The person's hours per issue and day inside {@code from}..{@code to}: their worklogs on those days, or, on an
     * issue without any worklog, their work intervals cut to the period ({@link WorkIntervals#issueEffort}).
     *
     * @return issue id to {@code {day: hours}}
     */
    private static Future<Map<String, JsonObject>> issueHoursInPeriod(CalcContext ctx, UUID person, LocalDate from, LocalDate to)
    {
        Tuple range = Tuple.of(person, from, to);

        Future<JsonArray> worklogs = WorkSql.rows(ctx, """
                SELECT issue_id::text AS "issueId", work_date AS day, sum(hours) AS hours FROM worklogs_with_person
                WHERE person_id = $1 AND work_date BETWEEN $2 AND $3 GROUP BY issue_id, work_date""", range);

        Future<JsonArray> intervals = WorkSql.rows(ctx, """
                SELECT iv.issue_id::text AS "issueId", iv.starts_at AS "startsAt", iv.ends_at AS "endsAt", iv.end_source AS "endSource",
                       i.issue_type AS "issueType", i.status, i.status_name AS "statusName", i.waiting
                FROM issue_work_intervals_with_person iv
                LEFT JOIN issues i ON i.id = iv.issue_id
                WHERE iv.person_id = $1 AND iv.starts_at IS NOT NULL
                  AND NOT EXISTS (SELECT 1 FROM worklogs w WHERE w.issue_id = iv.issue_id)
                  AND iv.starts_at < (($3::date + 1)::timestamp AT TIME ZONE 'Asia/Kolkata')
                  AND (iv.ends_at IS NULL OR iv.ends_at > ($2::date::timestamp AT TIME ZONE 'Asia/Kolkata'))""", range)
                .compose(rows -> WorkloadFormulas.withActive(ctx, rows));

        Future<WorkloadFormulas.Days> days = WorkloadFormulas.days(ctx, person);

        return Future.all(worklogs, intervals, days).map(all ->
        {
            Map<String, JsonObject> hours = new HashMap<>();

            for (JsonObject w : list(worklogs.result()))
            {
                hours.computeIfAbsent(w.getString("issueId"), k -> new JsonObject())
                        .put(w.getString("day"), number(w, "hours"));
            }

            Map<String, JsonArray> byIssue = new HashMap<>();

            for (JsonObject iv : list(intervals.result()))
            {
                byIssue.computeIfAbsent(iv.getString("issueId"), k -> new JsonArray()).add(iv);
            }

            byIssue.forEach((issue, rows) -> hours.put(issue, WorkIntervals.issueEffort(rows, from, to, days.result().person(),
                    ctx.rules(), ctx.today(), ctx.now())));

            return hours;
        });
    }

    // ------------------------------------------------------------------ helpers

    /**
     * Who gave the work: the changelog author (already the linked person's name where the Jira account maps to one,
     * see the detection queries), marked as the person's manager or a teammate.
     */
    static String requester(String actor, String manager)
    {
        if (actor == null || actor.isBlank())
        {
            return "Self-initiated";
        }

        String name = Effort.displayName(actor);

        return name + " · " + (name.equals(manager) ? "manager" : "teammate");
    }

    private static String first(String name)
    {
        if (name == null || name.isBlank())
        {
            return "";
        }

        return name.strip().split("\\s+")[0];
    }

    /**
     * An extra support ticket (spec work/effort-extra-mile): resolved in the period, and self-picked or not
     * planned in the person's sprint at its start. A seeded ticket without a resolution date counts on the day
     * it was opened.
     */
    static boolean extraTicket(JsonObject ticket, LocalDate from, LocalDate to)
    {
        if (!"Resolved".equals(ticket.getString("status")))
        {
            return false;
        }

        String on = ticket.getString("resolvedOn") != null ? ticket.getString("resolvedOn") : ticket.getString("openedOn");

        if (on == null)
        {
            return false;
        }

        LocalDate day = LocalDate.parse(on.substring(0, 10));

        if (day.isBefore(from) || day.isAfter(to))
        {
            return false;
        }

        return ticket.getBoolean("selfPicked", false) || !ticket.getBoolean("sprintPlanned", false);
    }

    /** The ids of the item issues without any worklog. */
    private static Set<String> untrackedIssues(JsonArray... rows)
    {
        Set<String> out = new HashSet<>();

        for (JsonArray group : rows)
        {
            for (JsonObject r : list(group))
            {
                if (!r.getBoolean("tracked", false))
                {
                    out.add(r.getString("issueId"));
                }
            }
        }

        return out;
    }

    /** Puts the interval hours of each item issue without any worklog as its hours (design.md decision 2). */
    private static void withIntervalHours(Map<String, Double> hours, JsonArray... rows)
    {
        for (JsonArray group : rows)
        {
            for (JsonObject r : list(group))
            {
                if (!r.getBoolean("tracked", false))
                {
                    r.put("hours", hours.getOrDefault(r.getString("issueId"), 0.0));
                }
            }
        }
    }

    private static Instant instant(String timestamp)
    {
        return OffsetDateTime.parse(timestamp).toInstant();
    }

    private static double number(JsonObject row, String key)
    {
        return Workload.orZero(Workload.number(row, key));
    }

    private static Future<JsonObject> period(CalcContext ctx, JsonObject params)
    {
        return ctx.calendar().map(calendar -> calendar.period(params.getString("period")));
    }

    private static LocalDate from(JsonObject period)
    {
        return LocalDate.parse(period.getString("from"));
    }

    private static LocalDate to(JsonObject period)
    {
        return LocalDate.parse(period.getString("to"));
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
