package com.pulse.modules.training;

import com.pulse.testsupport.RoleMatrix;
import com.pulse.testsupport.TestApi;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.client.HttpResponse;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Spec growth/training-mentoring "Assignment", "Lifecycle order", "Check-ins", "Assessment and
 * reviews", "Sign-off and acknowledgement" (task 21.1 part B), with the demo seed.
 */
class TrainingAssignmentsRoutesTest
{
    private static final int PORT = 18_351;

    private static final LocalDate TODAY = LocalDate.now(java.time.ZoneId.of("Asia/Kolkata"));

    private static TestApi api;

    @BeforeAll
    static void start() throws Exception
    {
        api = TestApi.start(PORT, null);

        // The assignment detail carries its rating, which reads the checkpoint reviews (V340, V345).
        for (String script : new String[] {"modules/reviews/migrations/V340__review_360.sql", "modules/reviews/migrations/V345__review_cycle_kinds.sql",
                "modules/training/migrations/V350__training.sql", "modules/training/seed/S350__demo_training.sql"})
        {
            try (InputStream in = TrainingAssignmentsRoutesTest.class.getClassLoader().getResourceAsStream(script))
            {
                api.exec(new String(in.readAllBytes(), StandardCharsets.UTF_8));
            }
        }

        // The platform's test-only ProbeModule declares a training-domain "mentor" relation over
        // probe_mentors, which only PolicyServiceTest creates; every training scope runs it.
        api.exec("CREATE TABLE IF NOT EXISTS probe_mentors (mentor_id uuid NOT NULL, mentee_id uuid NOT NULL)");
    }

    @AfterAll
    static void stop() throws Exception
    {
        if (api != null)
        {
            api.close();
        }
    }

    private static String person(String email) throws Exception
    {
        return api.queryOne("SELECT p.id FROM people p JOIN users u ON u.id = p.user_id WHERE u.email = '" + email + "'").getString("id");
    }

    private static String user(String email) throws Exception
    {
        return api.queryOne("SELECT id FROM users WHERE email = '" + email + "'").getString("id");
    }

    private static String plan(String externalId) throws Exception
    {
        return api.queryOne("SELECT id FROM training_plans WHERE external_id = '" + externalId + "'").getString("id");
    }

    private static TestApi.Session as(String email) throws Exception
    {
        return RoleMatrix.session(api, email);
    }

    private static JsonObject assign(String traineeEmail, String planExternalId, String mentorEmail, LocalDate start) throws Exception
    {
        HttpResponse<Buffer> res = api.post("/api/v1/training/assignments", as(RoleMatrix.MANAGER), new JsonObject()
                .put("personIds", JsonArray.of(person(traineeEmail)))
                .put("planIds", JsonArray.of(plan(planExternalId)))
                .put("mentorId", user(mentorEmail))
                .put("startOn", start.toString()));

        assertEquals(200, res.statusCode(), res.bodyAsString());

        return res.bodyAsJsonObject();
    }

    private static JsonObject detail(TestApi.Session session, String id) throws Exception
    {
        HttpResponse<Buffer> res = api.get("/api/v1/training/assignments/" + id, session);

        assertEquals(200, res.statusCode(), res.bodyAsString());

        return res.bodyAsJsonObject();
    }

    private static HttpResponse<Buffer> post(TestApi.Session session, String path, JsonObject body) throws Exception
    {
        return api.post("/api/v1/training" + path, session, body);
    }

    private static String code(HttpResponse<Buffer> res)
    {
        return TestApi.error(res).getString("code");
    }

    private static JsonObject review(String role, Integer rating)
    {
        return new JsonObject().put("role", role).put("rating", rating)
                .put("good", "Clear and careful work throughout.").put("improve", "Ask for help a little earlier.");
    }

    // ------------------------------------------------------------------ access and assignment

    @Test
    void mentorsSeeOnlyTheirMenteesTraining() throws Exception
    {
        // ta69fv: Kiran's plan, mentored by Sara (a peer, not Kiran's manager).
        String id = api.queryOne("SELECT id FROM training_assignments WHERE external_id = 'ta69fv'").getString("id");

        RoleMatrix.assertRoleMatrix(api, "GET /api/v1/training/assignments/" + id, Map.of(
                RoleMatrix.ADMIN, 200,
                RoleMatrix.MANAGER, 200,
                RoleMatrix.EMPLOYEE, 404,      // priya@: neither Kiran nor his mentor
                RoleMatrix.PEER, 404));

        JsonObject asMentor = detail(as("sara@pulse.demo"), id);

        assertTrue(asMentor.getJsonArray("roles").contains("mentor"));
    }

    @Test
    void peopleAlreadyOnAPlanAreSkippedAndNobodyMentorsThemselves() throws Exception
    {
        LocalDate start = TODAY.plusDays(7);

        JsonObject first = assign("dev@pulse.demo", "tp4", "priya@pulse.demo", start);

        assertEquals(1, first.getJsonArray("assigned").size(), first.encodePrettily());

        // Spec "Already assigned": skipped and the result says so.
        JsonObject again = assign("dev@pulse.demo", "tp4", "priya@pulse.demo", start);

        assertEquals(0, again.getJsonArray("assigned").size());

        assertTrue(again.getJsonArray("skipped").encode().contains("Already on this plan"), again.encodePrettily());

        JsonObject self = assign("priya@pulse.demo", "tp4", "priya@pulse.demo", start);

        assertTrue(self.getJsonArray("skipped").encode().contains("can't mentor themselves"), self.encodePrettily());

        assertEquals("Not started", detail(as(RoleMatrix.MANAGER), first.getJsonArray("assigned").getJsonObject(0).getString("id"))
                .getString("stage"));
    }

    @Test
    void aHeavyLoadIsAWarningNotABlock() throws Exception
    {
        HttpResponse<Buffer> heavy = api.post("/api/v1/training/plans", as(RoleMatrix.MANAGER), new JsonObject()
                .put("name", "Crash course").put("weeks", 1)
                .put("modules", JsonArray.of(new JsonObject().put("title", "Everything").put("type", "Course").put("week", 1).put("hours", 30))));

        assertEquals(201, heavy.statusCode(), heavy.bodyAsString());

        HttpResponse<Buffer> res = api.post("/api/v1/training/assignments", as(RoleMatrix.MANAGER), new JsonObject()
                .put("personIds", JsonArray.of(person("neha@pulse.demo")))
                .put("planIds", JsonArray.of(heavy.bodyAsJsonObject().getString("id")))
                .put("mentorId", user("priya@pulse.demo"))
                .put("startOn", TODAY.plusDays(30).toString()));

        assertEquals(1, res.bodyAsJsonObject().getJsonArray("assigned").size());

        assertTrue(res.bodyAsJsonObject().getJsonArray("warnings").encode().contains("more than 16"), res.bodyAsString());
    }

    @Test
    void theScheduleShowsTheEndTheAssessmentDueDayAndTheWeeklyLoad() throws Exception
    {
        // Ownership & decision making: 4 weeks, 18 h. From Mon 5 Oct the period ends Sun 1 Nov; the
        // assessment is due 3 working days later, Wed 4 Nov, or Thu 5 Nov with a holiday on Tue 3 Nov.
        String path = "/api/v1/training/schedule?planId=" + plan("tp4") + "&startOn=2026-10-05";

        HttpResponse<Buffer> res = api.get(path, as(RoleMatrix.MANAGER));

        assertEquals(200, res.statusCode(), res.bodyAsString());

        JsonObject body = res.bodyAsJsonObject();

        assertEquals(4, body.getInteger("weeks"));
        assertEquals("2026-11-01", body.getString("endOn"));
        assertEquals(3, body.getInteger("assessmentWindowDays"));
        assertEquals("2026-11-04", body.getString("assessmentDueOn"));
        assertEquals(4.5, body.getDouble("weeklyHours"));
        assertEquals(16.0, body.getDouble("weeklyHoursLimit"));
        assertEquals(false, body.getBoolean("heavy"));

        api.exec("INSERT INTO holidays (holiday_on, name, external_id) VALUES ('2026-11-03', 'Schedule test', 'schedule-test')");

        try
        {
            JsonObject withHoliday = api.get(path + "&assessmentWindowDays=1", as(RoleMatrix.MANAGER)).bodyAsJsonObject();

            assertEquals("2026-11-02", withHoliday.getString("assessmentDueOn"));

            assertEquals("2026-11-05", api.get(path, as(RoleMatrix.MANAGER)).bodyAsJsonObject().getString("assessmentDueOn"));
        }
        finally
        {
            api.exec("DELETE FROM holidays WHERE external_id = 'schedule-test'");
        }

        assertEquals("invalid_parameter", code(api.get(path + "&assessmentWindowDays=31", as(RoleMatrix.MANAGER))));
        assertEquals("invalid_parameter", code(api.get("/api/v1/training/schedule?planId=" + plan("tp4"), as(RoleMatrix.MANAGER))));
        assertEquals(404, api.get("/api/v1/training/schedule?planId=" + java.util.UUID.randomUUID() + "&startOn=2026-10-05",
                as(RoleMatrix.MANAGER)).statusCode());
    }

    @Test
    void feedbackToAcknowledgeIsWaitingAndTheRatingAwaitsTheAssessment() throws Exception
    {
        // Arjun on the Jira discipline refresher (2 weeks, daily check-ins), mentored by Priya, started 10 days ago
        String id = assign("arjun@pulse.demo", "tp3", "priya@pulse.demo", TODAY.minusDays(10)).getJsonArray("assigned")
                .getJsonObject(0).getString("id");

        TestApi.Session arjun = as("arjun@pulse.demo");

        TestApi.Session priya = as("priya@pulse.demo");

        JsonObject a = detail(arjun, id);

        assertTrue(a.getInteger("periodsTotal") >= a.getJsonArray("periods").size(), a.encode());
        assertEquals(0, a.getInteger("sessionsThisWeek"));
        assertTrue(a.getInteger("sessionsPerWeek") >= 1);
        assertEquals(0, a.getInteger("toAcknowledge"));

        String period = a.getJsonArray("periods").getJsonObject(0).getString("key");

        assertEquals(200, post(arjun, "/assignments/" + id + "/checkins", new JsonObject().put("periodStart", period)
                .put("done", "Updated every ticket before stand-up.").put("hours", 1).put("confidence", 4)).statusCode());

        JsonObject submitted = detail(priya, id).getJsonArray("checkIns").getJsonObject(0);

        assertEquals(200, post(priya, "/checkins/" + submitted.getString("id") + "/review", new JsonObject().put("decision", "Verified")
                .put("comment", "Good start on the habit.").put("version", submitted.getInteger("version"))).statusCode());

        // One verified check-in alone gives a score, but no assessment or checkpoint is scored: awaiting
        a = detail(arjun, id);

        assertEquals(true, a.getJsonObject("rating").getBoolean("awaiting"), a.getJsonObject("rating").encode());
        assertEquals(1, a.getInteger("toAcknowledge"));

        JsonObject overall = api.get("/api/v1/training/rating?personId=" + person("arjun@pulse.demo"), arjun).bodyAsJsonObject();

        assertEquals(true, overall.getBoolean("awaiting"), overall.encode());

        // The list and the Training badge count the feedback item to acknowledge
        JsonObject row = null;

        for (Object o : api.get("/api/v1/training/assignments?personId=" + person("arjun@pulse.demo"), arjun).bodyAsJsonObject().getJsonArray("items"))
        {
            row = id.equals(((JsonObject) o).getString("id")) ? (JsonObject) o : row;
        }

        assertEquals(1, row.getInteger("toAcknowledge"));
        assertTrue(badge(arjun) >= 1);

        int before = badge(arjun);

        assertEquals(200, post(arjun, "/assignments/" + id + "/acknowledgements", new JsonObject().put("key", "ci:" + period)
                .put("agree", "Agreed").put("version", a.getInteger("version"))).statusCode());

        assertEquals(0, detail(arjun, id).getInteger("toAcknowledge"));
        assertEquals(before - 1, badge(arjun));

        // A logged session answers every open request and counts for this week
        for (String note : new String[] {"Can we look at my overdue tickets?", "Also the sprint board, please."})
        {
            assertEquals(200, post(arjun, "/assignments/" + id + "/session-requests", new JsonObject().put("note", note)).statusCode());
        }

        assertEquals(200, post(priya, "/assignments/" + id + "/sessions", new JsonObject().put("heldOn", TODAY.toString()).put("durationMin", 30)
                .put("mode", "In person").put("topics", "Overdue tickets and the sprint board.")).statusCode());

        a = detail(priya, id);

        assertTrue(a.getJsonArray("requests").stream().allMatch(r -> ((JsonObject) r).getValue("handledOn") != null), a.getJsonArray("requests").encode());
        assertEquals(1, a.getInteger("sessionsThisWeek"));
    }

    private static int badge(TestApi.Session session) throws Exception
    {
        HttpResponse<Buffer> res = api.get("/api/v1/notifications/badges", session);

        assertEquals(200, res.statusCode(), res.bodyAsString());

        return res.bodyAsJsonObject().getJsonObject("badges").getInteger("training", 0);
    }

    // ------------------------------------------------------------------ check-ins

    @Test
    void checkInsAreSubmittedReviewedAndResent() throws Exception
    {
        String id = assign("sara@pulse.demo", "tp1", "priya@pulse.demo", TODAY.minusDays(10)).getJsonArray("assigned")
                .getJsonObject(0).getString("id");

        TestApi.Session sara = as("sara@pulse.demo");

        TestApi.Session priya = as("priya@pulse.demo");

        JsonObject a = detail(sara, id);

        assertEquals("In training", a.getString("stage"));

        String period = a.getJsonArray("periods").getJsonObject(0).getString("key");

        JsonObject checkIn = new JsonObject().put("periodStart", period).put("done", "Set up the laptop and read the handbook.").put("hours", 9)
                .put("confidence", 3);

        assertEquals(200, post(sara, "/assignments/" + id + "/checkins", checkIn).statusCode());

        assertEquals(404, post(as(RoleMatrix.PEER), "/assignments/" + id + "/checkins", checkIn).statusCode());

        assertEquals(422, post(sara, "/assignments/" + id + "/checkins", checkIn.copy().put("periodStart", TODAY.plusDays(60).toString()))
                .statusCode());

        JsonObject submitted = detail(priya, id).getJsonArray("checkIns").getJsonObject(0);

        // Spec "Needs work without comment": the form requires a comment.
        HttpResponse<Buffer> noComment = post(priya, "/checkins/" + submitted.getString("id") + "/review",
                new JsonObject().put("decision", "Needs work").put("version", submitted.getInteger("version")));

        assertEquals(422, noComment.statusCode());

        assertEquals("comment_required", code(noComment));

        assertEquals(200, post(priya, "/checkins/" + submitted.getString("id") + "/review", new JsonObject().put("decision", "Needs work")
                .put("comment", "Add the hours per module.").put("version", submitted.getInteger("version"))).statusCode());

        // Resend after Needs work, then verified.
        assertEquals(200, post(sara, "/assignments/" + id + "/checkins", checkIn.copy().put("done", "Laptop, handbook, 3 h each.")).statusCode());

        JsonObject resent = detail(priya, id).getJsonArray("checkIns").getJsonObject(0);

        assertEquals("Submitted", resent.getString("status"));

        assertEquals(200, post(priya, "/checkins/" + resent.getString("id") + "/review", new JsonObject().put("decision", "Verified")
                .put("comment", "Good detail now.").put("version", resent.getInteger("version"))).statusCode());

        assertEquals(409, post(sara, "/assignments/" + id + "/checkins", checkIn).statusCode());

        // The comment is feedback to acknowledge; disagreeing needs a comment, the mentor may reply.
        JsonObject latest = detail(sara, id);

        assertTrue(latest.getJsonArray("feedbackKeys").contains("ci:" + period), latest.encodePrettily());

        assertEquals(422, post(sara, "/assignments/" + id + "/acknowledgements", new JsonObject().put("key", "ci:" + period)
                .put("agree", "Disagreed").put("version", latest.getInteger("version"))).statusCode());

        assertEquals(200, post(sara, "/assignments/" + id + "/acknowledgements", new JsonObject().put("key", "ci:" + period)
                .put("agree", "Disagreed").put("comment", "I logged hours in Jira already.").put("version", latest.getInteger("version")))
                .statusCode());

        assertEquals(200, post(priya, "/assignments/" + id + "/acknowledgements/ci:" + period + "/reply", new JsonObject()
                .put("text", "Fair, let's link Jira then.").put("version", latest.getInteger("version") + 1)).statusCode());
    }

    // ------------------------------------------------------------------ assessment, reviews, sign-off

    @Test
    void aFailedAssessmentCannotBeCompletedAndExtendKeepsHistory() throws Exception
    {
        // tp5 is 2 weeks: started 60 days ago, the training period is over (stage Assessment).
        String id = assign("neha@pulse.demo", "tp5", "priya@pulse.demo", TODAY.minusDays(60)).getJsonArray("assigned")
                .getJsonObject(0).getString("id");

        TestApi.Session priya = as("priya@pulse.demo");

        TestApi.Session rahul = as(RoleMatrix.MANAGER);

        JsonObject a = detail(rahul, id);

        assertEquals("Assessment", a.getString("stage"));

        // Out of order: no final review before the assessment.
        assertEquals(409, post(rahul, "/assignments/" + id + "/final-review", review("manager", 3).put("decision", "Completed")
                .put("version", a.getInteger("version"))).statusCode());

        assertEquals(200, post(priya, "/assignments/" + id + "/assessment", new JsonObject().put("date", TODAY.toString()).put("score", 55)
                .put("notes", "Labels were right but half the comments gave no reason.").put("version", a.getInteger("version"))).statusCode());

        a = detail(rahul, id);

        assertEquals("Final review", a.getString("stage"));

        assertEquals("Fail", a.getJsonObject("assessment").getString("result"));

        assertEquals(200, post(priya, "/assignments/" + id + "/final-review", review("mentor", 3).put("version", a.getInteger("version")))
                .statusCode());

        int version = detail(rahul, id).getInteger("version");

        // Spec "Failed assessment": Completed returns 422.
        HttpResponse<Buffer> completed = post(rahul, "/assignments/" + id + "/final-review", review("manager", 3).put("decision", "Completed")
                .put("version", version));

        assertEquals(422, completed.statusCode());

        assertEquals("failed_assessment", code(completed));

        // Spec "Reason required".
        HttpResponse<Buffer> noReason = post(rahul, "/assignments/" + id + "/final-review", review("manager", 3).put("decision", "Not completed")
                .put("version", version));

        assertEquals(422, noReason.statusCode());

        assertEquals("reason_required", code(noReason));

        HttpResponse<Buffer> extend = post(rahul, "/assignments/" + id + "/final-review", review("manager", 3).put("decision", "Extend")
                .put("reason", "Needs another round of real reviews.").put("newEnd", TODAY.plusDays(14).toString()).put("version", version));

        assertEquals(200, extend.statusCode(), extend.bodyAsString());

        JsonObject extended = extend.bodyAsJsonObject();

        assertEquals("In training", extended.getString("stage"));

        assertEquals(2, extended.getInteger("attempt"));

        assertEquals(1, extended.getJsonArray("history").size());

        assertTrue(extended.getJsonArray("feedbackKeys").contains("as:1"));
    }

    @Test
    void signOffEndsTheTrainingAndADisagreementFlagsTheManager() throws Exception
    {
        TestApi.Session rahul = as(RoleMatrix.MANAGER);

        TestApi.Session priya = as("priya@pulse.demo");

        TestApi.Session anjali = as("anjali@pulse.demo");

        String id = assign("anjali@pulse.demo", "tp4", "priya@pulse.demo", TODAY.minusDays(40)).getJsonArray("assigned")
                .getJsonObject(0).getString("id");

        int v = detail(rahul, id).getInteger("version");

        assertEquals(200, post(rahul, "/assignments/" + id + "/assessment", new JsonObject().put("date", TODAY.toString()).put("score", 80)
                .put("notes", "Clear options and a rollback plan in the ADR.").put("version", v)).statusCode());

        assertEquals(200, post(priya, "/assignments/" + id + "/final-review", review("mentor", 4).put("version", v + 1)).statusCode());

        assertEquals(200, post(rahul, "/assignments/" + id + "/final-review", review("manager", 4).put("decision", "Not completed")
                .put("reason", "The presentation was not given yet.").put("version", v + 2)).statusCode());

        JsonObject a = detail(anjali, id);

        assertEquals("Trainee sign-off", a.getString("stage"));

        assertTrue(a.getJsonArray("actions").contains("signOff"));

        // Spec "Disagree": a comment is required and the manager is flagged.
        assertEquals(422, post(anjali, "/assignments/" + id + "/sign-off", new JsonObject().put("agree", "Disagreed")
                .put("planRating", 3).put("mentorRating", 5).put("version", a.getInteger("version"))).statusCode());

        HttpResponse<Buffer> signed = post(anjali, "/assignments/" + id + "/sign-off", new JsonObject().put("agree", "Disagreed")
                .put("comment", "I gave the presentation on Friday.").put("planRating", 3).put("mentorRating", 5)
                .put("version", a.getInteger("version")));

        assertEquals(200, signed.statusCode(), signed.bodyAsString());

        assertEquals("Not completed", signed.bodyAsJsonObject().getString("stage"));

        JsonObject managerView = detail(rahul, id);

        assertEquals(true, managerView.getBoolean("disagreementFlagged"));

        assertTrue(managerView.getJsonArray("actions").contains("markDiscussed"));

        assertEquals(200, post(rahul, "/assignments/" + id + "/discussed", new JsonObject().put("version", managerView.getInteger("version")))
                .statusCode());

        assertEquals(false, detail(rahul, id).getBoolean("disagreementFlagged"));
    }

    @Test
    void theAssessmentDueJobTellsMentorAndManagerOnce() throws Exception
    {
        // A 2-week plan that started 30 days ago has ended without an assessment: it is in the Assessment stage.
        String id = assign("kiran@pulse.demo", "tp3", "priya@pulse.demo", TODAY.minusDays(30)).getJsonArray("assigned")
                .getJsonObject(0).getString("id");

        String notices = "SELECT count(*) FROM notifications n JOIN users u ON u.id = n.user_id WHERE n.kind = 'training.assessment_due' "
                + "AND n.link LIKE '%" + id + "%' AND u.email = ";

        HttpResponse<Buffer> first = api.post("/api/v1/jobs/training.assessment-due/run", as(RoleMatrix.ADMIN), new JsonObject());

        assertEquals(200, first.statusCode(), first.bodyAsString());

        assertEquals(1, api.count(notices + "'priya@pulse.demo'"));

        assertEquals(1, api.count(notices + "'rahul@pulse.demo'"));

        // Run again (a retry or a manual Run now): nothing new for this assignment.
        assertEquals(200, api.post("/api/v1/jobs/training.assessment-due/run", as(RoleMatrix.ADMIN), new JsonObject()).statusCode());

        assertEquals(1, api.count(notices + "'priya@pulse.demo'"));

        assertEquals(403, api.post("/api/v1/jobs/training.assessment-due/run", as(RoleMatrix.MANAGER), new JsonObject()).statusCode());
    }
}
