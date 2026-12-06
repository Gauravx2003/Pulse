package com.pulse.calc.work;

import com.pulse.calc.core.CalcContext;
import com.pulse.calc.core.CalcService;
import com.pulse.calc.core.CultureParameters;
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

import static com.pulse.calc.work.WorkloadFormulas.list;
import static com.pulse.calc.work.WorkloadFormulas.safe;
import static com.pulse.calc.work.WorkloadFormulas.uuid;

/**
 * The {@code work.cultureInputs {person, period (quarter)}} port of {@code core.cultureData} (docs/calc.md §5):
 * {@code {"<param key>": {raw, of?, note?}}} for the culture parameters measured from Jira and TFS (change
 * culture-values-real-stack, design.md §2).
 *
 * <ul>
 *   <li>Last 3 finished sprints: {@code commitment_met} (average commitment %, {@code work.sprintMetrics}),
 *       {@code issues_carried_over} (per sprint), {@code median_cycle_time} (start to the first move into QA or to
 *       resolution) and {@code logged_vs_estimate} (with work-interval hours, {@code work.sprintCultureFacts}; without
 *       estimates, the share finished by the first End Time (Dev), {@code basis: "endTime"}),
 *       {@code scope_estimate_churn} (own live issues whose estimate, story points, due date or End Time (Dev)
 *       changed after the sprint started).</li>
 *   <li>Last 6 finished sprints: {@code delivery_overloaded_sprints}.</li>
 *   <li>Bugs and support of the quarter ({@code work.bugStats}): {@code bugs_fixed_without_reopening},
 *       {@code others_bugs_fixed_proactively} and {@code support_tickets_resolved}.</li>
 *   <li>Jira of the quarter: {@code blocker_resolution_days} (Blocked and Waiting time, {@link PhaseDwell}),
 *       {@code spikes_pocs_delivered}, {@code early_risks_raised}, {@code cross_component_and_kudos} (with
 *       {@code people.kudosReceived}); over 6 months, {@code areas_worked_in} (components and repositories).</li>
 *   <li>TFS pull requests ({@code work.prStats}): of the month of the quarter's last day, {@code median_pr_size},
 *       {@code pr_reviews_given}, {@code review_comments_standard} and {@code pr_review_turnaround_hours}; of the
 *       quarter, {@code clean_pr_builds}, {@code refactor_perf_prs}, {@code automation_prs} (with confirmed untracked
 *       items) and {@code tests_templates_ci} (with done issues labelled template or automation).</li>
 *   <li>The active sprint ({@code work.liveSprint}): {@code stale_share}, issues in QA or Waiting left out.</li>
 *   <li>Done extra-mile items of the quarter, pending or confirmed (never rejected): {@code mid_sprint_work_absorbed} (mid-sprint and takeovers) and
 *       {@code helped_others} (help and takeovers); {@code mood_heavy_weeks} from the weekly pulse.</li>
 * </ul>
 *
 * <p>A parameter with no data reads as missing ({@code raw} null). While no pull request is stored at all, every TFS
 * parameter is missing with {@code note: "source"} ("Source not connected"); so are the bug parameters while no bug is
 * stored. A count of 0 stays 0, which the no-opportunity parameters show as "0 — no opportunity".
 *
 * <p>Too little data for a fair score (change culture-data-coverage): {@code review_comments_standard} is missing with
 * {@code note: "sample"} under {@value #CULTURE_MIN_COMMENTS} comments written in the month, and
 * {@code others_bugs_fixed_proactively} with {@code note: "pool"} while fewer than {@value #CULTURE_MIN_UNASSIGNED_BUGS}
 * Jira bugs (Bug, Defect) were moved from unassigned in the quarter, across the project ("Not enough data").
 */
public final class WorkCultureFormulas implements FormulaModule
{
    public static final String CULTURE_INPUTS = "work.cultureInputs";

    /** The note of a parameter whose source holds no data at all ("Source not connected"). */
    public static final String SOURCE = "source";

    /** The note of a parameter under its minimum sample ("Not enough data"): fewer review comments written. */
    public static final String SAMPLE = "sample";

    /** The note of a parameter whose project-wide pool is too small ("Not enough data"): few unassigned bugs. */
    public static final String POOL = "pool";

    /**
     * Review comments written in the month below which "Review comment quality" is not applicable (change
     * culture-data-coverage, design.md decision 6); independent of {@code prMinSample}, which governs the PR screens.
     */
    public static final int CULTURE_MIN_COMMENTS = 5;

    /** Bugs unassigned in the quarter, across the project, below which "Self-picked bug fixes" is not applicable. */
    public static final int CULTURE_MIN_UNASSIGNED_BUGS = 5;

    /** The keys this port returns (design.md §2, Track 2). */
    public static final List<String> KEYS = List.of("commitment_met", "issues_carried_over", "clean_pr_builds",
            "blocker_resolution_days", "pr_review_turnaround_hours", "scope_estimate_churn", "bugs_fixed_without_reopening",
            "others_bugs_fixed_proactively", "support_tickets_resolved", "spikes_pocs_delivered", "early_risks_raised",
            "refactor_perf_prs", "mid_sprint_work_absorbed", "areas_worked_in", "median_cycle_time", "stale_share",
            "median_pr_size", "logged_vs_estimate", "pr_reviews_given", "review_comments_standard", "helped_others",
            "cross_component_and_kudos", "delivery_overloaded_sprints", "mood_heavy_weeks", "automation_prs",
            "tests_templates_ci");

    /** The TFS parameters: missing with note "source" while no pull request is stored. */
    static final List<String> TFS_KEYS = List.of("clean_pr_builds", "pr_review_turnaround_hours", "refactor_perf_prs",
            "median_pr_size", "pr_reviews_given", "review_comments_standard");

    /** The prototype's {@code SPRINTS.slice(1, 4)} and {@code slice(1, 7)}. */
    private static final int LAST_3 = 3;

    private static final int LAST_6 = 6;

    private static final int SIX_MONTHS = 6;

    private static final Set<String> TOPICS = Set.of(WorkloadFormulas.ISSUES, WorkloadFormulas.WORKLOGS, WorkloadFormulas.BUGS,
            PrFormulas.PULL_REQUESTS, EffortFormulas.EXTRA_ITEMS, ActionCenterFormulas.PULSE, CalcService.PEOPLE,
            CalcService.SPRINTS);

    /** Own done issues with their components over a range: the main component and cross-component work. */
    private static final String DONE_COMPONENTS = """
            SELECT components, to_char(resolved_on, 'YYYY-MM-DD') AS "resolvedOn"
            FROM issues_with_assignee
            WHERE assignee_id = $1 AND status = 'Done' AND resolved_on BETWEEN $2 AND $3""";

    /** The Jira counts of the quarter ($2..$3) and the 6-month breadth ($4..$3). */
    private static final String JIRA_COUNTS = """
            SELECT (SELECT count(*) FROM issues_with_assignee
                    WHERE assignee_id = $1 AND status = 'Done' AND resolved_on BETWEEN $2 AND $3
                      AND (lower(issue_type) = ANY($5::text[])
                           OR EXISTS (SELECT 1 FROM unnest(labels) x, lower(x) l WHERE {poc}))) AS spikes,
                   (SELECT count(DISTINCT e.issue_id) FROM issue_events_with_actor e JOIN issues i ON i.id = e.issue_id
                    WHERE e.actor_id = $1 AND NOT e.is_bot
                      AND (e.occurred_at AT TIME ZONE 'Asia/Kolkata')::date BETWEEN $2 AND $3
                      AND ((e.kind = 'created' AND $6 = ANY(SELECT lower(l) FROM unnest(i.labels) l))
                           OR (e.kind = 'field_change' AND e.field = 'labels' AND lower(e.to_value) LIKE '%' || $6 || '%'
                               AND lower(coalesce(e.from_value, '')) NOT LIKE '%' || $6 || '%'))) AS risks,
                   (SELECT count(DISTINCT e.issue_id) FROM issue_events_with_actor e JOIN issues i ON i.id = e.issue_id
                    WHERE e.actor_id = $1 AND NOT e.is_bot AND e.kind = 'transition' AND e.field = 'status'
                      AND (lower(e.to_value) LIKE '%block%' OR lower(e.to_value) LIKE '%wait%')
                      AND (e.occurred_at AT TIME ZONE 'Asia/Kolkata')::date BETWEEN $2 AND $3
                      AND (i.due_on IS NULL OR (e.occurred_at AT TIME ZONE 'Asia/Kolkata')::date < i.due_on)) AS blockers,
                   (SELECT count(*) FROM issues_with_assignee
                    WHERE assignee_id = $1 AND status = 'Done' AND resolved_on BETWEEN $2 AND $3
                      AND EXISTS (SELECT 1 FROM unnest(labels) x, lower(x) l WHERE {template})) AS templates,
                   (SELECT count(*) FROM (
                        SELECT unnest(components) AS area FROM issues_with_assignee
                        WHERE assignee_id = $1 AND status = 'Done' AND resolved_on BETWEEN $4 AND $3
                        UNION
                        SELECT repo FROM pull_requests_with_people
                        WHERE author_id = $1 AND status = 'Completed'
                          AND (merged_at AT TIME ZONE 'Asia/Kolkata')::date BETWEEN $4 AND $3) a) AS areas,
                   EXISTS (SELECT 1 FROM issues WHERE cardinality(components) > 0) AS "anyComponents",
                   EXISTS (SELECT 1 FROM pull_requests) AS prs,
                   EXISTS (SELECT 1 FROM bugs) AS bugs,
                   (SELECT count(DISTINCT e.issue_id) FROM issue_events e JOIN issues i ON i.id = e.issue_id
                    WHERE e.kind = 'assignee_change' AND coalesce(e.from_value, '') = ''
                      AND lower(i.issue_type) IN ('bug', 'defect')
                      AND (e.occurred_at AT TIME ZONE 'Asia/Kolkata')::date BETWEEN $2 AND $3) AS "unassignedBugs",
                   (SELECT count(*) FROM extra_items WHERE person_id = $1 AND kind = 'untracked' AND state = 'confirmed'
                      AND occurred_on BETWEEN $2 AND $3) AS untracked""".replace("{poc}", JiraCulture.POC_LABEL).replace("{template}", JiraCulture.TEMPLATE_LABEL);

    /** Own live issues of the given sprints, and those whose estimate or dates changed after the sprint started. */
    private static final String CHURN = """
            SELECT count(*) AS total,
                   count(*) FILTER (WHERE EXISTS (
                       SELECT 1 FROM issue_events e
                       WHERE e.issue_id = i.id AND e.kind = 'field_change' AND lower(e.field) = ANY($3::text[])
                         AND (e.occurred_at AT TIME ZONE 'Asia/Kolkata')::date > s.starts_on
                         AND (e.occurred_at AT TIME ZONE 'Asia/Kolkata')::date <= s.ends_on)) AS churned
            FROM issues_with_assignee i JOIN sprints s ON s.id = i.sprint_id
            WHERE i.assignee_id = $1 AND s.key = ANY($2::text[]) AND i.source <> 'seed'""";

    /** Own issues with a status move in the quarter: their Blocked and Waiting time. */
    private static final String MOVED = """
            SELECT DISTINCT i.id::text AS id
            FROM issues_with_assignee i JOIN issue_events e ON e.issue_id = i.id
            WHERE i.assignee_id = $1 AND e.kind = 'transition' AND e.field = 'status'
              AND (e.occurred_at AT TIME ZONE 'Asia/Kolkata')::date BETWEEN $2 AND $3""";

    /** Open issues of the active sprint that wait on someone else: in QA or a Waiting status. */
    private static final String WAITING_OPEN = """
            SELECT count(*) AS n
            FROM issues_with_assignee i JOIN sprints s ON s.id = i.sprint_id
            WHERE i.assignee_id = $1 AND s.key = $2 AND i.status <> 'Done'
              AND (i.waiting OR lower(coalesce(i.status_name, '')) = ANY($3::text[]))""";

    @Override
    public String id()
    {
        return "work";
    }

    @Override
    public List<Formula> formulas()
    {
        return List.of(Formula.of(CULTURE_INPUTS, Set.of("person", "period"), TOPICS, safe(WorkCultureFormulas::cultureInputs)));
    }

    private static Future<Object> cultureInputs(CalcContext ctx, JsonObject params)
    {
        UUID person = uuid(params, "person");

        String id = person.toString();

        JsonObject ref = new JsonObject().put("person", id);

        return ctx.calendar().compose(calendar ->
        {
            JsonObject quarter = calendar.period(params.getString("period"));

            if (!PeriodCalendar.QUARTER.equals(quarter.getString("kind")))
            {
                return Future.failedFuture(new IllegalArgumentException("period: '" + params.getString("period")
                        + "' is not a quarter; culture values are quarterly."));
            }

            LocalDate today = ctx.today();

            LocalDate from = LocalDate.parse(quarter.getString("from"));

            LocalDate to = LocalDate.parse(quarter.getString("to"));

            LocalDate lastDay = to.isBefore(today) ? to : today;

            LocalDate sixMonths = lastDay.minusMonths(SIX_MONTHS).plusDays(1);

            String month = "m:" + lastDay.toString().substring(0, 7);

            List<String> finished = new ArrayList<>();

            for (Object o : calendar.sprints())
            {
                JsonObject sprint = (JsonObject) o;

                if (finished.size() < LAST_6 && LocalDate.parse(sprint.getString("to")).isBefore(lastDay))
                {
                    finished.add(sprint.getString("key"));
                }
            }

            List<String> last3Keys = finished.subList(0, Math.min(LAST_3, finished.size()));

            List<Future<Object>> metrics = finished.stream()
                    .map(k -> ctx.get(WorkloadFormulas.SPRINT_METRICS, ref.copy().put("period", k)))
                    .toList();

            // cycle times and estimate accuracy come from a formula that is never frozen, so sprints closed before
            // these inputs existed still have them
            List<Future<Object>> facts = last3Keys.stream()
                    .map(k -> ctx.get(WorkloadFormulas.SPRINT_CULTURE_FACTS, ref.copy().put("period", k)))
                    .toList();

            List<Future<Object>> utilization = finished.stream()
                    .map(k -> ctx.get(WorkloadFormulas.UTILIZATION, ref.copy().put("period", k)))
                    .toList();

            Future<Object> bugs = ctx.get(WorkloadFormulas.BUG_STATS, params);

            Future<Object> prsMonth = ctx.get(PrFormulas.PERSON, ref.copy().put("period", month));

            Future<Object> prsQuarter = ctx.get(PrFormulas.PERSON, ref.copy().put("period", quarter.getString("key")));

            Future<Object> live = ctx.get(WorkloadFormulas.LIVE_SPRINT, ref);

            Future<Object> kudos = ctx.optional("people.kudosReceived", ref.copy().put("period", quarter.getString("key")));

            Future<JsonArray> extra = WorkSql.rows(ctx, "SELECT kind FROM extra_items WHERE person_id = $1 AND is_done "
                    + "AND state <> 'rejected' AND occurred_on BETWEEN $2 AND $3", Tuple.of(person, from, to));

            Future<JsonObject> counts = WorkSql.row(ctx, JIRA_COUNTS, Tuple.of(person, from, lastDay, sixMonths,
                    JiraCulture.SPIKE_TYPES.toArray(String[]::new), JiraCulture.RISK_LABEL));

            Future<JsonArray> done = WorkSql.rows(ctx, DONE_COMPONENTS, Tuple.of(person, sixMonths, lastDay));

            Future<JsonObject> churn = WorkSql.row(ctx, CHURN, Tuple.of(person,
                    last3Keys.stream().map(k -> k.substring(2)).toArray(String[]::new),
                    JiraCulture.CHURN_FIELDS.toArray(String[]::new)));

            Future<Double> blockers = WorkSql.rows(ctx, MOVED, Tuple.of(person, from, lastDay))
                    .compose(rows -> PhaseDwell.load(ctx, list(rows).stream().map(r -> r.getString("id")).toList()))
                    .map(dwells -> JiraCulture.blockerDays(dwells.stream().map(e -> (JsonObject) e.getValue()).toList()));

            JsonObject active = calendar.activeSprint();

            Future<JsonObject> waiting = active == null ? Future.succeededFuture(new JsonObject().put("n", 0))
                    : WorkSql.row(ctx, WAITING_OPEN, Tuple.of(person, active.getString("key").substring(2),
                            (Object) PhaseDwell.QA_STATUSES));

            Future<JsonArray> pulses = WorkSql.rows(ctx, "SELECT mood FROM weekly_pulse WHERE person_id = $1 AND workload >= 4",
                    Tuple.of(person));

            List<Future<?>> pending = new ArrayList<>(List.of(bugs, prsMonth, prsQuarter, live, kudos, extra, counts, done, churn,
                    blockers, waiting, pulses));

            pending.addAll(metrics);
            pending.addAll(facts);
            pending.addAll(utilization);

            return Future.all(pending).map(all ->
            {
                List<JsonObject> sprints = metrics.stream().map(f -> (JsonObject) f.result()).toList();

                List<JsonObject> last3 = sprints.subList(0, Math.min(LAST_3, sprints.size()));

                List<JsonObject> sprintFacts = facts.stream().map(f -> (JsonObject) f.result()).toList();

                JsonObject c = counts.result() == null ? new JsonObject() : counts.result();

                JsonObject inputs = new JsonObject();

                sprintInputs(inputs, last3, sprints, sprintFacts, utilization);

                JsonObject ch = churn.result();

                int total = ch == null ? 0 : ch.getInteger("total", 0);

                inputs.put("scope_estimate_churn", raw(total == 0 ? null : Math.round(ch.getInteger("churned", 0) * 100.0 / total)));

                bugInputs(inputs, c.getBoolean("bugs", false) ? (JsonObject) bugs.result() : null, c.getInteger("unassignedBugs", 0));

                boolean anyPrs = c.getBoolean("prs", false);

                prInputs(inputs, anyPrs ? (JsonObject) prsMonth.result() : null, anyPrs ? (JsonObject) prsQuarter.result() : null,
                        c.getInteger("untracked", 0), c.getInteger("templates", 0));

                JsonObject sprint = live.result() instanceof JsonObject l ? l : null;

                int open = sprint == null ? 0 : sprint.getJsonArray("open", new JsonArray()).size();

                int stale = sprint == null ? 0 : sprint.getJsonArray("stale", new JsonArray()).size();

                int waits = waiting.result() == null ? 0 : waiting.result().getInteger("n", 0);

                inputs.put("stale_share", raw(JiraCulture.staleShare(stale, open, waits)));

                extraInputs(inputs, list(extra.result()));

                inputs.put("blocker_resolution_days", raw(blockers.result()));

                inputs.put("spikes_pocs_delivered", raw(c.getInteger("spikes", 0)));

                inputs.put("early_risks_raised", raw(c.getInteger("risks", 0) + c.getInteger("blockers", 0)));

                boolean anyComponents = c.getBoolean("anyComponents", false);

                inputs.put("areas_worked_in", raw(anyComponents || anyPrs ? c.getInteger("areas", 0) : null));

                List<JsonObject> doneRows = list(done.result());

                Integer kudosN = kudos.result() instanceof Number n ? n.intValue() : null;

                Integer cross = anyComponents
                        ? JiraCulture.crossComponent(doneRows, JiraCulture.mainComponent(doneRows), from, lastDay) : null;

                inputs.put("cross_component_and_kudos", raw(cross == null && kudosN == null ? null
                        : (cross == null ? 0 : cross) + (kudosN == null ? 0 : kudosN)));

                List<Double> moods = list(pulses.result()).stream().map(p -> p.getDouble("mood")).toList();

                inputs.put("mood_heavy_weeks", raw(moods.isEmpty() ? null : Math.round(average(moods) * 10) / 10.0));

                return inputs;
            });
        });
    }

    // ------------------------------------------------------------------ groups

    private static void sprintInputs(JsonObject inputs, List<JsonObject> last3, List<JsonObject> last6, List<JsonObject> facts,
                                     List<Future<Object>> utilization)
    {
        List<Double> commits = numbers(last3, "commit");

        inputs.put("commitment_met", raw(commits.isEmpty() ? null : Math.round(average(commits))));

        inputs.put("issues_carried_over", raw(JiraCulture.perSprint(
                last3.stream().mapToInt(m -> m.getJsonArray("carry").size()).sum(), last3.size())));

        List<Double> cycles = new ArrayList<>();

        facts.forEach(f -> f.getJsonArray("cycles").forEach(c -> cycles.add(((Number) c).doubleValue())));

        inputs.put("median_cycle_time", raw(cycles.isEmpty() ? null : SprintMetrics.median(cycles)));

        inputs.put("logged_vs_estimate", effortPredictability(facts));

        List<Double> overloaded = new ArrayList<>();

        for (int i = 0; i < last6.size(); i++)
        {
            Object util = utilization.get(i).result();

            Object commit = last6.get(i).getValue("commit");

            if (util instanceof Number u && u.doubleValue() > 100 && commit instanceof Number c)
            {
                overloaded.add(c.doubleValue());
            }
        }

        inputs.put("delivery_overloaded_sprints", raw(overloaded.isEmpty() ? null : Math.round(average(overloaded))).put("of", overloaded.size()));
    }

    /**
     * "Effort predictability" over the last 3 finished sprints' facts: the average hours ÷ estimate % of the sprints
     * with an estimate; with no estimate at all, the share of done issues finished on or before their first End Time
     * (Dev), with {@code basis: "endTime"} (change culture-data-coverage, design.md decision 5). Missing when neither
     * exists.
     */
    static JsonObject effortPredictability(List<JsonObject> facts)
    {
        List<Double> estimates = numbers(facts, "est");

        if (!estimates.isEmpty())
        {
            return raw(Math.round(average(estimates)));
        }

        int onTime = 0;

        int of = 0;

        for (JsonObject f : facts)
        {
            JsonObject endTime = f.getJsonObject("endTime", new JsonObject());

            onTime += endTime.getInteger("onTime", 0);

            of += endTime.getInteger("of", 0);
        }

        return raw(of == 0 ? null : Math.round(onTime * 100.0 / of)).put("basis", CultureParameters.BASIS_END_TIME);
    }

    /**
     * The bug parameters from {@code work.bugStats} (the quarter's fixes and tickets); all missing with note
     * "source" when {@code q} is null (no bug data at all). Self-picked fixes are missing with note "pool" while
     * {@code unassigned} (bugs moved from unassigned in the quarter, project-wide) is under
     * {@value #CULTURE_MIN_UNASSIGNED_BUGS}.
     */
    static void bugInputs(JsonObject inputs, JsonObject q, int unassigned)
    {
        if (q == null)
        {
            for (String key : List.of("bugs_fixed_without_reopening", "others_bugs_fixed_proactively", "support_tickets_resolved"))
            {
                inputs.put(key, raw(null).put("note", SOURCE));
            }

            return;
        }

        int fixed = q.getInteger("fixedQ", 0);

        int clean = q.getInteger("fixedNoReopen", 0);

        inputs.put("bugs_fixed_without_reopening", raw(fixed == 0 ? null : Math.round(clean * 100.0 / fixed)).put("of", fixed));

        inputs.put("others_bugs_fixed_proactively", unassigned < CULTURE_MIN_UNASSIGNED_BUGS
                ? raw(null).put("note", POOL)
                : raw(q.getInteger("selfPicked")));

        inputs.put("support_tickets_resolved", raw(q.getInteger("supResolvedQ", 0)));
    }

    /**
     * The TFS parameters from {@code work.prStats} of the month ({@code month}) and of the quarter ({@code quarter});
     * the six pull-request-only ones are missing with note "source" when both are null (no pull requests at all).
     * Automation PRs add the quarter's confirmed untracked items, and templates and tests add the done issues labelled
     * template or automation, so both still count from Jira alone. Review comment quality is the month's comments to
     * the standard ({@code std}) ÷ comments written ({@code cm}), missing with note "sample" under
     * {@value #CULTURE_MIN_COMMENTS} comments, whatever {@code prMinSample} says.
     */
    static void prInputs(JsonObject inputs, JsonObject month, JsonObject quarter, int untracked, int templates)
    {
        if (month == null || quarter == null)
        {
            for (String key : TFS_KEYS)
            {
                inputs.put(key, raw(null).put("note", SOURCE));
            }

            inputs.put("automation_prs", raw(untracked));

            inputs.put("tests_templates_ci", raw(templates));

            return;
        }

        boolean mine = !month.getJsonArray("mine", new JsonArray()).isEmpty();

        inputs.put("median_pr_size", raw(mine ? Math.round(month.getDouble("size")) : null));

        inputs.put("pr_reviews_given", raw(month.getJsonArray("rv", new JsonArray()).size()));

        int written = month.getJsonArray("cm", new JsonArray()).size();

        inputs.put("review_comments_standard", written < CULTURE_MIN_COMMENTS
                ? raw(null).put("note", SAMPLE)
                : raw(Math.round(month.getInteger("std", 0) * 100.0 / written)));

        inputs.put("pr_review_turnaround_hours", raw(month.getValue("turnaround")));

        JsonObject builds = quarter.getJsonObject("builds", new JsonObject());

        int judged = builds.getInteger("judged", 0);

        inputs.put("clean_pr_builds", raw(judged == 0 ? null : Math.round(builds.getInteger("clean", 0) * 100.0 / judged))
                .put("of", judged));

        JsonObject kinds = quarter.getJsonObject("kinds", new JsonObject());

        inputs.put("refactor_perf_prs", raw(kinds.getInteger("refactor", 0) + kinds.getInteger("perf", 0)));

        inputs.put("automation_prs", raw(quarter.getInteger("automation", 0) + untracked));

        inputs.put("tests_templates_ci", raw(quarter.getInteger("tests", 0) + templates));
    }

    private static void extraInputs(JsonObject inputs, List<JsonObject> items)
    {
        inputs.put("mid_sprint_work_absorbed", raw(count(items, "midsprint") + count(items, "takeover")));

        inputs.put("helped_others", raw(count(items, "help") + count(items, "takeover")));
    }

    // ------------------------------------------------------------------ helpers

    private static JsonObject raw(Object value)
    {
        return new JsonObject().put("raw", value);
    }

    private static int count(List<JsonObject> items, String kind)
    {
        return (int) items.stream().filter(x -> kind.equals(x.getString("kind"))).count();
    }

    private static List<Double> numbers(List<JsonObject> rows, String key)
    {
        return rows.stream().map(r -> r.getValue(key)).filter(v -> v instanceof Number).map(v -> ((Number) v).doubleValue()).toList();
    }

    private static double average(List<Double> values)
    {
        return values.stream().mapToDouble(Double::doubleValue).sum() / values.size();
    }
}
