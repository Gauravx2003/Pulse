package com.pulse.modules.work;

import com.pulse.platform.http.BodySchema;
import com.pulse.platform.module.ModuleContext;
import com.pulse.platform.policy.PolicyService;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;

/**
 * Overview, Work items, the issue drawer (task 8.2) and its Nudge action (task 8.3) under
 * {@code /api/v1/work}, written to {@code docs/backend-guide.md}: permission first, visibility from the
 * policy service, failures through {@code rc.fail}. Query parameters: {@code period} (a period key, default the active sprint), and for
 * work items {@code filter}, {@code source}, {@code q} and {@code sort}. The Jira violations section and its review
 * (change jira-hygiene-and-slippage, task 4.1) are served by {@link HygieneService}.
 */
public final class WorkRoutes
{

    private static final String[] VIEW = {"self.view", "team.view", "all.view"};

    /**
     * Nudges are for managers ("Let managers DM a nudge for stale issues"); the issue must also be visible.
     */
    private static final String[] NUDGE = {"team.view", "all.view"};

    /**
     * A review: the decision and the version read are required. The note's 500-character limit is checked by the
     * service (422); this bound only refuses absurd bodies.
     */
    private static final BodySchema REVIEW = BodySchema.object()
            .oneOf("decision", HygieneService.DECISIONS.toArray(String[]::new))
            .string("note", 10_000)
            .bool("nudge")
            .integer("version", 1, Integer.MAX_VALUE)
            .required("decision", "version");

    private final PolicyService policy;

    private final WorkService work;

    private final NudgeService nudges;

    private final HygieneService hygiene;

    WorkRoutes(ModuleContext ctx)
    {
        this.policy = ctx.policy();

        this.nudges = new NudgeService(ctx);

        this.hygiene = new HygieneService(ctx, nudges);

        this.work = new WorkService(ctx, nudges, hygiene);
    }

    void mount(Router router)
    {
        // GET /api/v1/work/people/:personId/overview?period=s:S43
        router.get("/people/:personId/overview").handler(policy.requiresAny(VIEW)).handler(this::overview);

        // GET /api/v1/work/people/:personId/work-items?period=&filter=stale&source=jira&q=snmp&sort=-signals
        // GET /api/v1/work/people/:personId/work-items?view=open&filter=dormant (no period)
        router.get("/people/:personId/work-items").handler(policy.requiresAny(VIEW)).handler(this::workItems);

        // GET /api/v1/work/issues/:key
        router.get("/issues/:key").handler(policy.requiresAny(VIEW)).handler(this::issue);

        // POST /api/v1/work/issues/:key/nudge
        router.post("/issues/:key/nudge").handler(policy.requiresAny(NUDGE)).handler(this::nudge);

        // GET /api/v1/work/people/:personId/jira-violations?rule=end_push&state=open (change jira-hygiene-and-slippage)
        router.get("/people/:personId/jira-violations").handler(policy.requiresAny(VIEW)).handler(this::jiraViolations);

        // POST /api/v1/work/jira-violations/:id/review {decision, note?, nudge?, version}
        router.post("/jira-violations/:id/review").handler(policy.requiresAny(NUDGE)).handler(REVIEW.handler())
                .handler(this::review);
    }

    private void jiraViolations(RoutingContext rc)
    {
        hygiene.section(PolicyService.user(rc), rc.pathParam("personId"), rc.queryParams().get("rule"),
                        rc.queryParams().get("state"))
                .onSuccess(rc::json)
                .onFailure(rc::fail);
    }

    private void review(RoutingContext rc)
    {
        hygiene.review(PolicyService.user(rc), rc.pathParam("id"), BodySchema.body(rc))
                .onSuccess(rc::json)
                .onFailure(rc::fail);
    }

    private void overview(RoutingContext rc)
    {
        work.overview(PolicyService.user(rc), rc.pathParam("personId"), rc.queryParams().get("period"))
                .onSuccess(rc::json)
                .onFailure(rc::fail);
    }

    private void workItems(RoutingContext rc)
    {
        work.workItems(PolicyService.user(rc), rc.pathParam("personId"), rc.queryParams().get("view"), rc.queryParams().get("period"),
                        rc.queryParams().get("filter"), rc.queryParams().get("source"), rc.queryParams().get("q"),
                        rc.queryParams().get("sort"))
                .onSuccess(rc::json)
                .onFailure(rc::fail);
    }

    private void issue(RoutingContext rc)
    {
        work.issue(PolicyService.user(rc), rc.pathParam("key"))
                .onSuccess(rc::json)
                .onFailure(rc::fail);
    }

    private void nudge(RoutingContext rc)
    {
        nudges.nudge(PolicyService.user(rc), rc.pathParam("key"))
                .onSuccess(sent ->
                {
                    rc.response().setStatusCode(201);

                    rc.json(sent);
                })
                .onFailure(rc::fail);
    }
}
