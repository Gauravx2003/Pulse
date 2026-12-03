package com.pulse.calc.work;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Predicate;

/**
 * Delivery in a period (task 8.1; reference section 12 "Sprint metrics"), ported from the prototype's
 * {@code perMetrics} and {@code median} (app.js ~2018, ~1541): story points committed and done,
 * commitment %, carried over, bugs, issues still open, median cycle time, estimate accuracy and the
 * issues that went stale, with the period's time from {@link PeriodWork}. Plus the spec's reopen rate.
 *
 * <p>An issue is {@code {key, issueType, status, storyPoints, estimateHours, spentHours, cycle,
 * carriedOver, wasStale, live, reopened, devDue, devDone}}: {@code cycle} in working days from {@link #cycleDays},
 * {@code live} for an issue of the active sprint.
 */
public final class SprintMetrics
{

    private SprintMetrics()
    {
    }

    /** {@code unit} of {@code com} and {@code dsp}: story points, or issues when no issue has any. */
    public static final String POINTS = "SP";

    public static final String ISSUES = "issues";

    /**
     * {@code {com, dsp, commit, unit, comSp, dspSp, issues, doneIssues, withDeadline, onTime, carry, bugs, open,
     * cyc, logged, work, cover, est, stale}}: commitment and estimate accuracy are % (null without anything committed or done
     * issues), {@code carry}, {@code bugs} and {@code open} are issue keys. {@code com} and {@code dsp} are
     * story points while any issue has some; when every issue's story points are empty they are issue
     * counts and {@code unit} is {@link #ISSUES} (a Jira without story points). {@code comSp}, {@code dspSp},
     * {@code issues} and {@code doneIssues} keep both, so team totals pick their own unit. {@code withDeadline}
     * counts the done issues with a Dev deadline ({@code devDue}, End Time (Dev)) and a Dev finish
     * ({@code devDone}, handed to QA or resolved), {@code onTime} those whose Dev finished on or before the
     * deadline day (On-time delivery, {@code WorkloadFormulas.withDevDelivery}).
     */
    public static JsonObject of(List<JsonObject> issues, JsonObject periodWork)
    {
        double committed = 0;

        double donePoints = 0;

        double doneSpent = 0;

        double doneEstimate = 0;

        int doneCount = 0;

        int stale = 0;

        int withDeadline = 0;

        int onTime = 0;

        JsonArray carry = new JsonArray();

        JsonArray bugs = new JsonArray();

        JsonArray open = new JsonArray();

        List<Double> cycles = new ArrayList<>();

        for (JsonObject issue : issues)
        {
            double points = Workload.orZero(Workload.number(issue, "storyPoints"));

            committed += points;

            boolean done = "Done".equals(issue.getString("status"));

            if (done)
            {
                doneCount++;

                donePoints += points;

                doneSpent += Workload.orZero(Workload.number(issue, "spentHours"));

                doneEstimate += Workload.orZero(Workload.number(issue, "estimateHours"));

                String due = day(issue.getString("devDue"));

                String finished = day(issue.getString("devDone"));

                if (due != null && finished != null)
                {
                    withDeadline++;

                    // ISO dates compare as text
                    if (finished.compareTo(due) <= 0)
                    {
                        onTime++;
                    }
                }

                Double cycle = Workload.number(issue, "cycle");

                if (cycle != null && cycle != 0)
                {
                    cycles.add(cycle);
                }
            }

            if (issue.getBoolean("carriedOver", false))
            {
                carry.add(issue.getString("key"));
            }

            if ("Bug".equals(issue.getString("issueType")))
            {
                bugs.add(issue.getString("key"));
            }

            if (issue.getBoolean("live", false) && !done)
            {
                open.add(issue.getString("key"));
            }

            if (issue.getBoolean("wasStale", false))
            {
                stale++;
            }
        }

        // no story points committed: count issues, also when there are none, so a person with no issues in the period
        // reads "0 issues", not an empty story-point commitment
        boolean byIssues = committed == 0;

        double com = byIssues ? issues.size() : committed;

        double dsp = byIssues ? doneCount : donePoints;

        Integer commit = com == 0 ? null : (int) Math.round(dsp / com * 100);

        Integer accuracy = doneCount == 0 || doneEstimate == 0 ? null : (int) Math.round(doneSpent / doneEstimate * 100);

        return new JsonObject()
                .put("com", com)
                .put("dsp", dsp)
                .put("commit", commit)
                .put("unit", byIssues ? ISSUES : POINTS)
                .put("comSp", committed)
                .put("dspSp", donePoints)
                .put("issues", issues.size())
                .put("doneIssues", doneCount)
                .put("withDeadline", withDeadline)
                .put("onTime", onTime)
                .put("carry", carry)
                .put("bugs", bugs)
                .put("open", open)
                .put("cyc", median(cycles))
                .put("logged", periodWork.getValue("logged"))
                .put("work", periodWork.getValue("work"))
                .put("cover", periodWork.getValue("cover"))
                .put("est", accuracy)
                .put("stale", stale);
    }

    /**
     * Cycle time: working days from the first move to In Progress to resolution, both included
     * (company calendar); null while unresolved.
     */
    public static Integer cycleDays(LocalDate started, LocalDate resolved, Predicate<LocalDate> companyWorking)
    {
        if (started == null || resolved == null)
        {
            return null;
        }

        return Workload.count(started, resolved, companyWorking);
    }

    /**
     * The cycle times behind {@code cyc}: done issues' {@code cycle}, zero and unknown left out (the
     * culture parameter "Median cycle time", {@code work.cultureInputs}).
     */
    public static JsonArray cycles(List<JsonObject> issues)
    {
        JsonArray out = new JsonArray();

        for (JsonObject issue : issues)
        {
            Double cycle = Workload.number(issue, "cycle");

            if ("Done".equals(issue.getString("status")) && cycle != null && cycle != 0)
            {
                out.add(cycle);
            }
        }

        return out;
    }

    /**
     * {@code {done, reopened}}: done bugs and how many of them were reopened (the culture parameter
     * "Bugs fixed without reopening", {@code work.cultureInputs}).
     */
    public static JsonObject doneBugs(List<JsonObject> issues)
    {
        int done = 0;

        int reopened = 0;

        for (JsonObject issue : issues)
        {
            if ("Bug".equals(issue.getString("issueType")) && "Done".equals(issue.getString("status")))
            {
                done++;

                if (issue.getBoolean("reopened", false))
                {
                    reopened++;
                }
            }
        }

        return new JsonObject().put("done", done).put("reopened", reopened);
    }

    /**
     * Reopen rate (spec section 12): done issues reopened within 14 days, as % of done issues; null
     * without done issues.
     */
    public static Integer reopenRate(List<JsonObject> issues)
    {
        int done = 0;

        int reopened = 0;

        for (JsonObject issue : issues)
        {
            if ("Done".equals(issue.getString("status")))
            {
                done++;

                if (issue.getBoolean("reopened", false))
                {
                    reopened++;
                }
            }
        }

        return done == 0 ? null : (int) Math.round(reopened * 100.0 / done);
    }

    /**
     * {@code median}: the middle value, the mean of the two middle values for an even count, 0 for none.
     */
    public static double median(List<Double> values)
    {
        if (values.isEmpty())
        {
            return 0;
        }

        List<Double> sorted = new ArrayList<>(values);

        Collections.sort(sorted);

        int middle = sorted.size() / 2;

        return sorted.size() % 2 == 1 ? sorted.get(middle) : (sorted.get(middle - 1) + sorted.get(middle)) / 2;
    }

    /** The date part of an ISO date or timestamp, or null. */
    private static String day(String value)
    {
        return value == null || value.length() < 10 ? null : value.substring(0, 10);
    }
}
