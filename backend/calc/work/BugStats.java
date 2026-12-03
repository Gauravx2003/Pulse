package com.pulse.calc.work;

import com.pulse.calc.core.ResultGuard;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;

import java.time.LocalDate;
import java.util.List;
import java.util.Set;

/**
 * Bugs and support of one person (change bugs-support-live-redesign, design.md decision 6), counted by
 * assignee and fixer, never by who wrote the code: the open bugs assigned to them, the bugs they fixed this
 * quarter (how many reached production, were reopened or were self-picked), and their support tickets with
 * hours and CSAT.
 *
 * <p>A bug is {@code {key, status, severity, environment, assigneeId, fixedById, fixed, selfPicked,
 * reopenCount, reportedOn, resolvedOn}}; a ticket is {@code {key, personId, status, openedOn, resolvedOn, hours, csat,
 * waiting}}
 * as {@code work.supportTickets} gives it (hours already fall back to the work intervals).
 *
 * <p>No bug is counted twice: an open bug counts for its current assignee only, and a fixed bug for its
 * fixer only. A bug closed without a fix (Aborted, Duplicate, ...) has no fixer and counts for nobody.
 */
public final class BugStats
{

    private BugStats()
    {
    }

    /**
     * {@code {open, high, resolved, prod, reopened, selfPicked, fixedQ, fixedNoReopen, sup, supM, supH, csat,
     * supResolved, supResolvedQ, supActive, supWaiting, supResolvedP}}:
     * <ul>
     *   <li>{@code open}, {@code high}: open bugs assigned to the person, and the High ones;</li>
     *   <li>{@code resolved}: bugs fixed by the person, resolved since {@code quarterStart}; {@code prod},
     *       {@code reopened} and {@code selfPicked} count among them;</li>
     *   <li>{@code fixedQ} / {@code fixedNoReopen}: the same quarter's fixes, and those never reopened (culture);</li>
     *   <li>{@code sup}: all the person's tickets; {@code supM} and {@code supH}: those opened in the period
     *       and their hours; {@code csat}: the average of rated tickets (null when none);
     *       {@code supResolved}: tickets resolved, any date; {@code supResolvedQ}: those resolved since
     *       {@code quarterStart}, or opened since then when no resolved date is known (culture "Support tickets
     *       resolved");</li>
     *   <li>{@code supActive} / {@code supWaiting}: the person's open tickets today, apart from those waiting on the
     *       customer ({@code waiting}) and those; {@code supResolvedP}: tickets resolved in the period (by their opened
     *       date when no resolved date is known).</li>
     * </ul>
     */
    public static JsonObject of(String personId, List<JsonObject> bugs, List<JsonObject> tickets, LocalDate quarterStart,
                                LocalDate periodFrom, LocalDate periodTo)
    {
        int open = 0;

        int high = 0;

        int resolved = 0;

        int production = 0;

        int reopened = 0;

        int selfPicked = 0;

        for (JsonObject bug : bugs)
        {
            if (!isResolved(bug) && personId.equals(bug.getString("assigneeId")))
            {
                open++;

                high += isHigh(bug) ? 1 : 0;
            }

            LocalDate on = day(bug.getString("resolvedOn"));

            if (fixedBy(bug, personId) && on != null && !on.isBefore(quarterStart))
            {
                resolved++;

                production += isProduction(bug) ? 1 : 0;

                reopened += isReopened(bug) ? 1 : 0;

                selfPicked += bug.getBoolean("selfPicked", false) ? 1 : 0;
            }
        }

        int support = 0;

        int inPeriod = 0;

        int supportResolved = 0;

        int resolvedInQuarter = 0;

        int active = 0;

        int waiting = 0;

        int resolvedInPeriod = 0;

        double hours = 0;

        double csatSum = 0;

        int rated = 0;

        for (JsonObject ticket : tickets)
        {
            if (!personId.equals(ticket.getString("personId")))
            {
                continue;
            }

            support++;

            boolean closed = "Resolved".equals(ticket.getString("status"));

            supportResolved += closed ? 1 : 0;

            LocalDate closedOn = closedOn(ticket);

            resolvedInQuarter += closed && closedOn != null && !closedOn.isBefore(quarterStart) ? 1 : 0;

            JsonObject tile = tiles(ticket, periodFrom, periodTo);

            resolvedInPeriod += tile.getBoolean(TILE_RESOLVED) ? 1 : 0;

            waiting += tile.getBoolean(TILE_WAITING) ? 1 : 0;

            active += tile.getBoolean(TILE_ACTIVE) ? 1 : 0;

            if (tile.getBoolean(TILE_HOURS))
            {
                inPeriod++;

                hours += Workload.orZero(Workload.number(ticket, "hours"));
            }

            Double csat = Workload.number(ticket, "csat");

            if (csat != null && csat != 0)
            {
                csatSum += csat;

                rated++;
            }
        }

        return new JsonObject()
                .put("open", open)
                .put("high", high)
                .put("resolved", resolved)
                .put("prod", production)
                .put("reopened", reopened)
                .put("selfPicked", selfPicked)
                .put("fixedQ", resolved)
                .put("fixedNoReopen", resolved - reopened)
                .put("sup", support)
                .put("supM", inPeriod)
                .put("supH", hours)
                .put("csat", rated == 0 ? null : csatSum / rated)
                .put("supResolved", supportResolved)
                .put("supResolvedQ", resolvedInQuarter)
                .put("supActive", active)
                .put("supWaiting", waiting)
                .put("supResolvedP", resolvedInPeriod);
    }

    /**
     * One row of the Bugs &amp; support period table for these people: bugs that are theirs (the fixer's when
     * fixed, else the assignee's) created in the period, how many High and in Production; bugs they fixed,
     * resolved in the period, and how many self-picked; support tickets opened in the period and their hours, and
     * those resolved in the period ({@code ticketsResolved}, by their opened date when no resolved date is known).
     *
     * @return {@code {created, high, prod, resolved, selfPicked, tickets, ticketsResolved, hours}}
     */
    public static JsonObject periodRow(Set<String> people, List<JsonObject> bugs, List<JsonObject> tickets, LocalDate from, LocalDate to)
    {
        int created = 0;

        int high = 0;

        int prod = 0;

        int resolved = 0;

        int selfPicked = 0;

        int count = 0;

        int ticketsResolved = 0;

        double hours = 0;

        for (JsonObject bug : bugs)
        {
            String owner = isFixed(bug) ? bug.getString("fixedById") : bug.getString("assigneeId");

            if (owner != null && people.contains(owner) && within(day(bug.getString("reportedOn")), from, to))
            {
                created++;

                high += isHigh(bug) ? 1 : 0;

                prod += isProduction(bug) ? 1 : 0;
            }

            String fixer = bug.getString("fixedById");

            if (isFixed(bug) && fixer != null && people.contains(fixer) && within(day(bug.getString("resolvedOn")), from, to))
            {
                resolved++;

                selfPicked += bug.getBoolean("selfPicked", false) ? 1 : 0;
            }
        }

        for (JsonObject ticket : tickets)
        {
            if (!people.contains(ticket.getString("personId")))
            {
                continue;
            }

            if (within(day(ticket.getString("openedOn")), from, to))
            {
                count++;

                hours += Workload.orZero(Workload.number(ticket, "hours"));
            }

            String closedOn = ticket.getString("resolvedOn") != null ? ticket.getString("resolvedOn") : ticket.getString("openedOn");

            ticketsResolved += "Resolved".equals(ticket.getString("status")) && within(day(closedOn), from, to) ? 1 : 0;
        }

        return new JsonObject().put("created", created).put("high", high).put("prod", prod).put("resolved", resolved)
                .put("selfPicked", selfPicked).put("tickets", count).put("ticketsResolved", ticketsResolved).put("hours", hours);
    }

    private static boolean isResolved(JsonObject bug)
    {
        return "Resolved".equals(bug.getString("status"));
    }

    /** Resolved with a fix: a non-fix closure has no fixer and is never a resolved bug. */
    private static boolean isFixed(JsonObject bug)
    {
        return isResolved(bug) && bug.getBoolean("fixed", false);
    }

    private static boolean fixedBy(JsonObject bug, String personId)
    {
        return isFixed(bug) && personId.equals(bug.getString("fixedById"));
    }

    private static boolean isHigh(JsonObject bug)
    {
        return "High".equals(bug.getString("severity"));
    }

    private static boolean isProduction(JsonObject bug)
    {
        return "Production".equals(bug.getString("environment"));
    }

    private static boolean isReopened(JsonObject bug)
    {
        return bug.getValue("reopenCount") instanceof Number n && n.intValue() > 0;
    }

    /** {@link #tiles}: an open ticket not waiting on the customer ({@code supActive}). */
    public static final String TILE_ACTIVE = "active";

    /** {@link #tiles}: an open ticket waiting on the customer ({@code supWaiting}). */
    public static final String TILE_WAITING = "waiting";

    /** {@link #tiles}: a ticket resolved in the period ({@code supResolvedP}). */
    public static final String TILE_RESOLVED = "resolved";

    /** {@link #tiles}: a ticket opened in the period, whose hours make {@code supH} (and {@code supM}). */
    public static final String TILE_HOURS = "hours";

    /**
     * Which of the Support tiles a ticket counts in, the rules {@link #of} adds up: {@code {active, waiting, resolved,
     * hours}}. Active and waiting read the ticket today; resolved and hours the period.
     */
    public static JsonObject tiles(JsonObject ticket, LocalDate periodFrom, LocalDate periodTo)
    {
        boolean closed = "Resolved".equals(ticket.getString("status"));

        boolean onCustomer = !closed && ticket.getBoolean("waiting", false);

        return new JsonObject()
                .put(TILE_ACTIVE, !closed && !onCustomer)
                .put(TILE_WAITING, onCustomer)
                .put(TILE_RESOLVED, closed && within(closedOn(ticket), periodFrom, periodTo))
                .put(TILE_HOURS, within(day(ticket.getString("openedOn")), periodFrom, periodTo));
    }

    /**
     * Copies of the tickets with their {@link #tiles} as {@code tiles}. The tickets may come guarded from the calc
     * service (a missing value as a not-applicable marker, {@link ResultGuard}): the tiles read them unguarded, and the
     * copies keep them as they came.
     */
    public static JsonArray withTiles(JsonArray tickets, LocalDate periodFrom, LocalDate periodTo)
    {
        JsonArray out = new JsonArray();

        for (Object item : tickets == null ? new JsonArray() : tickets)
        {
            JsonObject ticket = ((JsonObject) item).copy();

            JsonObject plain = ResultGuard.unguard(ticket) instanceof JsonObject o ? o : new JsonObject();

            out.add(ticket.put("tiles", tiles(plain, periodFrom, periodTo)));
        }

        return out;
    }

    /** The day a resolved ticket closed; a seeded ticket has no resolved date and counts on the day it was opened. */
    private static LocalDate closedOn(JsonObject ticket)
    {
        return ticket.getString("resolvedOn") != null ? day(ticket.getString("resolvedOn")) : day(ticket.getString("openedOn"));
    }

    private static LocalDate day(String value)
    {
        return value == null ? null : LocalDate.parse(value.substring(0, 10));
    }

    private static boolean within(LocalDate day, LocalDate from, LocalDate to)
    {
        return day != null && !day.isBefore(from) && !day.isAfter(to);
    }
}
