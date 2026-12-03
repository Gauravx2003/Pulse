package com.pulse.modules.connectors.jira;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Mapping versions 11 and 12: every Jira issue of type Bug (never a sub-task) is also a {@code bugs} row. Severity comes
 * from the priority, Production from a prod label, the code owner only from an "is caused by" link, and the changelog
 * gives the reopens and whether the assignee self-assigned. From version 12 a Done bug is fixed unless Aborted or closed
 * with a non-fix resolution; only a fixed bug has a fixer, and it is self-picked when the fixer moved it from
 * unassigned to themselves (change bugs-support-live-redesign).
 */
class JiraBugMappingTest
{

    private static final String BASE = "http://jira.test";

    @Test
    void onlyBugsThatAreNotSubTasksAreBugs()
    {
        assertTrue(JiraMapper.isBug(fields("Bug")));
        assertTrue(JiraMapper.isBug(fields(" bug ")));
        assertFalse(JiraMapper.isBug(fields("Defect")));
        assertFalse(JiraMapper.isBug(fields("Story")));

        JsonObject subTask = fields("Sub-task").put("labels", new JsonArray().add("bug"));

        subTask.getJsonObject("issuetype").put("subtask", true);

        assertFalse(JiraMapper.isBug(subTask), "a sub-task with a bug label stays sprint work only");

        JsonObject bugSubTask = fields("Bug");

        bugSubTask.getJsonObject("issuetype").put("subtask", true);

        assertFalse(JiraMapper.isBug(bugSubTask));
    }

    @Test
    void severityComesFromThePriority()
    {
        Map<String, String> expected = Map.of("Blocker", "High", "Critical", "High", "Highest", "High", "High", "High",
                "Medium", "Medium", "Low", "Low", "Lowest", "Low", "Trivial", "Low", "Major", "Medium");

        expected.forEach((priority, severity) ->
                assertEquals(severity, JiraMapper.severity(new JsonObject().put("name", priority)), priority));

        assertEquals("Medium", JiraMapper.severity(null), "no priority");
    }

    @Test
    void aProdLabelInAnyCaseMarksAnEscapedBug()
    {
        assertEquals("Production", JiraMapper.environment(new JsonObject().put("labels", new JsonArray().add("UI").add("PROD"))));
        assertEquals("Production", JiraMapper.environment(new JsonObject().put("labels", new JsonArray().add("prod"))));
        assertEquals("Production", JiraMapper.environment(new JsonObject().put("labels", new JsonArray().add("Prod"))));
        assertEquals("Staging", JiraMapper.environment(new JsonObject().put("labels", new JsonArray().add("production").add("preprod"))),
                "only the prod label itself");
        assertEquals("Staging", JiraMapper.environment(new JsonObject()));
    }

    @Test
    void aProdSummaryPrefixMarksAnEscapedBug()
    {
        assertEquals("Production", JiraMapper.environment(new JsonObject().put("summary", "PROD | SSO | Redirect URL missing")));
        assertEquals("Production", JiraMapper.environment(new JsonObject().put("summary", "Prod | Customer X | Log view")));
        assertEquals("Production", JiraMapper.environment(new JsonObject().put("summary", "  prod: Agent crash")));
        assertEquals("Production", JiraMapper.environment(new JsonObject().put("summary", "PROD|Alert count")), "no spaces");
        assertEquals("Staging", JiraMapper.environment(new JsonObject().put("summary", "Production | Alert count")),
                "only PROD itself");
        assertEquals("Staging", JiraMapper.environment(new JsonObject().put("summary", "UI | PROD | Alert count")),
                "PROD must come first");
        assertEquals("Staging", JiraMapper.environment(new JsonObject().put("summary", "Product page | Alert count")));
        assertEquals("Staging", JiraMapper.environment(new JsonObject().put("summary", "Prod deploy failed")), "no separator");
    }

    @Test
    void reopensFollowTheHygieneRule()
    {
        JsonObject hit = hit("Bug", "Done", null).put("changelog", new JsonObject().put("histories", new JsonArray()
                .add(history("1", "2026-11-02T10:00:00.000+0530", "dev.a", status("In QA", "Done")))
                .add(history("2", "2026-11-03T10:00:00.000+0530", "qa.b", status("Done", "In Progress")))
                .add(history("3", "2026-11-04T10:00:00.000+0530", "dev.a", status("In Progress", "Done")))
                .add(history("4", "2026-11-05T10:00:00.000+0530", "qa.b", status("In QA", "Reopened")))
                .add(history("5", "2026-11-06T10:00:00.000+0530", "lead.c", status("Done", "Aborted")))
                .add(history("6", "2026-11-07T10:00:00.000+0530", "lead.c", status("Done", "Done")))));

        assertEquals(2, JiraMapper.reopenCount(hit), "Done → In Progress and → Reopened; Done → Aborted is no reopen");
        assertTrue(JiraMapper.issue(hit, BASE, new JsonObject(), null, 0).getBoolean("reopened"),
                "the issue carries it for the reopen rate");
        assertFalse(JiraMapper.issue(hit("Bug", "Done", null), BASE, new JsonObject(), null, 0).getBoolean("reopened"));
    }

    @Test
    void theCodeOwnerComesOnlyFromACausedByLink()
    {
        JsonObject causes = new JsonObject().put("name", "Cause").put("inward", "is caused by").put("outward", "causes");

        JsonObject relates = new JsonObject().put("name", "Relates").put("inward", "relates to").put("outward", "relates to");

        JsonObject fields = new JsonObject().put("issuelinks", new JsonArray()
                .add(new JsonObject().put("type", relates).put("inwardIssue", new JsonObject().put("key", "PROJ-1")))
                .add(new JsonObject().put("type", causes).put("outwardIssue", new JsonObject().put("key", "PROJ-2")))
                .add(new JsonObject().put("type", causes).put("inwardIssue", new JsonObject().put("key", "PROJ-3"))));

        assertEquals("PROJ-3", JiraMapper.causedByKey(fields), "this bug is caused by PROJ-3; it causes PROJ-2");

        JsonObject reversed = new JsonObject().put("name", "Problem").put("inward", "causes").put("outward", "is caused by");

        assertEquals("PROJ-4", JiraMapper.causedByKey(new JsonObject().put("issuelinks", new JsonArray()
                .add(new JsonObject().put("type", reversed).put("outwardIssue", new JsonObject().put("key", "PROJ-4"))))));

        assertNull(JiraMapper.causedByKey(new JsonObject()));

        JsonObject unlinked = JiraMapper.bug(hit("Bug", "To Do", "dev.a"), BASE);

        assertNull(unlinked.getValue("caused_by_key"));
        assertNull(unlinked.getValue("origin_ref"));
        assertNull(unlinked.getValue("attribution_method"), "no link: unattributed, never guessed");
    }

    @Test
    void aDoneBugRecordsItsAssigneeAsFixerAndASelfAssignment()
    {
        JsonObject causes = new JsonObject().put("inward", "is caused by").put("outward", "causes");

        JsonObject hit = hit("Bug", "Done", "dev.a");

        hit.getJsonObject("fields")
                .put("priority", new JsonObject().put("name", "Highest"))
                .put("labels", new JsonArray().add("PROD"))
                .put("resolutiondate", "2026-11-05T12:00:00.000+0530")
                .put("reporter", new JsonObject().put("name", "qa.b").put("displayName", "QA B"))
                .put("issuelinks", new JsonArray().add(new JsonObject().put("type", causes)
                        .put("inwardIssue", new JsonObject().put("key", "PROJ-9"))));

        hit.put("changelog", new JsonObject().put("histories", new JsonArray()
                .add(history("1", "2026-11-03T10:00:00.000+0530", "dev.a", assignee(null, "dev.a")))));

        JsonObject bug = JiraMapper.bug(hit, BASE);

        assertEquals("PROJ-7", bug.getString("external_id"));
        assertEquals("Resolved", bug.getString("status"));
        assertEquals("High", bug.getString("severity"));
        assertEquals("Production", bug.getString("environment"));
        assertEquals("PROJ-9", bug.getString("caused_by_key"));
        assertEquals("Caused by PROJ-9", bug.getString("origin_ref"));
        assertEquals("caused_by_link", bug.getString("attribution_method"));
        assertEquals("dev.a", bug.getString("assignee_account_id"));
        assertEquals("dev.a", bug.getString("fixed_by_account_id"));
        assertTrue(bug.getBoolean("self_assigned"));
        assertEquals("QA B", bug.getString("found_by"));
        assertEquals("2026-11-01", bug.getString("reported_on"));
        assertEquals("2026-11-05", bug.getString("resolved_on"));
        assertEquals(BASE + "/browse/PROJ-7", bug.getString("html_url"));
        assertTrue(bug.getBoolean("fixed"));
        assertTrue(bug.getBoolean("self_picked"), "dev.a moved it from unassigned to themselves and fixed it");
    }

    @Test
    void nonFixClosuresAreRecognized()
    {
        assertTrue(JiraMapper.nonFix("Aborted", "Done"), "the Aborted status, whatever the resolution");
        assertTrue(JiraMapper.nonFix(" aborted ", null));

        for (String resolution : List.of("Cannot Reproduce", "Duplicate", "Won't Fix", "Won’t Fix", "WON'T DO", "Not a Bug",
                "Rejected", "Incomplete"))
        {
            assertTrue(JiraMapper.nonFix("Done", resolution), resolution);
        }

        assertFalse(JiraMapper.nonFix("Done", "Done"));
        assertFalse(JiraMapper.nonFix("Done", "Fixed"));
        assertFalse(JiraMapper.nonFix("Done", null));
        assertFalse(JiraMapper.nonFix(null, null));
    }

    @Test
    void anAbortedBugIsResolvedWithNoFixer()
    {
        JsonObject hit = hit("Bug", "Aborted", "dev.a");

        hit.getJsonObject("fields").put("resolution", new JsonObject().put("name", "Done"));

        hit.put("changelog", new JsonObject().put("histories", new JsonArray()
                .add(history("1", "2026-11-03T10:00:00.000+0530", "dev.a", assignee(null, "dev.a")))));

        JsonObject bug = JiraMapper.bug(hit, BASE);

        assertEquals("Resolved", bug.getString("status"));
        assertEquals("Done", bug.getString("resolution"));
        assertFalse(bug.getBoolean("fixed"));
        assertNull(bug.getValue("fixed_by_account_id"));
        assertFalse(bug.getBoolean("self_picked"), "a bug nobody fixed is no self-picked fix");
        assertEquals("dev.a", bug.getString("assignee_account_id"), "the assignee stays");
    }

    @Test
    void aDuplicateClosedBugHasNoFixer()
    {
        JsonObject hit = hit("Bug", "Done", "dev.a");

        hit.getJsonObject("fields").put("resolution", new JsonObject().put("name", "Duplicate"));

        JsonObject bug = JiraMapper.bug(hit, BASE);

        assertEquals("Resolved", bug.getString("status"));
        assertEquals("Duplicate", bug.getString("resolution"));
        assertFalse(bug.getBoolean("fixed"));
        assertNull(bug.getValue("fixed_by_account_id"));
    }

    @Test
    void anOpenBugHasNoResolutionAndIsNotFixed()
    {
        JsonObject hit = hit("Bug", "In Progress", "dev.a");

        hit.getJsonObject("fields").put("resolution", new JsonObject().put("name", "Done"));

        JsonObject bug = JiraMapper.bug(hit, BASE);

        assertNull(bug.getValue("resolution"), "null while unresolved");
        assertFalse(bug.getBoolean("fixed"));
        assertFalse(bug.getBoolean("self_picked"));
    }

    @Test
    void selfPickedNeedsTheFixersOwnMoveFromUnassigned()
    {
        JsonObject picked = hit("Bug", "Done", "dev.b").put("changelog", new JsonObject().put("histories", new JsonArray()
                .add(history("1", "2026-11-03T10:00:00.000+0530", "dev.b", assignee(null, "dev.b")))));

        assertTrue(JiraMapper.selfPicked(picked, "dev.b"));
        assertTrue(JiraMapper.bug(picked, BASE).getBoolean("self_picked"), "Picked from the pool");

        JsonObject byLead = hit("Bug", "Done", "dev.b").put("changelog", new JsonObject().put("histories", new JsonArray()
                .add(history("1", "2026-11-03T10:00:00.000+0530", "lead.c", assignee(null, "dev.b")))));

        assertFalse(JiraMapper.bug(byLead, BASE).getBoolean("self_picked"), "Assigned by the lead");
        assertEquals("dev.b", JiraMapper.bug(byLead, BASE).getString("fixed_by_account_id"), "still resolved by dev.b");

        JsonObject takenFromA = hit("Bug", "Done", "dev.b").put("changelog", new JsonObject().put("histories", new JsonArray()
                .add(history("1", "2026-11-03T10:00:00.000+0530", "dev.b", assignee("dev.a", "dev.b")))));

        assertFalse(JiraMapper.selfPicked(takenFromA, "dev.b"), "taken from another person, not from the pool");
        assertTrue(JiraMapper.selfAssigned(takenFromA, "dev.b"), "still a self-assignment in the V390 sense");

        JsonObject emptyFrom = hit("Bug", "Done", "dev.b").put("changelog", new JsonObject().put("histories", new JsonArray()
                .add(history("1", "2026-11-03T10:00:00.000+0530", "dev.b", assignee("", "dev.b")))));

        assertTrue(JiraMapper.selfPicked(emptyFrom, "dev.b"), "an empty from is unassigned");

        assertFalse(JiraMapper.selfPicked(picked, null));
    }

    @Test
    void openAndAbortedBugsHaveNoFixer()
    {
        JsonObject open = JiraMapper.bug(hit("Bug", "To Do", "dev.a"), BASE);

        assertEquals("Open", open.getString("status"));
        assertNull(open.getValue("fixed_by_account_id"));
        assertNull(open.getValue("resolved_on"));

        assertEquals("In Progress", JiraMapper.bug(hit("Bug", "In QA", "dev.a"), BASE).getString("status"));

        JsonObject aborted = JiraMapper.bug(hit("Bug", "Aborted", "dev.a"), BASE);

        assertEquals("Resolved", aborted.getString("status"));
        assertNull(aborted.getValue("fixed_by_account_id"), "closed without a fix");

        JsonObject assignedByLead = hit("Bug", "Done", "dev.a").put("changelog", new JsonObject().put("histories", new JsonArray()
                .add(history("1", "2026-11-03T10:00:00.000+0530", "lead.c", assignee(null, "dev.a")))));

        assertFalse(JiraMapper.bug(assignedByLead, BASE).getBoolean("self_assigned"), "assigned by someone else");
    }

    @Test
    void theBatchWritesBugsAfterTheirIssues()
    {
        JsonArray issues = new JsonArray()
                .add(hit("Bug", "To Do", "dev.a"))
                .add(hit("Story", "To Do", "dev.a").put("key", "PROJ-8"));

        JsonArray entities = JiraConnector.batch(new JsonObject(), BASE, issues).getJsonArray("entities");

        List<String> names = entities.stream().map(e -> ((JsonObject) e).getString("entity")).toList();

        assertTrue(names.indexOf("bugs") > names.indexOf("issues"), names.toString());

        JsonArray bugs = entities.stream().map(JsonObject.class::cast).filter(e -> "bugs".equals(e.getString("entity")))
                .findFirst().orElseThrow().getJsonArray("records");

        assertEquals(1, bugs.size(), "the Story is no bug");
        assertEquals("PROJ-7", bugs.getJsonObject(0).getString("key"));
        assertTrue(bugs.getJsonObject(0).containsKey("fixed"));
        assertTrue(bugs.getJsonObject(0).containsKey("self_picked"));

        JsonArray stories = new JsonArray().add(hit("Story", "To Do", "dev.a"));

        assertFalse(JiraConnector.batch(new JsonObject(), BASE, stories).getJsonArray("entities").stream()
                .anyMatch(e -> "bugs".equals(((JsonObject) e).getString("entity"))), "no bugs entity without a bug");
    }

    // ------------------------------------------------------------------ helpers

    private static JsonObject fields(String type)
    {
        return new JsonObject().put("issuetype", new JsonObject().put("name", type));
    }

    private static JsonObject hit(String type, String status, String assignee)
    {
        String category = switch (status)
        {
            case "To Do" -> "new";
            case "Done", "Aborted" -> "done";
            default -> "indeterminate";
        };

        JsonObject fields = fields(type)
                .put("summary", "Login fails")
                .put("created", "2026-11-01T09:00:00.000+0530")
                .put("updated", "2026-11-05T12:00:00.000+0530")
                .put("status", new JsonObject().put("name", status).put("statusCategory", new JsonObject().put("key", category)));

        if (assignee != null)
        {
            fields.put("assignee", new JsonObject().put("name", assignee).put("displayName", assignee));
        }

        return new JsonObject().put("key", "PROJ-7").put("fields", fields);
    }

    private static JsonObject history(String id, String at, String author, JsonObject item)
    {
        return new JsonObject().put("id", id).put("created", at).put("author", new JsonObject().put("name", author))
                .put("items", new JsonArray().add(item));
    }

    private static JsonObject status(String from, String to)
    {
        return new JsonObject().put("field", "status").put("fromString", from).put("toString", to);
    }

    private static JsonObject assignee(String from, String to)
    {
        return new JsonObject().put("field", "assignee").put("from", from).put("to", to).put("toString", to);
    }
}
