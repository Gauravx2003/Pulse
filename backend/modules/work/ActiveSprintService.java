package com.pulse.modules.work;

import com.pulse.calc.core.CalcService;
import com.pulse.platform.audit.AuditService;
import com.pulse.platform.http.ApiException;
import com.pulse.platform.module.ModuleContext;
import io.vertx.core.Future;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.time.temporal.TemporalAdjusters;
import java.util.List;
import java.util.UUID;

/**
 * The active sprint set in Pulse (change jira-future-sprints, "Active sprint override", work migration V301). Teams
 * that never start a sprint in Jira nor give it dates agree which one runs; an Admin or Manager marks it active here
 * with its window. The window is written into the sprint's dates ({@code starts_on}, {@code work_ends_on} = the end,
 * {@code ends_on} = the Sunday on or after it) and kept in {@code manual_start_date} and {@code manual_end_date}; the
 * Jira connector leaves those dates alone while Jira has none, and the period calendar reads the sprint as Jira's
 * state {@code active}, so every live view (Sprint forecast, live utilization, the daily heatmap, the Stale, Not
 * started and Overdue signals) treats it as a started sprint.
 *
 * <p>Setting a sprint active clears the flag of the one set before. That sprint keeps the part of its window before the
 * new start as its history; a window that starts on or after the new start was never worked, so its dates go back to
 * none. Clearing the override does the same with today: the sprint's window ends yesterday. Only dates Pulse wrote are ever changed: a sprint whose
 * dates came from Jira keeps them. Every change is audited and recalculates every figure at once.
 */
public final class ActiveSprintService
{
    public static final String SET = "sprint.active_set";

    public static final String CLEARED = "sprint.active_cleared";

    public static final List<String> AUDIT_EVENTS = List.of(SET, CLEARED);

    /** A sprint set in Pulse is at most this many calendar days long (six weeks). */
    public static final int MAX_DAYS = 42;

    /** The default window: ten working days, as a two-week sprint. */
    public static final int DEFAULT_WORK_DAYS = 10;

    private final ModuleContext ctx;

    ActiveSprintService(ModuleContext ctx)
    {
        this.ctx = ctx;
    }

    /**
     * {@code {sprints, active, override, defaults}}: the synced sprints newest first ({@code key, name, number, state,
     * startsOn, endsOn, manual, manualStartsOn, manualEndsOn, updatedBy, updatedAt}), the key of the sprint the calendar
     * reads as active today (null for none), the sprint set active in Pulse (null for none), and the default window,
     * {@code {startsOn, endsOn}}: from today (the next Monday on a weekend), ten working days.
     */
    Future<JsonObject> list()
    {
        Future<JsonArray> rows = new SprintRepository(ctx.sql()).all();

        Future<Object> periods = ctx.calc().get("core.periods", new JsonObject());

        return Future.all(rows, periods).map(all ->
        {
            JsonObject override = null;

            for (Object o : rows.result())
            {
                JsonObject row = (JsonObject) o;

                if (row.getBoolean("manual", false))
                {
                    override = row;
                }
            }

            Object active = ((JsonObject) periods.result()).getValue("activeSprint");

            LocalDate start = defaultStart(ctx.calc().clock().today());

            return new JsonObject()
                    .put("sprints", rows.result())
                    .put("active", active instanceof String s ? s : null)
                    .put("override", override)
                    .put("defaults", new JsonObject()
                            .put("startsOn", start.toString())
                            .put("endsOn", workDayEnd(start, DEFAULT_WORK_DAYS).toString()));
        });
    }

    /**
     * Marks the sprint {@code key} (as {@code J147}) active from {@code startsOn} to {@code endsOn}, its last working
     * day, and clears the one set before. 404 for an unknown sprint, 422 for a window that ends before it starts or is
     * longer than six weeks. Answers {@link #list()}.
     */
    Future<JsonObject> set(JsonObject user, String key, JsonObject body)
    {
        LocalDate start;

        LocalDate end;

        try
        {
            start = LocalDate.parse(body.getString("startsOn"));

            end = LocalDate.parse(body.getString("endsOn"));
        }
        catch (DateTimeParseException | NullPointerException e)
        {
            return Future.failedFuture(ApiException.badRequest("invalid_parameter", "Enter a start and an end date.").field("startsOn"));
        }

        if (end.isBefore(start))
        {
            return Future.failedFuture(ApiException.unprocessable("invalid_field", "The end date is before the start date.").field("endsOn"));
        }

        if (ChronoUnit.DAYS.between(start, end) + 1 > MAX_DAYS)
        {
            return Future.failedFuture(ApiException.unprocessable("invalid_field", "A sprint is at most six weeks long.").field("endsOn"));
        }

        UUID actor = UUID.fromString(user.getString("id"));

        return ctx.sql().inTransaction(tx ->
                {
                    SprintRepository sprints = new SprintRepository(tx);

                    return sprints.lock(key)
                            .compose(found -> found == null
                                    ? Future.failedFuture(ApiException.notFound("not_found", "No sprint " + key + "."))
                                    : sprints.release(actor, start, key))
                            .compose(done -> sprints.activate(key, start, end, actor))
                            .compose(done -> AuditService.record(tx, AuditService.entry(user, SET, "sprint", key, new JsonObject()
                                    .put("startsOn", start.toString()).put("endsOn", end.toString()))));
                })
                .compose(done -> recalculate());
    }

    /** Clears the active sprint set in Pulse, if any; answers {@link #list()}. */
    Future<JsonObject> clear(JsonObject user)
    {
        UUID actor = UUID.fromString(user.getString("id"));

        LocalDate today = ctx.calc().clock().today();

        return ctx.sql().inTransaction(tx ->
                {
                    SprintRepository sprints = new SprintRepository(tx);

                    return sprints.lockManual().compose(found -> found == null ? Future.succeededFuture()
                            : sprints.release(actor, today, null).compose(done -> AuditService.record(tx,
                                    AuditService.entry(user, CLEARED, "sprint", found.getString("key"), new JsonObject()))));
                })
                .compose(done -> recalculate());
    }

    private Future<JsonObject> recalculate()
    {
        // the calendar and every figure that read it: the active sprint, its forecast, utilization and signals, here at
        // once (so the answer reads the new calendar) and on every other instance
        ctx.calc().invalidate(CalcService.ALL);

        CalcService.publish(ctx.vertx(), CalcService.ALL);

        return list();
    }

    /** Today, or the next Monday on a weekend. */
    static LocalDate defaultStart(LocalDate today)
    {
        return switch (today.getDayOfWeek())
        {
            case SATURDAY, SUNDAY -> today.with(TemporalAdjusters.next(DayOfWeek.MONDAY));
            default -> today;
        };
    }

    /** The {@code days}-th weekday from {@code start}, counting it. */
    static LocalDate workDayEnd(LocalDate start, int days)
    {
        LocalDate day = start;

        int counted = 0;

        while (true)
        {
            if (day.getDayOfWeek() != DayOfWeek.SATURDAY && day.getDayOfWeek() != DayOfWeek.SUNDAY && ++counted == days)
            {
                return day;
            }

            day = day.plusDays(1);
        }
    }
}
