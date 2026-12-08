package com.pulse.calc.work;

import com.pulse.calc.core.RuleCatalogue;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Task 10.2: the rewrite suggestions of spec work/pull-requests ("Title fails", "Short issue comment")
 * under the default rules.
 */
class PrViewsTest
{

    private static final JsonObject RULES = new JsonObject().put("prCmtMin", 20);

    @Test
    void aFailingTitleGetsARewriteThatMeetsTheStandard()
    {
        String rewrite = PrViews.titleRewrite("fixed stuff.", "PLAT-2231", null, RULES);

        assertEquals("PLAT-2231 fix: fixed stuff", rewrite);
        assertTrue(PrStandard.titleOk(rewrite, RULES), rewrite);
    }

    @Test
    void theSeededSuggestionWinsAndAGoodTitleNeedsNone()
    {
        assertEquals("PLAT-2240 feat(alerts): threshold preview in rule editor",
                PrViews.titleRewrite("threshold preview", "PLAT-2240", "PLAT-2240 feat(alerts): threshold preview in rule editor", RULES));
        assertNull(PrViews.titleRewrite("PLAT-2240 feat(alerts): threshold preview in rule editor", "PLAT-2240", null, RULES));
    }

    @Test
    void theTypeIsReadFromTheTitleAndAMissingWorkItemIsMarked()
    {
        assertTrue(PrViews.titleRewrite("Add tenant quota page", "PLAT-1", null, RULES).startsWith("PLAT-1 feat: "));
        assertTrue(PrViews.titleRewrite("refactor ingest", null, null, RULES).startsWith(PrViews.NO_WORK_ITEM + " refactor: "));
        assertTrue(PrViews.titleRewrite("x", "PLAT-1", null, RULES).length() >= 10, "padded to the minimum");
    }

    @Test
    void aShortIssueCommentIsTooShortWithARewrite()
    {
        assertEquals(PrStandard.TOO_SHORT, PrStandard.commentClass("issue: too slow", RULES).getString(1));
        assertEquals("issue: too slow — because <reason / impact>", PrViews.commentRewrite("issue: too slow", RULES));
        assertEquals("praise: <what was done well> — or approve without a comment", PrViews.commentRewrite("LGTM", RULES));
        assertNull(PrViews.commentRewrite("issue: this leaks a connection when the retry path throws", RULES));
    }

    // ------------------------------------------------------------------ change tfs-build-attribution-and-pr-cleanup

    /** Task 3.5: the shipped default pattern on the spec's titles. */
    @Test
    void theTeamVariantsAndSingleSeparatorPassAndUntaggedTitlesFail()
    {
        JsonObject rules = RuleCatalogue.defaults();

        assertTrue(PrStandard.titleOk("Product:- 10.0.3 || ABC-123 || PROD | Add a device type", rules));
        assertTrue(PrStandard.titleOk("Product-10.0.3 | ABC-123 | NCM | Fix backup", rules));
        assertTrue(PrStandard.titleOk("ObserveOps 10.0.3 | ABC-1234 - Session export", rules), "one | is enough");
        assertTrue(PrStandard.titleOk("ABC-123 fix(search): export times out on long windows", rules), "conventional");
        assertTrue(PrStandard.titleOk("Observeops 10.0.3 | ABC - 10647 | Security: fix path traversal", rules),
                "spaces around the key's hyphen");

        assertFalse(PrStandard.titleOk("PIPLINE UPDATES", rules));
        assertFalse(PrStandard.titleOk("Unity chages", rules));
        assertFalse(PrStandard.titleOk("Product 10.0.3 | Search | Export times out", rules), "no Jira key");
    }

    /** Task 3.5: the rewrite in the team convention, with the repo's most common product. */
    @Test
    void anUntaggedTitleGetsTheReposProduct()
    {
        JsonObject rules = RuleCatalogue.defaults();

        List<JsonObject> period = List.of(
                row("repo-a", "ObserveOps 10.0.3 | ABC-1 | Search | Export"),
                row("repo-a", "ObserveOps 10.0.2 | ABC-2 | NCM | Fix backup"),
                row("repo-a", "Unity 8.2.10 | ABC-3 | Agent | Upgrade"),
                row("repo-a", "Unity 8.2.10 | Agent | not passing"),
                row("repo-b", "PIPLINE UPDATES"));

        JsonObject products = PrViews.repoProducts(period, rules);

        assertEquals("ObserveOps", products.getString("repo-a"));
        assertNull(products.getString("repo-b"), "no passing title with a product");

        assertEquals("ObserveOps <ver> | <KEY> | PIPLINE UPDATES",
                PrViews.titleRewrite("PIPLINE UPDATES", null, null, products.getString("repo-a"), rules));
        assertEquals("<Product> <ver> | <KEY> | Unity chages", PrViews.titleRewrite("Unity chages", null, null, null, rules));
    }

    /** Task 3.5: a keyless team title keeps its parts and takes the key from the description or branch. */
    @Test
    void aKeylessTeamTitleGetsItsKey()
    {
        JsonObject rules = RuleCatalogue.defaults();

        assertEquals("Product 10.0.3 | <KEY> | Search | Export times out",
                PrViews.titleRewrite("Product 10.0.3 | Search | Export times out", null, null, "Other", rules));

        // the work item key the connector found in the description or the source branch
        assertEquals("Product 10.0.3 | ABC-9 | Search | Export times out",
                PrViews.titleRewrite("Product 10.0.3 | Search | Export times out", "ABC-9", null, null, rules));

        assertNull(PrViews.titleRewrite("ABC-9 fix(search): export times out on long windows", "ABC-9", null, null, rules));
    }

    /** A key written with spaces around its hyphen is the work item, not an area, in the rewrite. */
    @Test
    void aSpacedKeyIsNotKeptAsAnArea()
    {
        // a team rule that wants the key written without spaces, so the spaced title fails and gets a rewrite
        JsonObject rules = RuleCatalogue.defaults().put("prTitle", "^.+ \\| [A-Z]+-\\d+ \\| .+$");

        String rewrite = PrViews.titleRewrite("Product 10.0.3 | ABC - 9 | Search | Export times out", "ABC-9", null, null, rules);

        assertEquals("Product 10.0.3 | ABC-9 | Search | Export times out", rewrite);
    }

    /** Task 3.6: the release from the title with the Rules pattern, and the target branch on every row. */
    @Test
    void theReleaseComesFromTheTitleWithTheRulesPattern()
    {
        JsonObject rules = RuleCatalogue.defaults();

        assertEquals("8.2.10", PrViews.release("Product 8.2.10 | ABC-123 | NCM | Fix backup", rules));
        assertNull(PrViews.release("ABC-123 fix(search): export timeout", rules));

        JsonObject versioned = pr("1", "Product 8.2.10 | ABC-123 | NCM | Fix backup", "master");

        JsonObject plain = pr("2", "ABC-123 fix(search): export timeout", "dev");

        JsonArray rows = PrViews.person("a", List.of(versioned, plain), rules, Set.of(), new JsonObject()).getJsonArray("prs");

        assertEquals("8.2.10", rows.getJsonObject(0).getString("release"));
        assertEquals("master", rows.getJsonObject(0).getString("targetBranch"));
        assertNull(rows.getJsonObject(1).getString("release"));
        assertEquals("dev", rows.getJsonObject(1).getString("targetBranch"));

        // a Rules change re-applies at once: nothing is stored
        JsonObject twoPart = rules.copy().put("prReleasePattern", "\\b\\d+\\.\\d+\\b");

        assertEquals("8.2", PrViews.person("a", List.of(versioned), twoPart, Set.of(), new JsonObject())
                .getJsonArray("prs").getJsonObject(0).getString("release"));
    }

    /** Task 6.2: an N/A dot on the PR list carries its reason, so its name says why; a passing dot has none. */
    @Test
    void anNaDotCarriesItsReason()
    {
        JsonObject rules = RuleCatalogue.defaults();

        JsonObject notRun = pr("1", "Product 8.2.10 | ABC-123 | NCM | Fix backup", "master").put("buildState", "pending");

        JsonObject passed = pr("2", "Product 8.2.10 | ABC-124 | NCM | Fix restore", "master");

        JsonArray rows = PrViews.person("a", List.of(notRun, passed), rules, Set.of(), new JsonObject()).getJsonArray("prs");

        JsonObject naDot = dot(rows.getJsonObject(0), "build");

        assertEquals("na", naDot.getString("state"));
        assertEquals("Not run before merge", naDot.getString("why"));

        JsonObject passDot = dot(rows.getJsonObject(1), "build");

        assertEquals("pass", passDot.getString("state"));
        assertFalse(passDot.containsKey("why"));
    }

    /** An Abandoned PR is listed with its dots, but its checks count toward no share, as the figures leave it out. */
    @Test
    void anAbandonedPrIsListedButLeftOutOfTheCheckShares()
    {
        JsonObject rules = RuleCatalogue.defaults();

        JsonObject failing = pr("1", "fixed stuff", "master");

        JsonObject abandoned = pr("2", "Product 8.2.10 | ABC-124 | NCM | Fix restore", "master").put("status", "Abandoned");

        JsonObject view = PrViews.person("a", List.of(failing, abandoned), rules, Set.of(), new JsonObject());

        assertEquals(2, view.getJsonArray("prs").size());
        assertEquals("pass", dot(view.getJsonArray("prs").getJsonObject(1), "title").getString("state"));

        JsonObject title = view.getJsonArray("checkShare").stream().map(c -> (JsonObject) c)
                .filter(c -> "title".equals(c.getString("k"))).findFirst().orElseThrow();

        assertEquals(0, title.getInteger("passed"));
        assertEquals(1, title.getInteger("judged"));
        assertEquals(0, title.getInteger("pct"));
    }

        private static JsonObject dot(JsonObject row, String key)
    {
        return row.getJsonArray("checks").stream().map(c -> (JsonObject) c).filter(c -> key.equals(c.getString("k"))).findFirst().orElseThrow();
    }

    private static JsonObject row(String repo, String title)
    {
        return new JsonObject().put("repo", repo).put("title", title);
    }

    private static JsonObject pr(String id, String title, String target)
    {
        return new JsonObject().put("id", id).put("authorId", "a").put("status", "Completed").put("tool", "TFS").put("repo", "repo-a")
                .put("title", title).put("workItemKey", "ABC-123").put("targetBranch", target).put("openedAt", "2026-11-10")
                .put("linesChanged", 120).put("filesChanged", 4).put("buildState", "passed").put("isDraft", false)
                .put("sizeApproximate", false).put("descriptionHeadings", new JsonArray()).put("reviews", new JsonArray());
    }
}
