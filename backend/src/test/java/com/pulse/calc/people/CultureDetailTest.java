package com.pulse.calc.people;

import com.pulse.calc.core.CalcService;
import com.pulse.calc.core.CultureParameters;
import com.pulse.calc.core.FormulaRegistry;
import com.pulse.calc.core.PulseClock;
import com.pulse.calc.core.ResultGuard;
import com.pulse.testsupport.TestApi;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Spec culture/culture-values "Reproduce": for every seeded person and every value, the detail's score equals
 * the value's score in core.culture, and applying the shown formula to the shown parts gives that score.
 */
class CultureDetailTest
{
    private static final int PORT = 18_372;

    private static TestApi api;

    private static CalcService calc;

    @BeforeAll
    static void start() throws Exception
    {
        api = TestApi.start(PORT, new JsonObject().put("today", "2026-09-28"), "work", "pull_requests", "bugs", "effort", "progress",
                "visits", "reviews", "training", "attendance", "culture");

        calc = new CalcService(api.sql(), PulseClock.of(Clock.systemUTC(), "2026-09-28", false), FormulaRegistry.discover());
    }

    @AfterAll
    static void stop() throws Exception
    {
        if (api != null)
        {
            api.close();
        }
    }

    @Test
    void theDetailReproducesEveryScore() throws Exception
    {
        int checked = 0;

        for (Object o : TestApi.await(api.sql().queryList("SELECT id::text AS id FROM people WHERE source = 'seed'")))
        {
            String person = ((JsonObject) o).getString("id");

            JsonObject pp = new JsonObject().put("person", person).put("period", "q:2026-Q3");

            Object culture = ResultGuard.unguard(TestApi.await(calc.get("core.culture", pp)));

            if (!(culture instanceof JsonArray scores))
            {
                continue;
            }

            for (int i = 0; i < CultureParameters.VALUES.size(); i++)
            {
                String value = CultureParameters.VALUES.get(i);

                JsonObject d = (JsonObject) ResultGuard.unguard(TestApi.await(calc.get("people.cultureDetail", pp.copy().put("value", value))));

                String what = person + " " + value + ": " + d.encode();

                assertEquals(scores.getDouble(i), d.getDouble("score"), 1e-9, what);

                JsonObject p = d.getJsonObject("parts");

                double reproduced;

                if (CultureParameters.DISCIPLINE.equals(value))
                {
                    reproduced = p.getDouble("discipline");
                }
                else
                {
                    double share = p.getDouble("dataShare") / 100;

                    double data = p.getValue("dataScore") == null ? 0 : p.getDouble("dataScore");

                    reproduced = Math.min(5, p.getDouble("rating360") * (1 - share) + data * share + p.getDouble("bonus"));
                }

                assertEquals(d.getDouble("score"), Math.round(reproduced * 100) / 100.0, 1e-9, "formula: " + what);

                checked++;
            }
        }

        assertTrue(checked >= 11 * 5, "checked " + checked);
    }

    /**
     * Change culture-data-coverage, task 2.3: the detail explains the PR parameters by their keywords, not by title type
     * or a missing work item.
     */
    @Test
    void theDetailExplainsThePrParametersByKeyword() throws Exception
    {
        JsonObject how = new JsonObject();

        for (Object o : TestApi.await(api.sql().queryList("SELECT id::text AS id FROM people WHERE source = 'seed' ORDER BY name")))
        {
            JsonObject pp = new JsonObject().put("person", ((JsonObject) o).getString("id")).put("period", "q:2026-Q3");

            for (String value : List.of("Risk Appetite", "Resourcefulness"))
            {
                JsonObject d = (JsonObject) ResultGuard.unguard(TestApi.await(calc.get("people.cultureDetail", pp.copy().put("value", value))));

                d.getJsonArray("parameters", new JsonArray()).forEach(p -> how.put(((JsonObject) p).getString("key"),
                        ((JsonObject) p).getString("how")));
            }

            if (how.containsKey("refactor_perf_prs") && how.containsKey("automation_prs"))
            {
                break;
            }
        }

        assertTrue(how.getString("refactor_perf_prs").contains("refactor or perf in the title that the manager confirmed"), how.encode());
        assertFalse(how.getString("early_risks_raised").contains("“risk”"), how.encode());
        assertTrue(how.getString("automation_prs").contains("pipeline, ci, script, automation or infra in the title, source branch or repository"),
                how.encode());
        assertTrue(how.getString("tests_templates_ci").contains("test, testing, junit, pytest or template"), how.encode());
        assertFalse(how.encode().contains("no work item"), how.encode());
    }

    /**
     * Change risk-appetite-rm-confirmation, task 3.2 (spec culture/culture-values "Risk Appetite with nothing
     * confirmed"): a seeded person with no confirmed Risk Appetite candidate (only pending ones, or none) has no Risk
     * Appetite data score, so the value is the 360° rating plus the extra-mile bonus; Neha's confirmed POC (S241) gives
     * her a data score.
     */
    @Test
    void riskAppetiteWithNothingConfirmedIsThe360RatingPlusTheBonus() throws Exception
    {
        int checked = 0;

        for (Object o : TestApi.await(api.sql().queryList("""
                SELECT id::text AS id FROM people WHERE source = 'seed'""")))
        {
            JsonObject pp = new JsonObject().put("person", ((JsonObject) o).getString("id")).put("period", "q:2026-Q3")
                    .put("value", "Risk Appetite");

            boolean confirmed = TestApi.await(api.sql().queryOne("""
                    SELECT count(*) AS n FROM extra_items WHERE person_id = $1::uuid AND kind = 'risk' AND state = 'confirmed'""",
                    io.vertx.sqlclient.Tuple.of(pp.getString("person")))).getLong("n") > 0;

            if (!(ResultGuard.unguard(TestApi.await(calc.get("people.cultureDetail", pp))) instanceof JsonObject d))
            {
                continue;
            }

            JsonObject p = d.getJsonObject("parts");

            if (confirmed)
            {
                assertTrue(p.getValue("dataScore") instanceof Number, "a confirmed candidate gives data: " + d.encode());

                continue;
            }

            assertNull(p.getValue("dataScore"), d.encode());

            assertEquals(Math.round(Math.min(5, p.getDouble("rating360") + p.getDouble("bonus")) * 100) / 100.0, d.getDouble("score"),
                    1e-9, d.encode());

            checked++;
        }

        assertTrue(checked >= 5, "checked " + checked);
    }

    @Test
    void aPublished360WithoutADisciplineRatingStillScoresTheQuarter() throws Exception
    {
        // A 360° never rates Discipline, so a published cycle writes no Discipline row (the demo seed does): the
        // quarter still scores, from the 10 rated values and the Discipline score.
        String person = TestApi.await(api.sql().queryList("""
                SELECT person_id::text AS id FROM culture_ratings WHERE quarter = '2026-Q3' AND value_name = 'Discipline'
                ORDER BY person_id LIMIT 1""")).getJsonObject(0).getString("id");

        JsonObject pp = new JsonObject().put("person", person).put("period", "q:2026-Q3");

        Object before = ResultGuard.unguard(TestApi.await(calc.get("core.culture", pp)));

        JsonObject disciplineBefore = (JsonObject) ResultGuard.unguard(TestApi.await(calc.get("people.cultureDetail",
                pp.copy().put("value", CultureParameters.DISCIPLINE))));

        assertTrue(before instanceof JsonArray, String.valueOf(before));

        api.exec("CREATE TABLE kept_discipline_test AS SELECT * FROM culture_ratings WHERE person_id = '" + person
                + "' AND quarter = '2026-Q3' AND value_name = 'Discipline'");

        try
        {
            api.exec("DELETE FROM culture_ratings WHERE person_id = '" + person + "' AND quarter = '2026-Q3' AND value_name = 'Discipline'");

            CalcService fresh = new CalcService(api.sql(), PulseClock.of(Clock.systemUTC(), "2026-09-28", false), FormulaRegistry.discover());

            assertEquals(before, ResultGuard.unguard(TestApi.await(fresh.get("core.culture", pp))));

            JsonObject discipline = (JsonObject) ResultGuard.unguard(TestApi.await(fresh.get("people.cultureDetail",
                    pp.copy().put("value", CultureParameters.DISCIPLINE))));

            assertEquals(disciplineBefore.getDouble("score"), discipline.getDouble("score"), 1e-9, discipline.encode());
        }
        finally
        {
            api.exec("INSERT INTO culture_ratings SELECT * FROM kept_discipline_test");
            api.exec("DROP TABLE kept_discipline_test");
        }
    }
}
