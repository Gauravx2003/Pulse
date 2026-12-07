package com.pulse.testsupport;

import com.pulse.platform.db.SqlExecutor;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Tuple;

import static com.pulse.platform.db.TestDb.await;

/**
 * For oracle tests: the prototype ({@code reference/app.js}) only knows its own PR standard, so a test that compares
 * PR figures with it pins that standard as the rules in force.
 *
 * <p>Change tfs-live-connector (task 6.3, design.md decision 8) moved the launch defaults: S101 writes
 * {@code prMinAppr} 1 and the new title pattern, and the catalogue gives {@code prDescHeadings ["summary|problem"]} and
 * {@code prMinSample} 10. Under them the seeded figures move away from the prototype's (team compliance 82 to 87,
 * description passes 112 to 157, Sep PR standard 76 to 82, and the person stats gain {@code commentSample} and
 * {@code stampSample}). Those defaults are covered by {@code PrStandardTest}; the oracle tests keep checking the
 * formulas against the prototype under the standard it was written for.
 *
 * <p>Change tfs-build-attribution-and-pr-cleanup (task 3.1, design.md decision 7) adds the description check per tool
 * ({@code prDescTfs}, default off) and review signals per repo ({@code prReviewSignals}, default auto). The prototype
 * checks the description of every PR and always counts comments and rubber-stamps, so both are pinned to that. It
 * also judges blocking threads on every PR, so {@code prThreadsTfs} (default off) is pinned on.
 */
public final class PrototypeRules
{
    private PrototypeRules()
    {
    }

    /**
     * Saves a new rule version holding the prototype's PR standard: {@code prMinAppr} and {@code prTitle} as the
     * first rule version (S100) has them, the three-part description template on every tool, no minimum sample and
     * review signals on for every repo. CalcService
     * caches by rule version, so results computed after this read the pinned rules.
     */
    public static void pinPrStandard(SqlExecutor owner) throws Exception
    {
        JsonObject first = await(owner.queryOne("SELECT rule_set FROM rule_versions ORDER BY version LIMIT 1"))
                .getJsonObject("rule_set");

        JsonObject current = await(owner.queryOne("SELECT version, rule_set FROM rule_versions ORDER BY version DESC LIMIT 1"));

        JsonObject rules = current.getJsonObject("rule_set").copy()
                .put("prMinAppr", first.getValue("prMinAppr"))
                .put("prTitle", first.getValue("prTitle"))
                .put("prDescHeadings", new JsonArray().add("summary").add("how it was tested").add("risk|rollback"))
                .put("prMinSample", 0)
                .put("prDesc", "required")
                .put("prDescTfs", "required")
                .put("prThreadsTfs", true)
                .put("prReviewSignals", "on");

        await(owner.execute("INSERT INTO rule_versions (version, rule_set, diff, reason) VALUES ($1, $2, '{}'::jsonb, $3)",
                Tuple.of(current.getInteger("version") + 1, rules, "oracle test: the prototype's PR standard")));
    }
}
