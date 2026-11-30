package com.pulse.modules.work;

import com.pulse.calc.work.JiraHygiene;
import com.pulse.modules.action_center.ActionItems;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Task 5.2 (change jira-hygiene-and-slippage, design.md decision 8; spec insight/action-center "Jira hygiene
 * triggers"): the items {@link JiraHygieneActionProvider} builds from one person's {@code work.jiraHygiene} value.
 */
class JiraHygieneActionProviderTest
{
    private static final JsonObject PERSON = new JsonObject().put("id", "p-a").put("name", "Person A");

    private static JsonObject push(String id, String key, boolean late, boolean silent, String state)
    {
        return new JsonObject().put("id", id).put("rule", JiraHygiene.END_PUSH).put("issueKey", key).put("state", state)
                .put("version", 3)
                .put("detail", new JsonObject().put("from", "2026-03-10T23:00+05:30").put("to", "2026-03-17T23:00+05:30")
                        .put("days", 7).put("late", late).put("silent", silent).put("pushNo", 1));
    }

    private static JsonObject violation(String id, String rule, String state)
    {
        return new JsonObject().put("id", id).put("rule", rule).put("issueKey", "PROJ-9").put("state", state)
                .put("version", 1).put("detail", new JsonObject());
    }

    private static List<JsonObject> items(JsonObject... rows)
    {
        return JiraHygieneActionProvider.items(PERSON, new JsonObject().put("items", new JsonArray(List.of((Object[]) rows))));
    }

    @Test
    void aLateSilentPushIsHighWithTheReviewActions()
    {
        List<JsonObject> items = items(push("v1", "PROJ-101", true, true, "open"));

        assertEquals(1, items.size());

        JsonObject item = items.get(0);

        assertEquals("work.jira-push:v1", item.getString("key"));
        assertEquals(ActionItems.HIGH, item.getString("priority"));
        assertEquals("PROJ-101 · End Time (Dev) 10 Mar → 17 Mar · push 1 · late, silent", item.getString("text"));
        assertEquals("Open", item.getString("button"));
        assertEquals(new JsonObject().put("module", "work-items").put("personId", "p-a").put("id", "PROJ-101"),
                item.getJsonObject("target"));

        JsonArray actions = item.getJsonArray("actions");

        assertEquals(List.of("legit", "flagged"), actions.stream().map(a -> ((JsonObject) a).getString("id")).toList());
        assertEquals("Keep flagged / Nudge", actions.getJsonObject(1).getString("label"));
        assertEquals("v1", actions.getJsonObject(0).getString("review"));
        assertEquals(3, actions.getJsonObject(0).getInteger("version"));
    }

    @Test
    void aSilentOrALatePushAloneIsMedium()
    {
        List<JsonObject> items = items(push("v1", "PROJ-121", false, true, "open"), push("v2", "PROJ-122", true, false, "open"));

        assertEquals(List.of(ActionItems.MEDIUM, ActionItems.MEDIUM), items.stream().map(i -> i.getString("priority")).toList());
        assertTrue(items.get(0).getString("text").endsWith("· silent"), items.get(0).getString("text"));
        assertTrue(items.get(1).getString("text").endsWith("· late"), items.get(1).getString("text"));
    }

    @Test
    void otherUnreviewedViolationsAreOneLowItem()
    {
        List<JsonObject> items = items(violation("s1", JiraHygiene.START_MISSING, "open"),
                violation("s2", JiraHygiene.START_MISSING, "open"), violation("r1", JiraHygiene.REOPENED, "open"));

        assertEquals(1, items.size());

        JsonObject item = items.get(0);

        assertEquals(ActionItems.LOW, item.getString("priority"));
        assertEquals("3 Jira hygiene violations to review", item.getString("text"));
        assertEquals(new JsonObject().put("module", "overview").put("tab", "jira-violations").put("personId", "p-a"),
                item.getJsonObject("target"));
        assertFalse(item.containsKey("actions"), "the grouped item keeps its one button");
    }

    @Test
    void reviewedAndIgnoredRowsRaiseNothing()
    {
        assertEquals(List.of(), items(push("v1", "PROJ-101", true, true, "legit"), push("v2", "PROJ-102", true, true, "flagged"),
                push("v3", "PROJ-103", true, true, "ignored"), violation("w1", JiraHygiene.WIP_EXCESS, "legit"),
                violation("b1", JiraHygiene.END_MISSING, "ignored")));

        assertEquals("1 Jira hygiene violation to review", items(violation("w1", JiraHygiene.WIP_EXCESS, "open")).get(0)
                .getString("text"));
    }
}
