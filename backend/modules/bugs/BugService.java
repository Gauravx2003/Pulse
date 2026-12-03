package com.pulse.modules.bugs;

import com.pulse.calc.core.CalcService;
import com.pulse.calc.work.BugStats;
import com.pulse.calc.work.EffortFormulas;
import com.pulse.calc.work.WorkloadFormulas;
import com.pulse.modules.work.PersonRepository;
import com.pulse.platform.audit.AuditService;
import com.pulse.platform.db.SqlExecutor;
import com.pulse.platform.http.ApiException;
import com.pulse.platform.module.ModuleContext;
import com.pulse.platform.policy.PolicyService;
import io.vertx.core.Future;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Tuple;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Bugs &amp; support (task 12.1, change bugs-support-live-redesign, spec work/bugs-support): the Person and Team
 * views and the actions on them. Bugs are counted by assignee and fixer, never by who wrote the code. Anyone picks
 * up an open bug nobody is assigned to (it becomes a self-picked fix); the person a bug is assigned to marks it
 * resolved. Anyone takes a queue ticket and resolves it with hours and a note. A resolved self-picked bug
 * (1.5 points) or ticket (1 point, rule {@code pts}) becomes an extra-mile item awaiting a manager's
 * confirmation (task 11.2). The figures come from {@code work.bugStats}, {@code work.bugHistory} and
 * {@code work.supportTickets}, so ticket hours match Effort and Team utilization.
 */
public final class BugService
{

    /** No longer raised: kept so past audit entries still name a known event. */
    public static final String DISPUTE_RAISED = "bugs.dispute.raised";

    /** No longer raised: kept so past audit entries still name a known event. */
    public static final String FIX_TAKEN = "bugs.fix.taken";

    public static final String FIX_PICKED_UP = "bugs.fix.picked_up";

    public static final String FIX_RESOLVED = "bugs.fix.resolved";

    public static final String TICKET_TAKEN = "support.ticket.taken";

    public static final String TICKET_RESOLVED = "support.ticket.resolved";

    public static final List<String> AUDIT_EVENTS = List.of(DISPUTE_RAISED, FIX_TAKEN, FIX_PICKED_UP, FIX_RESOLVED,
            TICKET_TAKEN, TICKET_RESOLVED);

    private static final String RESOLVED = "Resolved";

    private static final String IN_PROGRESS = "In Progress";

    private static final String PRODUCTION = "Production";

    private static final String SELF_PICKED = "Self-picked from queue";

    private static final Pattern SELF_PICKED_HOW = Pattern.compile("Self-picked");

    private final ModuleContext ctx;

    private final PolicyService policy;

    private final CalcService calc;

    BugService(ModuleContext ctx)
    {
        this.ctx = ctx;

        this.policy = ctx.policy();

        this.calc = ctx.calc();
    }

    // ------------------------------------------------------------------ views

    /**
     * The Person tab: {@code {person, period, stats, history, open, resolved, tickets, toPickUp, queue}}. {@code open}
     * are the open bugs assigned to the person, {@code resolved} the bugs they fixed in the period or this quarter so
     * far, whichever reaches further (with {@code reopenCount}; {@code quarterFrom} is the quarter's first day, so the
     * page can show either) and {@code tickets} the tickets they took ({@code work.supportTickets});
     * for the signed-in person, {@code toPickUp} (open bugs nobody is assigned to) and {@code queue} (unassigned
     * tickets) too, otherwise null.
     */
    Future<JsonObject> person(JsonObject user, String personId, String periodKey)
    {
        UUID id = UUID.fromString(personId);

        boolean self = personId.equals(user.getString("personId"));

        return policy.requireVisible(user, personId, PolicyService.DOMAIN_PERSON).compose(scope ->
        {
            BugRepository repo = new BugRepository(ctx.sql());

            Future<JsonObject> period = period(periodKey);

            Future<JsonArray> open = repo.openAssignedTo(scope, id);

            Future<Object> tickets = calc.get(WorkloadFormulas.SUPPORT_TICKETS, new JsonObject().put("person", personId));

            Future<JsonArray> pick = self ? repo.unassignedOpen() : Future.succeededFuture(null);

            Future<JsonArray> queue = self ? repo.ticketQueue() : Future.succeededFuture(null);

            Future<JsonObject> identity = new PersonRepository(ctx.sql()).identity(scope, id);

            return Future.all(List.of(period, open, tickets, pick, queue, identity)).compose(all ->
            {
                String key = period.result().getString("key");

                Future<Object> stats = calc.get(WorkloadFormulas.BUG_STATS, new JsonObject().put("person", personId).put("period", key));

                Future<Object> history = calc.get(WorkloadFormulas.BUG_HISTORY, new JsonObject().put("people", personId).put("period", key));

                LocalDate from = LocalDate.parse(period.result().getString("from"));

                LocalDate to = LocalDate.parse(period.result().getString("to"));

                LocalDate quarterFrom = quarterStart(today());

                Future<JsonArray> resolved = repo.resolvedBy(scope, id, from.isBefore(quarterFrom) ? from : quarterFrom,
                        to.isAfter(today()) ? to : today());

                return Future.all(stats, history, resolved).map(done -> new JsonObject()
                        .put("person", identity.result())
                        .put("period", period.result())
                        .put("history", history.result())
                        .put("stats", stats.result())
                        .put("open", open.result())
                        .put("resolved", resolved.result())
                        .put("quarterFrom", quarterFrom.toString())
                        .put("tickets", BugStats.withTiles((JsonArray) tickets.result(), from, to))
                        .put("toPickUp", pick.result())
                        .put("queue", queue.result()));
            });
        });
    }

    /**
     * The Team tab for the people the manager sees: {@code {period, team, history, kpis, people, unassigned,
     * queue}}.
     * <ul>
     *   <li>{@code kpis}: {@code openBugs} (assigned to the team or to nobody), of them {@code unassigned} and
     *       {@code inProduction}; {@code selfPicked} fixes this quarter; {@code supportTickets} and
     *       {@code supportHours} of the period; {@code supportActive} and {@code supportWaiting} (open tickets of the
     *       team today, apart from those waiting on the customer, and those); {@code supportResolved} in the period;
     *       {@code queue} (unassigned open tickets).</li>
     *   <li>{@code people}: {@code {id, name, stats}} with each person's {@code work.bugStats}, most open bugs
     *       first.</li>
     *   <li>{@code unassigned}: open bugs nobody is assigned to; {@code queue}: unassigned open tickets.</li>
     * </ul>
     */
    Future<JsonObject> team(JsonObject user, String periodKey)
    {
        return policy.scope(user, PolicyService.DOMAIN_PERSON).compose(scope ->
        {
            BugRepository repo = new BugRepository(ctx.sql());

            Future<JsonArray> visible = repo.teamMembers(scope, userId(user));

            Future<JsonObject> period = period(periodKey);

            Future<JsonArray> queue = repo.ticketQueue();

            Future<JsonArray> unassigned = repo.unassignedOpen();

            return Future.all(List.of(visible, period, queue, unassigned)).compose(loaded ->
            {
                List<JsonObject> members = new ArrayList<>();

                visible.result().forEach(row -> members.add((JsonObject) row));

                UUID[] ids = members.stream().map(m -> UUID.fromString(m.getString("id"))).toArray(UUID[]::new);

                String key = period.result().getString("key");

                List<Future<Object>> stats = new ArrayList<>();

                List<Future<Object>> memberTickets = new ArrayList<>();

                for (JsonObject member : members)
                {
                    stats.add(calc.get(WorkloadFormulas.BUG_STATS, new JsonObject().put("person", member.getString("id")).put("period", key)));

                    memberTickets.add(calc.get(WorkloadFormulas.SUPPORT_TICKETS, new JsonObject().put("person", member.getString("id"))));
                }

                Future<JsonArray> assigned = repo.openAssignedToAny(scope, ids);

                Future<Object> history = members.isEmpty() ? Future.succeededFuture(new JsonArray())
                        : calc.get(WorkloadFormulas.BUG_HISTORY, new JsonObject()
                                .put("people", String.join(",", members.stream().map(m -> m.getString("id")).toList()))
                                .put("period", key));

                Future<JsonObject> teamName = ctx.sql().queryOne("SELECT string_agg(DISTINCT department, ', ') AS team FROM people WHERE id = ANY($1)",
                        Tuple.of(ids));

                List<Future<?>> everything = new ArrayList<>(stats);

                everything.addAll(memberTickets);

                everything.add(assigned);

                everything.add(history);

                everything.add(teamName);

                return Future.all(everything).map(done ->
                {
                    JsonArray rows = new JsonArray();

                    int selfPicked = 0;

                    int tickets = 0;

                    int active = 0;

                    int waiting = 0;

                    int ticketsResolved = 0;

                    double hours = 0;

                    for (int i = 0; i < members.size(); i++)
                    {
                        JsonObject s = (JsonObject) stats.get(i).result();

                        selfPicked += s.getInteger("selfPicked", 0);

                        tickets += s.getInteger("supM", 0);

                        active += s.getInteger("supActive", 0);

                        waiting += s.getInteger("supWaiting", 0);

                        ticketsResolved += s.getInteger("supResolvedP", 0);

                        hours += s.getDouble("supH", 0.0);

                        rows.add(new JsonObject()
                                .put("id", members.get(i).getString("id"))
                                .put("name", members.get(i).getString("name"))
                                .put("stats", s));
                    }

                    JsonArray open = assigned.result().copy().addAll(unassigned.result());

                    // the tickets behind the Support tiles, with their person (those that count in no tile left out)
                    JsonArray behind = new JsonArray();

                    LocalDate from = LocalDate.parse(period.result().getString("from"));

                    LocalDate to = LocalDate.parse(period.result().getString("to"));

                    for (int i = 0; i < members.size(); i++)
                    {
                        String id = members.get(i).getString("id");

                        for (Object item : BugStats.withTiles((JsonArray) memberTickets.get(i).result(), from, to))
                        {
                            JsonObject ticket = (JsonObject) item;

                            if (id.equals(ticket.getValue("personId")) && ticket.getJsonObject("tiles").stream().anyMatch(e -> Boolean.TRUE.equals(e.getValue())))
                            {
                                behind.add(ticket.put("person", members.get(i).getString("name")));
                            }
                        }
                    }

                    long inProduction = open.stream().filter(b -> PRODUCTION.equals(((JsonObject) b).getString("environment"))).count();

                    List<Object> sorted = new ArrayList<>(rows.getList());

                    sorted.sort((a, b) -> Integer.compare(openOf(b), openOf(a)));

                    return new JsonObject()
                            .put("period", period.result())
                            .put("team", teamName.result() == null ? null : teamName.result().getString("team"))
                            .put("history", history.result())
                            .put("kpis", new JsonObject()
                                    .put("openBugs", open.size())
                                    .put("unassigned", unassigned.result().size())
                                    .put("inProduction", inProduction)
                                    .put("selfPicked", selfPicked)
                                    .put("supportTickets", tickets)
                                    .put("supportHours", hours)
                                    .put("supportActive", active)
                                    .put("supportWaiting", waiting)
                                    .put("supportResolved", ticketsResolved)
                                    .put("queue", queue.result().size()))
                            .put("people", new JsonArray(sorted))
                            .put("unassigned", unassigned.result())
                            .put("tickets", behind)
                            .put("queue", queue.result());
                });
            });
        });
    }

    // ------------------------------------------------------------------ fixing bugs

    /**
     * "Pick up": the signed-in person takes an open bug nobody is assigned to, in Pulse or in the tool; it is a
     * self-picked fix. An unassigned bug is nobody's data, so no visibility check applies. A bug someone has, or
     * one already resolved, is refused with 409 and nothing changes.
     */
    Future<JsonObject> pickUp(JsonObject user, String key)
    {
        UUID me = personOf(user);

        if (me == null)
        {
            return Future.failedFuture(ApiException.unprocessable("no_person", "Only people with work records pick up bugs."));
        }

        return ctx.sql().inTransaction(tx ->
        {
            BugRepository repo = new BugRepository(tx);

            return repo.lockByKey(key).compose(bug ->
            {
                if (bug == null)
                {
                    return Future.failedFuture(notFound());
                }

                if (RESOLVED.equals(bug.getString("status")))
                {
                    return Future.failedFuture(ApiException.conflict("already_resolved", key + " is already resolved."));
                }

                if (bug.getBoolean("assigned", false))
                {
                    return Future.failedFuture(ApiException.conflict("already_assigned",
                            key + " is already assigned; only an unassigned bug can be picked up."));
                }

                return work(tx, user, bug, me, true, IN_PROGRESS, FIX_PICKED_UP);
            });
        }).onSuccess(bug -> changed(WorkloadFormulas.BUGS));
    }

    /**
     * "Mark resolved" by the person the bug is assigned to. A self-picked bug adds a Proactive fix item awaiting
     * confirmation; {@code hours} is the time it took, if given.
     */
    Future<JsonObject> resolve(JsonObject user, String key, Double hours)
    {
        UUID me = personOf(user);

        return policy.scope(user, PolicyService.DOMAIN_PERSON).compose(scope -> ctx.sql().inTransaction(tx ->
        {
            BugRepository repo = new BugRepository(tx);

            return repo.byKey(scope, key).compose(visible -> visible == null ? Future.succeededFuture(null) : repo.lockByKey(key))
                    .compose(bug ->
                    {
                        if (bug == null)
                        {
                            return Future.failedFuture(notFound());
                        }

                        if (RESOLVED.equals(bug.getString("status")))
                        {
                            return Future.failedFuture(ApiException.unprocessable("already_resolved", key + " is already resolved."));
                        }

                        if (me == null || !me.toString().equals(bug.getString("assigneeId")))
                        {
                            return Future.failedFuture(ApiException.unprocessable("not_assigned_to_you",
                                    "Only the person " + key + " is assigned to can mark it resolved."));
                        }

                        boolean selfPicked = bug.getBoolean("proactive", false);

                        return work(tx, user, bug, me, selfPicked, RESOLVED, FIX_RESOLVED)
                                .compose(saved -> !selfPicked ? Future.succeededFuture(saved) : repo.addPendingItem(new JsonObject()
                                                .put("detectionKey", "proactivefix:" + key + ":" + me)
                                                .put("personId", me.toString())
                                                .put("kind", "proactivefix")
                                                .put("ref", key)
                                                .put("title", bug.getString("title"))
                                                .put("requestedBy", "Self-picked from the bug pool")
                                                .put("detectionNote", "Jira: picked up from the unassigned bugs, resolved " + today())
                                                .put("evidenceSource", "Jira")
                                                .put("occurredOn", today().toString())
                                                .put("hours", hours == null ? 0 : hours)
                                                .put("values", new JsonArray().add("Problem Solving").add("Collaboration")))
                                        .map(added -> saved.put("pendingItem", added)));
                    });
        })).onSuccess(bug -> changed(WorkloadFormulas.BUGS, EffortFormulas.EXTRA_ITEMS));
    }

    // ------------------------------------------------------------------ support tickets

    /**
     * Takes a ticket from the queue: open and nobody has it, in Pulse or in the tool.
     */
    Future<JsonObject> takeTicket(JsonObject user, String key)
    {
        UUID me = personOf(user);

        return ctx.sql().inTransaction(tx ->
        {
            BugRepository repo = new BugRepository(tx);

            return repo.lockTicket(key).compose(ticket ->
            {
                if (ticket == null)
                {
                    return Future.failedFuture(ApiException.notFound("not_found", "Ticket not found."));
                }

                if (me == null)
                {
                    return Future.failedFuture(ApiException.unprocessable("no_person", "Only people with work records take tickets."));
                }

                if (ticket.getBoolean("assigned", false) || !"Open".equals(ticket.getString("status")))
                {
                    return Future.failedFuture(ApiException.unprocessable("ticket_taken", key + " is no longer in the queue."));
                }

                UUID id = UUID.fromString(ticket.getString("id"));

                return repo.saveTicket(id, me, SELF_PICKED, "Open", null, null, null, userId(user))
                        .compose(v -> audit(tx, user, TICKET_TAKEN, "support_ticket", id, new JsonObject().put("key", key)))
                        .compose(v -> repo.lockTicket(key));
            });
        }).onSuccess(ticket -> changed(WorkloadFormulas.BUGS));
    }

    /**
     * Resolves the signed-in person's open ticket with the hours spent and a resolution note; adds a
     * support item awaiting confirmation.
     */
    Future<JsonObject> resolveTicket(JsonObject user, String key, double hours, String note)
    {
        UUID me = personOf(user);

        String text = note == null ? "" : note.strip();

        if (text.isEmpty())
        {
            return Future.failedFuture(ApiException.badRequest("invalid_field", "Add a resolution note.").field("note"));
        }

        if (!(hours > 0))
        {
            return Future.failedFuture(ApiException.badRequest("invalid_field", "Enter the hours spent.").field("hours"));
        }

        return ctx.sql().inTransaction(tx ->
        {
            BugRepository repo = new BugRepository(tx);

            return repo.lockTicket(key).compose(ticket ->
            {
                if (ticket == null || me == null || !me.toString().equals(ticket.getString("personId")))
                {
                    return Future.failedFuture(ApiException.notFound("not_found", "Ticket not found."));
                }

                if (!"Open".equals(ticket.getString("status")))
                {
                    return Future.failedFuture(ApiException.unprocessable("already_resolved", key + " is already resolved."));
                }

                UUID id = UUID.fromString(ticket.getString("id"));

                String how = ticket.getString("howTaken") == null ? SELF_PICKED : ticket.getString("howTaken");

                boolean selfPicked = SELF_PICKED_HOW.matcher(how).find();

                JsonArray values = selfPicked ? new JsonArray().add("Outcome Ownership").add("Collaboration")
                        : new JsonArray().add("Collaboration");

                return repo.saveTicket(id, me, how, RESOLVED, BigDecimal.valueOf(hours), text, today(), userId(user))
                        .compose(v -> repo.addPendingItem(new JsonObject()
                                .put("detectionKey", "support:" + key + ":" + me)
                                .put("personId", me.toString())
                                .put("kind", "support")
                                .put("ref", key)
                                .put("title", ticket.getString("title") + (ticket.getString("customer") == null ? ""
                                        : " (" + ticket.getString("customer") + ")"))
                                .put("requestedBy", selfPicked ? "Self-picked from support queue" : requester(how))
                                .put("detectionNote", "Support desk: " + how + ", resolved in Pulse " + today())
                                .put("evidenceSource", "Support desk")
                                .put("occurredOn", today().toString())
                                .put("hours", hours)
                                .put("values", values)))
                        .compose(added -> audit(tx, user, TICKET_RESOLVED, "support_ticket", id, new JsonObject()
                                        .put("key", key).put("hours", hours))
                                .compose(v -> repo.lockTicket(key))
                                .map(saved -> saved.put("pendingItem", added)));
            });
        }).onSuccess(ticket -> changed(WorkloadFormulas.BUGS, EffortFormulas.EXTRA_ITEMS));
    }

    // ------------------------------------------------------------------ helpers

    private Future<JsonObject> work(SqlExecutor tx, JsonObject user, JsonObject bug, UUID me, boolean proactive, String status,
                                    String event)
    {
        UUID id = UUID.fromString(bug.getString("id"));

        BugRepository repo = new BugRepository(tx);

        return repo.saveWork(id, me, proactive, status, RESOLVED.equals(status) ? today() : null, userId(user))
                .compose(v -> audit(tx, user, event, "bug", id, new JsonObject().put("key", bug.getString("key"))))
                .compose(v -> repo.lockByKey(bug.getString("key")));
    }

    private static Future<Void> audit(SqlExecutor tx, JsonObject user, String event, String type, UUID id, JsonObject details)
    {
        return AuditService.record(tx, AuditService.entry(user, event, type, id.toString(), details));
    }

    private Future<JsonObject> period(String key)
    {
        String chosen = key == null || key.isBlank() ? "m:" + YearMonth.from(today()) : key;

        return calc.get("core.period", new JsonObject().put("period", chosen))
                .map(period -> (JsonObject) period)
                .recover(error -> error instanceof IllegalArgumentException
                        ? Future.failedFuture(ApiException.badRequest("invalid_parameter", "Unknown period.").field("period"))
                        : Future.failedFuture(error));
    }

    /** The first day of the quarter {@code day} is in (the quarter the Bugs resolved KPI counts, {@code BugStats}). */
    private static LocalDate quarterStart(LocalDate day)
    {
        return LocalDate.of(day.getYear(), (day.getMonthValue() - 1) / 3 * 3 + 1, 1);
    }

    private LocalDate today()
    {
        return calc.clock().today();
    }

    /**
     * Drops the cached bug stats (and extra-mile results) here and on every other instance.
     */
    private void changed(String... topics)
    {
        calc.invalidate(topics);

        CalcService.publish(ctx.vertx(), topics);
    }

    /** Who asked for a ticket, from its how taken: "Assigned by X" or "Requested by X" give X; plain "Assigned" itself. */
    private static String requester(String how)
    {
        return how.replaceFirst("^(Assigned|Requested) by ", "");
    }

    private static int openOf(Object row)
    {
        return ((JsonObject) row).getJsonObject("stats").getInteger("open", 0);
    }

    private static UUID personOf(JsonObject user)
    {
        return user.getString("personId") == null ? null : UUID.fromString(user.getString("personId"));
    }

    private static UUID userId(JsonObject user)
    {
        return UUID.fromString(user.getString("id"));
    }

    private static ApiException notFound()
    {
        return ApiException.notFound("not_found", "Bug not found.");
    }
}
