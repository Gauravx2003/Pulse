package com.pulse.modules.connectors.tfs;

import java.util.ArrayList;
import java.util.List;

/**
 * The number of lines added plus removed between two texts (change tfs-live-connector, design.md decision 3): the
 * length of the shortest edit script of Myers' O((N+M)D) algorithm over lines. Only the count is computed, never
 * the script, so memory is O(D). Pure and CPU-bound: {@link PrSizer} runs it in {@code executeBlocking}.
 *
 * <p>Each comparison is bounded by {@code maxEdits}: a pair needing more edits than that returns {@link #TOO_FAR}
 * instead of spending unbounded time on it, and the caller counts the file as approximate.
 */
final class LineDiff
{
    /** The answer of {@link #distance} for a pair over the bound. */
    static final int TOO_FAR = -1;

    private LineDiff()
    {
    }

    /** The text's lines: split on {@code \n} ({@code \r\n} counts as one), a final newline ends the last line. */
    static String[] lines(String text)
    {
        if (text == null || text.isEmpty())
        {
            return new String[0];
        }

        List<String> out = new ArrayList<>();

        int start = 0;

        for (int i = 0; i < text.length(); i++)
        {
            if (text.charAt(i) == '\n')
            {
                int end = i > start && text.charAt(i - 1) == '\r' ? i - 1 : i;

                out.add(text.substring(start, end));

                start = i + 1;
            }
        }

        if (start < text.length())
        {
            out.add(text.substring(start));
        }

        return out.toArray(String[]::new);
    }

    /** Lines added plus lines removed from {@code before} to {@code after}, or {@link #TOO_FAR} over {@code maxEdits}. */
    static int distance(String before, String after, int maxEdits)
    {
        return distance(lines(before), lines(after), maxEdits);
    }

    /** Myers' forward search for the smallest D, the edit-script length, up to {@code maxEdits}. */
    static int distance(String[] a, String[] b, int maxEdits)
    {
        int n = a.length;

        int m = b.length;

        // common prefix and suffix cost nothing and shrink the search
        int lo = 0;

        while (lo < n && lo < m && a[lo].equals(b[lo]))
        {
            lo++;
        }

        int hiA = n;

        int hiB = m;

        while (hiA > lo && hiB > lo && a[hiA - 1].equals(b[hiB - 1]))
        {
            hiA--;
            hiB--;
        }

        int na = hiA - lo;

        int nb = hiB - lo;

        if (na == 0 || nb == 0)
        {
            int d = na + nb;

            return d > maxEdits ? TOO_FAR : d;
        }

        int max = Math.min(na + nb, maxEdits);

        int offset = max + 1;

        int[] v = new int[2 * max + 3];

        for (int d = 0; d <= max; d++)
        {
            for (int k = -d; k <= d; k += 2)
            {
                int x = k == -d || (k != d && v[offset + k - 1] < v[offset + k + 1])
                        ? v[offset + k + 1]
                        : v[offset + k - 1] + 1;

                int y = x - k;

                while (x < na && y < nb && a[lo + x].equals(b[lo + y]))
                {
                    x++;
                    y++;
                }

                v[offset + k] = x;

                if (x >= na && y >= nb)
                {
                    return d;
                }
            }
        }

        return TOO_FAR;
    }
}
