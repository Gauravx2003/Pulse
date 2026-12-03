package com.pulse.calc.work;

import com.pulse.calc.core.CalcService;
import com.pulse.calc.core.FormulaRegistry;
import com.pulse.calc.core.PulseClock;
import com.pulse.testsupport.TestApi;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.Clock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code work.qualityPillar} and {@code core.pillars} on the seed (change bugs-support-live-redesign, spec
 * platform/calculation-engine "Seeded Delivery and Quality" and "Quality team scope"): a seeded team with only
 * seeded bugs keeps its seeded Quality; once synced bugs exist, a teammate's production bug counts in Person A's
 * team escape rate and not in that of Person C, who reports to another manager.
 */
class QualityPillarFormulaTest
{
    private static final int PORT = 18_451;

    private static final String TODAY = "2026-09-28";

    private static final String QUARTER = "q:2026-Q3";

    private static TestApi api;

    @BeforeAll
    static void start() throws Exception
    {
        api = TestApi.start(PORT, new JsonObject().put("today", TODAY), "work", "pull_requests", "bugs", "effort", "progress", "okrs");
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
    void seededTeamThenSyncedBugsByTeam() throws Exception
    {
        String a = personId("ps");

        String b = personId("am");

        // seeded bugs only: no Quality from bugs, the seeded value stays
        assertTrue(((JsonObject) get(WorkloadFormulas.QUALITY_PILLAR, a)).getBoolean("notApplicable", false),
                "a seeded team has no synced bugs");

        double seeded = api.queryOne("SELECT quality FROM pillars p JOIN people x ON x.id = p.person_id "
                + "WHERE x.external_id = 'ps' AND p.quarter = '2026-Q3'").getDouble("quality");

        assertEquals(seeded, ((JsonObject) get("core.pillars", a)).getDouble("quality"), 1e-9, "seeded Quality");

        // Person C reports to another manager
        api.exec("INSERT INTO people (user_id, name, source, external_id) SELECT id, 'Person C', 'test', 'qc' FROM users "
                + "WHERE email = 'meera@pulse.demo'");
        api.exec("INSERT INTO reporting_lines (user_id, manager_id, valid_from) SELECT m.id, h.id, DATE '2026-01-01' "
                + "FROM users m, users h WHERE m.email = 'meera@pulse.demo' AND h.email = 'hr@pulse.demo' "
                + "ON CONFLICT (user_id) WHERE valid_to IS NULL DO UPDATE SET manager_id = EXCLUDED.manager_id");

        String c = personId("qc");

        // Person B fixed a production bug; Person C fixed one on their own team
        bug("PROJ-1", b, "Production");
        bug("PROJ-2", c, "Staging");

        JsonObject forA = (JsonObject) get(WorkloadFormulas.QUALITY_PILLAR, a);

        assertNotNull(forA.getValue("score"), "the team now has a synced bug");
        assertEquals(1, forA.getJsonObject("team").getInteger("of"), "Person B's bug, not Person C's");
        assertEquals(1, forA.getJsonObject("team").getInteger("prod"));
        assertEquals(1, forA.getJsonObject("team").getInteger("band"), "100% escaped");
        assertTrue(forA.getJsonObject("personal").getBoolean("notApplicable"), "Person A fixed nothing");
        assertEquals(1.0, forA.getDouble("score"), 1e-9, "the team score alone");
        assertEquals(1.0, ((JsonObject) get("core.pillars", a)).getDouble("quality"), 1e-9, "core.pillars uses it");

        JsonObject forB = (JsonObject) get(WorkloadFormulas.QUALITY_PILLAR, b);

        assertEquals(1, forB.getJsonObject("personal").getInteger("of"));
        assertEquals(5, forB.getJsonObject("personal").getInteger("band"), "never reopened");
        assertEquals(3.0, forB.getDouble("score"), 1e-9, "(5 + 1) / 2");

        JsonObject forC = (JsonObject) get(WorkloadFormulas.QUALITY_PILLAR, c);

        assertEquals(1, forC.getJsonObject("team").getInteger("of"), "only Person C's own bug");
        assertEquals(0, forC.getJsonObject("team").getInteger("prod"));
    }

    private static void bug(String key, String fixer, String environment) throws Exception
    {
        api.exec("INSERT INTO bugs (key, title, severity, status, environment, assignee_id, fixed_by_id, fixed, reported_on, "
                + "resolved_on, source, external_id) VALUES ('" + key + "', 'Quality test bug', 'Medium', 'Resolved', '"
                + environment + "', '" + fixer + "', '" + fixer + "', true, DATE '2026-09-10', DATE '2026-09-12', 'test', '"
                + key + "')");
    }

    private static String personId(String externalId) throws Exception
    {
        return api.queryOne("SELECT id::text AS id FROM people WHERE external_id = '" + externalId + "'").getString("id");
    }

    private static Object get(String formula, String person) throws Exception
    {
        CalcService calc = new CalcService(api.sql(), PulseClock.of(Clock.systemUTC(), TODAY, false), FormulaRegistry.discover());

        return TestApi.await(calc.get(formula, new JsonObject().put("person", person).put("period", QUARTER)));
    }
}
