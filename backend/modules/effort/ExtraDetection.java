package com.pulse.modules.effort;

import com.pulse.calc.core.CalcService;
import com.pulse.calc.core.ResultGuard;
import com.pulse.calc.work.Effort;
import com.pulse.calc.work.EffortFormulas;
import com.pulse.platform.db.SqlExecutor;
import com.pulse.platform.module.ModuleContext;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;

import java.time.LocalDate;
import java.util.Set;

/**
 * The {@code effort.detect-extra} job (change culture-data-coverage, task 3.2, design decision 3; spec
 * work/effort-extra-mile "Detected items saved for review"): for each person with a linked tool account it reads
 * {@code work.extraDetected} for the current quarter and saves the mid-sprint additions, takeovers and help on
 * another's issue, and the Risk Appetite candidates (change risk-appetite-rm-confirmation), as pending extra-mile
 * items ({@link ExtraItemRepository#saveDetected}). Other detected kinds stay
 * suggest-only. A saved detection key is never duplicated, and a confirmed or rejected item is never changed, so the
 * job is safe to run twice. People are read one after the other, so a run never fans out 19 detections at once; every
 * read is a non-blocking query.
 */
public final class ExtraDetection
{
    public static final String JOB = "effort.detect-extra";

    /** The detected kinds that are saved; the rest are shown as suggestions only. */
    static final Set<String> SAVED_KINDS = Set.of("midsprint", "takeover", "help", Effort.RISK);

    private final Vertx vertx;

    private final SqlExecutor sql;

    private final CalcService calc;

    public ExtraDetection(ModuleContext ctx)
    {
        this(ctx.vertx(), ctx.sql(), ctx.calc());
    }

    public ExtraDetection(Vertx vertx, SqlExecutor sql, CalcService calc)
    {
        this.vertx = vertx;

        this.sql = sql;

        this.calc = calc;
    }

    /**
     * Runs one pass. Resolves to {@code {people, detected, inserted, updated}}.
     */
    public Future<JsonObject> run()
    {
        ExtraItemRepository repo = new ExtraItemRepository(sql);

        String quarter = quarter(calc.clock().today());

        JsonObject counts = new JsonObject().put("people", 0).put("detected", 0).put("inserted", 0).put("updated", 0);

        return repo.linkedPeople().compose(people ->
        {
            counts.put("people", people.size());

            Future<Void> chain = Future.succeededFuture();

            for (Object o : people)
            {
                String person = ((JsonObject) o).getString("id");

                chain = chain.compose(v -> person(repo, person, quarter, counts));
            }

            return chain;
        }).map(v ->
        {
            if (counts.getInteger("inserted") + counts.getInteger("updated") > 0)
            {
                calc.invalidate(EffortFormulas.EXTRA_ITEMS);

                CalcService.publish(vertx, EffortFormulas.EXTRA_ITEMS);
            }

            return counts;
        });
    }

    private Future<Void> person(ExtraItemRepository repo, String person, String quarter, JsonObject counts)
    {
        JsonObject params = new JsonObject().put("person", person).put("period", quarter).put("includeSaved", true);

        return calc.get(EffortFormulas.DETECTED, params).compose(result ->
        {
            Object found = ResultGuard.unguard(result);

            Future<Void> chain = Future.succeededFuture();

            if (!(found instanceof JsonArray items))
            {
                return chain;
            }

            for (Object o : items)
            {
                JsonObject item = (JsonObject) o;

                if (!SAVED_KINDS.contains(item.getString("kind")))
                {
                    continue;
                }

                counts.put("detected", counts.getInteger("detected") + 1);

                JsonObject row = item.copy().put("personId", person);

                chain = chain.compose(v -> repo.saveDetected(row).map(outcome ->
                {
                    if (!"unchanged".equals(outcome))
                    {
                        counts.put(outcome, counts.getInteger(outcome) + 1);
                    }

                    return null;
                }));
            }

            return chain;
        });
    }

    /** The quarter's period key, {@code q:2026-Q4}. */
    static String quarter(LocalDate day)
    {
        return "q:" + day.getYear() + "-Q" + ((day.getMonthValue() - 1) / 3 + 1);
    }
}
