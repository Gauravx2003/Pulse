package com.pulse.calc.work;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Predicate;

/**
 * Hours logged from Jira work intervals (change jira-derived-hours, design.md decision 5; spec
 * work/effort-extra-mile "Hours from work intervals"). A work interval is the time an issue spent between its
 * Start and End fields; this splits one person's intervals into hours per day:
 *
 * <ol>
 *   <li>clip each interval to [start, min(end, now)] in Asia/Kolkata, never after today; an open interval
 *       (no end) counts up to now;</li>
 *   <li>on each working day of the person in that span (a weekday that is not a company holiday, a leave or a
 *       customer-visit day, as {@code WorkloadFormulas.Days#person}), take the overlap with the working-day
 *       window ({@code workday.start}-{@code workday.end});</li>
 *   <li>merge the person's overlapping pieces of the same day, so a Dev and a QA interval, or two issues in
 *       progress at once, count each hour once;</li>
 *   <li>cap the day at {@code dayHours}.</li>
 * </ol>
 *
 * <p>An interval without a start (a cleared field, or an issue that gained Jira time tracking) and one whose end
 * is not after its start count nothing. Effort item hours of one issue are the same split of that issue's own
 * intervals, before the merge with the person's other issues.
 *
 * <p>Input: {@code [{startsAt, endsAt}]} with ISO date-times with an offset (as PostgreSQL returns
 * {@code timestamptz}); {@code endsAt} null while open. Output: {@code {"2026-09-21": 4.0, ...}}, only days with
 * hours, in date order.
 */
public final class WorkIntervals
{

    /** The company time zone: the window and the days are read here. */
    public static final ZoneId ZONE = ZoneId.of("Asia/Kolkata");

    private static final LocalTime DEFAULT_START = LocalTime.of(10, 0);

    private static final LocalTime DEFAULT_END = LocalTime.of(18, 0);

    private static final double SECONDS_PER_HOUR = 3600.0;

    private WorkIntervals()
    {
    }

    /**
     * One person's hours per day from {@code from} to {@code to} (both inclusive).
     *
     * @param intervals {@code [{startsAt, endsAt}]} of one person (or of one issue, for its Effort hours)
     * @param working   whether a day is one of the person's working days (weekday, no holiday, leave or visit)
     * @param rules     the rule set in force: {@code workday.start}, {@code workday.end}, {@code dayHours}
     * @param today     the company's today; no hours are counted after it
     * @param now       the current instant; an open interval counts up to it
     */
    public static JsonObject hours(JsonArray intervals, LocalDate from, LocalDate to, Predicate<LocalDate> working,
                                   JsonObject rules, LocalDate today, Instant now)
    {
        LocalTime windowStart = time(rules, "start", DEFAULT_START);

        LocalTime windowEnd = time(rules, "end", DEFAULT_END);

        double dayHours = rules.getDouble("dayHours", 8.0);

        JsonObject out = new JsonObject();

        if (!windowEnd.isAfter(windowStart) || intervals == null)
        {
            return out;
        }

        // never after today: the latest instant counted is the end of today, or now when it comes first
        Instant endOfToday = today.plusDays(1).atStartOfDay(ZONE).toInstant();

        Instant limit = now.isBefore(endOfToday) ? now : endOfToday;

        Map<LocalDate, List<Instant[]>> pieces = new TreeMap<>();

        for (Object item : intervals)
        {
            JsonObject interval = (JsonObject) item;

            Instant start = instant(interval.getValue("startsAt"));

            if (start == null)
            {
                continue;
            }

            Instant end = instant(interval.getValue("endsAt"));

            if (end != null && !end.isAfter(start))
            {
                continue;
            }

            Instant stop = end == null || end.isAfter(limit) ? limit : end;

            if (!stop.isAfter(start))
            {
                continue;
            }

            split(start, stop, from, to, working, windowStart, windowEnd, pieces);
        }

        for (Map.Entry<LocalDate, List<Instant[]>> day : pieces.entrySet())
        {
            double hours = Math.min(merged(day.getValue()) / SECONDS_PER_HOUR, dayHours);

            if (hours > 0)
            {
                out.put(day.getKey().toString(), hours);
            }
        }

        return out;
    }

    /**
     * One person's load per day from {@code from} to {@code to}: like {@link #hours}, but each issue is split on
     * its own (its Dev and QA intervals merged, the day capped at {@code dayHours}) and the issues are summed, not
     * merged. Two issues in progress over the whole window make a 16-hour load on an 8-hour day. This feeds the
     * utilization heatmap only ({@code TeamViews.dayUtilization}); hours logged stay {@link #hours}, the time
     * actually covered. Intervals without an {@code issueId} each count as their own issue.
     *
     * <p>A sub-task ({@code issueType}, as the Jira Hygiene WIP rule reads it) is not summed: it runs alongside its
     * parent Story or Task, and summing both read as 400-500% utilization. So that sub-task work is never lost (a
     * person may hold only sub-tasks), a day's load is never below the time all the intervals cover, merged.
     *
     * <p>A day's load is capped at {@value #MAX_DAY_LOAD_PCT}% of {@code dayHours}: several issues in parallel still
     * read as Critical, without 300-500% days, and the hours logged (and the period's utilization) built on the
     * load stay realistic.
     */
    public static JsonObject load(JsonArray intervals, LocalDate from, LocalDate to, Predicate<LocalDate> working,
                                  JsonObject rules, LocalDate today, Instant now)
    {
        JsonObject out = new JsonObject();

        if (intervals == null)
        {
            return out;
        }

        Map<String, JsonArray> byIssue = new LinkedHashMap<>();

        int unnamed = 0;

        for (Object item : intervals)
        {
            JsonObject interval = (JsonObject) item;

            if (subTask(interval.getString("issueType")))
            {
                continue;
            }

            String issue = interval.getString("issueId");

            byIssue.computeIfAbsent(issue != null ? "id:" + issue : "row:" + unnamed++, k -> new JsonArray()).add(item);
        }

        Map<String, Double> sums = new TreeMap<>();

        // the time covered, sub-tasks included: the floor of each day's load
        JsonObject covered = hours(intervals, from, to, working, rules, today, now);

        for (String day : covered.fieldNames())
        {
            sums.put(day, covered.getDouble(day));
        }

        Map<String, Double> summed = new TreeMap<>();

        for (JsonArray issue : byIssue.values())
        {
            JsonObject hours = hours(issue, from, to, working, rules, today, now);

            for (String day : hours.fieldNames())
            {
                summed.merge(day, hours.getDouble(day), Double::sum);
            }
        }

        summed.forEach((day, value) -> sums.merge(day, value, Math::max));

        double cap = maxDayLoad(rules);

        sums.forEach((day, value) -> out.put(day, Math.min(value, cap)));

        return out;
    }

    /**
     * Whether an issue's work intervals count as logged effort at all. An interval with {@code active} (its issue's
     * status history, {@link #withActive}) always does: {@link #issueEffort} counts only the time inside those periods.
     * Without history, the issue's status today decides: not To Do (a Dev window set ahead of time is a plan, not
     * work done), not waiting on someone else (In QA, or a Waiting status such as Waiting or Blocked,
     * {@link Workload#waitsOnOthers}). {@code status} is Pulse's status; null counts.
     */
    static boolean counts(JsonObject interval)
    {
        if (interval.getValue("active") instanceof JsonArray)
        {
            return true;
        }

        // an explicitly logged window records time spent, whatever the issue waits on today
        return !"To Do".equals(interval.getString("status")) && (bounded(interval) || !Workload.waitsOnOthers(interval));
    }

    /** {@code endSource} of an interval whose End Time field is set in the tool ({@code JiraMapper.intervals}). */
    public static final String END_FROM_FIELD = "field";

    /**
     * Whether the interval is an explicitly logged window of one day: its Start and End Time fields both set
     * ({@code endSource} {@value #END_FROM_FIELD}, not ended by the resolution nor still open) and on the same day.
     * Such a window records the time spent (15:50-16:15 after the customer was asked), so the issue's status during it
     * (Waiting while the customer replies) does not cut it ({@link #withActive}). A window over several days, even with
     * both fields set, is a span the issue sat in, so it counts only while the issue was In Progress or In Review: a
     * batch of tickets given 1 Oct - 2 Dec and moved out of To Do on 2 Dec is no load before then.
     */
    static boolean bounded(JsonObject interval)
    {
        Instant start = instant(interval.getValue("startsAt"));

        Instant end = instant(interval.getValue("endsAt"));

        return END_FROM_FIELD.equals(interval.getString("endSource")) && start != null && end != null
                && start.atZone(ZONE).toLocalDate().equals(end.atZone(ZONE).toLocalDate());
    }

    /**
     * The hours of an explicitly logged same-day window shorter than half an hour: its duration to the tenth of an
     * hour (25 min is 0.4 h), never below 0.1 h, rather than {@link Workload#sameDayHours}' 2 h default, which stays for
     * a date without a time (no duration) and for windows not logged explicitly.
     */
    static double loggedShortHours(Instant start, Instant end)
    {
        double hours = (end.toEpochMilli() - start.toEpochMilli()) / 3_600_000.0;

        return Math.max(0.1, Math.round(hours * 10) / 10.0);
    }

    /**
     * Whether a status stint's phase ({@link PhaseDwell#classify}) is active dev work: Dev (In Progress) or Review
     * (In Review). QA, Blocked (Waiting, Blocked) and no phase (To Do, Done, a status no issue holds today) are not.
     */
    static boolean activePhase(String phase)
    {
        return PhaseDwell.DEV.equals(phase) || PhaseDwell.REVIEW.equals(phase);
    }

    /** The start of time for {@link #withActive}: before an issue's status history, every instant counts. */
    private static final String BEFORE_HISTORY = Instant.EPOCH.toString();

    /**
     * Copies of the intervals, each with {@code active}: the periods its issue was in active dev work
     * ({@link #activePhase}), {@code [{startsAt, endsAt}]} with {@code endsAt} null for one still running, read from
     * its status stints ({@link PhaseDwell#stintsOf}). The time before the first stint (before the issue existed in
     * Jira) is active too: a ticket logged after the work, with its Dev window filled in afterwards, has no status to
     * judge that time by, and its window is the record of the work. An interval whose issue has no status history (no
     * stints) gets none and falls back to the issue's status today ({@link #counts}). An explicitly logged one-day
     * window ({@link #bounded}) gets none either: it counts its time even while the issue waited. Every other window
     * (several days, or End Time blank) is cut to the active periods.
     *
     * @param stintsByIssue {@code {issueId: [{phase, startsAt, endsAt}]}}
     */
    public static JsonArray withActive(JsonArray intervals, JsonObject stintsByIssue)
    {
        JsonArray out = new JsonArray();

        if (intervals == null)
        {
            return out;
        }

        for (Object item : intervals)
        {
            JsonObject interval = ((JsonObject) item).copy();

            String issue = interval.getString("issueId");

            JsonArray stints = issue == null || stintsByIssue == null || bounded(interval) ? null : stintsByIssue.getJsonArray(issue);

            if (stints != null && !stints.isEmpty())
            {
                JsonArray active = new JsonArray();

                Instant first = null;

                for (Object s : stints)
                {
                    Instant at = instant(((JsonObject) s).getValue("startsAt"));

                    first = at != null && (first == null || at.isBefore(first)) ? at : first;
                }

                if (first != null)
                {
                    active.add(new JsonObject().put("startsAt", BEFORE_HISTORY).put("endsAt", first.toString()));
                }

                for (Object s : stints)
                {
                    JsonObject stint = (JsonObject) s;

                    if (activePhase(stint.getString("phase")))
                    {
                        active.add(new JsonObject().put("startsAt", stint.getValue("startsAt")).put("endsAt", stint.getValue("endsAt")));
                    }
                }

                interval.put("active", active);
            }

            out.add(interval);
        }

        return out;
    }

    /**
     * The parts of the window {@code start} to {@code end} (null: still open) inside the {@code active} periods, as
     * intervals {@code [{startsAt, endsAt}]} ({@code endsAt} null when both are open).
     */
    static JsonArray clip(Instant start, Instant end, JsonArray active)
    {
        JsonArray out = new JsonArray();

        for (Object item : active)
        {
            JsonObject period = (JsonObject) item;

            Instant from = instant(period.getValue("startsAt"));

            Instant until = instant(period.getValue("endsAt"));

            if (from == null)
            {
                continue;
            }

            Instant s = from.isAfter(start) ? from : start;

            Instant e = end == null ? until : until == null ? end : until.isBefore(end) ? until : end;

            if (e == null || s.isBefore(e))
            {
                out.add(new JsonObject().put("startsAt", s.toString()).put("endsAt", e == null ? null : e.toString()));
            }
        }

        return out;
    }

    /** The share of the window {@code start} to {@code end} inside the {@code active} periods, 0 to 1. */
    static double activeShare(Instant start, Instant end, JsonArray active)
    {
        if (!end.isAfter(start))
        {
            // a date without a time: active when a period holds that instant
            return clip(start, start.plusSeconds(1), active).isEmpty() ? 0 : 1;
        }

        long inside = 0;

        for (Object item : clip(start, end, active))
        {
            JsonObject part = (JsonObject) item;

            inside += instant(part.getValue("endsAt")).toEpochMilli() - instant(part.getValue("startsAt")).toEpochMilli();
        }

        return Math.min(1, (double) inside / (end.toEpochMilli() - start.toEpochMilli()));
    }

    /**
     * One issue's effort per day from its work intervals, weighted as the unestimated Dev window is
     * ({@link Workload#unestimatedDailyHours}, {@link Workload#sameDayHours}), so an open window never reads as a
     * whole working day of effort on one ticket:
     * <ul>
     *   <li>an interval that starts and ends on the same day: its duration rounded to the half hour, at most
     *       {@value Workload#SAME_DAY_MAX_HOURS} (under half an hour {@value Workload#SAME_DAY_DEFAULT_HOURS}), on that day once it has started (a working day of the
     *       person, from {@code from} to {@code to}, never after today);</li>
     *   <li>any other interval (over several days, or still open): the time it covers each day as {@link #hours}
     *       splits it, at most the issue type's daily hours (2 h for a Sub-task or Bug, else 3 h).</li>
     * </ul>
     * Two intervals of the issue on one day (Dev and QA) count the larger. An explicitly logged one-day window
     * ({@link #bounded}: Start and End Time both set, the same day) counts in full whatever the issue's status during it,
     * and when shorter than half an hour its own duration ({@link #loggedShortHours}), not the 2 h default. Any other
     * window (several days, or End Time blank), with the issue's
     * status history ({@code active}, {@link #withActive}), counts only the time it was In Progress or In Review: a
     * several-day interval covers only its active parts, a same-day one its hours times the share of its window that
     * was active. Without history, nothing while the issue is To Do, nor (open-ended) while it waits on someone else
     * ({@link #counts}).
     *
     * @param intervals {@code [{startsAt, endsAt, endSource, issueType, status, statusName, waiting, active}]} of one
     *                  issue
     */
    public static JsonObject issueEffort(JsonArray intervals, LocalDate from, LocalDate to, Predicate<LocalDate> working,
                                         JsonObject rules, LocalDate today, Instant now)
    {
        JsonObject out = new JsonObject();

        if (intervals == null)
        {
            return out;
        }

        Instant endOfToday = today.plusDays(1).atStartOfDay(ZONE).toInstant();

        Instant limit = now.isBefore(endOfToday) ? now : endOfToday;

        Map<String, Double> days = new TreeMap<>();

        for (Object item : intervals)
        {
            JsonObject interval = (JsonObject) item;

            if (!counts(interval))
            {
                continue;
            }

            Instant start = instant(interval.getValue("startsAt"));

            Instant end = instant(interval.getValue("endsAt"));

            // a window that starts and ends at the same instant is a date without a time: the same-day default
            if (start == null || end != null && end.isBefore(start) || !start.isBefore(limit))
            {
                continue;
            }

            LocalDate first = start.atZone(ZONE).toLocalDate();

            JsonArray active = interval.getValue("active") instanceof JsonArray a ? a : null;

            if (end != null && first.equals(end.atZone(ZONE).toLocalDate()))
            {
                double share = active == null ? 1 : activeShare(start, end, active);

                long minutes = java.time.Duration.between(start, end).toMinutes();

                // the same half-hour steps as Workload.sameDayHours; a short explicit window counts its own minutes
                double hours = bounded(interval) && end.isAfter(start) && minutes < 30
                        ? loggedShortHours(start, end)
                        : Math.round(Workload.sameDayHours(start, end) * share * 2) / 2.0;

                if (hours > 0 && !first.isBefore(from) && !first.isAfter(to) && !first.isAfter(today) && working.test(first))
                {
                    days.merge(first.toString(), hours, Math::max);
                }

                continue;
            }

            double rate = Workload.unestimatedDailyHours(interval.getString("issueType"));

            JsonArray parts = active == null ? new JsonArray().add(interval) : clip(start, end, active);

            if (parts.isEmpty())
            {
                continue;
            }

            JsonObject covered = hours(parts, from, to, working, rules, today, now);

            for (String day : covered.fieldNames())
            {
                days.merge(day, Math.min(covered.getDouble(day), rate), Math::max);
            }
        }

        days.forEach(out::put);

        return out;
    }

    /**
     * One person's weighted effort per issue ({@link #issueEffort}), by {@code issueId} (an interval without one is
     * its own issue).
     */
    public static Map<String, JsonObject> effortByIssue(JsonArray intervals, LocalDate from, LocalDate to,
                                                       Predicate<LocalDate> working, JsonObject rules, LocalDate today,
                                                       Instant now)
    {
        Map<String, JsonArray> byIssue = byIssue(intervals);

        Map<String, JsonObject> out = new LinkedHashMap<>();

        byIssue.forEach((issue, rows) -> out.put(issue, issueEffort(rows, from, to, working, rules, today, now)));

        return out;
    }

    /**
     * One person's weighted days ({@link #issueEffort} per issue): {@code hours}, every issue summed, at most
     * {@code dayHours} a day; {@code load}, for the utilization heatmap and hours logged, the issues other than
     * sub-tasks summed (a sub-task runs alongside its parent, as in {@link #load}), never below {@code hours} and at
     * most {@value #MAX_DAY_LOAD_PCT}% of {@code dayHours}.
     *
     * @return {@code {hours: {day: h}, load: {day: h}}}
     */
    public static JsonObject effort(JsonArray intervals, LocalDate from, LocalDate to, Predicate<LocalDate> working,
                                    JsonObject rules, LocalDate today, Instant now)
    {
        Map<String, JsonArray> byIssue = byIssue(intervals);

        Map<String, Double> all = new TreeMap<>();

        Map<String, Double> parents = new TreeMap<>();

        for (JsonArray rows : byIssue.values())
        {
            JsonObject days = issueEffort(rows, from, to, working, rules, today, now);

            boolean sub = !rows.isEmpty() && subTask(((JsonObject) rows.getValue(0)).getString("issueType"));

            for (String day : days.fieldNames())
            {
                all.merge(day, days.getDouble(day), Double::sum);

                if (!sub)
                {
                    parents.merge(day, days.getDouble(day), Double::sum);
                }
            }
        }

        double dayHours = rules.getDouble("dayHours", 8.0);

        double cap = maxDayLoad(rules);

        JsonObject hours = new JsonObject();

        JsonObject load = new JsonObject();

        all.forEach((day, value) ->
        {
            double h = Math.min(value, dayHours);

            hours.put(day, h);
            load.put(day, Math.min(Math.max(parents.getOrDefault(day, 0.0), h), cap));
        });

        return new JsonObject().put("hours", hours).put("load", load);
    }

    private static Map<String, JsonArray> byIssue(JsonArray intervals)
    {
        Map<String, JsonArray> out = new LinkedHashMap<>();

        if (intervals == null)
        {
            return out;
        }

        int unnamed = 0;

        for (Object item : intervals)
        {
            String issue = ((JsonObject) item).getString("issueId");

            out.computeIfAbsent(issue != null ? issue : "row:" + unnamed++, k -> new JsonArray()).add(item);
        }

        return out;
    }

    /** The most a day can read in utilization, in % of {@code dayHours}. */
    public static final int MAX_DAY_LOAD_PCT = 200;

    /** {@value #MAX_DAY_LOAD_PCT}% of {@code dayHours}: the most hours of load one day can carry. */
    static double maxDayLoad(JsonObject rules)
    {
        return rules.getDouble("dayHours", 8.0) * MAX_DAY_LOAD_PCT / 100.0;
    }

    /**
     * Whether a Jira issue type is a sub-task ({@code Sub-task}, {@code Subtask}, {@code Sub Task}, any case), as
     * the Jira Hygiene WIP rule and the utilization load read it.
     */
    public static boolean subTask(String issueType)
    {
        return issueType != null && issueType.toLowerCase(java.util.Locale.ROOT).replace("-", "").replace(" ", "").contains("subtask");
    }

    /**
     * The length of the working-day window ({@code workday.end} − {@code workday.start}) in hours; 0 when the end is
     * not after the start. Phase dwell (change phase-dwell-time-tracker) divides working hours by it into days.
     */
    static double windowHours(JsonObject rules)
    {
        LocalTime windowStart = time(rules, "start", DEFAULT_START);

        LocalTime windowEnd = time(rules, "end", DEFAULT_END);

        if (!windowEnd.isAfter(windowStart))
        {
            return 0;
        }

        return java.time.Duration.between(windowStart, windowEnd).toMinutes() / 60.0;
    }

    /** The sum of a {@link #hours} result. */
    public static double total(JsonObject hours)
    {
        double total = 0;

        for (String day : hours.fieldNames())
        {
            total += hours.getDouble(day);
        }

        return total;
    }

    // ------------------------------------------------------------------ helpers

    /** Adds the window overlap of [start, stop) on each working day in range to {@code pieces}. */
    private static void split(Instant start, Instant stop, LocalDate from, LocalDate to, Predicate<LocalDate> working,
                              LocalTime windowStart, LocalTime windowEnd, Map<LocalDate, List<Instant[]>> pieces)
    {
        LocalDate first = ZonedDateTime.ofInstant(start, ZONE).toLocalDate();

        LocalDate last = ZonedDateTime.ofInstant(stop, ZONE).toLocalDate();

        if (first.isBefore(from))
        {
            first = from;
        }

        if (last.isAfter(to))
        {
            last = to;
        }

        for (LocalDate day = first; !day.isAfter(last); day = day.plusDays(1))
        {
            if (!working.test(day))
            {
                continue;
            }

            Instant opens = day.atTime(windowStart).atZone(ZONE).toInstant();

            Instant closes = day.atTime(windowEnd).atZone(ZONE).toInstant();

            Instant lo = start.isAfter(opens) ? start : opens;

            Instant hi = stop.isBefore(closes) ? stop : closes;

            if (hi.isAfter(lo))
            {
                pieces.computeIfAbsent(day, d -> new ArrayList<>()).add(new Instant[] {lo, hi});
            }
        }
    }

    /** Seconds covered by the union of the pieces of one day. */
    private static long merged(List<Instant[]> pieces)
    {
        pieces.sort((a, b) -> a[0].compareTo(b[0]));

        long seconds = 0;

        Instant lo = null;

        Instant hi = null;

        for (Instant[] piece : pieces)
        {
            if (hi == null || piece[0].isAfter(hi))
            {
                if (hi != null)
                {
                    seconds += hi.getEpochSecond() - lo.getEpochSecond();
                }

                lo = piece[0];
                hi = piece[1];
            }
            else if (piece[1].isAfter(hi))
            {
                hi = piece[1];
            }
        }

        if (hi != null)
        {
            seconds += hi.getEpochSecond() - lo.getEpochSecond();
        }

        return seconds;
    }

    private static LocalTime time(JsonObject rules, String key, LocalTime fallback)
    {
        JsonObject workday = rules.getJsonObject("workday");

        String value = workday == null ? null : workday.getString(key);

        if (value == null)
        {
            return fallback;
        }

        try
        {
            return LocalTime.parse(value.strip(), DateTimeFormatter.ofPattern("H:mm"));
        }
        catch (DateTimeParseException e)
        {
            return fallback;
        }
    }

    /** An ISO date-time with an offset ({@code 2026-09-21T14:00+05:30}, {@code ...Z}) or an {@link Instant}. */
    static Instant instant(Object value)
    {
        if (value instanceof Instant i)
        {
            return i;
        }

        if (value instanceof OffsetDateTime o)
        {
            return o.toInstant();
        }

        if (value instanceof String s && !s.isBlank())
        {
            return OffsetDateTime.parse(s).toInstant();
        }

        return null;
    }
}
