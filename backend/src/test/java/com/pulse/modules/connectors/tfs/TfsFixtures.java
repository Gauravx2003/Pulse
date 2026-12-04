package com.pulse.modules.connectors.tfs;

import io.vertx.core.json.JsonObject;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/** Reads a TFS fixture body from {@code live-fixtures/tfs/} on the test classpath. */
final class TfsFixtures
{
    private TfsFixtures()
    {
    }

    static JsonObject json(String file)
    {
        String path = "live-fixtures/tfs/" + file;

        try (InputStream in = TfsFixtures.class.getClassLoader().getResourceAsStream(path))
        {
            if (in == null)
            {
                throw new IllegalStateException(path + " is not on the test classpath");
            }

            return new JsonObject(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
        catch (IOException e)
        {
            throw new IllegalStateException(e);
        }
    }
}
