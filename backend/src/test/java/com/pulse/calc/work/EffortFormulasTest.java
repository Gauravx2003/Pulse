package com.pulse.calc.work;

import com.pulse.calc.core.CalcService;
import com.pulse.calc.core.FormulaModule;
import com.pulse.calc.core.FormulaRegistry;
import com.pulse.calc.core.PulseClock;
import com.pulse.calc.core.ResultGuard;
import com.pulse.modules.work.WorkModule;
import com.pulse.platform.db.Db;
import com.pulse.platform.db.MigrationRunner;
import com.pulse.platform.db.ScriptCatalog;
import com.pulse.platform.db.SqlExecutor;
import com.pulse.platform.db.TestDb;
import com.pulse.testsupport.Oracle;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Tuple;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.pulse.platform.db.TestDb.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Task 11.1: the effort formulas through CalcService on a database holding the prototype's work data
 * and its extra-mile items, compared with the oracle's {@code monthStats} and the team view of
 * {@code pEffortTeam} for every person, sprint and month; and the detection of each kind of extra
 * work from events of the Track 2 tables.
 */
class EffortFormulasTest
{

    private static TestDb db;

    private static SqlExecutor owner;

    private static CalcService calc;

    private static Oracle oracle;

    private static Map<String, String> people;

    @BeforeAll
    static void setUp() throws Exception
    {
        db = TestDb.open();

        ScriptCatalog catalog = ScriptCatalog.load(EffortFormulasTest.class.getClassLoader(),
                ScriptCatalog.sourcesFor(List.of(new WorkModule())));

        await(MigrationRunner.migrate(db.ownerPool(), catalog));

        await(MigrationRunner.seed(db.ownerPool(), catalog, true));

        owner = new SqlExecutor(db.ownerPool());

        oracle = Oracle.start();

        PrototypeWork prototype = new PrototypeWork(oracle, owner);

        prototype.loadWork();

        prototype.loadExtraItems();

        people = prototype.people;

        List<FormulaModule> modules = new ArrayList<>(FormulaRegistry.discover().modules());

        prototype.replacePorts(modules);

        calc = new CalcService(new SqlExecutor(db.pool(Db.DEFAULT_APP_ROLE)),
                PulseClock.of(Clock.systemUTC(), "2026-09-28", false), FormulaRegistry.of(modules));
    }

    @AfterAll
    static void tearDown() throws Exception
    {
        if (oracle != null)
        {
            oracle.close();
        }

        if (db != null)
        {
            db.close();
        }
    }

    // ------------------------------------------------------------------ oracle

    @Test
    void effortMatchesMonthStatsForEveryPersonAndPeriod() throws Exception
    {
        int compared = 0;

        for (String id : people.keySet())
        {
            for (String period : periods())
            {
                String stats = "monthStats(person('" + id + "'),perOf('" + period + "'))";

                Object prototype = oracle.eval("(function(r){return {work:r.work,workAll:r.workAll,logged:r.logged,active:r.active,"
                        + "codeOnly:r.codeOnly,leave:r.leave,weekend:r.weekend,daysWorked:r.daysWorked,cover:r.cover,"
                        + "unplanned:r.unplanned,untracked:r.untracked,reviews:r.reviews,visitH:r.visitH,planned:r.planned,"
                        + "ptsConf:r.ptsConf,ptsPend:r.ptsPend,capped:r.capped,visitPts:r.visitPts,share:r.share}})(" + stats + ")");

                JsonObject port = effort(id, period);

                int items = port.getJsonArray("items").size();

                boolean planning = port.getBoolean("planning");

                int share = port.getInteger("share");

                for (String key : List.of("items", "planning", "requesters", "period", "untrackedPrs", "reviewsForOthers"))
                {
                    port.remove(key);
                }

                withoutFallback(period, (JsonObject) prototype, port);

                assertSame(id + " " + period, prototype, port);

                assertEquals(((Number) oracle.eval(stats + ".items.length")).intValue(), items, id + " " + period + " items");

                assertEquals(share >= 30, planning, id + " " + period + " planning signal");

                compared++;
            }
        }

        assertTrue(compared > 100, "every person and period: " + compared);
    }

    @Test
    void teamViewMatchesPEffortTeamForEveryPeriod() throws Exception
    {
        String ids = new JsonArray(new ArrayList<>(people.keySet())).encode();

        for (String period : periods())
        {
            // The KPIs and requester ranking of pEffortTeam() (app.js ~493-503) over the whole team.
            Object prototype = oracle.eval("(function(ids,per){var rows=ids.map(function(id){return monthStats(person(id),per)});"
                    + "var all=[];rows.forEach(function(r){all=all.concat(r.items)});"
                    + "var tl=rows.reduce(function(a,r){return a+r.logged},0),tu=rows.reduce(function(a,r){return a+r.unplanned+r.untracked},0);"
                    + "var src={};all.forEach(function(it){if(it.kind==='untracked'||it.kind==='reviews')return;var k=it.by;"
                    + "src[k]=src[k]||{n:0,h:0};src[k].n++;src[k].h+=it.hours});"
                    + "return {logged:tl,personDays:tl/S.rules.dayHours,share:tl?Math.round(tu/tl*100):0,items:all.length,"
                    + "done:all.filter(function(i){return i.done}).length,pending:all.filter(function(i){return i.state==='pending'}).length,"
                    + "requesters:Object.keys(src).sort(function(a,b){return src[b].h-src[a].h}).map(function(k){"
                    + "return {by:k,items:src[k].n,hours:src[k].h}})}})(" + ids + ",perOf('" + period + "'))");

            JsonObject port = (JsonObject) await(calc.get(EffortFormulas.TEAM, new JsonObject().put("team", "Platform").put("period", period)));

            assertEquals(people.size(), port.getJsonArray("people").size());

            port.remove("people");

            if (!period.startsWith("s:"))
            {
                // the share reads the fallback unplanned hours (effortFallsBackOutsideASprint), the prototype has none
                ((JsonObject) prototype).remove("share");

                port.remove("share");
            }

            assertSame("team " + period, prototype, port);
        }
    }

    @Test
    void cultureItemsCarryEveryItemOfTheQuarterWithItsPoints() throws Exception
    {
        for (String id : people.keySet())
        {
            JsonArray prototype = (JsonArray) oracle.eval("EXTRA.filter(function(it){return it.pid==='" + id + "'&&it.date>='2026-07-01'"
                    + "&&it.date<='2026-09-30'}).map(function(it){return JSON.stringify([it.state,+itemPts(it).toFixed(2),it.values])}).sort()");

            JsonArray port = (JsonArray) await(calc.get(EffortFormulas.CULTURE_ITEMS,
                    new JsonObject().put("person", people.get(id)).put("period", "q:Q3")));

            List<String> ours = new ArrayList<>();

            for (Object item : port)
            {
                JsonObject x = (JsonObject) item;

                ours.add(new JsonArray().add(x.getString("state")).add(Double.parseDouble(Oracle.display(x.getDouble("points"), 2)))
                        .add(x.getJsonArray("values")).encode());
            }

            ours.sort(null);

            List<String> expected = new ArrayList<>();

            prototype.forEach(s -> expected.add(new JsonArray((String) s).encode()));

            assertEquals(expected.size(), ours.size(), id);

            for (int i = 0; i < ours.size(); i++)
            {
                assertSame(id + " item " + i, new JsonArray(expected.get(i)), new JsonArray(ours.get(i)));
            }
        }
    }

    // ------------------------------------------------------------------ detection

    @Test
    void everyKindOfExtraWorkIsDetectedFromEvents() throws Exception
    {
        String dev = people.get("dp");

        await(owner.execute("""
                INSERT INTO sprints (key, number, starts_on, work_ends_on, ends_on, external_id, source)
                VALUES ('S46', 46, '2026-11-02', '2026-11-13', '2026-11-15', 'S46', 'test')""", Tuple.tuple()));

        String midSprint = issue("PLAT-9001", "Rate-limit alerts per tenant", "Story", dev, "Done", null);

        event(midSprint, "sprint_change", null, "S46", "2026-11-04T11:04:00+05:30", "Rahul Nair");

        // work on it: a mid-sprint addition with 0 h is not offered
        worklog(midSprint, dev, "2026-11-05", 3);

        String takeover = issue("PLAT-9002", "Collector restart storm", "Story", dev, "In Progress", null);

        // taken over while In Progress (change culture-data-coverage: a To Do reassignment is planning)
        event(takeover, "transition", "To Do", "In Progress", "2026-11-04T10:00:00+05:30", "Kiran Rao");

        event(takeover, "assignee_change", people.get("kr"), dev, "2026-11-05T10:00:00+05:30", "Rahul Nair");

        issue("PLAT-9003", "Trap filter wildcard", "Bug", people.get("nj"), "In Progress", null);

        await(owner.execute("INSERT INTO commit_days (person_id, commit_date, commit_count, issue_keys) "
                + "VALUES ($1::uuid, '2026-11-06', 2, '{PLAT-9003}')", Tuple.of(dev)));

        await(owner.execute("""
                INSERT INTO pull_requests (number, tool, repo, title, author_id, status, opened_at, merged_at, lines_changed, source, external_id)
                VALUES ('#9004', 'GitHub', 'pulse-agent', 'CI cache script', $1::uuid, 'Completed', '2026-11-08T10:00:00+05:30',
                        '2026-11-09T15:00:00+05:30', 80, 'test', '#9004')""", Tuple.of(dev)));

        for (int i = 0; i < 6; i++)
        {
            String pr = await(owner.queryOne("""
                    INSERT INTO pull_requests (number, tool, repo, title, author_id, status, opened_at, lines_changed,
                                               first_review_hours, source, external_id)
                    VALUES ($1, 'GitHub', 'nms-core', 'Review me', $2::uuid, 'Completed', '2026-11-03T10:00:00+05:30', 50, 3, 'test', $1)
                    RETURNING id""", Tuple.of("#91" + i, people.get("am")))).getString("id");

            await(owner.execute("INSERT INTO pr_reviews (pull_request_id, reviewer_id, vote) VALUES ($1::uuid, $2::uuid, 'Approved')",
                    Tuple.of(pr, dev)));
        }

        await(owner.execute("""
                INSERT INTO support_tickets (key, title, customer, priority, person_id, how_taken, hours, status, opened_on, csat, source, external_id)
                VALUES ('SUP-9006', 'Collector CPU spikes', 'Acme Retail', 'Medium', $1::uuid, 'Self-picked from queue', 2, 'Resolved',
                        '2026-11-10', 4, 'test', 'SUP-9006')""", Tuple.of(dev)));

        await(owner.execute("""
                INSERT INTO bugs (key, title, severity, status, environment, origin_person_id, origin_ref, fixed_by_id, proactive,
                                  fixed, self_picked, reported_on, resolved_on, source, external_id)
                VALUES ('BUG-9007', 'Quota double count', 'Medium', 'Resolved', 'Staging', $1::uuid, 'PR #776', $2::uuid, true,
                        true, true, '2026-11-10', '2026-11-11', 'test', 'BUG-9007')""", Tuple.of(people.get("am"), dev)));

        issue("INC-9008", "Weekend ingestion outage", "Incident", dev, "Done", "2026-11-12");

        await(owner.execute("""
                INSERT INTO pull_requests (number, tool, repo, title, author_id, work_item_key, status, opened_at, merged_at,
                                           lines_changed, source, external_id)
                VALUES ('#9008', 'GitHub', 'nms-core', 'INC-9008 fix(ingestion): drain backlog', $1::uuid, 'INC-9008', 'Completed',
                        '2026-11-12T09:00:00+05:30', '2026-11-12T13:05:00+05:30', 40, 'test', '#9008')""", Tuple.of(dev)));

        JsonObject params = new JsonObject().put("person", dev).put("period", "m:2026-11");

        Map<String, JsonObject> found = byKind((JsonArray) await(calc.get(EffortFormulas.DETECTED, params)));

        assertEquals(Set.of("midsprint", "takeover", "help", "untracked", "reviews", "support", "proactivefix", "incident"),
                found.keySet());

        JsonObject added = found.get("midsprint");

        assertEquals("Jira changelog: Sprint field set to Sprint 46 on 4 Nov 11:04 (sprint started 2 Nov)", added.getString("detectionNote"));
        assertEquals("Rahul Nair · manager", added.getString("requestedBy"));
        assertEquals(List.of("Adaptability", "Agility in Execution"), added.getJsonArray("valuesCredited").getList());
        assertEquals(1.0, added.getDouble("points"), 1e-9);

        assertEquals("Jira changelog: assignee Kiran Rao → Dev Patel on 5 Nov", found.get("takeover").getString("detectionNote"));
        assertEquals("GitHub: 2 commits by Dev on branch PLAT-9003 (assignee Neha)", found.get("help").getString("detectionNote"));
        assertEquals("GitHub PR merged 9 Nov with no Jira key in branch, title or commits", found.get("untracked").getString("detectionNote"));
        assertEquals("GitHub: 6 reviews on PRs authored by others, median turnaround 3 h", found.get("reviews").getString("detectionNote"));
        assertEquals(0.5, found.get("reviews").getDouble("points"), 1e-9, "0.5 per 5 reviews");
        assertEquals(1.5, found.get("proactivefix").getDouble("points"), 1e-9);
        assertEquals("proactivefix:BUG-9007:" + dev, found.get("proactivefix").getString("detectionKey"), "keys are unchanged");
        assertEquals("support:SUP-9006:" + dev, found.get("support").getString("detectionKey"));
        assertFalse(found.get("proactivefix").getString("title").contains("code by"), "no code owner");
        assertEquals(2.0, found.get("incident").getDouble("points"), 1e-9);
        assertTrue(found.get("incident").getString("detectionNote").contains("PR #9008"));
        assertEquals(0.0, found.get("takeover").getDouble("points"), 1e-9, "no points until the work is done");

        // The Person tab counts and lists the same PRs, whether or not detection saved them as items.
        JsonObject month = (JsonObject) await(calc.get(EffortFormulas.EFFORT, params));

        JsonArray untracked = month.getJsonArray("untrackedPrs");

        assertEquals(1, untracked.size(), "one merged PR with no Jira key");
        assertEquals("#9004", untracked.getJsonObject(0).getString("number"));
        assertEquals("CI cache script", untracked.getJsonObject(0).getString("title"));
        assertEquals("2026-11-09", untracked.getJsonObject(0).getString("merged"));

        JsonArray reviewed = month.getJsonArray("reviewsForOthers");

        assertEquals(6, reviewed.size(), "one row per review on a teammate's PR");
        assertEquals("#910", reviewed.getJsonObject(0).getString("number"));
        assertEquals("Approved", reviewed.getJsonObject(0).getString("vote"));
        assertEquals("2026-11-03", reviewed.getJsonObject(0).getString("opened"));
        assertTrue(reviewed.stream().noneMatch(r -> "#9008".equals(((JsonObject) r).getString("number"))), "own PRs are not reviews for others");

        // An item already detected is not offered again.
        await(owner.execute("""
                INSERT INTO extra_items (detection_key, person_id, kind, ref, title, requested_by, detection_note, evidence_source, occurred_on)
                VALUES ($1, $2::uuid, 'midsprint', 'PLAT-9001', 'x', 'x', 'x', 'Jira', '2026-11-04')""",
                Tuple.of(added.getString("detectionKey"), dev)));

        calc.invalidate(EffortFormulas.EXTRA_ITEMS);

        assertFalse(byKind((JsonArray) await(calc.get(EffortFormulas.DETECTED, params))).containsKey("midsprint"));
    }

    // ------------------------------------------------------------------ bugs and support (bugs-support-live-redesign)

    /**
     * Spec work/effort-extra-mile (change bugs-support-live-redesign): a self-picked bug fix is one Proactive fix
     * and no took-over item; a resolved ticket planned in the sprint earns nothing, one in no sprint or self-picked
     * earns 1 point; a Support issue never earns a mid-sprint or took-over item; a bug fixed without being
     * self-picked, or closed without a fix, earns no Proactive fix. Anonymized keys, Person B is the seed's "nj".
     */
    @Test
    void selfPickedFixesAndExtraSupportTicketsAreCreditedOnce() throws Exception
    {
        String b = people.get("nj");

        String lead = people.get("kr");

        await(owner.execute("""
                INSERT INTO sprints (key, number, starts_on, work_ends_on, ends_on, external_id, source)
                VALUES ('S47', 47, '2026-11-16', '2026-11-27', '2026-11-29', 'S47', 'test')""", Tuple.tuple()));

        // picked from the pool: assignee empty -> B, by B, mid-sprint; then fixed by B
        String picked = sprintIssue("PROJ-1", "Bug", b);

        pick(picked, null, b, b, "2026-11-18T10:00:00+05:30");

        bug("PROJ-1", b, true, true, "2026-11-19");

        // assigned by the lead: a took-over item may apply, never a Proactive fix
        bug("PROJ-2", b, true, false, "2026-11-19");

        // closed as Duplicate: not fixed, no fixer
        bug("PROJ-3", null, false, false, "2026-11-19");

        // a Support issue added mid-sprint and handed to B: only the ticket rule applies
        String support = sprintIssue("PROJ-4", "Support", b);

        event(support, "sprint_change", null, "S47", "2026-11-18T11:00:00+05:30", "Lead");

        pick(support, lead, b, lead, "2026-11-18T11:05:00+05:30");

        ticket("PROJ-4", b, false, false, "2026-11-20");

        // planned in B's sprint at its start: no item
        ticket("PROJ-5", b, false, true, "2026-11-20");

        // self-picked though planned: an item
        ticket("PROJ-6", b, true, true, "2026-11-21");

        calc.invalidate(EffortFormulas.EXTRA_ITEMS);

        JsonArray found = (JsonArray) await(calc.get(EffortFormulas.DETECTED,
                new JsonObject().put("person", b).put("period", "m:2026-11")));

        Map<String, List<String>> byRef = new HashMap<>();

        found.forEach(i -> byRef.computeIfAbsent(((JsonObject) i).getString("ref"), k -> new ArrayList<>())
                .add(((JsonObject) i).getString("kind")));

        assertEquals(List.of("proactivefix"), byRef.get("PROJ-1"), "one Proactive fix, no took-over item");
        assertFalse(byRef.containsKey("PROJ-2"), "assigned by the lead: not self-picked");
        assertFalse(byRef.containsKey("PROJ-3"), "closed without a fix");
        assertEquals(List.of("support"), byRef.get("PROJ-4"), "in no plan: an Extra support ticket, no mid-sprint or took-over item");
        assertFalse(byRef.containsKey("PROJ-5"), "planned in the sprint");
        assertEquals(List.of("support"), byRef.get("PROJ-6"), "self-picked");

        JsonObject proactive = found.stream().map(JsonObject.class::cast).filter(i -> "PROJ-1".equals(i.getString("ref"))).findFirst()
                .orElseThrow();

        assertEquals(1.5, proactive.getDouble("points"), 1e-9);
        assertEquals("proactivefix:PROJ-1:" + b, proactive.getString("detectionKey"));
    }

    private static String sprintIssue(String key, String type, String assignee) throws Exception
    {
        return await(owner.queryOne("""
                INSERT INTO issues (key, summary, issue_type, status, assignee_id, sprint_id, story_points, estimate_hours,
                                    spent_hours, remaining_hours, started_on, source, external_id)
                VALUES ($1, $1, $2, 'Done', $3::uuid, (SELECT id FROM sprints WHERE key = 'S47'), 1, 2, 2, 0, '2026-11-18', 'test', $1)
                RETURNING id""", Tuple.of(key, type, assignee))).getString("id");
    }

    /** An assignee change from {@code from} (null: unassigned) to {@code to}, made by {@code actor}. */
    private static void pick(String issue, String from, String to, String actor, String at) throws Exception
    {
        await(owner.execute("""
                INSERT INTO issue_events (issue_id, occurred_at, kind, field, from_value, to_value, actor_id, actor_name, summary)
                VALUES ($1::uuid, $2, 'assignee_change', 'assignee', $3, $4, $5::uuid, 'Actor', 'assignee')""",
                Tuple.of(issue, OffsetDateTime.parse(at), from, to, actor)));
    }

    private static void bug(String key, String fixer, boolean fixed, boolean selfPicked, String resolved) throws Exception
    {
        await(owner.execute("""
                INSERT INTO bugs (key, title, severity, status, environment, assignee_id, fixed_by_id, fixed, self_picked,
                                  reported_on, resolved_on, source, external_id)
                VALUES ($1, $1, 'Medium', 'Resolved', 'Staging', $2::uuid, $2::uuid, $3, $4, '2026-11-17', $5, 'test', $1)""",
                Tuple.of(key, fixer == null ? people.get("nj") : fixer, fixed, selfPicked, LocalDate.parse(resolved))));
    }

    private static void ticket(String key, String person, boolean selfPicked, boolean planned, String resolved) throws Exception
    {
        await(owner.execute("""
                INSERT INTO support_tickets (key, title, priority, person_id, how_taken, status, opened_on, resolved_on, source,
                                             external_id, self_picked, sprint_planned)
                VALUES ($1, $1, 'Medium', $2::uuid, $3, 'Resolved', '2026-11-17', $4, 'test', $1, $5, $6)""",
                Tuple.of(key, person, selfPicked ? "Self-picked" : "Assigned", LocalDate.parse(resolved), selfPicked, planned)));
    }

    // ------------------------------------------------------------------ takeovers

    /**
     * Change culture-data-coverage: a takeover is a reassignment while In Progress or In Review, never a To Do
     * (triage) one, never back to someone who held the issue, never inside a bulk edit (the same actor reassigning
     * another issue within 60 seconds), and at most once per issue in the period.
     */
    @Test
    void onlyGenuineMidWorkTakeoversAreDetected() throws Exception
    {
        String me = people.get("am");

        String other = people.get("nj");

        String third = people.get("kr");

        // counted: In Progress, then taken over
        String started = looseIssue("TK-1", me);
        event(started, "transition", "To Do", "In Progress", "2026-10-05T10:00:00+05:30", "Actor TK");
        event(started, "assignee_change", other, me, "2026-10-06T10:00:00+05:30", "Actor TK1");

        // counted: In Review, then taken over
        String inReview = looseIssue("TK-2", me);
        event(inReview, "transition", "In Progress", "In Review", "2026-10-05T10:00:00+05:30", "Actor TK");
        event(inReview, "assignee_change", other, me, "2026-10-07T10:00:00+05:30", "Actor TK2");

        // not counted: still To Do (triage), and Done (record keeping)
        String todo = looseIssue("TK-3", me);
        event(todo, "assignee_change", null, me, "2026-10-08T10:00:00+05:30", "Actor TK3");
        String done = looseIssue("TK-4", me);
        event(done, "transition", "In QA", "Done", "2026-10-05T10:00:00+05:30", "Actor TK");
        event(done, "assignee_change", other, me, "2026-10-09T10:00:00+05:30", "Actor TK4");

        // not counted: bounced back to someone who held it
        String bounced = looseIssue("TK-5", me);
        event(bounced, "transition", "To Do", "In Progress", "2026-10-05T10:00:00+05:30", "Actor TK");
        event(bounced, "assignee_change", me, other, "2026-10-10T10:00:00+05:30", "Actor TK5");
        event(bounced, "assignee_change", other, me, "2026-10-12T10:00:00+05:30", "Actor TK5b");

        // not counted: a bulk edit, two issues reassigned by one actor 30 seconds apart
        for (String key : List.of("TK-6", "TK-7"))
        {
            String bulk = looseIssue(key, me);
            event(bulk, "transition", "To Do", "In Progress", "2026-10-05T10:00:00+05:30", "Actor TK");
            event(bulk, "assignee_change", other, me, "2026-10-14T10:00:" + ("TK-6".equals(key) ? "00" : "30") + "+05:30", "Actor Bulk");
        }

        // counted once: the same issue reassigned to the person twice (a duplicated changelog entry)
        String twice = looseIssue("TK-8", me);
        event(twice, "transition", "To Do", "In Progress", "2026-10-05T10:00:00+05:30", "Actor TK");
        event(twice, "assignee_change", other, me, "2026-10-15T10:00:00+05:30", "Actor TK8");
        event(twice, "assignee_change", third, me, "2026-10-16T10:00:00+05:30", "Actor TK8b");

        calc.invalidate(EffortFormulas.EXTRA_ITEMS);

        JsonArray found = (JsonArray) await(calc.get(EffortFormulas.DETECTED,
                new JsonObject().put("person", me).put("period", "m:2026-10")));

        List<String> takeovers = found.stream().map(JsonObject.class::cast).filter(i -> "takeover".equals(i.getString("kind")))
                .map(i -> i.getString("ref")).sorted().toList();

        assertEquals(List.of("TK-1", "TK-2", "TK-8"), takeovers);
    }

    /**
     * Change culture-data-coverage: a mid-sprint addition counts once per issue and never inside a bulk edit (the same
     * actor moving another issue's sprint within 60 seconds). Effort data quality: one with no work on it (0 h) is not
     * offered, one the person added themself is "Self-added", and an unlinked lowercase Jira name gets capitals.
     */
    @Test
    void midSprintAdditionsSkipBulkEditsAndCountOncePerIssue() throws Exception
    {
        String me = people.get("am");

        // the seeded sprint running on 2 Oct (started in September)
        String day = "2026-10-02";

        String key = await(owner.queryOne("SELECT key FROM sprints WHERE starts_on < $1 AND ends_on >= $1 ORDER BY starts_on LIMIT 1",
                Tuple.of(LocalDate.parse(day)))).getString("key");

        // counted: added alone after the sprint started
        String alone = looseIssue("MS-1", me);
        event(alone, "sprint_change", null, key, day + "T10:00:00+05:30", "Actor MS1");

        // not counted: a bulk move, two issues by one actor 20 seconds apart
        String bulkA = looseIssue("MS-2", me);
        String bulkB = looseIssue("MS-3", me);
        event(bulkA, "sprint_change", null, key, day + "T11:00:00+05:30", "Actor MSBulk");
        event(bulkB, "sprint_change", null, key, day + "T11:00:20+05:30", "Actor MSBulk");

        // counted once: the same issue's sprint set twice
        String twice = looseIssue("MS-4", me);
        event(twice, "sprint_change", null, key, day + "T12:00:00+05:30", "Actor MS4");
        event(twice, "sprint_change", null, key, day + "T15:00:00+05:30", "Actor MS4b");

        // not counted: added alone, but nothing was ever worked on it
        String idle = looseIssue("MS-5", me);
        event(idle, "sprint_change", null, key, day + "T16:00:00+05:30", "Actor MS5");

        // counted, Self-added: the person put it into the sprint themself
        String own = looseIssue("MS-6", me);
        await(owner.execute("""
                INSERT INTO issue_events (issue_id, occurred_at, kind, field, to_value, actor_id, actor_name, summary)
                VALUES ($1::uuid, $2, 'sprint_change', 'sprint_change', $3, $4::uuid, 'Own Name', 'sprint_change')""",
                Tuple.of(own, OffsetDateTime.parse(day + "T17:00:00+05:30"), key, me)));

        // counted, the lowercase display name of an unlinked Jira account with capitals
        String lower = looseIssue("MS-7", me);
        event(lower, "sprint_change", null, key, day + "T18:00:00+05:30", "actor seven");

        for (String issue : List.of(alone, bulkA, bulkB, twice, own, lower))
        {
            worklog(issue, me, day, 1);
        }

        calc.invalidate(EffortFormulas.EXTRA_ITEMS);

        JsonArray found = (JsonArray) await(calc.get(EffortFormulas.DETECTED,
                new JsonObject().put("person", me).put("period", "m:2026-10")));

        Map<String, String> added = new java.util.TreeMap<>();

        found.stream().map(JsonObject.class::cast).filter(i -> "midsprint".equals(i.getString("kind")))
                .filter(i -> i.getString("ref").startsWith("MS-")).forEach(i -> added.put(i.getString("ref"), i.getString("requestedBy")));

        assertEquals(List.of("MS-1", "MS-4", "MS-6", "MS-7"), List.copyOf(added.keySet()));
        assertEquals("Self-added", added.get("MS-6"));
        assertEquals("Actor Seven · teammate", added.get("MS-7"));
    }

    /**
     * Effort data quality: a Took over item the person reassigned to themself is "Self-picked" (left out of Who gives
     * unplanned work), one another person reassigned names them.
     */
    @Test
    void aTakeoverThePersonReassignedToThemselfIsSelfPicked() throws Exception
    {
        String me = people.get("am");

        String day = "2026-10-06";

        String own = looseIssue("TO-1", me);
        event(own, "transition", "To Do", "In Progress", day + "T09:00:00+05:30", "Kiran Rao");
        await(owner.execute("""
                INSERT INTO issue_events (issue_id, occurred_at, kind, field, from_value, to_value, actor_id, actor_name, summary)
                VALUES ($1::uuid, $2, 'assignee_change', 'assignee_change', $3, $4, $4::uuid, 'Own Name', 'assignee_change')""",
                Tuple.of(own, OffsetDateTime.parse(day + "T10:00:00+05:30"), people.get("kr"), me)));

        String given = looseIssue("TO-2", me);
        event(given, "transition", "To Do", "In Progress", day + "T09:00:00+05:30", "Kiran Rao");
        event(given, "assignee_change", people.get("kr"), me, day + "T14:00:00+05:30", "Actor TO2");

        calc.invalidate(EffortFormulas.EXTRA_ITEMS);

        Map<String, String> took = new java.util.TreeMap<>();

        ((JsonArray) await(calc.get(EffortFormulas.DETECTED, new JsonObject().put("person", me).put("period", "m:2026-10"))))
                .stream().map(JsonObject.class::cast).filter(i -> "takeover".equals(i.getString("kind")))
                .filter(i -> i.getString("ref").startsWith("TO-")).forEach(i -> took.put(i.getString("ref"), i.getString("requestedBy")));

        assertEquals(Map.of("TO-1", "Self-picked", "TO-2", "Actor TO2 · teammate"), took);
    }

    /**
     * Change risk-appetite-rm-confirmation, task 2.1 (spec work/effort-extra-mile "Risk Appetite candidate detection"):
     * an early blocker raised by the assignee before End Time (Dev) or the due date, a spike or POC issue and a refactor
     * PR are each a Risk Appetite candidate with its signal; a late flag, someone else's flag and a bare risk label are
     * not.
     */
    @Test
    void riskAppetiteCandidatesComeFromBlockersPocsAndRefactorPrsWithoutTheRiskLabel() throws Exception
    {
        String me = people.get("am");

        String other = people.get("kr");

        // blocked on 5 Nov, End Time (Dev) 10 Nov: early
        String early = riskIssue("RA-1", "Collector sync design", "Task", "In Progress", null, null, me);
        slippage(early, "2026-11-10T18:00:00+05:30");
        riskEvent(early, "transition", "status", "Blocked", "2026-11-05T11:00:00+05:30", me);

        // no End Time (Dev): an "is blocked by" link on 6 Nov before the due date of 20 Nov
        String linked = riskIssue("RA-2", "Tenant export", "Task", "In Progress", null, "2026-11-20", me);
        riskEvent(linked, "field_change", "Link", "This issue is blocked by PLAT-9", "2026-11-06T11:00:00+05:30", me);

        // blocked on 5 Nov after End Time (Dev) 4 Nov: too late
        String late = riskIssue("RA-3", "Late flag", "Task", "In Progress", null, null, me);
        slippage(late, "2026-11-04T18:00:00+05:30");
        riskEvent(late, "transition", "status", "Blocked", "2026-11-05T11:00:00+05:30", me);

        // someone else blocked it
        String theirs = riskIssue("RA-4", "Blocked by a teammate", "Task", "In Progress", null, "2026-11-20", me);
        riskEvent(theirs, "transition", "status", "Waiting for Customer", "2026-11-05T11:00:00+05:30", other);

        riskIssue("RA-5", "Evaluate a new trap parser", "Spike", "Done", "2026-11-12", null, me);
        riskIssue("RA-6", "POC: streaming ingest", "Task", "Done", "2026-11-13", null, me);

        // a bare risk label is not a signal any more
        String labelled = riskIssue("RA-7", "Ordinary task", "Task", "Done", "2026-11-13", null, me);
        await(owner.execute("UPDATE issues SET labels = ARRAY['risk'] WHERE id = $1::uuid", Tuple.of(labelled)));

        await(owner.execute("""
                INSERT INTO pull_requests (number, tool, repo, title, author_id, status, opened_at, merged_at, lines_changed, source, external_id)
                VALUES ('#9301', 'TFS', 'nms-core', 'PLAT-12 Refactor the poller loop', $1::uuid, 'Completed', '2026-11-08T10:00:00+05:30',
                        '2026-11-09T15:00:00+05:30', 80, 'test', '#9301'),
                       ('#9302', 'TFS', 'nms-core', 'PLAT-13 Add a column', $1::uuid, 'Completed', '2026-11-08T10:00:00+05:30',
                        '2026-11-09T15:00:00+05:30', 20, 'test', '#9302')""", Tuple.of(me)));

        calc.invalidate(EffortFormulas.EXTRA_ITEMS);

        Map<String, JsonObject> risks = new java.util.TreeMap<>();

        ((JsonArray) await(calc.get(EffortFormulas.DETECTED, new JsonObject().put("person", me).put("period", "m:2026-11"))))
                .stream().map(JsonObject.class::cast).filter(i -> Effort.RISK.equals(i.getString("kind")))
                .filter(i -> i.getString("ref").startsWith("RA-") || i.getString("ref").startsWith("PR #93"))
                .forEach(i -> risks.put(i.getString("signal") + " " + i.getString("ref"), i));

        assertEquals(List.of("blocker RA-1", "blocker RA-2", "poc RA-5", "poc RA-6", "refactor PR #9301"), List.copyOf(risks.keySet()));

        JsonObject blocked = risks.get("blocker RA-1");

        assertEquals("risk:blocker:RA-1:" + me, blocked.getString("detectionKey"));
        assertEquals("2026-11-05", blocked.getString("occurredOn"));
        assertEquals(List.of("Risk Appetite"), blocked.getJsonArray("valuesCredited").getList());
        assertTrue(blocked.getBoolean("isDone"));
        assertEquals(1.0, blocked.getDouble("points"), 1e-9);
        assertTrue(blocked.getString("detectionNote").contains("before End Time (Dev)"), blocked.getString("detectionNote"));
        assertTrue(risks.get("blocker RA-2").getString("detectionNote").contains("is blocked by PLAT-9"));
        assertTrue(risks.get("poc RA-6").getString("detectionNote").contains("summary"));
        assertEquals("TFS", risks.get("refactor PR #9301").getString("evidenceSource"));
    }

    private static String riskIssue(String key, String summary, String type, String status, String resolved, String due,
                                    String assignee) throws Exception
    {
        return await(owner.queryOne("""
                INSERT INTO issues (key, summary, issue_type, status, assignee_id, resolved_on, due_on, source, external_id)
                VALUES ($1, $2, $3, $4, $5::uuid, $6, $7, 'test', $1)
                RETURNING id""", Tuple.of(key, summary, type, status, assignee, resolved == null ? null : LocalDate.parse(resolved),
                due == null ? null : LocalDate.parse(due)))).getString("id");
    }

    private static void slippage(String issue, String firstEnd) throws Exception
    {
        await(owner.execute("INSERT INTO issue_slippage (issue_id, original_dev_end, current_dev_end) VALUES ($1::uuid, $2, $2)",
                Tuple.of(issue, OffsetDateTime.parse(firstEnd))));
    }

    private static void riskEvent(String issue, String kind, String field, String to, String at, String actor) throws Exception
    {
        await(owner.execute("""
                INSERT INTO issue_events (issue_id, occurred_at, kind, field, to_value, actor_id, actor_name, summary)
                VALUES ($1::uuid, $2, $3, $4, $5, $6::uuid, 'Actor', $3)""", Tuple.of(issue, OffsetDateTime.parse(at), kind, field, to, actor)));
    }

    /** An issue outside any sprint, assigned to {@code assignee}. */
    private static String looseIssue(String key, String assignee) throws Exception
    {
        return await(owner.queryOne("""
                INSERT INTO issues (key, summary, issue_type, status, assignee_id, source, external_id)
                VALUES ($1, $1, 'Task', 'In Progress', $2::uuid, 'test', $1)
                RETURNING id""", Tuple.of(key, assignee))).getString("id");
    }

    // ------------------------------------------------------------------ unplanned without a started sprint

    @Test
    void effortFallsBackOutsideASprint() throws Exception
    {
        String dev = people.get("kr");

        String other = people.get("nj");

        String bug = fallbackIssue("FB-1", "Bug", dev, "2026-12-07");

        event(bug, "created", null, null, "2026-12-07T10:00:00+05:30", "Reporter");

        // a story created mid-month and started that month is planned work
        String story = fallbackIssue("FB-2", "Story", dev, "2026-12-08");

        event(story, "created", null, null, "2026-12-04T10:00:00+05:30", "Reporter");

        String takenOver = fallbackIssue("FB-4", "Task", dev, "2026-12-01");

        event(takenOver, "created", null, null, "2026-11-20T10:00:00+05:30", "Reporter");

        event(takenOver, "transition", "To Do", "In Progress", "2026-12-01T10:00:00+05:30", "Kiran");

        event(takenOver, "assignee_change", other, dev, "2026-12-09T09:00:00+05:30", "Rahul Nair");

        // reassigned while still To Do: planned hand-over, not a takeover
        String handedOver = fallbackIssue("FB-5", "Task", dev, "2026-12-10");

        event(handedOver, "created", null, null, "2026-11-20T10:00:00+05:30", "Reporter");

        event(handedOver, "assignee_change", other, dev, "2026-12-09T09:00:00+05:30", "Rahul Nair");

        worklog(bug, dev, "2026-12-07", 3);
        worklog(story, dev, "2026-12-08", 2);
        worklog(takenOver, dev, "2026-12-08", 4);
        worklog(takenOver, dev, "2026-12-09", 1.5);
        worklog(handedOver, dev, "2026-12-10", 6);

        calc.invalidate(EffortFormulas.EXTRA_ITEMS);

        JsonObject month = effort("kr", "m:2026-12");

        JsonObject fallback = month.getJsonObject("unplannedFallback");

        assertEquals(3.0, fallback.getDouble(Effort.FALLBACK_REACTIVE), 1e-9);
        assertEquals(1.5, fallback.getDouble(Effort.FALLBACK_TAKEOVER), 1e-9, "from the takeover day on");

        // what the unplanned hours are, for the screen: each counted issue with its reason, hours, type and title
        JsonArray counted = fallback.getJsonArray("issues");

        assertEquals(List.of("FB-1", "FB-4"), counted.stream().map(o -> ((JsonObject) o).getString("key")).sorted().toList());

        JsonObject reactive = counted.stream().map(o -> (JsonObject) o).filter(o -> "FB-1".equals(o.getString("key"))).findFirst().orElseThrow();

        assertEquals(Effort.FALLBACK_REACTIVE, reactive.getString("reason"));
        assertEquals(3.0, reactive.getDouble("hours"), 1e-9);
        assertEquals("Bug", reactive.getString("issueType"));
        assertEquals("FB-1", reactive.getString("title"));
        // the fallback's 4.5 h, never more than the hours logged in the month
        double unplanned = Math.min(4.5, month.getDouble("logged"));

        assertEquals(unplanned, month.getDouble("unplanned"), 1e-9);
        assertEquals(Math.max(0, month.getDouble("logged") - unplanned - month.getDouble("untracked") - month.getDouble("reviews")
                - month.getDouble("visitH")), month.getDouble("planned"), 1e-9, "the story and the hand-over are planned");
        assertEquals(Effort.share(unplanned + month.getDouble("untracked"), month.getDouble("logged")), month.getInteger("share"));
        assertTrue(month.getInteger("share") <= 100);

        // a sprint period keeps the sprint-based items and has no fallback
        JsonObject sprint = effort("kr", "s:" + oracle.eval("SPRINTS[0].id"));

        assertFalse(sprint.containsKey("unplannedFallback"));
    }

    // ------------------------------------------------------------------ helpers

    /** Outside a sprint the unplanned hours are the fallback's, which the prototype does not have. */
    private static void withoutFallback(String period, JsonObject prototype, JsonObject port)
    {
        port.remove("unplannedFallback");

        if (!period.startsWith("s:"))
        {
            for (String key : List.of("unplanned", "planned", "share"))
            {
                prototype.remove(key);

                port.remove(key);
            }
        }
    }

    private static String fallbackIssue(String key, String type, String assignee, String started) throws Exception
    {
        return await(owner.queryOne("""
                INSERT INTO issues (key, summary, issue_type, status, assignee_id, story_points, estimate_hours, spent_hours,
                                    remaining_hours, started_on, source, external_id)
                VALUES ($1, $1, $2, 'In Progress', $3::uuid, 1, 8, 0, 0, $4, 'test', $1)
                RETURNING id""", Tuple.of(key, type, assignee, LocalDate.parse(started)))).getString("id");
    }

    private static void worklog(String issue, String person, String day, double hours) throws Exception
    {
        await(owner.execute("""
                INSERT INTO worklogs (person_id, issue_id, work_date, hours, source, external_id)
                VALUES ($1::uuid, $2::uuid, $3, $4, 'test', gen_random_uuid()::text)""",
                Tuple.of(person, issue, LocalDate.parse(day), hours)));
    }

    private static JsonObject effort(String id, String period) throws Exception
    {
        return ((JsonObject) await(calc.get(EffortFormulas.EFFORT, new JsonObject().put("person", people.get(id)).put("period", period))))
                .copy();
    }

    private static String issue(String key, String summary, String type, String assignee, String status, String resolved) throws Exception
    {
        return await(owner.queryOne("""
                INSERT INTO issues (key, summary, issue_type, status, assignee_id, sprint_id, story_points, estimate_hours,
                                    spent_hours, remaining_hours, started_on, resolved_on, source, external_id)
                VALUES ($1, $2, $3, $4, $5::uuid, (SELECT id FROM sprints WHERE key = 'S46'), 3, 8, 6, 0, '2026-11-03', $6,
                        'test', $1)
                RETURNING id""", Tuple.of(key, summary, type, status, assignee, resolved == null ? null : LocalDate.parse(resolved)))).getString("id");
    }

    private static void event(String issue, String kind, String from, String to, String at, String actor) throws Exception
    {
        await(owner.execute("""
                INSERT INTO issue_events (issue_id, occurred_at, kind, field, from_value, to_value, actor_name, summary)
                VALUES ($1::uuid, $2, $3, $3, $4, $5, $6, $3)""", Tuple.of(issue, OffsetDateTime.parse(at), kind, from, to, actor)));
    }

    private static Map<String, JsonObject> byKind(JsonArray items)
    {
        Map<String, JsonObject> out = new HashMap<>();

        items.forEach(item -> out.put(((JsonObject) item).getString("kind"), (JsonObject) item));

        return out;
    }

    private static List<String> periods()
    {
        List<String> out = new ArrayList<>();

        for (Object id : (JsonArray) oracle.eval("SPRINTS.map(function(s){return s.id})"))
        {
            out.add("s:" + id);
        }

        for (Object month : (JsonArray) oracle.eval("PER_MONTHS.map(function(m){return m[0]})"))
        {
            out.add("m:" + month);
        }

        return out;
    }

    /**
     * Equal member by member, numbers as shown with 2 decimals; a guarded "not applicable" equals null.
     */
    private static void assertSame(String where, Object prototype, Object port)
    {
        List<String> diffs = new ArrayList<>();

        diff("$", prototype, port, diffs);

        if (!diffs.isEmpty())
        {
            fail(where + ": " + String.join("; ", diffs));
        }
    }

    private static void diff(String path, Object expected, Object actual, List<String> diffs)
    {
        Object a = ResultGuard.isNotApplicable(actual) ? null : actual;

        if (expected instanceof Number e && a instanceof Number n)
        {
            if (!Oracle.display(e, 2).equals(Oracle.display(n, 2)))
            {
                diffs.add(path + ": prototype " + e + ", port " + n);
            }

            return;
        }

        if (expected instanceof JsonObject e && a instanceof JsonObject o)
        {
            if (!e.fieldNames().equals(o.fieldNames()))
            {
                diffs.add(path + ": keys " + e.fieldNames() + " vs " + o.fieldNames());

                return;
            }

            for (String key : e.fieldNames())
            {
                diff(path + "." + key, e.getValue(key), o.getValue(key), diffs);
            }

            return;
        }

        if (expected instanceof JsonArray e && a instanceof JsonArray o)
        {
            if (e.size() != o.size())
            {
                diffs.add(path + ": " + e.encode() + " vs " + o.encode());

                return;
            }

            for (int i = 0; i < e.size(); i++)
            {
                diff(path + "[" + i + "]", e.getValue(i), o.getValue(i), diffs);
            }

            return;
        }

        if (expected == null ? a != null : !expected.equals(a))
        {
            diffs.add(path + ": prototype " + expected + ", port " + a);
        }
    }
}
