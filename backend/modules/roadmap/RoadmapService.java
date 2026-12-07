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
 * The road map (task 15.2, spec growth/roadmap): milestones (the person proposes and the manager confirms;
 * a milestone the manager adds is confirmed at once), promotion readiness from {@code work.promotionReadiness} and the skills matrix the
 * manager rates. Only the person, their manager and {@code all.view} see a road map; a manager never
 * confirms or rates their own (separation of duties). Each change is audited and drops the road map's
 * cached results. Notifications go out in the write's transaction, never to the acting user.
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

    public static final List<String> AUDIT_EVENTS = List.of(MILESTONE_PROPOSED, MILESTONE_CONFIRMED, SKILL_RATED, SKILL_REMOVED,
            MILESTONE_UPDATED, MILESTONE_DONE_REQUESTED, MILESTONE_COMPLETED, MILESTONE_SENT_BACK, TARGET_SET, TARGET_CLEARED);

    /**
     * Separation of duties: a manager's own milestone or skills.
     */
    public static final String CONFIRM_ACTION = "roadmap.milestone.confirm";

    public static final String RATE_ACTION = "roadmap.skill.rate";

    /**
     * Separation of duties: completing a milestone or sending its Done request back.
     */
    public static final String COMPLETE_ACTION = "roadmap.milestone.complete";

    /**
     * Separation of duties: setting or clearing one's own promotion target.
     */
    public static final String TARGET_ACTION = "roadmap.promotion_target.set";

    static final List<String> LEVELS = List.of("L1", "L2", "L3", "L4", "L5");

    static final int MAX_TARGET_TITLE = 80;

    /**
     * A Jira issue key, such as {@code PLAT-1234}.
     */
    static final Pattern EPIC_KEY = Pattern.compile("[A-Z][A-Z0-9]+-\\d+");

    /**
     * Longest status note, Done request note; shortest send-back reason (design decision 2).
     */
    static final int MAX_NOTE = 40;

    static final int MAX_REQUEST_NOTE = 500;

    static final int MIN_REASON = 10;

    private static final String DONE = "done";

    private static final String CONFIRMED = "confirmed";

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
     * {@code {level, title, on: YYYY-MM, epicKey, version}} or null. The {@code can} flags are per road map:
     * the screen also checks a milestone's status and stage.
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
     * it, and their direct manager is notified; a milestone the manager adds is confirmed at once (audited
     * as proposed and confirmed) and the person is notified (change roadmap-milestone-completion, design
     * decision 3).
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
                            String milestoneId = saved.getString("id");

                            Future<Void> audited = audit(tx, user, MILESTONE_PROPOSED, milestoneId, personId);

                            if (manager)
                            {
                                return audited
                                        .compose(v -> audit(tx, user, MILESTONE_CONFIRMED, milestoneId, personId))
                                        .compose(v -> repo.userOf(person))
                                        .compose(to -> notify(tx, user, to, recipient ->
                                                NotificationTriggers.milestoneAdded(recipient, personId, outcome, milestoneId)))
                                        .map(saved);
                            }

                            return audited
                                    .compose(v -> repo.managerOf(person))
                                    .compose(to -> notify(tx, user, to, recipient ->
                                            NotificationTriggers.milestoneProposed(recipient, personId, saved.getString("personName"), outcome,
                                                    milestoneId)))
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
                                    .compose(audited -> repo.userOf(UUID.fromString(personId)))
                                    .compose(to -> notify(tx, user, to, recipient -> NotificationTriggers.milestoneConfirmed(recipient,
                                            personId, user.getString("name"), milestone.getString("title"), milestoneId.toString())))
                                    .map(saved));
                });
            });
        })).onSuccess(saved -> changed());
    }

    /**
     * Updates a confirmed milestone that isn't done on the version the editor saw: the manager sets the stage
     * ({@code now}/{@code next}), progress and status note; the person may only move it to {@code now} and
     * set progress. A null field keeps its value. Not notified (design risk "notification spam").
     */
    Future<JsonObject> update(JsonObject user, UUID milestoneId, int version, String stage, Integer progressPct, String note)
    {
        String status = note == null ? null : note.strip();

        if (stage == null && progressPct == null && status == null)
        {
            return Future.failedFuture(ApiException.badRequest("invalid_field", "Send a stage, progress or note.").field("stage"));
        }

        if (stage != null && !"now".equals(stage) && !"next".equals(stage))
        {
            return Future.failedFuture(ApiException.badRequest("invalid_field", "The stage is now or next; Done has its own action.")
                    .field("stage"));
        }

        if (progressPct != null && (progressPct < 0 || progressPct > 100))
        {
            return Future.failedFuture(ApiException.badRequest("invalid_field", "Progress is 0 to 100.").field("progressPct"));
        }

        if (status != null && (status.isEmpty() || status.length() > MAX_NOTE))
        {
            return Future.failedFuture(ApiException.badRequest("invalid_field", "The note is 1 to " + MAX_NOTE + " characters.")
                    .field("note"));
        }

        return withOpenMilestone(user, milestoneId, version, (repo, tx, milestone) ->
        {
            String personId = milestone.getString("personId");

            if (!manages(user, personId))
            {
                if (!self(user, personId))
                {
                    return Future.failedFuture(ApiException.forbidden("no_access", "Only the person or their manager updates a milestone."));
                }

                if (status != null || "next".equals(stage))
                {
                    return Future.failedFuture(ApiException.forbidden("no_access",
                            "You can move your milestone to In progress and set its progress; your manager sets the rest."));
                }
            }

            return repo.update(milestoneId, stage, progressPct, status, version)
                    .compose(saved -> saved == null ? stale(milestone) : audit(tx, user, MILESTONE_UPDATED, milestoneId.toString(), personId)
                            .map(saved));
        });
    }

    /**
     * The person asks their manager to mark a confirmed milestone Done, with an optional note; clears an
     * earlier send-back and notifies the direct manager.
     */
    Future<JsonObject> requestDone(JsonObject user, UUID milestoneId, int version, String note)
    {
        String text = note == null || note.isBlank() ? null : note.strip();

        if (text != null && text.length() > MAX_REQUEST_NOTE)
        {
            return Future.failedFuture(ApiException.badRequest("invalid_field", "The note is at most " + MAX_REQUEST_NOTE + " characters.")
                    .field("note"));
        }

        return withOpenMilestone(user, milestoneId, version, (repo, tx, milestone) ->
        {
            String personId = milestone.getString("personId");

            if (!self(user, personId))
            {
                return Future.failedFuture(ApiException.forbidden("no_access", "Only the person requests Done on their milestone."));
            }

            return repo.requestDone(milestoneId, userId(user), text, version).compose(saved -> saved == null ? stale(milestone)
                    : audit(tx, user, MILESTONE_DONE_REQUESTED, milestoneId.toString(), personId)
                            .compose(v -> repo.managerOf(UUID.fromString(personId)))
                            .compose(to -> notify(tx, user, to, recipient -> NotificationTriggers.milestoneDoneRequested(recipient, personId,
                                    milestone.getString("personName"), milestone.getString("title"), milestoneId.toString())))
                            .map(saved));
        });
    }

    /**
     * The manager marks a confirmed milestone Done at 100%, with or without a pending request (which it
     * clears); the person is notified. Never on their own road map.
     */
    Future<JsonObject> complete(JsonObject user, UUID milestoneId, int version, JsonObject request)
    {
        return withOpenMilestone(user, milestoneId, version, (repo, tx, milestone) ->
        {
            String personId = milestone.getString("personId");

            return policy.refuseSelf(user, COMPLETE_ACTION, personId, null, request)
                    .compose(v -> requireManager(user, personId))
                    .compose(v -> repo.complete(milestoneId, userId(user), version))
                    .compose(saved -> saved == null ? stale(milestone) : audit(tx, user, MILESTONE_COMPLETED, milestoneId.toString(), personId)
                            .compose(v -> repo.userOf(UUID.fromString(personId)))
                            .compose(to -> notify(tx, user, to, recipient -> NotificationTriggers.milestoneDone(recipient, personId,
                                    milestone.getString("title"), milestoneId.toString())))
                            .map(saved));
        });
    }

    /**
     * The manager sends a pending Done request back with a reason of at least {@value #MIN_REASON}
     * characters; the stage is unchanged, the reason shows on the milestone and the person is notified
     * (without the reason). Never on their own road map.
     */
    Future<JsonObject> sendBack(JsonObject user, UUID milestoneId, int version, String reason, JsonObject request)
    {
        String text = reason == null ? "" : reason.strip();

        if (text.length() < MIN_REASON)
        {
            return Future.failedFuture(ApiException.badRequest("invalid_field", "Give a reason of at least " + MIN_REASON + " characters.")
                    .field("reason"));
        }

        return withOpenMilestone(user, milestoneId, version, (repo, tx, milestone) ->
        {
            String personId = milestone.getString("personId");

            return policy.refuseSelf(user, COMPLETE_ACTION, personId, null, request)
                    .compose(v -> requireManager(user, personId))
                    .compose(v -> milestone.getJsonObject("doneRequest") == null
                            ? Future.failedFuture(ApiException.unprocessable("no_request", "There is no Done request to send back."))
                            : repo.sendBack(milestoneId, userId(user), text, version))
                    .compose(saved -> saved == null ? stale(milestone) : audit(tx, user, MILESTONE_SENT_BACK, milestoneId.toString(), personId)
                            .compose(v -> repo.userOf(UUID.fromString(personId)))
                            .compose(to -> notify(tx, user, to, recipient -> NotificationTriggers.milestoneSentBack(recipient, personId,
                                    milestone.getString("title"), milestoneId.toString())))
                            .map(saved));
        });
    }

    /**
     * The manager sets or changes the person's promotion target: level L1-L5, a title, the target month
     * ({@code YYYY-MM}, at most one month in the past) and an optional cross-team epic key. {@code version}
     * is required once a target exists; a mismatch is 409 {@code stale_version}. The person is notified.
     * Never on their own road map.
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
            return Future.failedFuture(ApiException.badRequest("invalid_field", "Name the target role (at most " + MAX_TARGET_TITLE
                    + " characters).").field("targetTitle"));
        }

        YearMonth month;

        try
        {
            month = YearMonth.parse(targetOn == null ? "" : targetOn.strip());
        }
        catch (DateTimeParseException e)
        {
            return Future.failedFuture(ApiException.badRequest("invalid_field", "Give the target month as YYYY-MM.").field("targetOn"));
        }

        if (month.isBefore(YearMonth.from(ctx.calc().clock().today()).minusMonths(1)))
        {
            return Future.failedFuture(ApiException.badRequest("invalid_field", "The target month can't be more than a month ago.")
                    .field("targetOn"));
        }

        if (key != null && !EPIC_KEY.matcher(key).matches())
        {
            return Future.failedFuture(ApiException.badRequest("invalid_field", "Give the epic as a Jira key, such as PLAT-1234.")
                    .field("crossTeamEpicKey"));
        }

        LocalDate on = month.atDay(1);

        UUID person = UUID.fromString(personId);

        return policy.requireVisible(user, personId, PolicyService.DOMAIN_PERSON)
                .compose(scope -> policy.refuseSelf(user, TARGET_ACTION, personId, null, request)
                        .compose(v -> requireManager(user, personId))
                        .compose(v -> ctx.sql().inTransaction(tx ->
                        {
                            RoadmapRepository repo = new RoadmapRepository(tx);

                            return repo.target(scope, person).compose(current ->
                            {
                                if (current != null && !current.getInteger("version").equals(version))
                                {
                                    return stale(current);
                                }

                                return repo.setTarget(person, level, name, on, key, userId(user), version);
                            })
                                    .compose(saved -> saved == null ? repo.target(scope, person).compose(RoadmapService::stale)
                                            : audit(tx, user, TARGET_SET, personId, personId)
                                                    .compose(audited -> repo.userOf(person))
                                                    .compose(to -> notify(tx, user, to, recipient ->
                                                            NotificationTriggers.promotionTargetSet(recipient, personId, level, name, on)))
                                                    .map(saved));
                        })))
                .onSuccess(saved -> changed());
    }

    /**
     * The manager clears the person's promotion target. Idempotent, as a DELETE: clearing a target that is
     * already gone succeeds and records nothing. Never on their own road map.
     */
    Future<Void> clearTarget(JsonObject user, String personId, JsonObject request)
    {
        return policy.requireVisible(user, personId, PolicyService.DOMAIN_PERSON)
                .compose(scope -> policy.refuseSelf(user, TARGET_ACTION, personId, null, request))
                .compose(v -> requireManager(user, personId))
                .compose(v -> ctx.sql().inTransaction(tx -> new RoadmapRepository(tx).clearTarget(UUID.fromString(personId))
                        .compose(n -> n == 0
                                ? Future.<Void>succeededFuture()
                                : audit(tx, user, TARGET_CLEARED, personId, personId))))
                .onSuccess(v -> changed());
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

    // ------------------------------------------------------------------ helpers

    /**
     * A write on a milestone the caller can see, inside one transaction with the row locked: 403 when it
     * is not visible or does not exist (404 for a caller who sees everyone, as {@code requireVisible}), 422 {@code not_confirmed} while proposed, 422 {@code already_done} once done, 409
     * {@code stale_version} when it changed since {@code version}. Drops the cached results on success.
     */
    private Future<JsonObject> withOpenMilestone(JsonObject user, UUID milestoneId, int version, MilestoneWrite write)
    {
        return policy.scope(user, PolicyService.DOMAIN_PERSON).compose(scope -> ctx.sql().inTransaction(tx ->
        {
            RoadmapRepository repo = new RoadmapRepository(tx);

            return repo.lockMilestone(scope, milestoneId).compose(milestone ->
            {
                if (milestone == null)
                {
                    return Future.failedFuture(scope.all() ? PolicyService.notFound() : PolicyService.noAccess());
                }

                if (!CONFIRMED.equals(milestone.getString("status")))
                {
                    return Future.failedFuture(ApiException.unprocessable("not_confirmed", "This milestone isn't agreed yet."));
                }

                if (DONE.equals(milestone.getString("stage")))
                {
                    return Future.failedFuture(ApiException.unprocessable("already_done", "This milestone is already done."));
                }

                if (milestone.getInteger("version") != version)
                {
                    return stale(milestone);
                }

                return write.apply(repo, tx, milestone);
            });
        })).onSuccess(saved -> changed());
    }

    @FunctionalInterface
    private interface MilestoneWrite
    {
        Future<JsonObject> apply(RoadmapRepository repo, SqlExecutor tx, JsonObject milestone);
    }

    /**
     * 409 {@code stale_version}, with the current version when the row still exists.
     */
    private static <T> Future<T> stale(JsonObject current)
    {
        ApiException conflict = ApiException.conflict("stale_version", "This changed since you opened it. Review and try again.");

        return Future.failedFuture(current == null ? conflict : conflict.currentVersion(current.getInteger("version")));
    }

    private static Future<Void> requireManager(JsonObject user, String personId)
    {
        return manages(user, personId)
                ? Future.succeededFuture()
                : Future.failedFuture(ApiException.forbidden("no_access", "Only the person's manager does this."));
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

    /**
     * Sends the notice built for {@code recipient} in the transaction; skips a missing recipient (no
     * account, no direct manager) and the acting user.
     */
    private Future<Void> notify(SqlExecutor tx, JsonObject user, String recipient, Function<String, JsonObject> notice)
    {
        if (recipient == null || recipient.equals(user.getString("id")))
        {
            return Future.succeededFuture();
        }

        return ctx.notifications().notify(tx, notice.apply(recipient)).mapEmpty();
    }

    private void changed()
    {
        ctx.calc().invalidate(RoadmapFormulas.ROADMAP);

        CalcService.publish(ctx.vertx(), RoadmapFormulas.ROADMAP);
    }
}
