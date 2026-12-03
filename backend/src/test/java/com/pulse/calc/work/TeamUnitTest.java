package com.pulse.calc.work;

import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A person's delivery unit in the team views: the metrics' own, or, for a closed period frozen before the metrics
 * carried a unit, story points only when some were committed.
 */
class TeamUnitTest
{
    @Test
    void theMetricsUnitWins()
    {
        assertEquals("issues", TeamFormulas.unitOf(new JsonObject().put("unit", "issues").put("com", 5)));
        assertEquals("SP", TeamFormulas.unitOf(new JsonObject().put("unit", "SP").put("com", 0)));
    }

    @Test
    void anOldSnapshotWithoutAUnitIsInIssuesUnlessStoryPointsWereCommitted()
    {
        assertEquals("issues", TeamFormulas.unitOf(new JsonObject().put("com", 0.0)), "nothing committed: never Story points 0 / 0");
        assertEquals("SP", TeamFormulas.unitOf(new JsonObject().put("com", 8.0)));
        assertEquals("issues", TeamFormulas.unitOf(null));
    }
}
