#!/usr/bin/env node
// Record and replay Azure DevOps Server (TFS) REST answers, so Pulse can sync TFS without the office network
// (working from home) and mapping changes can be tried with full syncs. No dependencies; Node 18+.
//
//   node scripts/tfs-replay.mjs record --target https://<tfs-host> [--port 8096] [--ca .pulse/tfs-trust.pem]
//   node scripts/tfs-replay.mjs replay [--port 8096]
//   node scripts/tfs-replay.mjs stats
//
// record  forwards every GET to --target (the collection URL's origin; the path, such as /Motadata/..., passes
//         through) and stores each answer under .pulse/tfs-cache/ (gitignored): 2xx, and 4xx other than 401, so a
//         test-runs 403 replays as the warning it was. The Authorization header (the PAT) is passed through and
//         never written. --ca adds the TFS server's self-signed certificate to Node's default authorities;
//         host-name checks stay on.
// replay  answers from the cache only and never opens a network connection. A request is matched by path and
//         sorted query without its time parameters (minTime, maxTime, searchCriteria.fromDate/toDate): they move
//         with the stored cursor and the clock, so every read, incremental or full, gets the recorded answer
//         (rows upsert, never duplicate). The recorded x-ms-continuationtoken header is sent back, so build
//         listing pages on as it did. Any miss answers 404 with the request in the message.
//
// The cache holds real TFS data (names, emails, commits, file contents of PRs): keep it on this machine, never
// commit or share it. scripts/replay.sh runs Pulse against this server on a copy of pulse_live.

import { createHash } from 'node:crypto';
import { existsSync, mkdirSync, readFileSync, readdirSync, writeFileSync } from 'node:fs';
import http from 'node:http';
import https from 'node:https';
import { dirname, join, resolve } from 'node:path';
import tls from 'node:tls';
import { fileURLToPath } from 'node:url';

const root = resolve(dirname(fileURLToPath(import.meta.url)), '..');
const cacheDir = process.env.TFS_CACHE_DIR ? resolve(process.env.TFS_CACHE_DIR) : join(root, '.pulse', 'tfs-cache');

const [mode, ...rest] = process.argv.slice(2);
const opts = {};
for (let i = 0; i < rest.length; i++) {
  const arg = rest[i];
  if (arg === '--target' || arg === '--port' || arg === '--ca') opts[arg.slice(2)] = rest[++i];
  else fail(`Unknown option: ${arg}`);
}

function fail(message) {
  console.error(message);
  console.error('Usage: tfs-replay.mjs record --target <tfs origin> [--port 8096] [--ca <pem>] | replay [--port 8096] | stats');
  process.exit(2);
}

/** Query parameters that follow the cursor or the clock: left out of the key. */
const TIME_PARAMS = new Set(['minTime', 'maxTime', 'searchCriteria.fromDate', 'searchCriteria.toDate', 'searchCriteria.minTime', 'searchCriteria.maxTime']);

/** Response headers the connector reads, stored with the answer. */
const KEPT_HEADERS = ['x-ms-continuationtoken'];

/** The cache key of a request: method, path and sorted query without the time parameters. */
function keyOf(method, url) {
  const params = [...url.searchParams.entries()]
    .filter(([name]) => !TIME_PARAMS.has(name))
    .sort(([a, x], [b, y]) => (a === b ? (x < y ? -1 : x > y ? 1 : 0) : a < b ? -1 : 1));
  const query = params.map(([n, v]) => `${n}=${v}`).join('&');
  const text = `${method} ${url.pathname}?${query}`;
  return { text, file: join(cacheDir, `${createHash('sha256').update(text).digest('hex').slice(0, 32)}.json`) };
}

function send(res, status, body, contentType = 'application/json; charset=utf-8', headers = {}) {
  res.writeHead(status, { ...headers, 'content-type': contentType });
  res.end(body);
}

/** Text bodies are stored as text, anything else (a binary file's content) as base64. */
function isText(contentType) {
  return /json|text|xml|javascript/i.test(contentType ?? '');
}

function replay(req, res) {
  const url = new URL(req.url, 'http://replay');
  const key = keyOf(req.method, url);

  if (existsSync(key.file)) {
    const hit = JSON.parse(readFileSync(key.file, 'utf8'));
    const body = hit.bodyBase64 !== undefined ? Buffer.from(hit.bodyBase64, 'base64') : hit.body;
    return send(res, hit.status, body, hit.contentType, hit.headers ?? {});
  }

  console.warn(`miss: ${key.text}`);
  return send(res, 404, JSON.stringify({ message: `Not in the TFS replay cache: ${key.text}` }));
}

let agent = null;

/** The HTTPS agent trusting Node's default authorities plus --ca; host names are still checked. */
function httpsAgent() {
  if (!agent) {
    const ca = [...tls.rootCertificates];
    if (opts.ca) {
      if (!existsSync(opts.ca)) fail(`No certificate file ${opts.ca}`);
      ca.push(readFileSync(opts.ca, 'utf8'));
    }
    agent = new https.Agent({ ca, keepAlive: true });
  }
  return agent;
}

function record(req, res) {
  const target = new URL(opts.target);
  const url = new URL(req.url, 'http://replay');
  const key = keyOf(req.method, url);

  if (req.method !== 'GET') {
    return send(res, 405, JSON.stringify({ message: 'The recorder forwards GET only' }));
  }

  const forward = new URL(url.pathname + url.search, target);

  // only what TFS needs; the Authorization header is forwarded, never stored or logged
  const headers = { accept: req.headers.accept ?? 'application/json' };
  if (req.headers.authorization) headers.authorization = req.headers.authorization;

  const secure = forward.protocol === 'https:';
  const client = secure ? https : http;
  const started = Date.now();
  const upstream = client.request(forward, { method: 'GET', headers, timeout: 120_000, ...(secure ? { agent: httpsAgent() } : {}) }, (answer) => {
    const chunks = [];
    answer.on('data', (c) => chunks.push(c));
    answer.on('end', () => {
      const raw = Buffer.concat(chunks);
      const status = answer.statusCode ?? 502;
      const contentType = answer.headers['content-type'] ?? 'application/json; charset=utf-8';
      const kept = {};
      for (const name of KEPT_HEADERS) if (answer.headers[name]) kept[name] = answer.headers[name];

      if ((status >= 200 && status < 300) || (status >= 400 && status < 500 && status !== 401)) {
        mkdirSync(cacheDir, { recursive: true, mode: 0o700 });
        const entry = { request: key.text, status, contentType, headers: kept };
        if (isText(contentType)) entry.body = raw.toString('utf8');
        else entry.bodyBase64 = raw.toString('base64');
        writeFileSync(key.file, JSON.stringify(entry), { mode: 0o600 });
      }
      console.log(`${status} ${Date.now() - started} ms ${url.pathname}`);
      send(res, status, raw, contentType, kept);
    });
  });
  upstream.on('timeout', () => upstream.destroy(new Error('timeout')));
  upstream.on('error', (e) => send(res, 502, JSON.stringify({ message: `TFS did not answer: ${e.message}` })));
  upstream.end();
}

if (mode === 'stats') {
  const files = existsSync(cacheDir) ? readdirSync(cacheDir).filter((f) => f.endsWith('.json')) : [];
  const counts = {};
  for (const f of files) {
    // group by the resource: the path with ids and repository names folded
    const path = JSON.parse(readFileSync(join(cacheDir, f), 'utf8')).request.split('?')[0]
      .replace(/\/[0-9a-f]{8}-[0-9a-f-]{27,}/gi, '/{id}').replace(/\/\d+(?=\/|$)/g, '/{n}');
    counts[path] = (counts[path] ?? 0) + 1;
  }
  console.log(`${files.length} cached answers in ${cacheDir}`);
  for (const [path, n] of Object.entries(counts).sort((a, b) => b[1] - a[1])) console.log(`  ${n}  ${path}`);
  process.exit(0);
}

if (mode !== 'record' && mode !== 'replay') fail(`Unknown mode: ${mode ?? '(none)'}`);
if (mode === 'record' && !opts.target) fail('record needs --target, the TFS origin (https://host[:port])');

const port = Number(opts.port ?? 8096);
http.createServer(mode === 'record' ? record : replay).listen(port, '127.0.0.1', () => {
  console.log(mode === 'record'
    ? `Recording ${opts.target} on http://127.0.0.1:${port} into ${cacheDir}`
    : `Replaying ${cacheDir} on http://127.0.0.1:${port} (no network)`);
});
