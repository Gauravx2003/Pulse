#!/usr/bin/env node
// Runs every benchmark phase against one started bench JVM and writes the raw results of one run.
// Usage: node bench.mjs --port 8098 --pid <jvm pid> --out <run dir> --config A --run 1
// Env: BENCH_EMAIL / BENCH_PASSWORD (demo admin), PGHOST PGPORT PGUSER PGPASSWORD, BENCH_DB.
// Credentials are read from the environment and never written to results.
import http from 'node:http';
import fs from 'node:fs';
import path from 'node:path';
import { execFileSync } from 'node:child_process';

const args = Object.fromEntries(process.argv.slice(2).reduce((acc, a, i, all) =>
  (a.startsWith('--') ? [...acc, [a.slice(2), all[i + 1]]] : acc), []));
const PORT = Number(args.port ?? 8098);
const PID = String(args.pid);
const OUT = args.out;
const CONCURRENCY = Number(process.env.BENCH_CONCURRENCY ?? 32);
const S1_REQUESTS = Number(process.env.BENCH_S1_REQUESTS ?? 2000);
const S2_REQUESTS = Number(process.env.BENCH_S2_REQUESTS ?? 6000);
const SEED = Number(process.env.BENCH_SEED ?? 20261214);
const EMAIL = process.env.BENCH_EMAIL ?? 'hr@pulse.demo';
const PASSWORD = process.env.BENCH_PASSWORD ?? 'demo123';
const DB = process.env.BENCH_DB ?? 'pulse_bench_run';
const PG_IDLE_FLUSH_MS = 11_000; // PG16 flushes an idle backend's stats at most every 10 s

fs.mkdirSync(OUT, { recursive: true });
const log = (...m) => console.log(new Date().toISOString().slice(11, 19), ...m);
const write = (name, data) => fs.writeFileSync(path.join(OUT, name), typeof data === 'string' ? data : JSON.stringify(data, null, 1));
const sleep = ms => new Promise(r => setTimeout(r, ms));

// ------------------------------------------------------------------ http

const agent = new http.Agent({ keepAlive: true, maxSockets: CONCURRENCY });
let cookie = '';

function request(method, p, body) {
  return new Promise((resolve, reject) => {
    const data = body ? JSON.stringify(body) : null;
    const started = process.hrtime.bigint();
    const req = http.request({ host: '127.0.0.1', port: PORT, method, path: p, agent,
      headers: { ...(cookie ? { Cookie: cookie } : {}), ...(data ? { 'Content-Type': 'application/json', 'Content-Length': Buffer.byteLength(data) } : {}) } },
    res => {
      const chunks = [];
      res.on('data', c => chunks.push(c));
      res.on('end', () => {
        const ms = Number(process.hrtime.bigint() - started) / 1e6;
        const text = Buffer.concat(chunks).toString();
        let json = null;
        try { json = text ? JSON.parse(text) : null; } catch { /* not json */ }
        resolve({ status: res.statusCode, ms, json, headers: res.headers });
      });
    });
    req.on('error', reject);
    req.setTimeout(600_000, () => req.destroy(new Error('timeout ' + p)));
    if (data) req.write(data);
    req.end();
  });
}

const benchGet = async p => (await request('GET', '/__bench/' + p)).json;
const benchPost = async p => {
  const r = await request('POST', '/__bench/' + p);
  if (r.status !== 200) throw new Error(`bench ${p}: ${r.status} ${JSON.stringify(r.json)}`);
  return r.json;
};

// ------------------------------------------------------------------ JVM, DB

const jcmd = (...a) => execFileSync('jcmd', [PID, ...a], { encoding: 'utf8', maxBuffer: 64 << 20 });

function heapUsedKb() {
  const out = jcmd('GC.heap_info');
  const m = out.match(/total (\d+)K, used (\d+)K/);
  if (!m) throw new Error('cannot parse GC.heap_info: ' + out.slice(0, 200));
  return Number(m[2]);
}

/** Median of five full GCs (System.gc is a full STW collection under G1 by default). */
function heapAfterGc() {
  const v = [];
  for (let i = 0; i < 5; i++) { jcmd('GC.run'); v.push(heapUsedKb()); }
  const samplesKb = [...v];
  v.sort((a, b) => a - b);
  return { usedKb: v[2], samplesKb };
}

function jstat() {
  const out = execFileSync('jstat', ['-gc', PID], { encoding: 'utf8' }).trim().split('\n');
  const keys = out[0].trim().split(/\s+/), vals = out[1].trim().split(/\s+/).map(Number);
  return Object.fromEntries(keys.map((k, i) => [k, vals[i]]));
}

async function pgstat() {
  await sleep(PG_IDLE_FLUSH_MS);
  const out = execFileSync('psql', ['-d', 'postgres', '-tAc',
    `SELECT xact_commit, xact_rollback, tup_returned, tup_fetched, tup_inserted, tup_updated, tup_deleted FROM pg_stat_database WHERE datname = '${DB}'`],
  { encoding: 'utf8' }).trim().split('|').map(Number);
  const [xact_commit, xact_rollback, tup_returned, tup_fetched, tup_inserted, tup_updated, tup_deleted] = out;
  return { xact_commit, xact_rollback, tup_returned, tup_fetched, tup_inserted, tup_updated, tup_deleted };
}

const diff = (a, b) => Object.fromEntries(Object.keys(b).filter(k => typeof b[k] === 'number').map(k => [k, +(b[k] - (a[k] ?? 0)).toFixed(3)]));

function statsDelta(before, after) {
  return after.map(s => {
    const b = before.find(x => x.owner === s.owner) ?? {};
    const d = { owner: s.owner, entries: s.entries, snapshotEntries: s.snapshotEntries };
    for (const [k, v] of Object.entries(s)) {
      if (typeof v === 'number' && !['id', 'entries', 'snapshotEntries'].includes(k)) d[k] = v - (b[k] ?? 0);
      if (Array.isArray(v)) d[k] = v.map((x, i) => x - ((b[k] ?? [])[i] ?? 0));
    }
    return d;
  });
}

// ------------------------------------------------------------------ overlap

function overlap(keysByOwner) {
  const owners = keysByOwner.map(o => o.owner);
  const count = new Map();
  let total = 0;
  for (const o of keysByOwner) for (const k of o.keys) { total++; count.set(k, (count.get(k) ?? 0) + 1); }
  const unique = count.size;
  const http = new Set(keysByOwner.filter(o => o.owner.startsWith('http')).flatMap(o => o.keys));
  const sched = new Set(keysByOwner.find(o => o.owner === 'scheduler')?.keys ?? []);
  const httpSchedShared = [...sched].filter(k => http.has(k)).length;
  const byFormula = {};
  for (const [k, n] of count) {
    const f = k.slice(0, k.lastIndexOf(':'));
    byFormula[f] ??= { unique: 0, entries: 0 };
    byFormula[f].unique++; byFormula[f].entries += n;
  }
  return {
    owners, entriesPerOwner: Object.fromEntries(keysByOwner.map(o => [o.owner, o.keys.length])),
    totalEntries: total, uniqueKeys: unique, duplicateEntries: total - unique,
    duplicationPct: total ? +(100 * (total - unique) / total).toFixed(2) : 0,
    keysInMoreThanOneInstance: [...count.values()].filter(n => n > 1).length,
    httpUnique: http.size, schedulerEntries: sched.size, httpSchedulerShared: httpSchedShared,
    topDuplicatedFormulas: Object.entries(byFormula).map(([f, v]) => ({ formula: f, ...v, duplicates: v.entries - v.unique }))
      .sort((a, b) => b.duplicates - a.duplicates).slice(0, 15),
  };
}

// ------------------------------------------------------------------ workload

function rng(seed) { // mulberry32
  let a = seed >>> 0;
  return () => { a = (a + 0x6D2B79F5) >>> 0; let t = a; t = Math.imul(t ^ (t >>> 15), t | 1); t ^= t + Math.imul(t ^ (t >>> 7), t | 61); return ((t ^ (t >>> 14)) >>> 0) / 4294967296; };
}
function shuffled(list, seed) {
  const r = rng(seed), a = [...list];
  for (let i = a.length - 1; i > 0; i--) { const j = Math.floor(r() * (i + 1)); [a[i], a[j]] = [a[j], a[i]]; }
  return a;
}
function fill(list, n, seed) {
  const out = [];
  for (let round = 0; out.length < n; round++) out.push(...shuffled(list, seed + round));
  return out.slice(0, n);
}

const latencyRows = ['phase,seq,endpoint,status,ms'];

async function drive(phase, items) {
  let next = 0, errors = 0;
  const lat = [];
  const started = process.hrtime.bigint();
  async function worker() {
    while (next < items.length) {
      const i = next++, it = items[i];
      let r;
      try { r = await request('GET', it.path); } catch (e) { r = { status: 0, ms: 0 }; }
      if (r.status !== 200) errors++;
      lat.push(r.ms);
      latencyRows.push(`${phase},${i},${it.endpoint},${r.status},${r.ms.toFixed(3)}`);
    }
  }
  await Promise.all(Array.from({ length: CONCURRENCY }, worker));
  const secs = Number(process.hrtime.bigint() - started) / 1e9;
  lat.sort((a, b) => a - b);
  const pct = p => +lat[Math.min(lat.length - 1, Math.ceil(p / 100 * lat.length) - 1)].toFixed(3);
  return { phase, requests: items.length, errors, seconds: +secs.toFixed(3), throughputRps: +(items.length / secs).toFixed(1),
    latencyMs: { avg: +(lat.reduce((a, b) => a + b, 0) / lat.length).toFixed(3), p50: pct(50), p95: pct(95), p99: pct(99), max: pct(100) } };
}

// ------------------------------------------------------------------ phases

const phases = [];
let lastStats, lastPg, lastJstat;

async function mark() { lastStats = await benchGet('stats'); lastPg = await pgstat(); lastJstat = jstat(); }

/** Ends a phase: counter, DB and GC deltas since the last mark, then (optionally) keys and heap. */
async function snapshot(name, load, { keys = false, heap = false, retained = false } = {}) {
  const stats = await benchGet('stats');
  const pg = await pgstat();
  const js = jstat();
  const rec = { name, load, calc: statsDelta(lastStats, stats), entriesNow: Object.fromEntries(stats.map(s => [s.owner, s.entries])),
    db: diff(lastPg, pg), gc: { ygc: js.YGC - lastJstat.YGC, ygcSec: +(js.YGCT - lastJstat.YGCT).toFixed(4), fgc: js.FGC - lastJstat.FGC,
      fgcSec: +(js.FGCT - lastJstat.FGCT).toFixed(4), note: 'excludes the forced GCs of heap measurement' } };
  rec.calcTotals = rec.calc.reduce((t, s) => { for (const [k, v] of Object.entries(s)) if (typeof v === 'number') t[k] = (t[k] ?? 0) + v; return t; }, {});
  if (keys) { const k = await benchGet('keys'); write(`keys-${name}.json`, k); rec.overlap = overlap(k); }
  if (heap) rec.heapAfterGc = heapAfterGc();
  if (retained) rec.retained = await retainedByInstance(stats.map(s => s.owner));
  phases.push(rec);
  write('phases.json', phases);
  log(name, load ? `${load.requests} req ${load.throughputRps} rps p95 ${load.latencyMs.p95} ms err ${load.errors}` : '',
    rec.overlap ? `entries ${rec.overlap.totalEntries} unique ${rec.overlap.uniqueKeys} dup ${rec.overlap.duplicationPct}%` : '',
    rec.heapAfterGc ? `heap ${rec.heapAfterGc.usedKb} KB` : '');
  await mark();
  return rec;
}

/** Differential retained heap: clear one instance at a time; the drop in used heap after GC is what it alone retained. */
async function retainedByInstance(owners) {
  const out = { method: 'used-after-full-GC before minus after invalidate(ALL) of one instance; median of 5 GCs', perInstanceKb: {} };
  let before = heapAfterGc().usedKb;
  // noise control: the same measurement with nothing cleared in between
  const control = heapAfterGc().usedKb;
  out.noiseControlKb = before - control;
  before = control;
  out.beforeKb = before;
  for (const o of owners) {
    await benchPost('clear?owner=' + encodeURIComponent(o));
    const after = heapAfterGc().usedKb;
    out.perInstanceKb[o] = before - after;
    before = after;
  }
  out.afterAllKb = before;
  out.totalKb = out.beforeKb - out.afterAllKb;
  return out;
}

// ------------------------------------------------------------------ main

const TEMPLATES = [
  { endpoint: 'work.overview', person: true, path: '/api/v1/work/people/{id}/overview?period={p}' },
  { endpoint: 'effort.person', person: true, path: '/api/v1/effort/people/{id}?period={p}' },
  { endpoint: 'attendance.person', person: true, path: '/api/v1/attendance/people/{id}?period={p}' },
  { endpoint: 'culture.person', person: true, path: '/api/v1/culture/people/{id}?period={p}' },
  { endpoint: 'bugs.person', person: true, path: '/api/v1/bugs/people/{id}?period={p}' },
  { endpoint: 'prs.person', person: true, path: '/api/v1/pull_requests/people/{id}?period={p}' },
  { endpoint: 'roadmap.person', person: true, path: '/api/v1/roadmap/people/{id}?period={p}' },
  { endpoint: 'reviews.performance', person: true, path: '/api/v1/reviews/performance/people/{id}?period={p}' },
  { endpoint: 'effort.team', person: false, path: '/api/v1/effort/team?period={p}' },
  { endpoint: 'utilization.team', person: false, path: '/api/v1/utilization/team?period={p}' },
  { endpoint: 'bugs.team', person: false, path: '/api/v1/bugs/team?period={p}' },
  { endpoint: 'attendance.team', person: false, path: '/api/v1/attendance/team?period={p}' },
];
const SCHEDULER_JOBS = (process.env.BENCH_SCHEDULER_JOBS ?? 'effort.detect-extra,work.jira-hygiene-refresh').split(',');

async function main() {
  const t0 = Date.now();
  // P0: cold, straight after start, before any request
  lastStats = await benchGet('stats'); lastPg = await pgstat(); lastJstat = jstat();
  await snapshot('P0-cold-start', null, { keys: true, heap: true });
  write('class-histogram-cold.txt', jcmd('GC.class_histogram').split('\n').slice(0, 80).join('\n'));

  // sign in (password from env; nothing about it is written)
  const login = await request('POST', '/api/v1/auth/login', { email: EMAIL, password: PASSWORD });
  if (login.status !== 200) throw new Error('sign-in failed: ' + login.status);
  cookie = String(login.headers['set-cookie']).split(';')[0];

  // discovery: periods and people; the smoke matrix keeps only combinations that answer 200
  const periodsRes = (await request('GET', '/api/v1/periods')).json;
  const people = (await request('GET', '/api/v1/people')).json;
  write('discovery-raw.json', { periods: periodsRes, peopleCount: (people.items ?? people).length });
  const periods = choosePeriods(periodsRes);
  const ids = (people.items ?? people).map(p => p.id).filter(Boolean).sort();
  log('periods', periods.join(' '), 'people', ids.length);

  const combos = [];
  for (const t of TEMPLATES) for (const p of periods) for (const id of (t.person ? ids : [null]))
    combos.push({ endpoint: t.endpoint, period: p, person: id, path: t.path.replace('{id}', id).replace('{p}', encodeURIComponent(p)) });
  const smokeStats0 = await benchGet('stats');
  const smoke = [];
  for (let i = 0; i < combos.length; i += CONCURRENCY) {
    const part = combos.slice(i, i + CONCURRENCY);
    const res = await Promise.all(part.map(c => request('GET', c.path)));
    res.forEach((r, j) => smoke.push({ ...part[j], status: r.status }));
  }
  const valid = smoke.filter(s => s.status === 200);
  const smokeCalc = statsDelta(smokeStats0, await benchGet('stats')).reduce((n, s) => n + s.topHits + s.topMisses + s.topCoalesced, 0);
  const byEndpoint = {};
  for (const s of smoke) { byEndpoint[s.endpoint] ??= {}; byEndpoint[s.endpoint][s.status] = (byEndpoint[s.endpoint][s.status] ?? 0) + 1; }
  write('workload.json', { periods, people: ids.length, smokeStatusByEndpoint: byEndpoint, smokeTopLevelCalcCalls: smokeCalc,
    validCombos: valid.length, valid: valid.map(({ endpoint, period, person, path }) => ({ endpoint, period, person, path })) });
  log('smoke', JSON.stringify(byEndpoint), 'valid', valid.length);
  if (valid.length === 0) throw new Error('no valid request in the smoke matrix');

  // reset to empty caches: from here every scenario starts cold and JIT-warm
  await benchPost('clear?owner=all');
  await mark();
  await snapshot('P0-cold-warmjit', null, { keys: true, heap: true });

  // S1: the same keys over and over
  const s1Person = mostCovered(valid);
  const s1Period = periods[0];
  const s1Set = valid.filter(v => v.period === s1Period && (v.person === s1Person || v.person === null));
  await snapshot('S1-repeated', await drive('S1', fill(s1Set, S1_REQUESTS, SEED)), { keys: true, heap: true, retained: true });

  // S2: mixed screens over every person and period (retained measurement leaves the caches empty)
  await snapshot('S2-mixed', await drive('S2', fill(valid, S2_REQUESTS, SEED + 1000)), { keys: true, heap: true, retained: true });
  write('class-histogram-after-S2.txt', jcmd('GC.class_histogram').split('\n').slice(0, 80).join('\n'));

  // S3: scheduler-side jobs on the scheduler verticle, then one pass of every screen on HTTP
  const jobs = {};
  for (const j of SCHEDULER_JOBS) {
    const r = await request('POST', '/__bench/scheduler/run?job=' + encodeURIComponent(j));
    jobs[j] = { status: r.status, ms: +r.ms.toFixed(1), result: r.json?.status ?? null };
  }
  await snapshot('S3a-scheduler-jobs', null, { keys: true });
  phases.at(-1).jobs = jobs;
  await snapshot('S3b-http-pass', await drive('S3', shuffled(valid, SEED + 2000)), { keys: true, heap: true, retained: true });

  // S4: invalidation, measured on its own
  await snapshot('S4a-warmup-pass', await drive('S4a', shuffled(valid, SEED + 3000)));
  await snapshot('S4b-warm-pass', await drive('S4b', shuffled(valid, SEED + 3001)), { keys: true });
  await benchPost('publish?topics=work.extraItems'); await sleep(1000);
  await snapshot('S4c-invalidate-topic', null, { keys: true });
  await snapshot('S4d-rewarm-after-topic', await drive('S4d', shuffled(valid, SEED + 3002)));
  await benchPost('publish?topics=all'); await sleep(1000);
  await snapshot('S4e-invalidate-all', null, { keys: true });
  await snapshot('S4f-rewarm-after-all', await drive('S4f', shuffled(valid, SEED + 3003)));

  write('latency.csv', latencyRows.join('\n') + '\n');
  write('summary.json', { config: args.config, run: args.run, concurrency: CONCURRENCY, seed: SEED, wallSeconds: (Date.now() - t0) / 1000, phases });
  log('done in', ((Date.now() - t0) / 1000).toFixed(0), 's');
}

/** Live sprint, closed sprint, live quarter, closed quarter, as the /periods answer names them. */
function choosePeriods(res) {
  write('periods-shape.json', Object.keys(res ?? {}));
  if (process.env.BENCH_PERIODS) return process.env.BENCH_PERIODS.split(',');
  // /periods lists sprints and months only; quarters are derived from "today" (calc accepts q:YYYY-Qn)
  const sprints = res.sprints ?? [];
  const today = new Date(res.today + 'T00:00:00Z');
  const q = Math.floor(today.getUTCMonth() / 3) + 1, y = today.getUTCFullYear();
  const prevQ = q === 1 ? `q:${y - 1}-Q4` : `q:${y}-Q${q - 1}`;
  const chosen = [sprints.find(s => s.live)?.key, sprints.find(s => !s.live)?.key, `q:${y}-Q${q}`, prevQ,
    `m:${res.today.slice(0, 7)}`].filter(Boolean);
  if (chosen.length === 0) throw new Error('cannot pick periods from /periods: ' + JSON.stringify(res).slice(0, 300));
  return [...new Set(chosen)];
}

function mostCovered(valid) {
  const n = new Map();
  for (const v of valid) if (v.person) n.set(v.person, (n.get(v.person) ?? 0) + 1);
  return [...n.entries()].sort((a, b) => b[1] - a[1] || a[0].localeCompare(b[0]))[0]?.[0] ?? null;
}

main().catch(e => { console.error('BENCH FAILED', e); write('error.txt', String(e.stack ?? e)); process.exit(1); });
