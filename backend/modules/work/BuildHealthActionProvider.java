package com.pulse.modules.work;

import com.pulse.calc.core.ResultGuard;
import com.pulse.calc.work.BuildHealth;
import com.pulse.calc.work.PrFormulas;
import com.pulse.modules.action_center.ActionItems;
import com.pulse.platform.module.ActionProvider;
import com.pulse.platform.module.ModuleContext;
import com.pulse.platform.policy.PolicyService;
import io.vertx.core.Future;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Action center items from build health (change tfs-build-attribution-and-pr-cleanup, task 5.1, design.md decision 8;
 * spec insight/action-center). Few and high-signal:
 * <ul>
 *   <li><b>Build dispute awaiting your decision</b> (Medium): for the author's direct manager; all.view holders see
 *       every open dispute. Key {@code work.build-dispute:<build external id>}; opens the PR at its build section.</li>
 *   <li><b>Repeated own PR breaks</b> (Low): for the manager, when a report has {@value #BREAKS} or more counted own
 *       breaks among PRs opened in the last {@value #DAYS} days. Infra, canceled, No evidence and removed failures do
 *       not count. Key {@code work.build-breaks:<person>}.</li>
 *   <li><b>Nightly regression</b> (Medium): all.view only and naming no person, when a definition on a shared branch
 *       has been red for {@value #RED_RUNS} or more runs in a row and its latest run has a failing test. Key
 *       {@code work.nightly:<definition>:<branch>}.</li>
 *   <li><b>Test results unreadable</b> (Low): Admins (integrations.manage), while the TFS connection's last test
 *       warned that the token lacks Test Management (Read) and no sync has read a failed test since. Key
 *       {@code work.build-tests-scope:<connection>}.</li>
 * </ul>
 * Every item is computed on read, so it clears as soon as its condition ends (a decision, a removed break, a green
 * run, a new token). The thresholds are constants, not Rules values, to keep the list quiet.
 */
public final class BuildHealthActionProvider implements ActionProvider
{
    public static final String KEY = "work.build-health";

    public static final String DISPUTE = "work.build-dispute:";

    public static final String BREAKS_KEY = "work.build-breaks:";

    public static final String NIGHTLY = "work.nightly:";

    public static final String SCOPE = "work.build-tests-scope:";

    /** Counted own PR breaks of one person that raise an item. */
    static final int BREAKS = 3;

    /** Days of PRs (by opening date, today included) counted for repeated breaks. */
    static final int DAYS = 14;

    /** Consecutive red runs that raise a nightly item. */
    static final int RED_RUNS = 3;

    private static final String SOURCE = "Build health";

    @Override
    public String key()
    {
        return KEY;
    }

    @Override
    public Future<List<JsonObject>> actionsFor(JsonObject user, ModuleContext ctx)
    {
        boolean everyone = PolicyService.permissions(user).contains("all.view");

        boolean admin = PolicyService.permissions(user).contains("integrations.manage");

        BuildActionRepository repo = new BuildActionRepository(ctx.sql());

        UUID personId = user.getString("personId") == null ? null : UUID.fromString(user.getString("personId"));

        Future<JsonArray> disputes = repo.openDisputes(everyone, UUID.fromString(user.getString("id")), personId);

        Future<List<JsonObject>> reports = Reports.of(ctx, user);

        LocalDate today = ctx.calc().clock().today();

        Future<Object> health = ctx.calc().get(PrFormulas.BUILD_HEALTH, new JsonObject()
                .put("from", today.minusDays(DAYS - 1).toString()).put("to", today.toString()));

        Future<JsonArray> scope = admin ? repo.testsUnreadable() : Future.succeededFuture(new JsonArray());

        return Future.all(disputes, reports, health, scope).map(all -> items(disputes.result(), reports.result(),
                health.result() instanceof JsonObject h && !ResultGuard.isNotApplicable(h) ? h : new JsonObject(), scope.result(), everyone));
    }

    /**
     * The user's items from the open disputes they decide, their reports, the last {@value #DAYS} days'
     * {@code work.buildHealth} value and the connections that can't read test results; nightly items only for
     * all.view ({@code everyone}).
     */
    static List<JsonObject> items(JsonArray disputes, Collection<JsonObject> reports, JsonObject health, JsonArray scope, boolean everyone)
    {
        List<JsonObject> items = new ArrayList<>(disputeItems(disputes));

        items.addAll(breakItems(reports, health.getJsonArray("breaks", new JsonArray())));

        if (everyone)
        {
            items.addAll(nightlyItems(health.getJsonArray("nightly", new JsonArray())));
        }

        items.addAll(scopeItems(scope));

        return items;
    }

    /** One Medium item per open dispute the user decides. */
    static List<JsonObject> disputeItems(JsonArray disputes)
    {
        List<JsonObject> out = new ArrayList<>();

        for (Object o : disputes)
        {
            JsonObject d = (JsonObject) o;

            JsonObject target = ActionItems.target("pull_requests", "pr", d.getString("authorId"))
                    .put("prId", d.getString("prId")).put("section", "build");

            out.add(ActionItems.item(DISPUTE + d.getString("build"), ActionItems.MEDIUM, SOURCE, d.getString("authorId"),
                    d.getString("authorName"), "Build dispute awaiting your decision: " + d.getString("number") + " "
                            + d.getString("title"), "Decide", target));
        }

        return out;
    }

    /**
     * One Low item per report with {@value #BREAKS} or more counted own breaks among {@code breaks}
     * ({@link BuildHealth#breaks} rows of the last {@value #DAYS} days).
     */
    static List<JsonObject> breakItems(Collection<JsonObject> reports, JsonArray breaks)
    {
        Map<String, Integer> counted = new LinkedHashMap<>();

        for (Object o : breaks)
        {
            JsonObject row = (JsonObject) o;

            if (Boolean.TRUE.equals(row.getValue("counted")) && row.getValue("authorId") instanceof String author)
            {
                counted.merge(author, 1, Integer::sum);
            }
        }

        List<JsonObject> out = new ArrayList<>();

        for (JsonObject person : reports)
        {
            int n = counted.getOrDefault(person.getString("id"), 0);

            if (n >= BREAKS)
            {
                out.add(ActionItems.item(BREAKS_KEY + person.getString("id"), ActionItems.LOW, SOURCE, person.getString("id"),
                        person.getString("name"), n + " own PR build breaks in the last " + DAYS + " days", "Open",
                        ActionItems.target("pull_requests", "build-health", person.getString("id"))));
            }
        }

        return out;
    }

    /** One Medium team item, naming no person, per definition and branch red {@value #RED_RUNS} or more runs in a row. */
    static List<JsonObject> nightlyItems(JsonArray nightly)
    {
        List<JsonObject> out = new ArrayList<>();

        for (Object o : nightly)
        {
            JsonObject row = (JsonObject) o;

            JsonArray failing = row.getJsonArray("failing", new JsonArray());

            if (row.getInteger("redStreak", 0) < RED_RUNS || failing.isEmpty())
            {
                continue;
            }

            out.add(ActionItems.item(NIGHTLY + row.getString("definitionId") + ":" + row.getString("branch"), ActionItems.MEDIUM,
                    SOURCE, null, null, "Nightly regression: " + row.getString("definitionName") + " on " + row.getString("branch")
                            + " red for " + row.getInteger("redStreak") + " runs (" + failing.size() + " failing "
                            + (failing.size() == 1 ? "test" : "tests") + ")", "Open",
                    ActionItems.target("pull_requests", "build-health", null)));
        }

        return out;
    }

    /** One Low item per connection whose token can't read test results. */
    static List<JsonObject> scopeItems(JsonArray connections)
    {
        List<JsonObject> out = new ArrayList<>();

        for (Object o : connections)
        {
            String tool = ((JsonObject) o).getString("tool");

            out.add(ActionItems.item(SCOPE + tool, ActionItems.LOW, "Integrations", null, null,
                    "Test results can't be read: add Test Management (Read) to the token", "Fix",
                    new JsonObject().put("module", "integrations").put("id", tool)));
        }

        return out;
    }
}
