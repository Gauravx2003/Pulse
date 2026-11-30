package com.pulse.modules.connectors.jira;

import com.pulse.platform.ingest.IngestService;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.temporal.ChronoField;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Maps Jira Server REST v2 answers onto Pulse's ingest records (task 26.2, change
 * pulse-v2-live-connectors design.md decision 6). Pure functions over {@link JsonObject}: no I/O, no
 * model classes. {@link JiraConnector} calls them for every issue of a search page.
 *
 * <ul>
 *   <li>Issue key is the {@code external_id}; the assignee's username goes to
 *       {@code assignee_account_id} and the person is resolved at read time (V290).</li>
 *   <li>{@code statusCategory.key} maps onto the seed statuses; an in-progress status whose name says
 *       "review" maps to In Review.</li>
 *   <li>Estimates are seconds in Jira and hours in Pulse.</li>
 *   <li>The sprint field is parsed from Jira Server's string form or the object form.</li>
 *   <li>Changelog items, comments and creation become {@code issue_events}; authors go to
 *       {@code actor_account_id} (V292). As in the seed, a sprint change holds sprint keys and an
 *       assignee change holds the assignees, here their Jira usernames, resolved at read time (V294).</li>
 *   <li>Jira worklogs become {@code worklogs}, and the configured Dev and QA Start/End fields become
 *       {@code issue_work_intervals} when the issue has no time tracking (change jira-derived-hours).</li>
 *   <li>Jira sprints are keyed {@code J<id>}, apart from the seed's {@code S<n>} (25.4 review).</li>
 * </ul>
 */
final class JiraMapper
{
    /** Jira's date-time, e.g. {@code 2026-11-25T16:48:21.000+0530}. */
    static final DateTimeFormatter JIRA_TIME = new DateTimeFormatterBuilder()
            .appendPattern("yyyy-MM-dd'T'HH:mm:ss")
            .optionalStart().appendFraction(ChronoField.NANO_OF_SECOND, 0, 9, true).optionalEnd()
            .appendOffset("+HHMM", "Z")
            .toFormatter(Locale.ROOT);

    /** Pulse's zone: a worklog's day is its start date here. */
    static final ZoneId IST = ZoneId.of("Asia/Kolkata");

    /** JQL's date-time, minute precision, in the offset of the cursor. */
    static final DateTimeFormatter JQL_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.ROOT);

    private static final Pattern SPRINT_STRING = Pattern.compile("^[\\w.$]+@\\w+\\[(.*)]$", Pattern.DOTALL);

    private static final Pattern SPRINT_PAIR = Pattern.compile("(\\w+)=(.*?)(?=,\\w+=|$)", Pattern.DOTALL);

    private static final Map<String, String> CATEGORY = Map.of(
            "new", "To Do",
            "indeterminate", "In Progress",
            "done", "Done");

    private static final double SECONDS_PER_HOUR = 3600.0;

    private static final int SUMMARY_MAX = 200;

    private JiraMapper()
    {
    }

    // ------------------------------------------------------------------ time

    /** A Jira date-time as an ISO-8601 offset date-time, or null. */
    static OffsetDateTime time(String jira)
    {
        if (jira == null || jira.isBlank())
        {
            return null;
        }

        try
        {
            return OffsetDateTime.parse(jira, JIRA_TIME);
        }
        catch (RuntimeException e)
        {
            return OffsetDateTime.parse(jira);
        }
    }

    /** The ISO-8601 form stored as cursor and in timestamp columns. */
    static String iso(String jira)
    {
        OffsetDateTime t = time(jira);

        return t == null ? null : t.toString();
    }

    /** The JQL bound of an incremental run: the cursor minus one minute, minute precision. */
    static String jqlSince(String cursor)
    {
        return OffsetDateTime.parse(cursor).minusMinutes(1).format(JQL_TIME);
    }

    // ------------------------------------------------------------------ issues

    /** The seed status of a Jira status: category first, "review" names as In Review. */
    static String status(JsonObject status)
    {
        if (status == null)
        {
            return "To Do";
        }

        String category = status.getJsonObject("statusCategory", new JsonObject()).getString("key", "new");

        String mapped = CATEGORY.getOrDefault(category, "In Progress");

        String name = status.getString("name", "");

        if ("In Progress".equals(mapped) && name.toLowerCase(Locale.ROOT).contains("review"))
        {
            return "In Review";
        }

        return mapped;
    }

    /** Jira's own status name, trimmed ("In QA"), shown beside the Pulse status; null when it has none. */
    static String statusName(JsonObject status)
    {
        String name = status == null ? null : status.getString("name");

        return name == null || name.isBlank() ? null : name.strip();
    }

    /** The Waiting statuses when the connection sets none. */
    static final List<String> DEFAULT_WAITING_STATUSES = List.of("In QA", "Waiting", "Blocked");

    /**
     * True when the Jira status name is one of the configured Waiting statuses ({@code waitingStatuses},
     * else {@link #DEFAULT_WAITING_STATUSES}), ignoring case and surrounding spaces: the next step is someone
     * else's, so the issue is never flagged Stale or Not started and has no Dev deadline ({@link #dueOn}).
     */
    static boolean waiting(JsonObject status, JsonObject config)
    {
        String name = status == null ? null : status.getString("name");

        if (name == null || name.isBlank())
        {
            return false;
        }

        JsonArray configured = config.getValue("waitingStatuses") instanceof JsonArray a ? a : null;

        List<?> statuses = configured == null || configured.isEmpty() ? DEFAULT_WAITING_STATUSES : configured.getList();

        return statuses.stream().anyMatch(s -> s instanceof String text && text.strip().equalsIgnoreCase(name.strip()));
    }

    /** Seconds to hours, two decimals; null stays null. */
    static Double hours(Object seconds)
    {
        if (!(seconds instanceof Number n))
        {
            return null;
        }

        return Math.round(n.doubleValue() / SECONDS_PER_HOUR * 100.0) / 100.0;
    }

    /** The configured story points field as a number, or null when absent, empty or not numeric. */
    static Double storyPoints(JsonObject fields, String fieldId)
    {
        if (fieldId == null || fieldId.isBlank())
        {
            return null;
        }

        Object value = fields.getValue(fieldId);

        return value instanceof Number n ? n.doubleValue() : null;
    }

    /**
     * The {@code issues} record of one search hit. {@code sprint} is the sprint row it belongs to (see
     * {@link #sprints}), or null. {@code config} gives the story points field and the deadline fields.
     */
    static JsonObject issue(JsonObject hit, String baseUrl, JsonObject config, JsonObject sprint, int sprintCount)
    {
        JsonObject fields = hit.getJsonObject("fields", new JsonObject());

        String key = hit.getString("key");

        String status = status(fields.getJsonObject("status"));

        boolean waiting = !"Done".equals(status) && waiting(fields.getJsonObject("status"), config);

        JsonObject assignee = fields.getJsonObject("assignee");

        OffsetDateTime resolvedAt = resolvedTime(hit);

        String resolved = resolvedAt == null ? null : resolvedAt.toLocalDate().toString();

        String started = "To Do".equals(status) ? null : firstStatusChange(hit);

        if (started != null && resolved != null && started.compareTo(resolved) > 0)
        {
            started = resolved;
        }

        Double spent = hours(fields.getValue("timespent"));

        return new JsonObject()
                .put("external_id", key)
                .put("key", key)
                .put("summary", fields.getString("summary", key))
                .put("issue_type", fields.getJsonObject("issuetype", new JsonObject()).getString("name", "Story"))
                .put("status", status)
                .put("status_name", statusName(fields.getJsonObject("status")))
                .put("waiting", waiting)
                .put("assignee_id", null)
                .put("assignee_account_id", assignee == null ? null : assignee.getString("name"))
                .put("sprint_id", sprint == null ? null : ref("sprints", sprint.getString("external_id")))
                .put("story_points", storyPoints(fields, config.getString("storyPointsField")))
                .put("estimate_hours", hours(fields.getValue("timeoriginalestimate")))
                .put("spent_hours", spent == null ? 0.0 : spent)
                .put("remaining_hours", hours(fields.getValue("timeestimate")))
                .put("due_on", dueOn(fields, config, waiting))
                .put("started_on", started)
                .put("resolved_on", resolved)
                .put("carried_over", sprintCount > 1)
                .put("reopened", false)
                .put("was_stale", false)
                .put("html_url", baseUrl + "/browse/" + key)
                .put("description", fields.getValue("description") instanceof String text ? text : null);
    }

    /**
     * The issue's deadline (change jira-open-issue-flags decision 1), the first that is set of: Jira's Due
     * date; the configured Target end field; the planned End of the phase the issue is in, which is End Time
     * (QA) once Start Time (QA) is set (with both QA ids configured), else End Time (Dev). A datetime is read
     * as its date in Asia/Kolkata. With no field id configured, this is Jira's Due date as before.
     *
     * <p>A {@code waiting} issue (In QA, Waiting, Blocked) has left the Dev phase, so End Time (Dev) is never
     * its deadline: it takes End Time (QA) when set, else none, and is not flagged Overdue against a Dev
     * end that passed when it was handed on. In Review is not waiting: review is part of Dev delivery.
     */
    static String dueOn(JsonObject fields, JsonObject config, boolean waiting)
    {
        String due = fieldDate(fields, "duedate");

        if (due != null)
        {
            return due;
        }

        String target = fieldDate(fields, configured(config, "targetEndField"));

        if (target != null)
        {
            return target;
        }

        String qaStart = configured(config, "qaStartField");

        String qaEnd = configured(config, "qaEndField");

        if (waiting)
        {
            return fieldDate(fields, qaEnd);
        }

        if (qaStart != null && qaEnd != null && fieldTime(fields, qaStart) != null)
        {
            return fieldDate(fields, qaEnd);
        }

        return fieldDate(fields, configured(config, "devEndField"));
    }

    /** A configured field id, stripped, or null when empty. */
    private static String configured(JsonObject config, String name)
    {
        String id = config.getString(name);

        return id == null || id.isBlank() ? null : id.strip();
    }

    /**
     * A date or datetime field's calendar date: a date as is, a datetime as its date in Asia/Kolkata; null
     * when the id is null, or the value is empty or neither.
     */
    static String fieldDate(JsonObject fields, String fieldId)
    {
        if (fieldId == null || !(fields.getValue(fieldId) instanceof String text) || text.isBlank())
        {
            return null;
        }

        try
        {
            if (text.length() == 10)
            {
                return LocalDate.parse(text).toString();
            }

            return time(text).atZoneSameInstant(IST).toLocalDate().toString();
        }
        catch (RuntimeException e)
        {
            return null;
        }
    }

    /**
     * When the issue was resolved: Jira's {@code resolutiondate}; else, for an issue in a done-category status
     * whose workflow leaves the Resolution empty (this Jira since July 2026), the time of the last status
     * change into its current status, else of its last status change; null while it is not done.
     */
    static OffsetDateTime resolvedTime(JsonObject hit)
    {
        JsonObject fields = hit.getJsonObject("fields", new JsonObject());

        OffsetDateTime resolution = time(fields.getString("resolutiondate"));

        if (resolution != null || !"Done".equals(status(fields.getJsonObject("status"))))
        {
            return resolution;
        }

        String current = statusName(fields.getJsonObject("status"));

        OffsetDateTime intoCurrent = null;

        OffsetDateTime last = null;

        for (Object h : histories(hit))
        {
            JsonObject history = (JsonObject) h;

            OffsetDateTime at;

            try
            {
                at = time(history.getString("created"));
            }
            catch (RuntimeException e)
            {
                continue;
            }

            if (at == null)
            {
                continue;
            }

            for (Object i : history.getJsonArray("items", new JsonArray()))
            {
                JsonObject item = (JsonObject) i;

                if (!"status".equalsIgnoreCase(item.getString("field")))
                {
                    continue;
                }

                if (last == null || at.isAfter(last))
                {
                    last = at;
                }

                String to = item.getString("toString");

                if (current != null && to != null && current.equalsIgnoreCase(to.strip())
                        && (intoCurrent == null || at.isAfter(intoCurrent)))
                {
                    intoCurrent = at;
                }
            }
        }

        return intoCurrent != null ? intoCurrent : last;
    }

    /** The date of the first status change in the changelog, or null. */
    private static String firstStatusChange(JsonObject hit)
    {
        String first = null;

        for (Object h : histories(hit))
        {
            JsonObject history = (JsonObject) h;

            for (Object i : history.getJsonArray("items", new JsonArray()))
            {
                if ("status".equalsIgnoreCase(((JsonObject) i).getString("field")))
                {
                    String day = date(history.getString("created"));

                    if (day != null && (first == null || day.compareTo(first) < 0))
                    {
                        first = day;
                    }
                }
            }
        }

        return first;
    }

    private static JsonArray histories(JsonObject hit)
    {
        return hit.getJsonObject("changelog", new JsonObject()).getJsonArray("histories", new JsonArray());
    }

    /** The calendar date of a Jira date or date-time in its own offset, or null. */
    static String date(String jira)
    {
        if (jira == null || jira.isBlank())
        {
            return null;
        }

        if (jira.length() == 10)
        {
            return jira;
        }

        return time(jira).toLocalDate().toString();
    }

    // ------------------------------------------------------------------ sprints

    /**
     * The sprints of an issue's sprint field, in Jira's order (oldest first), each as
     * {@code {id, name, state, startDate, endDate}}; both the string and the object forms are read.
     */
    static JsonArray sprints(JsonObject fields, String sprintField)
    {
        JsonArray out = new JsonArray();

        if (sprintField == null || !(fields.getValue(sprintField) instanceof JsonArray values))
        {
            return out;
        }

        for (Object value : values)
        {
            JsonObject sprint = value instanceof JsonObject o ? o : value instanceof String s ? parseSprint(s) : null;

            if (sprint != null && sprint.getValue("id") != null)
            {
                out.add(new JsonObject()
                        .put("id", String.valueOf(sprint.getValue("id")))
                        .put("name", sprint.getString("name"))
                        .put("state", sprint.getString("state"))
                        .put("startDate", blank(sprint.getString("startDate")))
                        .put("endDate", blank(sprint.getString("endDate"))));
            }
        }

        return out;
    }

    /** Jira Server's {@code ...Sprint@1a2b[id=147,name=...,state=ACTIVE,startDate=...,...]}. */
    static JsonObject parseSprint(String text)
    {
        Matcher outer = SPRINT_STRING.matcher(text.strip());

        if (!outer.matches())
        {
            return null;
        }

        JsonObject sprint = new JsonObject();

        Matcher pair = SPRINT_PAIR.matcher(outer.group(1));

        while (pair.find())
        {
            String value = pair.group(2);

            sprint.put(pair.group(1), "<null>".equals(value) ? null : value);
        }

        return sprint;
    }

    private static String blank(String value)
    {
        return value == null || value.isBlank() || "<null>".equals(value) ? null : value;
    }

    /** The Pulse key of a Jira sprint id: {@code J147}, never equal to a seeded {@code S<n>} key. */
    static String sprintKey(String id)
    {
        return "J" + id;
    }

    /**
     * The key of the last sprint in a changelog value ({@code "146,147"} is the issue's sprint list after
     * the change), or null when the issue left every sprint.
     */
    static String lastSprintKey(String ids)
    {
        if (ids == null || ids.isBlank())
        {
            return null;
        }

        String[] all = ids.split(",");

        String last = all[all.length - 1].strip();

        return last.isEmpty() ? null : sprintKey(last);
    }

    /**
     * The {@code sprints} record of a parsed sprint, or null when it has no dates yet (a future sprint):
     * the table needs a start and an end. {@code ends_on} is the Sunday on or after the last working day,
     * as for seeded sprints. The key is {@link #sprintKey}; the number is the Jira id, the fallback label.
     * {@code name} is the sprint's Jira name, trimmed, or null when Jira has none (change jira-sprint-names):
     * the upsert by external id renames the row in place when the sprint is renamed in Jira.
     */
    static JsonObject sprintRecord(JsonObject sprint)
    {
        String start = date(sprint.getString("startDate"));

        String end = date(sprint.getString("endDate"));

        if (start == null || end == null || end.compareTo(start) < 0)
        {
            return null;
        }

        String id = sprint.getString("id");

        LocalDate workEnd = LocalDate.parse(end);

        return new JsonObject()
                .put("external_id", id)
                .put("key", sprintKey(id))
                .put("number", Integer.parseInt(id))
                .put("name", sprintName(sprint.getString("name")))
                .put("starts_on", start)
                .put("work_ends_on", end)
                .put("ends_on", workEnd.with(TemporalAdjusters.nextOrSame(DayOfWeek.SUNDAY)).toString());
    }

    /** A Jira sprint name, trimmed; null when empty. */
    static String sprintName(String name)
    {
        if (name == null)
        {
            return null;
        }

        String trimmed = name.strip();

        return trimmed.isEmpty() ? null : trimmed;
    }

    // ------------------------------------------------------------------ events

    /**
     * The {@code issue_events} records of one search hit: creation, every changelog item, every comment
     * and, with the bot switch off, Jira's {@code updated} as an activity of the assignee.
     */
    static JsonArray events(JsonObject hit, boolean ignoreBotEdits)
    {
        return events(hit, ignoreBotEdits, new JsonObject());
    }

    /**
     * {@link #events(JsonObject, boolean)} with each custom-field changelog item's id looked up by name in
     * {@code fieldIds} ({@link #customFieldIds}) as {@code field_id}; system items and unknown names get null.
     */
    static JsonArray events(JsonObject hit, boolean ignoreBotEdits, JsonObject fieldIds)
    {
        JsonObject fields = hit.getJsonObject("fields", new JsonObject());

        String key = hit.getString("key");

        JsonArray out = new JsonArray();

        String created = iso(fields.getString("created"));

        if (created != null)
        {
            JsonObject creator = fields.getJsonObject("creator", fields.getJsonObject("reporter"));

            out.add(event(key, "created", created, "created", creator, "Created"));
        }

        for (Object h : histories(hit))
        {
            JsonObject history = (JsonObject) h;

            String at = iso(history.getString("created"));

            JsonArray items = history.getJsonArray("items", new JsonArray());

            for (int i = 0; i < items.size(); i++)
            {
                JsonObject item = items.getJsonObject(i);

                String field = item.getString("field", "");

                String kind = kind(field);

                out.add(event(key, "h" + history.getString("id") + "." + i, at, kind, history.getJsonObject("author"),
                        summary(kind, field, item.getString("toString")))
                        .put("field", field)
                        .put("field_id", fieldId(item, fieldIds))
                        .put("from_value", changeValue(kind, item, "from"))
                        .put("to_value", changeValue(kind, item, "to")));
            }
        }

        JsonArray comments = fields.getJsonObject("comment", new JsonObject()).getJsonArray("comments", new JsonArray());

        for (Object c : comments)
        {
            JsonObject comment = (JsonObject) c;

            out.add(event(key, "c" + comment.getString("id"), iso(comment.getString("created")), "comment",
                    comment.getJsonObject("author"), "Comment")
                    .put("to_value", comment.getString("body")));
        }

        JsonObject assignee = fields.getJsonObject("assignee");

        String updated = iso(fields.getString("updated"));

        if (!ignoreBotEdits && assignee != null && updated != null)
        {
            out.add(event(key, "updated", updated, "transition", assignee, "Updated in Jira").put("field", "updated"));
        }

        return out;
    }

    /**
     * The stored value of one side ({@code from} or {@code to}) of a changelog item, as the seed stores it
     * (25.4 review): a sprint change holds the key of the issue's last sprint ({@code J147}), an assignee
     * change the Jira username, which {@code issue_events_with_actor} (V294) resolves to the linked
     * person; any other field keeps Jira's display text. The display text stays in the summary.
     */
    static String changeValue(String kind, JsonObject item, String side)
    {
        return switch (kind)
        {
            case "sprint_change" -> lastSprintKey(item.getString(side));
            case "assignee_change" -> item.getString(side);
            default -> item.getString(side + "String");
        };
    }

    /**
     * Custom field ids by display name from the field catalogue ({@code /rest/api/2/field}): only custom fields
     * (flag {@code custom}, or an id starting {@code customfield_}), and a name two custom fields share is left
     * out, since a changelog item names its field only by that name.
     */
    static JsonObject customFieldIds(JsonArray catalogue)
    {
        JsonObject out = new JsonObject();

        Set<String> shared = new HashSet<>();

        for (Object o : catalogue)
        {
            if (!(o instanceof JsonObject field))
            {
                continue;
            }

            String id = field.getString("id");

            String name = field.getString("name");

            boolean custom = Boolean.TRUE.equals(field.getBoolean("custom")) || (id != null && id.startsWith("customfield_"));

            if (!custom || id == null || name == null || name.isBlank())
            {
                continue;
            }

            if (out.containsKey(name))
            {
                shared.add(name);
            }

            out.put(name, id);
        }

        shared.forEach(out::remove);

        return out;
    }

    /** The field id of a changelog item: a custom item's id by name in {@code fieldIds}, else null. */
    static String fieldId(JsonObject item, JsonObject fieldIds)
    {
        if (!"custom".equals(item.getString("fieldtype")) || fieldIds == null)
        {
            return null;
        }

        return fieldIds.getString(item.getString("field", ""));
    }

    /** The event kind of a changelog field. */
    static String kind(String field)
    {
        return switch (field.toLowerCase(Locale.ROOT))
        {
            case "status" -> "transition";
            case "assignee" -> "assignee_change";
            case "sprint" -> "sprint_change";
            case "worklogid", "timespent" -> "worklog";
            default -> "field_change";
        };
    }

    private static String summary(String kind, String field, String to)
    {
        String text = switch (kind)
        {
            case "transition" -> "Status → " + (to == null ? "" : to);
            case "assignee_change" -> to == null ? "Unassigned" : "Assigned to " + to;
            case "sprint_change" -> to == null || to.isBlank() ? "Removed from sprint" : "Sprint → " + to;
            case "worklog" -> "Worklog";
            default -> "Field “" + field + "” edited";
        };

        return text.length() > SUMMARY_MAX ? text.substring(0, SUMMARY_MAX) : text;
    }

    private static JsonObject event(String key, String id, String at, String kind, JsonObject author, String summary)
    {
        return new JsonObject()
                .put("external_id", key + "|" + id)
                .put("issue_id", ref("issues", key))
                .put("occurred_at", at)
                .put("kind", kind)
                .put("actor_id", null)
                .put("actor_account_id", author == null ? null : author.getString("name"))
                .put("actor_name", author == null ? "Jira" : author.getString("displayName", author.getString("name", "Jira")))
                .put("is_bot", false)
                .put("summary", summary);
    }

    // ------------------------------------------------------------------ worklogs and work intervals

    /** The worklogs the search embeds in an issue (at most 20; {@link #truncatedWorklogs} tells when more exist). */
    static JsonArray embeddedWorklogs(JsonObject fields)
    {
        return fields.getJsonObject("worklog", new JsonObject()).getJsonArray("worklogs", new JsonArray());
    }

    /** Jira time tracking is present: an embedded worklog, or time spent above zero (jira-derived-hours decision 2). */
    static boolean hasTimeTracking(JsonObject fields)
    {
        return !embeddedWorklogs(fields).isEmpty() || fields.getValue("timespent") instanceof Number n && n.doubleValue() > 0;
    }

    /** The issue has more worklogs than the search embedded. */
    static boolean truncatedWorklogs(JsonObject fields)
    {
        JsonObject worklog = fields.getJsonObject("worklog", new JsonObject());

        return worklog.getInteger("total", 0) > embeddedWorklogs(fields).size();
    }

    /**
     * The {@code worklogs} records of one search hit: one per embedded worklog, on its {@code started} date
     * in Asia/Kolkata, credited to the author's Jira username ({@code account_id}, resolved at read time).
     */
    static JsonArray worklogs(JsonObject hit)
    {
        JsonArray out = new JsonArray();

        String key = hit.getString("key");

        for (Object item : embeddedWorklogs(hit.getJsonObject("fields", new JsonObject())))
        {
            JsonObject worklog = (JsonObject) item;

            OffsetDateTime started = time(worklog.getString("started"));

            Object seconds = worklog.getValue("timeSpentSeconds");

            if (worklog.getString("id") == null || started == null || !(seconds instanceof Number))
            {
                continue;
            }

            JsonObject author = worklog.getJsonObject("author");

            out.add(new JsonObject()
                    .put("external_id", worklog.getString("id"))
                    .put("issue_id", ref("issues", key))
                    .put("person_id", null)
                    .put("account_id", author == null ? null : author.getString("name"))
                    .put("work_date", started.atZoneSameInstant(IST).toLocalDate().toString())
                    .put("hours", hours(seconds))
                    .put("logged_at", started.toString()));
        }

        return out;
    }

    /**
     * The {@code issue_work_intervals} records of one search hit, one per configured pair ({@code <key>|dev},
     * {@code <key>|qa}; a pair with an empty field id is off). An issue with Jira time tracking, or with the
     * start cleared, gets its row with {@code starts_at} null, so an earlier interval stops counting.
     * The end is the earlier of the End field and {@code resolutiondate}, either one when only it is set, else
     * open (jira-derived-hours decisions 1 to 4; jira-open-issue-flags decision 2: a resolution before the
     * planned End ends the interval).
     */
    static JsonArray intervals(JsonObject hit, JsonObject config)
    {
        JsonArray out = new JsonArray();

        JsonObject fields = hit.getJsonObject("fields", new JsonObject());

        String key = hit.getString("key");

        boolean tracked = hasTimeTracking(fields);

        for (String[] pair : new String[][] {{"dev", "devStartField", "devEndField"}, {"qa", "qaStartField", "qaEndField"}})
        {
            String startField = config.getString(pair[1]);

            String endField = config.getString(pair[2]);

            if (startField == null || startField.isBlank() || endField == null || endField.isBlank())
            {
                continue;
            }

            JsonObject record = new JsonObject()
                    .put("external_id", key + "|" + pair[0])
                    .put("issue_id", ref("issues", key))
                    .put("kind", pair[0])
                    .put("starts_at", null)
                    .put("ends_at", null)
                    .put("end_source", null)
                    .put("account_id", null)
                    .put("deadline_at", null);

            // the End field as set, the deadline for On-time delivery, even when ends_at is the resolution
            OffsetDateTime deadline = fieldTime(fields, endField.strip());

            if (deadline != null)
            {
                record.put("deadline_at", deadline.toString());
            }

            OffsetDateTime start = tracked ? null : fieldTime(fields, startField.strip());

            if (start != null)
            {
                OffsetDateTime end = fieldTime(fields, endField.strip());

                OffsetDateTime resolved = resolvedTime(hit);

                boolean resolvedFirst = resolved != null && (end == null || resolved.isBefore(end));

                String endSource = resolvedFirst ? "resolution" : end != null ? "field" : "open";

                OffsetDateTime ends = resolvedFirst ? resolved : end;

                record.put("starts_at", start.toString())
                        .put("ends_at", ends == null ? null : ends.toString())
                        .put("end_source", endSource)
                        .put("account_id", creditedAccount(hit, start));
            }

            out.add(record);
        }

        return out;
    }

    /** A datetime custom field's value, or null when empty or not a datetime. */
    private static OffsetDateTime fieldTime(JsonObject fields, String fieldId)
    {
        try
        {
            return fields.getValue(fieldId) instanceof String text ? time(text) : null;
        }
        catch (RuntimeException e)
        {
            return null;
        }
    }

    /**
     * Who an interval starting at {@code start} is credited to (decision 3): the issue's assignee at that
     * moment from the assignee changelog; if nobody was assigned then, the author of the change that last set
     * the start value; failing both, the current assignee.
     */
    static String creditedAccount(JsonObject hit, OffsetDateTime start)
    {
        JsonObject fields = hit.getJsonObject("fields", new JsonObject());

        JsonObject current = fields.getJsonObject("assignee");

        String currentName = current == null ? null : current.getString("name");

        List<JsonObject> changes = new ArrayList<>();

        JsonObject setter = null;

        OffsetDateTime setAt = null;

        for (Object h : histories(hit))
        {
            JsonObject history = (JsonObject) h;

            OffsetDateTime at = time(history.getString("created"));

            for (Object i : history.getJsonArray("items", new JsonArray()))
            {
                JsonObject item = (JsonObject) i;

                if ("assignee".equalsIgnoreCase(item.getString("field")))
                {
                    changes.add(new JsonObject().put("at", at.toString()).put("from", item.getString("from"))
                            .put("to", item.getString("to")));
                }
                else if ("custom".equals(item.getString("fieldtype")) && start.isEqual(orNull(item.getString("to")))
                        && (setAt == null || !at.isBefore(setAt)))
                {
                    setter = history.getJsonObject("author");
                    setAt = at;
                }
            }
        }

        String assigned = currentName;

        if (!changes.isEmpty())
        {
            changes.sort(Comparator.comparing(c -> OffsetDateTime.parse(c.getString("at"))));

            assigned = changes.get(0).getString("from");

            for (JsonObject change : changes)
            {
                if (!OffsetDateTime.parse(change.getString("at")).isAfter(start))
                {
                    assigned = change.getString("to");
                }
            }
        }

        if (assigned != null)
        {
            return assigned;
        }

        if (setter != null && setter.getString("name") != null)
        {
            return setter.getString("name");
        }

        return currentName;
    }

    /** A changelog value as a datetime, or a time that equals nothing when it is not one. */
    private static OffsetDateTime orNull(String value)
    {
        try
        {
            OffsetDateTime t = value == null ? null : time(value);

            return t == null ? OffsetDateTime.MIN : t;
        }
        catch (RuntimeException e)
        {
            return OffsetDateTime.MIN;
        }
    }

    // ------------------------------------------------------------------ accounts

    /** The {@code resolve} input of a Jira user, or null: the username is the account id. */
    static JsonObject account(JsonObject user)
    {
        if (user == null || user.getString("name") == null)
        {
            return null;
        }

        return new JsonObject()
                .put("accountId", user.getString("name"))
                .put("login", user.getString("name"))
                .put("displayName", user.getString("displayName"))
                .put("email", user.getString("emailAddress"));
    }

    /**
     * The page's issues with each assignee changelog item's {@code from} and {@code to} read as usernames.
     * Jira Server's changelog names a reassigned user by their user key ({@code JIRAUSER10113}), while
     * assignees, authors and accounts use the username ({@code name}); every user object carries both. The
     * keys of the page's users are added to {@code known} ({@link #rememberUserKeys}), which one sync keeps
     * across its pages and fills with Jira's own answer for the keys no user object has shown yet
     * ({@link #unresolvedUserKeys}); a key still missing stays as it is. Issues without such a key are
     * returned as they are.
     */
    static JsonArray withUserNames(JsonArray issues, Map<String, String> known)
    {
        rememberUserKeys(issues, known);

        JsonArray out = new JsonArray();

        for (Object item : issues)
        {
            JsonObject hit = (JsonObject) item;

            boolean keyed = false;

            for (Object h : histories(hit))
            {
                for (Object i : ((JsonObject) h).getJsonArray("items", new JsonArray()))
                {
                    JsonObject change = (JsonObject) i;

                    keyed |= "assignee".equalsIgnoreCase(change.getString("field"))
                            && (known.containsKey(change.getString("from", "")) || known.containsKey(change.getString("to", "")));
                }
            }

            if (!keyed)
            {
                out.add(hit);

                continue;
            }

            JsonObject copy = hit.copy();

            for (Object h : histories(copy))
            {
                for (Object i : ((JsonObject) h).getJsonArray("items", new JsonArray()))
                {
                    JsonObject change = (JsonObject) i;

                    if ("assignee".equalsIgnoreCase(change.getString("field")))
                    {
                        for (String side : List.of("from", "to"))
                        {
                            String value = change.getString(side);

                            if (value != null && known.containsKey(value))
                            {
                                change.put(side, known.get(value));
                            }
                        }
                    }
                }
            }

            out.add(copy);
        }

        return out;
    }

    /** Adds {@code key -> username} of every user object of the page's issues whose key is not its username. */
    static void rememberUserKeys(JsonArray issues, Map<String, String> known)
    {
        for (Object item : issues)
        {
            for (JsonObject user : userObjects((JsonObject) item))
            {
                String key = user == null ? null : user.getString("key");

                String name = user == null ? null : user.getString("name");

                if (key != null && name != null && !key.equals(name))
                {
                    known.put(key, name);
                }
            }
        }
    }

    /**
     * The assignee changelog values of the page's issues that are neither a key in {@code known} nor the
     * username of a user object on the page: user keys of people the sync has not seen yet (a past assignee
     * whose own issues come on a later page, or who has none), to ask Jira for by key. Call after
     * {@link #rememberUserKeys}.
     */
    static Set<String> unresolvedUserKeys(JsonArray issues, Map<String, String> known)
    {
        Set<String> names = new HashSet<>(known.values());

        for (Object item : issues)
        {
            for (JsonObject user : userObjects((JsonObject) item))
            {
                if (user != null && user.getString("name") != null)
                {
                    names.add(user.getString("name"));
                }
            }
        }

        Set<String> out = new LinkedHashSet<>();

        for (Object item : issues)
        {
            for (Object h : histories((JsonObject) item))
            {
                for (Object i : ((JsonObject) h).getJsonArray("items", new JsonArray()))
                {
                    JsonObject change = (JsonObject) i;

                    if ("assignee".equalsIgnoreCase(change.getString("field")))
                    {
                        for (String side : List.of("from", "to"))
                        {
                            String value = change.getString(side);

                            if (value != null && !value.isBlank() && !known.containsKey(value) && !names.contains(value))
                            {
                                out.add(value);
                            }
                        }
                    }
                }
            }
        }

        return out;
    }

    /** The user objects of an issue: assignee, reporter, creator, changelog, comment and worklog authors (nulls kept). */
    private static List<JsonObject> userObjects(JsonObject hit)
    {
        JsonObject fields = hit.getJsonObject("fields", new JsonObject());

        List<JsonObject> found = new ArrayList<>();

        found.add(fields.getJsonObject("assignee"));
        found.add(fields.getJsonObject("reporter"));
        found.add(fields.getJsonObject("creator"));

        histories(hit).forEach(h -> found.add(((JsonObject) h).getJsonObject("author")));

        fields.getJsonObject("comment", new JsonObject()).getJsonArray("comments", new JsonArray())
                .forEach(c -> found.add(((JsonObject) c).getJsonObject("author")));

        embeddedWorklogs(fields).forEach(w -> found.add(((JsonObject) w).getJsonObject("author")));

        return found;
    }

    /**
     * Every user an issue mentions that Pulse matches to a person: assignee, changelog, comment and worklog
     * authors, and the assignees of the assignee changelog (usernames only), whom intervals may credit.
     */
    static JsonArray users(JsonObject hit)
    {
        JsonObject fields = hit.getJsonObject("fields", new JsonObject());

        JsonArray out = new JsonArray();

        out.add(fields.getJsonObject("assignee"));

        for (Object h : histories(hit))
        {
            JsonObject history = (JsonObject) h;

            out.add(history.getJsonObject("author"));

            for (Object i : history.getJsonArray("items", new JsonArray()))
            {
                JsonObject item = (JsonObject) i;

                if ("assignee".equalsIgnoreCase(item.getString("field")))
                {
                    for (String side : List.of("from", "to"))
                    {
                        if (item.getString(side) != null)
                        {
                            out.add(new JsonObject().put("name", item.getString(side))
                                    .put("displayName", item.getString(side + "String")));
                        }
                    }
                }
            }
        }

        fields.getJsonObject("comment", new JsonObject()).getJsonArray("comments", new JsonArray())
                .forEach(c -> out.add(((JsonObject) c).getJsonObject("author")));

        embeddedWorklogs(fields).forEach(w -> out.add(((JsonObject) w).getJsonObject("author")));

        return out;
    }

    static JsonObject ref(String entity, String externalId)
    {
        return new JsonObject().put(IngestService.REF, entity).put("external_id", externalId);
    }
}
