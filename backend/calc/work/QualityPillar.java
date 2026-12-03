package com.pulse.calc.work;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;

import java.time.LocalDate;
import java.util.List;
import java.util.Set;

/**
 * The Quality pillar from bugs (change bugs-support-live-redesign, design.md decision 7, spec
 * platform/calculation-engine "Quality pillar from bugs"): the average of a personal score, the reopen rate of
 * the bugs the person fixed in the quarter, and a team score, the share of the team's bugs reported in the
 * quarter that reached production. Each rate is banded 1–5 by rule {@code quality} (lower is better). A person
 * who fixed no bugs gets the team score alone.
 *
 * <p>A bug is {@code {assigneeId, fixedById, fixed, status, environment, reopenCount, reportedOn, resolvedOn}}.
 */
public final class QualityPillar
{
    /** Rule {@code quality} defaults: reopen-rate and escape-rate bands, in % for scores 5, 4, 3 and 2. */
    public static final List<Double> REOPEN_BANDS = List.of(3d, 7d, 12d, 20d);

    public static final List<Double> ESCAPE_BANDS = List.of(5d, 10d, 20d, 30d);

    private QualityPillar()
    {
    }

    /**
     * {@code {score, personal: {rate, of, reopened, band, notApplicable}, team: {rate, of, prod, band}}}, or null
     * when the team has no bug reported in the quarter (the seeded Quality value then stays).
     *
     * @param personId the person
     * @param team     the person and their teammates (ids)
     * @param bugs     bugs assigned to or fixed by someone on the team
     * @param rules    rule {@code quality}: {@code {reopenBands, escapeBands}}; missing bands read their default
     */
    public static JsonObject of(String personId, Set<String> team, List<JsonObject> bugs, LocalDate from, LocalDate to,
                                JsonObject rules)
    {
        int reported = 0;

        int prod = 0;

        int fixed = 0;

        int reopened = 0;

        for (JsonObject bug : bugs)
        {
            boolean ours = team.contains(bug.getString("assigneeId")) || team.contains(bug.getString("fixedById"));

            if (ours && within(bug.getString("reportedOn"), from, to))
            {
                reported++;

                prod += "Production".equals(bug.getString("environment")) ? 1 : 0;
            }

            if (isFixed(bug) && personId.equals(bug.getString("fixedById")) && within(bug.getString("resolvedOn"), from, to))
            {
                fixed++;

                reopened += bug.getValue("reopenCount") instanceof Number n && n.intValue() > 0 ? 1 : 0;
            }
        }

        if (reported == 0)
        {
            return null;
        }

        JsonObject quality = rules == null ? new JsonObject() : rules;

        double escapeRate = prod * 100.0 / reported;

        int teamBand = band(escapeRate, bands(quality.getJsonArray("escapeBands"), ESCAPE_BANDS));

        JsonObject teamHalf = new JsonObject().put("rate", round1(escapeRate)).put("of", reported).put("prod", prod).put("band", teamBand);

        JsonObject personal = new JsonObject().put("of", fixed).put("reopened", reopened);

        double score;

        if (fixed == 0)
        {
            personal.putNull("rate").putNull("band").put("notApplicable", true);

            score = teamBand;
        }
        else
        {
            double reopenRate = reopened * 100.0 / fixed;

            int personalBand = band(reopenRate, bands(quality.getJsonArray("reopenBands"), REOPEN_BANDS));

            personal.put("rate", round1(reopenRate)).put("band", personalBand).put("notApplicable", false);

            score = (personalBand + teamBand) / 2.0;
        }

        return new JsonObject().put("score", score).put("personal", personal).put("team", teamHalf);
    }

    /** Lower is better: at most {@code bands[0]} scores 5, at most {@code bands[1]} 4, ..., above {@code bands[3]} 1. */
    static int band(double rate, List<Double> bands)
    {
        for (int i = 0; i < bands.size(); i++)
        {
            if (rate <= bands.get(i))
            {
                return 5 - i;
            }
        }

        return 1;
    }

    private static List<Double> bands(JsonArray stored, List<Double> defaults)
    {
        if (stored == null || stored.size() != defaults.size())
        {
            return defaults;
        }

        return stored.stream().map(v -> v instanceof Number n ? n.doubleValue() : Double.NaN).toList();
    }

    private static boolean isFixed(JsonObject bug)
    {
        return "Resolved".equals(bug.getString("status")) && bug.getBoolean("fixed", false);
    }

    private static boolean within(String value, LocalDate from, LocalDate to)
    {
        if (value == null)
        {
            return false;
        }

        LocalDate day = LocalDate.parse(value.substring(0, 10));

        return !day.isBefore(from) && !day.isAfter(to);
    }

    private static double round1(double value)
    {
        return Math.round(value * 10) / 10.0;
    }
}
