package com.pulse.calc.work;

import com.pulse.calc.core.CalcContext;
import com.pulse.calc.core.CalcService;
import com.pulse.calc.core.Formula;
import com.pulse.calc.core.FormulaModule;
import io.vertx.core.Future;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.sqlclient.Tuple;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * The {@code work.jiraHygiene {person}} formula (change jira-hygiene-and-slippage, task 3.4, design.md decision 5;
 * spec work/jira-hygiene). It is the one reading of the stored hygiene pass ({@code jira_violations},
 * {@code issue_slippage}, filled by {@code HygieneRefresh}), so Overview, the Discipline panel, the Action Center
 * provider and Discipline rule i cannot disagree.
 *
 * <p>It resolves to null (the not-applicable state, once guarded) for a person with no Jira data: no Jira issue
 * assigned through a linked account and no stored violation. Otherwise it resolves to:
 * <pre>{@code
 * {window: {days, from, to},
 *  counts: {rule: {open, flagged, legit, ignored}},
 *  unexcused, unexcusedOther,
 *  items: [{id, rule, state, issueId, issueKey, issueSummary, occurredAt, day, detail, ignoredReason,
 *           reviewStatus, reviewNote, reviewedBy, reviewer, reviewedAt, version}],
 *  slippage: {issues, pushes, late, silent}}
 * }</pre>
 * <ul>
 *   <li><b>Rows read.</b> The person's detected rows inside the window of {@code hygiene.windowDays} days, ending
 *       today. A WIP run counts while its last day is in the window. Reviewed rows that are no longer detected stay
 *       hidden.</li>
 *   <li><b>State.</b> {@code ignored} for a row with an ignore reason (typo, burst), whatever its review; else its
 *       review status. {@code unexcused} = open + flagged. {@code unexcusedOther} leaves out End Time pushes and
 *       To Do → Done moves, which Discipline rules c and d score: it is what rule i counts (change
 *       culture-data-coverage, design.md decision 4).</li>
 *   <li><b>Items.</b> Newest first. A field with no value is left out, in the item and in its {@code detail}:
 *       {@code issueId}, {@code issueKey} and {@code issueSummary} for a WIP run, the review fields while a row is
 *       open, a push's {@code comment} when there was none.</li>
 *   <li><b>Slippage.</b> The issues currently assigned to the person, through a linked Jira account, whose last
 *       push is in the window. {@code pushes}, {@code late} and {@code silent} are the not-ignored counts.</li>
 * </ul>
 */
public final class HygieneFormulas implements FormulaModule
{

    public static final String HYGIENE = "work.jiraHygiene";

    /** The review states, in the order of the section's filters. */
    public static final List<String> STATES = List.of("open", "flagged", "legit", "ignored");

    /** Every rule, so each one has a count even at zero. */
    public static final List<String> RULES = List.of(JiraHygiene.END_PUSH, JiraHygiene.START_MISSING,
            JiraHygiene.END_MISSING, JiraHygiene.TODO_DONE, JiraHygiene.REOPENED, JiraHygiene.QA_SEND_BACK,
            JiraHygiene.BLOCKED_NO_COMMENT, JiraHygiene.WIP_EXCESS);

    /** The name of each rule as the section, the Action Center and the nudge message show it. */
    public static final Map<String, String> LABELS = Map.of(
            JiraHygiene.END_PUSH, "End date pushed",
            JiraHygiene.START_MISSING, "Missing Start Time",
            JiraHygiene.END_MISSING, "Missing End Time",
            JiraHygiene.TODO_DONE, "To Do → Done",
            JiraHygiene.REOPENED, "Reopened",
            JiraHygiene.QA_SEND_BACK, "QA send-back",
            JiraHygiene.BLOCKED_NO_COMMENT, "Blocked/Waiting without a comment",
            JiraHygiene.WIP_EXCESS, "WIP over the limit");

    /** The rules Discipline scores through rules c and d, so rule i leaves them out of {@code unexcusedOther}. */
    public static final Set<String> SCORED_ELSEWHERE = Set.of(JiraHygiene.END_PUSH, JiraHygiene.TODO_DONE);

    private static final int DEFAULT_WINDOW_DAYS = 30;

    @Override
    public String id()
    {
        return "work";
    }

    @Override
    public List<Formula> formulas()
    {
        Set<String> topics = Set.of(JiraHygiene.TOPIC, CalcService.PEOPLE, CalcService.RULES);

        return List.of(Formula.of(HYGIENE, Set.of("person"), topics, WorkloadFormulas.safe(HygieneFormulas::hygiene)));
    }

    private static Future<Object> hygiene(CalcContext ctx, JsonObject params)
    {
        UUID person = WorkloadFormulas.uuid(params, "person");

        int days = windowDays(ctx.rules());

        LocalDate to = ctx.today();

        LocalDate from = to.minusDays(days - 1L);

        Future<JsonObject> present = WorkSql.row(ctx, """
                SELECT EXISTS (SELECT 1 FROM jira_violations WHERE person_id = $1)
                    OR EXISTS (SELECT 1 FROM issues i JOIN external_accounts ea
                                 ON ea.tool = 'jira' AND ea.tool_account_id = i.assignee_account_id
                               WHERE i.source = 'jira' AND ea.person_id = $1) AS present""", Tuple.of(person));

        Future<JsonArray> rows = WorkSql.rows(ctx, """
                SELECT v.id::text AS id, v.rule, i.id::text AS "issueId", i.key AS "issueKey", i.summary AS "issueSummary",
                       v.occurred_at AS "occurredAt", to_char(v.day, 'YYYY-MM-DD') AS day, v.detail,
                       v.ignored_reason AS "ignoredReason", v.review_status AS "reviewStatus", v.review_note AS "reviewNote",
                       v.reviewed_by::text AS "reviewedBy", u.name AS reviewer, v.reviewed_at AS "reviewedAt", v.version
                FROM jira_violations v
                LEFT JOIN issues i ON i.id = v.issue_id
                LEFT JOIN users u ON u.id = v.reviewed_by
                WHERE v.person_id = $1 AND v.detected
                  AND v.day <= $3
                  AND coalesce((v.detail ->> 'lastDay')::date, v.day) >= $2
                ORDER BY v.occurred_at DESC, v.id""", Tuple.of(person, from, to));

        Future<JsonObject> slippage = WorkSql.row(ctx, """
                SELECT count(*) FILTER (WHERE s.push_count > 0)::int AS issues,
                       coalesce(sum(s.push_count), 0)::int AS pushes,
                       coalesce(sum(s.late_push_count), 0)::int AS late,
                       coalesce(sum(s.silent_push_count), 0)::int AS silent
                FROM issue_slippage s
                JOIN issues i ON i.id = s.issue_id AND i.source = 'jira'
                JOIN external_accounts ea ON ea.tool = 'jira' AND ea.tool_account_id = i.assignee_account_id
                WHERE ea.person_id = $1
                  AND (s.last_push_at AT TIME ZONE 'Asia/Kolkata')::date BETWEEN $2 AND $3""",
                Tuple.of(person, from, to));

        return Future.all(present, rows, slippage).map(read ->
        {
            boolean any = present.result() != null && Boolean.TRUE.equals(present.result().getBoolean("present"));

            if (!any)
            {
                return null;
            }

            return (Object) summary(rows.result(), slippage.result(), days, from, to);
        });
    }

    /** The formula's value from the person's rows in the window (pure, for tests). */
    static JsonObject summary(JsonArray rows, JsonObject slippage, int days, LocalDate from, LocalDate to)
    {
        JsonObject counts = new JsonObject();

        for (String rule : RULES)
        {
            JsonObject byState = new JsonObject();

            STATES.forEach(state -> byState.put(state, 0));

            counts.put(rule, byState);
        }

        int unexcused = 0;

        int unexcusedOther = 0;

        JsonArray items = new JsonArray();

        for (Object o : rows)
        {
            JsonObject item = withoutNulls((JsonObject) o);

            String state = state(item);

            item.put("state", state);

            if (item.getValue("detail") instanceof String text)
            {
                item.put("detail", new JsonObject(text));
            }

            if (item.getValue("detail") instanceof JsonObject detail)
            {
                item.put("detail", withoutNulls(detail));
            }

            JsonObject byState = counts.getJsonObject(item.getString("rule"));

            if (byState != null)
            {
                byState.put(state, byState.getInteger(state) + 1);
            }

            if ("open".equals(state) || "flagged".equals(state))
            {
                unexcused++;

                if (!SCORED_ELSEWHERE.contains(item.getString("rule")))
                {
                    unexcusedOther++;
                }
            }

            items.add(item);
        }

        JsonObject slip = slippage == null ? new JsonObject() : slippage;

        return new JsonObject()
                .put("window", new JsonObject().put("days", days).put("from", from.toString()).put("to", to.toString()))
                .put("counts", counts)
                .put("unexcused", unexcused)
                .put("unexcusedOther", unexcusedOther)
                .put("items", items)
                .put("slippage", new JsonObject()
                        .put("issues", slip.getInteger("issues", 0))
                        .put("pushes", slip.getInteger("pushes", 0))
                        .put("late", slip.getInteger("late", 0))
                        .put("silent", slip.getInteger("silent", 0)));
    }

    /**
     * A copy without its null fields: the result guard would turn each into the not-applicable state, and an absent
     * issue key (a WIP run) or review note reads better as absent.
     */
    private static JsonObject withoutNulls(JsonObject row)
    {
        JsonObject copy = new JsonObject();

        for (String key : row.fieldNames())
        {
            Object value = row.getValue(key);

            if (value != null)
            {
                copy.put(key, value);
            }
        }

        return copy;
    }

    /** {@code ignored} for a row with an ignore reason, else its review status. */
    public static String state(JsonObject row)
    {
        return row.getString("ignoredReason") != null ? "ignored" : row.getString("reviewStatus", "open");
    }

    /** {@code hygiene.windowDays}, the default for a rule set without the hygiene group. */
    static int windowDays(JsonObject rules)
    {
        JsonObject hygiene = rules == null ? null : rules.getJsonObject("hygiene");

        Integer days = hygiene == null ? null : hygiene.getInteger("windowDays");

        return days == null || days < 1 ? DEFAULT_WINDOW_DAYS : days;
    }
}
