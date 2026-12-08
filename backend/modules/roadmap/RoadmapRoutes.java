package com.pulse.modules.roadmap;

import com.pulse.platform.http.BodySchema;
import com.pulse.platform.http.ExpectedVersion;
import com.pulse.platform.http.Ids;
import com.pulse.platform.module.ModuleContext;
import com.pulse.platform.policy.PolicyService;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;

/**
 * The road map under {@code /api/v1/roadmap} (task 15.2), written to {@code docs/backend-guide.md}:
 * permission first, then the body schema; visibility and separation of duties in {@link RoadmapService}.
 * Confirming, completing and sending back milestones, rating skills and setting the promotion target are
 * for managers ({@code team.view} or {@code all.view}); updating a milestone and requesting Done are open to
 * every viewer, and the service checks the person or their manager (change roadmap-milestone-completion).
 */
public final class RoadmapRoutes
{

    private static final String[] VIEW = {"self.view", "team.view", "all.view"};

    private static final String[] MANAGE = {"team.view", "all.view"};

    static final BodySchema PROPOSE = BodySchema.object()
            .string("title", 200)
            .string("when", 40)
            .string("value", 60)
            .required("title", "when");

    static final BodySchema CONFIRM = BodySchema.object()
            .integer("version", 1, Integer.MAX_VALUE);

    static final BodySchema RATE = BodySchema.object()
            .string("skill", 80)
            .integer("current", 0, 5)
            .integer("needed", 1, 5)
            .required("skill", "current", "needed");

    static final BodySchema UPDATE = BodySchema.object()
            .integer("version", 1, Integer.MAX_VALUE)
            .string("stage", 10)
            .integer("progressPct", 0, 100)
            .string("note", RoadmapService.MAX_NOTE);

    static final BodySchema REQUEST_DONE = BodySchema.object()
            .integer("version", 1, Integer.MAX_VALUE)
            .string("note", RoadmapService.MAX_REQUEST_NOTE);

    static final BodySchema SEND_BACK = BodySchema.object()
            .integer("version", 1, Integer.MAX_VALUE)
            .string("reason", RoadmapService.MAX_REASON)
            .required("reason");

    static final BodySchema TARGET = BodySchema.object()
            .integer("version", 1, Integer.MAX_VALUE)
            .oneOf("targetLevel", "L1", "L2", "L3", "L4", "L5")
            .string("targetTitle", RoadmapService.MAX_TARGET_TITLE)
            .string("targetOn", 7)
            .string("crossTeamEpicKey", 40)
            .required("targetLevel", "targetTitle", "targetOn");

    private final PolicyService policy;

    private final RoadmapService roadmap;

    RoadmapRoutes(ModuleContext ctx)
    {
        this.policy = ctx.policy();

        this.roadmap = new RoadmapService(ctx);
    }

    void mount(Router router)
    {
        // GET /api/v1/roadmap/people/:personId
        router.get("/people/:personId").handler(policy.requiresAny(VIEW)).handler(this::get);

        // POST /api/v1/roadmap/people/:personId/milestones  {"title": "…", "when": "Q1 2027", "value": "Collaboration"}
        router.post("/people/:personId/milestones").handler(policy.requiresAny(VIEW)).handler(PROPOSE.handler()).handler(this::propose);

        // POST /api/v1/roadmap/milestones/:id/confirm  {"version": 1}
        router.post("/milestones/:id/confirm").handler(policy.requiresAny(MANAGE)).handler(CONFIRM.handler()).handler(this::confirm);

        // PUT /api/v1/roadmap/people/:personId/skills  {"skill": "Mentoring", "current": 2, "needed": 4}
        router.put("/people/:personId/skills").handler(policy.requiresAny(MANAGE)).handler(RATE.handler()).handler(this::rate);

        // DELETE /api/v1/roadmap/people/:personId/skills/:id
        router.delete("/people/:personId/skills/:id").handler(policy.requiresAny(MANAGE)).handler(this::removeSkill);

        // PATCH /api/v1/roadmap/milestones/:id  {"version": 3, "stage": "now", "progressPct": 40, "note": "On track"}
        router.patch("/milestones/:id").handler(policy.requiresAny(VIEW)).handler(UPDATE.handler()).handler(this::update);

        // POST /api/v1/roadmap/milestones/:id/request-done  {"version": 4, "note": "Rolled out to both clusters"}
        router.post("/milestones/:id/request-done").handler(policy.requiresAny(VIEW)).handler(REQUEST_DONE.handler())
                .handler(this::requestDone);

        // POST /api/v1/roadmap/milestones/:id/complete  {"version": 5}
        router.post("/milestones/:id/complete").handler(policy.requiresAny(MANAGE)).handler(CONFIRM.handler()).handler(this::complete);

        // POST /api/v1/roadmap/milestones/:id/send-back  {"version": 5, "reason": "Rollout to the second cluster is still pending"}
        router.post("/milestones/:id/send-back").handler(policy.requiresAny(MANAGE)).handler(SEND_BACK.handler()).handler(this::sendBack);

        // PUT /api/v1/roadmap/people/:personId/promotion-target
        //     {"version": 1, "targetLevel": "L3", "targetTitle": "Senior Engineer", "targetOn": "2027-04", "crossTeamEpicKey": "PLAT-2231"}
        router.put("/people/:personId/promotion-target").handler(policy.requiresAny(MANAGE)).handler(TARGET.handler())
                .handler(this::setTarget);

        // DELETE /api/v1/roadmap/people/:personId/promotion-target
        router.delete("/people/:personId/promotion-target").handler(policy.requiresAny(MANAGE)).handler(this::clearTarget);
    }

    private void get(RoutingContext rc)
    {
        roadmap.roadmap(PolicyService.user(rc), Ids.path(rc, "personId").toString())
                .onSuccess(rc::json)
                .onFailure(rc::fail);
    }

    private void propose(RoutingContext rc)
    {
        JsonObject body = BodySchema.body(rc);

        roadmap.propose(PolicyService.user(rc), Ids.path(rc, "personId").toString(), body.getString("title"), body.getString("when"),
                        body.getString("value"))
                .onSuccess(saved ->
                {
                    rc.response().setStatusCode(201);

                    rc.json(saved);
                })
                .onFailure(rc::fail);
    }

    private void confirm(RoutingContext rc)
    {
        roadmap.confirm(PolicyService.user(rc), Ids.path(rc, "id"), ExpectedVersion.of(rc, BodySchema.body(rc)), policy.request(rc))
                .onSuccess(rc::json)
                .onFailure(rc::fail);
    }

    private void rate(RoutingContext rc)
    {
        JsonObject body = BodySchema.body(rc);

        roadmap.rate(PolicyService.user(rc), Ids.path(rc, "personId").toString(), body.getString("skill"), body.getInteger("current"),
                        body.getInteger("needed"), policy.request(rc))
                .onSuccess(rc::json)
                .onFailure(rc::fail);
    }

    private void update(RoutingContext rc)
    {
        JsonObject body = BodySchema.body(rc);

        roadmap.update(PolicyService.user(rc), Ids.path(rc, "id"), ExpectedVersion.of(rc, body), body.getString("stage"),
                        body.getInteger("progressPct"), body.getString("note"))
                .onSuccess(rc::json)
                .onFailure(rc::fail);
    }

    private void requestDone(RoutingContext rc)
    {
        JsonObject body = BodySchema.body(rc);

        roadmap.requestDone(PolicyService.user(rc), Ids.path(rc, "id"), ExpectedVersion.of(rc, body), body.getString("note"))
                .onSuccess(rc::json)
                .onFailure(rc::fail);
    }

    private void complete(RoutingContext rc)
    {
        roadmap.complete(PolicyService.user(rc), Ids.path(rc, "id"), ExpectedVersion.of(rc, BodySchema.body(rc)), policy.request(rc))
                .onSuccess(rc::json)
                .onFailure(rc::fail);
    }

    private void sendBack(RoutingContext rc)
    {
        JsonObject body = BodySchema.body(rc);

        roadmap.sendBack(PolicyService.user(rc), Ids.path(rc, "id"), ExpectedVersion.of(rc, body), body.getString("reason"),
                        policy.request(rc))
                .onSuccess(rc::json)
                .onFailure(rc::fail);
    }

    private void setTarget(RoutingContext rc)
    {
        JsonObject body = BodySchema.body(rc);

        roadmap.setTarget(PolicyService.user(rc), Ids.path(rc, "personId").toString(), body.getInteger("version"),
                        body.getString("targetLevel"), body.getString("targetTitle"), body.getString("targetOn"),
                        body.getString("crossTeamEpicKey"), policy.request(rc))
                .onSuccess(rc::json)
                .onFailure(rc::fail);
    }

    private void clearTarget(RoutingContext rc)
    {
        roadmap.clearTarget(PolicyService.user(rc), Ids.path(rc, "personId").toString(), policy.request(rc))
                .onSuccess(v -> rc.response().setStatusCode(204).end())
                .onFailure(rc::fail);
    }

    private void removeSkill(RoutingContext rc)
    {
        roadmap.removeSkill(PolicyService.user(rc), Ids.path(rc, "personId").toString(), Ids.path(rc, "id"), policy.request(rc))
                .onSuccess(v -> rc.response().setStatusCode(204).end())
                .onFailure(rc::fail);
    }
}
