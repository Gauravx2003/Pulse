package com.pulse.modules.connectors.tfs;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Task 4.4 of tfs-live-connector: identities become {@code tfs} accounts (GUID, {@code uniqueName}, {@code Mail}),
 * commit e-mails {@code tfs-git} accounts. Groups and merge-only authors leave no account.
 */
class TfsMapperAccountTest
{
    @Test
    void identitiesAnswerGivesGuidLoginAndMail()
    {
        JsonArray identities = TfsFixtures.json("identities.json").getJsonArray("value");

        List<JsonObject> accounts = TfsMapper.identityAccounts(identities);

        assertEquals(4, accounts.size(), "the PRJ Team group is dropped: " + accounts);

        assertEquals(new JsonObject()
                .put("accountId", "a1a1a1a1-0000-4000-8000-00000000000a")
                .put("login", "EXAMPLE\\person.a")
                .put("displayName", "Person A")
                .put("email", "person.a@example.com"), accounts.get(0));

        // Person D's identity has an empty Mail: no e-mail, so nothing to match on
        assertNull(accounts.get(3).getString("email"));

        assertTrue(accounts.stream().noneMatch(a -> a.getString("accountId").startsWith("9e9e9e9e")));
    }

    @Test
    void prIdentityReferenceGivesUniqueNameAndNoMail()
    {
        JsonObject createdBy = TfsFixtures.json("pr-101.json").getJsonObject("createdBy");

        JsonObject account = TfsMapper.identityAccount(createdBy);

        assertEquals("a1a1a1a1-0000-4000-8000-00000000000a", account.getString("accountId"));

        assertEquals("EXAMPLE\\person.a", account.getString("login"));

        assertEquals("Person A", account.getString("displayName"));

        assertNull(account.getString("email"));
    }

    @Test
    void groupReviewerHasNoAccount()
    {
        JsonObject group = TfsFixtures.json("pr-101.json").getJsonArray("reviewers").stream()
                .map(JsonObject.class::cast)
                .filter(r -> Boolean.TRUE.equals(r.getBoolean("isContainer")))
                .findFirst()
                .orElseThrow();

        assertNull(TfsMapper.identityAccount(group));

        assertNull(TfsMapper.identityAccount(new JsonObject().put("displayName", "no id")));
    }

    @Test
    void identityWithMailWinsOverReference()
    {
        JsonObject reference = TfsFixtures.json("pr-101.json").getJsonObject("createdBy");

        JsonObject identity = TfsFixtures.json("identities.json").getJsonArray("value").getJsonObject(0);

        List<JsonObject> accounts = TfsMapper.identityAccounts(new JsonArray().add(identity).add(reference));

        assertEquals(1, accounts.size());

        assertEquals("person.a@example.com", accounts.get(0).getString("email"));
    }

    @Test
    void commitEmailsBecomeGitAccounts()
    {
        JsonArray commits = new JsonArray()
                .addAll(TfsFixtures.json("commits-core-service.json").getJsonArray("value"))
                .addAll(TfsFixtures.json("commits-web-ui.json").getJsonArray("value"))
                .add(new JsonObject().put("comment", "ABC-9 shouted")
                        .put("author", new JsonObject().put("name", "Person A").put("email", " Person.A@Example.com ")))
                .add(new JsonObject().put("comment", "Merged PR 7: only a merge")
                        .put("author", new JsonObject().put("name", "Person E").put("email", "person.e@example.com")))
                .add(new JsonObject().put("comment", "no author e-mail")
                        .put("author", new JsonObject().put("name", "Nobody")));

        List<JsonObject> accounts = TfsMapper.gitAccounts(commits);

        List<String> ids = accounts.stream().map(a -> a.getString("accountId")).toList();

        assertEquals(List.of("person.a@example.com", "person.b@example.com", "b.personal@mail.example",
                "person.d@example.com"), ids, "lower-cased, one per e-mail, merge-only authors dropped");

        JsonObject personal = accounts.get(2);

        assertEquals("b.personal@mail.example", personal.getString("email"));

        assertEquals("b.personal@mail.example", personal.getString("login"));

        assertEquals("Person B", personal.getString("displayName"));
    }
}
