package com.pulse.calc.work;

import com.pulse.calc.core.CalendarFormat;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Effort and extra-mile points (task 11.1, spec work/effort-extra-mile, reference section 7.4), ported
 * from the effort part of the prototype's {@code monthStats}, {@code itemPts} and the requester
 * ranking of {@code pEffortTeam} (app.js ~429-503), plus the detection of unplanned and extra work from
 * the Track 2 tables. Pure functions over plain data.
 *
 * <p>An item is {@code {id, kind, ref, title, requestedBy, detectionNote, evidenceSource, occurredOn,
 * hours, isDone, valuesCredited, state}} (the {@code extra_items} row). Points come from the rule
 * {@code pts} per kind; reviews earn {@code pts.reviews} per 5 reviews; a visit's points come from
 * Track 3 (the {@code visitPoints} map, item ref to points).
 */
public final class Effort
{

    public static final String MIDSPRINT = "midsprint";

    public static final String INCIDENT = "incident";

    public static final String TAKEOVER = "takeover";

    public static final String HELP = "help";

    public static final String UNTRACKED = "untracked";

    public static final String REVIEWS = "reviews";

    public static final String SUPPORT = "support";

    public static final String PROACTIVE_FIX = "proactivefix";

    public static final String VISIT = "visit";

    /**
     * A Risk Appetite candidate (change risk-appetite-rm-confirmation): an early risk or blocker raised, a POC / spike /
     * R&amp;D issue or a core refactor / performance PR; its {@code signal} says which.
     */
    public static final String RISK = "risk";

    /** The signals of a {@link #RISK} item, each counted by its own Risk Appetite culture parameter. */
    public static final String SIGNAL_BLOCKER = "blocker";

    public static final String SIGNAL_POC = "poc";

    public static final String SIGNAL_REFACTOR = "refactor";

    /** Given by of an Added mid-sprint item the person put into the sprint themself. */
    public static final String SELF_ADDED = "Self-added";

    /** Given by of a Took over item the person reassigned to themself. */
    public static final String SELF_PICKED = "Self-picked";

    /**
     * Reviews for others earn their points per this many reviews.
     */
    public static final int REVIEWS_PER_POINT_STEP = 5;

    /**
     * The values each kind credits (reference section 7.4); a visit's values follow its purpose.
     */
    public static final Map<String, List<String>> CREDITS = Map.of(
            MIDSPRINT, List.of("Adaptability", "Agility in Execution"),
            INCIDENT, List.of("Resilience", "Outcome Ownership"),
            TAKEOVER, List.of("Collaboration", "Outcome Ownership"),
            HELP, List.of("Collaboration"),
            UNTRACKED, List.of("Resourcefulness"),
            REVIEWS, List.of("Collaboration"),
            SUPPORT, List.of("Outcome Ownership", "Collaboration"),
            PROACTIVE_FIX, List.of("Problem Solving", "Collaboration"),
            RISK, List.of("Risk Appetite"));

    public static final String PLANNING_MESSAGE = "This is a planning signal for the manager, not a performance problem";

    private Effort()
    {
    }

    /**
     * {@code itemPts}: a visit's points from Track 3; otherwise 0 until the work is done, then the kind's
     * points ({@code reviews}: per 5 reviews, the count being the number at the start of {@code ref}).
     */
    public static double points(JsonObject item, JsonObject rules, JsonObject visitPoints)
    {
        String kind = item.getString("kind");

        if (VISIT.equals(kind))
        {
            Object points = visitPoints == null ? null : visitPoints.getValue(item.getString("ref"));

            return points instanceof Number n ? n.doubleValue() : 0;
        }

        if (!item.getBoolean("isDone", false))
        {
            return 0;
        }

        Object value = rules.getJsonObject("pts", new JsonObject()).getValue(kind);

        double points = value instanceof Number n ? n.doubleValue() : 0;

        return REVIEWS.equals(kind) ? points * Math.floor(leadingInt(item.getString("ref")) / (double) REVIEWS_PER_POINT_STEP) : points;
    }

    /**
     * Below this share of {@code dayHours} a logged day reads as short ({@code calendar}).
     */
    public static final double SHORT_DAY_PCT = 50;

    /**
     * {@code calendar}: the Daily log of a period, one cell per day from the day facts of
     * {@code work.periodWork}: before joining, future, holiday, leave, customer visit, weekend work or a
     * day off, code only (commits, no worklog), else a working day by hours logged against {@code dayHours}
     * (short below {@value #SHORT_DAY_PCT}%, normal to 100%, long to rule {@code over}, then very long).
     * {@code tone} is the heat tone of the cell, '' for leave, holiday and visit.
     *
     * @return {@code [{date, kind, label, hours, tone}]}
     */
    public static JsonArray dailyLog(JsonArray facts, LocalDate today, JsonObject rules)
    {
        double dayHours = rules.getDouble("dayHours", 8.0);

        double over = rules.getDouble("over", 120.0);

        JsonArray out = new JsonArray();

        for (Object item : facts)
        {
            JsonObject f = (JsonObject) item;

            LocalDate date = LocalDate.parse(f.getString("date"));

            double hours = Workload.orZero(Workload.number(f, "hours"));

            // one decimal at most: worklog seconds turn into hours like 7.333333333333333
            double shown = Math.round(hours * 10) / 10.0;

            String label = (shown == Math.rint(shown) ? String.valueOf((long) shown) : String.valueOf(shown)) + "h";

            String kind;

            String tone = "";

            if (f.getBoolean("beforeJoining", false))
            {
                kind = "prejoin";

                label = "";
            }
            else if (date.isAfter(today))
            {
                kind = "future";

                label = "";
            }
            else if (f.getBoolean("holiday", false))
            {
                kind = "holiday";

                label = "Hol";
            }
            else if (f.getBoolean("leave", false))
            {
                kind = "leave";

                label = "Leave";
            }
            else if (f.getBoolean("visit", false))
            {
                kind = "visit";

                label = "Visit";
            }
            else if (!f.getBoolean("weekday", true))
            {
                kind = hours > 0 ? "weekend" : "off";

                tone = hours > 0 ? "accent" : "";

                label = hours > 0 ? label : "";
            }
            else if (hours == 0 && f.getBoolean("commits", false))
            {
                kind = "codeOnly";

                tone = "info";

                label = "Code";
            }
            else
            {
                double pct = hours / dayHours * 100;

                kind = pct > 100 ? "long" : "work";

                tone = pct < SHORT_DAY_PCT ? "info" : pct <= 100 ? "ok" : pct <= over ? "warn" : "danger";
            }

            out.add(new JsonObject().put("date", f.getString("date")).put("kind", kind).put("label", label).put("hours", hours)
                    .put("tone", tone));
        }

        return out;
    }

    /**
     * The points each item scores for the culture bonus (spec work/effort-extra-mile "Caps"): confirmed
     * items count in the order they were confirmed ({@code decidedAt}, then date) until the person's
     * month of the work reaches {@code monthCap}, visits separately up to {@code visitCap}; the excess
     * does not score, so a later confirmation never takes points from an earlier one. Other items keep their points (the
     * bonus reads confirmed items only). Deviation: the prototype's {@code valueBonus} ignores the
     * monthly caps, which only its {@code monthStats} totals show; the spec's "the excess does not score"
     * wins.
     *
     * @param items {@code {id, occurredOn, decidedAt, kind, ref, isDone, state, valuesCredited}} of one person
     * @return per item, in the order given: {@code {state, points, values, capped}}, where {@code capped}
     *         is the points the cap took away
     */
    public static JsonArray scored(List<JsonObject> items, JsonObject rules, JsonObject visitPoints)
    {
        double monthCap = rules.getDouble("monthCap", 6.0);

        double visitCap = rules.getDouble("visitCap", 8.0);

        List<Integer> order = new ArrayList<>();

        for (int i = 0; i < items.size(); i++)
        {
            order.add(i);
        }

        order.sort(Comparator.comparing((Integer i) -> items.get(i).getValue("decidedAt") == null ? "~"
                        : String.valueOf(items.get(i).getValue("decidedAt")))
                .thenComparing(i -> String.valueOf(items.get(i).getValue("occurredOn")))
                .thenComparing(i -> String.valueOf(items.get(i).getValue("id"))));

        Map<String, Double> used = new LinkedHashMap<>();

        double[] points = new double[items.size()];

        double[] taken = new double[items.size()];

        for (int i : order)
        {
            JsonObject item = items.get(i);

            double raw = points(item, rules, visitPoints);

            points[i] = raw;

            if (!"confirmed".equals(item.getString("state")) || raw <= 0)
            {
                continue;
            }

            boolean visit = VISIT.equals(item.getString("kind"));

            String month = String.valueOf(item.getValue("occurredOn"));

            String bucket = (month.length() >= 7 ? month.substring(0, 7) : month) + (visit ? ":visit" : ":work");

            double before = used.getOrDefault(bucket, 0.0);

            double counted = Math.max(0, Math.min(raw, (visit ? visitCap : monthCap) - before));

            used.put(bucket, before + counted);

            points[i] = counted;

            taken[i] = raw - counted;
        }

        JsonArray out = new JsonArray();

        for (int i = 0; i < items.size(); i++)
        {
            JsonObject item = items.get(i);

            out.add(new JsonObject()
                    .put("state", item.getString("state"))
                    .put("points", points[i])
                    .put("values", item.getJsonArray("valuesCredited", new JsonArray()))
                    .put("capped", taken[i]));
        }

        return out;
    }

    /**
     * Whether an item's hours are an issue's tracked time (its {@code ref} an issue key): every kind but untracked
     * PRs, reviews and visits, which carry hours of their own.
     */
    public static boolean issueBacked(JsonObject item)
    {
        String kind = item.getString("kind");

        String ref = item.getString("ref");

        return ref != null && !ref.isBlank() && !UNTRACKED.equals(kind) && !REVIEWS.equals(kind) && !VISIT.equals(kind);
    }

    /**
     * The items with their hours scoped to the period: an item saves its issue's hours over all time when detected,
     * so a ticket carried into the sprint brings the hours of earlier sprints. An issue-backed item whose ref is in
     * {@code hoursInPeriod} (the person's hours on that issue inside the period, see
     * {@code EffortFormulas.itemHoursInPeriod}) takes those hours, keeping the stored ones as {@code hoursAll} when they
     * differ; any other item is unchanged.
     */
    public static List<JsonObject> inPeriod(List<JsonObject> items, Map<String, Double> hoursInPeriod)
    {
        List<JsonObject> out = new ArrayList<>();

        for (JsonObject item : items)
        {
            Double period = issueBacked(item) && hoursInPeriod != null ? hoursInPeriod.get(item.getString("ref")) : null;

            if (period == null)
            {
                out.add(item);

                continue;
            }

            double stored = Workload.orZero(Workload.number(item, "hours"));

            double hours = Math.round(period * 100) / 100.0;

            JsonObject scoped = item.copy().put("hours", hours);

            if (Math.abs(stored - hours) > 0.005)
            {
                scoped.put("hoursAll", stored);
            }

            out.add(scoped);
        }

        return out;
    }

    /**
     * The effort totals of {@code monthStats} for a period's items and hours logged: unplanned,
     * untracked, review and visit hours, planned hours (the rest), confirmed and pending points within
     * the monthly caps ({@code monthCap}, and {@code visitCap} for visits apart), whether a cap was hit,
     * confirmed visit points and the unplanned share %.
     */
    public static JsonObject totals(List<JsonObject> items, double logged, JsonObject rules, JsonObject visitPoints)
    {
        double unplanned = 0;

        double untracked = 0;

        double reviews = 0;

        double visits = 0;

        List<JsonObject> work = new ArrayList<>();

        List<JsonObject> visitItems = new ArrayList<>();

        for (JsonObject item : items)
        {
            String kind = item.getString("kind");

            double hours = Workload.orZero(Workload.number(item, "hours"));

            if (UNTRACKED.equals(kind))
            {
                untracked += hours;
            }
            else if (REVIEWS.equals(kind))
            {
                reviews += hours;
            }
            else if (VISIT.equals(kind))
            {
                visits += hours;
            }
            else
            {
                unplanned += hours;
            }

            (VISIT.equals(kind) ? visitItems : work).add(item);
        }

        // never more unplanned than was logged: planned is the rest, and the share stays within 100%
        unplanned = Math.min(unplanned, Math.max(0, logged));

        double[] workPoints = capped(work, rules.getDouble("monthCap", 6.0), rules, visitPoints);

        double[] visitPts = capped(visitItems, rules.getDouble("visitCap", 8.0), rules, visitPoints);

        return new JsonObject()
                .put("unplanned", unplanned)
                .put("untracked", untracked)
                .put("reviews", reviews)
                .put("visitH", visits)
                .put("planned", Math.max(0, logged - unplanned - untracked - reviews - visits))
                .put("ptsConf", Math.round((workPoints[0] + visitPts[0]) * 100) / 100.0)
                .put("ptsPend", Math.round((workPoints[1] + visitPts[1]) * 100) / 100.0)
                .put("capped", workPoints[2] > 0 || visitPts[2] > 0)
                .put("visitPts", visitPts[0])
                .put("share", share(unplanned + untracked, logged));
    }

    /**
     * The unplanned share %: unplanned and untracked hours over the hours logged, rounded and at most 100;
     * 0 with nothing logged.
     */
    public static int share(double unplannedAndUntracked, double logged)
    {
        return logged <= 0 ? 0 : (int) Math.min(100, Math.round(unplannedAndUntracked / logged * 100));
    }

    /** Fallback reason: the issue was reassigned to the person while In Progress or In Review. */
    public static final String FALLBACK_TAKEOVER = "takeover";

    /** Fallback reason: a Bug, Defect, Support or Incident issue created in the period. */
    public static final String FALLBACK_REACTIVE = "reactive";

    /** Issue types that are reactive work when created in the period, lower case. */
    static final Set<String> REACTIVE_TYPES = Set.of("bug", "defect", "support", "incident");

    /** Statuses in which a reassignment is a takeover, lower case. */
    static final Set<String> STARTED_STATUSES = Set.of("in progress", "in review");

    /**
     * Unplanned hours for a period without a started sprint (a month, quarter or release), where the
     * sprint-based items cannot tell planned from unplanned work. Each issue the person worked on in the
     * period counts once, under the first reason that applies; all other work (stories, tasks,
     * improvements, epics, whenever they were created) stays planned:
     * <ol>
     *   <li>{@value #FALLBACK_REACTIVE}: a Bug, Defect, Support or Incident created in the period, every hour of it;</li>
     *   <li>{@value #FALLBACK_TAKEOVER}: reassigned to the person in the period while In Progress or In Review
     *       ({@code takenOverOn}), the hours from that day on.</li>
     * </ol>
     *
     * @param issues {@code [{issueId, key, issueType, title, url, createdOn, takenOverOn}]}, dates, title and url or null
     * @param hours  issue id to the person's hours on it per day ({@code {"2026-11-04": 3.5}}) in the period
     * @return {@code {hours, takeover, reactive, issues: [{key, reason, hours, issueType, title, url}]}}, so the
     *         screen can list what the unplanned hours are
     */
    public static JsonObject fallbackUnplanned(List<JsonObject> issues, Map<String, JsonObject> hours, LocalDate from,
                                               LocalDate to)
    {
        Map<String, Double> byReason = new LinkedHashMap<>();

        byReason.put(FALLBACK_TAKEOVER, 0.0);

        byReason.put(FALLBACK_REACTIVE, 0.0);

        JsonArray counted = new JsonArray();

        double total = 0;

        for (JsonObject issue : issues)
        {
            LocalDate created = day(issue.getString("createdOn"));

            LocalDate takenOver = day(issue.getString("takenOverOn"));

            boolean createdInPeriod = created != null && !created.isBefore(from) && !created.isAfter(to);

            String reason;

            LocalDate countFrom = from;

            if (createdInPeriod && REACTIVE_TYPES.contains(lower(issue.getString("issueType"))))
            {
                reason = FALLBACK_REACTIVE;
            }
            else if (takenOver != null && !takenOver.isBefore(from) && !takenOver.isAfter(to))
            {
                reason = FALLBACK_TAKEOVER;

                countFrom = takenOver;
            }
            else
            {
                continue;
            }

            double issueHours = 0;

            JsonObject days = hours.getOrDefault(issue.getString("issueId"), new JsonObject());

            for (String key : days.fieldNames())
            {
                LocalDate day = LocalDate.parse(key);

                if (!day.isBefore(countFrom) && !day.isAfter(to))
                {
                    issueHours += Workload.orZero(Workload.number(days, key));
                }
            }

            if (issueHours > 0)
            {
                total += issueHours;

                byReason.merge(reason, issueHours, Double::sum);

                counted.add(new JsonObject().put("key", issue.getString("key")).put("reason", reason).put("hours", issueHours)
                        .put("issueType", issue.getString("issueType")).put("title", issue.getString("title"))
                        .put("url", issue.getString("url")));
            }
        }

        JsonObject out = new JsonObject().put("hours", total);

        byReason.forEach(out::put);

        return out.put("issues", counted);
    }

    /**
     * The totals of {@link #totals} with {@code unplanned} replaced (the fallback of a period without a
     * started sprint), at most the hours logged, planned hours and the unplanned share worked out again.
     */
    public static JsonObject withUnplanned(JsonObject totals, double unplanned, double logged)
    {
        double untracked = totals.getDouble("untracked");

        double reviews = totals.getDouble("reviews");

        double visits = totals.getDouble("visitH");

        unplanned = Math.min(unplanned, Math.max(0, logged));

        return totals.copy()
                .put("unplanned", unplanned)
                .put("planned", Math.max(0, logged - unplanned - untracked - reviews - visits))
                .put("share", share(unplanned + untracked, logged));
    }

    private static LocalDate day(String value)
    {
        return value == null || value.isBlank() ? null : LocalDate.parse(value.length() > 10 ? value.substring(0, 10) : value);
    }

    private static String lower(String value)
    {
        return value == null ? "" : value.strip().toLowerCase(java.util.Locale.ROOT);
    }

    /**
     * The totals of several people's {@code work.effort} results for one period (the Effort team KPIs and
     * the period table); null or not applicable results are left out.
     *
     * @return {@code {logged, daysWorked, work, unplanned, share, planning, weekend, visitHours, items,
     *         doneItems, points, pending}}; {@code unplanned} counts unplanned and untracked hours
     */
    public static JsonObject teamTotals(List<JsonObject> efforts, JsonObject rules)
    {
        double logged = 0;

        double daysWorked = 0;

        double work = 0;

        double unplanned = 0;

        double weekend = 0;

        double visitHours = 0;

        int items = 0;

        int doneItems = 0;

        double points = 0;

        double pending = 0;

        for (JsonObject e : efforts)
        {
            if (e == null || e.getBoolean("notApplicable", false))
            {
                continue;
            }

            logged += Workload.orZero(Workload.number(e, "logged"));

            daysWorked += Workload.orZero(Workload.number(e, "daysWorked"));

            work += Workload.orZero(Workload.number(e, "work"));

            unplanned += Workload.orZero(Workload.number(e, "unplanned")) + Workload.orZero(Workload.number(e, "untracked"));

            weekend += Workload.orZero(Workload.number(e, "weekend"));

            visitHours += Workload.orZero(Workload.number(e, "visitH"));

            JsonArray list = e.getJsonArray("items", new JsonArray());

            items += list.size();

            for (Object o : list)
            {
                doneItems += ((JsonObject) o).getBoolean("isDone", false) ? 1 : 0;
            }

            points += Workload.orZero(Workload.number(e, "ptsConf"));

            pending += Workload.orZero(Workload.number(e, "ptsPend"));
        }

        int share = share(unplanned, logged);

        return new JsonObject()
                .put("logged", logged)
                .put("daysWorked", daysWorked)
                .put("work", work)
                .put("unplanned", unplanned)
                .put("share", share)
                .put("planning", planningSignal(share, rules))
                .put("weekend", weekend)
                .put("visitHours", visitHours)
                .put("items", items)
                .put("doneItems", doneItems)
                .put("points", points)
                .put("pending", pending);
    }

    /**
     * "Who gives unplanned work": requesters of every item except untracked work and reviews, with
     * their item count and hours, most hours first. Only work another person gave counts: an item the person added
     * to the sprint themself ({@value #SELF_ADDED}) or took over themself ({@value #SELF_PICKED}) is left out. One person is one row: names are matched
     * ignoring case, and a first name alone ("Asha · teammate", from older detections) joins the one full name
     * that starts with it; the row shows the full name.
     */
    public static JsonArray requesters(List<JsonObject> items)
    {
        Map<String, JsonObject> by = new LinkedHashMap<>();

        for (JsonObject item : items)
        {
            String kind = item.getString("kind");

            String requestedBy = item.getString("requestedBy");

            if (UNTRACKED.equals(kind) || REVIEWS.equals(kind) || selfGiven(requestedBy))
            {
                continue;
            }

            JsonObject row = by.computeIfAbsent(requesterName(requestedBy).toLowerCase(java.util.Locale.ROOT),
                    k -> new JsonObject().put("by", displayName(requesterName(requestedBy))
                            + requestedBy.substring(requestedBy.indexOf(" · ") < 0 ? requestedBy.length() : requestedBy.indexOf(" · ")))
                            .put("items", 0).put("hours", 0.0));

            row.put("items", row.getInteger("items") + 1)
                    .put("hours", row.getDouble("hours") + Workload.orZero(Workload.number(item, "hours")));
        }

        // a first name alone joins the single full name that starts with it
        for (String key : new ArrayList<>(by.keySet()))
        {
            if (key.contains(" "))
            {
                continue;
            }

            List<String> full = by.keySet().stream().filter(k -> k.startsWith(key + " ")).toList();

            if (full.size() == 1)
            {
                JsonObject from = by.remove(key);

                JsonObject into = by.get(full.get(0));

                into.put("items", into.getInteger("items") + from.getInteger("items"))
                        .put("hours", into.getDouble("hours") + from.getDouble("hours"));
            }
        }

        List<JsonObject> rows = new ArrayList<>(by.values());

        rows.sort(Comparator.comparingDouble((JsonObject r) -> r.getDouble("hours")).reversed());

        return new JsonArray(new ArrayList<>(rows));
    }

    /** Whether nobody else gave the work: {@value #SELF_ADDED}, {@value #SELF_PICKED}, or no requester at all. */
    public static boolean selfGiven(String requestedBy)
    {
        return requestedBy == null || requestedBy.isBlank() || SELF_ADDED.equals(requestedBy) || SELF_PICKED.equals(requestedBy);
    }

    /** The name part of a requester ("Asha Verma" of "Asha Verma · teammate"). */
    static String requesterName(String requestedBy)
    {
        int dot = requestedBy.indexOf(" · ");

        return (dot < 0 ? requestedBy : requestedBy.substring(0, dot)).strip();
    }

    /**
     * A Jira actor's name as shown: an all-lowercase name of an account not linked to a person ("ravi joshi")
     * gets capitals ("Ravi Joshi"); any other name is kept as written.
     */
    public static String displayName(String name)
    {
        String n = name.strip().replaceAll("\\s+", " ");

        if (!n.equals(n.toLowerCase(java.util.Locale.ROOT)))
        {
            return n;
        }

        StringBuilder out = new StringBuilder();

        for (String part : n.split(" "))
        {
            if (!out.isEmpty())
            {
                out.append(' ');
            }

            out.append(part.isEmpty() ? part : Character.toUpperCase(part.charAt(0)) + part.substring(1));
        }

        return out.toString();
    }

    /**
     * The planning guardrail: an unplanned share at or above {@code unplannedAlert} is a signal for the
     * manager, not a performance issue for the employee.
     */
    public static boolean planningSignal(int share, JsonObject rules)
    {
        return share >= rules.getInteger("unplannedAlert", 30);
    }

    // ------------------------------------------------------------------ detection

    /**
     * Added mid-sprint: the issue's Sprint field set to the sprint after it started.
     */
    public static JsonObject midSprint(JsonObject issue, String sprintName, LocalDate sprintStart, Instant setAt,
                                       String requestedBy, double hours)
    {
        LocalDate day = CalendarFormat.companyDate(setAt);

        return item(MIDSPRINT, issue.getString("key"), issue.getString("summary"), requestedBy,
                "Jira changelog: Sprint field set to " + sprintName + " on " + CalendarFormat.date(day) + " "
                        + CalendarFormat.time(setAt) + " (sprint started " + CalendarFormat.date(sprintStart) + ")",
                "Jira", day, hours, "Done".equals(issue.getString("status")));
    }

    /**
     * Took over: the assignee changed to this person in the middle of the sprint.
     */
    public static JsonObject takeover(JsonObject issue, String from, String to, Instant changedAt, String requestedBy,
                                      double hours)
    {
        LocalDate day = CalendarFormat.companyDate(changedAt);

        return item(TAKEOVER, issue.getString("key"), issue.getString("summary") + " (from " + from + ")", requestedBy,
                "Jira changelog: assignee " + from + " → " + to + " on " + CalendarFormat.date(day),
                "Jira", day, hours, "Done".equals(issue.getString("status")));
    }

    /**
     * Helped on another's issue: commits by this person on an issue assigned to someone else. Given by carries the
     * assignee's full name, so the requester ranking shows one row per person; the note keeps the first name.
     */
    public static JsonObject help(JsonObject issue, String helper, String assignee, int commits, LocalDate day, double hours)
    {
        return item(HELP, issue.getString("key"), issue.getString("summary"), assignee + " · teammate",
                "GitHub: " + commits + " commit" + (commits == 1 ? "" : "s") + " by " + helper + " on branch "
                        + issue.getString("key") + " (assignee " + assignee.strip().split("\\s+")[0] + ")",
                "GitHub", day, hours, true);
    }

    /**
     * Untracked useful work: a merged PR with no work item key.
     */
    public static JsonObject untracked(JsonObject pr, LocalDate merged, double hours)
    {
        String tool = pr.getString("tool") == null ? "GitHub" : pr.getString("tool");

        return item(UNTRACKED, "PR " + pr.getString("number"), pr.getString("title"), "Self-initiated",
                tool + " PR merged " + CalendarFormat.date(merged) + " with no Jira key in branch, title or commits",
                tool, merged, hours, true);
    }

    /**
     * Reviews for others: one item per period with the number of reviews on PRs others authored.
     */
    public static JsonObject reviews(int count, double medianTurnaroundHours, LocalDate day, double hours)
    {
        return item(REVIEWS, count + " PRs", "Code reviews on teammates’ PRs", "Team",
                "GitHub: " + count + " reviews on PRs authored by others, median turnaround "
                        + Math.round(medianTurnaroundHours) + " h",
                "GitHub", day, hours, true);
    }

    /**
     * Extra support ticket: a ticket taken beyond sprint work and resolved.
     */
    public static JsonObject support(JsonObject ticket)
    {
        String customer = ticket.getString("customer");

        String how = ticket.getString("howTaken") == null ? "Assigned" : ticket.getString("howTaken");

        Object csat = ticket.getValue("csat");

        return item(SUPPORT, ticket.getString("key"),
                ticket.getString("title") + (customer == null ? "" : " (" + customer + ")"),
                how.startsWith("Self-picked") ? "Self-picked from support queue" : how,
                "Support desk: " + how + (csat == null ? "" : " · CSAT " + csat + "/5"),
                "Support desk", LocalDate.parse(ticket.getString(ticket.getString("resolvedOn") == null ? "openedOn" : "resolvedOn")),
                Workload.orZero(Workload.number(ticket, "hours")), "Resolved".equals(ticket.getString("status")));
    }

    /**
     * Proactive fix: a bug this person picked from the pool (assigned it to themself from unassigned) and fixed.
     */
    public static JsonObject proactiveFix(JsonObject bug, double hours)
    {
        LocalDate resolved = bug.getString("resolvedOn") == null ? null : LocalDate.parse(bug.getString("resolvedOn"));

        return item(PROACTIVE_FIX, bug.getString("key"), bug.getString("title"),
                "Self-picked from the bug pool",
                "Jira: picked up from unassigned, resolved " + (resolved == null ? "—" : CalendarFormat.date(resolved)),
                "Jira", resolved == null ? LocalDate.parse(bug.getString("reportedOn")) : resolved, hours,
                "Resolved".equals(bug.getString("status")));
    }

    /**
     * Incident or hotfix: an incident issue this person worked on, with its linked fix.
     */
    public static JsonObject incident(JsonObject issue, String linkedPr, double hours)
    {
        LocalDate day = issue.getString("resolvedOn") == null ? LocalDate.parse(issue.getString("startedOn"))
                : LocalDate.parse(issue.getString("resolvedOn"));

        return item(INCIDENT, issue.getString("key"), issue.getString("summary"), "On-call · incident",
                "Incident " + issue.getString("key") + (linkedPr == null ? "" : " + PR " + linkedPr + " merged"),
                linkedPr == null ? "Jira" : "Jira + GitHub", day, hours, "Done".equals(issue.getString("status")));
    }

    /**
     * Risk Appetite candidate, signal {@code blocker} (change risk-appetite-rm-confirmation): the assignee moved their
     * issue to Blocked or Waiting, or added an "is blocked by" link, before its first End Time (Dev), or its due date
     * when it has none. {@code row} is {@code {key, summary, day, how (status|link), toValue, deadline, deadlineKind}}.
     */
    public static JsonObject riskBlocker(JsonObject row)
    {
        LocalDate day = LocalDate.parse(row.getString("day"));

        String what = "link".equals(row.getString("how"))
                ? "link “" + row.getString("toValue") + "” added"
                : "moved to " + row.getString("toValue");

        String note = "Jira changelog: " + what + " " + CalendarFormat.date(day) + ", before " + row.getString("deadlineKind")
                + " " + CalendarFormat.date(LocalDate.parse(row.getString("deadline")));

        return item(RISK, row.getString("key"), row.getString("summary"), "Self-initiated", note, "Jira", day, 0, true)
                .put("signal", SIGNAL_BLOCKER);
    }

    /**
     * Risk Appetite candidate, signal {@code poc}: a POC, spike or R&amp;D issue the person finished. {@code row} is
     * {@code {key, summary, issueType, resolvedOn, why (type|summary|label)}}.
     */
    public static JsonObject riskPoc(JsonObject row)
    {
        LocalDate day = LocalDate.parse(row.getString("resolvedOn"));

        String why = switch (String.valueOf(row.getString("why")))
        {
            case "type" -> row.getString("issueType") + " issue";
            case "label" -> "POC label";
            default -> "POC / R&D in the summary";
        };

        return item(RISK, row.getString("key"), row.getString("summary"), "Self-initiated",
                "Jira: " + why + ", resolved " + CalendarFormat.date(day), "Jira", day, 0, true)
                .put("signal", SIGNAL_POC);
    }

    /**
     * Risk Appetite candidate, signal {@code refactor}: a merged pull request with refactor or perf in its title.
     * {@code row} is {@code {number, title, tool, merged}}.
     */
    public static JsonObject riskRefactor(JsonObject row)
    {
        LocalDate merged = LocalDate.parse(row.getString("merged"));

        String tool = row.getString("tool") == null ? "TFS" : row.getString("tool");

        return item(RISK, "PR " + row.getString("number"), row.getString("title"), "Self-initiated",
                tool + " PR merged " + CalendarFormat.date(merged) + " with refactor / perf in the title", tool, merged, 0, true)
                .put("signal", SIGNAL_REFACTOR);
    }

    /**
     * The detection key of an item: {@code kind:ref:person}; a Risk Appetite candidate also names its signal
     * ({@code risk:poc:PLAT-1:<person>}), so one issue can be a POC and an early blocker at once.
     */
    public static String detectionKey(JsonObject item, String ref, Object person)
    {
        String kind = item.getString("kind");

        return RISK.equals(kind) ? kind + ":" + item.getString("signal") + ":" + ref + ":" + person
                : kind + ":" + ref + ":" + person;
    }

    private static JsonObject item(String kind, String ref, String title, String requestedBy, String note, String source,
                                   LocalDate day, double hours, boolean done)
    {
        return new JsonObject()
                .put("kind", kind)
                .put("ref", ref)
                .put("title", title)
                .put("requestedBy", requestedBy)
                .put("detectionNote", note)
                .put("evidenceSource", source)
                .put("occurredOn", day.toString())
                .put("hours", hours)
                .put("isDone", done)
                .put("valuesCredited", new JsonArray(new ArrayList<Object>(CREDITS.getOrDefault(kind, List.of()))))
                .put("state", "pending");
    }

    // ------------------------------------------------------------------ helpers

    /**
     * {@code cp}: [confirmed points within the cap, pending points that still fit, 1 when confirmed plus
     * pending went over the cap].
     */
    private static double[] capped(List<JsonObject> items, double cap, JsonObject rules, JsonObject visitPoints)
    {
        double confirmed = 0;

        double pending = 0;

        for (JsonObject item : items)
        {
            double points = points(item, rules, visitPoints);

            if ("confirmed".equals(item.getString("state")))
            {
                confirmed += points;
            }
            else if ("pending".equals(item.getString("state")))
            {
                pending += points;
            }
        }

        double kept = Math.min(confirmed, cap);

        return new double[] {kept, Math.max(0, Math.min(confirmed + pending, cap) - kept), confirmed + pending > cap ? 1 : 0};
    }

    /**
     * {@code parseInt(ref, 10) || 0}: the whole number at the start of {@code ref}.
     */
    private static int leadingInt(String ref)
    {
        if (ref == null)
        {
            return 0;
        }

        String text = ref.strip();

        int end = 0;

        if (end < text.length() && (text.charAt(end) == '-' || text.charAt(end) == '+'))
        {
            end++;
        }

        while (end < text.length() && Character.isDigit(text.charAt(end)))
        {
            end++;
        }

        try
        {
            return Integer.parseInt(text.substring(0, end));
        }
        catch (NumberFormatException e)
        {
            return 0;
        }
    }
}
