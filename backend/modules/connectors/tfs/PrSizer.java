package com.pulse.modules.connectors.tfs;

import com.pulse.platform.live.LiveContext;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * A pull request's size measured by Pulse (change tfs-live-connector, task 5.2, design.md decision 3): TFS Server
 * 2020 gives no line counts over GET, so the connector diffs each changed file itself.
 *
 * <ol>
 *   <li>The last iteration's change entries, folders left out. More than {@value #MAX_FILES} files: the PR is sized
 *       by file count, {@code lines_changed = 0} and {@code size_approximate = true}, with no file read.</li>
 *   <li>Otherwise each file: skipped (0 lines) when its extension is a binary type, when TFS marks it binary or its
 *       content holds a NUL byte, or when it is over {@value #MAX_FILE_BYTES} bytes; else read at the common (merge
 *       base) commit and at the source commit, one side only for an add or a delete.</li>
 *   <li>Lines added plus removed by {@link LineDiff}, in {@code executeBlocking}, at most {@value #MAX_EDITS} edits a
 *       file. A file over that bound, or one TFS would not return, makes the PR approximate.</li>
 * </ol>
 * The result is {@code {lines_changed, files_changed, size_approximate, size_commit_id}}; {@code size_commit_id} is the
 * source commit measured, and a PR whose head has not moved since is not measured again ({@link #unchanged}).
 */
final class PrSizer
{
    /** More changed files than this: sized by count, approximate. */
    static final int MAX_FILES = 100;

    /** Files over this size are skipped (counted 0 lines). */
    static final int MAX_FILE_BYTES = 1024 * 1024;

    /** The most edits one file's diff searches before it counts as approximate. */
    static final int MAX_EDITS = 20_000;

    /** Extensions read as binary without fetching: images, archives, binaries, fonts, media, office files. */
    static final Set<String> BINARY = Set.of("png", "jpg", "jpeg", "gif", "bmp", "ico", "webp", "tif", "tiff", "psd",
            "zip", "gz", "tgz", "bz2", "xz", "7z", "rar", "jar", "war", "ear", "class", "exe", "dll", "so", "dylib",
            "bin", "obj", "o", "a", "lib", "pdb", "woff", "woff2", "ttf", "otf", "eot", "mp3", "mp4", "wav", "avi",
            "mov", "mkv", "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "msi", "nupkg", "keystore", "p12", "pfx");

    private PrSizer()
    {
    }

    /** True when the stored size was measured at {@code head}: the PR need not be measured again. */
    static boolean unchanged(String storedCommit, String head)
    {
        return head != null && head.equals(storedCommit);
    }

    /** The source (head) commit of an iteration. */
    static String head(JsonObject iteration)
    {
        return commit(iteration, "sourceRefCommit");
    }

    /** The common (merge base) commit of an iteration. */
    static String base(JsonObject iteration)
    {
        return commit(iteration, "commonRefCommit");
    }

    private static String commit(JsonObject iteration, String key)
    {
        return iteration == null ? null : iteration.getJsonObject(key, new JsonObject()).getString("commitId");
    }

    /** The changed files of a change list, folders left out. */
    static List<JsonObject> files(JsonArray changeEntries)
    {
        return (changeEntries == null ? new JsonArray() : changeEntries).stream()
                .filter(JsonObject.class::isInstance)
                .map(JsonObject.class::cast)
                .filter(e ->
                {
                    JsonObject item = e.getJsonObject("item", new JsonObject());

                    return item.getString("path") != null && !item.getBoolean("isFolder", false)
                            && !"tree".equals(item.getString("gitObjectType"));
                })
                .toList();
    }

    /** True when the path's extension is a binary type. */
    static boolean binaryPath(String path)
    {
        int dot = path == null ? -1 : path.lastIndexOf('.');

        return dot >= 0 && dot > path.lastIndexOf('/') && BINARY.contains(path.substring(dot + 1).toLowerCase(Locale.ROOT));
    }

    /**
     * The size of a PR from its last iteration and that iteration's change entries ({@code $compareTo=0}).
     *
     * @param repoId the repository id, for the item reads
     */
    static Future<JsonObject> size(LiveContext ctx, Vertx vertx, String repoId, JsonObject iteration, JsonArray changeEntries)
    {
        String head = head(iteration);

        List<JsonObject> files = files(changeEntries);

        JsonObject out = new JsonObject()
                .put("lines_changed", 0)
                .put("files_changed", files.size())
                .put("size_approximate", false)
                .put("size_commit_id", head);

        if (files.size() > MAX_FILES)
        {
            return Future.succeededFuture(out.put("size_approximate", true));
        }

        String base = base(iteration);

        Future<Void> chain = Future.succeededFuture();

        for (JsonObject file : files)
        {
            chain = chain.compose(v -> file(ctx, vertx, repoId, file, base, head).map(lines ->
            {
                if (lines < 0)
                {
                    out.put("size_approximate", true);
                }
                else
                {
                    out.put("lines_changed", out.getInteger("lines_changed") + lines);
                }

                return null;
            }));
        }

        return chain.map(v -> out);
    }

    /** One file's lines added plus removed: 0 when skipped, -1 when it could not be measured. */
    private static Future<Integer> file(LiveContext ctx, Vertx vertx, String repoId, JsonObject entry, String base,
                                        String head)
    {
        JsonObject item = entry.getJsonObject("item", new JsonObject());

        String path = item.getString("path");

        if (binaryPath(path))
        {
            return Future.succeededFuture(0);
        }

        String change = entry.getString("changeType", "").toLowerCase(Locale.ROOT);

        boolean added = change.contains("add");

        boolean deleted = change.contains("delete");

        // a rename reads the old content under its former path when TFS names it
        String before = entry.getString("sourceServerItem", item.getString("originalPath", path));

        Future<String> old = added || base == null ? Future.succeededFuture("") : content(ctx, repoId, before, base);

        Future<String> now = deleted || head == null ? Future.succeededFuture("") : content(ctx, repoId, path, head);

        return old.compose(a -> now.map(b -> new String[] {a, b})).compose(pair ->
        {
            if (pair[0] == null || pair[1] == null)
            {
                return Future.succeededFuture(-1);
            }

            if (SKIPPED.equals(pair[0]) || SKIPPED.equals(pair[1]))
            {
                return Future.succeededFuture(0);
            }

            return vertx.executeBlocking(() ->
            {
                int d = LineDiff.distance(pair[0], pair[1], MAX_EDITS);

                return d == LineDiff.TOO_FAR ? -1 : d;
            }, false);
        });
    }

    /** Marks a file that is not counted (binary or too large): no measured text holds a NUL byte, so none equals it. */
    private static final String SKIPPED = "\0skipped";

    /**
     * The text of {@code path} at {@code commit}: {@link #SKIPPED} for a binary or oversized file, null when TFS did
     * not answer 200 with content.
     */
    private static Future<String> content(LiveContext ctx, String repoId, String path, String commit)
    {
        Map<String, String> query = new LinkedHashMap<>();

        query.put("path", path);
        query.put("versionDescriptor.version", commit);
        query.put("versionDescriptor.versionType", "commit");
        query.put("includeContent", "true");

        return TfsConnector.get(ctx, TfsConnector.project(ctx) + "/_apis/git/repositories/" + TfsConnector.encode(repoId)
                + "/items", query).map(res ->
        {
            if (res.getInteger("status") != 200 || !(res.getValue("body") instanceof JsonObject body))
            {
                return null;
            }

            if (body.getJsonObject("contentMetadata", new JsonObject()).getBoolean("isBinary", false))
            {
                return SKIPPED;
            }

            String text = body.getString("content");

            if (text == null)
            {
                return null;
            }

            if (text.length() > MAX_FILE_BYTES || text.indexOf('\0') >= 0)
            {
                return SKIPPED;
            }

            return text;
        });
    }
}
