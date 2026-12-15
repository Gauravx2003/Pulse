#!/usr/bin/env node
// Aggregates results/<config>/run-<n>/ into results/summary.csv (one row per config × run × phase) and
// results/aggregate.json (median, min and max across runs per config and phase). Usage: node analyze.mjs
import fs from 'node:fs';
import path from 'node:path';

const root = path.join(path.dirname(new URL(import.meta.url).pathname), 'results');
const CONFIGS = { A: 1, B: 2, C: 4, D: 8 };
const rows = [];

for (const config of Object.keys(CONFIGS)) {
  const dir = path.join(root, config);
  if (!fs.existsSync(dir)) continue;
  for (const run of fs.readdirSync(dir).filter(d => d.startsWith('run-')).sort()) {
    const f = path.join(dir, run, 'summary.json');
    if (!fs.existsSync(f)) { console.warn(`skip ${config}/${run}: no summary.json`); continue; }
    const s = JSON.parse(fs.readFileSync(f, 'utf8'));
    const gc = jfrGc(path.join(dir, run, 'jfr-gc.json'));
    for (const p of s.phases) rows.push(row(config, run, p, gc));
  }
}

function jfrGc(file) {
  if (!fs.existsSync(file)) return null;
  const events = JSON.parse(fs.readFileSync(file, 'utf8')).recording?.events ?? [];
  const sec = d => typeof d === 'string' ? parseFloat(d) * (d.endsWith('ms') ? 1e-3 : d.endsWith('us') ? 1e-6 : d.endsWith('ns') ? 1e-9 : 1) : 0;
  const organic = events.filter(e => !String(e.values.cause).includes('System.gc'));
  return { organicGcCount: organic.length, organicPauseMs: +(organic.reduce((t, e) => t + sec(e.values.sumOfPauses), 0) * 1000).toFixed(2),
    forcedGcCount: events.length - organic.length };
}

function row(config, run, p, gc) {
  const t = p.calcTotals ?? {};
  const top = (t.topHits ?? 0) + (t.topMisses ?? 0) + (t.topCoalesced ?? 0);
  const all = top + (t.nestedHits ?? 0) + (t.nestedMisses ?? 0) + (t.nestedCoalesced ?? 0);
  const http = p.calc.filter(c => c.owner.startsWith('http'));
  const reqs = http.map(c => c.requests);
  const fair = reqs.reduce((a, b) => a + b, 0) / Math.max(1, http.length);
  const r = {
    config, httpInstances: CONFIGS[config], run, phase: p.name,
    requests: p.load?.requests ?? '', errors: p.load?.errors ?? '', throughputRps: p.load?.throughputRps ?? '',
    latAvgMs: p.load?.latencyMs.avg ?? '', latP50Ms: p.load?.latencyMs.p50 ?? '', latP95Ms: p.load?.latencyMs.p95 ?? '',
    latP99Ms: p.load?.latencyMs.p99 ?? '',
    // smallest HTTP instance's share of the fair share (1.0 = perfectly even); load phases only
    distMinShare: p.load && fair > 0 ? +(Math.min(...reqs) / fair).toFixed(3) : '',
    calcInstances: p.calc.length,
    totalEntries: p.overlap?.totalEntries ?? '', uniqueKeys: p.overlap?.uniqueKeys ?? '', duplicateEntries: p.overlap?.duplicateEntries ?? '',
    duplicationPct: p.overlap?.duplicationPct ?? '', schedulerEntries: p.overlap?.schedulerEntries ?? '',
    httpSchedulerShared: p.overlap?.httpSchedulerShared ?? '',
    topCalls: top, topHitRatePct: top ? +(100 * t.topHits / top).toFixed(2) : '',
    allCalls: all, allHitRatePct: all ? +(100 * ((t.topHits ?? 0) + (t.nestedHits ?? 0)) / all).toFixed(2) : '',
    coalesced: (t.topCoalesced ?? 0) + (t.nestedCoalesced ?? 0), misses: (t.topMisses ?? 0) + (t.nestedMisses ?? 0),
    formulaExecutions: t.executions ?? 0, snapshotServed: t.snapshotServed ?? 0, failures: t.failures ?? 0,
    calcQueries: t.calcQueries ?? 0, dbXactCommit: p.db?.xact_commit ?? '', dbTupReturned: p.db?.tup_returned ?? '',
    invalidations: t.invalidations ?? 0, invalidatedEntries: t.invalidatedEntries ?? 0,
    invalidationMs: +((t.invalidationNanos ?? 0) / 1e6).toFixed(3),
    evalMsTotal: +((t.evalNanos ?? 0) / 1e6).toFixed(1),
    heapAfterGcKb: p.heapAfterGc?.usedKb ?? '',
    retainedTotalKb: p.retained?.totalKb ?? '', retainedNoiseKb: p.retained?.noiseControlKb ?? '',
    retainedHttpKb: p.retained ? Object.entries(p.retained.perInstanceKb).filter(([o]) => o.startsWith('http')).reduce((a, [, v]) => a + v, 0) : '',
    retainedSchedulerKb: p.retained?.perInstanceKb?.scheduler ?? '',
    retainedPerHttpInstanceKb: p.retained ? Object.entries(p.retained.perInstanceKb).filter(([o]) => o.startsWith('http')).map(([, v]) => v).join('/') : '',
    ygc: p.gc?.ygc ?? '', ygcMs: p.gc ? +(p.gc.ygcSec * 1000).toFixed(1) : '',
    runOrganicGcCount: gc?.organicGcCount ?? '', runOrganicGcPauseMs: gc?.organicPauseMs ?? '',
  };
  return r;
}

if (rows.length === 0) { console.error('no results'); process.exit(1); }
const cols = Object.keys(rows[0]);
fs.writeFileSync(path.join(root, 'summary.csv'), [cols.join(','), ...rows.map(r => cols.map(c => r[c]).join(','))].join('\n') + '\n');

// median / min / max across runs per config and phase, numeric columns only
const agg = {};
for (const r of rows) {
  const k = `${r.config}|${r.phase}`;
  agg[k] ??= { config: r.config, httpInstances: r.httpInstances, phase: r.phase, runs: 0, values: {} };
  agg[k].runs++;
  for (const c of cols) if (typeof r[c] === 'number' && !['httpInstances'].includes(c)) (agg[k].values[c] ??= []).push(r[c]);
}
const med = v => { const s = [...v].sort((a, b) => a - b), m = s.length >> 1; return s.length % 2 ? s[m] : +((s[m - 1] + s[m]) / 2).toFixed(3); };
const out = Object.values(agg).map(a => ({ config: a.config, httpInstances: a.httpInstances, phase: a.phase, runs: a.runs,
  median: Object.fromEntries(Object.entries(a.values).map(([c, v]) => [c, med(v)])),
  min: Object.fromEntries(Object.entries(a.values).map(([c, v]) => [c, Math.min(...v)])),
  max: Object.fromEntries(Object.entries(a.values).map(([c, v]) => [c, Math.max(...v)])) }));
fs.writeFileSync(path.join(root, 'aggregate.json'), JSON.stringify(out, null, 1));

const invalid = rows.filter(r => r.distMinShare !== '' && r.distMinShare < 0.5);
console.log(`${rows.length} rows from ${new Set(rows.map(r => r.config + r.run)).size} runs -> results/summary.csv, results/aggregate.json`);
if (invalid.length) console.log('UNEVEN DISTRIBUTION (min share < 0.5):', invalid.map(r => `${r.config}/${r.run}/${r.phase}=${r.distMinShare}`).join(' '));
