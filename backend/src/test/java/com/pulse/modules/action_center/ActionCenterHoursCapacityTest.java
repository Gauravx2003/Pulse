package com.pulse.modules.action_center;

import com.pulse.calc.core.CalcService;
import com.pulse.calc.work.WorkloadFormulas;
import com.pulse.testsupport.RoleMatrix;
import com.pulse.testsupport.TestApi;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.client.HttpResponse;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Next-sprint capacity for a Jira without story points: focus hours (focus days × focus hours a day) and the issues
 * they hold (focus days × issues done per working day), unit "hours", never an SP count. Its own server keeps closed
 * periods unfrozen, so clearing every issue's story points reaches the last sprints' numbers.
 */
class ActionCenterHoursCapacityTest
{
    private static final int PORT = 18_272;

    private static TestApi api;

    @BeforeAll
    static void start() throws Exception
    {
        api = TestApi.start(PORT, new JsonObject().put("today", "2026-09-28").put("calc.closePeriods", false), "work",
                "pull_requests", "bugs", "effort", "progress", "okrs", "roadmap", "action_center");
    }

    @AfterAll
    static void stop() throws Exception
    {
        api.close();
    }

    private static JsonObject get(String email, String section) throws Exception
    {
        HttpResponse<Buffer> res = api.get("/api/v1/action_center/" + section, RoleMatrix.session(api, email));

        assertEquals(200, res.statusCode(), res.bodyAsString());

        return res.bodyAsJsonObject();
    }

    @Test
    void withoutStoryPointsCapacityIsFocusHoursAndEstimatedIssues() throws Exception
    {
        // a Jira that does not use story points: every issue's points cleared for this test, then put back
        api.exec("CREATE TABLE IF NOT EXISTS test_sp_backup AS SELECT id, story_points FROM issues");
        api.exec("UPDATE issues SET story_points = NULL");
        CalcService.publish(api.vertx(), WorkloadFormulas.ISSUES);

        try
        {
            JsonObject body = get(RoleMatrix.MANAGER, "capacity");

            assertEquals("hours", body.getString("unit"), body.encode());

            JsonObject total = body.getJsonObject("total");

            double hours = 0;

            long issues = 0;

            for (Object o : body.getJsonArray("people"))
            {
                JsonObject row = (JsonObject) o;

                assertEquals(0.0, row.getDouble("velocity"), 1e-9, "no story points: no SP velocity");
                assertEquals(row.getDouble("focusDays") * 6.0, row.getDouble("focusHours"), 0.06, "focus days × 6 focus hours");

                hours += row.getDouble("focusHours");

                if (row.getValue("suggestedIssues") instanceof Number n)
                {
                    issues += n.longValue();

                    assertEquals(Math.round(row.getDouble("focusDays") * row.getDouble("issueVelocity")), n.longValue(), 1,
                            "focus days × issues done per day: " + row.encode());
                }
            }

            assertEquals(Math.round(hours * 10) / 10.0, total.getDouble("focusHours"), 0.001);
            assertEquals(issues, total.getLong("suggestedIssues"));
            assertTrue(total.getLong("suggestedIssues") > 0, "the seed's people finished issues in the last sprints: " + total.encode());
        }
        finally
        {
            api.exec("UPDATE issues i SET story_points = b.story_points FROM test_sp_backup b WHERE b.id = i.id");
            api.exec("DROP TABLE test_sp_backup");
            CalcService.publish(api.vertx(), WorkloadFormulas.ISSUES);
        }

        assertEquals("SP", get(RoleMatrix.MANAGER, "capacity").getString("unit"), "story points back: SP again");
    }
}
