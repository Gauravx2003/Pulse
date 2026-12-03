package com.pulse.calc.work;

import com.pulse.calc.core.RuleCatalogue;
import com.pulse.calc.core.WorkingDays;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * End-date slippage and Jira hygiene violations from the stored Jira changelog (change jira-hygiene-and-slippage,
 * design.md decision 3; spec work/jira-hygiene). Pure functions: JSON in, JSON out, no database and no clock of
 * its own. {@code HygieneRefresh} reads the rows, calls {@link #detect} off the event loop and stores the result.
 *
 * <p><b>Pushes.</b> A push is a change of End Time (Dev) to a date later than the latest date ever promised on the
 * issue (the high-water mark): a pull-in followed by a move back within that date is a re-plan, not a push. Days
 * pushed count from the mark to the new date. A push is late when it was made after the mark had passed, unless
 * the mark was already in the past when it was entered. Ignored pushes (typo, burst) never raise the mark.
 * Every push is an {@code end_push} violation, commented or not; late and silent are its detail.
 *
 * <p>Input {@code data}, every key optional:
 * <pre>{@code
 * {"issues":   [{"id", "key", "issueType", "assigneeId", "devStart", "devEnd"}],   // devStart/devEnd: the current
 *                                                                                 // issue_work_intervals values
 *  "events":   [{"id", "issueId", "externalId", "occurredAt", "kind", "field", "fieldId",
 *                "fromValue", "toValue", "actorAccountId", "fromPerson", "toPerson"}],
 *  "people":   {"<personId>": {"joinedOn", "location", "leave", "visits"}},          // WorkingDays person
 *  "holidays": [{"date", "name", "location"}],
 *  "fields":   {"devStart": "customfield_10200", "devEnd": "customfield_10201"}}
 * }</pre>
 * Only people in {@code people} are attributed; an issue whose assignee is not one of them raises nothing.
 *
 * <p>Output:
 * <pre>{@code
 * {"slippage":   [{"issueId", "originalDevEnd", "currentDevEnd", "pushCount", "daysPushed", "latePushCount",
 *                  "silentPushCount", "ignoredPushCount", "lastPushAt", "pushes": [...]}],
 *  "violations": [{"rule", "occurrenceKey", "issueId", "personId", "actorAccountId", "occurredAt", "day",
 *                  "detail", "ignoredReason"}],
 *  "unparsed":   ["<event external id>"]}                  // End/Start values that failed to parse, for the log
 * }</pre>
 */
public final class JiraHygiene
{
    /** All days and comparisons are read here. */
    public static final ZoneId ZONE = WorkIntervals.ZONE;

    /** Published by {@code HygieneRefresh} when the stored slippage or violations changed (design decision 4). */
    public static final String TOPIC = "work.hygiene";

    public static final String END_PUSH = "end_push";

    public static final String START_MISSING = "start_missing";

    public static final String END_MISSING = "end_missing";

    public static final String TODO_DONE = "todo_done";

    public static final String REOPENED = "reopened";

    public static final String QA_SEND_BACK = "qa_send_back";

    public static final String BLOCKED_NO_COMMENT = "blocked_no_comment";

    public static final String WIP_EXCESS = "wip_excess";

    /** Every rule, in the order the section lists them. */
    public static final List<String> RULES = List.of(END_PUSH, START_MISSING, END_MISSING, TODO_DONE, REOPENED,
            QA_SEND_BACK, BLOCKED_NO_COMMENT, WIP_EXCESS);

    /** Ignored as a one-year typo correction. */
    public static final String TYPO = "typo";

    /** Ignored as part of a bulk-update burst. */
    public static final String BURST = "burst";

    // the team's workflow names (design decision 3: fixed, documented in the runbook); compared case-insensitively
    public static final String TO_DO = "To Do";

    public static final String IN_PROGRESS = "In Progress";

    public static final String IN_QA = "In QA";

    public static final String DONE = "Done";

    public static final String RESOLVED = "Resolved";

    public static final String REOPENED_STATUS = "Reopened";

    public static final String BLOCKED = "Blocked";

    public static final String WAITING = "Waiting";

    public static final String ABORTED = "Aborted";

    /** Display names matched when a changelog item has no field id (rows before the V291 back-fill, renames). */
    public static final String DEV_START_NAME = "Start Time (Dev)";

    public static final String DEV_END_NAME = "End Time (Dev)";

    /** A push of this many days, both inclusive, is a year typo. */
    public static final int TYPO_MIN_DAYS = 360;

    public static final int TYPO_MAX_DAYS = 370;

    /**
     * Start/End Time (Dev) filled this soon after the status move counts as filled with it: Jira saves a transition
     * screen's fields as their own changelog entries, a moment after the status (Missing Start/End Time).
     */
    public static final Duration FIELD_GRACE = Duration.ofMinutes(15);

    /** A Blocked/Waiting move needs a comment by anyone within this distance. */
    public static final Duration COMMENT_REACH = Duration.ofHours(24);

    /** Jira Server's datetime text, e.g. {@code 10/Mar/26 11:00 PM}. */
    private static final DateTimeFormatter JIRA_DATE_TIME = new DateTimeFormatterBuilder()
            .parseCaseInsensitive()
            .appendPattern("d/MMM/yy h:mm a")
            .toFormatter(Locale.ENGLISH);

    /** Jira Server's date text, e.g. {@code 10/Mar/26}: read as the start of that day. */
    private static final DateTimeFormatter JIRA_DATE = new DateTimeFormatterBuilder()
            .parseCaseInsensitive()
            .appendPattern("d/MMM/yy")
            .toFormatter(Locale.ENGLISH);

    private static final Instant FAR_FUTURE = Instant.parse("9999-12-31T00:00:00Z");

    private JiraHygiene()
    {
    }

    /** The hygiene rule group of a rule set, with defaults for rule versions saved before the group existed. */
    public static JsonObject hygieneRules(JsonObject rules)
    {
        return RuleCatalogue.withDefaults(rules).getJsonObject("hygiene");
    }

    /**
     * Slippage per issue and the violation rows of every issue in {@code data}.
     *
     * @param data  issues, events, people, holidays and the configured fields (see the class comment)
     * @param rules the rule set in force; the {@code hygiene} group is read with its defaults
     * @param today the company's today: the start grace and WIP stays close against it
     * @param now   the current instant
     */
    public static JsonObject detect(JsonObject data, JsonObject rules, LocalDate today, Instant now)
    {
        JsonObject h = hygieneRules(rules);

        Context ctx = new Context(data, h, today, now);

        JsonArray slippage = new JsonArray();

        JsonArray violations = new JsonArray();

        for (JsonObject issue : ctx.issues.values())
        {
            String id = issue.getString("id");

            List<JsonObject> events = ctx.eventsByIssue.getOrDefault(id, List.of());

            JsonObject slip = slippage(ctx, issue, events, violations);

            if (slip != null)
            {
                slippage.add(slip);
            }

            moves(ctx, issue, events, violations);
        }

        wip(ctx, violations);

        return new JsonObject()
                .put("slippage", slippage)
                .put("violations", violations)
                .put("unparsed", new JsonArray(new ArrayList<>(ctx.unparsed)));
    }

    // ------------------------------------------------------------------ end-date slippage

    /** The issue's slippage summary; adds an {@code end_push} row for every push. Null with no End. */
    private static JsonObject slippage(Context ctx, JsonObject issue, List<JsonObject> events, JsonArray violations)
    {
        List<JsonObject> changes = fieldChanges(ctx, events, ctx.devEndId, DEV_END_NAME);

        Instant current = parse(ctx, issue.getValue("devEnd"), null);

        Instant original = null;

        // the latest value held, for the current date when the issue row has none
        Instant last = null;

        // the high-water mark: the latest End Time (Dev) ever promised on the issue, and when it was entered (null for
        // a value set at creation). A push is a change past it; ignored changes never raise it.
        Instant mark = null;

        Instant markEnteredAt = null;

        int pushNo = 0;

        int pushCount = 0;

        long daysPushed = 0;

        int late = 0;

        int silent = 0;

        int ignored = 0;

        Instant lastPushAt = null;

        JsonArray pushes = new JsonArray();

        for (int i = 0; i < changes.size(); i++)
        {
            JsonObject change = changes.get(i);

            Instant from = parse(ctx, change.getValue("fromValue"), change);

            Instant to = parse(ctx, change.getValue("toValue"), change);

            Instant at = instant(change.getValue("occurredAt"));

            if (i == 0)
            {
                original = from;

                last = from;

                mark = from;
            }

            if (original == null)
            {
                original = to;
            }

            if (to == null)
            {
                // a cleared value: the next value is compared with the high-water mark
                continue;
            }

            last = to;

            if (mark == null)
            {
                // the first value promised
                mark = to;

                markEnteredAt = at;

                continue;
            }

            if (!to.isAfter(mark))
            {
                // earlier than, or equal to, a date already promised: a re-plan within it, not a push
                continue;
            }

            long days = ChronoUnit.DAYS.between(day(mark), day(to));

            String reason = days >= TYPO_MIN_DAYS && days <= TYPO_MAX_DAYS ? TYPO
                    : ctx.burst.contains(change) ? BURST : null;

            // a promised date that had already passed when it was entered was never a deadline to miss
            boolean pastWhenEntered = markEnteredAt != null && markEnteredAt.isAfter(mark);

            boolean isLate = at.isAfter(mark) && !pastWhenEntered;

            String actor = change.getString("actorAccountId");

            JsonObject comment = sameDayComment(events, actor, at);

            boolean isSilent = comment == null;

            pushNo++;

            JsonObject detail = new JsonObject()
                    .put("from", iso(mark))
                    .put("to", iso(to))
                    .put("days", days)
                    .put("late", isLate)
                    .put("silent", isSilent)
                    .put("pushNo", pushNo)
                    .put("comment", comment == null ? null : comment.getString("toValue"));

            if (pastWhenEntered)
            {
                detail.put("fromPastWhenEntered", true);
            }

            pushes.add(detail.copy()
                    .put("externalId", key(change))
                    .put("occurredAt", iso(at))
                    .put("actorAccountId", actor)
                    .put("ignoredReason", reason));

            if (reason != null)
            {
                ignored++;
            }
            else
            {
                pushCount++;

                daysPushed += days;

                late += isLate ? 1 : 0;

                silent += isSilent ? 1 : 0;

                lastPushAt = at;

                mark = to;

                markEnteredAt = at;
            }

            // every push is a violation in itself, with or without a comment; late, silent and the comment are
            // its detail, and a manager marks a justified one legit
            violation(ctx, violations, END_PUSH, issue, change, at, detail, reason);
        }

        if (original == null)
        {
            original = current;
        }

        if (original == null && current == null && pushes.isEmpty())
        {
            return null;
        }

        return new JsonObject()
                .put("issueId", issue.getString("id"))
                .put("originalDevEnd", iso(original))
                .put("currentDevEnd", iso(current != null ? current : last))
                .put("pushCount", pushCount)
                .put("daysPushed", daysPushed)
                .put("latePushCount", late)
                .put("silentPushCount", silent)
                .put("ignoredPushCount", ignored)
                .put("lastPushAt", iso(lastPushAt))
                .put("pushes", pushes);
    }

    /** The modifier's comment on the issue on the same company day as {@code at}, the closest in time; else null. */
    private static JsonObject sameDayComment(List<JsonObject> events, String actor, Instant at)
    {
        if (actor == null)
        {
            return null;
        }

        LocalDate day = day(at);

        JsonObject best = null;

        long bestGap = Long.MAX_VALUE;

        for (JsonObject e : events)
        {
            if (!"comment".equals(e.getString("kind")) || !actor.equals(e.getString("actorAccountId")))
            {
                continue;
            }

            Instant t = instant(e.getValue("occurredAt"));

            if (t == null || !day(t).equals(day))
            {
                continue;
            }

            long gap = Math.abs(Duration.between(at, t).getSeconds());

            if (gap < bestGap)
            {
                best = e;

                bestGap = gap;
            }
        }

        return best;
    }

    // ------------------------------------------------------------------ status moves

    /** Missing Start/End Time and the workflow anomalies of one issue's status moves. */
    private static void moves(Context ctx, JsonObject issue, List<JsonObject> events, JsonArray violations)
    {
        List<JsonObject> starts = fieldChanges(ctx, events, ctx.devStartId, DEV_START_NAME);

        List<JsonObject> ends = fieldChanges(ctx, events, ctx.devEndId, DEV_END_NAME);

        for (JsonObject move : transitions(events))
        {
            String from = move.getString("fromValue");

            String to = move.getString("toValue");

            if (is(from, to))
            {
                continue;
            }

            Instant at = instant(move.getValue("occurredAt"));

            String reason = ctx.burst.contains(move) ? BURST : null;

            JsonObject detail = new JsonObject().put("from", from).put("to", to);

            if (is(to, IN_PROGRESS) && missing(starts, at, issue.getValue("devStart")))
            {
                missingStart(ctx, issue, move, at, starts, detail, reason, violations);
            }

            if ((is(to, IN_QA) || is(to, DONE)) && !is(from, ABORTED) && missing(ends, at, issue.getValue("devEnd")))
            {
                violation(ctx, violations, END_MISSING, issue, move, at, detail, reason);
            }

            if (is(from, TO_DO) && is(to, DONE))
            {
                violation(ctx, violations, TODO_DONE, issue, move, at, detail, reason);
            }

            if (is(to, REOPENED_STATUS)
                    || ((is(from, DONE) || is(from, RESOLVED)) && !is(to, DONE) && !is(to, RESOLVED) && !is(to, ABORTED)))
            {
                violation(ctx, violations, REOPENED, issue, move, at, detail, reason);
            }

            if (is(from, IN_QA) && (is(to, IN_PROGRESS) || is(to, TO_DO)))
            {
                violation(ctx, violations, QA_SEND_BACK, issue, move, at, detail, reason);
            }

            if ((is(to, BLOCKED) || is(to, WAITING)) && !commentNear(events, at))
            {
                violation(ctx, violations, BLOCKED_NO_COMMENT, issue, move, at, detail, reason);
            }
        }
    }

    /**
     * Whether a Start/End Time (Dev) is missing for a status move at {@code at}: empty at the move and still empty
     * {@link #FIELD_GRACE} after it (filled on the transition screen, or right after), and empty on the issue now
     * ({@code current}, and the last value of its changelog). A field filled since never leaves the move flagged,
     * so the next refresh drops a row raised before it was filled.
     */
    private static boolean missing(List<JsonObject> changes, Instant at, Object current)
    {
        return empty(valueAt(changes, at.plus(FIELD_GRACE), current))
                && empty(current)
                && empty(valueAt(changes, FAR_FUTURE, current));
    }

    /**
     * A move into In Progress with no Start Time: raised once the start grace (working days of the assignee after
     * the move day) has passed and the field is still empty, both at the end of the grace and now. Nothing is
     * raised while the grace runs.
     */
    private static void missingStart(Context ctx, JsonObject issue, JsonObject move, Instant at, List<JsonObject> starts,
                                     JsonObject detail, String reason, JsonArray violations)
    {
        String person = assigneeAt(ctx, issue, at);

        if (person == null)
        {
            return;
        }

        Instant graceEnd = graceEnd(ctx, person, at);

        if (graceEnd == null || graceEnd.isAfter(ctx.now))
        {
            return;
        }

        if (!empty(valueAt(starts, graceEnd, issue.getValue("devStart")))
                || !empty(valueAt(starts, FAR_FUTURE, issue.getValue("devStart"))))
        {
            return;
        }

        violation(ctx, violations, START_MISSING, issue, move, at,
                detail.copy().put("graceUntil", iso(graceEnd)), reason);
    }

    /**
     * The end of the start grace: the end of the {@code startGraceDays}-th working day of the person after the move
     * day; with a grace of 0, the move itself. Null when no working day comes within a year.
     */
    private static Instant graceEnd(Context ctx, String person, Instant at)
    {
        int grace = ctx.rules.getInteger("startGraceDays", 1);

        if (grace <= 0)
        {
            return at;
        }

        JsonObject calendar = ctx.people.getJsonObject(person);

        Set<LocalDate> holidays = WorkingDays.holidays(ctx.holidays, calendar.getString("location"));

        LocalDate day = day(at);

        int seen = 0;

        for (int i = 0; i < 366; i++)
        {
            day = day.plusDays(1);

            if (WorkingDays.isWorking(day, holidays, calendar))
            {
                seen++;

                if (seen == grace)
                {
                    return day.plusDays(1).atStartOfDay(ZONE).toInstant();
                }
            }
        }

        return null;
    }

    /** A comment by anyone on the issue within 24 hours before or after {@code at}. */
    private static boolean commentNear(List<JsonObject> events, Instant at)
    {
        for (JsonObject e : events)
        {
            if (!"comment".equals(e.getString("kind")))
            {
                continue;
            }

            Instant t = instant(e.getValue("occurredAt"));

            if (t != null && Duration.between(at, t).abs().compareTo(COMMENT_REACH) <= 0)
            {
                return true;
            }
        }

        return false;
    }

    // ------------------------------------------------------------------ excessive WIP

    /**
     * Runs of consecutive working days on which a person holds at least {@code wipLimit} non-sub-task issues In
     * Progress, the same issues every day, within one calendar month ({@link WipRun}). A stay starts at a move into
     * In Progress and ends at the issue's next status move, or today; a stay entered by a burst move does not count.
     * Each day of a stay counts for the assignee of that day.
     */
    private static void wip(Context ctx, JsonArray violations)
    {
        int limit = ctx.rules.getInteger("wipLimit", 3);

        // person -> day -> issue keys
        Map<String, TreeMap<LocalDate, Set<String>>> held = new HashMap<>();

        Instant endOfToday = ctx.today.plusDays(1).atStartOfDay(ZONE).toInstant();

        for (JsonObject issue : ctx.issues.values())
        {
            if (subTask(issue))
            {
                continue;
            }

            List<JsonObject> moves = transitions(ctx.eventsByIssue.getOrDefault(issue.getString("id"), List.of()));

            for (int i = 0; i < moves.size(); i++)
            {
                JsonObject move = moves.get(i);

                if (!is(move.getString("toValue"), IN_PROGRESS) || is(move.getString("fromValue"), IN_PROGRESS)
                        || ctx.burst.contains(move))
                {
                    continue;
                }

                Instant enter = instant(move.getValue("occurredAt"));

                Instant exit = endOfToday;

                for (int j = i + 1; j < moves.size(); j++)
                {
                    if (!is(moves.get(j).getString("toValue"), IN_PROGRESS))
                    {
                        exit = instant(moves.get(j).getValue("occurredAt"));

                        break;
                    }
                }

                if (exit.isAfter(endOfToday))
                {
                    exit = endOfToday;
                }

                for (LocalDate d = day(enter); d.atStartOfDay(ZONE).toInstant().isBefore(exit); d = d.plusDays(1))
                {
                    Instant dayEnd = d.plusDays(1).atStartOfDay(ZONE).toInstant();

                    Instant probe = (dayEnd.isBefore(exit) ? dayEnd : exit).minusMillis(1);

                    String person = assigneeAt(ctx, issue, probe.isBefore(enter) ? enter : probe);

                    if (person != null)
                    {
                        held.computeIfAbsent(person, p -> new TreeMap<>())
                                .computeIfAbsent(d, x -> new TreeSet<>())
                                .add(issue.getString("key", issue.getString("id")));
                    }
                }
            }
        }

        for (Map.Entry<String, TreeMap<LocalDate, Set<String>>> entry : held.entrySet())
        {
            String person = entry.getKey();

            JsonObject calendar = ctx.people.getJsonObject(person);

            Set<LocalDate> holidays = WorkingDays.holidays(ctx.holidays, calendar.getString("location"));

            WipRun run = null;

            LocalDate lastDay = null;

            for (Map.Entry<LocalDate, Set<String>> d : entry.getValue().entrySet())
            {
                if (!WorkingDays.isWorking(d.getKey(), holidays, calendar))
                {
                    continue;
                }

                boolean over = d.getValue().size() >= limit;

                if (run != null && (!over || !run.continuedBy(d.getKey(), d.getValue(), lastDay, holidays, calendar)))
                {
                    wipRow(ctx, violations, person, run);

                    run = null;
                }

                if (over)
                {
                    if (run == null)
                    {
                        run = new WipRun(d.getKey(), d.getValue());
                    }

                    run.last = d.getKey();
                }

                lastDay = d.getKey();
            }

            if (run != null)
            {
                wipRow(ctx, violations, person, run);
            }
        }
    }

    /**
     * One WIP row: consecutive over-the-limit working days holding the exact same issues In Progress, inside one
     * calendar month. A day with another set of issues, a day under the limit or a new month starts another row, so
     * a long history never folds into one row and every row's keys are what was held on its days (its peak).
     */
    static final class WipRun
    {
        final LocalDate first;

        LocalDate last;

        final Set<String> keys;

        WipRun(LocalDate first, Set<String> keys)
        {
            this.first = first;

            this.last = first;

            this.keys = new TreeSet<>(keys);
        }

        /** Whether {@code day}, holding {@code held}, extends the run. */
        boolean continuedBy(LocalDate day, Set<String> held, LocalDate previous, Set<LocalDate> holidays,
                            JsonObject calendar)
        {
            return previous != null && previous.equals(last)
                    && nextWorkingDay(last, holidays, calendar).equals(day)
                    && YearMonth.from(day).equals(YearMonth.from(first))
                    && keys.equals(held);
        }
    }

    private static void wipRow(Context ctx, JsonArray violations, String person, WipRun run)
    {
        violations.add(new JsonObject()
                .put("rule", WIP_EXCESS)
                .put("occurrenceKey", WIP_EXCESS + ":" + person + ":" + run.first)
                .putNull("issueId")
                .put("personId", person)
                .putNull("actorAccountId")
                .put("occurredAt", iso(run.first.atStartOfDay(ZONE).toInstant()))
                .put("day", run.first.toString())
                .put("detail", new JsonObject()
                        .put("firstDay", run.first.toString())
                        .put("lastDay", run.last.toString())
                        .put("peak", run.keys.size())
                        .put("keys", new JsonArray(new ArrayList<>(run.keys))))
                .putNull("ignoredReason"));
    }

    private static LocalDate nextWorkingDay(LocalDate day, Set<LocalDate> holidays, JsonObject calendar)
    {
        LocalDate next = day.plusDays(1);

        for (int i = 0; i < 366 && !WorkingDays.isWorking(next, holidays, calendar); i++)
        {
            next = next.plusDays(1);
        }

        return next;
    }

    private static boolean subTask(JsonObject issue)
    {
        return WorkIntervals.subTask(issue.getString("issueType"));
    }

    // ------------------------------------------------------------------ bursts

    /**
     * Every change (status move, End or Start Time change) inside a bulk-update burst: per actor, sorted by time,
     * any window of {@code burstSeconds} (both ends inclusive) in which the actor touched at least
     * {@code burstIssues} distinct issues puts all its changes in a burst.
     */
    private static Set<JsonObject> bursts(Context ctx)
    {
        long seconds = ctx.rules.getInteger("burstSeconds", 60);

        int issues = ctx.rules.getInteger("burstIssues", 3);

        Map<String, List<JsonObject>> byActor = new HashMap<>();

        for (List<JsonObject> events : ctx.eventsByIssue.values())
        {
            for (JsonObject e : events)
            {
                String actor = e.getString("actorAccountId");

                if (actor != null && (transition(e) || matches(e, ctx.devEndId, DEV_END_NAME)
                        || matches(e, ctx.devStartId, DEV_START_NAME)))
                {
                    byActor.computeIfAbsent(actor, a -> new ArrayList<>()).add(e);
                }
            }
        }

        Set<JsonObject> out = Collections.newSetFromMap(new IdentityHashMap<>());

        for (List<JsonObject> changes : byActor.values())
        {
            changes.sort(Comparator.comparing(e -> instant(e.getValue("occurredAt"))));

            int j = 0;

            for (int i = 0; i < changes.size(); i++)
            {
                Instant start = instant(changes.get(i).getValue("occurredAt"));

                if (j < i)
                {
                    j = i;
                }

                while (j + 1 < changes.size()
                        && Duration.between(start, instant(changes.get(j + 1).getValue("occurredAt"))).getSeconds() <= seconds)
                {
                    j++;
                }

                Set<String> touched = new HashSet<>();

                for (int k = i; k <= j; k++)
                {
                    touched.add(changes.get(k).getString("issueId"));
                }

                if (touched.size() >= issues)
                {
                    for (int k = i; k <= j; k++)
                    {
                        out.add(changes.get(k));
                    }
                }
            }
        }

        return out;
    }

    // ------------------------------------------------------------------ attribution and rows

    /** Adds a changelog-based row for the assignee at {@code at}; nothing when that assignee is not a person. */
    private static void violation(Context ctx, JsonArray violations, String rule, JsonObject issue, JsonObject event,
                                  Instant at, JsonObject detail, String reason)
    {
        String person = assigneeAt(ctx, issue, at);

        if (person == null)
        {
            return;
        }

        violations.add(new JsonObject()
                .put("rule", rule)
                .put("occurrenceKey", rule + ":" + key(event))
                .put("issueId", issue.getString("id"))
                .put("personId", person)
                .put("actorAccountId", event.getString("actorAccountId"))
                .put("occurredAt", iso(at))
                .put("day", day(at).toString())
                .put("detail", detail)
                .put("ignoredReason", reason));
    }

    /**
     * The issue's assignee at {@code at}, from its assignee history: the new assignee of the last change at or
     * before {@code at}, else the old assignee of the first change after it, else the current assignee. Null when
     * that is not one of the people.
     */
    private static String assigneeAt(Context ctx, JsonObject issue, Instant at)
    {
        List<JsonObject> history = ctx.assigneesByIssue.getOrDefault(issue.getString("id"), List.of());

        String person = issue.getString("assigneeId");

        if (!history.isEmpty())
        {
            person = history.get(0).getString("fromPerson");

            for (JsonObject change : history)
            {
                if (instant(change.getValue("occurredAt")).isAfter(at))
                {
                    break;
                }

                person = change.getString("toPerson");
            }
        }

        return person != null && ctx.people.containsKey(person) ? person : null;
    }

    // ------------------------------------------------------------------ fields

    /** The issue's changes of a configured field, by id, or by display name for items without an id; in time order. */
    private static List<JsonObject> fieldChanges(Context ctx, List<JsonObject> events, String id, String name)
    {
        List<JsonObject> out = new ArrayList<>();

        for (JsonObject e : events)
        {
            if (matches(e, id, name))
            {
                out.add(e);
            }
        }

        return out;
    }

    private static boolean matches(JsonObject e, String id, String name)
    {
        if (!"field_change".equals(e.getString("kind")))
        {
            return false;
        }

        String fieldId = e.getString("fieldId");

        if (fieldId != null)
        {
            return fieldId.equals(id);
        }

        return name.equalsIgnoreCase(e.getString("field", ""));
    }

    /**
     * A field's value at {@code at}: the last changelog value at or before it; with no change before it, the old
     * value of the first change after it; with no change at all, the current value.
     */
    private static Object valueAt(List<JsonObject> changes, Instant at, Object current)
    {
        if (changes.isEmpty())
        {
            return current;
        }

        Object value = changes.get(0).getValue("fromValue");

        for (JsonObject change : changes)
        {
            if (instant(change.getValue("occurredAt")).isAfter(at))
            {
                break;
            }

            value = change.getValue("toValue");
        }

        return value;
    }

    private static boolean empty(Object value)
    {
        return value == null || value instanceof String s && s.isBlank();
    }

    /** A status move (the connector's synthetic "updated" row is not one). */
    private static boolean transition(JsonObject e)
    {
        if (!"transition".equals(e.getString("kind")))
        {
            return false;
        }

        String field = e.getString("field");

        return field == null || "status".equalsIgnoreCase(field);
    }

    private static List<JsonObject> transitions(List<JsonObject> events)
    {
        List<JsonObject> out = new ArrayList<>();

        for (JsonObject e : events)
        {
            if (transition(e))
            {
                out.add(e);
            }
        }

        return out;
    }

    private static boolean is(String status, String name)
    {
        return status != null && name != null && status.strip().equalsIgnoreCase(name.strip());
    }

    // ------------------------------------------------------------------ values

    /**
     * A field value as an instant: ISO with an offset (as PostgreSQL returns {@code timestamptz}), Jira's
     * {@code 10/Mar/26 11:00 PM} or {@code 10/Mar/26}, read in Asia/Kolkata. Empty gives null; a value that fails to
     * parse gives null and, for a changelog value, records the event in {@code unparsed}.
     */
    private static Instant parse(Context ctx, Object value, JsonObject event)
    {
        if (value instanceof Instant || value instanceof OffsetDateTime)
        {
            return instant(value);
        }

        if (!(value instanceof String s) || s.isBlank())
        {
            return null;
        }

        String text = s.strip();

        try
        {
            return OffsetDateTime.parse(text).toInstant();
        }
        catch (DateTimeParseException ignored)
        {
            // not ISO: try Jira's display text
        }

        try
        {
            return LocalDateTime.parse(text, JIRA_DATE_TIME).atZone(ZONE).toInstant();
        }
        catch (DateTimeParseException ignored)
        {
            // not a datetime: try a date
        }

        try
        {
            return LocalDate.parse(text, JIRA_DATE).atStartOfDay(ZONE).toInstant();
        }
        catch (DateTimeParseException e)
        {
            if (event != null)
            {
                ctx.unparsed.add(key(event));
            }

            return null;
        }
    }

    private static Instant instant(Object value)
    {
        return WorkIntervals.instant(value);
    }

    private static LocalDate day(Instant at)
    {
        return at.atZone(ZONE).toLocalDate();
    }

    private static String iso(Instant at)
    {
        return at == null ? null : at.atZone(ZONE).toOffsetDateTime().toString();
    }

    private static String key(JsonObject event)
    {
        String external = event.getString("externalId");

        return external != null ? external : String.valueOf(event.getValue("id"));
    }

    // ------------------------------------------------------------------ input

    /** The input indexed once per pass. */
    private static final class Context
    {
        final JsonObject rules;

        final LocalDate today;

        final Instant now;

        final JsonObject people;

        final JsonArray holidays;

        final String devStartId;

        final String devEndId;

        final Map<String, JsonObject> issues = new LinkedHashMap<>();

        /** issue id -> events in time order (events of unknown issues are dropped). */
        final Map<String, List<JsonObject>> eventsByIssue = new HashMap<>();

        /** issue id -> assignee changes in time order. */
        final Map<String, List<JsonObject>> assigneesByIssue = new HashMap<>();

        final Set<String> unparsed = new LinkedHashSet<>();

        final Set<JsonObject> burst;

        Context(JsonObject data, JsonObject rules, LocalDate today, Instant now)
        {
            this.rules = rules;

            this.today = today;

            this.now = now;

            this.people = data.getJsonObject("people", new JsonObject());

            this.holidays = data.getJsonArray("holidays", new JsonArray());

            JsonObject fields = data.getJsonObject("fields", new JsonObject());

            this.devStartId = fields.getString("devStart");

            this.devEndId = fields.getString("devEnd");

            for (Object o : data.getJsonArray("issues", new JsonArray()))
            {
                JsonObject issue = (JsonObject) o;

                issues.put(issue.getString("id"), issue);
            }

            for (Object o : data.getJsonArray("events", new JsonArray()))
            {
                JsonObject e = (JsonObject) o;

                String issue = e.getString("issueId");

                if (!issues.containsKey(issue) || instant(e.getValue("occurredAt")) == null)
                {
                    continue;
                }

                eventsByIssue.computeIfAbsent(issue, k -> new ArrayList<>()).add(e);

                if ("assignee_change".equals(e.getString("kind")))
                {
                    assigneesByIssue.computeIfAbsent(issue, k -> new ArrayList<>()).add(e);
                }
            }

            Comparator<JsonObject> byTime = Comparator.comparing((JsonObject e) -> instant(e.getValue("occurredAt")))
                    .thenComparing(e -> String.valueOf(e.getValue("externalId")));

            eventsByIssue.values().forEach(list -> list.sort(byTime));

            assigneesByIssue.values().forEach(list -> list.sort(byTime));

            this.burst = bursts(this);
        }
    }
}
