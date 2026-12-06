package com.pulse.calc.core;

import com.pulse.testsupport.Oracle;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Culture value scores (task 4.4; change culture-values-real-stack, tasks 5.1 and 5.2): the parameter table of
 * {@link CultureParameters}, the band scores, the zero rules, "Source not connected", the extra-mile bonus against the
 * oracle {@code valueBonus} (app.js ~445) and the value score from its parts.
 *
 * <p>The data parameters are no longer the prototype's: since change culture-values-real-stack they are measured from
 * Jira, TFS and Pulse only, so {@code valData} and {@code cult} are checked against the spec, not the oracle.
 */
class CultureScoreTest
{
    /** Tools the company does not use: no source label may name one. */
    private static final List<String> RETIRED = List.of("confluence", "pagerduty", "slack", "github", "idea board",
            "code attribution", "blame", "onboarding checklist", "reported with the tool");

    private static Oracle oracle;

    private static JsonArray ids;

    private static JsonObject rules;

    @BeforeAll
    static void start() throws Exception
    {
        oracle = Oracle.start();

        ids = (JsonArray) oracle.eval("PEOPLE.map(function(p){return p.id})");

        JsonObject r = (JsonObject) oracle.eval("S.rules");

        rules = new JsonObject()
                .put("dataShare", r.getValue("dataShare"))
                .put("bonusPerPoint", r.getValue("bonusPerPoint"))
                .put("bonusCap", r.getValue("bonusCap"))
                .put("staleDays", r.getValue("staleDays"))
                .put("officeDays", r.getJsonObject("att").getValue("officeDays"));
    }

    @AfterAll
    static void stop()
    {
        oracle.close();
    }

    // ------------------------------------------------------------------ the parameter table

    @Test
    void weightsTotalOneHundredPerValueAndKeysAreUnique()
    {
        Set<String> keys = new HashSet<>();

        for (String value : CultureParameters.VALUES)
        {
            JsonArray defs = CultureParameters.of(value);

            if (CultureParameters.MORAL_AND_ETHICS.equals(value) || CultureParameters.DISCIPLINE.equals(value))
            {
                assertTrue(defs.isEmpty(), value + " has no data parameters");

                continue;
            }

            int total = defs.stream().mapToInt(d -> ((JsonObject) d).getInteger("weight")).sum();

            assertEquals(100, total, value);

            defs.forEach(d -> assertTrue(keys.add(((JsonObject) d).getString("key")), "unique key " + d));
        }

        assertEquals(32, keys.size(), "the parameters of design.md §2");
    }

    @Test
    void sourcesNameOnlyJiraTfsAndPulse()
    {
        for (String value : CultureParameters.VALUES)
        {
            for (Object d : CultureParameters.of(value))
            {
                JsonObject def = (JsonObject) d;

                String text = (def.getString("source") + " " + def.getString("how")).toLowerCase(Locale.ROOT);

                for (String tool : RETIRED)
                {
                    assertFalse(text.contains(tool), def.getString("key") + " names " + tool + ": " + text);
                }

                assertFalse("signal".equals(def.getString("format")), def.getString("key") + " is measured, not seeded");

                String source = def.getString("source");

                assertTrue(source.startsWith("Jira") || source.startsWith("TFS") || source.startsWith("Pulse")
                        || source.startsWith("Attendance") || source.startsWith("Weekly pulse"), def.getString("key") + ": " + source);
            }
        }
    }

    @Test
    void decisionMakingHasItsThreeMeasuredParameters()
    {
        assertEquals(List.of("Blocker & clarification resolution time", "PR review turnaround time", "Scope & estimate stability"),
                CultureParameters.of("Decision Making").stream().map(d -> ((JsonObject) d).getString("name")).toList());
    }

    // ------------------------------------------------------------------ scoring

    @Test
    void selfPickedBugFixesAtZeroScoresOne()
    {
        JsonObject value = CultureScore.valData("Problem Solving", new JsonObject()
                .put("others_bugs_fixed_proactively", new JsonObject().put("raw", 0)), rules);

        JsonObject picked = parameter(value, "others_bugs_fixed_proactively");

        assertFalse(picked.getBoolean("notApplicable"), "0 counts in Problem Solving");
        assertEquals(1, picked.getInteger("score"));
        assertEquals("0", picked.getString("display"));
        assertEquals(1.0, value.getDouble("score"), 0.0);
    }

    /**
     * Change culture-data-coverage: mid-sprint work and help are positive signals. None is no opportunity and left
     * out, 1 scores 4 and 2 or more score 5.
     */
    @Test
    void extraWorkIsAPositiveSignal()
    {
        for (String[] vk : new String[][] {{"Adaptability", "mid_sprint_work_absorbed"}, {"Collaboration", "helped_others"}})
        {
            JsonObject none = parameter(CultureScore.valData(vk[0], new JsonObject().put(vk[1], new JsonObject().put("raw", 0)), rules), vk[1]);

            assertTrue(none.getBoolean("notApplicable"), vk[1]);
            assertEquals("0 — no opportunity", none.getString("display"));

            assertEquals(4, score(vk[0], vk[1], 1), vk[1] + " at 1");
            assertEquals(5, score(vk[0], vk[1], 2), vk[1] + " at 2");
            assertEquals(5, score(vk[0], vk[1], 8), vk[1] + " at 8");
        }
    }

    private int score(String value, String key, int raw)
    {
        return parameter(CultureScore.valData(value, new JsonObject().put(key, new JsonObject().put("raw", raw)), rules), key)
                .getInteger("score");
    }

    /**
     * Change culture-data-coverage task 6.1: notes "sample" and "pool" with no value read "Not enough data", score
     * nothing, and the value re-normalizes over the parameters that remain.
     */
    @Test
    void tooLittleDataReadsNotEnoughDataAndReNormalizesTheWeights()
    {
        JsonObject collaboration = CultureScore.valData("Collaboration", new JsonObject()
                .put("pr_reviews_given", new JsonObject().put("raw", 15))
                .put("review_comments_standard", new JsonObject().putNull("raw").put("note", CultureScore.TOO_FEW_SAMPLES)), rules);

        JsonObject comments = parameter(collaboration, "review_comments_standard");

        assertEquals(CultureScore.NOT_ENOUGH_DATA, comments.getString("display"));
        assertTrue(comments.getBoolean("notApplicable"));
        assertFalse(comments.getBoolean("sourceMissing"));
        assertNull(comments.getValue("score"));
        assertEquals("sample", comments.getString("note"));
        assertEquals(25, collaboration.getInteger("weight"), "only PR reviews given (25) is weighed");
        assertEquals(5.0, collaboration.getDouble("score"), 0.0, "15 reviews scores 5 on its own");

        JsonObject picked = parameter(CultureScore.valData("Problem Solving", new JsonObject()
                .put("others_bugs_fixed_proactively", new JsonObject().putNull("raw").put("note", CultureScore.POOL_TOO_SMALL)), rules),
                "others_bugs_fixed_proactively");

        assertEquals(CultureScore.NOT_ENOUGH_DATA, picked.getString("display"));
        assertNull(picked.getValue("score"), "never scores 1 on a tiny pool");
    }

    /** Change culture-data-coverage task 5.1: Effort predictability on End Time when no done issue has an estimate. */
    @Test
    void effortPredictabilityOnEndTimeIsHigherIsBetterAndTheEstimateBasisKeepsItsBands()
    {
        JsonObject endTime = parameter(CultureScore.valData("Agility in Execution", new JsonObject()
                .put("logged_vs_estimate", new JsonObject().put("raw", 80).put("basis", CultureParameters.BASIS_END_TIME)), rules),
                "logged_vs_estimate");

        assertEquals(4, endTime.getInteger("score"), "80% on time is within ≥ 80");
        assertTrue(endTime.getBoolean("higherIsBetter"));
        assertEquals(new JsonArray().add(90).add(80).add(65).add(50), endTime.getJsonArray("bands"));
        assertTrue(endTime.getString("how").startsWith("On End Time"), endTime.getString("how"));
        assertEquals(20, endTime.getInteger("weight"), "same weight as the estimate basis");
        assertEquals("80%", endTime.getString("display"));

        JsonObject estimate = parameter(CultureScore.valData("Agility in Execution", new JsonObject()
                .put("logged_vs_estimate", new JsonObject().put("raw", 80)), rules), "logged_vs_estimate");

        assertEquals(5, estimate.getInteger("score"), "80% of the estimate is within ≤ 110");
        assertFalse(estimate.getBoolean("higherIsBetter"));
        assertEquals(new JsonArray().add(110).add(125).add(140).add(160), estimate.getJsonArray("bands"));
        assertTrue(estimate.getString("how").startsWith("Hours logged"), estimate.getString("how"));

        JsonObject none = parameter(CultureScore.valData("Agility in Execution", new JsonObject()
                .put("logged_vs_estimate", new JsonObject().putNull("raw").put("basis", CultureParameters.BASIS_END_TIME))
                .put("median_cycle_time", new JsonObject().put("raw", 2)), rules), "logged_vs_estimate");

        assertTrue(none.getBoolean("notApplicable"), "no estimate and no End Time: not applicable");
        assertEquals(new JsonArray().add(110).add(125).add(140).add(160),
                CultureParameters.of("Agility in Execution").getJsonObject(3).getJsonArray("bands"), "the table is unchanged");
    }

    @Test
    void aZeroCountWithNoOpportunityIsLeftOut()
    {
        JsonObject value = CultureScore.valData("Risk Appetite", new JsonObject()
                .put("spikes_pocs_delivered", new JsonObject().put("raw", 0))
                .put("early_risks_raised", new JsonObject().put("raw", 3)), rules);

        JsonObject spikes = parameter(value, "spikes_pocs_delivered");

        assertTrue(spikes.getBoolean("notApplicable"));
        assertEquals("0 — no opportunity", spikes.getString("display"));
        assertEquals(30, value.getInteger("weight"), "only Early risks applies");
        assertEquals(4.0, value.getDouble("score"), 0.0);
    }

    @Test
    void aTfsParameterWithoutItsSourceIsLeftOutAndMarked()
    {
        JsonObject value = CultureScore.valData("Decision Making", new JsonObject()
                .put("blocker_resolution_days", new JsonObject().put("raw", 1.5))
                .put("pr_review_turnaround_hours", new JsonObject().putNull("raw").put("note", CultureScore.SOURCE_NOT_CONNECTED))
                .put("scope_estimate_churn", new JsonObject().put("raw", 15)), rules);

        JsonObject turnaround = parameter(value, "pr_review_turnaround_hours");

        assertTrue(turnaround.getBoolean("notApplicable"));
        assertTrue(turnaround.getBoolean("sourceMissing"));
        assertEquals("Source not connected", turnaround.getString("display"));
        assertNull(turnaround.getValue("score"), "never a 0 or a band 1");

        // blockers 1.5 d → 4 (≤ 2), churn 15% → 4 (≤ 20): weights 40 and 25 re-normalized
        assertEquals(65, value.getInteger("weight"));
        assertEquals(4.0, value.getDouble("score"), 0.0);
        assertFalse(parameter(value, "blocker_resolution_days").getBoolean("sourceMissing"));
    }

    @Test
    void reviewTurnaroundIsLowerIsBetterInHours()
    {
        JsonObject value = CultureScore.valData("Decision Making", new JsonObject()
                .put("pr_review_turnaround_hours", new JsonObject().put("raw", 10)), rules);

        JsonObject turnaround = parameter(value, "pr_review_turnaround_hours");

        assertEquals(4, turnaround.getInteger("score"), "10 h is within ≤ 12 h");
        assertEquals("10 h", turnaround.getString("display"));
    }

    @Test
    void moralAndEthicsUsesOnlyThe360Rating()
    {
        JsonObject detail = CultureScore.detail(CultureParameters.MORAL_AND_ETHICS, 4.8, new JsonObject(),
                CultureScore.valData("Outcome Ownership", new JsonObject(), rules), 0.1, 3, new JsonArray(), rules);

        assertEquals(0, detail.getJsonObject("parts").getInteger("dataShare"));
        assertNull(detail.getJsonObject("parts").getValue("dataScore"));
        assertEquals(4.9, detail.getDouble("score"), 0.0);
        assertTrue(CultureScore.valData(CultureParameters.MORAL_AND_ETHICS, null, rules).getJsonArray("parameters").isEmpty());
    }

    @Test
    void resilienceRenormalisesWithoutEscapes()
    {
        JsonObject inputs = new JsonObject()
                .put("delivery_overloaded_sprints", new JsonObject().put("raw", 90).put("of", 2)) // 5 × 40
                .put("prod_escapes_handled", new JsonObject().put("raw", 0))                     // 0 = no opportunity
                .put("mood_heavy_weeks", new JsonObject().put("raw", 3.2));                      // 3 × 25

        JsonObject r = CultureScore.valData("Resilience", inputs, rules);

        assertTrue(parameter(r, "prod_escapes_handled").getBoolean("notApplicable"));
        assertEquals(65, r.getInteger("weight"));
        assertEquals(Num.round((5 * 40 + 3 * 25) / 65.0, 2), r.getDouble("score"), 0.0);
        assertEquals("90% in 2 sprints", parameter(r, "delivery_overloaded_sprints").getString("display"));

        JsonObject none = CultureScore.valData("Resilience", new JsonObject(), rules);

        assertNull(none.getValue("score"));
        assertEquals("—", parameter(none, "mood_heavy_weeks").getString("display"));
    }

    @Test
    void detailPayloadReproducesTheScoreFromItsOwnInputs()
    {
        for (String value : CultureParameters.VALUES)
        {
            JsonObject inputs = new JsonObject();

            int n = 0;

            for (Object d : CultureParameters.of(value))
            {
                JsonObject def = (JsonObject) d;

                // a spread of raw values across the bands
                inputs.put(def.getString("key"), new JsonObject().put("raw", def.getJsonArray("bands").getValue(n++ % 4)).put("of", 3));
            }

            JsonObject data = CultureScore.valData(value, inputs, rules);

            JsonObject detail = CultureScore.detail(value, 3.6, new JsonObject(), data, 0.1, 3.4, new JsonArray(), rules);

            JsonObject parts = detail.getJsonObject("parts");

            double expected = CultureParameters.DISCIPLINE.equals(value) ? parts.getDouble("discipline")
                    : Math.min(5, Num.fixed(parts.getDouble("rating360") * (1 - parts.getDouble("dataShare") / 100)
                            + (parts.getValue("dataScore") == null ? 0 : parts.getDouble("dataScore")) * parts.getDouble("dataShare") / 100
                            + parts.getDouble("bonus"), 2));

            assertEquals(expected, detail.getDouble("score"), 0.0, value + " from its parts");

            double w = 0;

            double s = 0;

            for (Object p : data.getJsonArray("parameters"))
            {
                JsonObject x = (JsonObject) p;

                if (!x.getBoolean("notApplicable"))
                {
                    w += x.getInteger("weight");

                    s += x.getInteger("score") * x.getInteger("weight");
                }
            }

            if (w > 0)
            {
                assertEquals(data.getDouble("score"), Num.round(s / w, 2), 0.0, value + " data score");
            }
        }
    }

    // ------------------------------------------------------------------ bonus

    @Test
    void valueBonusMatchesTheOracleForEveryPerson()
    {
        for (Object o : ids)
        {
            String id = (String) o;

            JsonArray items = (JsonArray) oracle.eval("EXTRA.filter(function(x){return x.pid === '" + id + "'}).map(function(x){"
                    + "return {state: x.state, points: itemPts(x), values: x.values}})");

            oracle.compare("valueBonus", Oracle.args(Oracle.js("person('" + id + "')")), 2,
                    in -> CultureScore.valueBonus(items, rules));
        }
    }

    @Test
    void bonusIsCappedAtPointThreeAndScoreAtFive()
    {
        JsonArray items = new JsonArray()
                .add(new JsonObject().put("state", "confirmed").put("points", 10).put("values", new JsonArray().add("Resilience")))
                .add(new JsonObject().put("state", "pending").put("points", 10).put("values", new JsonArray().add("Collaboration")))
                .add(new JsonObject().put("state", "confirmed").put("points", 2)
                        .put("values", new JsonArray().add("Collaboration").add("Outcome Ownership")));

        JsonArray bonus = CultureScore.valueBonus(items, rules);

        assertEquals(0.3, bonus.getDouble(CultureParameters.VALUES.indexOf("Resilience")), 0.0);
        assertEquals(0.05, bonus.getDouble(CultureParameters.VALUES.indexOf("Collaboration")), 0.0);
        assertEquals(0.05, bonus.getDouble(CultureParameters.VALUES.indexOf("Outcome Ownership")), 0.0);

        JsonArray ratings = new JsonArray();
        JsonArray data = new JsonArray();

        for (int i = 0; i < 11; i++)
        {
            ratings.add(4.9);
            data.add(5);
        }

        JsonArray scores = CultureScore.cult(ratings, data, bonus, 3.456, rules);

        assertEquals(5.0, scores.getDouble(CultureParameters.VALUES.indexOf("Resilience")), 0.0);
        assertEquals(3.46, scores.getDouble(CultureParameters.VALUES.indexOf("Discipline")), 0.0);
    }

    @Test
    void bandScoresInBothDirections()
    {
        JsonArray higher = new JsonArray().add(95).add(85).add(70).add(55);

        assertEquals(5, CultureScore.bandScore(95, higher, true));
        assertEquals(4, CultureScore.bandScore(94.9, higher, true));
        assertEquals(1, CultureScore.bandScore(54, higher, true));

        JsonArray lower = new JsonArray().add(0).add(1).add(2).add(4);

        assertEquals(5, CultureScore.bandScore(0, lower, false));
        assertEquals(2, CultureScore.bandScore(4, lower, false));
        assertEquals(1, CultureScore.bandScore(5, lower, false));
    }

    private static JsonObject parameter(JsonObject value, String key)
    {
        return value.getJsonArray("parameters").stream().map(JsonObject.class::cast)
                .filter(p -> key.equals(p.getString("key"))).findFirst().orElseThrow();
    }
}
