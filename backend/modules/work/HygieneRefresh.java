package com.pulse.modules.work;

import com.pulse.calc.core.CalcService;
import com.pulse.calc.core.SnapshotStore;
import com.pulse.calc.work.JiraHygiene;
import com.pulse.platform.db.SqlExecutor;
import com.pulse.platform.live.ConnectionRepository;
import com.pulse.platform.module.ModuleContext;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The stored Jira hygiene pass (change jira-hygiene-and-slippage, task 3.2, design.md decisions 2 and 4; spec
 * work/jira-hygiene "Refresh"):
 * <ol>
 *   <li>read every Jira issue and its changelog, the linked people with their calendars, the holidays, the
 *       configured Start/End Time (Dev) fields and the rule set in force;</li>
 *   <li>detect with {@link JiraHygiene#detect} in {@code executeBlocking} (about 10k events);</li>
 *   <li>in one transaction: upsert {@code issue_slippage} and delete the summaries no longer detected; upsert
 *       {@code jira_violations} by occurrence key, keeping the review columns; delete the open rows no longer
 *       detected; set {@code detected = false} on the reviewed ones;</li>
 *   <li>publish {@link JiraHygiene#TOPIC} when anything changed.</li>
 * </ol>
 * Unchanged rows are not rewritten, so a run with no change writes nothing and publishes nothing. Safe to run
 * twice: a retried job run starts again from the reads.
 */
public final class HygieneRefresh
{
    private static final Logger log = LoggerFactory.getLogger(HygieneRefresh.class);

    /** Configured field ids in the Jira connection config (JiraConnector's field settings). */
    private static final String DEV_START_FIELD = "devStartField";

    private static final String DEV_END_FIELD = "devEndField";

    /** Track 3 working-day ports, read when installed (as WorkloadFormulas does). */
    private static final String LEAVE_DAYS = "people.leaveDays";

    private static final String VISIT_DAYS = "people.visitDays";

    private final Vertx vertx;

    private final SqlExecutor sql;

    private final CalcService calc;

    public HygieneRefresh(ModuleContext ctx)
    {
        this(ctx.vertx(), ctx.sql(), ctx.calc());
    }

    /**
     * @param calc gives the company clock and the leave and visit ports; null reads the system clock in the company
     *             time zone and no leave or visits
     */
    public HygieneRefresh(Vertx vertx, SqlExecutor sql, CalcService calc)
    {
        this.vertx = vertx;

        this.sql = sql;

        this.calc = calc;
    }

    /**
     * Runs one pass. Resolves to the counts {@code {issues, events, people, slippage, violations, written: {slippage,
     * violations}, removed: {slippage, violations}, hidden, unparsed, published}}: {@code slippage} and
     * {@code violations} are the detected totals, {@code written} the rows this run inserted or changed.
     */
    public Future<JsonObject> run()
    {
        HygieneRepository repo = new HygieneRepository(sql);

        LocalDate today = calc == null ? LocalDate.now(JiraHygiene.ZONE) : calc.clock().today();

        Instant now = calc == null ? Instant.now() : calc.clock().instant();

        Future<JsonArray> issues = repo.issues();

        Future<JsonArray> events = repo.events();

        Future<JsonArray> holidays = repo.holidays();

        Future<JsonObject> rules = SnapshotStore.currentRules(sql);

        Future<JsonObject> fields = new ConnectionRepository(sql).view(HygieneRepository.JIRA).map(HygieneRefresh::fields);

        Future<JsonObject> people = repo.people().compose(this::calendars);

        return Future.all(List.of(issues, events, holidays, rules, fields, people)).compose(read ->
        {
            JsonObject data = new JsonObject()
                    .put("issues", issues.result())
                    .put("events", events.result())
                    .put("people", people.result())
                    .put("holidays", holidays.result())
                    .put("fields", fields.result());

            JsonObject ruleSet = rules.result() == null ? new JsonObject()
                    : rules.result().getJsonObject("rules", new JsonObject());

            return vertx.executeBlocking(() -> JiraHygiene.detect(data, ruleSet, today, now), false)
                    .compose(detected -> store(detected))
                    .map(counts -> counts
                            .put("issues", issues.result().size())
                            .put("events", events.result().size())
                            .put("people", people.result().size()));
        });
    }

    // ------------------------------------------------------------------ store

    private Future<JsonObject> store(JsonObject detected)
    {
        JsonArray slippage = slippageRows(detected.getJsonArray("slippage", new JsonArray()));

        JsonArray violations = unique(detected.getJsonArray("violations", new JsonArray()));

        JsonArray unparsed = detected.getJsonArray("unparsed", new JsonArray());

        if (!unparsed.isEmpty())
        {
            log.warn("Jira hygiene: {} End/Start Time value(s) could not be parsed and were skipped, e.g. event {}",
                    unparsed.size(), unparsed.getValue(0));
        }

        UUID[] issueIds = new UUID[slippage.size()];

        for (int i = 0; i < slippage.size(); i++)
        {
            issueIds[i] = UUID.fromString(slippage.getJsonObject(i).getString("issueId"));
        }

        String[] keys = new String[violations.size()];

        for (int i = 0; i < violations.size(); i++)
        {
            keys[i] = violations.getJsonObject(i).getString("occurrenceKey");
        }

        return sql.inTransaction(tx ->
        {
            HygieneRepository repo = new HygieneRepository(tx);

            JsonObject counts = new JsonObject()
                    .put("slippage", slippage.size())
                    .put("violations", violations.size())
                    .put("unparsed", unparsed.size());

            JsonObject written = new JsonObject();

            JsonObject removed = new JsonObject();

            counts.put("written", written).put("removed", removed);

            return repo.upsertSlippage(slippage)
                    .compose(n ->
                    {
                        written.put("slippage", n);

                        return repo.deleteSlippageExcept(issueIds);
                    })
                    .compose(n ->
                    {
                        removed.put("slippage", n);

                        return repo.upsertViolations(violations);
                    })
                    .compose(n ->
                    {
                        written.put("violations", n);

                        return repo.deleteOpenExcept(keys);
                    })
                    .compose(n ->
                    {
                        removed.put("violations", n);

                        return repo.hideReviewedExcept(keys);
                    })
                    .map(n -> counts.put("hidden", n));
        }).map(counts ->
        {
            JsonObject written = counts.getJsonObject("written");

            JsonObject removed = counts.getJsonObject("removed");

            boolean changed = written.getInteger("slippage") + written.getInteger("violations")
                    + removed.getInteger("slippage") + removed.getInteger("violations") + counts.getInteger("hidden") > 0;

            if (changed)
            {
                CalcService.publish(vertx, JiraHygiene.TOPIC);
            }

            return counts.put("published", changed);
        });
    }

    /** The slippage summaries without their push lists (the drawer reads pushes from issue_events). */
    private static JsonArray slippageRows(JsonArray slippage)
    {
        JsonArray rows = new JsonArray();

        for (Object o : slippage)
        {
            JsonObject row = ((JsonObject) o).copy();

            row.remove("pushes");

            rows.add(row);
        }

        return rows;
    }

    /** The violation rows, one per occurrence key (the last wins), so one upsert never touches a row twice. */
    private static JsonArray unique(JsonArray violations)
    {
        Map<String, JsonObject> byKey = new LinkedHashMap<>();

        for (Object o : violations)
        {
            JsonObject row = (JsonObject) o;

            byKey.put(row.getString("occurrenceKey"), row);
        }

        return new JsonArray(new ArrayList<>(byKey.values()));
    }

    // ------------------------------------------------------------------ inputs

    /** {@code {devStart, devEnd}}: the configured field ids, empty without a Jira connection. */
    static JsonObject fields(JsonObject connection)
    {
        JsonObject config = connection == null ? null : connection.getJsonObject("config");

        JsonObject fields = new JsonObject();

        if (config != null)
        {
            putIfText(fields, "devStart", config.getValue(DEV_START_FIELD));

            putIfText(fields, "devEnd", config.getValue(DEV_END_FIELD));
        }

        return fields;
    }

    private static void putIfText(JsonObject target, String key, Object value)
    {
        if (value instanceof String s && !s.isBlank())
        {
            target.put(key, s.strip());
        }
    }

    /** {@code {personId: {joinedOn, leave, visits}}}: the WorkingDays calendar of each linked person. */
    private Future<JsonObject> calendars(JsonArray people)
    {
        List<Future<JsonObject>> each = new ArrayList<>();

        for (Object o : people)
        {
            JsonObject person = (JsonObject) o;

            String id = person.getString("id");

            Future<JsonArray> leave = port(LEAVE_DAYS, id);

            Future<JsonArray> visits = port(VISIT_DAYS, id);

            each.add(Future.all(leave, visits).map(both -> new JsonObject()
                    .put("id", id)
                    .put("joinedOn", person.getValue("joinedOn"))
                    .put("leave", leave.result())
                    .put("visits", visits.result())));
        }

        return Future.all(each).map(all ->
        {
            JsonObject byId = new JsonObject();

            for (Future<JsonObject> f : each)
            {
                JsonObject calendar = f.result();

                byId.put((String) calendar.remove("id"), calendar);
            }

            return byId;
        });
    }

    /** A Track 3 port's days for a person; empty when the port is not installed or fails. */
    private Future<JsonArray> port(String formula, String person)
    {
        if (calc == null || !calc.has(formula))
        {
            return Future.succeededFuture(new JsonArray());
        }

        return calc.get(formula, new JsonObject().put("person", person))
                .map(result -> result instanceof JsonArray days ? days : new JsonArray())
                .recover(err ->
                {
                    log.debug("Jira hygiene: {} unavailable for {}: {}", formula, person, err.getMessage());

                    return Future.succeededFuture(new JsonArray());
                });
    }
}
