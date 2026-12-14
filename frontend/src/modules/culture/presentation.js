// Presentation helpers for the Culture values screens. Every score and part comes from the server.

import { toneFor } from '@/kit/tones.js';

/** Badge tone of a 1–5 score, from the bands the server sends (`tones.score`, core.thresholds). */
export function scoreTone(score, bands) {
  return toneFor(score, bands);
}

export function fixed(value, digits = 1) {
  return value == null ? '—' : Number(value).toFixed(digits);
}

/**
 * The culture pillar (spec culture/culture-values "Eleven values and weights"): the weighted average of the value
 * scores, as the server's PerformanceIndex.cultureAvg. A value with no score yet (Moral & Ethics without a 360°,
 * Discipline without data) is left out and the weights of the others re-normalised to 100%.
 *
 * @param scores  11 scores in value order, null where there is none
 * @param weights 11 weights in percent (rule vw)
 * @param labels  11 value names, for the breakdown
 * @returns {{score, used, total, parts, missing}} or null with no score or no weights: `used` is the weight of the
 *          scored values, `parts` each scored value's {label, score, weight, share} (share: its re-normalised
 *          weight in percent), `missing` the names left out
 */
export function culturePillar(scores, weights, labels) {
  if (!Array.isArray(scores) || !Array.isArray(weights) || weights.length !== scores.length) {
    return null;
  }

  let used = 0;
  let sum = 0;

  const scored = [];
  const missing = [];

  scores.forEach((s, i) => {
    const w = Number(weights[i]) || 0;

    if (s == null || w === 0) {
      missing.push(labels?.[i] ?? String(i));

      return;
    }

    used += w;
    sum += s * w;
    scored.push({ label: labels?.[i] ?? String(i), score: s, weight: w });
  });

  if (used === 0) {
    return null;
  }

  return {
    score: sum / used,
    used,
    total: weights.reduce((t, w) => t + (Number(w) || 0), 0),
    parts: scored.map((p) => ({ ...p, share: (p.weight / used) * 100 })),
    missing,
  };
}

/** The hover text of a culture pillar: each value's score × its weight, and what was left out. */
export function pillarTooltip(pillar) {
  if (!pillar) {
    return '';
  }

  const lines = pillar.parts.map(
    (p) =>
      `${p.label}: ${p.score.toFixed(2)} × ${p.weight}%${pillar.used !== pillar.total ? ` (→ ${p.share.toFixed(1)}%)` : ''}`,
  );

  const head = `Weighted average of ${pillar.parts.length} value${pillar.parts.length === 1 ? '' : 's'}`;

  const tail = pillar.missing.length
    ? [`No score yet, left out: ${pillar.missing.join(', ')}. The other weights (${pillar.used}%) are re-normalised to 100%.`]
    : [];

  return [head, ...lines, ...tail].join('\n');
}

/** "≥ 5 → 5 · ≥ 4 → 4 …" for a parameter's four band thresholds. */
export function bandText(bands, higherIsBetter, unit = '') {
  if (!Array.isArray(bands) || bands.length !== 4) {
    return '';
  }

  const op = higherIsBetter ? '≥' : '≤';

  // a repeated threshold adds no band (a positive signal: ≥ 2 → 5 · ≥ 1 → 4)
  const steps = bands.map((b, i) => ({ b, score: 5 - i })).filter((s, i) => i === 0 || s.b !== bands[i - 1]);

  return steps.map((s) => `${op} ${s.b}${unit} → ${s.score}`).join(' · ') + ' · else 1';
}

/** The override score choices: 1.00 to 5.00 in steps of 0.25. */
export const OVERRIDE_SCORES = Array.from({ length: 17 }, (_, i) => {
  const v = 1 + i * 0.25;

  return { value: String(v), label: v.toFixed(2) };
});
