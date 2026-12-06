package com.pulse.modules.connectors.tfs;

import io.vertx.core.json.JsonObject;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * Reads a TFS fixture body from {@code live-fixtures/tfs/} on the test classpath, as {@link TfsConnector#get} hands an
 * answer to the reader and mapper: its null members dropped ({@link TfsConnector#withoutNulls}).
 */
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

            JsonObject body = new JsonObject(new String(in.readAllBytes(), StandardCharsets.UTF_8));

            TfsConnector.withoutNulls(body);

            return body;
        }
        catch (IOException e)
        {
            throw new IllegalStateException(e);
        }
    }
}
