package com.pulse.modules.connectors.jira;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.Test;

import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * Task 25.4 (Track 2's review of the Jira mapping, change pulse-v2-live-connectors): the changelog values
 * the Effort detection reads are stored as the seed stores them. A sprint change holds the key of the
 * issue's last sprint, and Jira sprints are keyed {@code J<id>}, never equal to a seeded {@code S<n>}. An
 * assignee change holds the Jira usernames, which V294 resolves to people. Any other field keeps Jira's
 * display text.
 */
class JiraMapperReviewTest
{

    @Test
    void sprintKeysAreApartFromTheSeed()
    {
        assertEquals("J43", JiraMapper.sprintKey("43"));

        JsonObject record = JiraMapper.sprintRecord(new JsonObject().put("id", "43").put("startDate", "2026-11-23T10:00:00.000+0530")
                .put("endDate", "2026-12-04T19:00:00.000+0530"));

        assertEquals("J43", record.getString("key"));
        assertEquals(43, record.getInteger("number"), "the screens show the Jira number");
    }

    @Test
    void aFutureSprintWithoutDatesIsKept()
    {
        JsonObject record = JiraMapper.sprintRecord(JiraMapper.parseSprint("com.atlassian.greenhopper.service.sprint.Sprint@5f74d0c9"
                + "[id=150,rapidViewId=1,state=FUTURE,name=ObserveOps 10.0.3,startDate=<null>,endDate=<null>,completeDate=<null>]")
                .put("boardId", "1"));

        assertEquals("J150", record.getString("key"));
        assertEquals("ObserveOps 10.0.3", record.getString("name"));
        assertEquals("future", record.getString("state"), "Jira's FUTURE in lower case");
        assertEquals("1", record.getString("board_id"));
        assertFalse(record.containsKey("starts_on") || record.containsKey("work_ends_on") || record.containsKey("ends_on"),
                "no date column: a new row has none and a stored row keeps the window set in Pulse");

        JsonObject halfDated = JiraMapper.sprintRecord(new JsonObject().put("id", "151").put("state", "future")
                .put("startDate", "2026-12-07T10:00:00.000+05:30"));

        assertNull(halfDated.getValue("starts_on"), "a start without an end is no dates: all three or none");

        JsonObject backwards = JiraMapper.sprintRecord(new JsonObject().put("id", "152")
                .put("startDate", "2026-12-07").put("endDate", "2026-12-01"));

        assertNull(backwards.getValue("starts_on"), "an end before the start is no dates");
        assertNull(JiraMapper.sprintRecord(new JsonObject().put("id", "abc")), "a non-numeric id has no number");
        assertFalse(JiraMapper.sprintRecord(new JsonObject().put("id", "153")).containsKey("board_id"),
                "no board key without a board, so an issue never clears the board the board read stored");
    }

    @Test
    void aBoardSprintMapsLikeAnIssueSprint()
    {
        JsonObject value = new JsonObject().put("id", 147).put("state", "active").put("name", " SprintRelease 10.0.3.1 ")
                .put("startDate", "2026-11-23T10:00:00.000+05:30").put("endDate", "2026-12-04T19:00:00.000+05:30")
                .put("originBoardId", 2);

        JsonObject record = JiraMapper.sprintRecord(JiraMapper.boardSprint(value, "1"));

        assertEquals("147", record.getString("external_id"));
        assertEquals("SprintRelease 10.0.3.1", record.getString("name"));
        assertEquals("active", record.getString("state"));
        assertEquals("2", record.getString("board_id"), "the origin board, not the board it was read from");
        assertEquals("2026-11-23", record.getString("starts_on"));
        assertEquals("2026-12-04", record.getString("work_ends_on"));
        assertEquals("2026-12-06", record.getString("ends_on"));

        assertEquals("1", JiraMapper.boardSprint(new JsonObject().put("id", 150), "1").getString("boardId"),
                "no origin board: the board read");
        assertNull(JiraMapper.boardSprint(new JsonObject().put("name", "x"), "1"));
        assertNull(JiraMapper.sprintState("weird"));
    }

    @Test
    void aSprintChangeHoldsTheKeyOfTheLastSprint()
    {
        JsonArray events = JiraMapper.events(hit(new JsonObject().put("field", "Sprint").put("from", "146").put("fromString", "Sprint 146")
                .put("to", "146,147").put("toString", "Sprint 146,Sprint 147")), true);

        JsonObject change = change(events);

        assertEquals("sprint_change", change.getString("kind"));
        assertEquals("J146", change.getString("from_value"));
        assertEquals("J147", change.getString("to_value"), "the sprint the issue was added to");
        assertEquals("Sprint → Sprint 146,Sprint 147", change.getString("summary"), "names stay in the summary");

        JsonObject removed = change(JiraMapper.events(hit(new JsonObject().put("field", "Sprint").put("from", "147")
                .put("to", null).put("toString", null)), true));

        assertNull(removed.getValue("to_value"));
    }

    @Test
    void anAssigneeChangeHoldsTheUsernames()
    {
        JsonObject change = change(JiraMapper.events(hit(new JsonObject().put("field", "assignee").put("from", "dev.user2")
                .put("fromString", "Dev User 2").put("to", "dev.user1").put("toString", "Dev User 1")), true));

        assertEquals("assignee_change", change.getString("kind"));
        assertEquals("dev.user2", change.getString("from_value"));
        assertEquals("dev.user1", change.getString("to_value"));
        assertEquals("Assigned to Dev User 1", change.getString("summary"));
    }

    @Test
    void jiraServerUserKeysInTheAssigneeChangelogReadAsUsernames()
    {
        // the assignee and the change author carry both the username and the user key; the change item only the key
        JsonObject hit = hit(new JsonObject().put("field", "assignee").put("from", "JIRAUSER10190").put("fromString", "Dev User 2")
                .put("to", "JIRAUSER10113").put("toString", "Dev User 1"));

        hit.getJsonObject("fields").put("assignee", user("dev.user1", "JIRAUSER10113"));

        hit.getJsonObject("changelog").getJsonArray("histories").getJsonObject(0).put("author", user("dev.user2", "JIRAUSER10190"));

        Map<String, String> known = new HashMap<>();

        JsonArray named = JiraMapper.withUserNames(new JsonArray().add(hit), known);

        JsonObject change = change(JiraMapper.events(named.getJsonObject(0), true));

        assertEquals("dev.user2", change.getString("from_value"));
        assertEquals("dev.user1", change.getString("to_value"), "the username, which V294 resolves to the linked person");
        assertEquals("dev.user1", JiraMapper.creditedAccount(named.getJsonObject(0), OffsetDateTime.parse("2026-11-26T12:00:00+05:30")),
                "intervals are credited to the username too");
        assertEquals("JIRAUSER10113", hit.getJsonObject("changelog").getJsonArray("histories").getJsonObject(0)
                .getJsonArray("items").getJsonObject(0).getString("to"), "the page read from Jira is left as it is");

        // a later page reuses the keys an earlier page showed
        JsonObject later = hit(new JsonObject().put("field", "assignee").put("from", "JIRAUSER10113").put("to", "JIRAUSER99999"));

        JsonObject laterChange = change(JiraMapper.events(JiraMapper.withUserNames(new JsonArray().add(later), known).getJsonObject(0), true));

        assertEquals("dev.user1", laterChange.getString("from_value"));
        assertEquals("JIRAUSER99999", laterChange.getString("to_value"), "a key no user object has shown stays as it is");
    }

    @Test
    void usernamesThatAreNotKeysAreLeftAlone()
    {
        JsonObject hit = hit(new JsonObject().put("field", "assignee").put("from", "dev.user2").put("to", "dev.user1"));

        hit.getJsonObject("fields").put("assignee", new JsonObject().put("name", "dev.user1").put("key", "dev.user1"));

        JsonArray issues = new JsonArray().add(hit);

        assertSame(hit, JiraMapper.withUserNames(issues, new HashMap<>()).getJsonObject(0), "nothing to change, no copy");
    }

    private static JsonObject user(String name, String key)
    {
        return new JsonObject().put("name", name).put("key", key).put("displayName", name);
    }

    @Test
    void anyOtherFieldKeepsTheDisplayText()
    {
        JsonObject change = change(JiraMapper.events(hit(new JsonObject().put("field", "status").put("from", "1")
                .put("fromString", "Open").put("to", "3").put("toString", "In Progress")), true));

        assertEquals("transition", change.getString("kind"));
        assertEquals("Open", change.getString("from_value"));
        assertEquals("In Progress", change.getString("to_value"));
    }

    // ------------------------------------------------------------------ helpers

    private static JsonObject hit(JsonObject item)
    {
        return new JsonObject()
                .put("key", "PROJ-1")
                .put("fields", new JsonObject())
                .put("changelog", new JsonObject().put("histories", new JsonArray().add(new JsonObject()
                        .put("id", "900")
                        .put("created", "2026-11-25T11:00:00.000+0530")
                        .put("author", new JsonObject().put("name", "dev.user2").put("displayName", "Dev User 2"))
                        .put("items", new JsonArray().add(item)))));
    }

    private static JsonObject change(JsonArray events)
    {
        assertEquals(1, events.size(), events.encode());

        return events.getJsonObject(0);
    }
}
