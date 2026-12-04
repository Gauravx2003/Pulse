package com.pulse.calc.people;

import com.pulse.calc.core.CalcService;
import com.pulse.calc.core.FormulaRegistry;
import com.pulse.calc.core.PulseClock;
import com.pulse.calc.core.ResultGuard;
import com.pulse.testsupport.Oracle;
import com.pulse.testsupport.TestApi;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Track 3's culture inputs (docs/calc.md §5) on the seed match the oracle {@code valData} (app.js ~2202)
 * raw values for every seeded person in Q3 2026: office presence, customer visit rating, training rating,
 * kudos received and incidents handled. Discipline overrides read as none on the seed.
 */
class CultureInputsPortTest
{
    private static final int PORT = 18_371;

    /** Prototype parameter name to the input key. */
    private static final Map<String, String> PARAMS = Map.of(
            "Office and on-site presence", "office_presence",
            "Customer visit rating", "customer_visit_rating",
            "Training rating", "training_rating");

    private static TestApi api;

    private static Oracle oracle;

    private static CalcService calc;

    @BeforeAll
    static void start() throws Exception
    {
        api = TestApi.start(PORT, new JsonObject().put("today", "2026-09-28"), "work", "pull_requests", "bugs", "effort", "progress",
                "visits", "reviews", "training", "attendance", "culture");

        calc = new CalcService(api.sql(), PulseClock.of(Clock.systemUTC(), "2026-09-28", false), FormulaRegistry.discover());

        oracle = Oracle.start();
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

    @Test
    void theInputsMatchTheOracleForEveryPerson() throws Exception
    {
        JsonObject expected = (JsonObject) oracle.eval("(function(){var names=" + new JsonArray(PARAMS.keySet().stream().toList()).encode()
                + ",out={};PEOPLE.forEach(function(p){out[p.id]={};VALUES.forEach(function(v){valData(p,v).params.forEach(function(x){"
                + "if(names.indexOf(x.name)>=0)out[p.id][x.name]=x.raw===undefined?null:x.raw})})});return out})()");

        int compared = 0;

        for (String key : expected.fieldNames())
        {
            JsonObject row = api.queryOne("SELECT id::text AS id FROM people WHERE source = 'seed' AND external_id = '" + key + "'");

            if (row == null)
            {
                continue;
            }

            JsonObject inputs = (JsonObject) ResultGuard.unguard(TestApi.await(calc.get("people.cultureInputs",
                    new JsonObject().put("person", row.getString("id")).put("period", "q:2026-Q3"))));

            for (Map.Entry<String, String> p : PARAMS.entrySet())
            {
                Object want = expected.getJsonObject(key).getValue(p.getKey());

                JsonObject got = inputs.getJsonObject(p.getValue());

                String what = key + " " + p.getKey() + ": expected " + want + " but was " + got;

                if (want == null)
                {
                    assertNull(got == null ? null : got.getValue("raw"), what);
                }
                else
                {
                    assertTrue(got != null && Math.abs(((Number) want).doubleValue() - ((Number) got.getValue("raw")).doubleValue()) < 1e-9, what);
                }

                compared++;
            }
        }

        assertTrue(compared >= 3 * 6, "compared " + compared);
    }

    /** Change culture-values-real-stack, task 4.1: own 1:1 actions past due, open or closed late. */
    @Test
    void oneOnOneActionsClosedLateOrStillOpenPastDue() throws Exception
    {
        String person = api.queryOne("SELECT id::text AS id FROM people WHERE source = 'seed' AND user_id IS NOT NULL"
                + " ORDER BY external_id LIMIT 1").getString("id");

        api.exec("DELETE FROM one_on_ones WHERE person_id = '" + person + "' AND held_on BETWEEN '2026-07-01' AND '2026-09-30'");

        assertFalse(inputs(person).containsKey("one_on_one_actions_overdue"), "no 1:1 held in the quarter: no data");

        api.exec("INSERT INTO one_on_ones (person_id, manager_id, held_on) SELECT '" + person + "', id, '2026-08-03'"
                + " FROM users WHERE id <> (SELECT user_id FROM people WHERE id = '" + person + "') LIMIT 1");

        int before = late(person);

        // on time; done late; open past due; open, not due yet; someone else's
        action(person, "own", "2026-08-10", true, "2026-08-09");
        action(person, "own", "2026-08-10", true, "2026-08-12");
        action(person, "own", "2026-08-20", false, "2026-08-05");
        action(person, "own", "2026-09-30", false, "2026-08-05");
        action(person, "other", "2026-08-10", false, "2026-08-05");

        assertEquals(before + 2, late(person));
    }

    /** Change culture-values-real-stack, task 4.2: Production bugs fixed, High support tickets resolved, escalations. */
    @Test
    void prodEscapesCountEachSourceOnce() throws Exception
    {
        String priya = seedPerson("ps");

        int before = count(inputs(priya), "prod_escapes_handled");

        api.exec("INSERT INTO bugs (key, title, severity, status, environment, fixed_by_id, reported_on, resolved_on, source, external_id)"
                + " VALUES ('PROJ-31', 'Fixture', 'High', 'Resolved', 'Production', '" + priya + "', '2026-08-01', '2026-08-03', 'seed', 'PROJ-31'),"
                + " ('PROJ-32', 'Fixture', 'High', 'Resolved', 'Staging', '" + priya + "', '2026-08-01', '2026-08-03', 'seed', 'PROJ-32')");

        api.exec("INSERT INTO support_tickets (key, title, priority, person_id, status, opened_on, resolved_on, source, external_id)"
                + " VALUES ('PROJ-33', 'Fixture', 'High', '" + priya + "', 'Resolved', '2026-08-01', '2026-08-02', 'jira', 'PROJ-33'),"
                + " ('PROJ-34', 'Fixture', 'Low', '" + priya + "', 'Resolved', '2026-08-01', '2026-08-02', 'jira', 'PROJ-34')");

        JsonObject sources = api.queryOne("SELECT (SELECT count(*) FROM bugs_current WHERE fixed_by_id = '" + priya + "'"
                + " AND environment = 'Production' AND resolved_on BETWEEN '2026-07-01' AND '2026-09-30') AS bugs,"
                + " (SELECT count(*) FROM support_tickets_current WHERE person_id = '" + priya + "' AND priority = 'High'"
                + " AND resolved_on BETWEEN '2026-07-01' AND '2026-09-30') AS tickets,"
                + " (SELECT count(*) FROM visits WHERE person_id = '" + priya + "' AND purpose = 'Escalation' AND reported_on IS NOT NULL"
                + " AND from_on BETWEEN '2026-07-01' AND '2026-09-30') AS visits");

        int after = count(inputs(priya), "prod_escapes_handled");

        // the Staging bug and the Low ticket are left out; each counted row once
        assertEquals(sources.getInteger("bugs") + sources.getInteger("tickets") + sources.getInteger("visits"), after, sources.encode());

        assertTrue(after > before, "the Production bug and the High ticket count");
    }

    /** Change culture-values-real-stack, task 4.3: confirmed untracked and proactive-fix items; retired keys gone. */
    @Test
    void confirmedExtraMileImpactCountsOnlyConfirmedItems() throws Exception
    {
        String priya = seedPerson("ps");

        JsonObject inputs = inputs(priya);

        assertFalse(inputs.containsKey("kudos_received"), "kudos count in Cross-component work & kudos");

        assertFalse(inputs.containsKey("incidents_handled"), "replaced by PROD escapes");

        int before = count(inputs, "confirmed_extra_mile_impact");

        extra(priya, "untracked", "confirmed");
        extra(priya, "proactivefix", "confirmed");
        extra(priya, "untracked", "pending");
        extra(priya, "midsprint", "confirmed");

        assertEquals(before + 2, count(inputs(priya), "confirmed_extra_mile_impact"));
    }

    private static String seedPerson(String key) throws Exception
    {
        return api.queryOne("SELECT id::text AS id FROM people WHERE source = 'seed' AND external_id = '" + key + "'").getString("id");
    }

    private static JsonObject inputs(String person) throws Exception
    {
        return (JsonObject) ResultGuard.unguard(TestApi.await(calc().get("people.cultureInputs",
                new JsonObject().put("person", person).put("period", "q:2026-Q3"))));
    }

    /** A fresh service: the shared one caches results across the inserts of a test. */
    private static CalcService calc()
    {
        return new CalcService(api.sql(), PulseClock.of(Clock.systemUTC(), "2026-09-28", false), FormulaRegistry.discover());
    }

    private static int late(String person) throws Exception
    {
        return count(inputs(person), "one_on_one_actions_overdue");
    }

    private static int count(JsonObject inputs, String key)
    {
        JsonObject p = inputs.getJsonObject(key);

        return p == null || !(p.getValue("raw") instanceof Number n) ? 0 : n.intValue();
    }

    private static void action(String person, String owner, String due, boolean done, String updated) throws Exception
    {
        String ownerId = "own".equals(owner) ? "(SELECT user_id FROM people WHERE id = '" + person + "')"
                : "(SELECT id FROM users WHERE id IS DISTINCT FROM (SELECT user_id FROM people WHERE id = '" + person + "') LIMIT 1)";

        api.exec("INSERT INTO one_on_one_actions (one_on_one_id, person_id, text, owner_id, due_on, done, updated_at)"
                + " SELECT o.id, '" + person + "', 'Fixture', " + ownerId + ", '" + due + "', " + done + ", '" + updated + " 12:00+05:30'"
                + " FROM one_on_ones o WHERE o.person_id = '" + person + "' ORDER BY o.held_on DESC LIMIT 1");
    }

    private static void extra(String person, String kind, String state) throws Exception
    {
        api.exec("INSERT INTO extra_items (detection_key, person_id, kind, ref, title, requested_by, detection_note, evidence_source,"
                + " occurred_on, is_done, state, decided_at) VALUES ('" + kind + ":" + state + ":" + java.util.UUID.randomUUID() + "', '"
                + person + "', '" + kind + "', 'PROJ-40', 'Fixture', 'Self-initiated', 'Fixture', 'Jira', '2026-08-04', true, '" + state
                + "', " + ("pending".equals(state) ? "NULL" : "now()") + ")");
    }

    @Test
    void noDisciplineOverrideOnTheSeed() throws Exception
    {
        String priya = api.queryOne("SELECT p.id::text AS id FROM people p JOIN users u ON u.id = p.user_id WHERE u.email = 'priya@pulse.demo'")
                .getString("id");

        Object override = ResultGuard.unguard(TestApi.await(calc.get("people.disciplineOverride", new JsonObject().put("person", priya))));

        assertNull(override);

        api.exec("INSERT INTO discipline_overrides (person_id, score, reason, set_by) SELECT '" + priya + "', 3.5, 'Covered on-call for two weeks.', "
                + "id FROM users WHERE email = 'rahul@pulse.demo'");

        calc.invalidate(CultureInputsFormulas.OVERRIDES);

        JsonObject set = (JsonObject) ResultGuard.unguard(TestApi.await(calc.get("people.disciplineOverride", new JsonObject().put("person", priya))));

        assertEquals(3.5, set.getDouble("score"));

        assertEquals("Covered on-call for two weeks.", set.getString("reason"));
    }
}
