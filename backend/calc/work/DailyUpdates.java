package com.pulse.calc.work;

import com.pulse.calc.core.PulseClock;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;

import java.time.Instant;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Discipline rule a, Daily update compliance, derived from the Jira history (reference 30-culture-values, rule a):
 * the working days of the window on which the person had an active ticket, and whether they made a meaningful update
 * that day. Pure: {@link DisciplineFormulas} loads the rows.
 *
 * <ul>
 *   <li><b>Window.</b> The {@link #WINDOW_DAYS} days before today; today is left out while it is still going on.</li>
 *   <li><b>Working day.</b> The person's calendar: no weekend, company holiday, leave, customer-visit day or day before
 *       joining ({@code WorkloadFormulas.days}).</li>
 *   <li><b>Active ticket.</b> An issue assigned to the person that was In Progress (a {@link PhaseDwell#DEV} stint) at
 *       some point of the day. Review, QA and Waiting wait on someone else, as for Stale. An issue with no status history
 *       that is In Progress now counts from its start date.</li>
 *   <li><b>Meaningful update.</b> A counted event ({@link WorkloadFormulas#COUNTED_ACTIVITY}: status transition,
 *       comment, worklog, linked commit or pull request) by the person on one of their issues, never a bot's, in the
 *       company time zone. Field edits such as re-planning dates are not updates.</li>
 * </ul>
 */
public final class DailyUpdates
{
    /** The window of rule a: four weeks, as the Discipline panel's "Daily updates · last 4 weeks". */
    public static final int WINDOW_DAYS = 28;

    private DailyUpdates()
    {
    }

    /** The first day of the window ending yesterday. */
    public static LocalDate from(LocalDate today)
    {
        return today.minusDays(WINDOW_DAYS);
    }

    /**
     * The days of rule a, oldest first.
     *
     * @param issues     the person's issues: {@code {status, startedOn, stints}}, {@code stints} from
     *                   {@link PhaseDwell#stints} (empty without status history)
     * @param updateDays the days (company time zone) of the person's counted events on their issues
     * @param working    the person's working days
     * @param now        the current instant: an open stint runs to it
     * @return {@code [["2026-09-01", true], ...]}: each working day of the window with an active ticket, and whether
     *         the person updated that day
     */
    public static JsonArray days(List<JsonObject> issues, Set<LocalDate> updateDays, Predicate<LocalDate> working,
                                 LocalDate today, Instant now)
    {
        LocalDate from = from(today);

        LocalDate to = today.minusDays(1);

        Set<LocalDate> active = new HashSet<>();

        for (JsonObject issue : issues)
        {
            JsonArray stints = issue.getJsonArray("stints", new JsonArray());

            if (stints.isEmpty())
            {
                // no status history: an issue In Progress now has been active since it started
                String started = issue.getString("startedOn");

                if ("In Progress".equals(issue.getString("status")) && started != null)
                {
                    addDays(active, LocalDate.parse(started.substring(0, 10)), today, from, to);
                }

                continue;
            }

            for (Object o : stints)
            {
                JsonObject stint = (JsonObject) o;

                if (!PhaseDwell.DEV.equals(stint.getString("phase")))
                {
                    continue;
                }

                Instant starts = WorkIntervals.instant(stint.getValue("startsAt"));

                Instant ends = stint.getValue("endsAt") == null ? now : WorkIntervals.instant(stint.getValue("endsAt"));

                if (starts == null || ends == null || ends.isBefore(starts))
                {
                    continue;
                }

                addDays(active, day(starts), day(ends), from, to);
            }
        }

        JsonArray out = new JsonArray();

        for (LocalDate d = from; !d.isAfter(to); d = d.plusDays(1))
        {
            if (active.contains(d) && working.test(d))
            {
                out.add(new JsonArray().add(d.toString()).add(updateDays.contains(d)));
            }
        }

        return out;
    }

    /** The day of an instant in the company time zone. */
    public static LocalDate day(Instant instant)
    {
        return instant.atZone(PulseClock.ZONE).toLocalDate();
    }

    private static void addDays(Set<LocalDate> into, LocalDate first, LocalDate last, LocalDate from, LocalDate to)
    {
        LocalDate start = first.isBefore(from) ? from : first;

        LocalDate end = last.isAfter(to) ? to : last;

        for (LocalDate d = start; !d.isAfter(end); d = d.plusDays(1))
        {
            into.add(d);
        }
    }
}
