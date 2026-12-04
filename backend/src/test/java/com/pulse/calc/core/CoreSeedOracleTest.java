package com.pulse.calc.core;

import com.pulse.testsupport.Oracle;
import com.pulse.testsupport.TestApi;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tasks 4.3 and 4.4 end to end: {@link CalcService} on the seeded tables, with the input ports of
 * Tracks 2 and 3 in place, against the oracle for every seeded person in the live quarter.
 *
 * <ul>
 *   <li>{@code core.culture} equals the prototype's later {@code cult} (app.js ~2251) exactly, all 11 values, with
 *       the prototype's {@code valData} answering the port's data scores ({@link Oracle#useCultureData}): since change
 *       culture-values-real-stack the data parameters are measured from Jira, TFS and Pulse, which the prototype does
 *       not know;</li>
 *   <li>{@code core.cultureData} gives every value exactly the parameters of {@link CultureParameters}, none read
 *       from {@code culture_signals}, and the demo's TFS parameters score from the seeded pull requests;</li>
 *   <li>{@code core.index} matches {@code index} (app.js ~190) under the default weights and two altered
 *       weight sets, one of which does not total 100.</li>
 * </ul>
 *
 * <p>{@link CultureScoreTest} and {@link PerformanceIndexTest} check the pure ports with the prototype's
 * own inputs; this test checks that the seeded tables and ports feed them the same inputs.
 */
class CoreSeedOracleTest
{
    private static final int PORT = 18_376;

    private static final String QUARTER = "q:2026-Q3";

    private static final JsonObject DELIVERY_HEAVY = weights(50, 10, 20, 10, 10);

    private static final JsonObject TOTAL_110 = weights(40, 20, 25, 15, 10);

    private static TestApi api;

    private static Oracle oracle;

    private static CalcService calc;

    /** Oracle person id to database person id, for every seeded person. */
    private static final Map<String, String> PEOPLE = new LinkedHashMap<>();

    private static String defaultWeights;

    @BeforeAll
    static void start() throws Exception
    {
        api = TestApi.start(PORT, new JsonObject().put("today", "2026-09-28"), "work", "pull_requests", "bugs", "effort",
                "progress", "okrs", "visits", "reviews", "training", "attendance", "culture");

        calc = new CalcService(api.sql(), PulseClock.of(Clock.systemUTC(), "2026-09-28", false), FormulaRegistry.discover());

        oracle = Oracle.start();

        for (Object o : (JsonArray) oracle.eval("PEOPLE.map(function(p){return p.id})"))
        {
            String key = (String) o;

            JsonObject row = api.queryOne("SELECT id::text AS id FROM people WHERE source = 'seed' AND external_id = '" + key + "'");

            assertNotNull(row, "seeded person " + key);

            PEOPLE.put(key, row.getString("id"));
        }

        assertEquals(8, PEOPLE.size());

        defaultWeights = api.queryOne("SELECT (rule_set -> 'weights')::text AS v FROM rule_versions ORDER BY version DESC LIMIT 1")
                .getString("v");
    }

    @AfterAll
    static void stop() throws Exception
    {
        if (oracle != null)
        {
            oracle.close();
        }

        if (api != null)
        {
            api.close();
        }
    }

    @AfterEach
    void reset() throws Exception
    {
        oracle.reset();

        setWeights(new JsonObject(defaultWeights));
    }

    // ------------------------------------------------------------------ culture (task 4.4)

    @Test
    void cultureEqualsThePrototypeExactlyForEveryPerson() throws Exception
    {
        useCultureData();

        for (Map.Entry<String, String> p : PEOPLE.entrySet())
        {
            JsonArray expected = (JsonArray) oracle.call("cult", Oracle.js("person('" + p.getKey() + "')"));

            JsonArray port = (JsonArray) get("core.culture", p.getValue());

            assertEquals(11, port.size(), p.getKey());

            for (int i = 0; i < 11; i++)
            {
                assertEquals(((Number) expected.getValue(i)).doubleValue(), port.getDouble(i), 0.0,
                        p.getKey() + " " + CultureParameters.VALUES.get(i));
            }
        }
    }

    @Test
    void cultureDataHasExactlyTheParametersOfTheTable() throws Exception
    {
        int tfsScored = 0;

        for (Map.Entry<String, String> p : PEOPLE.entrySet())
        {
            JsonArray port = (JsonArray) get("core.cultureData", p.getValue());

            for (int i = 0; i < 11; i++)
            {
                String value = CultureParameters.VALUES.get(i);

                JsonArray have = port.getJsonObject(i).getJsonArray("parameters");

                assertEquals(CultureParameters.of(value).stream().map(d -> ((JsonObject) d).getString("key")).toList(),
                        have.stream().map(x -> ((JsonObject) x).getString("key")).toList(), p.getKey() + " " + value);

                for (Object o : have)
                {
                    JsonObject x = (JsonObject) o;

                    assertFalse(x.containsKey("isSimulated"), "no reported inputs: " + x.getString("key"));

                    assertFalse(x.getBoolean("sourceMissing"), p.getKey() + " " + x.getString("key") + ": the demo has PRs and bugs");

                    if (x.getString("source").startsWith("TFS") && !x.getBoolean("notApplicable"))
                    {
                        tfsScored++;
                    }
                }
            }
        }

        assertTrue(tfsScored > 0, "the demo keeps TFS values from its seeded pull requests");

        assertEquals(0L, api.count("SELECT count(*) FROM culture_signals"), "S372 removes the seeded signals S120 loaded");
    }

    /** Lets the oracle's {@code valData} answer the port's data score of every person and value. */
    private static void useCultureData() throws Exception
    {
        for (Map.Entry<String, String> p : PEOPLE.entrySet())
        {
            JsonArray port = (JsonArray) get("core.cultureData", p.getValue());

            JsonObject scores = new JsonObject();

            for (int i = 0; i < 11; i++)
            {
                scores.put(CultureParameters.VALUES.get(i), port.getJsonObject(i).getValue("score"));
            }

            oracle.useCultureData(p.getKey(), scores);
        }
    }

    // ------------------------------------------------------------------ index (task 4.3)

    @Test
    void pillarsMatchThePrototypeForEveryPerson() throws Exception
    {
        useCultureData();

        for (Map.Entry<String, String> p : PEOPLE.entrySet())
        {
            JsonObject expected = (JsonObject) oracle.eval("(function(p){return {delivery:p.pillars.delivery,quality:p.pillars.quality,"
                    + "okr:okrP(p),growth:growthP(p),culture:cultureAvg(p)}})(person('" + p.getKey() + "'))");

            JsonObject port = (JsonObject) get("core.pillars", p.getValue());

            assertNotNull(port, p.getKey());

            for (String pillar : expected.fieldNames())
            {
                assertEquals(expected.getDouble(pillar), port.getDouble(pillar), 1e-9, p.getKey() + " " + pillar);
            }
        }
    }

    @Test
    void indexMatchesThePrototypeUnderDefaultWeights() throws Exception
    {
        compareIndex();
    }

    @Test
    void indexMatchesThePrototypeUnderADeliveryHeavyWeightSet() throws Exception
    {
        setWeights(DELIVERY_HEAVY);

        oracle.eval("S.rules.weights = " + DELIVERY_HEAVY.encode());

        compareIndex();
    }

    @Test
    void indexMatchesThePrototypeWhenWeightsTotal110() throws Exception
    {
        setWeights(TOTAL_110);

        oracle.eval("S.rules.weights = " + TOTAL_110.encode());

        compareIndex();
    }

    private static void compareIndex() throws Exception
    {
        useCultureData();

        for (Map.Entry<String, String> p : PEOPLE.entrySet())
        {
            double expected = ((Number) oracle.call("index", Oracle.js("person('" + p.getKey() + "')"))).doubleValue();

            Object port = get("core.index", p.getValue());

            assertNotNull(port, p.getKey());
            assertEquals(expected, ((Number) port).doubleValue(), 1e-9, p.getKey());
        }
    }

    // ------------------------------------------------------------------ helpers

    private static Object get(String formula, String person) throws Exception
    {
        return ResultGuard.unguard(TestApi.await(calc.get(formula, new JsonObject().put("person", person).put("period", QUARTER))));
    }

    /** A new rule version with these index weights (rule versions are insert-only). */
    private static void setWeights(JsonObject weights) throws Exception
    {
        api.exec("INSERT INTO rule_versions (version, rule_set, reason) SELECT version + 1, jsonb_set(rule_set, '{weights}', '"
                + weights.encode() + "'::jsonb), 'test' FROM rule_versions ORDER BY version DESC LIMIT 1");

        calc.invalidate(CalcService.RULES);
    }

    private static void assertNumber(Object expected, Object actual, String what)
    {
        if (expected == null || actual == null)
        {
            assertEquals(expected, actual, what);

            return;
        }

        assertEquals(((Number) expected).doubleValue(), ((Number) actual).doubleValue(), 1e-9, what);
    }

    private static JsonObject weights(int d, int q, int c, int o, int g)
    {
        return new JsonObject().put("delivery", d).put("quality", q).put("culture", c).put("okr", o).put("growth", g);
    }
}
