package com.pulse.modules.connectors.tfs;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Task 5.2 of tfs-live-connector: the line diff on known file pairs, the binary and folder skips, the 100-file cap and
 * the cache key. {@link TfsSyncTest} measures the fixture PRs end to end, and shows a second sync on an unchanged head
 * makes no item call.
 */
class PrSizerTest
{
    @Test
    void addDeleteAndEditCountLinesAddedPlusRemoved()
    {
        assertEquals(3, LineDiff.distance("", "a\nb\nc\n", 100), "an added file: its lines");

        assertEquals(2, LineDiff.distance("a\nb\n", "", 100), "a deleted file: its lines");

        assertEquals(2, LineDiff.distance("a\nb\nc\n", "a\nB\nc\n", 100), "an edited line: one removed, one added");

        assertEquals(1, LineDiff.distance("a\nb\nc\n", "a\nc\n", 100), "a removed line");

        assertEquals(0, LineDiff.distance("a\r\nb\r\n", "a\nb", 100), "line endings and a final newline do not count");

        // a reorder: Myers finds the shortest script, not a line-by-line count
        assertEquals(2, LineDiff.distance("x\na\nb\nc\n", "a\nb\nc\nx\n", 100));
    }

    @Test
    void aPairOverTheBoundIsTooFar()
    {
        StringBuilder a = new StringBuilder();

        StringBuilder b = new StringBuilder();

        for (int i = 0; i < 50; i++)
        {
            a.append("a").append(i).append('\n');
            b.append("b").append(i).append('\n');
        }

        assertEquals(LineDiff.TOO_FAR, LineDiff.distance(a.toString(), b.toString(), 20));

        assertEquals(100, LineDiff.distance(a.toString(), b.toString(), 1_000));
    }

    @Test
    void foldersAreLeftOutAndBinaryTypesSkipped()
    {
        JsonArray entries = new JsonArray()
                .add(entry("/src", true, "tree"))
                .add(entry("/src/App.java", false, null))
                .add(entry("/img/logo.PNG", false, null));

        assertEquals(2, PrSizer.files(entries).size(), "the folder is not a file");

        assertTrue(PrSizer.binaryPath("/img/logo.PNG"));

        assertTrue(PrSizer.binaryPath("/lib/app.jar"));

        assertFalse(PrSizer.binaryPath("/src/App.java"));

        assertFalse(PrSizer.binaryPath("/docs.d/README"), "a dot in a folder is no extension");
    }

    @Test
    void overTheCapThePrIsSizedByCountWithNoRead() throws Exception
    {
        JsonArray entries = new JsonArray();

        for (int i = 0; i <= PrSizer.MAX_FILES; i++)
        {
            entries.add(entry("/f" + i + ".txt", false, null));
        }

        JsonObject iteration = new JsonObject().put("sourceRefCommit", new JsonObject().put("commitId", "head1"))
                .put("commonRefCommit", new JsonObject().put("commitId", "base1"));

        // no LiveContext: over the cap nothing is read
        JsonObject size = PrSizer.size(null, null, "repo", iteration, entries).toCompletionStage().toCompletableFuture().get();

        assertEquals(0, size.getInteger("lines_changed"));
        assertEquals(PrSizer.MAX_FILES + 1, size.getInteger("files_changed"));
        assertTrue(size.getBoolean("size_approximate"));
        assertEquals("head1", size.getString("size_commit_id"));
    }

    @Test
    void theCacheKeyIsTheHeadCommit()
    {
        assertTrue(PrSizer.unchanged("abc", "abc"));

        assertFalse(PrSizer.unchanged("abc", "def"));

        assertFalse(PrSizer.unchanged(null, "abc"), "never measured");

        assertFalse(PrSizer.unchanged("abc", null));
    }

    private static JsonObject entry(String path, boolean folder, String type)
    {
        JsonObject item = new JsonObject().put("path", path);

        if (folder)
        {
            item.put("isFolder", true);
        }

        if (type != null)
        {
            item.put("gitObjectType", type);
        }

        return new JsonObject().put("changeType", "edit").put("item", item);
    }
}
