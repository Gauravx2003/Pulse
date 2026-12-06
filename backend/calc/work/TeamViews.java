package com.pulse.calc.work;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.BiPredicate;

/**
 * Team utilization (task 9.1, spec work/team-utilization), ported from the prototype's {@code pTeam} and
 * {@code pTeamPer}: the team KPIs of a live sprint and of a closed period, the rebalance suggestion, the
 * heatmap row and the team utilization of one sprint. Pure functions over per-person results the
 * {@code work.*} formulas already compute; the caller passes only the people the viewer may see.
 */
public final class TeamViews
{

    /**
     * Stale share of open work above which the KPI is shown as a danger ({@code st/op > 0.3} in the
     * prototype); a display tone, not a rule.
     */
    public static final double STALE_SHARE_ALERT = 0.3;

    /**
     * A rated skill counts for a rebalance match from this level (of 5) up: the person can work on it
     * alone.
     */
    public static final int SKILL_MATCH_LEVEL = 3;

    /** The issue flags that make an open issue count in the Stale issues KPI ({@link Workload#live}). */
    private static final List<String> STALE_SIGNALS = List.of("Stale", "Overdue", "Not started");

    private TeamViews()
    {
    }

    /**
     * Live sprint KPIs. {@code rows}: {@code {id, name, util, work, cap, open, stale, onboarding}} per
     * person. Team utilization is all work over all capacity; Overloaded is above 100%, Under-utilized is
     * below the {@code under} rule and never an onboarding joiner (spec "Fairness").
     */
    public static JsonObject liveKpis(List<JsonObject> rows, JsonObject rules)
    {
        return liveKpis(rows, rules, 0);
    }

    /**
     * As {@link #liveKpis(List, JsonObject)}, with {@code unassignedOpen} open live issues that count for no
     * person (task 25.3 of pulse-v2-live-connectors) added to the team's open issues. They are never
     * stale, since staleness is about the assignee's activity.
     */
    public static JsonObject liveKpis(List<JsonObject> rows, JsonObject rules, int unassignedOpen)
    {
        double under = rules.getDouble("under", 60.0);

        double work = 0;

        double capacity = 0;

        int stale = 0;

        int open = unassignedOpen;

        int onboarding = 0;

        JsonArray overloaded = new JsonArray();

        JsonArray low = new JsonArray();

        for (JsonObject row : byUtilization(rows))
        {
            work += number(row, "work");

            capacity += number(row, "cap");

            stale += row.getInteger("stale", 0);

            open += row.getInteger("open", 0);

            boolean joiner = row.getBoolean("onboarding", false);

            if (joiner)
            {
                onboarding++;
            }

            if (number(row, "util") > 100)
            {
                overloaded.add(brief(row));
            }

            if (number(row, "util") < under && !joiner)
            {
                low.add(brief(row));
            }
        }

        Integer team = capacity > 0 ? (int) Math.round(work / capacity * 100) : null;

        return new JsonObject()
                .put("people", rows.size())
                .put("onboarding", onboarding)
                .put("utilization", team)
                .put("band", team == null ? null : Workload.band(team, rules))
                .put("overloaded", overloaded)
                .put("underUtilized", low)
                .put("countable", rows.size() - onboarding)
                .put("stale", stale)
                .put("open", open)
                .put("staleShare", open > 0 ? (Integer) (int) Math.round(stale * 100.0 / open) : null)
                .put("staleAlert", open > 0 && (double) stale / open > STALE_SHARE_ALERT);
    }

    /**
     * The open issues of one person that the Stale issues KPI counts: the keys of {@code stale} ({@link Workload#live},
     * any of Stale, Overdue or Not started) found in that person's live issue list {@code issues}, as
     * {@code {key, summary, status, statusName, waiting, assigneeId, assignee, idleDays, flags, htmlUrl}} where {@code flags} are the
     * labels among Stale, Overdue and Not started that made it count.
     */
    public static List<JsonObject> staleIssues(JsonObject person, JsonArray stale, JsonArray issues)
    {
        List<JsonObject> out = new ArrayList<>();

        for (Object item : issues)
        {
            JsonObject issue = (JsonObject) item;

            if (!stale.contains(issue.getString("key")))
            {
                continue;
            }

            JsonArray flags = new JsonArray();

            for (Object flag : issue.getJsonArray("flags", new JsonArray()))
            {
                String label = ((JsonArray) flag).getString(1);

                if (STALE_SIGNALS.contains(label))
                {
                    flags.add(label);
                }
            }

            out.add(new JsonObject()
                    .put("key", issue.getString("key"))
                    .put("summary", issue.getString("summary"))
                    .put("status", issue.getString("status"))
                    .put("statusName", issue.getString("statusName"))
                    .put("waiting", issue.getBoolean("waiting", false))
                    .put("assigneeId", person.getString("id"))
                    .put("assignee", person.getString("name"))
                    .put("idleDays", issue.getValue("idleDays"))
                    .put("flags", flags)
                    .put("htmlUrl", issue.getValue("htmlUrl")));
        }

        return out;
    }

    /**
     * Stale issues idle longest first, then by key.
     */
    public static JsonArray byIdle(List<JsonObject> issues)
    {
        List<JsonObject> sorted = new ArrayList<>(issues);

        sorted.sort(Comparator.<JsonObject>comparingInt(i -> -i.getInteger("idleDays", 0))
                .thenComparing(i -> i.getString("key")));

        return new JsonArray(new ArrayList<>(sorted));
    }

    /**
     * The rebalance suggestion (spec "Rebalance suggestion"): the most loaded person above 100% who has a
     * To Do issue, their biggest To Do issue by remaining hours, and the first person below the
     * {@code under} rule, by utilization from the top as in the prototype, who is not onboarding, has no
     * overdue To Do or In Progress issue ({@code overdue}, change jira-future-sprints) and whose skills match. New levels move the issue's hours at {@code focus} hours a day. Null when
     * nobody fits. Nothing is written anywhere: Reassign happens in Jira.
     *
     * @param rows   {@code {id, name, util, work, cap, onboarding, overdue, level, skills}} per person
     * @param toDo   person id to that person's To Do issues {@code {key, summary, remainingHours, htmlUrl}};
     *               the suggestion's issue keeps {@code htmlUrl}, the link to a live issue in its tool
     * @param match  whether the second person may take the first person's work, e.g. {@link #skillsMatch}
     */
    public static JsonObject rebalance(List<JsonObject> rows, Map<String, List<JsonObject>> toDo,
                                       BiPredicate<JsonObject, JsonObject> match, JsonObject rules)
    {
        double under = rules.getDouble("under", 60.0);

        double focus = rules.getDouble("focus", 6.0);

        List<JsonObject> sorted = byUtilization(rows);

        for (JsonObject from : sorted)
        {
            if (number(from, "util") <= 100 || number(from, "cap") <= 0)
            {
                continue;
            }

            List<JsonObject> issues = new ArrayList<>(toDo.getOrDefault(from.getString("id"), List.of()));

            if (issues.isEmpty())
            {
                continue;
            }

            issues.sort(Comparator.comparingDouble((JsonObject issue) -> -number(issue, "remainingHours"))
                    .thenComparing(issue -> issue.getString("key", "")));

            JsonObject issue = issues.get(0);

            double hours = number(issue, "remainingHours");

            for (JsonObject to : sorted)
            {
                // someone with overdue To Do or In Progress work is not free, whatever their utilization
                boolean candidate = number(to, "util") < under && !to.getBoolean("onboarding", false)
                        && number(to, "cap") > 0 && number(to, "overdue") == 0 && !to.getString("id").equals(from.getString("id"));

                if (!candidate || !match.test(from, to))
                {
                    continue;
                }

                int fromAfter = (int) Math.round((number(from, "work") - hours / focus) / number(from, "cap") * 100);

                int toAfter = (int) Math.round((number(to, "work") + hours / focus) / number(to, "cap") * 100);

                int fromNow = (int) Math.round(number(from, "util"));

                int toNow = (int) Math.round(number(to, "util"));

                String text = "Move " + issue.getString("key") + " (" + hoursText(hours) + " h) from " + from.getString("name")
                        + " (" + fromNow + "%) to " + to.getString("name") + " (" + toNow + "%). New levels ≈ "
                        + fromAfter + "% and " + toAfter + "%.";

                return new JsonObject()
                        .put("issue", new JsonObject()
                                .put("key", issue.getString("key"))
                                .put("summary", issue.getString("summary"))
                                .put("hours", hours)
                                .put("htmlUrl", issue.getValue("htmlUrl") instanceof String url ? url : null))
                        .put("from", side(from, fromNow, fromAfter))
                        .put("to", side(to, toNow, toAfter))
                        .put("text", text);
            }
        }

        return null;
    }

    /**
     * Whether {@code to} may take {@code from}'s work: the same engineering level or higher, and, when
     * both have rated skills (Road map skills matrix), at least one shared skill that {@code to} holds at
     * {@link #SKILL_MATCH_LEVEL} or above. People without a level or rated skills are not ruled out by
     * that part.
     */
    public static boolean skillsMatch(JsonObject from, JsonObject to)
    {
        Integer fromLevel = level(from.getString("level"));

        Integer toLevel = level(to.getString("level"));

        if (fromLevel != null && toLevel != null && toLevel < fromLevel)
        {
            return false;
        }

        JsonArray fromSkills = from.getJsonArray("skills", new JsonArray());

        JsonArray toSkills = to.getJsonArray("skills", new JsonArray());

        if (fromSkills.isEmpty() || toSkills.isEmpty())
        {
            return true;
        }

        for (Object a : fromSkills)
        {
            String skill = ((JsonObject) a).getString("skill", "").strip().toLowerCase(Locale.ROOT);

            for (Object b : toSkills)
            {
                JsonObject held = (JsonObject) b;

                if (skill.equals(held.getString("skill", "").strip().toLowerCase(Locale.ROOT))
                        && held.getInteger("current", 0) >= SKILL_MATCH_LEVEL)
                {
                    return true;
                }
            }
        }

        return false;
    }

    /**
     * One heatmap row over the active sprint's working days (spec "Daily heatmap"), from the person's
     * {@code work.dailyLoad} days: "—" before joining, then Leave, Visit and Training (onboarding) cells
     * with no value, else {@link #dayUtilization} before today and the live utilization from today, each
     * with its band.
     */
    public static JsonArray heatmapRow(JsonArray load, String joinedOn, boolean onboarding, Integer util, JsonObject rules)
    {
        JsonArray cells = new JsonArray();

        for (Object item : load)
        {
            JsonObject day = (JsonObject) item;

            String date = day.getString("date");

            String note = day.getString("note");

            JsonObject cell = new JsonObject().put("date", date).put("today", day.getBoolean("today", false));

            if (joinedOn != null && date.compareTo(joinedOn) < 0)
            {
                cells.add(cell.put("kind", "prejoin").put("label", "—"));
            }
            else if ("Leave".equals(note))
            {
                cells.add(cell.put("kind", "leave").put("label", "Leave"));
            }
            else if (note != null)
            {
                cells.add(cell.put("kind", "visit").put("label", "Visit"));
            }
            else if (onboarding)
            {
                cells.add(cell.put("kind", "training").put("label", "Training"));
            }
            else
            {
                boolean past = "logged".equals(day.getString("kind"));

                int value = past ? dayUtilization(day, rules) : util == null ? 0 : util;

                cells.add(cell.put("kind", past ? "logged" : "planned")
                        .put("value", value)
                        .put("band", Workload.band(value, rules)));
            }
        }

        return cells;
    }

    /**
     * One heatmap row of a closed sprint or a month (an addition to the prototype, which has the heatmap for
     * the live sprint only): the person's {@code dayFacts} on the company's working days up to {@code today},
     * "—" before joining, Leave and Visit with no value, else {@link #dayUtilization} with its band. A
     * period without an active sprint (a Jira whose sprints are never started) still shows the daily load.
     */
    public static JsonArray periodHeatmapRow(JsonArray facts, LocalDate today, JsonObject rules)
    {
        JsonArray cells = new JsonArray();

        for (Object item : facts)
        {
            JsonObject day = (JsonObject) item;

            String date = day.getString("date");

            if (!day.getBoolean("weekday", false) || day.getBoolean("holiday", false) || date.compareTo(today.toString()) > 0)
            {
                continue;
            }

            JsonObject cell = new JsonObject().put("date", date).put("today", date.equals(today.toString()));

            if (day.getBoolean("beforeJoining", false))
            {
                cells.add(cell.put("kind", "prejoin").put("label", "—"));
            }
            else if (day.getBoolean("leave", false))
            {
                cells.add(cell.put("kind", "leave").put("label", "Leave"));
            }
            else if (day.getBoolean("visit", false))
            {
                cells.add(cell.put("kind", "visit").put("label", "Visit"));
            }
            else
            {
                int value = dayUtilization(day, rules);

                cells.add(cell.put("kind", "logged").put("value", value).put("band", Workload.band(value, rules)));
            }
        }

        return cells;
    }

    /**
     * Closed period KPIs. {@code rows}: {@code {id, name, logged, work, com, dsp, carry, util, newJoiner}}
     * per person. Team utilization is hours logged over working days × {@code dayHours}; Under leaves out
     * new joiners.
     */
    public static JsonObject closedKpis(List<JsonObject> rows, JsonObject rules)
    {
        double under = rules.getDouble("under", 60.0);

        double dayHours = rules.getDouble("dayHours", 8.0);

        double logged = 0;

        double work = 0;

        double committed = 0;

        double done = 0;

        double committedIssues = 0;

        double doneIssues = 0;

        int carried = 0;

        JsonArray over = new JsonArray();

        JsonArray low = new JsonArray();

        for (JsonObject row : byUtilization(rows))
        {
            logged += number(row, "logged");

            work += number(row, "work");

            // a row from SprintMetrics carries both units; an older row holds points in com and dsp
            boolean issueRow = SprintMetrics.ISSUES.equals(row.getString("unit"));

            committed += row.containsKey("comSp") ? number(row, "comSp") : issueRow ? 0 : number(row, "com");

            done += row.containsKey("dspSp") ? number(row, "dspSp") : issueRow ? 0 : number(row, "dsp");

            committedIssues += row.containsKey("issuesCommitted") ? number(row, "issuesCommitted") : issueRow ? number(row, "com") : 0;

            doneIssues += row.containsKey("doneIssues") ? number(row, "doneIssues") : issueRow ? number(row, "dsp") : 0;

            carried += row.getInteger("carry", 0);

            if (number(row, "util") > 100)
            {
                over.add(brief(row));
            }

            if (number(row, "util") < under && !row.getBoolean("newJoiner", false))
            {
                low.add(brief(row));
            }
        }

        int team = work > 0 ? (int) Math.round(logged / (work * dayHours) * 100) : 0;

        // story points while anyone's issues have some, else issue counts, also with none (SprintMetrics#of)
        boolean byIssues = committed == 0;

        if (byIssues)
        {
            committed = committedIssues;

            done = doneIssues;
        }

        return new JsonObject()
                .put("people", rows.size())
                .put("utilization", team)
                .put("band", Workload.band(team, rules))
                .put("storyPointsDone", done)
                .put("committed", committed)
                .put("commitment", committed > 0 ? (Integer) (int) Math.round(done / committed * 100) : null)
                .put("unit", byIssues ? SprintMetrics.ISSUES : SprintMetrics.POINTS)
                .put("carriedOver", carried)
                .put("over", over)
                .put("under", low);
    }

    /**
     * Team utilization of one sprint on the "by sprint" chart: the average of the people's live
     * utilization for the active sprint (a forecast), else hours logged over working days × {@code dayHours}.
     */
    public static int sprintUtilization(boolean live, List<Double> liveUtilizations, double logged, double work, JsonObject rules)
    {
        if (live)
        {
            return liveUtilizations.isEmpty() ? 0
                    : (int) Math.round(liveUtilizations.stream().mapToDouble(Double::doubleValue).sum() / liveUtilizations.size());
        }

        return work > 0 ? (int) Math.round(logged / (work * rules.getDouble("dayHours", 8.0)) * 100) : 0;
    }

    /**
     * Rows by utilization, highest first, then by name (the people table order).
     */
    /**
     * The KPIs a sprint that has not started adds to {@link #closedKpis} (change jira-future-sprints): the team's
     * planned load, all planned work over all capacity of the people with some ({@code planWork} and {@code cap} in
     * days per row, from {@link Workload#planned}), its band, {@code planned: true}, the open issues of the team
     * ({@code open} per row) plus {@code unassignedOpen}, the open issues that count for no person.
     */
    public static JsonObject plannedKpis(List<JsonObject> rows, JsonObject rules, int unassignedOpen)
    {
        double work = 0;

        double capacity = 0;

        int open = unassignedOpen;

        for (JsonObject row : rows)
        {
            work += number(row, "planWork");

            capacity += number(row, "cap");

            open += row.getInteger("open", 0);
        }

        Integer team = capacity > 0 ? (int) Math.round(work / capacity * 100) : null;

        return new JsonObject()
                .put("planned", true)
                .put("utilization", team)
                .put("band", team == null ? null : Workload.band(team, rules))
                .put("planWork", work)
                .put("capacity", capacity)
                .put("open", open)
                .put("unassignedOpen", unassignedOpen);
    }

    /**
     * The active sprint's live issues that count for no person (task 25.3 of pulse-v2-live-connectors):
     * their Jira account is not linked yet, or they have no assignee. They stay out of every per-person
     * figure and are kept here for the team: {@code {open, storyPoints, remainingHours, items}}, where
     * remaining hours count open issues only (the Jira remaining estimate, else original minus spent, as
     * {@link Workload#remainingHours} without a points calibration) and items are
     * {@code {key, summary, status, storyPoints, remainingHours, htmlUrl}} by key.
     *
     * @param issues {@code {key, summary, status, storyPoints, estimateHours, spentHours, remainingHours, htmlUrl}}
     */
    public static JsonObject unassigned(List<JsonObject> issues)
    {
        int open = 0;

        double points = 0;

        double remaining = 0;

        JsonArray items = new JsonArray();

        List<JsonObject> sorted = new ArrayList<>(issues);

        sorted.sort(Comparator.comparing(issue -> issue.getString("key", "")));

        for (JsonObject issue : sorted)
        {
            boolean done = "Done".equals(issue.getString("status"));

            double hours = done ? 0 : Workload.remainingHours(issue, 0);

            if (!done)
            {
                open++;

                remaining += hours;
            }

            points += number(issue, "storyPoints");

            items.add(new JsonObject()
                    .put("key", issue.getString("key"))
                    .put("summary", issue.getString("summary"))
                    .put("status", issue.getString("status"))
                    .put("statusName", issue.getString("statusName"))
                    .put("waiting", issue.getBoolean("waiting", false))
                    .put("storyPoints", issue.getValue("storyPoints"))
                    .put("remainingHours", hours)
                    .put("htmlUrl", issue.getValue("htmlUrl") instanceof String url ? url : null));
        }

        return new JsonObject()
                .put("open", open)
                .put("storyPoints", points)
                .put("remainingHours", remaining)
                .put("items", items);
    }

    public static List<JsonObject> byUtilization(List<JsonObject> rows)
    {
        List<JsonObject> out = new ArrayList<>(rows);

        out.sort(Comparator.comparingDouble((JsonObject row) -> -number(row, "util"))
                .thenComparing(row -> row.getString("name", "")));

        return out;
    }

    private static JsonObject brief(JsonObject row)
    {
        return new JsonObject()
                .put("id", row.getString("id"))
                .put("name", row.getString("name"))
                .put("utilization", (int) Math.round(number(row, "util")));
    }

    private static JsonObject side(JsonObject row, int now, int after)
    {
        return new JsonObject()
                .put("id", row.getString("id"))
                .put("name", row.getString("name"))
                .put("utilization", now)
                .put("after", after);
    }

    private static String hoursText(double hours)
    {
        return BigDecimal.valueOf(hours).setScale(1, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString();
    }

    private static Integer level(String level)
    {
        if (level == null || !level.matches("L[0-9]"))
        {
            return null;
        }

        return Integer.parseInt(level.substring(1));
    }

    /**
     * One day's utilization % in the heatmap. Its {@code hours} can come from two sources: Jira worklogs
     * (time spent on the task) count against {@code focus} hours per day, while the part in
     * {@code intervalHours} (an issue in progress, read from its status or start-end interval) is time present
     * on the task and counts against {@code dayHours}. For that part the heatmap reads {@code intervalLoad}, the
     * issues in progress summed rather than merged ({@link WorkIntervals#load}): one issue in progress over the
     * whole working window is 100% (At capacity), two at once 200% (Critical). Without {@code intervalLoad}
     * the merged {@code intervalHours} count. A day never reads above {@link WorkIntervals#MAX_DAY_LOAD_PCT}%.
     */
    public static int dayUtilization(JsonObject day, JsonObject rules)
    {
        double focus = rules.getDouble("focus", 6.0);

        double dayHours = rules.getDouble("dayHours", 8.0);

        double hours = number(day, "hours");

        double fromIntervals = Math.min(number(day, "intervalHours"), hours);

        double load = day.getValue("intervalLoad") instanceof Number n ? Math.max(n.doubleValue(), fromIntervals) : fromIntervals;

        return (int) Math.min(WorkIntervals.MAX_DAY_LOAD_PCT, Math.round(((hours - fromIntervals) / focus + load / dayHours) * 100));
    }

    /** {@code source} of an issue's hours that come from its work intervals, time in progress ({@link #dayIssues}). */
    public static final String SOURCE_IN_PROGRESS = "in_progress";

    /** {@code source} of an issue's hours that come from Jira worklogs ({@link #dayIssues}). */
    public static final String SOURCE_WORKLOG = "worklog";

    /**
     * The issues behind each past day's hours, for the heatmap breakdown: each issue's weighted work interval effort
     * ({@link WorkIntervals#effortByIssue}, source {@value #SOURCE_IN_PROGRESS}) and its worklog hours (source
     * {@value #SOURCE_WORKLOG}), largest first. A sub-task carries {@code subTask: true}: its hours run alongside its
     * parent and are not summed into the day's load ({@link WorkIntervals#effort}).
     *
     * @param effort   issue id -> {@code {date: hours}} from {@link WorkIntervals#effortByIssue}
     * @param info     issue id -> {@code {key, summary, status, statusName, issueType}}
     * @param worklogs {@code [{day, issueId, key, summary, status, statusName, hours}]}, one row per issue and day
     * @return {@code {date: [{key, summary, status, statusName, hoursCounted, source, issueId, subTask}]}}, without
     *         issueId for hours on no issue
     */
    public static JsonObject dayIssues(Map<String, JsonObject> effort, Map<String, JsonObject> info, JsonArray worklogs)
    {
        Map<String, List<JsonObject>> byDay = new java.util.TreeMap<>();

        effort.forEach((id, days) ->
        {
            JsonObject issue = info.getOrDefault(id, new JsonObject());

            for (String day : days.fieldNames())
            {
                double hours = days.getDouble(day, 0.0);

                if (hours > 0)
                {
                    JsonObject line = issueLine(issue, hours, SOURCE_IN_PROGRESS)
                            .put("subTask", WorkIntervals.subTask(issue.getString("issueType")));

                    if (!id.startsWith("row:"))
                    {
                        line.put("issueId", id);
                    }

                    byDay.computeIfAbsent(day, d -> new ArrayList<>()).add(line);
                }
            }
        });

        for (Object item : worklogs == null ? new JsonArray() : worklogs)
        {
            JsonObject row = (JsonObject) item;

            double hours = number(row, "hours");

            if (hours > 0 && row.getString("day") != null)
            {
                JsonObject line = issueLine(row, hours, SOURCE_WORKLOG).put("subTask", false);

                if (row.getValue("issueId") instanceof String issueId)
                {
                    line.put("issueId", issueId);
                }

                byDay.computeIfAbsent(row.getString("day"), d -> new ArrayList<>()).add(line);
            }
        }

        JsonObject out = new JsonObject();

        byDay.forEach((day, list) ->
        {
            list.sort(Comparator.comparingDouble((JsonObject i) -> -i.getDouble("hoursCounted"))
                    .thenComparing(i -> String.valueOf(i.getString("key"))));

            out.put(day, new JsonArray(new ArrayList<>(list)));
        });

        return out;
    }

    private static JsonObject issueLine(JsonObject issue, double hours, String source)
    {
        return new JsonObject()
                .put("key", issue.getString("key"))
                .put("summary", issue.getString("summary"))
                .put("status", issue.getString("status"))
                .put("statusName", issue.getString("statusName"))
                .put("hoursCounted", round2(hours))
                .put("source", source);
    }

    /**
     * The heatmap cells with the calculation behind each past ({@code logged}) day: {@code breakdown} holds the
     * parts {@link #dayUtilization} adds up, {@code inProgressHours} over {@code dayHours} and {@code worklogHours}
     * over {@code focus}, {@code inProgressHours} being the listed issues' hours added up before the day's cap (so the
     * rows sum to it), their {@code uncappedPct}, whether the {@link WorkIntervals#MAX_DAY_LOAD_PCT}% cap cut the
     * value ({@code capped}), and the day's {@code issues} ({@link #dayIssues}). Other cells are returned as they are.
     *
     * @param days   the day rows the cells were built from ({@code work.dailyLoad} days or {@code dayFacts}), by date
     * @param issues {@link #dayIssues}
     */
    public static JsonArray withDayBreakdown(JsonArray cells, JsonArray days, JsonObject issues, JsonObject rules)
    {
        Map<String, JsonObject> byDate = new java.util.HashMap<>();

        for (Object item : days == null ? new JsonArray() : days)
        {
            JsonObject day = (JsonObject) item;

            byDate.put(day.getString("date"), day);
        }

        double focus = rules.getDouble("focus", 6.0);

        double dayHours = rules.getDouble("dayHours", 8.0);

        JsonArray out = new JsonArray();

        for (Object item : cells)
        {
            JsonObject cell = (JsonObject) item;

            JsonObject day = byDate.get(cell.getString("date"));

            if (!"logged".equals(cell.getString("kind")) || day == null)
            {
                out.add(cell);

                continue;
            }

            double hours = number(day, "hours");

            double fromIntervals = Math.min(number(day, "intervalHours"), hours);

            double load = day.getValue("intervalLoad") instanceof Number n ? Math.max(n.doubleValue(), fromIntervals) : fromIntervals;

            double worklog = hours - fromIntervals;

            JsonArray dayIssues = issues == null ? new JsonArray() : issues.getJsonArray(cell.getString("date"), new JsonArray());

            // the issues' own in-progress hours added up, before the day's cap: what the listed rows sum to (sub-tasks
            // run alongside their parent and are not added); never below the load the cell was built from
            double listed = 0;

            for (Object line : dayIssues)
            {
                JsonObject issue = (JsonObject) line;

                if (SOURCE_IN_PROGRESS.equals(issue.getString("source")) && !issue.getBoolean("subTask", false))
                {
                    listed += number(issue, "hoursCounted");
                }
            }

            double inProgress = Math.max(load, listed);

            double raw = (worklog / focus + inProgress / dayHours) * 100;

            out.add(cell.copy().put("breakdown", new JsonObject()
                    .put("inProgressHours", round2(inProgress))
                    .put("worklogHours", round2(worklog))
                    .put("dayHours", dayHours)
                    .put("focus", focus)
                    .put("uncappedPct", (int) Math.round(raw))
                    .put("capped", Math.round(raw) > WorkIntervals.MAX_DAY_LOAD_PCT)
                    .put("issues", dayIssues)));
        }

        return out;
    }

    /**
     * The calculation behind the live forecast (today onward on the heatmap, Work in the People table):
     * {@code remainingHours} of the open issues over {@code capacityHoursLeft}, the person's working days from today to
     * the sprint's last working day ({@code capacityDays}, leave, visits and holidays left out) at {@code focus} hours,
     * so {@code util} is {@link Workload#live}'s. {@code issues} are the open issues, most remaining first; {@code
     * excluded} the days of that window the person does not work ({@code [{date, reason}]}, reason {@code leave},
     * {@code visit} or {@code holiday}).
     *
     * @param metrics  {@link Workload#live}: {@code rem}, {@code cap}, {@code util}
     * @param items    the person's live issues ({@code work.liveIssues} items)
     * @param excluded {@code [{date, reason}]}
     */
    public static JsonObject forecast(JsonObject metrics, JsonArray items, JsonArray excluded, JsonObject rules)
    {
        double focus = rules.getDouble("focus", 6.0);

        List<JsonObject> open = new ArrayList<>();

        for (Object item : items == null ? new JsonArray() : items)
        {
            JsonObject issue = (JsonObject) item;

            if (!"Done".equals(issue.getString("status")))
            {
                open.add(new JsonObject()
                        .put("key", issue.getString("key"))
                        .put("summary", issue.getString("summary"))
                        .put("status", issue.getString("status"))
                        .put("statusName", issue.getString("statusName"))
                        .put("remainingHours", round2(number(issue, "remainingHours")))
                        .put("dueDate", issue.getValue("dueOn")));
            }
        }

        open.sort(Comparator.comparingDouble((JsonObject i) -> -i.getDouble("remainingHours"))
                .thenComparing(i -> String.valueOf(i.getString("key"))));

        int capacity = metrics.getInteger("cap", 0);

        return new JsonObject()
                .put("remainingHours", round2(number(metrics, "rem")))
                .put("capacityDays", capacity)
                .put("focus", focus)
                .put("capacityHoursLeft", round2(capacity * focus))
                .put("util", metrics.getValue("util"))
                .put("issues", new JsonArray(new ArrayList<>(open)))
                .put("excluded", excluded == null ? new JsonArray() : excluded);
    }

    /**
     * The Avg column of a period heatmap row: the rounded mean of its working-day ({@code logged}) cells, so it reads
     * as the days shown to its left. Leave, visit, training and pre-joining cells carry a label and no value and are
     * left out. Null when the row has no such day.
     */
    public static Integer heatmapAverage(JsonArray cells)
    {
        double sum = 0;

        int count = 0;

        for (Object item : cells)
        {
            JsonObject cell = (JsonObject) item;

            if ("logged".equals(cell.getString("kind")) && cell.getValue("value") instanceof Number value)
            {
                sum += value.doubleValue();

                count++;
            }
        }

        return count == 0 ? null : (int) Math.round(sum / count);
    }

    /**
     * The calculation behind a person's period utilization in the People table (reference section 12, closed periods:
     * hours logged ÷ (working days × {@code dayHours})).
     *
     * <p>{@code loggedHours}, {@code workDays} and {@code utilization} are the figures the table shows ({@code stats},
     * {@code work.periodWork}: a closed sprint's come from its snapshot, frozen with the rules and data of that day).
     * {@code current} is the same calculation over today's data ({@link PeriodWork#stats} of {@code facts}), null without
     * facts (a release); {@code changed} is true when it differs from the figures shown, which an Admin brings in line
     * by recalculating closed periods (Rules &amp; thresholds).
     *
     * <p>{@code issues} are the issues behind today's hours, most hours first: {@code {key, summary, status, statusName,
     * hours, inProgressHours, worklogHours, days}}, over the days {@link PeriodWork#stats} counts (past, not before
     * joining, not a holiday or leave day). Sub-tasks run alongside their parent and are not added, as on the heatmap.
     * Where a day's listed hours pass the hours it counts (the 200% day cap), the difference is {@code cappedHours};
     * hours a day counts beyond its issues (a visit's on-site hours) are {@code otherHours}. So the issues' hours, minus
     * {@code cappedHours}, plus {@code otherHours}, are {@code current.loggedHours}.
     *
     * @param stats     {@code {logged, work, cover}}, the figures shown
     * @param facts     {@code dayFacts} of the period, or empty
     * @param dayIssues {@link #dayIssues} of the period, or empty
     */
    public static JsonObject periodBreakdown(JsonObject stats, JsonArray facts, JsonObject dayIssues, LocalDate today, JsonObject rules)
    {
        double dayHours = rules.getDouble("dayHours", 8.0);

        double logged = number(stats, "logged");

        int work = (int) number(stats, "work");

        JsonObject out = new JsonObject()
                .put("loggedHours", round2(logged))
                .put("workDays", work)
                .put("dayHours", dayHours)
                .put("capacityHours", round2(work * dayHours))
                .put("utilization", stats.getValue("cover") instanceof Number cover ? (Integer) (int) Math.round(cover.doubleValue())
                        : work == 0 ? 0 : (int) Math.round(logged / (work * dayHours) * 100));

        if (facts == null || facts.isEmpty())
        {
            return out.putNull("current").put("changed", false).put("issues", new JsonArray())
                    .put("cappedHours", 0.0).put("otherHours", 0.0);
        }

        JsonObject now = PeriodWork.stats(facts, today, rules);

        Map<String, JsonObject> byKey = new java.util.LinkedHashMap<>();

        double capped = 0;

        double other = 0;

        for (Object item : facts)
        {
            JsonObject day = (JsonObject) item;

            String date = day.getString("date");

            boolean counted = !LocalDate.parse(date).isAfter(today) && !day.getBoolean("beforeJoining", false)
                    && !day.getBoolean("holiday", false) && !day.getBoolean("leave", false);

            if (!counted)
            {
                continue;
            }

            double listed = 0;

            JsonArray lines = dayIssues == null ? new JsonArray() : dayIssues.getJsonArray(date, new JsonArray());

            for (Object line : lines)
            {
                JsonObject issue = (JsonObject) line;

                boolean inProgress = SOURCE_IN_PROGRESS.equals(issue.getString("source"));

                if (inProgress && issue.getBoolean("subTask", false))
                {
                    continue;
                }

                double hours = number(issue, "hoursCounted");

                listed += hours;

                String key = String.valueOf(issue.getString("key"));

                JsonObject sum = byKey.computeIfAbsent(key, k -> new JsonObject()
                        .put("key", issue.getString("key"))
                        .put("summary", issue.getString("summary"))
                        .put("status", issue.getString("status"))
                        .put("statusName", issue.getString("statusName"))
                        .put("hours", 0.0)
                        .put("inProgressHours", 0.0)
                        .put("worklogHours", 0.0)
                        .put("days", new JsonArray()));

                String part = inProgress ? "inProgressHours" : "worklogHours";

                sum.put("hours", sum.getDouble("hours") + hours).put(part, sum.getDouble(part) + hours);

                if (!sum.getJsonArray("days").contains(date))
                {
                    sum.getJsonArray("days").add(date);
                }
            }

            double dayCounted = number(day, "hours");

            // each line is rounded to the hundredth: a smaller gap is that rounding, not hours of its own
            if (Math.abs(listed - dayCounted) >= ROUNDING_GAP)
            {
                capped += Math.max(0, listed - dayCounted);

                other += Math.max(0, dayCounted - listed);
            }
        }

        List<JsonObject> issues = new ArrayList<>(byKey.values());

        // an issue whose window added nothing (all of it outside In Progress / In Review) is not behind any hour
        issues.removeIf(issue -> round2(issue.getDouble("hours")) == 0);

        issues.forEach(issue -> issue.put("hours", round2(issue.getDouble("hours")))
                .put("inProgressHours", round2(issue.getDouble("inProgressHours")))
                .put("worklogHours", round2(issue.getDouble("worklogHours"))));

        issues.sort(Comparator.comparingDouble((JsonObject i) -> -i.getDouble("hours"))
                .thenComparing(i -> String.valueOf(i.getString("key"))));

        double nowLogged = number(now, "logged");

        int nowWork = now.getInteger("work", 0);

        int nowCover = now.getInteger("cover", 0);

        return out
                .put("current", new JsonObject()
                        .put("loggedHours", round2(nowLogged))
                        .put("workDays", nowWork)
                        .put("capacityHours", round2(nowWork * dayHours))
                        .put("utilization", nowCover))
                .put("changed", Math.abs(round2(nowLogged) - round2(logged)) >= 0.01 || nowWork != work)
                .put("issues", new JsonArray(new ArrayList<>(issues)))
                .put("cappedHours", round2(capped))
                .put("otherHours", round2(other));
    }

    /** The gap between a day's listed and counted hours that is only the rounding of its lines. */
    private static final double ROUNDING_GAP = 0.05;

    /**
     * The End date pushed summary of one issue, for the workload breakdowns (the heatmap's day breakdown, Daily
     * load): its detected {@code end_push} violations, those ignored as a typo or a bulk update left out. Null when
     * none is left. {@code pushCount} counts the pushes, {@code late} and {@code silent} say whether any was;
     * {@code state} is {@code open} while one is unreviewed, else {@code flagged} when one was flagged, else
     * {@code legit}; {@code violationId} is the newest push; {@code violations} lists each push's {@code id},
     * {@code version} and {@code reviewStatus}, so a review can answer every one of them.
     *
     * @param rows {@code [{id, occurredAt, detail: {late, silent}, ignoredReason, reviewStatus, version}]}, one issue's
     */
    public static JsonObject pushSummary(JsonArray rows)
    {
        List<JsonObject> pushes = new ArrayList<>();

        for (Object item : rows == null ? new JsonArray() : rows)
        {
            JsonObject row = (JsonObject) item;

            if (row.getString("ignoredReason") == null)
            {
                pushes.add(row);
            }
        }

        if (pushes.isEmpty())
        {
            return null;
        }

        pushes.sort(Comparator.comparing((JsonObject r) -> String.valueOf(r.getString("occurredAt"))).reversed()
                .thenComparing(r -> String.valueOf(r.getString("id"))));

        boolean late = false;

        boolean silent = false;

        JsonObject counts = new JsonObject().put("open", 0).put("flagged", 0).put("legit", 0);

        JsonArray violations = new JsonArray();

        for (JsonObject row : pushes)
        {
            JsonObject detail = row.getValue("detail") instanceof JsonObject d ? d : new JsonObject();

            late |= detail.getBoolean("late", false);

            silent |= detail.getBoolean("silent", false);

            String status = row.getString("reviewStatus", "open");

            counts.put(status, counts.getInteger(status, 0) + 1);

            violations.add(new JsonObject()
                    .put("id", row.getString("id"))
                    .put("version", row.getValue("version"))
                    .put("reviewStatus", status));
        }

        String state = counts.getInteger("open") > 0 ? "open" : counts.getInteger("flagged") > 0 ? "flagged" : "legit";

        return new JsonObject()
                .put("violationId", pushes.get(0).getString("id"))
                .put("pushCount", pushes.size())
                .put("late", late)
                .put("silent", silent)
                .put("state", state)
                .put("counts", counts)
                .put("violations", violations);
    }

    /**
     * Marks the issues behind one day with their End date pushed summary ({@code push}, from {@code pushes} by issue
     * id; issues without one are left as they are) and returns the hours of the marked issues, sub-tasks left out as
     * the day's load leaves them out. Every hour still counts toward the day's utilization: this only says how much
     * of it sits on pushed issues.
     *
     * @param issues one day's {@link #dayIssues} lines
     * @param pushes issue id -> {@link #pushSummary}
     */
    public static double markPushed(JsonArray issues, Map<String, JsonObject> pushes)
    {
        double pushed = 0;

        for (Object item : issues == null ? new JsonArray() : issues)
        {
            JsonObject issue = (JsonObject) item;

            JsonObject push = issue.getValue("issueId") instanceof String id ? pushes.get(id) : null;

            if (push == null)
            {
                continue;
            }

            issue.put("push", push);

            if (!issue.getBoolean("subTask", false))
            {
                pushed += number(issue, "hoursCounted");
            }
        }

        return round2(pushed);
    }

    private static double round2(double value)
    {
        return Math.round(value * 100) / 100.0;
    }

    private static double number(JsonObject row, String key)
    {
        return row.getValue(key) instanceof Number n ? n.doubleValue() : 0;
    }
}
