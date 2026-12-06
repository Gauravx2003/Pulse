package com.pulse.calc.work;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * The numbers of the Overview and Work items screens (task 8.2, spec work/work-items, reference section
 * 7.1-7.2) that are not sprint metrics: the daily load of the active sprint, utilization by sprint, the
 * overview alert and the share of a release. Ported from the prototype's {@code pSprint} daily load,
 * {@code utilTrendCard}, {@code pOverview} alerts and {@code releaseCard} (app.js ~241-296, ~2022-2031).
 * Pure functions over plain data.
 */
public final class WorkViews
{

    public static final String OVERLOADED = "overloaded";

    public static final String UNDER = "under";

    public static final String ONBOARDING = "onboarding";

    private WorkViews()
    {
    }

    /**
     * The Daily load rows with the issues behind each past day ({@code issues}, {@link TeamViews#dayIssues} lines);
     * a day from today on is a forecast and has none.
     *
     * @param issues {@link TeamViews#dayIssues}
     */
    public static JsonArray withIssues(JsonArray days, JsonObject issues)
    {
        for (Object item : days)
        {
            JsonObject day = (JsonObject) item;

            if ("logged".equals(day.getString("kind")))
            {
                day.put("issues", issues == null ? new JsonArray() : issues.getJsonArray(day.getString("date"), new JsonArray()));
            }
        }

        return days;
    }

    /** The {@link TeamViews#dayIssues} form of Daily load rows carrying {@link #withIssues}: {@code {date: [lines]}}. */
    public static JsonObject issuesByDay(JsonArray days)
    {
        JsonObject out = new JsonObject();

        for (Object item : days == null ? new JsonArray() : days)
        {
            JsonObject day = (JsonObject) item;

            if (day.getValue("issues") instanceof JsonArray lines)
            {
                out.put(day.getString("date"), lines);
            }
        }

        return out;
    }

    /**
     * Daily load: one row per company working day of the active sprint; before today the hours logged,
     * from today the remaining hours spread over the remaining capacity (0 on a day the person does not
     * work). A leave or visit day is labelled and shows no hours. A past day carries {@code util}, its
     * utilization % as the heatmap reads it ({@link TeamViews#dayUtilization}); when its hours partly come
     * from work intervals, that part is {@code intervalHours} (= {@code intervalLoad}, concurrent issues summed).
     *
     * @param logged       hours per day, worklogs plus the work interval load
     * @param intervalLoad the part of {@code logged} from work intervals, concurrent issues summed, per day
     *                     ({@link WorkIntervals#load})
     */
    public static JsonArray dailyLoad(List<LocalDate> sprintDays, LocalDate today, Map<String, Double> logged,
                                      JsonObject intervalLoad, double remaining, int capacity,
                                      Predicate<LocalDate> working, Set<String> leave, Set<String> visits, JsonObject rules)
    {
        JsonArray out = new JsonArray();

        double perDay = remaining / Math.max(capacity, 1);

        for (LocalDate day : sprintDays)
        {
            String key = day.toString();

            boolean past = day.isBefore(today);

            String note = leave.contains(key) ? "Leave" : visits.contains(key) ? "Customer visit" : null;

            double hours = past ? logged.getOrDefault(key, 0.0) : working.test(day) ? perDay : 0;

            JsonObject row = new JsonObject()
                    .put("date", key)
                    .put("kind", past ? "logged" : "planned")
                    .put("hours", note == null ? hours : null)
                    .put("note", note)
                    .put("today", day.equals(today));

            double load = intervalLoad == null ? 0 : intervalLoad.getDouble(key, 0.0);

            if (past && note == null)
            {
                if (load > 0)
                {
                    row.put("intervalHours", load).put("intervalLoad", load);
                }

                row.put("util", TeamViews.dayUtilization(row, rules));
            }

            out.add(row);
        }

        return out;
    }

    /**
     * Utilization by sprint: each sprint's utilization (the active one is a forecast) with its band, and
     * the overall average of the finished sprints, rounded, with its band; {@code overall} is null with no
     * finished sprint.
     */
    public static JsonObject utilizationTrend(JsonArray sprints, JsonObject rules)
    {
        double sum = 0;

        int finished = 0;

        JsonArray banded = new JsonArray();

        for (Object item : sprints)
        {
            JsonObject sprint = (JsonObject) item;

            Double util = Workload.number(sprint, "util");

            banded.add(sprint.copy().put("band", util == null ? null : Workload.band(util, rules)));

            if (!sprint.getBoolean("live", false))
            {
                sum += Workload.orZero(Workload.number(sprint, "util"));

                finished++;
            }
        }

        Integer overall = finished == 0 ? null : (int) Math.round(sum / finished);

        return new JsonObject()
                .put("sprints", banded)
                .put("overall", overall)
                .put("band", overall == null ? null : Workload.band(overall, rules))
                .put("finished", finished);
    }

    /**
     * The Overview alert of the active sprint: On onboarding when on an onboarding plan (utilization is
     * not judged, so no overload alert: the spec wins over the prototype, which checks overload first),
     * otherwise Overloaded above 100% (the days of work beyond capacity, upcoming leave and the biggest To
     * Do issue to move), otherwise Under below the {@code under} rule (the spare days); null otherwise.
     */
    public static JsonObject alert(JsonObject live, JsonObject onboarding, List<String> upcomingLeave, JsonObject biggestToDo,
                                   JsonObject rules)
    {
        int utilization = live.getInteger("util");

        double work = live.getDouble("work");

        int capacity = live.getInteger("cap");

        // A joiner on onboarding is not judged on utilization: no overload alert (spec work/work-items).
        if (onboarding != null)
        {
            return new JsonObject().put("kind", ONBOARDING).put("plan", onboarding);
        }

        if (utilization > 100)
        {
            return new JsonObject()
                    .put("kind", OVERLOADED)
                    .put("band", live.getJsonArray("band"))
                    .put("critical", utilization > rules.getDouble("over", 120.0))
                    .put("workDays", work)
                    .put("capacity", capacity)
                    .put("daysOver", work - capacity)
                    .put("leave", new JsonArray(List.copyOf(upcomingLeave)))
                    .put("suggestMove", biggestToDo);
        }

        if (utilization < rules.getDouble("under", 60.0))
        {
            return new JsonObject()
                    .put("kind", UNDER)
                    .put("band", live.getJsonArray("band"))
                    .put("spareDays", capacity - work);
        }

        return null;
    }

    /**
     * Share of a release: the person's story points done as % of the team's, 0 when the team did none.
     */
    public static int releaseShare(double personDone, double teamDone)
    {
        return teamDone == 0 ? 0 : (int) Math.round(personDone / teamDone * 100);
    }
}
