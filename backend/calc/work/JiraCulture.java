package com.pulse.calc.work;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The pure parts of the Jira culture parameters (change culture-values-real-stack, design.md §2), read by
 * {@link WorkCultureFormulas}: plain data in, plain data out, no database.
 */
public final class JiraCulture
{
    /** Issue type names counted by "POCs, spikes & R&D tasks delivered", lower case. */
    public static final Set<String> SPIKE_TYPES = Set.of("spike", "poc", "r&d", "research");

    /** The label of a risk ("Early risks & blockers raised"), lower case. */
    public static final String RISK_LABEL = "risk";

    /**
     * SQL condition on one lower-case label {@code l} that marks POC work ("POCs, spikes &amp; R&amp;D tasks delivered"):
     * {@code poc}, or a label starting {@code poc-} or ending {@code -poc} ({@code POC-Failed}, {@code dev-poc}). The
     * company labels POCs instead of using a Spike issue type (pulse_live, design.md Risks).
     */
    public static final String POC_LABEL = "(l = 'poc' OR l LIKE 'poc-%' OR l LIKE '%-poc')";

    /**
     * SQL condition on one lower-case label {@code l} that marks reusable work ("Reusable templates &amp; test
     * coverage"): it contains {@code template} or {@code automat} ({@code Monitor-Template}, {@code Automation-Testing}),
     * but not {@code miss} ({@code Automation_Miss}, a missed automation).
     */
    public static final String TEMPLATE_LABEL = "((l LIKE '%template%' OR l LIKE '%automat%') AND l NOT LIKE '%miss%')";

    /**
     * Changelog fields whose change after the sprint started counts as churn ("Scope & estimate stability"), lower
     * case: the estimate, story points, the due date and End Time (Dev), which the team uses as the delivery date.
     */
    public static final Set<String> CHURN_FIELDS = Set.of("timeoriginalestimate", "original estimate", "story points",
            "duedate", "due date", "end time (dev)");

    private JiraCulture()
    {
    }

    /** Issues carried over per sprint, one decimal; null with no sprint. */
    public static Double perSprint(int carried, int sprints)
    {
        return sprints == 0 ? null : Math.round(carried * 10.0 / sprints) / 10.0;
    }

    /**
     * Stale ÷ open in %, where issues in QA or a Waiting status are neither stale nor open ("Low stale share of open
     * work"); 0 with nothing open.
     */
    public static long staleShare(int stale, int open, int waitingOnOthers)
    {
        int counted = open - waitingOnOthers;

        return counted <= 0 ? 0 : Math.round(Math.min(stale, counted) * 100.0 / counted);
    }

    /**
     * The median working days an issue spent Blocked or Waiting, over the given dwells ({@link PhaseDwell#dwell})
     * that have any such time, one decimal; null when none has.
     */
    public static Double blockerDays(List<JsonObject> dwells)
    {
        List<Double> days = new ArrayList<>();

        for (JsonObject dwell : dwells)
        {
            JsonObject blocked = dwell == null ? null : dwell.getJsonObject("phases", new JsonObject()).getJsonObject(PhaseDwell.BLOCKED);

            if (blocked != null && blocked.getValue("days") instanceof Number d && d.doubleValue() > 0)
            {
                days.add(d.doubleValue());
            }
        }

        return days.isEmpty() ? null : Math.round(SprintMetrics.median(days) * 10) / 10.0;
    }

    /**
     * The person's main component: the one on most of their done issues ({@code [{components, resolvedOn}]}), ties
     * to the name first in alphabetical order; null when none has a component.
     */
    public static String mainComponent(List<JsonObject> done)
    {
        Map<String, Integer> counts = new LinkedHashMap<>();

        for (JsonObject issue : done)
        {
            for (Object c : issue.getJsonArray("components", new JsonArray()))
            {
                counts.merge(String.valueOf(c), 1, Integer::sum);
            }
        }

        return counts.entrySet().stream()
                .max(Comparator.<Map.Entry<String, Integer>>comparingInt(Map.Entry::getValue)
                        .thenComparing(Map.Entry::getKey, Comparator.reverseOrder()))
                .map(Map.Entry::getKey)
                .orElse(null);
    }

    /**
     * Done issues resolved from {@code from} to {@code to} that have a component and none of them is {@code main}
     * ("Cross-component work"); 0 without a main component.
     */
    public static int crossComponent(List<JsonObject> done, String main, LocalDate from, LocalDate to)
    {
        if (main == null)
        {
            return 0;
        }

        int out = 0;

        for (JsonObject issue : done)
        {
            JsonArray components = issue.getJsonArray("components", new JsonArray());

            String resolved = issue.getString("resolvedOn");

            if (resolved == null || components.isEmpty() || components.contains(main))
            {
                continue;
            }

            LocalDate day = LocalDate.parse(resolved);

            if (!day.isBefore(from) && !day.isAfter(to))
            {
                out++;
            }
        }

        return out;
    }

    /**
     * Cycle times in working days from start to the first move into QA, or to resolution when the issue never went
     * to QA ("Median cycle time"): {@code issues} are sprint rows with {@code id}, {@code status}, {@code startedOn}
     * and {@code resolvedOn}; {@code qaOn} maps an issue id to its first QA day. Zero and unknown are left out, as
     * {@link SprintMetrics#cycles}.
     */
    public static JsonArray cycles(List<JsonObject> issues, JsonObject qaOn, java.util.function.Predicate<LocalDate> working)
    {
        JsonArray out = new JsonArray();

        for (JsonObject issue : issues)
        {
            if (!"Done".equals(issue.getString("status")) || issue.getString("startedOn") == null
                    || issue.getString("resolvedOn") == null)
            {
                continue;
            }

            LocalDate started = LocalDate.parse(issue.getString("startedOn").substring(0, 10));

            LocalDate end = LocalDate.parse(issue.getString("resolvedOn").substring(0, 10));

            String qa = qaOn.getString(issue.getString("id"));

            if (qa != null)
            {
                LocalDate q = LocalDate.parse(qa);

                if (!q.isBefore(started) && q.isBefore(end))
                {
                    end = q;
                }
            }

            Integer cycle = SprintMetrics.cycleDays(started, end, working);

            if (cycle != null && cycle != 0)
            {
                out.add(cycle);
            }
        }

        return out;
    }

    /**
     * Hours logged ÷ original estimate in %, over done issues with an estimate; an issue with no time logged in the
     * tool counts its work-interval hours ({@code intervalHours}). Null when no done issue has an estimate.
     */
    public static Integer effortAccuracy(List<JsonObject> issues)
    {
        double logged = 0;

        double estimate = 0;

        for (JsonObject issue : issues)
        {
            double est = Workload.orZero(Workload.number(issue, "estimateHours"));

            if (!"Done".equals(issue.getString("status")) || est == 0)
            {
                continue;
            }

            double spent = Workload.orZero(Workload.number(issue, "spentHours"));

            logged += spent > 0 ? spent : Workload.orZero(Workload.number(issue, "intervalHours"));

            estimate += est;
        }

        return estimate == 0 ? null : (int) Math.round(logged / estimate * 100);
    }

    /**
     * Done issues finished on or before their first End Time (Dev) ("Effort predictability" on End Time, change
     * culture-data-coverage, design.md decision 5): {@code {onTime, of}}. An issue finishes at its first move into QA
     * ({@code qaOn}: issue id to day), or at resolution when that comes first or it never went to QA;
     * {@code firstEnd} maps an issue id to the day of its first End Time (Dev) ({@code issue_slippage.original_dev_end}).
     * Issues with no End Time (Dev) or no finish day are left out of both counts.
     */
    public static JsonObject endTimeShare(List<JsonObject> issues, JsonObject qaOn, JsonObject firstEnd)
    {
        int onTime = 0;

        int of = 0;

        for (JsonObject issue : issues)
        {
            String id = issue.getString("id");

            String promised = id == null ? null : firstEnd.getString(id);

            if (!"Done".equals(issue.getString("status")) || promised == null)
            {
                continue;
            }

            LocalDate finished = earliest(day(issue.getString("resolvedOn")), day(qaOn.getString(id)));

            if (finished == null)
            {
                continue;
            }

            of++;

            if (!finished.isAfter(LocalDate.parse(promised.substring(0, 10))))
            {
                onTime++;
            }
        }

        return new JsonObject().put("onTime", onTime).put("of", of);
    }

    private static LocalDate day(String value)
    {
        return value == null ? null : LocalDate.parse(value.substring(0, 10));
    }

    private static LocalDate earliest(LocalDate a, LocalDate b)
    {
        if (a == null || b == null)
        {
            return a == null ? b : a;
        }

        return a.isBefore(b) ? a : b;
    }
}
