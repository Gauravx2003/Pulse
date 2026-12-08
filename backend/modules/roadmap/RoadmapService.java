package com.pulse.modules.roadmap;

import com.pulse.calc.core.CalcService;
import com.pulse.calc.core.CultureParameters;
import com.pulse.calc.work.PromotionReadiness;
import com.pulse.calc.work.RoadmapFormulas;
import com.pulse.platform.audit.AuditService;
import com.pulse.platform.db.SqlExecutor;
import com.pulse.platform.http.ApiException;
import com.pulse.platform.module.ModuleContext;
import com.pulse.platform.notify.NotificationTriggers;
import com.pulse.platform.policy.PolicyService;
import io.vertx.core.Future;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;

import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * The road map (task 15.2, spec growth/roadmap; change roadmap-milestone-completion): milestones (the
 * person proposes and the manager confirms, or the manager adds them confirmed), their progress and the
 * Done request the manager confirms or sends back, promotion readiness from {@code work.promotionReadiness}
 * and the skills matrix the manager rates. Only the person, their manager and {@code all.view} see a road
 * map; a manager never confirms, completes or rates their own (separation of duties). Each change is
 * audited, notifies the person or their direct manager in the same transaction, and drops the road map's
 * cached results.
 */
public final class RoadmapService
{

    public static final String MILESTONE_PROPOSED = "roadmap.milestone.proposed";

    public static final String MILESTONE_CONFIRMED = "roadmap.milestone.confirmed";

    public static final String SKILL_RATED = "roadmap.skill.rated";

    public static final String SKILL_REMOVED = "roadmap.skill.removed";

    public static final String MILESTONE_UPDATED = "roadmap.milestone.updated";

    public static final String MILESTONE_DONE_REQUESTED = "roadmap.milestone.done_requested";

    public static final String MILESTONE_COMPLETED = "roadmap.milestone.completed";

    public static final String MILESTONE_SENT_BACK = "roadmap.milestone.sent_back";

    public static final String TARGET_SET = "roadmap.promotion_target.set";

    public static final String TARGET_CLEARED = "roadmap.promotion_target.cleared";

    public static final List<String> AUDIT_EVENTS = List.of(MILESTONE_PROPOSED, MILESTONE_CONFIRMED, MILESTONE_UPDATED,
            MILESTONE_DONE_REQUESTED, MILESTONE_COMPLETED, MILESTONE_SENT_BACK, SKILL_RATED, SKILL_REMOVED, TARGET_SET,
            TARGET_CLEARED);

    /**
     * Separation of duties: a manager's own milestone or skills.
     */
    public static final String CONFIRM_ACTION = "roadmap.milestone.confirm";

    public static final String RATE_ACTION = "roadmap.skill.rate";

    /**
     * Separation of duties: completing or sending back a milestone on one's own road map.
     */
    public static final String COMPLETE_ACTION = "roadmap.milestone.complete";

    /**
     * Separation of duties: setting or clearing one's own promotion target.
     */
    public static final String TARGET_ACTION = "roadmap.promotion_target.set";

    static final Set<String> LEVELS = Set.of("L1", "L2", "L3", "L4", "L5");

    static final Pattern EPIC_KEY = Pattern.compile("[A-Z][A-Z0-9]+-\\d+");

    static final int MAX_TARGET_TITLE = 120;

    static final int MAX_NOTE = 40;

    static final int MAX_REQUEST_NOTE = 500;

    static final int MIN_REASON = 10;

    static final int MAX_REASON = 500;

    private static final String CONFIRMED = "confirmed";

    private static final String DONE = "done";

    private final ModuleContext ctx;

    private final PolicyService policy;

    RoadmapService(ModuleContext ctx)
    {
        this.ctx = ctx;

        this.policy = ctx.policy();
    }

    /**
     * {@code {person, milestones, readiness, skills: {items, empty}, promotionTarget, can: {propose, confirm,
     * rate, update, requestDone, complete, setTarget}}}; {@code promotionTarget} is
     * {@code {level, title, on: YYYY-MM, epicKey, version}} or null.
     */
    Future<JsonObject> roadmap(JsonObject user, String personId)
    {
        UUID id = UUID.fromString(personId);

        return policy.requireVisible(user, personId, PolicyService.DOMAIN_PERSON).compose(scope ->
        {
            RoadmapRepository repo = new RoadmapRepository(ctx.sql());

            Future<JsonArray> milestones = repo.milestones(scope, id);

            Future<JsonArray> skills = repo.skills(scope, id);

            Future<Object> readiness = ctx.calc().get(RoadmapFormulas.READINESS, new JsonObject().put("person", personId));

            Future<JsonObject> target = repo.target(scope, id);

            return Future.all(milestones, skills, readiness, target).map(all ->
            {
                JsonArray items = new JsonArray();

                for (Object item : skills.result())
                {
                    JsonObject skill = (JsonObject) item;

                    items.add(skill.copy().put("gap", PromotionReadiness.gap(skill.getInteger("current"), skill.getInteger("needed"))));
                }

                boolean manager = manages(user, personId);

                boolean own = self(user, personId);

                return new JsonObject()
                        .put("person", personId)
                        .put("milestones", milestones.result())
                        .put("readiness", readiness.result())
                        .put("skills", new JsonObject().put("items", items).put("empty", items.isEmpty()))
                        .put("promotionTarget", target.result())
                        .put("can", new JsonObject()
                                .put("propose", manager || own)
                                .put("confirm", manager)
                                .put("rate", manager)
                                .put("update", manager || own)
                                .put("requestDone", own)
                                .put("complete", manager)
                                .put("setTarget", manager));
            });
        });
    }

    /**
     * Adds a milestone for the person. The person's own proposal shows Proposed until the manager confirms
     * it, and their direct manager is notified; a milestone the manager adds is agreed at once (Confirmed,
     * design decision 3) and the person is notified.
     */
    Future<JsonObject> propose(JsonObject user, String personId, String title, String when, String value)
    {
        String outcome = title == null ? "" : title.strip();

        String period = when == null ? "" : when.strip();

        if (outcome.isEmpty())
        {
            return Future.failedFuture(ApiException.badRequest("invalid_field", "Describe the outcome.").field("title"));
        }

        if (period.isEmpty())
        {
            return Future.failedFuture(ApiException.badRequest("invalid_field", "Say when.").field("when"));
        }

        if (value != null && !value.isBlank() && !CultureParameters.VALUES.contains(value))
        {
            return Future.failedFuture(ApiException.badRequest("invalid_field", "Choose one of the culture values.").field("value"));
        }

        return policy.requireVisible(user, personId, PolicyService.DOMAIN_PERSON).compose(scope ->
        {
            if (!self(user, personId) && !manages(user, personId))
            {
                return Future.failedFuture(ApiException.forbidden("no_access", "Only the person or their manager proposes milestones."));
            }

            boolean manager = manages(user, personId);

            UUID person = UUID.fromString(personId);

            return ctx.sql().inTransaction(tx ->
            {
                RoadmapRepository repo = new RoadmapRepository(tx);

                return repo.propose(person, outcome, period, value == null || value.isBlank() ? null : value, userId(user), manager)
                        .compose(saved ->
                        {
                            String id = saved.getString("id");

                            Future<Void> audited = audit(tx, user, MILESTONE_PROPOSED, id, personId);

                            if (manager)
                            {
                                return audited
                                        .compose(v -> audit(tx, user, MILESTONE_CONFIRMED, id, personId))
                                        .compose(v -> notifyUser(tx, user, repo.userOf(person),
                                                to -> NotificationTriggers.milestoneAdded(to, personId, outcome, id)))
                                        .map(saved);
                            }

                            return audited
                                    .compose(v -> notifyUser(tx, user, repo.managerOf(person),
                                            to -> NotificationTriggers.milestoneProposed(to, personId, saved.getString("personName"), outcome, id)))
                                    .map(saved);
                        });
            });
        }).onSuccess(saved -> changed());
    }

    /**
     * The manager confirms a proposed milestone on the version they saw; the person is notified.
     */
    Future<JsonObject> confirm(JsonObject user, UUID milestoneId, int version, JsonObject request)
    {
        return policy.scope(user, PolicyService.DOMAIN_PERSON).compose(scope -> ctx.sql().inTransaction(tx ->
        {
            RoadmapRepository repo = new RoadmapRepository(tx);

            return repo.lockMilestone(scope, milestoneId).compose(milestone ->
            {
                if (milestone == null)
                {
                    return Future.failedFuture(ApiException.notFound("not_found", "Milestone not found."));
                }

                String personId = milestone.getString("personId");

                return policy.refuseSelf(user, CONFIRM_ACTION, personId, null, request).compose(v ->
                {
                    if (CONFIRMED.equals(milestone.getString("status")))
                    {
                        return Future.failedFuture(ApiException.unprocessable("already_confirmed", "This milestone is already confirmed."));
                    }

                    return repo.confirm(milestoneId, userId(user), version)
                            .compose(saved -> audit(tx, user, MILESTONE_CONFIRMED, milestoneId.toString(), personId)
                                    .compose(a -> notifyUser(tx, user, repo.userOf(UUID.fromString(personId)),
                                            to -> NotificationTriggers.milestoneConfirmed(to, personId, user.getString("name"),
                                                    saved.getString("title"), milestoneId.toString())))
                                    .map(saved));
                });
            });
        })).onSuccess(saved -> changed());
    }

    /**
     * Sets the stage ({@code now}/{@code next}), progress (0-100) and status note of a confirmed milestone
     * that isn't done (design decision 2). The manager may set all three; the person may only move their
     * milestone to In progress and set its progress. A null argument keeps the current value.
     */
    Future<JsonObject> update(JsonObject user, UUID milestoneId, int version, String stage, Integer progressPct, String note)
    {
        String status = note == null ? null : note.strip();

        if (stage == null && progressPct == null && status == null)
        {
            return Future.failedFuture(ApiException.badRequest("invalid_field", "Send a stage, a progress or a note.").field("stage"));
        }

        if (stage != null && !"now".equals(stage) && !"next".equals(stage))
        {
            return Future.failedFuture(ApiException.badRequest("invalid_field", "Choose In progress or Up next.").field("stage"));
        }

        if (progressPct != null && (progressPct < 0 || progressPct > 100))
        {
            return Future.failedFuture(ApiException.badRequest("invalid_field", "Progress is 0 to 100%.").field("progressPct"));
        }

        if (status != null && (status.isEmpty() || status.length() > MAX_NOTE))
        {
            return Future.failedFuture(ApiException.badRequest("invalid_field",
                    "Keep the status note to 1-" + MAX_NOTE + " characters.").field("note"));
        }

        return onMilestone(user, milestoneId, version, (tx, repo, milestone) ->
        {
            String personId = milestone.getString("personId");

            if (!manages(user, personId))
            {
                if (!self(user, personId))
                {
                    return Future.failedFuture(ApiException.forbidden("no_access", "Only the person or their manager updates a milestone."));
                }

                if ((stage != null && !"now".equals(stage)) || status != null)
                {
                    return Future.failedFuture(ApiException.forbidden("no_access",
                            "You can move your milestone to In progress and set its progress; your manager sets the rest."));
                }
            }

            return open(milestone)
                    .compose(v -> repo.update(milestoneId, stage, progressPct, status, version))
                    .compose(saved -> written(tx, user, MILESTONE_UPDATED, saved, milestone));
        });
    }

    /**
     * The person asks their manager to mark a confirmed milestone Done, with an optional note; an earlier
     * send-back is cleared and the direct manager is notified.
     */
    Future<JsonObject> requestDone(JsonObject user, UUID milestoneId, int version, String note)
    {
        String text = note == null || note.isBlank() ? null : note.strip();

        if (text != null && text.length() > MAX_REQUEST_NOTE)
        {
            return Future.failedFuture(ApiException.badRequest("invalid_field",
                    "Keep the note to " + MAX_REQUEST_NOTE + " characters.").field("note"));
        }

        return onMilestone(user, milestoneId, version, (tx, repo, milestone) ->
        {
            String personId = milestone.getString("personId");

            if (!self(user, personId))
            {
                return Future.failedFuture(ApiException.forbidden("no_access", "Only the person requests Done on their milestone."));
            }

            return open(milestone)
                    .compose(v -> repo.requestDone(milestoneId, userId(user), text, version))
                    .compose(saved -> written(tx, user, MILESTONE_DONE_REQUESTED, saved, milestone))
                    .compose(saved -> notifyUser(tx, user, repo.managerOf(UUID.fromString(personId)),
                            to -> NotificationTriggers.milestoneDoneRequested(to, personId, saved.getString("personName"),
                                    saved.getString("title"), milestoneId.toString()))
                            .map(saved));
        });
    }

    /**
     * The manager marks a confirmed milestone Done at 100%, deciding a pending request or with none; the
     * person is notified. Never on one's own road map.
     */
    Future<JsonObject> complete(JsonObject user, UUID milestoneId, int version, JsonObject request)
    {
        return onMilestone(user, milestoneId, version, (tx, repo, milestone) ->
        {
            String personId = milestone.getString("personId");

            return policy.refuseSelf(user, COMPLETE_ACTION, personId, null, request)
                    .compose(v -> open(milestone))
                    .compose(v -> repo.complete(milestoneId, userId(user), version))
                    .compose(saved -> written(tx, user, MILESTONE_COMPLETED, saved, milestone))
                    .compose(saved -> notifyUser(tx, user, repo.userOf(UUID.fromString(personId)),
                            to -> NotificationTriggers.milestoneDone(to, personId, saved.getString("title"), milestoneId.toString()))
                            .map(saved));
        });
    }

    /**
     * The manager sends a pending Done request back with a reason of at least {@value #MIN_REASON}
     * characters; the stage is unchanged, the reason shows on the milestone and the person is notified.
     */
    Future<JsonObject> sendBack(JsonObject user, UUID milestoneId, int version, String reason, JsonObject request)
    {
        String text = reason == null ? "" : reason.strip();

        if (text.length() < MIN_REASON || text.length() > MAX_REASON)
        {
            return Future.failedFuture(ApiException.badRequest("invalid_field",
                    "Give a reason of " + MIN_REASON + "-" + MAX_REASON + " characters.").field("reason"));
        }

        return onMilestone(user, milestoneId, version, (tx, repo, milestone) ->
        {
            String personId = milestone.getString("personId");

            return policy.refuseSelf(user, COMPLETE_ACTION, personId, null, request)
                    .compose(v -> open(milestone))
                    .compose(v -> milestone.getValue("doneRequest") == null
                            ? Future.failedFuture(ApiException.unprocessable("no_request", "There is no Done request to send back."))
                            : repo.sendBack(milestoneId, userId(user), text, version))
                    .compose(saved -> written(tx, user, MILESTONE_SENT_BACK, saved, milestone))
                    .compose(saved -> notifyUser(tx, user, repo.userOf(UUID.fromString(personId)),
                            to -> NotificationTriggers.milestoneSentBack(to, personId, saved.getString("title"), milestoneId.toString()))
                            .map(saved));
        });
    }

    /**
     * The manager rates a skill against the level guide: current level 0-5 and the level the next role
     * needs 1-5.
     */
    Future<JsonObject> rate(JsonObject user, String personId, String skill, int current, int needed, JsonObject request)
    {
        String name = skill == null ? "" : skill.strip();

        if (name.isEmpty())
        {
            return Future.failedFuture(ApiException.badRequest("invalid_field", "Name the skill.").field("skill"));
        }

        return policy.requireVisible(user, personId, PolicyService.DOMAIN_PERSON)
                .compose(scope -> policy.refuseSelf(user, RATE_ACTION, personId, null, request))
                .compose(v -> ctx.sql().inTransaction(tx -> new RoadmapRepository(tx)
                        .rate(UUID.fromString(personId), name, current, needed, userId(user))
                        .compose(saved -> audit(tx, user, SKILL_RATED, saved.getString("id"), personId)
                                .map(saved.put("gap", PromotionReadiness.gap(current, needed))))))
                .onSuccess(saved -> changed());
    }

    /**
     * The manager removes a skill from the matrix. Idempotent, as a DELETE: removing a skill that is
     * already gone succeeds and records nothing (task 13.5 contract matrix).
     */
    Future<Void> removeSkill(JsonObject user, String personId, UUID skillId, JsonObject request)
    {
        return policy.requireVisible(user, personId, PolicyService.DOMAIN_PERSON)
                .compose(scope -> policy.refuseSelf(user, RATE_ACTION, personId, null, request))
                .compose(v -> ctx.sql().inTransaction(tx -> new RoadmapRepository(tx).removeSkill(UUID.fromString(personId), skillId)
                        .compose(n -> n == 0
                                ? Future.<Void>succeededFuture()
                                : audit(tx, user, SKILL_REMOVED, skillId.toString(), personId))))
                .onSuccess(v -> changed());
    }

    /**
     * The manager sets or changes the person's promotion target (design decision 2): level L1-L5, a title,
     * the target month ({@code YYYY-MM}, no earlier than last month, stored as its first day) and an
     * optional cross-team epic key in Jira form. {@code version} is required once a target exists: a stale
     * or missing one is 409, as is a version for a target that was cleared meanwhile. Never on one's own
     * road map; the person is notified.
     */
    Future<JsonObject> setTarget(JsonObject user, String personId, Integer version, String level, String title, String targetOn,
                                 String epicKey, JsonObject request)
    {
        String name = title == null ? "" : title.strip();

        String key = epicKey == null || epicKey.isBlank() ? null : epicKey.strip();

        if (level == null || !LEVELS.contains(level))
        {
            return Future.failedFuture(ApiException.badRequest("invalid_field", "Choose a level from L1 to L5.").field("targetLevel"));
        }

        if (name.isEmpty() || name.length() > MAX_TARGET_TITLE)
        {
            return Future.failedFuture(ApiException.badRequest("invalid_field",
                    "Name the target role in 1-" + MAX_TARGET_TITLE + " characters.").field("targetTitle"));
        }

        YearMonth month = month(targetOn);

        if (month == null)
        {
            return Future.failedFuture(ApiException.badRequest("invalid_field", "Pick the target month (YYYY-MM).").field("targetOn"));
        }

        YearMonth earliest = YearMonth.from(today()).minusMonths(1);

        if (month.isBefore(earliest))
        {
            return Future.failedFuture(ApiException.badRequest("invalid_field", "Pick " + earliest + " or later.").field("targetOn"));
        }

        if (key != null && !EPIC_KEY.matcher(key).matches())
        {
            return Future.failedFuture(ApiException.badRequest("invalid_field", "Use a Jira key such as PLAT-1234.")
                    .field("crossTeamEpicKey"));
        }

        UUID person = UUID.fromString(personId);

        LocalDate on = month.atDay(1);

        return policy.requireVisible(user, personId, PolicyService.DOMAIN_PERSON)
                .compose(scope -> policy.refuseSelf(user, TARGET_ACTION, personId, null, request).map(scope))
                .compose(scope -> ctx.sql().inTransaction(tx ->
                {
                    RoadmapRepository repo = new RoadmapRepository(tx);

                    return repo.target(scope, person).compose(current ->
                    {
                        if (current == null ? version != null : !current.getInteger("version").equals(version))
                        {
                            return Future.failedFuture(staleTarget(current));
                        }

                        return repo.setTarget(person, level, name, on, key, userId(user), version)
                                .compose(saved -> saved == null
                                        ? repo.target(scope, person).compose(now -> Future.<JsonObject>failedFuture(staleTarget(now)))
                                        : Future.succeededFuture(saved))
                                .compose(saved -> audit(tx, user, TARGET_SET, personId, personId)
                                        .compose(v -> notifyUser(tx, user, repo.userOf(person),
                                                to -> NotificationTriggers.promotionTargetSet(to, personId, level, name, on)))
                                        .map(saved));
                    });
                }))
                .onSuccess(saved -> changed());
    }

    /**
     * The manager clears the person's promotion target. Idempotent, as a DELETE: clearing a target that
     * is already gone succeeds and records nothing. Never on one's own road map.
     */
    Future<Void> clearTarget(JsonObject user, String personId, JsonObject request)
    {
        return policy.requireVisible(user, personId, PolicyService.DOMAIN_PERSON)
                .compose(scope -> policy.refuseSelf(user, TARGET_ACTION, personId, null, request))
                .compose(v -> ctx.sql().inTransaction(tx -> new RoadmapRepository(tx).clearTarget(UUID.fromString(personId))
                        .compose(n -> n == 0
                                ? Future.<Void>succeededFuture()
                                : audit(tx, user, TARGET_CLEARED, personId, personId))))
                .onSuccess(v -> changed());
    }

    // ------------------------------------------------------------------ helpers

    /**
     * {@code YYYY-MM} as a month, or null.
     */
    private static YearMonth month(String value)
    {
        if (value == null || !value.strip().matches("\\d{4}-\\d{2}"))
        {
            return null;
        }

        try
        {
            return YearMonth.parse(value.strip());
        }
        catch (DateTimeParseException e)
        {
            return null;
        }
    }

    /**
     * 409 for a promotion target that changed since it was read, or that appeared (or went) since then.
     */
    private static ApiException staleTarget(JsonObject current)
    {
        ApiException conflict = ApiException.conflict("stale_version", "This changed since you opened it. Review and try again.");

        return current == null ? conflict : conflict.currentVersion(current.getInteger("version"));
    }

    private LocalDate today()
    {
        return ctx.calc().clock().today();
    }

    /**
     * One write on a visible milestone: locks it in a transaction (404 when it isn't visible or doesn't
     * exist), refuses a stale {@code version} with 409 {@code stale_version}, runs {@code step} and drops
     * the cached results once committed.
     */
    private Future<JsonObject> onMilestone(JsonObject user, UUID milestoneId, int version, MilestoneStep step)
    {
        return policy.scope(user, PolicyService.DOMAIN_PERSON).compose(scope -> ctx.sql().inTransaction(tx ->
        {
            RoadmapRepository repo = new RoadmapRepository(tx);

            return repo.lockMilestone(scope, milestoneId).compose(milestone ->
            {
                if (milestone == null)
                {
                    return Future.failedFuture(ApiException.notFound("not_found", "Milestone not found."));
                }

                if (milestone.getInteger("version") != version)
                {
                    return Future.failedFuture(stale(milestone));
                }

                return step.run(tx, repo, milestone);
            });
        })).onSuccess(saved -> changed());
    }

    /**
     * A write on one locked milestone.
     */
    @FunctionalInterface
    private interface MilestoneStep
    {
        Future<JsonObject> run(SqlExecutor tx, RoadmapRepository repo, JsonObject milestone);
    }

    /**
     * Succeeds when the milestone is agreed and not done yet: 422 {@code not_confirmed} or
     * {@code already_done} otherwise.
     */
    private static Future<Void> open(JsonObject milestone)
    {
        if (!CONFIRMED.equals(milestone.getString("status")))
        {
            return Future.failedFuture(ApiException.unprocessable("not_confirmed", "This milestone isn't confirmed yet."));
        }

        if (DONE.equals(milestone.getString("stage")))
        {
            return Future.failedFuture(ApiException.unprocessable("already_done", "This milestone is already done."));
        }

        return Future.succeededFuture();
    }

    /**
     * Audits a version-checked write; a null {@code saved} (the version did not match) is 409.
     */
    private static Future<JsonObject> written(SqlExecutor tx, JsonObject user, String event, JsonObject saved, JsonObject before)
    {
        if (saved == null)
        {
            return Future.failedFuture(stale(before));
        }

        return audit(tx, user, event, saved.getString("id"), saved.getString("personId")).map(saved);
    }

    private static ApiException stale(JsonObject milestone)
    {
        return ApiException.conflict("stale_version", "This changed since you opened it. Review and try again.")
                .currentVersion(milestone.getInteger("version"));
    }

    /**
     * Notifies {@code recipient} in the write's transaction, skipping it when it is null (no account, no
     * manager) or is the acting user.
     */
    private Future<Void> notifyUser(SqlExecutor tx, JsonObject user, Future<String> recipient, Function<String, JsonObject> notice)
    {
        return recipient.compose(to -> to == null || to.equalsIgnoreCase(user.getString("id"))
                ? Future.<Void>succeededFuture()
                : ctx.notifications().notify(tx, notice.apply(to)).<Void>mapEmpty());
    }

    private static boolean self(JsonObject user, String personId)
    {
        return personId.equals(user.getString("personId"));
    }

    /**
     * A manager of the person: holds team.view or all.view and is not the person (visibility is checked
     * by the caller).
     */
    private static boolean manages(JsonObject user, String personId)
    {
        Set<String> held = PolicyService.permissions(user);

        return (held.contains("team.view") || held.contains("all.view")) && !self(user, personId);
    }

    private static UUID userId(JsonObject user)
    {
        return UUID.fromString(user.getString("id"));
    }

    private static Future<Void> audit(SqlExecutor tx, JsonObject user, String event, String targetId, String personId)
    {
        return AuditService.record(tx, AuditService.entry(user, event, "roadmap", targetId, new JsonObject().put("personId", personId)));
    }

    private void changed()
    {
        ctx.calc().invalidate(RoadmapFormulas.ROADMAP);

        CalcService.publish(ctx.vertx(), RoadmapFormulas.ROADMAP);
    }
}
