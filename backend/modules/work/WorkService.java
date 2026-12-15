package com.pulse.modules.work;

import com.pulse.calc.core.CalcService;
import com.pulse.calc.core.PeriodCalendar;
import com.pulse.calc.core.ResultGuard;
import com.pulse.calc.work.PhaseDwell;
import com.pulse.calc.work.TeamFormulas;
import com.pulse.calc.work.WorkViewFormulas;
import com.pulse.calc.work.WorkloadFormulas;
import com.pulse.platform.http.ApiException;
import com.pulse.platform.module.ModuleContext;
import com.pulse.platform.policy.PolicyService;
import com.pulse.platform.policy.Scope;
import io.vertx.core.Future;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;

import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;

/**
 * Overview, Work items and the issue drawer (task 8.2, spec work/work-items). Every number comes from
 * {@code calc/work} through CalcService; this service picks the formulas for the period, checks
 * visibility through the policy service and applies the list's filter, search and sort.
 *
 * <p>A period is a period key ({@code s:S43}, {@code m:2026-09}, {@code r:8.3}); without one the active
 * sprint is used, or the current month when no sprint is active.
 */
public class WorkService
{

    /**
     * Filters of the active sprint's list: All, Open, Stale / not started, Overdue, In review, Bottlenecked
     * (Review wait or QA wait, change phase-dwell-time-tracker), Done.
     */
    public static final List<String> LIVE_FILTERS = List.of("all", "open", "stale", "overdue", "review", "bottlenecked", "done");

    /**
     * Filters of the Open issues view (change jira-open-issue-flags): All, Overdue, Stale, Bottlenecked (Review
     * wait or QA wait, change phase-dwell-time-tracker), Dormant.
     */
    public static final List<String> OPEN_FILTERS = List.of("all", "overdue", "stale", "bottlenecked", "dormant");

    /**
     * Views of Work items: the chosen period (default) or every open issue of the person, whatever its sprint.
     */
    public static final List<String> VIEWS = List.of("period", "open");

    /**
     * Filters of a closed period's list: All, Done, Carried over, Bugs, Open now.
     */
    public static final List<String> HISTORY_FILTERS = List.of("all", "done", "carried", "bugs", "open");

    /**
     * Source filter of both lists (task 25.2, pulse-v2-live-connectors): All, Seed (demo data) or Jira
     * (rows of the live connector). Any other value answers 400.
     */
    public static final List<String> SOURCES = List.of("all", "seed", "jira");

    public static final List<String> SORTS = List.of("key", "summary", "status", "sp", "remaining", "due", "last", "signals",
            "resolved");

    private static final List<String> STATUS_ORDER = List.of("To Do", "In Progress", "In Review", "Done");

    private final ModuleContext ctx;

    private final PolicyService policy;

    private final CalcService calc;

    private final NudgeService nudges;

    private final HygieneService hygiene;

    public WorkService(ModuleContext ctx, NudgeService nudges, HygieneService hygiene)
    {
        this.ctx = ctx;

        this.policy = ctx.policy();

        this.calc = ctx.calc();

        this.nudges = nudges;

        this.hygiene = hygiene;
    }

    /**
     * Overview of a person for a period: identity, the period, utilization by sprint, bugs and support,
     * the performance index, and either the active sprint (KPIs, alert, issues needing attention) or the
     * closed period (sprint metrics, utilization, the sprints of the period, the release card).
     */
    public Future<JsonObject> overview(JsonObject user, String personId, String periodKey)
    {
        return visible(user, personId).compose(scope -> resolve(personId, periodKey).compose(period ->
        {
            JsonObject person = new JsonObject().put("person", personId);

            JsonObject withPeriod = person.copy().put("period", period.getString("key"));

            boolean live = isLiveSprint(period);

            Future<JsonObject> identity = identity(scope, personId);

            Future<Object> trend = calc.get(WorkViewFormulas.UTILIZATION_TREND, person);

            Future<Object> bugs = calc.get(WorkloadFormulas.BUG_STATS, withPeriod);

            Future<JsonObject> index = index(personId);

            Future<Object> onboarding = calc.get(WorkViewFormulas.ONBOARDING, person);

            Future<JsonObject> body = live ? liveOverview(person) : closedOverview(withPeriod);

            // On an active onboarding plan utilization is not judged in any period, not only the live sprint
            // (spec work/work-items "New joiners on onboarding").
            return Future.all(List.of(identity, trend, bugs, index, onboarding, body)).map(all -> body.result()
                    .put("person", identity.result())
                    .put("onboarding", onPlan(onboarding.result()))
                    .put("period", period)
                    .put("live", live)
                    .put("planned", PeriodCalendar.isPlanned(period))
                    .put("utilizationTrend", trend.result())
                    .put("bugs", bugs.result())
                    .put("index", index.result()));
        }));
    }

    /**
     * Work items of a person for a period: KPIs, the list with its filter chips (filtered, searched and
     * sorted), and the daily load of the active sprint or the sprints and release card of a closed period.
     * The source filter keeps the issues of one source; the chips count within it, the KPIs and
     * {@code sources} (issues per source) cover every issue. {@code view=open} answers the Open issues view
     * instead ({@link #openWorkItems}), which ignores the period.
     */
    public Future<JsonObject> workItems(JsonObject user, String personId, String view, String periodKey, String filter,
                                        String source, String query, String sort)
    {
        return workItems(user, personId, view, periodKey, filter, source, query, sort, null);
    }

    /**
     * {@link #workItems(JsonObject, String, String, String, String, String, String, String)} limited to the issues
     * in {@code keys} (comma-separated, at most {@link #MAX_KEYS}): the open view an Action center row opens, so
     * the list shows only the issues the row names. Keys are allowed in the open view only.
     */

    // GET /api/v1/work/people/:personId/work-items?period=&filter=stale&source=jira&q=snmp&sort=-signals
    // GET /api/v1/work/people/:personId/work-items?view=open&filter=dormant (no period)
    // GET /api/v1/work/people/:personId/work-items?view=open&keys=PROJ-1,PROJ-2 (only these issues: an Action center row)
    public Future<JsonObject> workItems(JsonObject user, String personId, String view, String periodKey, String filter,
                                        String source, String query, String sort, String keys)
    {
        String shown = view == null || view.isBlank() ? "period" : view;

        if (!VIEWS.contains(shown))
        {
            return Future.failedFuture(ApiException.badRequest("invalid_parameter", "Unknown view '" + shown + "'.").field("view"));
        }

        Set<String> only = keys(keys);

        if (only != null && only.size() > MAX_KEYS)
        {
            return Future.failedFuture(ApiException.badRequest("invalid_parameter", "At most " + MAX_KEYS + " keys.").field("keys"));
        }

        if (only != null && !"open".equals(shown))
        {
            return Future.failedFuture(ApiException.badRequest("invalid_parameter", "Keys work with view=open only.")
                    .field("keys"));
        }

        if ("open".equals(shown))
        {
            return openWorkItems(user, personId, filter, source, query, sort, only);
        }

        return visible(user, personId).compose(scope -> resolve(personId, periodKey).compose(period ->
        {
            boolean live = isLiveSprint(period);

            String chosen = filter == null || filter.isBlank() ? "all" : filter;

            if (!(live ? LIVE_FILTERS : HISTORY_FILTERS).contains(chosen))
            {
                return Future.failedFuture(ApiException.badRequest("invalid_parameter", "Unknown filter '" + chosen + "'.")
                        .field("filter"));
            }

            String from = source == null || source.isBlank() ? "all" : source;

            if (!SOURCES.contains(from))
            {
                return Future.failedFuture(ApiException.badRequest("invalid_parameter", "Unknown source '" + from + "'.")
                        .field("source"));
            }

            String order = sort == null || sort.isBlank() ? (live ? "-signals" : "-resolved") : sort;

            if (!SORTS.contains(order.startsWith("-") ? order.substring(1) : order))
            {
                return Future.failedFuture(ApiException.badRequest("invalid_parameter", "Unknown sort '" + order + "'.")
                        .field("sort"));
            }

            JsonObject person = new JsonObject().put("person", personId);

            JsonObject withPeriod = person.copy().put("period", period.getString("key"));

            Future<JsonObject> identity = identity(scope, personId);

            Future<Object> onboarding = calc.get(WorkViewFormulas.ONBOARDING, person);

            Future<JsonObject> body = live
                    ? liveWorkItems(user, scope, person, withPeriod, chosen, from, query, order)
                    : closedWorkItems(withPeriod, chosen, from, query, order);

            boolean planned = PeriodCalendar.isPlanned(period);

            Future<Object> unassigned = planned
                    ? calc.get(TeamFormulas.SPRINT_UNASSIGNED, new JsonObject().put("period", period.getString("key")))
                    : Future.succeededFuture(null);

            return Future.all(identity, onboarding, body, unassigned).map(all -> body.result()
                    .put("person", identity.result())
                    .put("onboarding", onPlan(onboarding.result()))
                    .put("period", period)
                    .put("live", live)
                    .put("planned", planned)
                    .put("unassigned", unassigned(unassigned.result(), user))
                    .put("filter", chosen)
                    .put("source", from)
                    .put("sort", order));
        }));
    }

    /**
     * The issue drawer: the issue, its assignee, signals, the date and time checks, the phase breakdown
     * ({@code phases}: {@code work.issue}'s phase dwell, change phase-dwell-time-tracker), the nudge state
     * (task 8.3), the Jira slippage and violations (change jira-hygiene-and-slippage, task 4.3) and the activity
     * timeline, where bot and planning events are marked as not counted. A peer's issue answers 404 like a missing one.
     */
    public Future<JsonObject> issue(JsonObject user, String key)
    {
        return policy.scope(user, PolicyService.DOMAIN_PERSON).compose(scope ->
        {
            IssueRepository issues = new IssueRepository(ctx.sql());

            return issues.byKey(scope, key).compose(issue ->
            {
                if (issue == null)
                {
                    return Future.failedFuture(ApiException.notFound("not_found", "Issue not found."));
                }

                UUID id = UUID.fromString(issue.getString("id"));

                String assignee = issue.getString("assigneeId");

                Future<JsonArray> events = issues.events(scope, id);

                Future<Object> signals = calc.get(WorkloadFormulas.ISSUE, new JsonObject().put("issue", id.toString()));

                Future<JsonObject> person = assignee == null ? Future.succeededFuture(null)
                        : new PersonRepository(ctx.sql()).identity(scope, UUID.fromString(assignee));

                Future<JsonObject> nudge = signals.compose(calcIssue -> nudges.state(user, id,
                        ((JsonObject) calcIssue).getJsonArray("flags", new JsonArray())));

                Future<JsonObject> slippage = hygiene.drawer(user, scope, issue);

                return Future.all(List.of(events, signals, person, nudge, slippage)).map(all ->
                {
                    JsonArray timeline = new JsonArray();

                    for (Object item : events.result())
                    {
                        JsonObject event = (JsonObject) item;

                        boolean counted = !event.getBoolean("isBot", false)
                                && WorkloadFormulas.COUNTED_ACTIVITY.contains(event.getString("kind"))
                                && assignee != null && assignee.equals(event.getString("actorId"));

                        timeline.add(event.copy().put("counted", counted));
                    }

                    JsonObject calcIssue = (JsonObject) signals.result();

                    return new JsonObject()
                            .put("issue", issue)
                            .put("assignee", person.result())
                            .put("flags", calcIssue.getValue("flags"))
                            .put("noEstimate", calcIssue.getValue("noEstimate"))
                            .put("checks", calcIssue.getValue("checks"))
                            .put("remainingHours", calcIssue.getValue("remainingHours"))
                            .put("loggedHours", calcIssue.getValue("loggedHours"))
                            .put("loggedSource", calcIssue.getValue("loggedSource"))
                            .put("plannedHours", calcIssue.getValue("plannedHours"))
                            .put("lastActivity", calcIssue.getValue("lastActivity"))
                            .put("phases", calcIssue.getValue("phase"))
                            .put("nudge", nudge.result())
                            .put("slippage", slippage.result().getValue("slippage"))
                            .put("violations", slippage.result().getJsonArray("violations"))
                            .put("timeline", timeline);
                });
            });
        });
    }

    // ------------------------------------------------------------------ overview parts

    private Future<JsonObject> liveOverview(JsonObject person)
    {
        Future<Object> live = calc.get(WorkloadFormulas.LIVE_SPRINT, person);

        Future<Object> issues = calc.get(WorkViewFormulas.LIVE_ISSUES, person);

        Future<Object> alert = calc.get(WorkViewFormulas.LIVE_ALERT, person);

        Future<Object> onboarding = calc.get(WorkViewFormulas.ONBOARDING, person);

        return Future.all(live, issues, alert, onboarding).map(all ->
        {
            JsonObject metrics = (JsonObject) live.result();

            JsonArray items = ((JsonObject) issues.result()).getJsonArray("items");

            boolean onPlan = onPlan(onboarding.result());

            // the "No update > N days" tile counts only the issues flagged Stale, not the live sprint's wider signal list
            // (metrics.stale, which also holds Overdue and Not started issues updated recently)
            List<JsonObject> stale = list(items).stream().filter(issue -> hasFlag(issue, "Stale")).toList();

            Integer oldest = stale.stream().map(issue -> issue.getInteger("idleDays", 0)).max(Integer::compare).orElse(null);

            JsonObject kpis = new JsonObject()
                    .put("tasks", items.size())
                    .put("storyPoints", metrics.getValue("sp"))
                    .put("done", metrics.getJsonArray("done").size())
                    .put("open", metrics.getJsonArray("open").size())
                    .put("stale", stale.size())
                    .put("oldest", oldest)
                    .put("staleAfter", metrics.getValue("staleAfter"))
                    .put("remainingHours", metrics.getValue("rem"))
                    .put("workDays", metrics.getValue("work"))
                    .put("focus", metrics.getValue("focus"))
                    .put("utilization", metrics.getValue("util"))
                    .put("band", metrics.getValue("band"))
                    .put("capacity", metrics.getValue("cap"))
                    .put("onboarding", onPlan);

            List<JsonObject> attention = list(items).stream()
                    .filter(issue -> !issue.getJsonArray("flags", new JsonArray()).isEmpty())
                    .toList();

            return new JsonObject()
                    .put("kpis", kpis)
                    .put("alert", ResultGuard.isNotApplicable(alert.result()) ? null : alert.result())
                    .put("needsAttention", new JsonArray(new ArrayList<Object>(sorted(attention, "-signals"))));
        });
    }

    private static boolean onPlan(Object onboarding)
    {
        return onboarding != null && !ResultGuard.isNotApplicable(onboarding);
    }

    private Future<JsonObject> closedOverview(JsonObject withPeriod)
    {
        Future<Object> metrics = calc.get(WorkloadFormulas.SPRINT_METRICS, withPeriod);

        Future<Object> utilization = calc.get(WorkloadFormulas.UTILIZATION, withPeriod);

        Future<Object> sprints = calc.get(WorkViewFormulas.SPRINT_BREAKDOWN, withPeriod);

        Future<Object> release = calc.get(WorkViewFormulas.RELEASE_CARD, withPeriod);

        Future<Object> band = calc.get(WorkViewFormulas.UTILIZATION_BAND, withPeriod);

        // The issues of the period, as Work items lists them: a sprint that only overlaps a month or release
        // must not bring in its issues resolved outside it.
        Future<Object> issues = calc.get(WorkViewFormulas.PERIOD_ISSUES, withPeriod);

        Future<Object> load = calc.get(WorkloadFormulas.PLANNED_LOAD, withPeriod);

        return Future.all(List.of(metrics, utilization, sprints, release, band, issues, load)).map(all -> new JsonObject()
                .put("issueCount", ((JsonObject) issues.result()).getJsonArray("items").size())
                .put("metrics", metrics.result())
                .put("utilization", utilization.result())
                .put("plannedLoad", plannedLoad(load.result()))
                .put("utilizationBand", band.result())
                .put("sprints", ((JsonObject) sprints.result()).getJsonArray("sprints"))
                .put("release", ResultGuard.isNotApplicable(release.result()) ? null : release.result()));
    }

    // ------------------------------------------------------------------ work items parts

    /**
     * The Open issues view (change jira-open-issue-flags decision 4): every issue of the person that is not Done,
     * in any sprint or none, from {@code work.openIssues}, with the filters All, Overdue, Stale and Dormant and their
     * counts (within the source filter), search and sort as in the live list. It does not read the period.
     */
    /** The most issue keys a work-items request may name. */
    static final int MAX_KEYS = 100;

    /** The distinct keys of a comma-separated list, or null when it names none. */
    private static Set<String> keys(String keys)
    {
        if (keys == null || keys.isBlank())
        {
            return null;
        }

        Set<String> out = new LinkedHashSet<>();

        for (String key : keys.split(","))
        {
            if (!key.isBlank())
            {
                out.add(key.strip());
            }
        }

        return out.isEmpty() ? null : out;
    }

    private Future<JsonObject> openWorkItems(JsonObject user, String personId, String filter, String source, String query,
                                             String sort, Set<String> only)
    {
        String chosen = filter == null || filter.isBlank() ? "all" : filter;

        if (!OPEN_FILTERS.contains(chosen))
        {
            return Future.failedFuture(ApiException.badRequest("invalid_parameter", "Unknown filter '" + chosen + "'.")
                    .field("filter"));
        }

        String from = source == null || source.isBlank() ? "all" : source;

        if (!SOURCES.contains(from))
        {
            return Future.failedFuture(ApiException.badRequest("invalid_parameter", "Unknown source '" + from + "'.")
                    .field("source"));
        }

        String order = sort == null || sort.isBlank() ? "-signals" : sort;

        if (!SORTS.contains(order.startsWith("-") ? order.substring(1) : order))
        {
            return Future.failedFuture(ApiException.badRequest("invalid_parameter", "Unknown sort '" + order + "'.")
                    .field("sort"));
        }

        return visible(user, personId).compose(scope ->
        {
            JsonObject person = new JsonObject().put("person", personId);

            Future<JsonObject> identity = identity(scope, personId);

            Future<Object> onboarding = calc.get(WorkViewFormulas.ONBOARDING, person);

            Future<Object> open = calc.get(WorkloadFormulas.OPEN_ISSUES, person);

            return Future.all(identity, onboarding, open).map(all ->
            {
                JsonObject result = (JsonObject) open.result();

                List<JsonObject> listed = list(result.getJsonArray("issues"));

                List<JsonObject> every = only == null ? listed
                        : listed.stream().filter(issue -> only.contains(issue.getString("key"))).toList();

                List<JsonObject> items = fromSource(every, from);

                Map<String, Predicate<JsonObject>> filters = Map.of(
                        "all", issue -> true,
                        "overdue", issue -> hasFlag(issue, "Overdue"),
                        "stale", issue -> hasFlag(issue, "Stale"),
                        "bottlenecked", WorkService::bottlenecked,
                        "dormant", issue -> issue.getBoolean("dormant", false));

                JsonObject chips = new JsonObject();

                OPEN_FILTERS.forEach(f -> chips.put(f, (int) items.stream().filter(filters.get(f)).count()));

                return new JsonObject()
                        .put("person", identity.result())
                        .put("onboarding", onPlan(onboarding.result()))
                        .put("view", "open")
                        .put("live", false)
                        .put("activityDays", result.getValue("activityDays"))
                        .put("staleAfter", result.getValue("staleAfter"))
                        .put("chips", chips)
                        .put("sources", sources(every))
                        .put("items", select(items, filters.get(chosen), query, order))
                        .put("filter", chosen)
                        .put("source", from)
                        .put("sort", order)
                        .put("keys", only == null ? null : new JsonArray(new ArrayList<Object>(only)));
            });
        });
    }

    private Future<JsonObject> liveWorkItems(JsonObject user, Scope scope, JsonObject person, JsonObject withPeriod, String filter,
                                             String source, String query, String sort)
    {
        Future<Object> live = calc.get(WorkloadFormulas.LIVE_SPRINT, person);

        Future<Object> issues = calc.get(WorkViewFormulas.LIVE_ISSUES, person);

        Future<Object> metrics = calc.get(WorkloadFormulas.SPRINT_METRICS, withPeriod);

        // Daily load with the End date pushed violations of the issues behind each past day (read fresh, on a copy)
        Future<Object> daily = calc.get(WorkViewFormulas.DAILY_LOAD, person).compose(load ->
        {
            if (!(load instanceof JsonObject value) || !(value.getValue("days") instanceof JsonArray))
            {
                return Future.succeededFuture(load);
            }

            JsonObject copy = value.copy();

            List<JsonObject> days = new ArrayList<>();

            copy.getJsonArray("days").forEach(day -> days.add((JsonObject) day));

            return PushLinks.attach(ctx.sql(), user, scope, days).map(v -> (Object) copy);
        });

        return Future.all(live, issues, metrics, daily).map(all ->
        {
            JsonObject sprint = (JsonObject) live.result();

            JsonObject list = (JsonObject) issues.result();

            JsonObject delivery = (JsonObject) metrics.result();

            List<JsonObject> every = list(list.getJsonArray("items"));

            List<JsonObject> items = fromSource(every, source);

            Map<String, Predicate<JsonObject>> filters = Map.of(
                    "all", issue -> true,
                    "open", issue -> !"Done".equals(issue.getString("status")),
                    "stale", issue -> hasFlag(issue, "Stale") || hasFlag(issue, "Not started"),
                    "overdue", issue -> hasFlag(issue, "Overdue"),
                    "review", issue -> "In Review".equals(issue.getString("status")),
                    "bottlenecked", WorkService::bottlenecked,
                    "done", issue -> "Done".equals(issue.getString("status")));

            JsonObject chips = new JsonObject();

            LIVE_FILTERS.forEach(f -> chips.put(f, (int) items.stream().filter(filters.get(f)).count()));

            JsonObject kpis = new JsonObject()
                    .put("committed", delivery.getValue("com"))
                    .put("issues", every.size())
                    .put("done", delivery.getValue("dsp"))
                    .put("commitment", delivery.getValue("commit"))
                    .put("unit", delivery.getString("unit", "SP"))
                    .put("remainingHours", sprint.getValue("rem"))
                    .put("workDays", sprint.getValue("work"))
                    .put("focus", sprint.getValue("focus"))
                    .put("elapsedPct", list.getValue("elapsedPct"))
                    .put("workingDaysLeft", list.getValue("workingDaysLeft"));

            return new JsonObject()
                    .put("kpis", kpis)
                    .put("chips", chips)
                    .put("sources", sources(every))
                    .put("items", select(items, filters.get(filter), query, sort))
                    .put("dailyLoad", daily.result());
        });
    }

    private Future<JsonObject> closedWorkItems(JsonObject withPeriod, String filter, String source, String query, String sort)
    {
        Future<Object> metrics = calc.get(WorkloadFormulas.SPRINT_METRICS, withPeriod);

        Future<Object> utilization = calc.get(WorkloadFormulas.UTILIZATION, withPeriod);

        Future<Object> sprints = calc.get(WorkViewFormulas.SPRINT_BREAKDOWN, withPeriod);

        Future<Object> release = calc.get(WorkViewFormulas.RELEASE_CARD, withPeriod);

        Future<Object> issues = calc.get(WorkViewFormulas.PERIOD_ISSUES, withPeriod);

        Future<Object> band = calc.get(WorkViewFormulas.UTILIZATION_BAND, withPeriod);

        Future<Object> load = calc.get(WorkloadFormulas.PLANNED_LOAD, withPeriod);

        return Future.all(List.of(metrics, utilization, sprints, release, issues, band, load)).map(all ->
        {
            List<JsonObject> every = list(((JsonObject) issues.result()).getJsonArray("items"));

            List<JsonObject> items = fromSource(every, source);

            Map<String, Predicate<JsonObject>> filters = Map.of(
                    "all", issue -> true,
                    "done", issue -> "Done".equals(issue.getString("status")),
                    "carried", issue -> issue.getBoolean("carriedOver", false),
                    "bugs", issue -> "Bug".equals(issue.getString("issueType")),
                    // every issue not Done now, whatever its sprint: In QA and In Review included, as the list shows them
                    "open", issue -> !"Done".equals(issue.getString("status")));

            JsonObject chips = new JsonObject();

            HISTORY_FILTERS.forEach(f -> chips.put(f, (int) items.stream().filter(filters.get(f)).count()));

            return new JsonObject()
                    .put("metrics", metrics.result())
                    .put("utilization", utilization.result())
                    .put("plannedLoad", plannedLoad(load.result()))
                    .put("utilizationBand", band.result())
                    .put("sprints", ((JsonObject) sprints.result()).getJsonArray("sprints"))
                    .put("release", ResultGuard.isNotApplicable(release.result()) ? null : release.result())
                    .put("chips", chips)
                    .put("sources", sources(every))
                    .put("items", select(items, filters.get(filter), query, sort));
        });
    }

    // ------------------------------------------------------------------ helpers

    private Future<Scope> visible(JsonObject user, String personId)
    {
        return policy.requireVisible(user, personId, PolicyService.DOMAIN_PERSON);
    }

    private Future<JsonObject> identity(Scope scope, String personId)
    {
        return new PersonRepository(ctx.sql()).identity(scope, UUID.fromString(personId));
    }

    /**
     * The period of a key, or of the active sprint (the current month when none) without one; a bad key
     * answers 400.
     */
    private Future<JsonObject> resolve(String personId, String key)
    {
        Future<String> chosen;

        if (key == null || key.isBlank())
        {
            chosen = calc.get(WorkViewFormulas.LIVE_ISSUES, new JsonObject().put("person", personId)).map(live ->
            {
                Object sprint = ((JsonObject) live).getValue("sprint");

                return sprint instanceof String s ? s : "m:" + YearMonth.from(calc.clock().today());
            });
        }
        else
        {
            chosen = Future.succeededFuture(key);
        }

        return chosen.compose(k -> calc.get("core.period", new JsonObject().put("period", k)))
                .map(period -> (JsonObject) period)
                .recover(error -> error instanceof IllegalArgumentException
                        ? Future.failedFuture(ApiException.badRequest("invalid_parameter", "Unknown period.").field("period"))
                        : Future.failedFuture(error));
    }

    /**
     * The person's index this quarter and at the end of the last closed quarter.
     */
    private Future<JsonObject> index(String personId)
    {
        LocalDate today = calc.clock().today();

        String quarter = "q:Q" + ((today.getMonthValue() - 1) / 3 + 1);

        Future<Object> current = calc.get("core.index", new JsonObject().put("person", personId).put("period", quarter));

        Future<Object> history = calc.get("core.indexHistory", new JsonObject().put("person", personId));

        return Future.all(current, history).map(all ->
        {
            Object previous = history.result() instanceof JsonArray h && !h.isEmpty() ? h.getValue(h.size() - 1) : null;

            return new JsonObject().put("value", current.result()).put("previous", previous);
        });
    }

    /**
     * The planned load of a sprint that has not started, {@code {work, capacity, remainingHours, open, focus}} (work
     * and capacity in days), or null for any other period.
     */
    private static JsonObject plannedLoad(Object load)
    {
        if (!(load instanceof JsonObject l) || ResultGuard.isNotApplicable(l))
        {
            return null;
        }

        return new JsonObject()
                .put("work", l.getValue("work"))
                .put("capacity", l.getValue("cap"))
                .put("remainingHours", l.getValue("rem"))
                .put("open", l.getJsonArray("open", new JsonArray()).size())
                .put("focus", l.getValue("focus"));
    }

    /**
     * The issues of a planned sprint that count for no person: their totals for everyone who sees the list, their keys,
     * summaries and links only for {@code all.view}, as on Team utilization; null for any other period.
     */
    private static JsonObject unassigned(Object loose, JsonObject user)
    {
        if (!(loose instanceof JsonObject l) || ResultGuard.isNotApplicable(l))
        {
            return null;
        }

        return PolicyService.permissions(user).contains("all.view") ? l : l.copy().put("items", new JsonArray());
    }

    private static boolean isLiveSprint(JsonObject period)
    {
        return "sprint".equals(period.getString("kind")) && period.getBoolean("active", false);
    }

    private static boolean hasFlag(JsonObject issue, String label)
    {
        return issue.getJsonArray("flags", new JsonArray()).stream().anyMatch(f -> label.equals(((JsonArray) f).getString(1)));
    }

    /**
     * Whether the issue is flagged Review wait or QA wait (the Bottlenecked chip, change phase-dwell-time-tracker).
     */
    private static boolean bottlenecked(JsonObject issue)
    {
        return hasFlag(issue, PhaseDwell.REVIEW_WAIT) || hasFlag(issue, PhaseDwell.QA_WAIT);
    }

    /**
     * The issues of one source, or all of them for {@code all}.
     */
    private static List<JsonObject> fromSource(List<JsonObject> items, String source)
    {
        return "all".equals(source) ? items : items.stream().filter(issue -> source.equals(issue.getString("source"))).toList();
    }

    /**
     * Issues per source, {@code {all, seed, jira}}, for the source filter.
     */
    private static JsonObject sources(List<JsonObject> items)
    {
        JsonObject counts = new JsonObject();

        SOURCES.forEach(s -> counts.put(s, fromSource(items, s).size()));

        return counts;
    }

    private static JsonArray select(List<JsonObject> items, Predicate<JsonObject> filter, String query, String sort)
    {
        String q = query == null ? "" : query.strip().toLowerCase(Locale.ROOT);

        List<JsonObject> chosen = items.stream()
                .filter(filter)
                .filter(issue -> q.isEmpty() || (issue.getString("key", "") + " " + issue.getString("summary", ""))
                        .toLowerCase(Locale.ROOT).contains(q))
                .toList();

        return new JsonArray(new ArrayList<Object>(sorted(chosen, sort)));
    }

    /**
     * The list in the order of {@code sort} ({@code -} first for descending), ties by key.
     */
    private static List<JsonObject> sorted(List<JsonObject> items, String sort)
    {
        boolean descending = sort.startsWith("-");

        String key = descending ? sort.substring(1) : sort;

        Comparator<JsonObject> by = switch (key)
        {
            case "summary" -> Comparator.comparing((JsonObject i) -> text(i, "summary", ""));
            case "status" -> Comparator.comparingInt((JsonObject i) -> STATUS_ORDER.indexOf(i.getString("status")));
            case "sp" -> Comparator.comparingDouble((JsonObject i) -> number(i, "storyPoints"));
            case "remaining" -> Comparator.comparingDouble((JsonObject i) -> number(i, "remainingHours"));
            case "due" -> Comparator.comparing((JsonObject i) -> text(i, "dueOn", "9999-12-31"));
            case "last" -> Comparator.comparing((JsonObject i) -> text(i, "lastActivity", ""));
            case "signals" -> Comparator.comparingInt((JsonObject i) -> i.getJsonArray("flags", new JsonArray()).size());
            case "resolved" -> Comparator.comparing((JsonObject i) -> text(i, "resolvedOn", "9999-12-31"));
            default -> Comparator.comparing((JsonObject i) -> i.getString("key"));
        };

        Comparator<JsonObject> ordered = descending ? by.reversed() : by;

        List<JsonObject> out = new ArrayList<>(items);

        out.sort(ordered.thenComparing(i -> i.getString("key")));

        return out;
    }

    /**
     * A text field for sorting, {@code fallback} when absent, null or marked not applicable (an open issue often has
     * no due date).
     */
    private static String text(JsonObject issue, String key, String fallback)
    {
        return issue.getValue(key) instanceof String value ? value : fallback;
    }

    private static double number(JsonObject issue, String key)
    {
        Object value = issue.getValue(key);

        return value instanceof Number n ? n.doubleValue() : 0;
    }

    private static List<JsonObject> list(JsonArray rows)
    {
        List<JsonObject> out = new ArrayList<>();

        rows.forEach(row -> out.add((JsonObject) row));

        return out;
    }
}
