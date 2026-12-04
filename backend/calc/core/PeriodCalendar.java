package com.pulse.calc.core;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The period model (task 4.1, spec platform/period-calendar "Period keys"), ported from the
 * prototype's {@code perOf} / {@code curPer} (app.js lines ~1838 and ~1983).
 *
 * <p>Keys: sprint {@code s:S43}, month {@code m:2026-09}, release {@code r:8.2}, quarter
 * {@code q:Q3} (a calendar quarter of today's year; {@code q:2026-Q3} names the year) and {@code all}.
 *
 * <p>{@link #period(String)} resolves a key to:
 * <pre>{@code
 * {"kind": "sprint" | "month" | "release" | "quarter" | "all",
 *  "key": "s:S43",
 *  "from": "2026-09-21",      // first day
 *  "to":   "2026-10-11",      // last day: a sprint runs to the Sunday before the next sprint
 *  "end":  "2026-10-09",      // last working day of a sprint, release date of a release, else = to
 *  "days": 21,                // calendar days from..to
 *  "label": "Sprint 43 · 21 Sep – 9 Oct (active)",
 *  "short": "Sprint 43",     // the sprint's name when it has one (see below)
 *  "live": true}              // to >= today: live data, otherwise the snapshot taken at close
 * }</pre>
 *
 * <p>A sprint's {@code short} is its name (a live Jira sprint's name, {@code sprints.name}), else
 * {@code "Sprint " + number}; when two sprints of the calendar share a {@code short}, both get
 * {@code " (" + key + ")"} appended, as {@code "Sprint 12 (J140)"} (change jira-sprint-names, spec
 * platform/period-calendar "Sprint names"). Its {@code label} is {@code "<short> · <range>"}, plus
 * {@code " (active)"} while it holds today, {@code " (upcoming)"} before it starts. A rename changes only these
 * labels, never the key. Every sprint period also carries {@code active}: true only for {@link #activeSprint()},
 * the one sprint live views (Sprint forecast, live utilization) read.
 *
 * <p><b>Planned sprints</b> (change jira-future-sprints). A sprint row without dates (a Jira future sprint
 * teams plan issues into before setting dates) is a planned sprint: it never holds today, so it is never the
 * active sprint, and {@link #sprints()} and {@link #sprintRowOn} of today leave it out. {@link #period(String)},
 * {@link #allSprints()} (the period dropdown) and {@link #sprintOn(LocalDate)} after the dated sprints know it,
 * with the default window of a two-week sprint: from the first Monday after both the last dated sprint and
 * today, ten working days to the Friday, {@code to} the Sunday after. It is labelled {@code "<short> (planned)"}
 * and carries {@code planned: true}; it is live, so its figures are computed from its issues, never frozen. A dated
 * sprint that starts after today carries {@code planned: true} too ({@link #isPlanned}): both show the planned load
 * of their issues in place of logged utilization.
 *
 * <p>When sprints of several boards overlap, the active sprint is one whose Jira {@code state} is
 * {@code active}, else the first by start. A sprint an Admin or Manager marked active in Pulse (work migration
 * V301) comes with its window as its dates, state {@code active} and {@code manual: true}, which its period carries.
 *
 * <p>Sprints and releases come from their tables, as rows
 * {@code {key, number, name, state, startsOn, workEndsOn, endsOn}} ({@code name} and {@code state} null or absent
 * when none; the three dates null for a planned sprint) and
 * {@code {key, name, startsOn, endsOn, releaseDate, status}}. Sprints can be any length (S43 is three
 * weeks). An unknown or malformed key fails with {@link IllegalArgumentException}; the HTTP layer
 * answers it as 400 {@code invalid_parameter}.
 *
 * <p>Immutable: build one per request, or cache one per day.
 */
public final class PeriodCalendar
{
    public static final String SPRINT = "sprint";

    public static final String MONTH = "month";

    public static final String RELEASE = "release";

    public static final String QUARTER = "quarter";

    public static final String ALL = "all";

    /** Days from a planned sprint's Monday to its last working day, the second Friday (ten working days). */
    static final int PLANNED_WORK_DAYS = 11;

    /** Calendar days of a planned sprint's window, Monday to the second Sunday. */
    static final int PLANNED_DAYS = 14;

    private static final Pattern MONTH_KEY = Pattern.compile("m:(\\d{4}-\\d{2})");

    private static final Pattern QUARTER_KEY = Pattern.compile("q:(?:(\\d{4})-)?Q([1-4])");

    private final List<JsonObject> sprints;

    /** The planned (undated) sprints, by number, each with its default window filled in and {@code planned}. */
    private final List<JsonObject> planned;

    private final List<JsonObject> releases;

    /** The key of the active sprint, or null. */
    private final String activeKey;

    /** Each sprint's {@code short} by its key, clashes already told apart. */
    private final Map<String, String> sprintShorts;

    private final LocalDate today;

    /**
     * @param sprints  sprint rows, any order
     * @param releases release rows, any order
     * @param today    from {@link PulseClock#today()}
     */
    public PeriodCalendar(JsonArray sprints, JsonArray releases, LocalDate today)
    {
        this.today = today;
        this.sprints = sorted(dated(sprints, true), "startsOn");
        this.planned = plannedWindows(dated(sprints, false), this.sprints, today);
        this.releases = sorted(releases, "startsOn");

        List<JsonObject> named = new ArrayList<>(this.sprints);

        named.addAll(this.planned);

        this.sprintShorts = shorts(named);

        JsonObject active = sprintRowOn(today);

        this.activeKey = active == null ? null : active.getString("key");
    }

    public LocalDate today()
    {
        return today;
    }

    /** Resolves a period key; see the class comment. */
    public JsonObject period(String key)
    {
        if (key == null || key.isBlank())
        {
            throw new IllegalArgumentException("A period key is required");
        }

        if (key.equals(ALL))
        {
            return all();
        }

        if (key.startsWith("s:"))
        {
            List<JsonObject> every = new ArrayList<>(sprints);

            every.addAll(planned);

            return sprint(find(every, key.substring(2), "sprint"));
        }

        if (key.startsWith("r:"))
        {
            return release(find(releases, key.substring(2), "release"));
        }

        Matcher month = MONTH_KEY.matcher(key);

        if (month.matches())
        {
            try
            {
                return month(YearMonth.parse(month.group(1)));
            }
            catch (DateTimeParseException e)
            {
                throw new IllegalArgumentException("Unknown period: " + key);
            }
        }

        Matcher quarter = QUARTER_KEY.matcher(key);

        if (quarter.matches())
        {
            int year = quarter.group(1) == null ? today.getYear() : Integer.parseInt(quarter.group(1));

            return quarter(year, Integer.parseInt(quarter.group(2)));
        }

        throw new IllegalArgumentException("Unknown period: " + key);
    }

    /** The sprint that contains today, or null when today is outside every sprint. */
    public JsonObject activeSprint()
    {
        JsonObject row = sprintRowOn(today);

        return row == null ? null : sprint(row);
    }

    /**
     * The sprint that contains {@code day}, or null: a dated sprint, else the first planned sprint whose
     * default window contains it (the next sprint while no dated one is set up yet).
     */
    public JsonObject sprintOn(LocalDate day)
    {
        JsonObject row = sprintRowOn(day);

        if (row == null)
        {
            row = within(planned, day);
        }

        return row == null ? null : sprint(row);
    }

    /**
     * A sprint's {@code short}, the one label used wherever a sprint is named: its name, else
     * {@code "Sprint N"}, with its key when the name clashes. Takes the stored key ({@code J142}) or the
     * period key ({@code s:J142}); null for an unknown sprint.
     */
    public String sprintName(String key)
    {
        if (key == null)
        {
            return null;
        }

        return sprintShorts.get(key.startsWith("s:") ? key.substring(2) : key);
    }

    /** Every sprint as a period, newest first (the "sprint by sprint" table). */
    public JsonArray sprints()
    {
        JsonArray out = new JsonArray();

        for (int i = sprints.size() - 1; i >= 0; i--)
        {
            out.add(sprint(sprints.get(i)));
        }

        return out;
    }

    /** The planned sprints as periods, by Jira number, highest first. */
    public JsonArray plannedSprints()
    {
        JsonArray out = new JsonArray();

        for (int i = planned.size() - 1; i >= 0; i--)
        {
            out.add(sprint(planned.get(i)));
        }

        return out;
    }

    /** The sprint period dropdown: the planned sprints first, then {@link #sprints()}, newest first. */
    public JsonArray allSprints()
    {
        return plannedSprints().addAll(sprints());
    }

    /** How far back the release list goes: releases that ended longer ago stay periods but are not listed. */
    public static final int RELEASE_LIST_MONTHS = 6;

    /**
     * The releases the period control lists: first those not ended yet, the soonest due first, then those that ended
     * in the last {@link #RELEASE_LIST_MONTHS} months, the latest ended first. An older release (Jira keeps every fix
     * version ever made) is still a period by its key, but not listed.
     */
    public JsonArray releases()
    {
        LocalDate since = today.minusMonths(RELEASE_LIST_MONTHS);

        List<JsonObject> live = new ArrayList<>();

        List<JsonObject> ended = new ArrayList<>();

        for (int i = releases.size() - 1; i >= 0; i--)
        {
            JsonObject period = release(releases.get(i));

            LocalDate end = LocalDate.parse(period.getString("to"));

            if (!end.isBefore(today))
            {
                live.add(period);
            }
            else if (!end.isBefore(since))
            {
                ended.add(period);
            }
        }

        // stable sorts: a tie keeps the newest start first, the order the rows came in
        live.sort(Comparator.comparing((JsonObject p) -> p.getString("end")));

        ended.sort(Comparator.comparing((JsonObject p) -> p.getString("end")).reversed());

        JsonArray out = new JsonArray();

        live.forEach(out::add);

        ended.forEach(out::add);

        return out;
    }

    /** The {@code n} months ending with the current month, newest first (the "month by month" table). */
    public JsonArray months(int n)
    {
        JsonArray out = new JsonArray();

        YearMonth m = YearMonth.from(today);

        for (int i = 0; i < n; i++)
        {
            out.add(month(m.minusMonths(i)));
        }

        return out;
    }

    /** True when {@code day} falls in the period (inclusive); always true for {@code all}. */
    public static boolean contains(JsonObject period, LocalDate day)
    {
        if (ALL.equals(period.getString("kind")))
        {
            return true;
        }

        String iso = day.toString();

        return iso.compareTo(period.getString("from")) >= 0 && iso.compareTo(period.getString("to")) <= 0;
    }

    // ------------------------------------------------------------------ builders

    private JsonObject sprint(JsonObject row)
    {
        LocalDate from = date(row, "startsOn");
        LocalDate to = date(row, "endsOn");
        LocalDate end = date(row, "workEndsOn");

        boolean live = !to.isBefore(today);

        String name = sprintShorts.get(row.getString("key"));

        if (row.getBoolean("planned", false))
        {
            return period(SPRINT, "s:" + row.getString("key"), from, to, end, name + " (planned)", name, true)
                    .put("active", false)
                    .put("planned", true);
        }

        boolean active = row.getString("key").equals(activeKey);

        // of overlapping sprints only the active one says so
        String state = active ? " (active)" : live && from.isAfter(today) ? " (upcoming)" : "";

        return period(SPRINT, "s:" + row.getString("key"), from, to, end,
                name + " · " + CalendarFormat.range(from, end) + state, name, live)
                .put("active", active)
                .put("manual", row.getBoolean("manual", false))
                .put("planned", from.isAfter(today));
    }

    /**
     * Whether a period is a sprint that has not started: a planned sprint without dates, or a dated sprint that
     * starts after today. Its figures are its planned load, since nothing can be logged in it yet.
     */
    public static boolean isPlanned(JsonObject period)
    {
        return period != null && SPRINT.equals(period.getString("kind")) && period.getBoolean("planned", false);
    }

    private JsonObject release(JsonObject row)
    {
        LocalDate from = date(row, "startsOn");
        LocalDate to = date(row, "endsOn");
        LocalDate end = row.getString("releaseDate") == null ? to : date(row, "releaseDate");

        boolean live = !to.isBefore(today);

        // a release Jira never marked released whose window is over has ended, not "in progress" for ever
        String state = "Released".equals(row.getString("status")) ? "released" : live ? "in progress" : "ended";

        String name = "Release " + row.getString("key");

        return period(RELEASE, "r:" + row.getString("key"), from, to, end,
                name + " · " + CalendarFormat.range(from, end) + " (" + state + ")", name, live);
    }

    private JsonObject month(YearMonth m)
    {
        LocalDate from = m.atDay(1);
        LocalDate to = m.atEndOfMonth();

        boolean live = !to.isBefore(today);

        String name = CalendarFormat.monthYear(from);

        return period(MONTH, "m:" + m, from, to, to, name + (live ? " (to date)" : ""), name, live);
    }

    private JsonObject quarter(int year, int q)
    {
        LocalDate from = LocalDate.of(year, (q - 1) * 3 + 1, 1);
        LocalDate to = YearMonth.of(year, q * 3).atEndOfMonth();

        boolean live = !to.isBefore(today);

        String name = "Q" + q + " " + year;

        String key = year == today.getYear() ? "q:Q" + q : "q:" + year + "-Q" + q;

        return period(QUARTER, key, from, to, to, name + (live ? " (to date)" : ""), name, live);
    }

    /**
     * {@code all}: from the first of the month of the earliest sprint or release to the last day of
     * the latest one (the prototype's "All · Apr – Sep 2026"). With neither, the year to date.
     */
    private JsonObject all()
    {
        LocalDate first = null;
        LocalDate last = null;

        List<JsonObject> rows = new ArrayList<>(sprints);

        rows.addAll(releases);

        for (JsonObject row : rows)
        {
            LocalDate from = date(row, "startsOn");
            LocalDate to = date(row, "endsOn");

            first = first == null || from.isBefore(first) ? from : first;
            last = last == null || to.isAfter(last) ? to : last;
        }

        LocalDate from = first == null ? today.withDayOfYear(1) : first.withDayOfMonth(1);
        LocalDate to = last == null ? today : last;

        LocalDate shownTo = to.isAfter(today) ? today : to;

        String span = from.getYear() == shownTo.getYear()
                ? CalendarFormat.monthYear(from).substring(0, 3) + " – " + CalendarFormat.monthYear(shownTo)
                : CalendarFormat.monthYear(from) + " – " + CalendarFormat.monthYear(shownTo);

        return period(ALL, ALL, from, to, to, "All · " + span, span, !to.isBefore(today));
    }

    private static JsonObject period(String kind, String key, LocalDate from, LocalDate to, LocalDate end,
                                     String label, String shortLabel, boolean live)
    {
        return new JsonObject()
                .put("kind", kind)
                .put("key", key)
                .put("from", from.toString())
                .put("to", to.toString())
                .put("end", end.toString())
                .put("days", ChronoUnit.DAYS.between(from, to) + 1)
                .put("label", label)
                .put("short", shortLabel)
                .put("live", live);
    }

    // ------------------------------------------------------------------ helpers

    /**
     * The {@code short} of every sprint: its trimmed name, else {@code "Sprint " + number}; the sprints
     * that share one each get {@code " (" + key + ")"} appended.
     */
    private static Map<String, String> shorts(List<JsonObject> sprints)
    {
        Map<String, String> plain = new HashMap<>();

        Map<String, Integer> uses = new HashMap<>();

        for (JsonObject row : sprints)
        {
            String name = row.getString("name");

            String shortName = name == null || name.isBlank() ? "Sprint " + row.getValue("number") : name.strip();

            plain.put(row.getString("key"), shortName);

            uses.merge(shortName, 1, Integer::sum);
        }

        Map<String, String> out = new HashMap<>();

        for (Map.Entry<String, String> sprint : plain.entrySet())
        {
            String shortName = sprint.getValue();

            out.put(sprint.getKey(), uses.get(shortName) > 1 ? shortName + " (" + sprint.getKey() + ")" : shortName);
        }

        return out;
    }

    /**
     * The dated sprint that contains {@code day}, or null; of several (overlapping boards) the first whose Jira
     * state is {@code active}, else the first by start. Planned sprints are never in it.
     */
    private JsonObject sprintRowOn(LocalDate day)
    {
        JsonObject first = null;

        JsonObject active = null;

        for (JsonObject row : sprints)
        {
            if (!day.isBefore(date(row, "startsOn")) && !day.isAfter(date(row, "endsOn")))
            {
                // the sprint set active in Pulse wins over one Jira started on another board
                if (row.getBoolean("manual", false))
                {
                    return row;
                }

                if (active == null && "active".equals(row.getString("state")))
                {
                    active = row;
                }

                first = first == null ? row : first;
            }
        }

        return active != null ? active : first;
    }

    /** The first row whose window contains {@code day}, or null. */
    private static JsonObject within(List<JsonObject> rows, LocalDate day)
    {
        for (JsonObject row : rows)
        {
            if (!day.isBefore(date(row, "startsOn")) && !day.isAfter(date(row, "endsOn")))
            {
                return row;
            }
        }

        return null;
    }

    /** The rows that have all three dates ({@code withDates}), or those that lack one. */
    private static JsonArray dated(JsonArray rows, boolean withDates)
    {
        JsonArray out = new JsonArray();

        if (rows != null)
        {
            for (int i = 0; i < rows.size(); i++)
            {
                JsonObject row = rows.getJsonObject(i);

                boolean has = row.getString("startsOn") != null && row.getString("workEndsOn") != null
                        && row.getString("endsOn") != null;

                if (has == withDates)
                {
                    out.add(row);
                }
            }
        }

        return out;
    }

    /**
     * The planned sprints by number, each a copy with the default window of a two-week sprint: from the first
     * Monday after the last dated sprint's {@code to} and after today, work ending on the second Friday,
     * {@code to} the Sunday after it.
     */
    private static List<JsonObject> plannedWindows(JsonArray undated, List<JsonObject> dated, LocalDate today)
    {
        LocalDate base = today;

        for (JsonObject row : dated)
        {
            LocalDate to = date(row, "endsOn");

            base = to.isAfter(base) ? to : base;
        }

        LocalDate from = base.plusDays(1);

        while (from.getDayOfWeek() != DayOfWeek.MONDAY)
        {
            from = from.plusDays(1);
        }

        List<JsonObject> out = new ArrayList<>();

        for (int i = 0; i < undated.size(); i++)
        {
            out.add(undated.getJsonObject(i).copy()
                    .put("startsOn", from.toString())
                    .put("workEndsOn", from.plusDays(PLANNED_WORK_DAYS).toString())
                    .put("endsOn", from.plusDays(PLANNED_DAYS - 1).toString())
                    .put("planned", true));
        }

        out.sort(Comparator.comparing((JsonObject row) -> row.getValue("number") instanceof Number n ? n.longValue() : 0L)
                .thenComparing(row -> row.getString("key")));

        return out;
    }

    private static JsonObject find(List<JsonObject> rows, String id, String what)
    {
        for (JsonObject row : rows)
        {
            if (id.equals(row.getString("key")))
            {
                return row;
            }
        }

        throw new IllegalArgumentException("Unknown " + what + ": " + id);
    }

    private static List<JsonObject> sorted(JsonArray rows, String field)
    {
        List<JsonObject> out = new ArrayList<>();

        if (rows != null)
        {
            for (int i = 0; i < rows.size(); i++)
            {
                out.add(rows.getJsonObject(i));
            }
        }

        out.sort(Comparator.comparing(row -> row.getString(field)));

        return out;
    }

    private static LocalDate date(JsonObject row, String field)
    {
        return LocalDate.parse(row.getString(field));
    }
}
