package com.pulse.modules.connectors.tfs;

import com.pulse.platform.live.testkit.LiveMockServer;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Task 3.3 of tfs-live-connector: the TFS fixtures load in the mock server, cover every case the mapping needs
 * (PR statuses and a draft, system and human threads, the build policy states, merge commits, pushed branches,
 * identities with and without Mail, a group, text and binary items, a PR over the size cap) and hold only
 * invented data: no address outside the example domains and no IP address. The company name is checked for in
 * every fixture folder, this one included, by {@code JiraFixturesTest.noFixtureOrTestSourceHoldsTheCompanyName}.
 */
class TfsFixturesTest
{
    private static final String DIR = LiveMockServer.FIXTURES_ROOT + "tfs/";

    private static final Pattern EMAIL = Pattern.compile("[A-Za-z0-9._%+-]+@([A-Za-z0-9.-]+)");

    private static final Set<String> ALLOWED_MAIL_DOMAINS = Set.of("example.com", "mail.example");

    private static final Pattern IPV4 = Pattern.compile("\\b\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}\\b");

    /** file name -> parsed body */
    private static final Map<String, JsonObject> FILES = new LinkedHashMap<>();

    private static final Map<String, String> TEXT = new LinkedHashMap<>();

    private static JsonArray routes;

    @BeforeAll
    static void load() throws Exception
    {
        LiveMockServer.load("tfs");

        URL url = TfsFixturesTest.class.getClassLoader().getResource(DIR);

        assertNotNull(url, DIR + " is on the test classpath");

        try (Stream<Path> paths = Files.list(Path.of(url.toURI())))
        {
            for (Path p : paths.filter(f -> f.toString().endsWith(".json")).sorted().toList())
            {
                String text = Files.readString(p, StandardCharsets.UTF_8);

                TEXT.put(p.getFileName().toString(), text);
                FILES.put(p.getFileName().toString(), new JsonObject(text));
            }
        }

        routes = FILES.get("routes.json").getJsonArray("routes");
    }

    private static JsonArray values(String file)
    {
        return FILES.get(file).getJsonArray("value");
    }

    private static List<JsonObject> all(String prefix)
    {
        List<JsonObject> out = new ArrayList<>();

        FILES.forEach((name, body) ->
        {
            if (name.startsWith(prefix))
            {
                body.getJsonArray("value", new JsonArray()).forEach(v -> out.add((JsonObject) v));
            }
        });

        return out;
    }

    @Test
    void everyRouteAsksForThePinnedApiVersionAndEveryFileIsServed()
    {
        Set<String> served = new HashSet<>();

        for (Object o : routes)
        {
            JsonObject route = (JsonObject) o;

            // 6.0, or 6.0-preview on the two preview-only resources
            assertEquals(TfsConnector.apiVersion(route.getString("path")), route.getJsonObject("query").getString("api-version"),
                    route.getString("path"));
            assertTrue(route.getString("path").startsWith("/DefaultCollection/"), route.getString("path"));

            served.add(route.getString("file"));
        }

        FILES.keySet().stream()
                .filter(f -> !f.equals("routes.json") && !f.startsWith("error-"))
                .forEach(f -> assertTrue(served.contains(f), f + " has a route"));
    }

    @Test
    void pullRequestsCoverEveryStatusAndADraft()
    {
        List<JsonObject> prs = all("prs-");

        Set<String> statuses = new HashSet<>();

        prs.forEach(pr -> statuses.add(pr.getString("status")));

        assertEquals(Set.of("active", "completed", "abandoned"), statuses);
        assertTrue(prs.stream().anyMatch(pr -> pr.getBoolean("isDraft")), "a draft PR");
        assertTrue(prs.stream().anyMatch(pr -> pr.getJsonArray("reviewers").stream()
                .anyMatch(r -> ((JsonObject) r).getBoolean("isContainer", false))), "a group reviewer");

        Set<Integer> votes = new HashSet<>();

        prs.forEach(pr -> pr.getJsonArray("reviewers").forEach(r -> votes.add(((JsonObject) r).getInteger("vote"))));

        assertEquals(Set.of(10, 5, 0, -5, -10), votes, "every vote value");

        prs.forEach(pr -> assertNotNull(FILES.get("pr-" + pr.getInteger("pullRequestId") + ".json"), "detail"));
    }

    @Test
    void threadsHoldSystemAndHumanComments()
    {
        List<JsonObject> threads = all("threads-");

        Set<String> types = new HashSet<>();

        Set<String> kinds = new HashSet<>();

        threads.forEach(t ->
        {
            t.getJsonArray("comments").forEach(c -> types.add(((JsonObject) c).getString("commentType")));

            // a human thread may carry "properties": null, as the real server sends it
            JsonObject kind = t.getValue("properties") instanceof JsonObject p ? p.getJsonObject("CodeReviewThreadType") : null;

            if (kind != null)
            {
                kinds.add(kind.getString("$value"));
            }
        });

        assertEquals(Set.of("system", "text"), types);
        assertTrue(kinds.containsAll(Set.of("VoteUpdate", "ReviewersUpdate", "StatusUpdate")), kinds.toString());
        assertTrue(threads.stream().anyMatch(t -> t.getBoolean("isDeleted")), "a deleted thread");
        assertTrue(values("threads-101.json").stream().allMatch(t -> ((JsonObject) t).getJsonArray("comments").stream()
                .allMatch(c -> "system".equals(((JsonObject) c).getString("commentType")))), "a system-only PR");
    }

    @Test
    void iterationsAndChangesCoverTheSizingCases()
    {
        all("iterations-").forEach(i -> assertNotNull(i.getJsonObject("commonRefCommit").getString("commitId")));

        Set<String> changeTypes = new HashSet<>();

        FILES.forEach((name, body) ->
        {
            if (name.startsWith("changes-"))
            {
                body.getJsonArray("changeEntries").forEach(c -> changeTypes.add(((JsonObject) c).getString("changeType")));
            }
        });

        assertTrue(changeTypes.containsAll(Set.of("add", "edit", "delete", "edit, rename")), changeTypes.toString());
        assertTrue(FILES.get("changes-102.json").getJsonArray("changeEntries").stream()
                .anyMatch(c -> ((JsonObject) c).getJsonObject("item").getBoolean("isFolder", false)), "a folder");
        assertTrue(FILES.get("changes-201.json").getJsonArray("changeEntries").size() > 100, "a PR over the cap");
    }

    @Test
    void policyEvaluationsCoverNoneRejectedApprovedAndQueued()
    {
        Set<String> build = new HashSet<>();

        all("policy-").forEach(e ->
        {
            if ("Build".equals(e.getJsonObject("configuration").getJsonObject("type").getString("displayName")))
            {
                build.add(e.getString("status"));
            }
        });

        assertEquals(Set.of("approved", "rejected", "queued"), build);
        assertTrue(values("policy-104.json").isEmpty(), "no evaluations at all");
        assertTrue(values("policy-201.json").stream().noneMatch(e -> "Build".equals(((JsonObject) e)
                .getJsonObject("configuration").getJsonObject("type").getString("displayName"))), "no Build policy");
    }

    @Test
    void commitsPushesAndIdentitiesCoverTheMappingCases()
    {
        List<JsonObject> commits = all("commits-");

        assertTrue(commits.stream().anyMatch(c -> c.getString("comment").startsWith("Merged PR")));
        assertTrue(commits.stream().anyMatch(c -> c.getString("comment").startsWith("Merge branch")));

        Set<String> ids = new HashSet<>();

        commits.forEach(c -> ids.add(c.getString("commitId")));

        assertTrue(all("pushes-").stream().allMatch(p -> p.getJsonArray("refUpdates").stream()
                .allMatch(r -> ids.contains(((JsonObject) r).getString("newObjectId")))), "pushes carry known commits");

        JsonArray identities = values("identities.json");

        assertTrue(identities.stream().anyMatch(i -> !mail((JsonObject) i).isEmpty()), "an identity with Mail");
        assertTrue(identities.stream().anyMatch(i -> mail((JsonObject) i).isEmpty()
                && !((JsonObject) i).getBoolean("isContainer")), "a person without Mail");
        assertTrue(identities.stream().anyMatch(i -> ((JsonObject) i).getBoolean("isContainer")), "a group");

        assertTrue(FILES.get("item-logo-head.json").getJsonObject("contentMetadata").getBoolean("isBinary"));
        assertFalse(FILES.get("item-app-head.json").getJsonObject("contentMetadata").getBoolean("isBinary"));
    }

    private static String mail(JsonObject identity)
    {
        return identity.getJsonObject("properties").getJsonObject("Mail").getString("$value", "");
    }

    @Test
    void fixturesHoldOnlyInventedData()
    {
        TEXT.forEach((name, text) ->
        {
            assertFalse(IPV4.matcher(text).find(), name + " holds an IP address");

            Matcher m = EMAIL.matcher(text);

            while (m.find())
            {
                assertTrue(ALLOWED_MAIL_DOMAINS.contains(m.group(1).toLowerCase(Locale.ROOT)),
                        name + " holds a real-looking address: " + m.group());
            }
        });
    }
}
