package com.pulse.modules.connectors.jira;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;

/** Lets tests of other packages build a record exactly as the Jira connector writes it. */
public final class JiraMapperAccess
{
    private JiraMapperAccess()
    {
    }

    /** {@link JiraMapper#sprintRecord} of a parsed sprint {@code {id, name, state, startDate, endDate, boardId}}. */
    public static JsonObject sprintRecord(JsonObject sprint)
    {
        return JiraMapper.sprintRecord(sprint);
    }

    /** {@link JiraConnector#batch(JsonObject, String, JsonArray)}: the normalized batch of search hits, as a sync writes it. */
    public static JsonObject batch(JsonObject config, String baseUrl, JsonArray issues)
    {
        return JiraConnector.batch(config, baseUrl, issues);
    }
}
