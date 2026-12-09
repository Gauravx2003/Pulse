package com.pulse.calc.work;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;

import java.time.LocalDate;
import java.util.List;
import java.util.function.Predicate;

/**
 * Live workload of a person in the active sprint (task 8.1, spec work/work-items and reference section 12
 * "Workload"), ported from the prototype's {@code band}, {@code idle}, {@code sprintElapsedPct},
 * {@code flags} and {@code metrics} (app.js ~158-186), plus the spec's remaining-hours fallback chain,
 * "no estimate" and the issue drawer's date and time checks. Pure functions over plain data.
 *
 * <p>An issue is a {@link JsonObject} with the {@code IssueRepository} keys: {@code key}, {@code status},
 * {@code storyPoints}, {@code estimateHours}, {@code spentHours}, {@code remainingHours}, {@code dueOn},
 * {@code startedOn}, plus {@code lastActivity} (ISO date or date-time of the assignee's last counted
 * activity). Rules are the rule set in force ({@code staleDays}, {@code notStartedPct}, {@code focus},
 * {@code under}, {@code healthy}, {@code over}). A working-day predicate answers for one person
 * (weekends, holidays, leave and visit days excluded) or for the company.
 */
public final class Workload
{

    /**
     * Utilization reported when no working day is left in the sprint (the prototype's 999).
     */
    public static final int NO_CAPACITY = 999;

    /**
     * "Estimate +50%": (spent + remaining) / original at or above this.
     */
    public static final double ESTIMATE_GROWTH = 1.5;

    /**
     * "Low logged time": spent / (working days in progress x focus x 0.75) below 0.3.
     */
    public static final double EXPECTED_SHARE_OF_FOCUS = 0.75;

    public static final double LOW_LOGGED = 0.3;

    /**
     * "Longer than estimated": in progress for more than twice the estimate (spec section 12 checks).
     */
    public static final double LONGER_THAN_ESTIMATE = 2;

    private Workload()
    {
    }

    /**
     * {@code band}: [tone, label] of a utilization %: Under below {@code under}, Healthy below
     * {@code healthy}, At capacity up to 100, Over up to {@code over}, then Critical.
     */
    public static JsonArray band(double utilization, JsonObject rules)
    {
        if (utilization < rules.getDouble("under", 60.0))
        {
            return new JsonArray().add("info").add("Under");
        }

        if (utilization < rules.getDouble("healthy", 85.0))
        {
            return new JsonArray().add("ok").add("Healthy");
        }

        if (utilization <= 100)
        {
            return new JsonArray().add("accent").add("At capacity");
        }

        if (utilization <= rules.getDouble("over", 120.0))
        {
            return new JsonArray().add("warn").add("Over");
        }

        return new JsonArray().add("danger").add("Critical");
    }

    /**
     * Remaining hours, the one rule every figure uses (the issue drawer, the issue lists, the live sprint's work and
     * utilization on Overview, Team utilization and the Sprint forecast, the planned load and the Action center). An
     * issue in QA or in another Waiting status ({@link #waitsOnOthers}, such as Jira's Waiting on the customer) is 0:
     * it is not the developer's work until it comes back, so it holds none of their capacity. Otherwise the Jira remaining estimate,
     * else original minus spent, else story points x hours per point (calibrated over the last 3 sprints; only once
     * calibrated), else, for an issue with a Dev window ({@link WorkloadFormulas#plannedHoursByIssue}: teams that plan
     * with Start Time (Dev) and End Time (Dev) instead of estimates, weighted by {@link #unestimatedDailyHours} and
     * {@link #sameDayHours}), its planned hours minus the hours logged on it ({@link #loggedHours}), never more than
     * the hours of the window still ahead ({@code plannedLeftHours}: none once End Time (Dev) has passed, none past the
     * sprint's end) nor below 0; else 0.
     */
    public static double remainingHours(JsonObject issue, double hoursPerPoint)
    {
        if (waitsOnOthers(issue))
        {
            return 0;
        }

        Double remaining = number(issue, "remainingHours");

        if (remaining != null)
        {
            return remaining;
        }

        Double estimate = number(issue, "estimateHours");

        if (estimate != null)
        {
            return Math.max(0, estimate - orZero(number(issue, "spentHours")));
        }

        Double points = number(issue, "storyPoints");

        if (points != null && points > 0 && hoursPerPoint > 0)
        {
            return points * hoursPerPoint;
        }

        Double left = number(issue, "plannedLeftHours");

        return left == null ? 0 : devWindowRemaining(issue, left);
    }

    /** Hours a single-day unestimated issue counts without an exact same-day duration ({@link #sameDayHours}). */
    public static final double SAME_DAY_DEFAULT_HOURS = 2;

    /**
     * The most hours a same-day window counts ({@link #sameDayHours}): a longer one (a whole working day, or a window
     * running into the night) reads as one focus day of effort on one ticket, never less than a shorter window.
     */
    public static final double SAME_DAY_MAX_HOURS = 6;

    /** Hours a working day an unestimated multi-day Sub-task or Bug counts ({@link #unestimatedDailyHours}). */
    public static final double SMALL_ISSUE_DAILY_HOURS = 2;

    /** Hours a working day any other unestimated multi-day issue (Task, Improvement, Story) counts. */
    public static final double ISSUE_DAILY_HOURS = 3;

    /**
     * The hours a working day an unestimated multi-day issue counts in its Dev window: {@value #SMALL_ISSUE_DAILY_HOURS}
     * for a Sub-task ({@link WorkIntervals#subTask}) or Bug, else {@value #ISSUE_DAILY_HOURS}, so one ticket never
     * reads as a whole focus day and two parallel Tasks make one.
     */
    public static double unestimatedDailyHours(String issueType)
    {
        boolean small = WorkIntervals.subTask(issueType)
                || issueType != null && "bug".equals(issueType.trim().toLowerCase(java.util.Locale.ROOT));

        return small ? SMALL_ISSUE_DAILY_HOURS : ISSUE_DAILY_HOURS;
    }

    /**
     * The planned hours of an unestimated issue whose Start Time (Dev) and End Time (Dev) fall on the same day: the
     * time between them rounded to the nearest half hour, at most {@value #SAME_DAY_MAX_HOURS}; under half an hour
     * {@value #SAME_DAY_DEFAULT_HOURS} (a date with no time, or a span that is not a real duration).
     */
    public static double sameDayHours(java.time.Instant start, java.time.Instant end)
    {
        double hours = (end.toEpochMilli() - start.toEpochMilli()) / 3_600_000.0;

        if (hours < 0.5)
        {
            return SAME_DAY_DEFAULT_HOURS;
        }

        return Math.min(Math.round(hours * 2) / 2.0, SAME_DAY_MAX_HOURS);
    }

    /**
     * {@code idle}: working days after the last activity up to today (the day of the activity itself
     * does not count, today does).
     */
    public static int idleDays(LocalDate lastActivity, LocalDate today, Predicate<LocalDate> working)
    {
        return count(lastActivity.plusDays(1), today, working);
    }

    /**
     * {@code sprintElapsedPct}: working days of the sprint passed before today, as % of all its
     * working days (company calendar).
     */
    public static int sprintElapsedPct(LocalDate start, LocalDate workEnd, LocalDate today, Predicate<LocalDate> companyWorking)
    {
        int all = count(start, workEnd, companyWorking);

        int past = count(start, today, companyWorking) - 1;

        return all == 0 ? 0 : (int) Math.round(past * 100.0 / all);
    }

    /**
     * {@code flags}: the issue's signals as [tone, label] pairs, in the prototype's order: Overdue ({@link #overdue}),
     * Stale, then Review wait or QA wait from {@code phase.bottleneck} (change phase-dwell-time-tracker), Not
     * started, Estimate +50%, Low logged time (never on the Dev window fallback, {@link #loggedSource}). A Done issue
     * has none; an {@linkplain #epic Epic} is never Stale and never Low logged time.
     */
    public static JsonArray flags(JsonObject issue, LocalDate today, JsonObject rules, int sprintElapsedPct,
                                  Predicate<LocalDate> working)
    {
        JsonArray out = new JsonArray();

        String status = issue.getString("status");

        if ("Done".equals(status))
        {
            return out;
        }

        int idle = idleDays(lastActivityDay(issue), today, working);

        if (overdue(issue, today))
        {
            out.add(new JsonArray().add("danger").add("Overdue"));
        }

        if (stalable(issue) && idle > rules.getInteger("staleDays", 2))
        {
            out.add(new JsonArray().add("accent").add("Stale"));
        }

        JsonObject bottleneck = bottleneck(issue);

        if (bottleneck != null)
        {
            out.add(new JsonArray().add("warn").add(bottleneck.getString("flag")));
        }

        if ("To Do".equals(status) && !issue.getBoolean("waiting", false) && sprintElapsedPct > rules.getInteger("notStartedPct", 40))
        {
            out.add(new JsonArray().add("accent").add("Not started"));
        }

        Double estimate = number(issue, "estimateHours");

        double spent = orZero(number(issue, "spentHours"));

        double remaining = orZero(number(issue, "remainingHours"));

        double logged = loggedHours(issue);

        if (estimate != null && estimate != 0 && (spent + remaining) / estimate >= ESTIMATE_GROWTH)
        {
            out.add(new JsonArray().add("warn").add("Estimate +50%"));
        }

        LocalDate started = date(issue, "startedOn");

        // the Dev window fallback is an estimate of the plan, not logged work: judging it would flag a small task
        // whose window spans two calendar days, so Low logged time needs Jira worklogs or nothing at all
        if (started != null && !epic(issue) && !LOGGED_DEV_WINDOW.equals(loggedSource(issue)))
        {
            double expected = count(started, today, working) * focus(rules) * EXPECTED_SHARE_OF_FOCUS;

            if (expected > 0 && logged / expected < LOW_LOGGED)
            {
                out.add(new JsonArray().add("info").add("Low logged time"));
            }
        }

        return out;
    }

    /**
     * Whether idleness can make the issue Stale: In Progress or In Review, and not {@code waiting} (in a tool
     * status where the next step is someone else's, such as Jira's In QA). An In Review issue whose entry into
     * review is recorded ({@code phase.current.phase} is review) is judged by Review wait instead (change
     * phase-dwell-time-tracker, design.md decision 6); a seed In Review issue has no review transition and stays
     * stalable. An {@linkplain #epic Epic} never is.
     */
    static boolean stalable(JsonObject issue)
    {
        String status = issue.getString("status");

        if (epic(issue))
        {
            return false;
        }

        // in QA the issue waits on the tester, not on the developer it is assigned to
        if (inQa(issue))
        {
            return false;
        }

        if ("In Review".equals(status) && reviewRecorded(issue))
        {
            return false;
        }

        return ("In Progress".equals(status) || "In Review".equals(status)) && !issue.getBoolean("waiting", false);
    }

    /**
     * Whether the issue is an Epic ({@code issueType}): a tracking container whose work happens on its child issues,
     * so it is never Stale and never Low logged time, and its last activity includes its children's
     * ({@code WorkloadFormulas.ISSUE_ROW}).
     */
    public static boolean epic(JsonObject issue)
    {
        String type = issue.getString("issueType");

        return type != null && "epic".equalsIgnoreCase(type.trim());
    }

    /**
     * The remaining work of an issue whose remaining work comes from its Dev window ({@link #remainingHours}, change
     * jira-future-sprints). Planned minus logged ({@link #loggedHours}), never below 0:
     * <ul>
     *   <li>while End Time (Dev) is today or later, never more than the hours of the window still ahead
     *       ({@code plannedLeftHours});</li>
     *   <li>once it has passed ({@code plannedOverdue}), a Done or In Review issue has none; a To Do or In Progress one
     *       still owes the balance its Jira worklogs leave ({@code spentHours}), or one day of the issue's own allocation
     *       ({@code plannedFocus}: {@link #unestimatedDailyHours} or its same-day hours) when no time was logged in
     *       Jira (interval hours are the Dev window itself, not tracked work), at most that allocation per working day
     *       left in the sprint ({@code plannedCarryCap}; no cap without a dated sprint), so an
     *       overdue engineer never looks free while percentages stay realistic.</li>
     * </ul>
     */
    static double devWindowRemaining(JsonObject issue, double left)
    {
        double planned = orZero(number(issue, "plannedHours"));

        double logged = loggedHours(issue);

        if (!issue.getBoolean("plannedOverdue", false))
        {
            return Math.max(0, Math.min(planned - logged, left));
        }

        if (!owesDevWork(issue))
        {
            return 0;
        }

        double spent = orZero(number(issue, "spentHours"));

        double carry = spent > 0 ? Math.max(0, planned - spent) : orZero(number(issue, "plannedFocus"));

        Double cap = number(issue, "plannedCarryCap");

        return cap == null ? carry : Math.min(carry, cap);
    }

    /** Whether the developer still owes work on an open issue: To Do or In Progress, not in QA or another Waiting status. */
    static boolean owesDevWork(JsonObject issue)
    {
        String status = issue.getString("status");

        return ("To Do".equals(status) || "In Progress".equals(status)) && !waitsOnOthers(issue);
    }

    /**
     * Whether the issue is overdue: its Jira due date has passed, or, for work the developer still owes
     * ({@link #owesDevWork}), its End Time (Dev) has ({@code plannedOverdue}). A Done issue never is, nor one that waits
     * on someone else ({@link #waitsOnOthers}): in QA, or parked in a Waiting status such as Waiting on the customer or
     * Blocked. The developer has handed it on, so a passed date says nothing about them (fair by design); its In QA or
     * Waiting status still shows.
     */
    public static boolean overdue(JsonObject issue, LocalDate today)
    {
        if ("Done".equals(issue.getString("status")) || waitsOnOthers(issue))
        {
            return false;
        }

        LocalDate due = date(issue, "dueOn");

        return due != null && due.isBefore(today) || issue.getBoolean("plannedOverdue", false) && owesDevWork(issue);
    }

    /**
     * Whether an open issue waits on someone other than its assignee: in QA ({@link #inQa}) or in a tool status that
     * waits ({@code waiting}). Such an issue is never Stale ({@link #stalable}) and never counts in the Stale issues
     * KPI ({@link #live}).
     */
    public static boolean waitsOnOthers(JsonObject issue)
    {
        return inQa(issue) || issue.getBoolean("waiting", false);
    }

    /**
     * Whether an open issue is parked in a tool Waiting status that is not QA ({@code waiting} and not {@link #inQa}),
     * such as Jira's Waiting (on the customer) or Blocked: never Overdue, Stale or Not started, and no remaining work.
     */
    public static boolean parked(JsonObject issue)
    {
        return !"Done".equals(issue.getString("status")) && issue.getBoolean("waiting", false) && !inQa(issue);
    }

    /**
     * Whether an open issue is in QA: its Jira status name is a QA status ({@link PhaseDwell#isQa}, such as "In QA").
     * Its developer has no remaining work on it and it is never stale against them.
     */
    public static boolean inQa(JsonObject issue)
    {
        return !"Done".equals(issue.getString("status")) && PhaseDwell.isQa(issue.getString("statusName"));
    }

    /** Whether the issue's current status stint is a recorded review stint ({@code phase.current.phase}). */
    private static boolean reviewRecorded(JsonObject issue)
    {
        JsonObject phase = issue.getJsonObject("phase");

        JsonObject current = phase == null ? null : phase.getJsonObject("current");

        return current != null && PhaseDwell.REVIEW.equals(current.getString("phase"));
    }

    /** The issue's phase bottleneck ({@code phase.bottleneck}: Review wait or QA wait), or null. */
    static JsonObject bottleneck(JsonObject issue)
    {
        JsonObject phase = issue.getJsonObject("phase");

        return phase == null ? null : phase.getJsonObject("bottleneck");
    }

    /**
     * The hours logged on the issue for "Low logged time": its time spent, or, when the tool tracks none, the
     * weighted effort of its work intervals ({@code intervalHours}, {@link WorkIntervals#issueEffort}: 2 h or 3 h a
     * working day by issue type, a same-day window its duration or 2 h, nothing while To Do).
     */
    static double loggedHours(JsonObject issue)
    {
        double spent = orZero(number(issue, "spentHours"));

        return spent > 0 ? spent : orZero(number(issue, "intervalHours"));
    }

    /** {@link #loggedHours}' source: Jira worklogs. */
    public static final String LOGGED_JIRA = "jira";

    /** {@link #loggedHours}' source: the weighted Dev window ({@link WorkIntervals#issueEffort}), no worklogs. */
    public static final String LOGGED_DEV_WINDOW = "devWindow";

    /**
     * Where {@link #loggedHours} comes from: {@value #LOGGED_JIRA} when Jira holds time spent, {@value #LOGGED_DEV_WINDOW}
     * when it is the weighted Start Time (Dev) → End Time (Dev) fallback, else null (nothing logged).
     */
    static String loggedSource(JsonObject issue)
    {
        if (orZero(number(issue, "spentHours")) > 0)
        {
            return LOGGED_JIRA;
        }

        return orZero(number(issue, "intervalHours")) > 0 ? LOGGED_DEV_WINDOW : null;
    }

    /**
     * "No estimate": neither an original estimate nor story points.
     */
    public static boolean noEstimate(JsonObject issue)
    {
        Double estimate = number(issue, "estimateHours");

        Double points = number(issue, "storyPoints");

        return (estimate == null || estimate == 0) && (points == null || points == 0);
    }

    /**
     * The issue drawer's "Date &amp; time verification": idle working days against the stale threshold,
     * logged against elapsed at 75% of focus, estimate drift, longer than estimated and days of work
     * left. Ratios are null when they cannot be judged.
     */
    public static JsonObject checks(JsonObject issue, LocalDate today, JsonObject rules, Predicate<LocalDate> working)
    {
        return checks(issue, today, rules, working, orZero(number(issue, "remainingHours")));
    }

    /**
     * {@link #checks(JsonObject, LocalDate, JsonObject, Predicate)} with {@code remainingWork}, the issue's
     * {@link #remainingHours}, for "Days of work left", so the drawer's check reads the number its Remaining tile shows.
     */
    public static JsonObject checks(JsonObject issue, LocalDate today, JsonObject rules, Predicate<LocalDate> working,
                                    double remainingWork)
    {
        int idle = idleDays(lastActivityDay(issue), today, working);

        String status = issue.getString("status");

        LocalDate started = date(issue, "startedOn");

        int inProgress = started == null ? 0 : count(started, today, working);

        double focus = focus(rules);

        double expected = inProgress * focus * EXPECTED_SHARE_OF_FOCUS;

        double spent = orZero(number(issue, "spentHours"));

        double remaining = orZero(number(issue, "remainingHours"));

        Double estimate = number(issue, "estimateHours");

        Double logged = expected > 0 ? loggedHours(issue) / expected : null;

        Double drift = estimate == null || estimate == 0 ? null : (spent + remaining) / estimate;

        Double estimateDays = estimate == null || estimate == 0 ? null : estimate / focus;

        return new JsonObject()
                .put("idleDays", idle)
                .put("staleAfter", rules.getInteger("staleDays", 2))
                .put("stale", stalable(issue) && idle > rules.getInteger("staleDays", 2))
                .put("workingDaysInProgress", inProgress)
                .put("expectedHours", expected)
                .put("loggedShare", logged)
                .put("lowLogged", logged != null && logged < LOW_LOGGED && !epic(issue) && !LOGGED_DEV_WINDOW.equals(loggedSource(issue)))
                .put("estimateDrift", drift)
                .put("estimateGrew", drift != null && drift >= ESTIMATE_GROWTH)
                .put("longerThanEstimate", estimateDays != null && inProgress > LONGER_THAN_ESTIMATE * estimateDays)
                .put("daysLeft", remainingWork / focus);
    }

    /**
     * The open issues of a live sprint, {@code [{key, rem, due}]} with the remaining hours of
     * {@link #remainingHours}, for the sprint forecast ({@link ActionCenter#forecast}).
     */
    public static JsonArray openIssues(List<JsonObject> issues, double hoursPerPoint)
    {
        JsonArray out = new JsonArray();

        for (JsonObject issue : issues)
        {
            if (!"Done".equals(issue.getString("status")))
            {
                out.add(new JsonObject()
                        .put("key", issue.getString("key"))
                        .put("rem", remainingHours(issue, hoursPerPoint))
                        .put("due", issue.getString("dueOn")));
            }
        }

        return out;
    }

    /**
     * {@code dormant}: no activity by anyone ({@code lastAnyActivity}) for more than rule {@code activityDays}
     * calendar days (change jira-open-issue-flags decision 3); false without a last activity.
     */
    public static boolean dormant(JsonObject issue, LocalDate today, JsonObject rules)
    {
        LocalDate last = date(issue, "lastAnyActivity");

        return last != null && last.plusDays(rules.getInteger("activityDays", 30)).isBefore(today);
    }

    /**
     * One open issue outside the sprint rules: {@link #flags} with sprint progress 0, so Not started never
     * fires; a dormant issue drops Stale and keeps Overdue (change jira-open-issue-flags decision 3). Returns
     * a copy with {@code flags}, {@code dormant} and {@code idle}.
     */
    public static JsonObject openIssue(JsonObject issue, LocalDate today, JsonObject rules, Predicate<LocalDate> working)
    {
        JsonArray flags = flags(issue, today, rules, 0, working);

        boolean dormant = dormant(issue, today, rules);

        if (dormant)
        {
            JsonArray kept = new JsonArray();

            for (Object flag : flags)
            {
                if (!"Stale".equals(((JsonArray) flag).getString(1)))
                {
                    kept.add(flag);
                }
            }

            flags = kept;
        }

        return issue.copy()
                .put("flags", flags)
                .put("dormant", dormant)
                .put("idle", idle(issue, today, working));
    }

    /**
     * Whether an issue's {@code flags} hold the given label.
     */
    public static boolean hasFlag(JsonObject issue, String label)
    {
        return issue.getJsonArray("flags", new JsonArray()).stream().anyMatch(f -> label.equals(((JsonArray) f).getString(1)));
    }

    /**
     * {@code counts} of the Open issues view: {@code {all, overdue, stale, dormant}} over issues from
     * {@link #openIssue}.
     */
    public static JsonObject openIssueCounts(List<JsonObject> issues)
    {
        int overdue = 0;

        int stale = 0;

        int dormant = 0;

        for (JsonObject issue : issues)
        {
            overdue += hasFlag(issue, "Overdue") ? 1 : 0;

            stale += hasFlag(issue, "Stale") ? 1 : 0;

            dormant += issue.getBoolean("dormant", false) ? 1 : 0;
        }

        return new JsonObject().put("all", issues.size()).put("overdue", overdue).put("stale", stale).put("dormant", dormant);
    }

    /**
     * {@code metrics}: the live sprint of one person: open, done and stale issue keys, remaining hours,
     * days of work, capacity (working days from today to the sprint's last working day), utilization
     * with its band, story points and the oldest idle stale issue. Stale here means any of Stale,
     * Overdue or Not started, never for an issue that waits on someone else ({@link #waitsOnOthers}): the issue
     * drawer calls it "never Stale", so the Stale issues KPI and its list leave it out even when it is overdue.
     */
    public static JsonObject live(List<JsonObject> issues, LocalDate today, LocalDate sprintWorkEnd, JsonObject rules,
                                  int sprintElapsedPct, Predicate<LocalDate> working, double hoursPerPoint)
    {
        JsonArray open = new JsonArray();

        JsonArray done = new JsonArray();

        JsonArray stale = new JsonArray();

        JsonArray overdue = new JsonArray();

        double remaining = 0;

        double points = 0;

        int oldest = 0;

        for (JsonObject issue : issues)
        {
            points += orZero(number(issue, "storyPoints"));

            if ("Done".equals(issue.getString("status")))
            {
                done.add(issue.getString("key"));

                continue;
            }

            open.add(issue.getString("key"));

            remaining += remainingHours(issue, hoursPerPoint);

            JsonArray flags = flags(issue, today, rules, sprintElapsedPct, working);

            if (owesDevWork(issue) && overdue(issue, today))
            {
                overdue.add(issue.getString("key"));
            }

            boolean signal = !waitsOnOthers(issue) && flags.stream().map(f -> ((JsonArray) f).getString(1))
                    .anyMatch(label -> "Stale".equals(label) || "Overdue".equals(label) || "Not started".equals(label));

            if (signal)
            {
                stale.add(issue.getString("key"));

                oldest = Math.max(oldest, idleDays(lastActivityDay(issue), today, working));
            }
        }

        double work = remaining / focus(rules);

        int capacity = count(today, sprintWorkEnd, working);

        int utilization = capacity == 0 ? NO_CAPACITY : (int) Math.round(work / capacity * 100);

        return new JsonObject()
                .put("open", open)
                .put("rem", remaining)
                .put("work", work)
                .put("cap", capacity)
                .put("util", utilization)
                .put("band", band(utilization, rules))
                .put("stale", stale)
                .put("overdue", overdue)
                .put("sp", points)
                .put("done", done)
                .put("oldest", oldest);
    }

    /**
     * The planned load of a sprint that has not started (change jira-future-sprints): the remaining hours of the
     * person's open issues in it ({@link #remainingHours}) at {@code focus} hours a day, over the person's working days of
     * the sprint's window, {@code from} to {@code workEnd}. A planned sprint without dates has the default window of
     * ten working days, 60 focus hours at the default focus. Banded as live utilization; {@link #NO_CAPACITY} when
     * the person has no working day in the window.
     *
     * @return {@code {open, rem, work, cap, util, band}}: {@code work} and {@code cap} in days
     */
    public static JsonObject planned(List<JsonObject> issues, LocalDate from, LocalDate workEnd, JsonObject rules,
                                     Predicate<LocalDate> working, double hoursPerPoint)
    {
        JsonArray open = new JsonArray();

        double remaining = 0;

        for (JsonObject issue : issues)
        {
            if (!"Done".equals(issue.getString("status")))
            {
                open.add(issue.getString("key"));

                remaining += remainingHours(issue, hoursPerPoint);
            }
        }

        double work = remaining / focus(rules);

        int capacity = count(from, workEnd, working);

        int utilization = capacity == 0 ? NO_CAPACITY : (int) Math.round(work / capacity * 100);

        return new JsonObject()
                .put("open", open)
                .put("rem", remaining)
                .put("work", work)
                .put("cap", capacity)
                .put("util", utilization)
                .put("band", band(utilization, rules));
    }

    /**
     * Working days from {@code from} to {@code to}, both included.
     */
    public static int count(LocalDate from, LocalDate to, Predicate<LocalDate> working)
    {
        int n = 0;

        for (LocalDate day = from; !day.isAfter(to); day = day.plusDays(1))
        {
            if (working.test(day))
            {
                n++;
            }
        }

        return n;
    }

    private static double focus(JsonObject rules)
    {
        return rules.getDouble("focus", 6.0);
    }

    /**
     * Working days the issue has been idle (see {@link #idleDays}); null when it has no last activity.
     */
    public static Integer idle(JsonObject issue, LocalDate today, Predicate<LocalDate> working)
    {
        return issue.getString("lastActivity") == null ? null : idleDays(lastActivityDay(issue), today, working);
    }

    private static LocalDate lastActivityDay(JsonObject issue)
    {
        String last = issue.getString("lastActivity");

        return LocalDate.parse(last.substring(0, 10));
    }

    private static LocalDate date(JsonObject issue, String key)
    {
        String value = issue.getString(key);

        return value == null ? null : LocalDate.parse(value.substring(0, 10));
    }

    static Double number(JsonObject row, String key)
    {
        Object value = row.getValue(key);

        if (value == null)
        {
            return null;
        }

        return value instanceof Number n ? n.doubleValue() : Double.valueOf(value.toString());
    }

    static double orZero(Double value)
    {
        return value == null ? 0 : value;
    }
}
