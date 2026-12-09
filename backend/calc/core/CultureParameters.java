package com.pulse.calc.core;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;

import java.util.List;
import java.util.Map;

/**
 * The data parameters of the culture values (change culture-values-real-stack, design.md §2): name, source, how it is
 * measured, scoring bands, direction, weight, unit, what a raw 0 means and how the raw value is displayed. Every
 * parameter is measured from Jira, Microsoft TFS or Pulse's own records; the inputs arrive from {@code work.cultureInputs}
 * and {@code people.cultureInputs} (see {@link CultureScore#valData}). Within each value the weights total 100.
 *
 * <p>Each definition is a {@link JsonObject}:
 * <pre>{@code
 * {"key": "commitment_met", "name": "Sprint commitment met", "source": "Jira · last 3 sprints", "how": "...",
 *  "bands": [95, 85, 70, 55], "higherIsBetter": true, "weight": 40, "unit": "%",
 *  "zeroIsNoOpportunity": false, "zeroScoresOne": false, "format": "pct"}
 * }</pre>
 * Formats: {@code int} ("3"), {@code pct} ("82%"), {@code of5} ("4.3 / 5"), {@code days} ("2.5 d"),
 * {@code hours} ("10 h"), {@code lines} ("240 lines"), {@code pctOf} ("92% of 12") and {@code pctInSprints}
 * ("85% in 2 sprints"). {@code {staleDays}} and {@code {officeDays}} in {@code how} are filled from the rules.
 */
public final class CultureParameters
{
    /** The 11 culture values, in the order of every per-value array (rule {@code vw}, ratings, scores). */
    public static final List<String> VALUES = List.of("Outcome Ownership", "Moral & Ethics", "Decision Making",
            "Problem Solving", "Risk Appetite", "Adaptability", "Agility in Execution", "Collaboration", "Resilience",
            "Resourcefulness", "Discipline");

    public static final String MORAL_AND_ETHICS = "Moral & Ethics";

    public static final String DISCIPLINE = "Discipline";

    /**
     * The {@code basis} of a {@code logged_vs_estimate} input measured without estimates: the share of done issues
     * finished on or before their first End Time (Dev) (change culture-data-coverage, design.md decision 5).
     */
    public static final String BASIS_END_TIME = "endTime";

    /** A raw 0 is scored by the bands. */
    private static final int ZERO_SCORED = 0;

    /** A raw 0 means no opportunity: the parameter is left out. */
    private static final int ZERO_NA = 1;

    /**
     * The bands of a positive signal (change culture-data-coverage): 1 item scores 4 and 2 or more score 5, with 0 left
     * out as no opportunity ({@link #ZERO_NA}).
     */
    private static final double[] POSITIVE_SIGNAL_BANDS = {2, 1, 1, 1};

    /** A raw 0 scores 1. */
    private static final int ZERO_ONE = 2;

    private static final Map<String, JsonArray> BY_VALUE = Map.of(
            "Outcome Ownership", list(
                    p("commitment_met", "Sprint commitment met", "Jira · last 3 sprints",
                            "Done ÷ committed (story points, else issues), averaged over the last 3 finished sprints",
                            b(95, 85, 70, 55), true, 40, "%", ZERO_SCORED, "pct"),
                    p("issues_carried_over", "Low carry-over rate", "Jira · last 3 sprints",
                            "Issues still open when the sprint closed and moved to the next one, per sprint",
                            b(0, 1, 2, 4), false, 25, "", ZERO_SCORED, "int"),
                    p("clean_pr_builds", "Clean PR builds (zero own breaks)", "TFS · quarter",
                            "Own pull requests whose build and tests passed ÷ own pull requests with a build result; not applicable with none",
                            b(98, 92, 85, 75), true, 15, "%", ZERO_SCORED, "pctOf"),
                    p("one_on_one_actions_overdue", "1:1 action items closed on time", "Pulse 1:1s · quarter",
                            "Own 1:1 action items due in the quarter that are still open past due or were closed late; not applicable without a 1:1",
                            b(0, 1, 2, 3), false, 10, "", ZERO_SCORED, "int"),
                    p("customer_visit_rating", "Customer visit CSAT", "Pulse Visits · quarter",
                            "Average CSAT recorded by the account owner after on-site visits; not applicable without visits",
                            b(4.8, 4.3, 3.8, 3), true, 10, "", ZERO_SCORED, "of5")),
            MORAL_AND_ETHICS, new JsonArray(),
            "Decision Making", list(
                    p("blocker_resolution_days", "Blocker & clarification resolution time", "Jira · quarter",
                            "Median working days own issues spent Blocked or Waiting before moving on",
                            b(1, 2, 3, 4), false, 40, " d", ZERO_SCORED, "days"),
                    p("pr_review_turnaround_hours", "PR review turnaround time", "TFS · last month",
                            "Median hours from a pull request opening to this person's review decision",
                            b(4, 12, 24, 48), false, 35, " h", ZERO_SCORED, "hours"),
                    p("scope_estimate_churn", "Scope & estimate stability", "Jira changelog · last 3 sprints",
                            "Own sprint issues whose estimate, story points, due date or End Time (Dev) changed after the sprint started ÷ own sprint issues",
                            b(10, 20, 35, 50), false, 25, "%", ZERO_SCORED, "pct")),
            "Problem Solving", list(
                    p("bugs_fixed_without_reopening", "Bugs fixed without reopening", "Jira Bugs · quarter",
                            "Bugs this person fixed in the quarter that were never reopened ÷ all bugs they fixed",
                            b(98, 92, 85, 75), true, 40, "%", ZERO_SCORED, "pctOf"),
                    p("others_bugs_fixed_proactively", "Self-picked bug fixes", "Jira Bugs · quarter",
                            "Unassigned bugs this person picked up and resolved in the quarter; none scores 1. Not applicable while "
                                    + "fewer than 5 bugs were unassigned in the quarter",
                            b(3, 2, 1, 0), true, 30, "", ZERO_ONE, "int"),
                    p("support_tickets_resolved", "Support tickets resolved", "Jira Support · quarter",
                            "Support tickets this person resolved in the quarter",
                            b(4, 3, 2, 1), true, 30, "", ZERO_NA, "int")),
            "Risk Appetite", list(
                    p("spikes_pocs_delivered", "POCs, spikes & R&D tasks delivered", "Jira · manager-confirmed · quarter",
                            "Own finished Spike issues, or issues with POC or R&D in the summary or a POC label, that the manager "
                                    + "confirmed; not applicable while none is confirmed",
                            b(3, 2, 1, 0), true, 45, "", ZERO_NA, "int"),
                    p("early_risks_raised", "Early risks & blockers raised", "Jira · manager-confirmed · quarter",
                            "Own issues this person moved to Blocked or Waiting, or linked as “is blocked by”, before End Time (Dev) "
                                    + "or the due date, that the manager confirmed; not applicable while none is confirmed",
                            b(4, 3, 2, 1), true, 30, "", ZERO_NA, "int"),
                    p("refactor_perf_prs", "Core refactoring / perf PRs", "TFS · manager-confirmed · quarter",
                            "Own merged pull requests with refactor or perf in the title that the manager confirmed; not applicable "
                                    + "while none is confirmed",
                            b(3, 2, 1, 0), true, 25, "", ZERO_NA, "int")),
            "Adaptability", list(
                    p("mid_sprint_work_absorbed", "Mid-sprint work absorbed", "Jira changelog · quarter",
                            "Issues added to an active sprint or taken over that this person finished; none is no opportunity "
                                    + "and left out, 1 scores 4, 2 or more 5",
                            b(POSITIVE_SIGNAL_BANDS), true, 40, "", ZERO_NA, "int"),
                    p("areas_worked_in", "Breadth across components & repos", "Jira + TFS · 6 months",
                            "Distinct Jira components of own finished issues and TFS repositories with own merged pull requests",
                            b(4, 3, 2, 1), true, 35, "", ZERO_SCORED, "int"),
                    p("training_rating", "Training plan rating", "Pulse Training · quarter",
                            "Overall training rating across plans (assessment, mentor and manager reviews, check-ins); not applicable without a plan",
                            b(4.5, 3.75, 3, 2.25), true, 25, "", ZERO_SCORED, "of5")),
            "Agility in Execution", list(
                    p("median_cycle_time", "Median cycle time", "Jira · last 3 sprints",
                            "Working days from In Progress to the first move into QA, or to Done, median over done issues",
                            b(2, 3, 4.5, 6), false, 35, " d", ZERO_SCORED, "days"),
                    p("stale_share", "Low stale share of open work", "Jira · active sprint",
                            "Open issues with no update for more than {staleDays} working days ÷ open issues, both without issues in QA or Waiting",
                            b(0, 15, 30, 50), false, 25, "%", ZERO_SCORED, "pct"),
                    p("median_pr_size", "Small, focused PRs", "TFS · last month",
                            "Lines changed per own pull request, median",
                            b(200, 300, 400, 600), false, 20, "", ZERO_SCORED, "lines"),
                    p("logged_vs_estimate", "Effort predictability", "Jira · last 3 sprints",
                            "Hours logged (or Start/End window hours) ÷ original estimate on done issues",
                            b(110, 125, 140, 160), false, 20, "%", ZERO_SCORED, "pct")),
            "Collaboration", list(
                    p("pr_reviews_given", "PR reviews given", "TFS · last month",
                            "Pull requests of others this person reviewed",
                            b(15, 10, 6, 3), true, 25, "", ZERO_SCORED, "int"),
                    p("review_comments_standard", "Review comment quality", "TFS · last month",
                            "Comments with a label and a reason ÷ all review comments. Not applicable under 5 comments written",
                            b(85, 70, 55, 40), true, 20, "%", ZERO_SCORED, "pct"),
                    p("helped_others", "Helped others & issue takeovers", "Jira + TFS · quarter",
                            "Issues of others helped on (commits, reviews, comments) and issues taken over mid-sprint; none is "
                                    + "no opportunity and left out, 1 scores 4, 2 or more 5",
                            b(POSITIVE_SIGNAL_BANDS), true, 20, "", ZERO_NA, "int"),
                    p("cross_component_and_kudos", "Cross-component work & kudos", "Jira + Pulse · quarter",
                            "Finished issues outside this person's main component, plus kudos received in Pulse",
                            b(4, 3, 2, 1), true, 20, "", ZERO_NA, "int"),
                    p("office_presence", "Office & on-site presence", "Attendance + Visits · quarter",
                            "Office and customer on-site days ÷ days the hybrid policy asks for ({officeDays} a week, fewer in leave weeks); not applicable without an attendance upload",
                            b(95, 85, 70, 55), true, 15, "%", ZERO_SCORED, "pct")),
            "Resilience", list(
                    p("delivery_overloaded_sprints", "Delivery in overloaded sprints", "Jira · last 6 sprints",
                            "Commitment met in sprints where utilization was over 100%; not applicable without one",
                            b(90, 80, 65, 50), true, 40, "%", ZERO_SCORED, "pctInSprints"),
                    p("prod_escapes_handled", "PROD escapes & customer escalations handled", "Jira + Visits · quarter",
                            "Production bugs fixed, urgent (High) support tickets resolved and customer escalation visits reported",
                            b(3, 2, 1, 0), true, 35, "", ZERO_NA, "int"),
                    p("mood_heavy_weeks", "Mood in heavy weeks", "Weekly pulse · 6 weeks",
                            "Average mood in weeks where workload was 4 or 5; not applicable without pulse entries",
                            b(4, 3.5, 3, 2.5), true, 25, "", ZERO_SCORED, "of5")),
            "Resourcefulness", list(
                    p("automation_prs", "Internal tools, scripts & automation PRs", "TFS · quarter",
                            "Merged pull requests with the word pipeline, ci, script, automation or infra in the title, source branch or repository, plus confirmed untracked tools",
                            b(3, 2, 1, 0), true, 40, "", ZERO_NA, "int"),
                    p("tests_templates_ci", "Reusable templates & test coverage", "TFS + Jira · quarter",
                            "Merged pull requests with the word test, testing, junit, pytest or template in the title or the linked Jira issue's labels, plus finished Jira issues with a template or automation label (Monitor-Template, Automation-Testing)",
                            b(4, 3, 2, 1), true, 35, "", ZERO_NA, "int"),
                    p("confirmed_extra_mile_impact", "Confirmed extra-mile impact", "Pulse Effort · quarter",
                            "Manager-confirmed untracked-tool and proactive-fix extra-mile items",
                            b(3, 2, 1, 0), true, 25, "", ZERO_NA, "int")));

    /**
     * Alternate definitions by parameter key and input {@code basis}. Each keeps the key, name and weight of the
     * definition it replaces, so the weights still total 100 and closed snapshots keep their key set.
     */
    private static final Map<String, Map<String, JsonObject>> ALTERNATES = Map.of(
            "logged_vs_estimate", Map.of(BASIS_END_TIME,
                    p("logged_vs_estimate", "Effort predictability", "Jira · last 3 sprints",
                            "On End Time: done issues finished (first move into QA, else resolution) on or before their first End Time (Dev) ÷ done issues with an End Time (Dev); used because no done issue has an estimate",
                            b(90, 80, 65, 50), true, 20, "%", ZERO_SCORED, "pct")));

    private CultureParameters()
    {
    }

    /** The parameter definitions of a value (a copy); none for Moral & Ethics and Discipline. */
    public static JsonArray of(String value)
    {
        JsonArray defs = BY_VALUE.get(value);

        return defs == null ? new JsonArray() : defs.copy();
    }

    /**
     * The definition to score an input with: the alternate of {@code def} for the input's {@code basis} when there is
     * one (a copy), else {@code def} itself.
     */
    public static JsonObject forBasis(JsonObject def, String basis)
    {
        JsonObject alternate = basis == null ? null : ALTERNATES.getOrDefault(def.getString("key"), Map.of()).get(basis);

        return alternate == null ? def : alternate.copy();
    }

    private static JsonObject p(String key, String name, String source, String how, JsonArray bands,
                                boolean higherIsBetter, int weight, String unit, int zero, String format)
    {
        return new JsonObject()
                .put("key", key)
                .put("name", name)
                .put("source", source)
                .put("how", how)
                .put("bands", bands)
                .put("higherIsBetter", higherIsBetter)
                .put("weight", weight)
                .put("unit", unit)
                .put("zeroIsNoOpportunity", zero == ZERO_NA)
                .put("zeroScoresOne", zero == ZERO_ONE)
                .put("format", format);
    }

    private static JsonArray b(double... th)
    {
        JsonArray out = new JsonArray();

        for (double t : th)
        {
            out.add(t == Math.rint(t) ? (Object) (int) t : (Object) t);
        }

        return out;
    }

    private static JsonArray list(JsonObject... defs)
    {
        JsonArray out = new JsonArray();

        for (JsonObject d : defs)
        {
            out.add(d);
        }

        return out;
    }
}
