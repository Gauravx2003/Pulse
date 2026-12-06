package com.pulse.modules.rules;

import com.pulse.calc.core.RuleCatalogue;
import com.pulse.calc.core.SnapshotStore;
import com.pulse.testsupport.RoleMatrix;
import com.pulse.testsupport.TestApi;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.client.HttpResponse;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import java.util.Map;
import java.util.Set;

import static com.pulse.testsupport.TestApi.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Spec platform/rules-thresholds (task 5.2), through the real server with the demo seed. */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class RulesRoutesTest
{
    private static final int PORT = 18_150;

    private static TestApi api;

    private static TestApi.Session admin;

    @BeforeAll
    static void start() throws Exception
    {
        api = TestApi.start(PORT, null);

        admin = RoleMatrix.session(api, RoleMatrix.ADMIN);
    }

    @AfterAll
    static void stop() throws Exception
    {
        if (api != null)
        {
            api.close();
        }
    }

    private static int version() throws Exception
    {
        return api.get("/api/v1/rules/groups", admin).bodyAsJsonObject().getInteger("version");
    }

    private static HttpResponse<Buffer> save(String group, JsonObject values) throws Exception
    {
        return api.put("/api/v1/rules/groups/" + group, admin, new JsonObject().put("values", values).put("version", version()));
    }

    private static JsonObject rulesInForce() throws Exception
    {
        return await(SnapshotStore.currentRules(api.sql())).getJsonObject("rules");
    }

    // ------------------------------------------------------------------ access

    @Test
    @Order(1)
    void onlyRuleEditorsSeeRules() throws Exception
    {
        RoleMatrix.assertRoleMatrix(api, "GET /api/v1/rules/groups", Map.of(
                RoleMatrix.ADMIN, 200,
                RoleMatrix.MANAGER, 403,
                RoleMatrix.EMPLOYEE, 403,
                RoleMatrix.PEER, 403));

        RoleMatrix.assertRoleMatrix(api, "GET /api/v1/rules/groups/appraisal_standards", Map.of(
                RoleMatrix.ADMIN, 200,
                RoleMatrix.MANAGER, 403,
                RoleMatrix.EMPLOYEE, 403,
                RoleMatrix.PEER, 403));
    }

    // ------------------------------------------------------------------ defaults

    @Test
    @Order(2)
    void freshInstallEqualsDocumentedDefaults() throws Exception
    {
        JsonObject seeded = api.queryOne("SELECT rule_set FROM rule_versions WHERE version = 2").getJsonObject("rule_set");

        // the working-day window came after the seed (change jira-derived-hours): it reads its default
        assertFalse(seeded.containsKey("workday"), "the seeded rule set predates the working-day window");
        assertEquals(RuleCatalogue.defaults(), RuleCatalogue.withDefaults(seeded),
                "the seeded rule set must equal the catalogue defaults, with later rules at their default");

        // change tfs-live-connector (S101): version 2 moves the two PR defaults S100 wrote as version 1
        JsonObject s101 = api.queryOne("SELECT diff, reason FROM rule_versions WHERE version = 2");

        assertEquals(new JsonObject().put("before", 2).put("after", 1), s101.getJsonObject("diff").getJsonObject("prMinAppr"));
        // change tfs-build-attribution-and-pr-cleanup (task 3.1): S101's pattern is now the previous default, which a
        // rule set still holding it reads as the current one (RuleCatalogue.withDefaults)
        assertEquals(RuleCatalogue.PR_TITLE_PREVIOUS, s101.getJsonObject("diff").getJsonObject("prTitle").getString("after"));
        assertEquals(Set.of("prMinAppr", "prTitle"), s101.getJsonObject("diff").fieldNames(), "nothing else moved");
        assertEquals(2, api.queryOne("SELECT rule_set FROM rule_versions WHERE version = 1").getJsonObject("rule_set")
                .getInteger("prMinAppr"), "version 1 is kept as S100 wrote it");
        assertEquals(1, api.queryOne("SELECT value FROM rules WHERE key = 'prMinAppr'").getInteger("value"),
                "the current value moved with it");

        JsonObject workday = rulesInForce().getJsonObject("workday");

        assertEquals(new JsonObject().put("start", "10:00").put("end", "18:00"), workday,
                "rules never changed: the working-day window is 10:00–18:00");

        JsonObject body = api.get("/api/v1/rules/groups", admin).bodyAsJsonObject();

        assertEquals(RuleCatalogue.groupKeys().size(), body.getJsonArray("groups").size(), "Admin sees every card");

        for (Object g : body.getJsonArray("groups"))
        {
            for (Object f : ((JsonObject) g).getJsonArray("fields"))
            {
                JsonObject field = (JsonObject) f;

                assertTrue(RulesService.same(field.getValue("default"), field.getValue("value")),
                        field.getString("path") + " equals its default");
            }
        }

        JsonObject att = RuleCatalogue.defaults().getJsonObject("att");

        assertEquals(3, att.getInteger("officeDays"));
        assertEquals(2, att.getInteger("notice"));
        assertEquals(7, att.getInteger("noticeLong"));
        assertEquals("10:30", att.getString("lateAfter"));
        assertEquals(3, att.getInteger("grace"));

        JsonObject appraisal = RuleCatalogue.defaults().getJsonObject("appraisal");

        assertEquals(new JsonObject().put("perf", 50).put("r360", 20).put("mgr", 20).put("disc", 10), appraisal.getJsonObject("w"));
        assertEquals(20, appraisal.getInteger("max"));
        assertEquals(12, appraisal.getInteger("budget"));
        assertEquals(6, appraisal.getInteger("minMonths"));
    }

    // ------------------------------------------------------------------ saving

    @Test
    @Order(3)
    void adminEditsAThresholdAndItIsInForceNextRequest() throws Exception
    {
        int before = version();

        HttpResponse<Buffer> res = save(RuleCatalogue.STALENESS, new JsonObject().put("staleDays", 3));

        assertEquals(200, res.statusCode(), res.bodyAsString());
        assertEquals(before + 1, res.bodyAsJsonObject().getInteger("version"));
        assertEquals(1, res.bodyAsJsonObject().getInteger("changed"));

        assertEquals(3, rulesInForce().getInteger("staleDays"), "the rule set CalcService reads uses 3");
        assertEquals(3, api.queryOne("SELECT (value #>> '{}')::int AS v FROM rules WHERE key = 'staleDays'").getInteger("v"));

        JsonObject audit = api.queryOne("SELECT summary FROM audit_log WHERE action = 'rules.changed' ORDER BY occurred_at DESC LIMIT 1")
                .getJsonObject("summary");

        assertEquals(new JsonObject().put("before", 2).put("after", 3), audit.getJsonObject("changes").getJsonObject("staleDays"));

        JsonObject lastChanged = res.bodyAsJsonObject().getJsonObject("lastChanged");

        assertEquals("Anita Desai", lastChanged.getJsonObject("actor").getString("name"), "each card shows who changed it");
    }

    @Test
    @Order(4)
    void indexWeightsMustTotal100() throws Exception
    {
        int before = version();

        HttpResponse<Buffer> res = save(RuleCatalogue.INDEX, new JsonObject()
                .put("weights.delivery", 35).put("weights.quality", 15).put("weights.culture", 25)
                .put("weights.okr", 15).put("weights.growth", 20));

        assertEquals(422, res.statusCode(), res.bodyAsString());
        assertEquals("weights_total", TestApi.error(res).getString("code"));
        assertEquals(110.0, TestApi.error(res).getDouble("total"));
        assertEquals(before, version(), "nothing was saved");

        HttpResponse<Buffer> ok = save(RuleCatalogue.INDEX, new JsonObject()
                .put("weights.delivery", 30).put("weights.growth", 15));

        assertEquals(200, ok.statusCode(), ok.bodyAsString());
        assertEquals(100.0, ok.bodyAsJsonObject().getDouble("total"));

        HttpResponse<Buffer> culture = save(RuleCatalogue.CULTURE, new JsonObject().put("vw.0", 30));

        assertEquals(422, culture.statusCode(), "culture value weights must total 100 too");
    }

    @Test
    @Order(5)
    void valuesAreCheckedAgainstTheirRangeAndType() throws Exception
    {
        HttpResponse<Buffer> range = save(RuleCatalogue.STALENESS, new JsonObject().put("staleDays", 9));

        assertEquals(400, range.statusCode());
        assertEquals("values.staleDays", TestApi.error(range).getString("field"));

        HttpResponse<Buffer> type = save(RuleCatalogue.STALENESS, new JsonObject().put("nudge", "yes"));

        assertEquals(400, type.statusCode());

        HttpResponse<Buffer> whole = save(RuleCatalogue.STALENESS, new JsonObject().put("staleDays", 2.5));

        assertEquals(400, whole.statusCode());

        HttpResponse<Buffer> other = save(RuleCatalogue.STALENESS, new JsonObject().put("under", 50));

        assertEquals(400, other.statusCode(), "a rule of another card is refused");
        assertEquals("values.under", TestApi.error(other).getString("field"));

        for (String bad : new String[] {"25:00", "10:60", "9:5", "half past ten", ""})
        {
            HttpResponse<Buffer> late = save(RuleCatalogue.ATTENDANCE, new JsonObject().put("att.lateAfter", bad));

            assertEquals(400, late.statusCode(), bad);
            assertEquals("values.att.lateAfter", TestApi.error(late).getString("field"));
        }

        HttpResponse<Buffer> late = save(RuleCatalogue.ATTENDANCE, new JsonObject().put("att.lateAfter", "9:45"));

        assertEquals(200, late.statusCode(), late.bodyAsString());
        assertEquals("09:45", rulesInForce().getJsonObject("att").getString("lateAfter"));
    }

    /** Change tfs-live-connector, task 6.1: the PR card's launch defaults and the description headings list. */
    @Test
    @Order(3)
    void thePrCardHasTheLaunchDefaultsAndAnEditableHeadingsList() throws Exception
    {
        JsonObject card = api.get("/api/v1/rules/groups/" + RuleCatalogue.PR_STANDARD, admin).bodyAsJsonObject();

        Map<String, Object> values = new java.util.HashMap<>();

        card.getJsonArray("fields").forEach(f -> values.put(((JsonObject) f).getString("path"), ((JsonObject) f).getValue("value")));

        assertEquals(1, values.get("prMinAppr"));
        assertEquals(10, values.get("prMinSample"));
        assertEquals(new JsonArray().add("summary|problem"), values.get("prDescHeadings"));
        assertEquals(RuleCatalogue.PR_TITLE_DEFAULT, values.get("prTitle"));

        HttpResponse<Buffer> empty = save(RuleCatalogue.PR_STANDARD, new JsonObject().put("prDescHeadings", new JsonArray()));

        assertEquals(400, empty.statusCode(), "an empty list: turn the description check off instead");
        assertEquals("values.prDescHeadings", TestApi.error(empty).getString("field"));

        HttpResponse<Buffer> blank = save(RuleCatalogue.PR_STANDARD,
                new JsonObject().put("prDescHeadings", new JsonArray().add("summary").add(" | ")));

        assertEquals(400, blank.statusCode(), "an entry with no heading");

        HttpResponse<Buffer> sample = save(RuleCatalogue.PR_STANDARD, new JsonObject().put("prMinSample", 51));

        assertEquals(400, sample.statusCode(), "the minimum sample is 0–50");

        HttpResponse<Buffer> ok = save(RuleCatalogue.PR_STANDARD, new JsonObject()
                .put("prDescHeadings", new JsonArray().add(" Summary | Problem ").add("How it was tested")));

        assertEquals(200, ok.statusCode(), ok.bodyAsString());
        assertEquals(new JsonArray().add("summary|problem").add("how it was tested"), rulesInForce().getJsonArray("prDescHeadings"),
                "stored trimmed and in lower case");

        HttpResponse<Buffer> back = save(RuleCatalogue.PR_STANDARD,
                new JsonObject().put("prDescHeadings", new JsonArray().add("summary|problem")));

        assertEquals(200, back.statusCode(), back.bodyAsString());
    }

    @Test
    @Order(6)
    void unsafeTitlePatternsAreRejectedWithAnExplanation() throws Exception
    {
        for (String unsafe : new String[] {"^(a+)+$", "(\\w+\\s?)*$", "^(x+x+)+y", "^(a|a)*$", "^(a|aa)+$"})
        {
            HttpResponse<Buffer> res = save(RuleCatalogue.PR_STANDARD, new JsonObject().put("prTitle", unsafe));

            assertEquals(422, res.statusCode(), unsafe + ": " + res.bodyAsString());
            assertEquals("unsafe_pattern", TestApi.error(res).getString("code"));
            assertFalse(TestApi.error(res).getString("message").isBlank(), "the refusal explains why");
        }

        HttpResponse<Buffer> invalid = save(RuleCatalogue.PR_STANDARD, new JsonObject().put("prTitle", "^(feat"));

        assertEquals(422, invalid.statusCode());

        HttpResponse<Buffer> tooLong = save(RuleCatalogue.PR_STANDARD, new JsonObject().put("prTitle", "a".repeat(201)));

        assertEquals(400, tooLong.statusCode(), "the pattern is length-limited");

        String safe = RuleCatalogue.PR_TITLE_DEFAULT.replace("{10,72}", "{10,60}");

        HttpResponse<Buffer> ok = save(RuleCatalogue.PR_STANDARD, new JsonObject().put("prTitle", safe));

        assertEquals(200, ok.statusCode(), ok.bodyAsString());
        assertNull(SafeRegex.problem(RuleCatalogue.PR_TITLE_DEFAULT), "the default standard is safe");
    }

    @Test
    @Order(7)
    void aStaleVersionIsRefused() throws Exception
    {
        int current = version();

        HttpResponse<Buffer> res = api.put("/api/v1/rules/groups/" + RuleCatalogue.UTILIZATION, admin,
                new JsonObject().put("values", new JsonObject().put("under", 55)).put("version", current - 1));

        assertEquals(409, res.statusCode());
        assertEquals(current, TestApi.error(res).getInteger("currentVersion"));
    }

    @Test
    @Order(8)
    void historyShowsActorTimeAndChangedValues() throws Exception
    {
        save(RuleCatalogue.UTILIZATION, new JsonObject().put("under", 55));
        save(RuleCatalogue.UTILIZATION, new JsonObject().put("under", 50).put("over", 130));

        JsonArray items = api.get("/api/v1/rules/groups/" + RuleCatalogue.UTILIZATION + "/history", admin)
                .bodyAsJsonObject().getJsonArray("items");

        assertEquals(2, items.size());

        JsonObject newest = items.getJsonObject(0);

        assertEquals("Anita Desai", newest.getJsonObject("actor").getString("name"));
        assertNotNull(newest.getString("at"));
        assertEquals(2, newest.getJsonArray("changes").size());
        assertEquals(new JsonObject().put("path", "under").put("label", "Under below").put("before", 55).put("after", 50),
                newest.getJsonArray("changes").getJsonObject(0));
    }

    @Test
    @Order(9)
    void aRuleEditDoesNotAlterAStoredSnapshot() throws Exception
    {
        int ruleVersion = version();
        JsonObject result = new JsonObject().put("stale", 4);

        await(SnapshotStore.freeze(api.sql(), SnapshotStore.PERIOD, "s:S99", ruleVersion, new JsonObject(), result, null));

        assertEquals(200, save(RuleCatalogue.STALENESS, new JsonObject().put("staleDays", 4)).statusCode());

        JsonObject snapshot = await(SnapshotStore.find(api.sql(), SnapshotStore.PERIOD, "s:S99"));

        assertEquals(ruleVersion, snapshot.getInteger("ruleVersion"));
        assertEquals(result, snapshot.getJsonObject("result"));
        assertTrue(version() > ruleVersion);
    }

    @Test
    @Order(10)
    void appraisalStandardsAreValidatedToo() throws Exception
    {
        HttpResponse<Buffer> total = save(RuleCatalogue.APPRAISAL, new JsonObject().put("appraisal.w.perf", 60));

        assertEquals(422, total.statusCode());
        assertEquals("weights_total", TestApi.error(total).getString("code"));

        HttpResponse<Buffer> bands = save(RuleCatalogue.APPRAISAL, new JsonObject().put("appraisal.bands.0.hi", 25));

        assertEquals(422, bands.statusCode(), "a band above the cap is refused");

        HttpResponse<Buffer> ok = save(RuleCatalogue.APPRAISAL, new JsonObject().put("appraisal.budget", 10.5));

        assertEquals(200, ok.statusCode(), ok.bodyAsString());
    }

    @Test
    @Order(11)
    void resetRestoresEveryDefaultAsANewAuditedVersion() throws Exception
    {
        JsonObject preview = api.get("/api/v1/rules/reset", admin).bodyAsJsonObject();

        int changes = preview.getInteger("changes");

        assertTrue(changes >= 5, "the confirmation names how many values change: " + preview.encode());

        int before = preview.getInteger("version");

        HttpResponse<Buffer> res = api.post("/api/v1/rules/reset", admin, new JsonObject().put("version", before));

        assertEquals(200, res.statusCode(), res.bodyAsString());
        assertEquals(before + 1, res.bodyAsJsonObject().getInteger("version"));
        assertEquals(changes, res.bodyAsJsonObject().getInteger("changes"));

        assertEquals(RuleCatalogue.defaults(), rulesInForce(), "every rule is back at its default");

        JsonObject audit = api.queryOne("SELECT summary FROM audit_log WHERE action = 'rules.reset' ORDER BY occurred_at DESC LIMIT 1")
                .getJsonObject("summary");

        assertEquals(4, audit.getJsonObject("changes").getJsonObject("staleDays").getInteger("before"), "the old value is kept");
        assertEquals(0, api.get("/api/v1/rules/reset", admin).bodyAsJsonObject().getInteger("changes"));
    }

    /** Change jira-derived-hours, spec "Working-day window": a valid window is a new audited version; end before start is refused. */
    @Test
    @Order(12)
    void theWorkingDayWindowIsATimeRangeEndingAfterItsStart() throws Exception
    {
        int before = version();

        HttpResponse<Buffer> res = save(RuleCatalogue.STALENESS, new JsonObject()
                .put("workday.start", "9:30").put("workday.end", "18:30"));

        assertEquals(200, res.statusCode(), res.bodyAsString());
        assertEquals(before + 1, res.bodyAsJsonObject().getInteger("version"));
        assertEquals(2, res.bodyAsJsonObject().getInteger("changed"));
        assertEquals(new JsonObject().put("start", "09:30").put("end", "18:30"), rulesInForce().getJsonObject("workday"));

        JsonObject audit = api.queryOne("SELECT summary FROM audit_log WHERE action = 'rules.changed' ORDER BY occurred_at DESC LIMIT 1")
                .getJsonObject("summary");

        assertEquals(new JsonObject().put("before", "10:00").put("after", "09:30"),
                audit.getJsonObject("changes").getJsonObject("workday.start"));

        int saved = version();

        HttpResponse<Buffer> reversed = save(RuleCatalogue.STALENESS, new JsonObject()
                .put("workday.start", "18:00").put("workday.end", "10:00"));

        assertEquals(422, reversed.statusCode(), reversed.bodyAsString());
        assertEquals("workday_window", TestApi.error(reversed).getString("code"));
        assertEquals("values.workday.end", TestApi.error(reversed).getString("field"), "the message is on the window");
        assertEquals(saved, version(), "nothing was saved");
        assertEquals(new JsonObject().put("start", "09:30").put("end", "18:30"), rulesInForce().getJsonObject("workday"),
                "the previous version stays in force");

        HttpResponse<Buffer> empty = save(RuleCatalogue.STALENESS, new JsonObject().put("workday.end", "09:30"));

        assertEquals(422, empty.statusCode(), "an end equal to the start is refused too");

        HttpResponse<Buffer> bad = save(RuleCatalogue.STALENESS, new JsonObject().put("workday.start", "25:00"));

        assertEquals(400, bad.statusCode());
        assertEquals("values.workday.start", TestApi.error(bad).getString("field"));
    }

    /** Change jira-open-issue-flags, spec "Activity window": 30 days by default; 3 days is refused and nothing is saved. */
    @Test
    @Order(13)
    void theActivityWindowDefaultsTo30DaysAndRefusesThree() throws Exception
    {
        JsonObject seeded = api.queryOne("SELECT rule_set FROM rule_versions WHERE version = 1").getJsonObject("rule_set");

        assertFalse(seeded.containsKey("activityDays"), "the seeded version 1 predates the activity window");
        assertEquals(30, RuleCatalogue.withDefaults(seeded).getInteger("activityDays"));
        assertEquals(30, rulesInForce().getInteger("activityDays"), "never changed: the default window");

        assertEquals(200, save(RuleCatalogue.STALENESS, new JsonObject().put("activityDays", 45)).statusCode());
        assertEquals(45, rulesInForce().getInteger("activityDays"));

        int saved = version();

        HttpResponse<Buffer> tooShort = save(RuleCatalogue.STALENESS, new JsonObject().put("activityDays", 3));

        assertEquals(400, tooShort.statusCode(), tooShort.bodyAsString());
        assertEquals("values.activityDays", TestApi.error(tooShort).getString("field"), "the message is on the field");
        assertEquals(saved, version(), "nothing was saved");
        assertEquals(45, rulesInForce().getInteger("activityDays"), "the previous version stays in force");

        assertEquals(400, save(RuleCatalogue.STALENESS, new JsonObject().put("activityDays", 366)).statusCode());
    }

    /**
     * Change jira-hygiene-and-slippage 2.2, spec "Jira hygiene thresholds" and "Jira hygiene Discipline rules": the
     * defaults, a WIP limit of 1 refused, and a major cut-off below the minor one refused with the message on the field.
     */
    @Test
    @Order(15)
    void theJiraHygieneGroupHasItsDefaultsAndRefusesBadCutOffs() throws Exception
    {
        JsonObject seeded = api.queryOne("SELECT rule_set FROM rule_versions WHERE version = 1").getJsonObject("rule_set");

        assertFalse(seeded.containsKey("hygiene"), "the seeded version 1 predates the Jira hygiene group");

        JsonObject hygiene = rulesInForce().getJsonObject("hygiene");

        assertEquals(30, hygiene.getInteger("windowDays"));
        assertEquals(1, hygiene.getInteger("startGraceDays"));
        assertEquals(3, hygiene.getInteger("wipLimit"));
        assertEquals(60, hygiene.getInteger("burstSeconds"));
        assertEquals(3, hygiene.getInteger("burstIssues"));
        assertEquals(3, hygiene.getInteger("minor"));
        assertEquals(6, hygiene.getInteger("major"));
        assertTrue(hygiene.getBoolean("inDiscipline"));

        assertEquals(200, save(RuleCatalogue.HYGIENE, new JsonObject().put("hygiene.wipLimit", 4)).statusCode());
        assertEquals(4, rulesInForce().getJsonObject("hygiene").getInteger("wipLimit"));

        int saved = version();

        HttpResponse<Buffer> wip = save(RuleCatalogue.HYGIENE, new JsonObject().put("hygiene.wipLimit", 1));

        assertEquals(400, wip.statusCode(), wip.bodyAsString());
        assertEquals("values.hygiene.wipLimit", TestApi.error(wip).getString("field"));

        HttpResponse<Buffer> cutOffs = save(RuleCatalogue.HYGIENE, new JsonObject()
                .put("hygiene.minor", 3).put("hygiene.major", 2));

        assertEquals(422, cutOffs.statusCode(), cutOffs.bodyAsString());
        assertEquals("hygiene_cutoffs", TestApi.error(cutOffs).getString("code"));
        assertEquals("values.hygiene.major", TestApi.error(cutOffs).getString("field"), "the message is on the field");
        assertEquals(saved, version(), "nothing was saved");
        assertEquals(6, rulesInForce().getJsonObject("hygiene").getInteger("major"), "the previous version stays in force");

        assertEquals(200, save(RuleCatalogue.HYGIENE, new JsonObject().put("hygiene.minor", 6)).statusCode(),
                "major equal to minor is allowed");
    }

    /**
     * Change phase-dwell-time-tracker 1.3, spec platform/rules-thresholds "Phase wait thresholds": both thresholds
     * default to 2 working days, also for the seeded version 1, and a review wait of 0 is refused on the field with
     * the previous version kept.
     */
    @Test
    @Order(16)
    void thePhaseWaitThresholdsDefaultToTwoDaysAndRefuseZero() throws Exception
    {
        JsonObject seeded = api.queryOne("SELECT rule_set FROM rule_versions WHERE version = 1").getJsonObject("rule_set");

        assertFalse(seeded.containsKey("reviewWaitAlertDays"), "the seeded version 1 predates the phase wait thresholds");
        assertEquals(2, RuleCatalogue.withDefaults(seeded).getInteger("reviewWaitAlertDays"));
        assertEquals(2, RuleCatalogue.withDefaults(seeded).getInteger("qaWaitAlertDays"));
        assertEquals(2, rulesInForce().getInteger("reviewWaitAlertDays"), "never changed: the default");
        assertEquals(2, rulesInForce().getInteger("qaWaitAlertDays"), "never changed: the default");

        assertEquals(200, save(RuleCatalogue.STALENESS, new JsonObject().put("qaWaitAlertDays", 4)).statusCode());
        assertEquals(4, rulesInForce().getInteger("qaWaitAlertDays"), "the edit applies on the next read");

        int saved = version();

        HttpResponse<Buffer> zero = save(RuleCatalogue.STALENESS, new JsonObject().put("reviewWaitAlertDays", 0));

        assertEquals(400, zero.statusCode(), zero.bodyAsString());
        assertEquals("values.reviewWaitAlertDays", TestApi.error(zero).getString("field"), "the message is on the field");
        assertEquals(saved, version(), "nothing was saved");
        assertEquals(2, rulesInForce().getInteger("reviewWaitAlertDays"), "the previous version stays in force");

        assertEquals(400, save(RuleCatalogue.STALENESS, new JsonObject().put("qaWaitAlertDays", 11)).statusCode());
    }

    /**
     * Change tfs-build-attribution-and-pr-cleanup, task 3.1: the PR card's new fields, the seeded boolean description
     * rule read back as a mode, the choices validated, and an invalid release pattern refused with 422.
     */
    @Test
    @Order(17)
    void theReviewSignalsDescriptionModesAndReleasePatternAreEditable() throws Exception
    {
        JsonObject seeded = api.queryOne("SELECT rule_set FROM rule_versions WHERE version = 1").getJsonObject("rule_set");

        assertEquals(Boolean.TRUE, seeded.getValue("prDesc"), "S100 stored the description check as a switch");

        JsonObject card = api.get("/api/v1/rules/groups/" + RuleCatalogue.PR_STANDARD, admin).bodyAsJsonObject();

        Map<String, JsonObject> fields = new java.util.HashMap<>();

        card.getJsonArray("fields").forEach(f -> fields.put(((JsonObject) f).getString("path"), (JsonObject) f));

        assertEquals("required", fields.get("prDesc").getValue("value"), "a stored true reads as required");
        assertEquals("off", fields.get("prDescTfs").getValue("value"));
        assertEquals("auto", fields.get("prReviewSignals").getValue("value"));
        assertEquals(5, fields.get("prReviewSignalsMinPrs").getValue("value"));
        assertEquals(RuleCatalogue.PR_RELEASE_DEFAULT, fields.get("prReleasePattern").getValue("value"));
        assertEquals(new JsonArray().add("master").add("main").add("dev"), fields.get("buildHealthBranches").getValue("value"));
        assertEquals(RuleCatalogue.CHOICE, fields.get("prReviewSignals").getString("type"));
        assertEquals(new JsonArray().add("auto").add("on").add("off"), fields.get("prReviewSignals").getJsonArray("options"));

        HttpResponse<Buffer> choice = save(RuleCatalogue.PR_STANDARD, new JsonObject().put("prReviewSignals", "sometimes"));

        assertEquals(400, choice.statusCode(), choice.bodyAsString());
        assertEquals("values.prReviewSignals", TestApi.error(choice).getString("field"));

        HttpResponse<Buffer> bool = save(RuleCatalogue.PR_STANDARD, new JsonObject().put("prDesc", true));

        assertEquals(400, bool.statusCode(), "a mode is saved, not a switch");

        HttpResponse<Buffer> invalid = save(RuleCatalogue.PR_STANDARD, new JsonObject().put("prReleasePattern", "(\\d+"));

        assertEquals(422, invalid.statusCode(), invalid.bodyAsString());
        assertEquals("values.prReleasePattern", TestApi.error(invalid).getString("field"));

        HttpResponse<Buffer> ok = save(RuleCatalogue.PR_STANDARD, new JsonObject()
                .put("prReviewSignals", "on").put("prDescTfs", "advisory").put("prReleasePattern", "\\b\\d+\\.\\d+\\b")
                .put("buildHealthBranches", new JsonArray().add(" Master ").add("release/10.0")));

        assertEquals(200, ok.statusCode(), ok.bodyAsString());

        JsonObject rules = rulesInForce();

        assertEquals("on", rules.getString("prReviewSignals"));
        assertEquals("advisory", rules.getString("prDescTfs"));
        assertEquals(new JsonArray().add("master").add("release/10.0"), rules.getJsonArray("buildHealthBranches"));

        HttpResponse<Buffer> back = save(RuleCatalogue.PR_STANDARD, new JsonObject()
                .put("prReviewSignals", "auto").put("prDescTfs", "off").put("prReleasePattern", RuleCatalogue.PR_RELEASE_DEFAULT)
                .put("buildHealthBranches", new JsonArray().add("master").add("main").add("dev")));

        assertEquals(200, back.statusCode(), back.bodyAsString());
    }

    // ------------------------------------------------------------------ closed periods

    @Test
    @Order(14)
    void anAdminRecalculatesEveryFrozenClosedPeriodWithAReason() throws Exception
    {
        api.exec("DELETE FROM calc_snapshots");

        // a closed sprint frozen from data that has changed since (a live connector re-mapped its history)
        api.exec("INSERT INTO calc_snapshots (kind, subject_key, rule_version, result) "
                + "SELECT 'period', 's:S42', max(version), '{\"work.sprintMetrics\": {\"stale\": \"frozen before the fix\"}}' "
                + "FROM rule_versions");

        JsonObject counts = api.get("/api/v1/rules/closed-periods", admin).bodyAsJsonObject();

        assertEquals(1, counts.getInteger("sprints"));
        assertEquals(0, counts.getInteger("quarters"));

        HttpResponse<Buffer> tooShort = api.post("/api/v1/rules/closed-periods/recalculate", admin,
                new JsonObject().put("reason", "fix"));

        assertEquals(422, tooShort.statusCode(), tooShort.bodyAsString());

        JsonObject done = api.post("/api/v1/rules/closed-periods/recalculate", admin,
                new JsonObject().put("reason", "Jira mapping v5 re-read the history")).bodyAsJsonObject();

        assertEquals(1, done.getInteger("recalculated"), done.encode());
        assertTrue(done.getJsonArray("skipped").isEmpty(), done.encode());

        JsonObject live = await(SnapshotStore.find(api.sql(), SnapshotStore.PERIOD, "s:S42"));

        assertFalse(live.getJsonObject("result").encode().contains("frozen before the fix"), "recomputed from today's data");
        assertNotNull(live.getJsonObject("result").getValue("work.sprintMetrics"));
        assertEquals("Jira mapping v5 re-read the history", live.getString("reason"));
        assertEquals(2, await(SnapshotStore.history(api.sql(), SnapshotStore.PERIOD, "s:S42")).size(), "the old snapshot is kept");
        assertEquals(1L, api.queryOne("SELECT count(*) AS n FROM audit_log WHERE action = 'calc.recalculated' "
                + "AND target_id = 's:S42'").getLong("n"));

        RoleMatrix.assertRoleMatrix(api, "GET /api/v1/rules/closed-periods", Map.of(
                RoleMatrix.ADMIN, 200,
                RoleMatrix.MANAGER, 403,
                RoleMatrix.EMPLOYEE, 403,
                RoleMatrix.PEER, 403));
    }
}
