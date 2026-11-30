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
     * The rebalance suggestion (spec "Rebalance suggestion"): the most loaded person above 100% who has a
     * To Do issue, their biggest To Do issue by remaining hours, and the first person below the
     * {@code under} rule, by utilization from the top as in the prototype, who is not onboarding and
     * whose skills match. New levels move the issue's hours at {@code focus} hours a day. Null when
     * nobody fits. Nothing is written anywhere: Reassign happens in Jira.
     *
     * @param rows   {@code {id, name, util, work, cap, onboarding, level, skills}} per person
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
                boolean candidate = number(to, "util") < under && !to.getBoolean("onboarding", false)
                        && number(to, "cap") > 0 && !to.getString("id").equals(from.getString("id"));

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

        // story points while anyone's issues have some, else issue counts (SprintMetrics#of)
        boolean byIssues = committed == 0 && committedIssues > 0;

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

    private static double number(JsonObject row, String key)
    {
        return row.getValue(key) instanceof Number n ? n.doubleValue() : 0;
    }
}
