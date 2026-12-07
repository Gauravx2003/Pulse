package com.pulse.calc.work;

import com.pulse.calc.core.RuleCatalogue;
import com.pulse.testsupport.Oracle;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Task 10.1: {@link PrStandard} against spec work/pull-requests and against the prototype oracle for
 * all 177 seeded pull requests, every person and every period (each month, each sprint and All),
 * under the default rules and an altered rule set: {@code prChecks}, {@code prScore}, {@code cmtClass},
 * {@code prStats} and the team aggregation of {@code prTeam}.
 */
class PrStandardTest
{

    private static Oracle oracle;

    @BeforeAll
    static void start() throws Exception
    {
        oracle = Oracle.start();
    }

    @AfterAll
    static void stop()
    {
        oracle.close();
    }

    @AfterEach
    void reset()
    {
        oracle.reset();
    }

    // ------------------------------------------------------------------ spec scenarios

    @Test
    void aTitleOfFixedStuffFails()
    {
        JsonObject rules = new JsonObject();

        assertFalse(PrStandard.titleOk("fixed stuff.", rules));
        assertTrue(PrStandard.titleOk("PLAT-2231 feat(ingestion): add per-tenant rate limit", rules));
        assertFalse(PrStandard.titleOk("PLAT-2231 feat(ingestion): add per-tenant rate limit.", rules), "no full stop");
    }

    /**
     * Change culture-data-coverage, task 2.2: the PR keyword classes match whole words of the title, branch, repository
     * or linked labels, ignoring case, with plurals as their singular.
     */
    @Test
    void keywordClassesMatchWholeWords()
    {
        assertFalse(PrStandard.automation(pr("Support decimal values in the grid", null, "core")), "decimal is not ci");
        assertTrue(PrStandard.automation(pr("Bump the agent", null, "QA Pipeline")), "repository");
        assertTrue(PrStandard.automation(pr("Bump the agent", "feature/ci-fix", "core")), "branch");
        assertTrue(PrStandard.automation(pr("Add deploy scripts", null, "core")), "plural");
        assertFalse(PrStandard.automation(pr("PROJ-1 Add the alarm grid", null, "core")));

        assertEquals("refactor", PrStandard.refactorPerf(pr("PROJ-1 refactor(alarms): split the rule loader", null, "core")));
        assertEquals("perf", PrStandard.refactorPerf(pr("ObserveOps 10.0.3 | PROJ-1 | Performance of the topology", null, "core")));
        assertEquals("perf", PrStandard.refactorPerf(pr("Cache the tenant map", null, "core")
                .put("workItemLabels", new JsonArray().add("Perf"))), "label");
        assertNull(PrStandard.refactorPerf(pr("Refactored nothing", null, "core")), "whole words only");

        assertTrue(PrStandard.tests(pr("Cache the tenant map", null, "core")
                .put("workItemLabels", new JsonArray().add("Automation-Testing"))), "label");
        assertTrue(PrStandard.tests(pr("PROJ-2 test: cover the loader", null, "core")));
        assertFalse(PrStandard.tests(pr("Fix the latest build", null, "core")), "latest is not test");
    }

    @Test
    void theTfsCultureFields()
    {
        JsonObject reviewer = new JsonObject().put("reviewerId", "b").put("vote", "Approved")
                .put("reviewedEpoch", 1_000L + 3 * 3600).put("comments", new JsonArray());

        JsonObject merged = new JsonObject().put("id", "1").put("authorId", "a").put("status", "Completed").put("repo", "core")
                .put("title", "PROJ-1 refactor(x): split the loader").put("workItemKey", "PROJ-1").put("buildPassed", false)
                .put("openedAt", "2026-09-01").put("openedEpoch", 1_000L).put("linesChanged", 80)
                .put("reviews", new JsonArray().add(reviewer));

        JsonObject tool = new JsonObject().put("id", "2").put("authorId", "a").put("status", "Completed").put("repo", "scripts")
                .put("title", "chore: add a deploy script").put("buildPassed", true)
                .put("openedAt", "2026-09-02").put("linesChanged", 40).put("reviews", new JsonArray());

        JsonObject feature = new JsonObject().put("id", "3").put("authorId", "a").put("status", "Completed").put("repo", "core")
                .put("title", "Add the alarm grid").put("openedAt", "2026-09-03").put("linesChanged", 40)
                .put("reviews", new JsonArray());

        JsonObject tested = new JsonObject().put("id", "4").put("authorId", "a").put("status", "Completed").put("repo", "core")
                .put("title", "Cache the tenant map").put("workItemKey", "PROJ-3")
                .put("workItemLabels", new JsonArray().add("Automation-Testing")).put("openedAt", "2026-09-04")
                .put("linesChanged", 40).put("reviews", new JsonArray());

        LocalDate from = LocalDate.parse("2026-09-01");

        LocalDate to = LocalDate.parse("2026-09-30");

        JsonObject author = PrStandard.person("a", List.of(merged, tool, feature, tested), from, to, new JsonObject());

        assertEquals(new JsonObject().put("judged", 2).put("clean", 1), author.getJsonObject("builds"));
        assertEquals(new JsonObject().put("refactor", 1), author.getJsonObject("kinds"));
        assertEquals(new JsonArray().add("core").add("scripts"), author.getJsonArray("repos"));
        assertEquals(2, author.getInteger("noWorkItem"));
        assertEquals(1, author.getInteger("automation"), "the deploy script; the feature with no work item is not automation");
        assertEquals(1, author.getInteger("tests"), "the linked issue's Automation-Testing label");
        assertNull(author.getValue("turnaround"), "the author reviewed nothing");

        assertEquals(3.0, PrStandard.person("b", List.of(merged, tool), from, to, new JsonObject()).getDouble("turnaround"));
    }

    private static JsonObject pr(String title, String branch, String repo)
    {
        return new JsonObject().put("title", title).put("sourceBranch", branch).put("repo", repo);
    }

    @Test
    void anOpenPrWithoutABuildIsPendingAndLeftOutOfTheScore()
    {
        JsonObject pr = new JsonObject().put("id", "#1").put("status", "Active").put("title", "PLAT-1 fix(x): handle empty tenants")
                .put("workItemKey", "PLAT-1").put("hasSummary", true).put("hasTesting", true).put("hasRisk", true)
                .put("linesChanged", 120).put("reviews", new JsonArray());

        JsonArray checks = PrStandard.checks(pr, new JsonObject());

        JsonObject build = checks.stream().map(c -> (JsonObject) c).filter(c -> "build".equals(c.getString("k"))).findFirst().orElseThrow();

        assertNull(build.getValue("ok"), "Pending");

        // Title, item, description and size pass; approvals, build and threads are Pending.
        assertEquals(1.0, PrStandard.score(pr, new JsonObject()), 1e-9);
    }

    /**
     * A team that leaves no review threads on TFS always passes the blocking-threads check: it is off by default for
     * TFS PRs (prThreadsTfs), so PR standard % is judged on the active checks only; GitHub PRs keep it (prThreads).
     */
    @Test
    void blockingThreadsAreOffForTfsByDefaultAndLeftOutOfTheScore()
    {
        JsonObject rules = RuleCatalogue.defaults();

        // a merged TFS PR with a failing title, nothing else wrong: 4 of 5 active checks pass, not 5 of 6
        JsonObject tfs = new JsonObject().put("id", "!1").put("tool", "TFS").put("status", "Completed").put("title", "fixed stuff")
                .put("workItemKey", "ABC-1").put("linesChanged", 120).put("buildState", "passed")
                .put("reviews", new JsonArray().add(new JsonObject().put("reviewerId", "r").put("vote", "Approved").put("comments", new JsonArray())));

        List<String> keys = PrStandard.checks(tfs, rules).stream().map(c -> ((JsonObject) c).getString("k")).toList();

        assertFalse(keys.contains("threads"), keys.toString());
        assertEquals(List.of("title", "item", "size", "appr", "build"), keys, "only the active checks");
        assertEquals(0.8, PrStandard.score(tfs, rules), 1e-9);

        // switched on for TFS, it is judged again
        assertTrue(PrStandard.checks(tfs, rules.copy().put("prThreadsTfs", true)).stream()
                .anyMatch(c -> "threads".equals(((JsonObject) c).getString("k"))));

        // GitHub keeps it by default
        assertTrue(PrStandard.checks(tfs.copy().put("tool", "GitHub"), rules).stream()
                .anyMatch(c -> "threads".equals(((JsonObject) c).getString("k"))));
    }

    @Test
    void aSilentApprovalOfABigPrIsARubberStamp()
    {
        JsonObject pr = new JsonObject().put("id", "#2").put("authorId", "a").put("status", "Completed").put("title", "x")
                .put("openedAt", "2026-09-10").put("linesChanged", 350)
                .put("reviews", new JsonArray().add(new JsonObject().put("reviewerId", "r").put("vote", "Approved")
                        .put("comments", new JsonArray())));

        assertEquals(1, PrStandard.person("r", List.of(pr), null, null, new JsonObject()).getInteger("stamps"));

        assertEquals(0, PrStandard.person("r", List.of(pr.copy().put("linesChanged", 150)), null, null, new JsonObject())
                .getInteger("stamps"), "200 lines or fewer is not a rubber-stamp");
    }

    // ------------------------------------------------------------------ change tfs-live-connector (task 6.2)

    @Test
    void theTeamTitleConventionPassesWithTheDefaultPattern()
    {
        JsonObject rules = RuleCatalogue.defaults();

        assertTrue(PrStandard.titleOk("Product 10.0.3 | ABC-123 | Search | Export times out on long windows", rules));
        assertTrue(PrStandard.titleOk("ABC-123 fix(export): stop timing out on long windows", rules), "the conventional shape");
        assertFalse(PrStandard.titleOk("Product 10.0.3 | Search | Export times out on long windows", rules), "no Jira key");
        assertFalse(PrStandard.titleOk("fixed stuff.", rules));
    }

    /**
     * Moved by change tfs-build-attribution-and-pr-cleanup (task 3.5, design.md decision 7): the rewrite follows the
     * team convention, with the key after the product and release ({@code KEY | title} before), and a title with no
     * product gets the {@code <Product> <ver> | <KEY>} placeholders instead of the conventional-commit form.
     */
    @Test
    void aTitleWithoutAKeyIsRewrittenInTheTeamConvention()
    {
        JsonObject rules = RuleCatalogue.defaults();

        assertEquals("Product 10.0.3 | ABC-123 | Search | Export times out",
                PrViews.titleRewrite("Product 10.0.3 | Search | Export times out", "ABC-123", null, rules));
        assertNull(PrViews.titleRewrite("Product 10.0.3 | ABC-123 | Search | Export times out", "ABC-123", null, rules));

        assertEquals("<Product> <ver> | <KEY> | fixed stuff.", PrViews.titleRewrite("fixed stuff.", null, null, rules));
    }

    @Test
    void aProblemHeadingPassesTheDescriptionCheck()
    {
        JsonObject rules = RuleCatalogue.defaults();

        JsonObject pr = tfsPr("1", "a").put("descriptionHeadings", new JsonArray().add("problem"));

        assertEquals(Boolean.TRUE, check(pr, rules, "desc").getBoolean("ok"));

        JsonObject none = tfsPr("2", "a").put("descriptionHeadings", new JsonArray().add("notes"));

        assertEquals(Boolean.FALSE, check(none, rules, "desc").getBoolean("ok"));
        assertEquals("Missing: Summary / problem", check(none, rules, "desc").getString("why"));

        // a seed row has no headings: its booleans are the headings summary, how it was tested, risk / rollback
        JsonObject seed = tfsPr("3", "a").put("hasSummary", true);

        seed.remove("descriptionHeadings");

        assertEquals(Boolean.TRUE, check(seed, rules, "desc").getBoolean("ok"));
        assertEquals(Boolean.FALSE, check(seed, new JsonObject(), "desc").getBoolean("ok"), "the prototype's three-part template");
    }

    @Test
    void noBuildPolicyIsNaAndLeftOutOfTheScore()
    {
        JsonObject rules = RuleCatalogue.defaults();

        JsonObject pr = tfsPr("1", "a").put("buildState", "na").put("buildPassed", (Object) null)
                .put("reviews", new JsonArray().add(review("r", "Approved")));

        JsonObject build = check(pr, rules, "build");

        assertNull(build.getValue("ok"), "never Pending, never failed");
        assertTrue(build.getBoolean("na"));
        assertEquals("na", PrViews.state(build));
        assertEquals(1.0, PrStandard.score(pr, rules), 1e-9, "every judged check passes");

        // change tfs-build-attribution-and-pr-cleanup (task 3.2): a failed build counts only as an own PR break, so the
        // failed row now carries its captured build (a bare "failed" with no evidence is N/A, see BuildCheckTest)
        JsonObject failed = tfsPr("2", "a").put("buildState", "failed")
                .put("build", new JsonObject().put("category", "test").put("failedTests", new JsonArray()));

        assertEquals(Boolean.FALSE, check(failed, rules, "build").getBoolean("ok"));
        assertEquals("fail", PrViews.state(check(failed, rules, "build")));

        JsonObject stats = PrStandard.person("a", List.of(pr, failed), null, null, rules);

        assertEquals(new JsonObject().put("judged", 1).put("clean", 0), stats.getJsonObject("builds"), "N/A is not a build");
    }

    @Test
    void aDraftCountsOnlyOnceItIsPublished()
    {
        JsonObject rules = RuleCatalogue.defaults().put("prMinSample", 0);

        JsonObject draft = tfsPr("1", "a").put("isDraft", true).put("linesChanged", 900)
                .put("reviews", new JsonArray().add(review("r", "Approved")));

        JsonObject stats = PrStandard.person("a", List.of(draft), null, null, rules);

        assertTrue(stats.getJsonArray("mine").isEmpty(), "a draft is not scored");
        assertNull(stats.getValue("comp"));
        assertEquals(0, PrStandard.person("r", List.of(draft), null, null, rules).getInteger("stamps"));
        assertEquals(0, PrStandard.team(List.of("a", "r"), List.of(draft), null, null, rules).getInteger("prs"));

        JsonObject listed = PrViews.person("a", List.of(draft), rules).getJsonArray("prs").getJsonObject(0);

        assertTrue(listed.getBoolean("isDraft"), "still listed, with a Draft badge");
        assertNull(listed.getValue("score"));

        // published: from the next sync it is scored like any other PR
        JsonObject published = draft.copy().put("isDraft", false);

        assertEquals(1, PrStandard.person("a", List.of(published), null, null, rules).getJsonArray("mine").size());
        assertEquals(1, PrStandard.person("r", List.of(published), null, null, rules).getInteger("stamps"));
    }

    @Test
    void aVeryLargePrIsJudgedOnFilesAndCountsAsBig()
    {
        JsonObject rules = RuleCatalogue.defaults().put("prMinSample", 0);

        JsonObject pr = tfsPr("1", "a").put("sizeApproximate", true).put("linesChanged", 0).put("filesChanged", 140)
                .put("reviews", new JsonArray().add(review("r", "Approved")));

        JsonObject size = check(pr, rules, "size");

        assertEquals(Boolean.FALSE, size.getBoolean("ok"));
        assertTrue(size.getString("why").startsWith("140 files — size approximate"), size.getString("why"));

        JsonObject author = PrStandard.person("a", List.of(pr), null, null, rules);

        assertEquals(1, author.getInteger("big"));
        assertEquals(0.0, author.getDouble("size"), "an approximate size stays out of the median");
        assertEquals(1, PrStandard.person("r", List.of(pr), null, null, rules).getInteger("stamps"), "a silent approval is a rubber-stamp");
    }

    @Test
    void fewCommentsShowNotEnoughData()
    {
        JsonObject rules = RuleCatalogue.defaults();

        JsonArray comments = new JsonArray();

        for (int i = 0; i < 3; i++)
        {
            comments.add(new JsonObject().put("body", "suggestion: rename this to match the module naming").put("isResolved", true));
        }

        JsonObject pr = tfsPr("1", "a").put("reviews", new JsonArray().add(review("r", "Approved").put("comments", comments)));

        JsonObject stats = PrStandard.person("r", List.of(pr), null, null, rules);

        assertEquals(new JsonObject().put("state", "insufficient").put("count", 3).put("min", 10).put("unit", "comments"),
                stats.getJsonObject("commentSample"));
        assertNull(stats.getValue("stdPct"), "feeds no score");
        assertEquals(3, stats.getInteger("std"));

        JsonObject team = PrStandard.team(List.of("a", "r"), List.of(pr), null, null, rules);

        assertEquals(0, team.getInteger("comments"), "only people with enough comments count in the team mix");
        assertNull(team.getValue("stdPct"));

        JsonObject off = PrStandard.person("r", List.of(pr), null, null, rules.copy().put("prMinSample", 0));

        assertEquals("ok", off.getJsonObject("commentSample").getString("state"), "0 turns the minimum off");
        assertEquals(100, off.getInteger("stdPct"));
    }

    @Test
    void aSilentApproverWithEnoughReviewsIsShown()
    {
        JsonObject rules = RuleCatalogue.defaults();

        List<JsonObject> prs = new ArrayList<>();

        for (int i = 0; i < 12; i++)
        {
            prs.add(tfsPr(String.valueOf(i), "a").put("linesChanged", 250).put("reviews", new JsonArray().add(review("r", "Approved"))));
        }

        JsonObject stats = PrStandard.person("r", prs, null, null, rules);

        assertEquals(12, stats.getInteger("stamps"));
        assertEquals("ok", stats.getJsonObject("stampSample").getString("state"));
        assertEquals(12, stats.getJsonObject("stampSample").getInteger("count"));
        assertEquals("insufficient", stats.getJsonObject("commentSample").getString("state"), "no comments written");

        assertEquals(12, PrStandard.team(List.of("a", "r"), prs, null, null, rules).getInteger("stamps"));
    }

    @Test
    void fewReviewsShowNotEnoughData()
    {
        JsonObject rules = RuleCatalogue.defaults();

        List<JsonObject> prs = new ArrayList<>();

        for (int i = 0; i < 4; i++)
        {
            prs.add(tfsPr(String.valueOf(i), "a").put("linesChanged", 250).put("reviews", new JsonArray().add(review("r", "Approved"))));
        }

        // neither a vote on their own PR nor a reviewer slot without a vote is a review given
        prs.add(tfsPr("own", "r").put("reviews", new JsonArray().add(review("r", "Approved"))));
        prs.add(tfsPr("none", "a").put("reviews", new JsonArray().add(review("r", "No vote"))));

        JsonObject stats = PrStandard.person("r", prs, null, null, rules);

        assertEquals(new JsonObject().put("state", "insufficient").put("count", 4).put("min", 10).put("unit", "reviews"),
                stats.getJsonObject("stampSample"));
        assertEquals(0, PrStandard.team(List.of("a", "r"), prs, null, null, rules).getInteger("stamps"),
                "the team counts only reviewers above the minimum");
    }

    /** A merged live TFS PR by {@code author} that passes every check under the default rules. */
    private static JsonObject tfsPr(String id, String author)
    {
        return new JsonObject().put("id", id).put("authorId", author).put("status", "Completed")
                .put("title", "Product 10.0.3 | ABC-123 | Search | Export times out on long windows")
                .put("workItemKey", "ABC-123").put("openedAt", "2026-11-10").put("linesChanged", 120).put("filesChanged", 4)
                .put("buildState", "passed").put("buildPassed", true).put("isDraft", false).put("sizeApproximate", false)
                .put("descriptionHeadings", new JsonArray().add("summary")).put("reviews", new JsonArray());
    }

    private static JsonObject review(String reviewer, String vote)
    {
        return new JsonObject().put("reviewerId", reviewer).put("vote", vote).put("comments", new JsonArray());
    }

    private static JsonObject check(JsonObject pr, JsonObject rules, String key)
    {
        return PrStandard.checks(pr, rules).stream().map(c -> (JsonObject) c).filter(c -> key.equals(c.getString("k")))
                .findFirst().orElseThrow();
    }

    @Test
    void indianGroupingMatchesToLocaleString()
    {
        assertEquals("950", PrStandard.indian(950));
        assertEquals("1,234", PrStandard.indian(1234));
        assertEquals("12,345", PrStandard.indian(12345));
        assertEquals("1,23,456", PrStandard.indian(123456));
    }

    // ------------------------------------------------------------------ oracle

    @Test
    void everyPrsChecksAndScoreMatch()
    {
        JsonObject rules = rules();

        JsonArray prs = prs();

        for (int i = 0; i < prs.size(); i++)
        {
            JsonObject port = prs.getJsonObject(i);

            assertEquals(oracle.eval("prChecks(PRS[" + i + "])"), PrStandard.checks(port, rules), port.getString("id"));

            oracle.compare("prScore", Oracle.args(Oracle.js("PRS[" + i + "]")), 3, in -> PrStandard.score(port, rules));
        }

        assertEquals(177, prs.size());
    }

    @Test
    void everyCommentsClassMatches()
    {
        JsonObject rules = rules();

        JsonArray texts = (JsonArray) oracle.eval("PRS.reduce(function(a,x){x.reviewers.forEach(function(r){"
                + "r.comments.forEach(function(c){a.push(c.text)})});return a},[])"
                + ".concat(['issue: x','issue: wrong approach','LGTM','question: why?','nitpick (non-blocking): rename it',"
                + "'issue: abcdefghijklmnopqrs','issue: abcdefghijklmnopqrst','todo: abcdefghijklmnopqrstu',"
                + "'abcdefghijklmnopqrs','abcdefghijklmnopqrst'])");

        for (Object text : texts)
        {
            JsonArray expected = (JsonArray) oracle.eval("cmtClass(" + new JsonArray().add(text).encode().replaceAll("^\\[|]$", "") + ")");

            // decided deviation (spec "Short issue comment"): the prototype's "Needs a reason" is "Too short"
            if ("Needs a reason".equals(expected.getString(1)))
            {
                expected = new JsonArray().add(expected.getString(0)).add(PrStandard.TOO_SHORT);
            }

            assertEquals(expected, PrStandard.commentClass((String) text, rules), (String) text);
        }

        assertTrue(texts.size() > 300, "every seeded comment: " + texts.size());
    }

    @Test
    void personStatsMatchForEveryPersonAndPeriod()
    {
        comparePeople(rules());
    }

    @Test
    void teamStatsMatchForEveryPeriod()
    {
        compareTeam(rules());
    }

    @Test
    void everythingStillMatchesUnderAlteredRules()
    {
        oracle.eval("S.rules.prMaxLines = 300; S.rules.prMinAppr = 1; S.rules.prThreads = false; S.rules.prCmtMin = 30");

        JsonObject rules = rules();

        assertEquals(300, rules.getInteger("prMaxLines"));

        JsonArray prs = prs();

        for (int i = 0; i < prs.size(); i++)
        {
            assertEquals(oracle.eval("prChecks(PRS[" + i + "])"), PrStandard.checks(prs.getJsonObject(i), rules));
        }

        comparePeople(rules);

        compareTeam(rules);
    }

    // ------------------------------------------------------------------ comparisons

    private static void comparePeople(JsonObject rules)
    {
        List<JsonObject> prs = list(prs());

        int compared = 0;

        for (Object id : (JsonArray) oracle.eval("PEOPLE.map(function(p){return p.id})"))
        {
            for (String[] period : periods())
            {
                Object prototype = oracle.eval("(function(s){var k=function(x){return x.id};return {mine:s.mine.map(k),"
                        + "merged:s.merged,active:s.active,comp:s.comp,title:s.title,size:s.size,big:s.big,rv:s.rv.map(k),"
                        + "cm:s.cm,std:s.std,stdPct:s.stdPct,stamps:s.stamps,firstRev:s.firstRev}})(prStats('" + id + "'," + period[0] + "))");

                JsonObject port = PrStandard.person((String) id, prs, date(period[1]), date(period[2]), rules);

                // change culture-values-real-stack: the TFS culture fields are not in the prototype; change
                // tfs-live-connector: nor is the minimum review sample (off under the prototype's rules)
                List.of("turnaround", "builds", "kinds", "repos", "noWorkItem", "automation", "tests", "commentSample",
                        "stampSample").forEach(port::remove);

                assertSame(id + " " + period[0], prototype, port);

                compared++;
            }
        }

        assertTrue(compared > 100, "every person and period: " + compared);
    }

    private static void compareTeam(JsonObject rules)
    {
        List<JsonObject> prs = list(prs());

        List<String> people = new ArrayList<>();

        ((JsonArray) oracle.eval("PEOPLE.map(function(p){return p.id})")).forEach(id -> people.add((String) id));

        String ids = new JsonArray(new ArrayList<>(people)).encode();

        for (String[] period : periods())
        {
            // The aggregation of prTeam(), checkBars() and cmtBreak() (app.js ~1579-1590) over everyone.
            Object prototype = oracle.eval("(function(ids,m){var rows=ids.map(function(id){return prStats(id,m)})"
                    + ".filter(function(s){return s.mine.length||s.rv.length});var all=[],cm=[],st=0;"
                    + "rows.forEach(function(s){all=all.concat(s.mine);cm=cm.concat(s.cm);st+=s.stamps});"
                    + "var comp=all.length?Math.round(all.reduce(function(a,x){return a+prScore(x)},0)/all.length*100):null,"
                    + "tt=all.filter(function(x){return titleRe().test(x.title)}).length,"
                    + "sp=cm.length?Math.round(cm.filter(function(t){return cmtClass(t)[1]==='Standard'}).length/cm.length*100):null;"
                    + "var keys={},ord=[];all.forEach(function(x){prChecks(x).forEach(function(c){if(c.ok===null)return;"
                    + "if(!keys[c.k]){keys[c.k]={k:c.k,l:c.l,p:0,n:0};ord.push(c.k)}keys[c.k].n++;if(c.ok)keys[c.k].p++})});"
                    + "var g={};cm.forEach(function(t){var c=cmtClass(t)[1];if(c==='Needs a reason')c='Too short';g[c]=(g[c]||0)+1});"
                    + "var bad=all.filter(function(x){return x.status==='Completed'&&prChecks(x).some(function(c){return c.ok===false})})"
                    + ".sort(function(a,b){return prScore(a)-prScore(b)}).slice(0,8);"
                    + "return {prs:all.length,merged:all.filter(function(x){return x.status==='Completed'}).length,comp:comp,"
                    + "titles:tt,titlePct:all.length?Math.round(tt/all.length*100):null,comments:cm.length,stdPct:sp,stamps:st,"
                    + "checks:ord.map(function(k){return keys[k]}),commentClasses:g,belowStandard:bad.map(function(x){return x.id})}})"
                    + "(" + ids + "," + period[0] + ")");

            JsonObject port = PrStandard.team(people, prs, date(period[1]), date(period[2]), rules);

            port.remove("people");

            assertSame("team " + period[0], prototype, port);
        }
    }

    // ------------------------------------------------------------------ fixtures

    /**
     * Every period the prototype filters PRs by: [JS argument, from, to]: each month, each sprint and All.
     */
    private static List<String[]> periods()
    {
        List<String[]> out = new ArrayList<>();

        out.add(new String[] {"null", null, null});

        for (Object month : (JsonArray) oracle.eval("PR_MONTHS.map(function(m){return m[0]})"))
        {
            YearMonth ym = YearMonth.parse((String) month);

            out.add(new String[] {"'" + month + "'", ym.atDay(1).toString(), ym.atEndOfMonth().toString()});
        }

        for (Object item : (JsonArray) oracle.eval("SPRINTS.map(function(s){var p=perOf('s:'+s.id);return [p.key,p.from,p.to]})"))
        {
            JsonArray p = (JsonArray) item;

            out.add(new String[] {"perOf('" + p.getString(0) + "')", p.getString(1), p.getString(2)});
        }

        return out;
    }

    private static JsonObject rules()
    {
        return (JsonObject) oracle.eval("S.rules");
    }

    /**
     * The prototype's PRS in the shape of the pull_requests, pr_reviews and pr_comments rows.
     */
    private static JsonArray prs()
    {
        JsonArray out = new JsonArray();

        for (Object item : (JsonArray) oracle.eval("PRS"))
        {
            JsonObject x = (JsonObject) item;

            JsonArray reviews = new JsonArray();

            for (Object r : x.getJsonArray("reviewers"))
            {
                JsonObject reviewer = (JsonObject) r;

                JsonArray comments = new JsonArray();

                for (Object c : reviewer.getJsonArray("comments"))
                {
                    JsonObject comment = (JsonObject) c;

                    comments.add(new JsonObject().put("body", comment.getString("text")).put("isResolved", comment.getBoolean("resolved")));
                }

                reviews.add(new JsonObject().put("reviewerId", reviewer.getString("pid")).put("vote", reviewer.getString("vote"))
                        .put("comments", comments));
            }

            JsonObject desc = x.getJsonObject("desc");

            out.add(new JsonObject()
                    .put("id", x.getString("id"))
                    .put("authorId", x.getString("pid"))
                    .put("title", x.getString("title"))
                    .put("suggestedTitle", x.getString("sugg"))
                    .put("workItemKey", x.getString("item"))
                    .put("status", x.getString("status"))
                    .put("openedAt", x.getString("created"))
                    .put("linesChanged", x.getInteger("lines"))
                    .put("hasSummary", desc.getBoolean("summary"))
                    .put("hasTesting", desc.getBoolean("tested"))
                    .put("hasRisk", desc.getBoolean("risk"))
                    .put("buildPassed", x.getBoolean("build"))
                    .put("firstReviewHours", x.getValue("firstRev"))
                    .put("reviews", reviews));
        }

        return out;
    }

    private static List<JsonObject> list(JsonArray rows)
    {
        List<JsonObject> out = new ArrayList<>();

        rows.forEach(r -> out.add((JsonObject) r));

        return out;
    }

    private static LocalDate date(String value)
    {
        return value == null ? null : LocalDate.parse(value);
    }

    /**
     * Equal member by member, numbers as shown with 2 decimals.
     */
    private static void assertSame(String where, Object prototype, Object port)
    {
        List<String> diffs = new ArrayList<>();

        diff("$", prototype, port, diffs);

        if (!diffs.isEmpty())
        {
            fail(where + ": " + String.join("; ", diffs.subList(0, Math.min(6, diffs.size()))));
        }
    }

    private static void diff(String path, Object expected, Object actual, List<String> diffs)
    {
        if (expected instanceof Number e && actual instanceof Number a)
        {
            if (!Oracle.display(e, 2).equals(Oracle.display(a, 2)))
            {
                diffs.add(path + ": prototype " + e + ", port " + a);
            }

            return;
        }

        if (expected instanceof JsonObject e && actual instanceof JsonObject a)
        {
            if (!e.fieldNames().equals(a.fieldNames()))
            {
                diffs.add(path + ": keys " + e.fieldNames() + " vs " + a.fieldNames());

                return;
            }

            for (String key : e.fieldNames())
            {
                diff(path + "." + key, e.getValue(key), a.getValue(key), diffs);
            }

            return;
        }

        if (expected instanceof JsonArray e && actual instanceof JsonArray a)
        {
            if (e.size() != a.size())
            {
                diffs.add(path + ": " + e.encode() + " vs " + a.encode());

                return;
            }

            for (int i = 0; i < e.size(); i++)
            {
                diff(path + "[" + i + "]", e.getValue(i), a.getValue(i), diffs);
            }

            return;
        }

        if (expected == null ? actual != null : !expected.equals(actual))
        {
            diffs.add(path + ": prototype " + expected + ", port " + actual);
        }
    }
}
