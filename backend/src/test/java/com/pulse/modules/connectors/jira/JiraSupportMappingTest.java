package com.pulse.modules.connectors.jira;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Mapping version 12 (change bugs-support-live-redesign): every Jira issue of type Support (never a sub-task) is also a
 * {@code support_tickets} row, with its customer from the summary prefix, the priority mapped like bug severity, Open or
 * Resolved, how it was taken from the changelog, Jira's logged hours and whether it was planned into its sprint. Version
 * 13: a ticket its assignee gave themselves is "Requested by" its Reporter when that is someone else, else Self-picked.
 */
class JiraSupportMappingTest
{

    private static final String BASE = "http://jira.test";

    @Test
    void onlySupportIssuesThatAreNotSubTasksAreTickets()
    {
        assertTrue(JiraMapper.isSupport(fields("Support")));
        assertTrue(JiraMapper.isSupport(fields(" support ")));
        assertFalse(JiraMapper.isSupport(fields("Bug")));
        assertFalse(JiraMapper.isSupport(fields("Story")));

        JsonObject subTask = fields("Support");

        subTask.getJsonObject("issuetype").put("subtask", true);

        assertFalse(JiraMapper.isSupport(subTask));
    }

    @Test
    void theCustomerIsTheSummaryPrefix()
    {
        assertEquals("ACME", JiraMapper.customer("ACME | POC | Agent crash"));
        assertEquals("Customer X", JiraMapper.customer("  Customer X  |Agent crash"));
        assertNull(JiraMapper.customer("Support call | Datastore restore"), "generic prefix");
        assertNull(JiraMapper.customer("Support | Datastore restore"));
        assertNull(JiraMapper.customer("SUPPORT CALL| Datastore restore"), "in any case");
        assertNull(JiraMapper.customer("Client call during upgrade | Datastore restore"));
        assertNull(JiraMapper.customer("Customer calls in the evening | Datastore restore"));
        assertNull(JiraMapper.customer("Agent crash on restart"), "no pipe");
        assertNull(JiraMapper.customer(" | Agent crash"), "blank prefix");
        assertNull(JiraMapper.customer("x".repeat(61) + " | Agent crash"), "longer than 60 characters");
        assertEquals("x".repeat(60), JiraMapper.customer("x".repeat(60) + " | Agent crash"));
        assertEquals("Supportive Co", JiraMapper.customer("Supportive Co | Agent crash"), "only the whole generic label");
        assertNull(JiraMapper.customer(null));
    }

    @Test
    void anAssignedTicketRecordsWhoAssignedIt()
    {
        JsonObject hit = hit("Done", "person.c", "lead.d");

        hit.getJsonObject("fields")
                .put("priority", new JsonObject().put("name", "Highest"))
                .put("timespent", 9000)
                .put("resolutiondate", "2026-11-04T17:00:00.000+0530");

        hit.put("changelog", new JsonObject().put("histories", new JsonArray()
                .add(history("1", "2026-11-02T10:00:00.000+0530", "lead.d", "Lead D", assignee(null, "person.c")))));

        JsonObject ticket = JiraMapper.supportTicket(hit, BASE);

        assertEquals("PROJ-21", ticket.getString("external_id"));
        assertEquals("PROJ-21", ticket.getString("key"));
        assertEquals("ACME | POC | Agent crash", ticket.getString("title"));
        assertEquals("ACME", ticket.getString("customer"));
        assertEquals("High", ticket.getString("priority"));
        assertEquals("person.c", ticket.getString("person_account_id"));
        assertEquals("Assigned by Lead D", ticket.getString("how_taken"));
        assertEquals("lead.d", ticket.getString("assigned_by"));
        assertFalse(ticket.getBoolean("self_picked"));
        assertEquals(2.5, ticket.getDouble("hours"));
        assertEquals("Resolved", ticket.getString("status"));
        assertEquals("2026-11-01", ticket.getString("opened_on"));
        assertEquals("2026-11-04", ticket.getString("resolved_on"));
        assertEquals(BASE + "/browse/PROJ-21", ticket.getString("html_url"));
        assertFalse(ticket.containsKey("csat"), "CSAT stays empty");
    }

    @Test
    void aTicketCreatedAssignedByTheLeadIsAssignedByTheCreator()
    {
        JsonObject ticket = JiraMapper.supportTicket(hit("To Do", "person.c", "lead.d"), BASE);

        assertEquals("Assigned by Lead D", ticket.getString("how_taken"), "no assignee change: created assigned to them");
        assertEquals("lead.d", ticket.getString("assigned_by"));
        assertFalse(ticket.getBoolean("self_picked"));
    }

    @Test
    void aTicketTakenFromUnassignedByItsAssigneeIsSelfPicked()
    {
        JsonObject taken = hit("In Progress", "person.c", "lead.d").put("changelog", new JsonObject().put("histories",
                new JsonArray().add(history("1", "2026-11-02T10:00:00.000+0530", "person.c", "Person C",
                        assignee(null, "person.c")))));

        taken.getJsonObject("fields").put("reporter", user("lead.d"));

        JsonObject ticket = JiraMapper.supportTicket(taken, BASE);

        assertEquals("Self-picked", ticket.getString("how_taken"), "picked from unassigned, whoever reported it");
        assertTrue(ticket.getBoolean("self_picked"));
        assertNull(ticket.getValue("assigned_by"));
    }

    @Test
    void aTicketCreatedForThemselvesOnSomeoneElsesRequestIsRequestedByTheReporter()
    {
        // an engineer logs the ticket assigned to themselves, with the person who asked for it as Reporter
        JsonObject logged = hit("Waiting", "person.c", "person.c");

        logged.getJsonObject("fields").put("reporter", user("lead.d"));

        JsonObject ticket = JiraMapper.supportTicket(logged, BASE);

        assertEquals("Requested by Lead D", ticket.getString("how_taken"));
        assertEquals("lead.d", ticket.getString("assigned_by"));
        assertFalse(ticket.getBoolean("self_picked"));

        // taken over from a colleague, on the Reporter's request
        JsonObject takenOver = hit("In Progress", "person.c", "person.c").put("changelog", new JsonObject().put("histories",
                new JsonArray().add(history("1", "2026-11-02T10:00:00.000+0530", "person.c", "Person C",
                        assignee("person.b", "person.c")))));

        takenOver.getJsonObject("fields").put("reporter", user("lead.d"));

        assertEquals("Requested by Lead D", JiraMapper.supportTicket(takenOver, BASE).getString("how_taken"));
    }

    @Test
    void aTicketCreatedReportedAndAssignedByOnePersonIsSelfPicked()
    {
        JsonObject own = hit("In Progress", "person.c", "person.c");

        own.getJsonObject("fields").put("reporter", user("person.c"));

        JsonObject ticket = JiraMapper.supportTicket(own, BASE);

        assertEquals("Self-picked", ticket.getString("how_taken"), "never \"Assigned by\" themselves");
        assertTrue(ticket.getBoolean("self_picked"));
        assertNull(ticket.getValue("assigned_by"));

        assertEquals("Self-picked", JiraMapper.supportTicket(hit("In Progress", "person.c", "person.c"), BASE)
                .getString("how_taken"), "no Reporter: the creator's own");
    }

    @Test
    void theLastMoveToTheAssigneeDecides()
    {
        JsonObject reassigned = hit("In Progress", "person.c", "lead.d").put("changelog", new JsonObject().put("histories",
                new JsonArray()
                        .add(history("1", "2026-11-02T10:00:00.000+0530", "person.c", "Person C", assignee(null, "person.c")))
                        .add(history("2", "2026-11-03T10:00:00.000+0530", "lead.d", "Lead D", assignee("person.c", "person.b")))
                        .add(history("3", "2026-11-04T10:00:00.000+0530", "lead.d", "Lead D", assignee("person.b", "person.c")))));

        reassigned.getJsonObject("fields").put("reporter", user("person.c"));

        JsonObject back = JiraMapper.supportTicket(reassigned, BASE);

        assertEquals("Assigned by Lead D", back.getString("how_taken"), "someone else gave it, whoever reported it");
        assertEquals("lead.d", back.getString("assigned_by"));
        assertFalse(back.getBoolean("self_picked"));
    }

    @Test
    void anUnassignedTicketIsInTheQueue()
    {
        JsonObject ticket = JiraMapper.supportTicket(hit("To Do", null, "lead.d"), BASE);

        assertNull(ticket.getValue("person_account_id"));
        assertNull(ticket.getValue("how_taken"));
        assertNull(ticket.getValue("assigned_by"));
        assertFalse(ticket.getBoolean("self_picked"));
        assertFalse(ticket.getBoolean("sprint_planned"));
        assertEquals("Open", ticket.getString("status"));
        assertNull(ticket.getValue("hours"), "no logged time");
        assertEquals("Medium", ticket.getString("priority"), "no priority");
    }

    @Test
    void aWaitingTicketIsOpenAndAnAbortedOneResolved()
    {
        JsonObject waiting = JiraMapper.supportTicket(hit("Waiting", "person.c", "lead.d"), BASE);

        assertEquals("Open", waiting.getString("status"));
        assertNull(waiting.getValue("resolved_on"));

        JsonObject aborted = JiraMapper.supportTicket(hit("Aborted", "person.c", "lead.d"), BASE);

        assertEquals("Resolved", aborted.getString("status"));
        assertEquals("2026-11-01", aborted.getString("resolved_on"), "no resolution time: the day it opened");
    }

    @Test
    void theOpeningDayIsInAsiaKolkata()
    {
        JsonObject hit = hit("To Do", "person.c", "lead.d");

        hit.getJsonObject("fields").put("created", "2026-10-31T20:00:00.000+0000");

        assertEquals("2026-11-01", JiraMapper.supportTicket(hit, BASE).getString("opened_on"));
    }

    @Test
    void aTicketIsSprintPlannedWhenInTheSprintAndAssignedAtItsStart()
    {
        JsonObject sprint = new JsonObject().put("key", "J147").put("starts_on", "2026-11-02");

        JsonObject planned = hit("Done", "person.c", "lead.d");

        assertTrue(JiraMapper.supportTicket(planned, BASE, sprint).getBoolean("sprint_planned"),
                "created before the sprint, assigned and in it throughout");

        JsonObject addedLater = hit("Done", "person.c", "lead.d").put("changelog", new JsonObject().put("histories",
                new JsonArray().add(history("1", "2026-11-05T10:00:00.000+0530", "lead.d", "Lead D", sprintItem(null, "147")))));

        assertFalse(JiraMapper.supportTicket(addedLater, BASE, sprint).getBoolean("sprint_planned"), "added mid-sprint");

        JsonObject givenLater = hit("Done", "person.c", "lead.d").put("changelog", new JsonObject().put("histories",
                new JsonArray().add(history("1", "2026-11-05T10:00:00.000+0530", "lead.d", "Lead D", assignee(null, "person.c")))));

        assertFalse(JiraMapper.supportTicket(givenLater, BASE, sprint).getBoolean("sprint_planned"), "assigned mid-sprint");

        JsonObject inFirstDay = hit("Done", "person.c", "lead.d").put("changelog", new JsonObject().put("histories",
                new JsonArray().add(history("1", "2026-11-02T15:00:00.000+0530", "lead.d", "Lead D", sprintItem("146", "146,147")))));

        assertTrue(JiraMapper.supportTicket(inFirstDay, BASE, sprint).getBoolean("sprint_planned"),
                "moved in during the sprint's first day");

        JsonObject createdMidSprint = hit("Done", "person.c", "lead.d");

        createdMidSprint.getJsonObject("fields").put("created", "2026-11-04T09:00:00.000+0530");

        assertFalse(JiraMapper.supportTicket(createdMidSprint, BASE, sprint).getBoolean("sprint_planned"));

        assertFalse(JiraMapper.supportTicket(planned, BASE, null).getBoolean("sprint_planned"), "in no sprint");
        assertFalse(JiraMapper.supportTicket(planned, BASE, new JsonObject().put("key", "J148")).getBoolean("sprint_planned"),
                "a sprint without dates");
    }

    @Test
    void theBatchWritesBugsAndTicketsAfterTheirIssues()
    {
        JsonObject bug = hit("To Do", "person.c", "lead.d").put("key", "PROJ-1");

        bug.getJsonObject("fields").put("issuetype", new JsonObject().put("name", "Bug"));

        JsonObject story = hit("To Do", "person.c", "lead.d").put("key", "PROJ-3");

        story.getJsonObject("fields").put("issuetype", new JsonObject().put("name", "Story"));

        JsonObject subTask = hit("To Do", "person.c", "lead.d").put("key", "PROJ-4");

        subTask.getJsonObject("fields")
                .put("issuetype", new JsonObject().put("name", "Sub-task").put("subtask", true))
                .put("labels", new JsonArray().add("bug"));

        JsonArray issues = new JsonArray().add(bug).add(hit("To Do", "person.c", "lead.d").put("key", "PROJ-2"))
                .add(story).add(subTask);

        JsonArray entities = JiraConnector.batch(new JsonObject(), BASE, issues).getJsonArray("entities");

        List<String> names = entities.stream().map(e -> ((JsonObject) e).getString("entity")).toList();

        assertTrue(names.indexOf("bugs") > names.indexOf("issues"), names.toString());
        assertTrue(names.indexOf("support_tickets") > names.indexOf("issues"), names.toString());

        assertEquals(List.of("PROJ-1", "PROJ-2", "PROJ-3", "PROJ-4"), keys(records(entities, "issues")), "all four are issues");
        assertEquals(List.of("PROJ-1"), keys(records(entities, "bugs")));
        assertEquals(List.of("PROJ-2"), keys(records(entities, "support_tickets")));

        JsonArray stories = new JsonArray().add(story);

        assertFalse(JiraConnector.batch(new JsonObject(), BASE, stories).getJsonArray("entities").stream()
                .anyMatch(e -> "support_tickets".equals(((JsonObject) e).getString("entity"))), "no tickets entity without one");
    }

    // ------------------------------------------------------------------ helpers

    private static JsonObject fields(String type)
    {
        return new JsonObject().put("issuetype", new JsonObject().put("name", type));
    }

    private static JsonObject hit(String status, String assignee, String creator)
    {
        String category = switch (status)
        {
            case "To Do" -> "new";
            case "Done", "Aborted" -> "done";
            default -> "indeterminate";
        };

        JsonObject fields = fields("Support")
                .put("summary", "ACME | POC | Agent crash")
                .put("created", "2026-11-01T09:00:00.000+0530")
                .put("updated", "2026-11-05T12:00:00.000+0530")
                .put("creator", user(creator))
                .put("status", new JsonObject().put("name", status).put("statusCategory", new JsonObject().put("key", category)));

        if (assignee != null)
        {
            fields.put("assignee", user(assignee));
        }

        return new JsonObject().put("key", "PROJ-21").put("fields", fields);
    }

    /** An anonymized user: {@code lead.d} is "Lead D". */
    private static JsonObject user(String name)
    {
        String[] parts = name.split("\\.");

        String display = Character.toUpperCase(parts[0].charAt(0)) + parts[0].substring(1) + " " + parts[1].toUpperCase();

        return new JsonObject().put("name", name).put("displayName", display);
    }

    private static JsonObject history(String id, String at, String author, String display, JsonObject item)
    {
        return new JsonObject().put("id", id).put("created", at)
                .put("author", new JsonObject().put("name", author).put("displayName", display))
                .put("items", new JsonArray().add(item));
    }

    private static JsonObject assignee(String from, String to)
    {
        return new JsonObject().put("field", "assignee").put("from", from).put("to", to).put("toString", to);
    }

    private static JsonObject sprintItem(String from, String to)
    {
        return new JsonObject().put("field", "Sprint").put("from", from).put("to", to);
    }

    private static JsonArray records(JsonArray entities, String name)
    {
        return entities.stream().map(JsonObject.class::cast).filter(e -> name.equals(e.getString("entity")))
                .findFirst().orElseThrow().getJsonArray("records");
    }

    private static List<String> keys(JsonArray records)
    {
        return records.stream().map(r -> ((JsonObject) r).getString("key")).toList();
    }
}
