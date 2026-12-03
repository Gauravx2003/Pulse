package com.pulse.modules.work;

import com.pulse.calc.core.CalcService;
import com.pulse.calc.core.ResultGuard;
import com.pulse.calc.core.SnapshotStore;
import com.pulse.calc.work.HygieneFormulas;
import com.pulse.calc.work.JiraHygiene;
import com.pulse.platform.audit.AuditService;
import com.pulse.platform.http.ApiException;
import com.pulse.platform.live.ConnectionRepository;
import com.pulse.platform.module.ModuleContext;
import com.pulse.platform.notify.NotificationTriggers;
import com.pulse.platform.policy.PolicyService;
import com.pulse.platform.policy.Scope;
import io.vertx.core.Future;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * The Jira violations section, the manager review and the drawer's slippage (change jira-hygiene-and-slippage,
 * tasks 4.1–4.3, design.md decision 6; specs work/jira-hygiene "Review decisions", "Review safeguards", "Jira
 * violations section" and work/work-items "Slippage in the Issue drawer").
 *
 * <p><b>Who may review.</b> A manager of the violation's person (a direct report, as {@code team.view} scopes it) or
 * an {@code all.view} holder, never the person themselves (403). Every answer marks each row {@code canReview} by the
 * same rule, so the screens show the buttons only where the review would be accepted.
 */
public final class HygieneService
{
    private static final Logger log = LoggerFactory.getLogger(HygieneService.class);

    /** Audit event of every review, with the state before and after. */
    public static final String REVIEWED = "work.jira_violation.reviewed";

    public static final List<String> AUDIT_EVENTS = List.of(REVIEWED);

    /** The two review decisions. */
    public static final List<String> DECISIONS = List.of("legit", "flagged");

    /** Longest review note (characters); a longer one answers 422. */
    public static final int NOTE_MAX = 500;

    private final ModuleContext ctx;

    private final PolicyService policy;

    private final CalcService calc;

    private final NudgeService nudges;

    HygieneService(ModuleContext ctx, NudgeService nudges)
    {
        this.ctx = ctx;

        this.policy = ctx.policy();

        this.calc = ctx.calc();

        this.nudges = nudges;
    }

    // ------------------------------------------------------------------ section

    /**
     * The Jira violations section of a person: {@code {hasJira, person, window, counts, unexcused, slippage,
     * canReview, items}}, the items filtered by {@code rule} and {@code state} (the counts are not, so every filter
     * chip keeps its count), each with its {@code label} and {@code canReview}. {@code hasJira} is false, with no
     * items, for a person with no Jira data: the section is hidden. Same visibility as Work items.
     */
    public Future<JsonObject> section(JsonObject user, String personId, String rule, String state)
    {
        if (rule != null && !rule.isBlank() && !JiraHygiene.RULES.contains(rule))
        {
            return Future.failedFuture(ApiException.badRequest("invalid_parameter", "Unknown rule.").field("rule"));
        }

        if (state != null && !state.isBlank() && !HygieneFormulas.STATES.contains(state))
        {
            return Future.failedFuture(ApiException.badRequest("invalid_parameter", "Unknown state.").field("state"));
        }

        return policy.requireVisible(user, personId, PolicyService.DOMAIN_PERSON).compose(scope ->
                calc.get(HygieneFormulas.HYGIENE, new JsonObject().put("person", personId)).map(value ->
                {
                    boolean reviewable = canReview(user, personId, scope);

                    if (!(value instanceof JsonObject h) || ResultGuard.isNotApplicable(value))
                    {
                        return new JsonObject()
                                .put("hasJira", false)
                                .put("person", personId)
                                .put("canReview", false)
                                .put("unexcused", 0)
                                .put("counts", new JsonObject())
                                .put("items", new JsonArray());
                    }

                    JsonArray items = new JsonArray();

                    for (Object o : h.getJsonArray("items", new JsonArray()))
                    {
                        JsonObject item = (JsonObject) o;

                        if ((rule == null || rule.isBlank() || rule.equals(item.getString("rule")))
                                && (state == null || state.isBlank() || state.equals(item.getString("state"))))
                        {
                            items.add(item.copy()
                                    .put("label", label(item.getString("rule")))
                                    .put("canReview", reviewable));
                        }
                    }

                    return h.copy()
                            .put("hasJira", true)
                            .put("person", personId)
                            .put("canReview", reviewable)
                            .put("items", items);
                }));
    }

    // ------------------------------------------------------------------ review

    /**
     * Reviews one violation: {@code {decision: legit|flagged, note?, nudge?, version}}. In one transaction it writes the
     * review under the optimistic version (409 on a stale one) and the audit entry with the state before and after;
     * then it publishes {@link JiraHygiene#TOPIC}. With {@code flagged} and {@code nudge} it then nudges the person: a
     * refused nudge leaves the review saved and answers {@code nudge: {sent: false, code, message, retryAfter?}}.
     * Resolves to {@code {violation, nudge}}.
     */
    public Future<JsonObject> review(JsonObject user, String violationId, JsonObject body)
    {
        UUID id = uuid(violationId);

        boolean all = PolicyService.permissions(user).contains("all.view");

        Future<JsonObject> row = id == null ? Future.succeededFuture(null) : new HygieneRepository(ctx.sql()).violation(id);

        return row.compose(violation ->
        {
            if (violation == null)
            {
                return Future.failedFuture(all ? ApiException.notFound("not_found", "Violation not found.")
                        : PolicyService.noAccess());
            }

            String personId = violation.getString("personId");

            if (own(user, violation))
            {
                return refuseOwn(user, violation);
            }

            return policy.requireVisible(user, personId, PolicyService.DOMAIN_PERSON)
                    .compose(scope -> apply(user, id, violation, body));
        });
    }

    private Future<JsonObject> apply(JsonObject user, UUID id, JsonObject before, JsonObject body)
    {
        String decision = body.getString("decision");

        String note = body.getString("note");

        note = note == null || note.isBlank() ? null : note.strip();

        boolean nudge = Boolean.TRUE.equals(body.getBoolean("nudge"));

        if (note != null && note.length() > NOTE_MAX)
        {
            return Future.failedFuture(ApiException.unprocessable("note_too_long",
                    "The note can be at most " + NOTE_MAX + " characters.").field("note"));
        }

        if (nudge && !"flagged".equals(decision))
        {
            return Future.failedFuture(ApiException.unprocessable("nudge_needs_flagged",
                    "A nudge goes with Keep flagged only.").field("nudge"));
        }

        UUID reviewer = UUID.fromString(user.getString("id"));

        String text = note;

        return ctx.sql().inTransaction(tx -> new HygieneRepository(tx)
                        .review(id, body.getInteger("version"), decision, text, reviewer)
                        .compose(after -> AuditService.record(tx, AuditService.entry(user, REVIEWED, "jira_violation",
                                id.toString(), new JsonObject()
                                        .put("rule", before.getString("rule"))
                                        .put("issueKey", before.getString("issueKey"))
                                        .put("personId", before.getString("personId"))
                                        .put("before", new JsonObject()
                                                .put("reviewStatus", before.getString("reviewStatus"))
                                                .put("hasNote", before.getString("reviewNote") != null))
                                        .put("after", new JsonObject()
                                                .put("reviewStatus", decision)
                                                .put("hasNote", text != null))))))
                .compose(v ->
                {
                    CalcService.publish(ctx.vertx(), JiraHygiene.TOPIC);

                    return new HygieneRepository(ctx.sql()).violation(id);
                })
                .compose(saved ->
                {
                    JsonObject violation = item(saved).put("canReview", true);

                    Future<JsonObject> nudged = nudge ? nudge(user, saved) : Future.succeededFuture(null);

                    // a nudge that went out already told the person; otherwise the review notification does
                    return nudged.compose(sent -> (sent != null && sent.getBoolean("sent", false)
                                    ? Future.<Void>succeededFuture()
                                    : tellPerson(user, saved, decision, text != null))
                            .map(v -> new JsonObject().put("violation", violation).put("nudge", sent)));
                });
    }

    /**
     * Tells the person of the violation, in the bell, how their manager reviewed it
     * ({@link NotificationTriggers#jiraViolationReviewed}). Nobody is told when the person has no Pulse account
     * or is the reviewer; a failure is logged and never undoes the saved review.
     */
    private Future<Void> tellPerson(JsonObject user, JsonObject violation, String decision, boolean hasNote)
    {
        String personId = violation.getString("personId");

        if (personId == null)
        {
            return Future.succeededFuture();
        }

        String label = HygieneFormulas.LABELS.getOrDefault(violation.getString("rule"), violation.getString("rule"));

        return new NudgeRepository(ctx.sql()).recipient(UUID.fromString(personId))
                .compose(recipient ->
                {
                    String userId = recipient == null ? null : recipient.getString("userId");

                    if (userId == null || userId.equals(user.getString("id")))
                    {
                        return Future.<Void>succeededFuture();
                    }

                    return ctx.notifications().notify(ctx.sql(), NotificationTriggers.jiraViolationReviewed(userId,
                            user.getString("name"), violation.getString("issueKey"), label, decision, hasNote)).<Void>mapEmpty();
                })
                .recover(e ->
                {
                    log.warn("The review of Jira violation {} was saved, but its notification failed", violation.getString("id"), e);

                    return Future.succeededFuture();
                });
    }

    /** The nudge after a Keep flagged: {@code {sent: true, ...}}, or {@code {sent: false, code, message, retryAfter?}}. */
    private Future<JsonObject> nudge(JsonObject user, JsonObject violation)
    {
        return nudges.violation(user, violation)
                .map(sent -> sent.copy().put("sent", true))
                .recover(error ->
                {
                    if (!(error instanceof ApiException refused))
                    {
                        log.warn("Jira violation nudge failed after the review was saved", error);

                        return Future.succeededFuture(new JsonObject().put("sent", false).put("code", "error")
                                .put("message", "The review was saved, but the nudge could not be sent."));
                    }

                    JsonObject out = new JsonObject()
                            .put("sent", false)
                            .put("code", refused.code())
                            .put("message", refused.getMessage());

                    Object wait = refused.details().getValue("retryAfter");

                    if (wait != null)
                    {
                        out.put("retryAfter", wait);
                    }

                    return Future.succeededFuture(out);
                });
    }

    /** 403 for a review of one's own item, audited as refused. */
    private Future<JsonObject> refuseOwn(JsonObject user, JsonObject violation)
    {
        JsonObject entry = AuditService.entry(user, REVIEWED, "jira_violation", violation.getString("id"),
                        new JsonObject().put("reason", "own_item").put("rule", violation.getString("rule")))
                .put("outcome", "refused");

        return AuditService.record(ctx.sql(), entry).transform(ignored -> Future.failedFuture(
                ApiException.forbidden("self_review_refused", "You can't review your own Jira violations.")));
    }

    // ------------------------------------------------------------------ issue drawer

    /**
     * The drawer's part (task 4.3): {@code {slippage, violations}}. {@code slippage} is the stored summary with the
     * issue's {@code pushes} ({@code {externalId, occurredAt, from, to, days, late, silent, pushNo, comment,
     * ignoredReason}}, oldest first), marked by the same detection as the refresh; null without an End Time (Dev)
     * history. {@code violations} are the issue's detected rows, newest first, each with {@code label} and
     * {@code canReview}. A non-Jira issue has neither.
     */
    Future<JsonObject> drawer(JsonObject user, Scope scope, JsonObject issue)
    {
        if (!HygieneRepository.JIRA.equals(issue.getString("source")))
        {
            return Future.succeededFuture(new JsonObject().putNull("slippage").put("violations", new JsonArray()));
        }

        UUID issueId = UUID.fromString(issue.getString("id"));

        HygieneRepository repo = new HygieneRepository(ctx.sql());

        Future<JsonObject> stored = repo.slippage(issueId);

        Future<JsonArray> rows = repo.issueViolations(issueId);

        Future<JsonArray> pushes = stored.compose(summary -> summary == null
                ? Future.succeededFuture(new JsonArray())
                : pushes(repo, issueId));

        return Future.all(stored, rows, pushes).map(all ->
        {
            JsonArray violations = new JsonArray();

            for (Object o : rows.result())
            {
                JsonObject row = (JsonObject) o;

                violations.add(item(row).put("canReview", !own(user, row) && canReview(user, row.getString("personId"), scope)));
            }

            JsonObject slippage = stored.result() == null ? null : stored.result().copy().put("pushes", pushes.result());

            return new JsonObject().put("slippage", slippage).put("violations", violations);
        });
    }

    /** The issue's pushes, marked by {@link JiraHygiene#detect} over its changelog and the burst context. */
    private Future<JsonArray> pushes(HygieneRepository repo, UUID issueId)
    {
        Future<JsonObject> rules = SnapshotStore.currentRules(ctx.sql())
                .map(r -> r == null ? new JsonObject() : r.getJsonObject("rules", new JsonObject()));

        Future<JsonObject> fields = new ConnectionRepository(ctx.sql()).view(HygieneRepository.JIRA)
                .map(HygieneRefresh::fields);

        return Future.all(rules, fields).compose(read ->
        {
            long burst = JiraHygiene.hygieneRules(rules.result()).getInteger("burstSeconds", 60);

            return repo.pushContext(issueId, burst).compose(events ->
            {
                Set<UUID> ids = new LinkedHashSet<>();

                ids.add(issueId);

                for (Object o : events)
                {
                    ids.add(UUID.fromString(((JsonObject) o).getString("issueId")));
                }

                return repo.issuesByIds(ids.toArray(UUID[]::new)).compose(issues ->
                {
                    JsonObject data = new JsonObject()
                            .put("issues", issues)
                            .put("events", events)
                            .put("people", new JsonObject())
                            .put("holidays", new JsonArray())
                            .put("fields", fields.result());

                    return ctx.vertx().executeBlocking(() -> JiraHygiene.detect(data, rules.result(),
                            calc.clock().today(), calc.clock().instant()), false);
                });
            });
        }).map(detected ->
        {
            for (Object o : detected.getJsonArray("slippage", new JsonArray()))
            {
                JsonObject slip = (JsonObject) o;

                if (issueId.toString().equals(slip.getString("issueId")))
                {
                    return slip.getJsonArray("pushes", new JsonArray());
                }
            }

            return new JsonArray();
        });
    }

    // ------------------------------------------------------------------ helpers

    /**
     * True when {@code user} may review the items of {@code personId}: never their own; an {@code all.view} holder
     * for anyone, a {@code team.view} holder for the people in their scope.
     */
    static boolean canReview(JsonObject user, String personId, Scope scope)
    {
        if (personId == null || personId.equalsIgnoreCase(user.getString("personId", "")))
        {
            return false;
        }

        Set<String> held = PolicyService.permissions(user);

        return held.contains("all.view") || (held.contains("team.view") && scope != null && scope.allows(personId));
    }

    /** True when the violation is the user's own: their person, or a person of their user account. */
    private static boolean own(JsonObject user, JsonObject violation)
    {
        String personId = violation.getString("personId");

        String personUserId = violation.getString("personUserId");

        return (personId != null && personId.equalsIgnoreCase(user.getString("personId", "")))
                || (personUserId != null && personUserId.equalsIgnoreCase(user.getString("id", "")));
    }

    /** A violation row for an answer: with its state and label, without the hidden-row flag and the person's user. */
    private static JsonObject item(JsonObject row)
    {
        JsonObject item = row.copy();

        if (item.getValue("detail") instanceof String text)
        {
            item.put("detail", new JsonObject(text));
        }

        item.remove("detected");

        item.remove("personUserId");

        return item.put("state", HygieneFormulas.state(item)).put("label", label(item.getString("rule")));
    }

    private static String label(String rule)
    {
        return HygieneFormulas.LABELS.getOrDefault(rule, rule);
    }

    private static UUID uuid(String value)
    {
        try
        {
            return value == null ? null : UUID.fromString(value);
        }
        catch (IllegalArgumentException e)
        {
            return null;
        }
    }
}
