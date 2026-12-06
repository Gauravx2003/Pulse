package com.pulse.modules.pull_requests;

import com.pulse.platform.http.Ids;
import com.pulse.platform.module.ModuleContext;
import com.pulse.platform.policy.PolicyService;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;

/**
 * Pull requests under {@code /api/v1/pull_requests} (task 10.2), written to {@code docs/backend-guide.md}:
 * permission first, visibility from the policy service. The Team tab is for {@code team.view} and
 * {@code all.view}; every user may read the standard (Admins change it in Rules &amp; thresholds).
 */
public final class PullRequestsRoutes
{

    private static final String[] VIEW = {"self.view", "team.view", "all.view"};

    private final PolicyService policy;

    private final PullRequestService prs;

    private final BuildService builds;

    PullRequestsRoutes(ModuleContext ctx)
    {
        this.policy = ctx.policy();

        this.prs = new PullRequestService(ctx);

        this.builds = new BuildService(ctx);
    }

    void mount(Router router)
    {
        // GET /api/v1/pull_requests/people/:personId?period=m:2026-09 (or all, or a sprint)&release=10.0.3 (optional)
        router.get("/people/:personId").handler(policy.requiresAny(VIEW)).handler(this::person);

        // GET /api/v1/pull_requests/team?period=s:S43&team=Platform
        router.get("/team").handler(policy.requiresAny("team.view", "all.view")).handler(this::team);

        // GET /api/v1/pull_requests/prs/:id
        router.get("/prs/:id").handler(policy.requiresAny(VIEW)).handler(this::detail);

        // GET /api/v1/pull_requests/standard
        router.get("/standard").handler(policy.requiresAny(VIEW)).handler(rc -> prs.standard().onSuccess(rc::json).onFailure(rc::fail));

        // Change tfs-build-attribution-and-pr-cleanup, tasks 4.1 to 4.3 (spec work/build-health)
        // GET /api/v1/pull_requests/prs/:id/build
        router.get("/prs/:id/build").handler(policy.requiresAny(VIEW)).handler(rc -> builds.evidence(PolicyService.user(rc), Ids.path(rc, "id"))
                .onSuccess(rc::json).onFailure(rc::fail));

        // POST /api/v1/pull_requests/prs/:id/build-disputes {reason}
        router.post("/prs/:id/build-disputes").handler(policy.requiresAny(VIEW)).handler(rc -> builds
                .dispute(PolicyService.user(rc), Ids.path(rc, "id"), body(rc))
                .onSuccess(rc::json).onFailure(rc::fail));

        // POST /api/v1/pull_requests/prs/:id/build-decision {decision: keep | remove, removed_as?, reason}
        router.post("/prs/:id/build-decision").handler(policy.requiresAny(VIEW)).handler(rc -> builds
                .decide(PolicyService.user(rc), Ids.path(rc, "id"), body(rc), policy.request(rc))
                .onSuccess(rc::json).onFailure(rc::fail));

        // GET /api/v1/pull_requests/build-health?from=2026-12-01&to=2026-12-31 (the current month by default)
        router.get("/build-health").handler(policy.requiresAny(VIEW)).handler(rc -> builds
                .health(PolicyService.user(rc), rc.queryParams().get("from"), rc.queryParams().get("to"))
                .onSuccess(rc::json).onFailure(rc::fail));

        // GET /api/v1/pull_requests/build-health/:definition/:branch/runs/:id (branch URL-encoded, e.g. release%2F10.0)
        router.get("/build-health/:definition/:branch/runs/:id").handler(policy.requiresAny(VIEW)).handler(rc -> builds
                .run(rc.pathParam("definition"), rc.pathParam("branch"), Ids.path(rc, "id"))
                .onSuccess(rc::json).onFailure(rc::fail));
    }

    private static JsonObject body(RoutingContext rc)
    {
        try
        {
            return rc.body() == null || rc.body().length() == 0 ? new JsonObject() : rc.body().asJsonObject();
        }
        catch (RuntimeException e)
        {
            return new JsonObject();
        }
    }

    private void person(RoutingContext rc)
    {
        prs.person(PolicyService.user(rc), Ids.path(rc, "personId").toString(), rc.queryParams().get("period"),
                        rc.queryParams().get("release"))
                .onSuccess(rc::json)
                .onFailure(rc::fail);
    }

    private void team(RoutingContext rc)
    {
        prs.team(PolicyService.user(rc), rc.queryParams().get("period"), rc.queryParams().get("team"))
                .onSuccess(rc::json)
                .onFailure(rc::fail);
    }

    private void detail(RoutingContext rc)
    {
        prs.detail(PolicyService.user(rc), Ids.path(rc, "id"))
                .onSuccess(rc::json)
                .onFailure(rc::fail);
    }
}
