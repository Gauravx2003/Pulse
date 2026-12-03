package com.pulse.calc.work;

import com.pulse.calc.core.CalcContext;
import com.pulse.calc.core.Num;
import io.vertx.core.Future;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Tuple;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Predicate;

/**
 * Phase dwell time (change phase-dwell-time-tracker, design.md decisions 1-4; spec work/phase-dwell): where an issue
 * spent its working time between Dev, Review and QA, read from its status transitions, and whether an open issue is
 * stuck waiting on a reviewer or on QA. Pure: the loader passes the rows in.
 *
 * <ol>
 *   <li>{@link #classify}: the phase of a Jira status name, from the name and from how the connector categorised it;</li>
 *   <li>{@link #stints}: the issue's status stints, from its {@code created} event and its status transitions;</li>
 *   <li>{@link #dwell}: working hours and days per phase on the company calendar, with the QA queue/active split;</li>
 *   <li>{@link #bottleneck}: the Review wait or QA wait flag of an open issue.</li>
 * </ol>
 *
 * <p>The loaders {@link #load} and {@link #withPhase} read the rows for many issues at once (design.md decision 5);
 * everything else is pure.
 */
public final class PhaseDwell
{

    public static final String DEV = "dev";

    public static final String REVIEW = "review";

    public static final String QA = "qa";

    public static final String BLOCKED = "blocked";

    public static final String QA_QUEUE = "qaQueue";

    public static final String QA_ACTIVE = "qaActive";

    /** Flag of an open issue stuck in its current review stint. */
    public static final String REVIEW_WAIT = "Review wait";

    /** Flag of an open issue stuck in its current QA stint. */
    public static final String QA_WAIT = "QA wait";

    /**
     * Jira statuses an issue goes to when Dev hands it to QA, lower case: the QA phase here and the end of Dev in
     * On-time delivery ({@code WorkloadFormulas.DEV_DELIVERY}), so the two cannot drift apart.
     */
    static final String[] QA_STATUSES = {"in qa"};

    /**
     * The connector's default Waiting statuses other than QA ({@code JiraMapper.DEFAULT_WAITING_STATUSES}), lower
     * case: Blocked even when no issue holds them today.
     */
    static final List<String> DEFAULT_WAITING = List.of(JiraHygiene.WAITING.toLowerCase(Locale.ROOT),
            JiraHygiene.BLOCKED.toLowerCase(Locale.ROOT));

    private static final String[] PHASES_ORDER = {DEV, REVIEW, QA, BLOCKED};

    /** Counting a stint never caps a day at {@code dayHours}: a phase day is the whole window. */
    private static final double NO_DAY_CAP = 24.0;

    private PhaseDwell()
    {
    }

    // ------------------------------------------------------------------ classify

    /**
     * The name map of {@link #classify} from the rows of
     * {@code SELECT DISTINCT lower(status_name) AS name, status, waiting FROM issues_with_assignee}: one name may
     * come with several rows.
     *
     * @return {@code {name: {inProgress, waiting}}}, true when any issue holding that name today is In Progress, or
     *         Waiting
     */
    public static JsonObject nameMap(JsonArray rows)
    {
        JsonObject out = new JsonObject();

        if (rows == null)
        {
            return out;
        }

        for (Object item : rows)
        {
            JsonObject row = (JsonObject) item;

            String name = lower(row.getString("name"));

            if (name == null)
            {
                continue;
            }

            JsonObject entry = out.getJsonObject(name);

            if (entry == null)
            {
                entry = new JsonObject().put("inProgress", false).put("waiting", false);

                out.put(name, entry);
            }

            if ("In Progress".equals(row.getString("status")))
            {
                entry.put("inProgress", true);
            }

            if (Boolean.TRUE.equals(row.getBoolean("waiting")))
            {
                entry.put("waiting", true);
            }
        }

        return out;
    }

    /** Whether a Jira status name is a QA status ({@link #QA_STATUSES}), ignoring case. */
    public static boolean isQa(String name)
    {
        String n = lower(name);

        return n != null && List.of(QA_STATUSES).contains(n);
    }

    /**
     * The phase of a Jira status name (design.md decision 2), in this order, ignoring case: a name containing
     * "review" is Review; a {@link #QA_STATUSES} name is QA; a Waiting name (Waiting on any issue holding it today, or
     * a connector default) is Blocked; a name some issue holding it today counts as In Progress is Dev.
     *
     * @param nameMap {@link #nameMap}
     * @return {@link #DEV}, {@link #REVIEW}, {@link #QA}, {@link #BLOCKED}, or null: To Do, Done and names no issue
     *         holds today belong to no phase
     */
    public static String classify(String name, JsonObject nameMap)
    {
        String n = lower(name);

        if (n == null)
        {
            return null;
        }

        if (n.contains("review"))
        {
            return REVIEW;
        }

        for (String qa : QA_STATUSES)
        {
            if (qa.equals(n))
            {
                return QA;
            }
        }

        JsonObject entry = nameMap == null ? null : nameMap.getJsonObject(n);

        if (DEFAULT_WAITING.contains(n) || entry != null && entry.getBoolean("waiting", false))
        {
            return BLOCKED;
        }

        if (entry != null && entry.getBoolean("inProgress", false))
        {
            return DEV;
        }

        return null;
    }

    // ------------------------------------------------------------------ stints

    /**
     * The status stints of one issue (design.md decision 1). Stint <i>i</i> runs from transition <i>i</i> to
     * transition <i>i+1</i> in status {@code toValue}; the first transition's {@code fromValue} covers the time from
     * the {@code created} event to it; the last stint is open ({@code endsAt} null) and runs to now.
     *
     * @param events  the issue's {@code created} event and status transitions, ordered by {@code occurredAt}, then
     *                external id: {@code [{kind, occurredAt, fromValue, toValue}]}; other events are ignored
     * @param nameMap {@link #nameMap}
     * @return {@code [{status, phase, startsAt, endsAt}]}; empty when the issue has no status transition
     */
    public static JsonArray stints(JsonArray events, JsonObject nameMap)
    {
        JsonArray out = new JsonArray();

        if (events == null)
        {
            return out;
        }

        Object created = null;

        JsonArray transitions = new JsonArray();

        for (Object item : events)
        {
            JsonObject event = (JsonObject) item;

            if ("created".equals(event.getString("kind")) && created == null)
            {
                created = event.getValue("occurredAt");
            }
            else if ("transition".equals(event.getString("kind")) && event.getValue("occurredAt") != null)
            {
                transitions.add(event);
            }
        }

        if (transitions.isEmpty())
        {
            return out;
        }

        JsonObject first = transitions.getJsonObject(0);

        Instant createdAt = WorkIntervals.instant(created);

        if (createdAt != null && first.getString("fromValue") != null
                && createdAt.isBefore(WorkIntervals.instant(first.getValue("occurredAt"))))
        {
            out.add(stint(first.getString("fromValue"), nameMap, created, first.getValue("occurredAt")));
        }

        for (int i = 0; i < transitions.size(); i++)
        {
            JsonObject t = transitions.getJsonObject(i);

            Object endsAt = i + 1 < transitions.size() ? transitions.getJsonObject(i + 1).getValue("occurredAt") : null;

            out.add(stint(t.getString("toValue"), nameMap, t.getValue("occurredAt"), endsAt));
        }

        return out;
    }

    // ------------------------------------------------------------------ dwell

    /**
     * Working hours and days per phase (design.md decisions 3 and 4). Each stint of a phase is counted by
     * {@link WorkIntervals#hours} on the <b>company</b> calendar, inside the working-day window and never after now;
     * a day is the window's length. With Start Time (QA), each QA stint is cut at it into Queue (before) and Active
     * QA (from it on).
     *
     * @param stints  {@link #stints}
     * @param qaStart Start Time (QA): the {@code starts_at} of the issue's {@code qa} work interval, or null
     * @param company the company's working days (weekdays without company holidays): a wait does not stop when the
     *                assignee is on leave
     * @param rules   the rule set in force: {@code workday.start}, {@code workday.end}
     * @return {@code {hasHistory, phases: {dev, review, qa, blocked, qaQueue?, qaActive?: {hours, days}},
     *         current: {phase, since, hours, days} | null, bottleneck: null}}; days rounded to 0.1, hours to 0.01;
     *         without history, {@code phases} is empty
     */
    public static JsonObject dwell(JsonArray stints, Object qaStart, Predicate<LocalDate> company, JsonObject rules,
                                   LocalDate today, Instant now)
    {
        JsonObject out = new JsonObject()
                .put("hasHistory", stints != null && !stints.isEmpty())
                .put("phases", new JsonObject())
                .putNull("current")
                .putNull("bottleneck");

        if (stints == null || stints.isEmpty())
        {
            return out;
        }

        Instant split = WorkIntervals.instant(qaStart);

        Map<String, JsonArray> buckets = new LinkedHashMap<>();

        for (String phase : PHASES_ORDER)
        {
            buckets.put(phase, new JsonArray());
        }

        for (Object item : stints)
        {
            JsonObject stint = (JsonObject) item;

            String phase = stint.getString("phase");

            if (phase == null)
            {
                continue;
            }

            buckets.get(phase).add(interval(stint.getValue("startsAt"), stint.getValue("endsAt")));

            if (QA.equals(phase) && split != null)
            {
                splitQa(stint, split, buckets);
            }
        }

        JsonObject counting = rules.copy().put("dayHours", NO_DAY_CAP);

        double window = WorkIntervals.windowHours(rules);

        JsonObject phases = out.getJsonObject("phases");

        for (Map.Entry<String, JsonArray> bucket : buckets.entrySet())
        {
            double hours = WorkIntervals.total(WorkIntervals.hours(bucket.getValue(), LocalDate.MIN, today, company,
                    counting, today, now));

            phases.put(bucket.getKey(), amount(hours, window));
        }

        JsonObject last = stints.getJsonObject(stints.size() - 1);

        if (last.getValue("endsAt") == null && last.getString("phase") != null)
        {
            double hours = WorkIntervals.total(WorkIntervals.hours(new JsonArray().add(interval(last.getValue("startsAt"), null)),
                    LocalDate.MIN, today, company, counting, today, now));

            out.put("current", amount(hours, window)
                    .put("phase", last.getString("phase"))
                    .put("since", text(last.getValue("startsAt"))));
        }

        return out;
    }

    // ------------------------------------------------------------------ bottleneck

    /**
     * The phase bottleneck of an issue (spec work/phase-dwell "Phase bottleneck flags"): Review wait when its current
     * stint is in a Review status for more than {@code reviewWaitAlertDays} working days, QA wait when it is in a QA
     * status for more than {@code qaWaitAlertDays}. Earlier stints do not count. A Done or dormant issue is never
     * flagged. High past {@link WorkThresholds#PHASE_WAIT_HIGH} times the threshold, else Medium.
     *
     * @param dwell   {@link #dwell}, or null
     * @param status  the issue's Pulse status (To Do / In Progress / In Review / Done)
     * @param dormant whether the issue is Dormant (no activity by anyone in the activity window)
     * @return {@code {flag, days, threshold, severity}}, or null when no flag applies
     */
    public static JsonObject bottleneck(JsonObject dwell, String status, boolean dormant, JsonObject rules)
    {
        if (dwell == null || dormant || "Done".equals(status))
        {
            return null;
        }

        JsonObject current = dwell.getJsonObject("current");

        if (current == null)
        {
            return null;
        }

        String phase = current.getString("phase");

        String flag;

        int threshold;

        if (REVIEW.equals(phase))
        {
            flag = REVIEW_WAIT;
            threshold = threshold(rules, "reviewWaitAlertDays");
        }
        else if (QA.equals(phase))
        {
            flag = QA_WAIT;
            threshold = threshold(rules, "qaWaitAlertDays");
        }
        else
        {
            return null;
        }

        double limit = threshold * WorkIntervals.windowHours(rules);

        double hours = current.getDouble("hours", 0.0);

        if (limit <= 0 || hours <= limit)
        {
            return null;
        }

        return new JsonObject()
                .put("flag", flag)
                .put("days", current.getDouble("days"))
                .put("threshold", threshold)
                .put("severity", hours > WorkThresholds.PHASE_WAIT_HIGH * limit ? "High" : "Medium");
    }

    // ------------------------------------------------------------------ team card

    /** The Team card lists at most this many stalled issues (spec work/team-utilization "Stalled list"). */
    public static final int STALLED_LIMIT = 5;

    /** The phases the Team card averages, in its order. */
    private static final String[] AVERAGED = {DEV, REVIEW, QA, BLOCKED};

    /**
     * Average working time per phase of the issues done in a period (design.md decision 8). An issue counts when its
     * history reaches a status with no phase ({@code current} null): a Done issue whose history stops in a phase, such
     * as a seed issue with only "Status → In Progress", would otherwise run on to now.
     *
     * @param dwells {@link #dwell} of each issue done in the period
     * @return {@code {n, phases: {dev, review, qa, blocked: {hours, days}}}}: the mean per issue, days rounded to 0.1;
     *         {@code phases} is empty when {@code n} is 0
     */
    public static JsonObject averages(List<JsonObject> dwells, JsonObject rules)
    {
        double[] sums = new double[AVERAGED.length];

        int n = 0;

        for (JsonObject dwell : dwells)
        {
            if (dwell == null || !dwell.getBoolean("hasHistory", false) || dwell.getValue("current") != null)
            {
                continue;
            }

            n++;

            JsonObject phases = dwell.getJsonObject("phases", new JsonObject());

            for (int i = 0; i < AVERAGED.length; i++)
            {
                JsonObject amount = phases.getJsonObject(AVERAGED[i]);

                sums[i] += amount == null ? 0 : amount.getDouble("hours", 0.0);
            }
        }

        JsonObject phases = new JsonObject();

        if (n > 0)
        {
            double window = WorkIntervals.windowHours(rules);

            for (int i = 0; i < AVERAGED.length; i++)
            {
                phases.put(AVERAGED[i], amount(sums[i] / n, window));
            }
        }

        return new JsonObject().put("n", n).put("phases", phases);
    }

    /**
     * The open issues stalled in review or QA right now (design.md decision 8): those with a {@code phase.bottleneck},
     * longest current wait first, at most {@link #STALLED_LIMIT}.
     *
     * @param open  the team's {@code work.openIssues} issues, each with {@code phase}
     * @param names person id to name, for the assignee
     * @return {@code {items: [{key, summary, assigneeId, assignee, phase, flag, days, threshold, severity}], total}}
     */
    public static JsonObject stalled(List<JsonObject> open, Map<String, String> names)
    {
        List<JsonObject> flagged = new ArrayList<>();

        for (JsonObject issue : open)
        {
            JsonObject phase = issue.getJsonObject("phase");

            if (phase != null && phase.getJsonObject("bottleneck") != null && phase.getJsonObject("current") != null)
            {
                flagged.add(issue);
            }
        }

        flagged.sort((a, b) ->
        {
            int byWait = Double.compare(waitHours(b), waitHours(a));

            return byWait != 0 ? byWait : String.valueOf(a.getString("key")).compareTo(String.valueOf(b.getString("key")));
        });

        JsonArray items = new JsonArray();

        for (JsonObject issue : flagged.subList(0, Math.min(STALLED_LIMIT, flagged.size())))
        {
            JsonObject phase = issue.getJsonObject("phase");

            JsonObject bottleneck = phase.getJsonObject("bottleneck");

            String assigneeId = issue.getValue("assigneeId") == null ? null : issue.getValue("assigneeId").toString();

            items.add(new JsonObject()
                    .put("key", issue.getString("key"))
                    .put("summary", issue.getString("summary"))
                    .put("assigneeId", assigneeId)
                    .put("assignee", assigneeId == null ? null : names.get(assigneeId))
                    .put("phase", phase.getJsonObject("current").getString("phase"))
                    .put("flag", bottleneck.getString("flag"))
                    .put("days", bottleneck.getDouble("days"))
                    .put("threshold", bottleneck.getInteger("threshold"))
                    .put("severity", bottleneck.getString("severity")));
        }

        return new JsonObject().put("items", items).put("total", flagged.size());
    }

    private static double waitHours(JsonObject issue)
    {
        return issue.getJsonObject("phase").getJsonObject("current").getDouble("hours", 0.0);
    }

    // ------------------------------------------------------------------ loading

    /**
     * The {@code created} event and the status transitions of the issues, ordered per issue by time, then external
     * id (seed "last activity" transitions have no {@code field} and are left out).
     */
    private static final String TRANSITIONS = """
            SELECT issue_id::text AS "issueId", kind, occurred_at AS "occurredAt", from_value AS "fromValue",
                   to_value AS "toValue"
            FROM issue_events
            WHERE issue_id = ANY($1::uuid[]) AND (kind = 'created' OR (kind = 'transition' AND field = 'status'))
            ORDER BY issue_id, occurred_at, external_id""";

    /** How the connector categorised each Jira status name an issue holds today (design.md decision 2). */
    private static final String NAME_MAP = """
            SELECT DISTINCT lower(status_name) AS name, status, waiting
            FROM issues_with_assignee WHERE status_name IS NOT NULL""";

    /** Start Time (QA): the start of each issue's {@code qa} work interval (V295). */
    private static final String QA_STARTS = """
            SELECT issue_id::text AS "issueId", min(starts_at) AS "startsAt"
            FROM issue_work_intervals
            WHERE kind = 'qa' AND starts_at IS NOT NULL AND issue_id = ANY($1::uuid[])
            GROUP BY issue_id""";

    /**
     * The {@link #stints} of many issues at once: one query each for the transitions and the name map. Used by the
     * Daily update compliance of Discipline ({@link DailyUpdates}) to know when each issue was In Progress.
     *
     * @param issueIds issue ids (uuid text)
     * @return {@code {issueId: stints}}, one entry per id (empty without status history)
     */
    public static Future<JsonObject> stintsOf(CalcContext ctx, List<String> issueIds)
    {
        if (issueIds.isEmpty())
        {
            return Future.succeededFuture(new JsonObject());
        }

        UUID[] ids = issueIds.stream().map(UUID::fromString).toArray(UUID[]::new);

        Future<JsonArray> events = WorkSql.rows(ctx, TRANSITIONS, Tuple.of((Object) ids));

        Future<JsonArray> names = WorkSql.rows(ctx, NAME_MAP);

        return Future.all(events, names).map(all ->
        {
            JsonObject nameMap = nameMap(names.result());

            Map<String, JsonArray> byIssue = new LinkedHashMap<>();

            for (Object item : events.result())
            {
                JsonObject event = (JsonObject) item;

                byIssue.computeIfAbsent(event.getString("issueId"), k -> new JsonArray()).add(event);
            }

            JsonObject out = new JsonObject();

            for (String id : issueIds)
            {
                out.put(id, stints(byIssue.get(id), nameMap));
            }

            return out;
        });
    }

    /**
     * {@link #dwell} of many issues at once, on the company calendar: one query each for the transitions, the name
     * map and the QA starts. {@code bottleneck} is null; {@link #withPhase} sets it.
     *
     * @param issueIds issue ids (uuid text)
     * @return {@code {issueId: dwell}}, one entry per id
     */
    public static Future<JsonObject> load(CalcContext ctx, List<String> issueIds)
    {
        if (issueIds.isEmpty())
        {
            return Future.succeededFuture(new JsonObject());
        }

        UUID[] ids = issueIds.stream().map(UUID::fromString).toArray(UUID[]::new);

        Future<JsonArray> events = WorkSql.rows(ctx, TRANSITIONS, Tuple.of((Object) ids));

        Future<JsonArray> names = WorkSql.rows(ctx, NAME_MAP);

        Future<JsonArray> qaStarts = WorkSql.rows(ctx, QA_STARTS, Tuple.of((Object) ids));

        Future<WorkloadFormulas.Days> days = WorkloadFormulas.days(ctx, null);

        return Future.all(events, names, qaStarts, days).map(all ->
        {
            JsonObject nameMap = nameMap(names.result());

            Map<String, JsonArray> byIssue = new LinkedHashMap<>();

            for (Object item : events.result())
            {
                JsonObject event = (JsonObject) item;

                byIssue.computeIfAbsent(event.getString("issueId"), k -> new JsonArray()).add(event);
            }

            JsonObject starts = new JsonObject();

            for (Object item : qaStarts.result())
            {
                JsonObject row = (JsonObject) item;

                starts.put(row.getString("issueId"), row.getValue("startsAt"));
            }

            JsonObject out = new JsonObject();

            for (String id : issueIds)
            {
                out.put(id, dwell(stints(byIssue.get(id), nameMap), starts.getValue(id), days.result().company(),
                        ctx.rules(), ctx.today(), ctx.now()));
            }

            return out;
        });
    }

    /**
     * Puts {@code phase} ({@link #dwell} with its {@link #bottleneck}) on each issue row ({@code id}, {@code status},
     * and {@code lastAnyActivity} when known, for Dormant), in place, before {@code Workload.flags} reads it.
     *
     * @return the same rows
     */
    public static Future<List<JsonObject>> withPhase(CalcContext ctx, List<JsonObject> rows)
    {
        List<String> ids = new ArrayList<>();

        for (JsonObject row : rows)
        {
            if (row.getString("id") != null)
            {
                ids.add(row.getString("id"));
            }
        }

        return load(ctx, ids).map(dwells ->
        {
            for (JsonObject row : rows)
            {
                JsonObject dwell = row.getString("id") == null ? null : dwells.getJsonObject(row.getString("id"));

                if (dwell == null)
                {
                    continue;
                }

                boolean dormant = Workload.dormant(row, ctx.today(), ctx.rules());

                row.put("phase", dwell.put("bottleneck", bottleneck(dwell, row.getString("status"), dormant, ctx.rules())));
            }

            return rows;
        });
    }

    // ------------------------------------------------------------------ helpers

    private static JsonObject stint(String status, JsonObject nameMap, Object startsAt, Object endsAt)
    {
        return new JsonObject()
                .put("status", status)
                .put("phase", classify(status, nameMap))
                .put("startsAt", text(startsAt))
                .put("endsAt", text(endsAt));
    }

    /** Adds the parts of a QA stint before and from Start Time (QA) to the queue and active buckets. */
    private static void splitQa(JsonObject stint, Instant split, Map<String, JsonArray> buckets)
    {
        Object startsAt = stint.getValue("startsAt");

        Object endsAt = stint.getValue("endsAt");

        Instant start = WorkIntervals.instant(startsAt);

        Instant end = WorkIntervals.instant(endsAt);

        JsonArray queue = buckets.computeIfAbsent(QA_QUEUE, k -> new JsonArray());

        JsonArray active = buckets.computeIfAbsent(QA_ACTIVE, k -> new JsonArray());

        if (!split.isAfter(start))
        {
            active.add(interval(startsAt, endsAt));
        }
        else if (end != null && !split.isBefore(end))
        {
            queue.add(interval(startsAt, endsAt));
        }
        else
        {
            queue.add(interval(startsAt, split.toString()));

            active.add(interval(split.toString(), endsAt));
        }
    }

    private static JsonObject interval(Object startsAt, Object endsAt)
    {
        return new JsonObject().put("startsAt", text(startsAt)).put("endsAt", text(endsAt));
    }

    private static JsonObject amount(double hours, double window)
    {
        double days = window > 0 ? hours / window : 0;

        return new JsonObject().put("hours", Num.round(hours, 2)).put("days", Num.round(days, 1));
    }

    private static int threshold(JsonObject rules, String key)
    {
        Object value = rules == null ? null : rules.getValue(key);

        return value instanceof Number n ? n.intValue() : 2;
    }

    /** A timestamp as ISO text with an offset (a string as given; an instant or offset date-time formatted). */
    private static String text(Object value)
    {
        if (value == null)
        {
            return null;
        }

        return value instanceof String s ? s : WorkIntervals.instant(value).toString();
    }

    private static String lower(String name)
    {
        return name == null || name.isBlank() ? null : name.strip().toLowerCase(Locale.ROOT);
    }
}
