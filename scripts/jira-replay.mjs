#!/usr/bin/env node
// Record and replay Jira Server REST answers, so mapping changes can be tried with full syncs without
// reading the office Jira again. No dependencies; Node 18+.
//
//   node scripts/jira-replay.mjs record --target http://<jira-host>:8080 [--port 8095] [--all-fields]
//   node scripts/jira-replay.mjs replay [--port 8095]
//   node scripts/jira-replay.mjs stats
//
// record  forwards every GET to --target and stores each 200 answer under .pulse/jira-cache/ (gitignored).
//         The Authorization header is passed through and never written. --all-fields asks Jira for
//         fields=*all on search pages, so later mapping changes that read another field still find it in
//         the cache (bigger pages: Jira already takes 6-17 s per page with the normal fields).
// replay  answers from the cache only and never opens a network connection. A request is matched by path
//         and query without fields= (the fields list changes with the connection's field ids) and with the
//         JQL's AND updated >= "..." clause removed, so every sync, incremental or full, replays the whole
//         recorded read. A miss answers 404 with the request in the message, except GET /rest/api/2/user?key=:
//         a user Pulse asks for by key is answered with that user's object as the recorded issues show it
//         (Jira's own fields; 404 when no recorded answer shows the key).
//
// The cache holds real Jira data (names, emails, comments): keep it on this machine, never commit or share
// it. scripts/replay.sh runs Pulse against this server on a copy of pulse_live.

import { createHash } from 'node:crypto';
import { mkdirSync, readFileSync, readdirSync, writeFileSync, existsSync } from 'node:fs';
import http from 'node:http';
import https from 'node:https';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = resolve(dirname(fileURLToPath(import.meta.url)), '..');
const cacheDir = process.env.JIRA_CACHE_DIR ? resolve(process.env.JIRA_CACHE_DIR) : join(root, '.pulse', 'jira-cache');

const [mode, ...rest] = process.argv.slice(2);
const opts = {};
for (let i = 0; i < rest.length; i++) {
  const arg = rest[i];
  if (arg === '--all-fields') opts.allFields = true;
  else if (arg === '--target' || arg === '--port') opts[arg.slice(2)] = rest[++i];
  else fail(`Unknown option: ${arg}`);
}

function fail(message) {
  console.error(message);
  console.error('Usage: jira-replay.mjs record --target <jira base url> [--port 8095] [--all-fields] | replay [--port 8095] | stats');
  process.exit(2);
}

/** The JQL without the incremental clause: an incremental read replays as the full read. */
function fullJql(jql) {
  return jql.replace(/\s+AND\s+updated\s*>=\s*"[^"]*"/i, '');
}

/** The cache key of a request: method, path and sorted query without fields=, the JQL as a full read. */
function keyOf(method, url) {
  const params = [...url.searchParams.entries()]
    .filter(([name]) => name !== 'fields')
    .map(([name, value]) => [name, name === 'jql' ? fullJql(value) : value])
    .sort(([a, x], [b, y]) =>
    a === b ? (x < y ? -1 : x > y ? 1 : 0) : a < b ? -1 : 1);
  const query = params.map(([n, v]) => `${n}=${v}`).join('&');
  const text = `${method} ${url.pathname}?${query}`;
  return { text, file: join(cacheDir, `${createHash('sha256').update(text).digest('hex').slice(0, 32)}.json`) };
}

function send(res, status, body, contentType = 'application/json;charset=UTF-8') {
  res.writeHead(status, { 'content-type': contentType });
  res.end(body);
}

let userIndex = null;

/** Every user object of the cached answers by its key, read once on the first lookup. */
function usersByKey() {
  if (userIndex) return userIndex;
  userIndex = new Map();
  const walk = (o) => {
    if (Array.isArray(o)) return o.forEach(walk);
    if (o === null || typeof o !== 'object') return;
    if (typeof o.key === 'string' && typeof o.name === 'string' && 'displayName' in o && !userIndex.has(o.key)) {
      userIndex.set(o.key, o);
    }
    Object.values(o).forEach(walk);
  };
  const files = existsSync(cacheDir) ? readdirSync(cacheDir).filter((f) => f.endsWith('.json')) : [];
  for (const f of files) {
    const hit = JSON.parse(readFileSync(join(cacheDir, f), 'utf8'));
    try {
      walk(JSON.parse(hit.body));
    } catch {
      // not JSON: no users in it
    }
  }
  console.log(`${userIndex.size} users by key in the cache`);
  return userIndex;
}

function replay(req, res) {
  const url = new URL(req.url, 'http://replay');
  const key = keyOf(req.method, url);

  if (existsSync(key.file)) {
    const hit = JSON.parse(readFileSync(key.file, 'utf8'));
    return send(res, hit.status, hit.body, hit.contentType);
  }

  const userKey = url.pathname.endsWith('/rest/api/2/user') ? url.searchParams.get('key') : null;
  if (req.method === 'GET' && userKey) {
    const user = usersByKey().get(userKey);
    if (user) return send(res, 200, JSON.stringify(user));
  }

  console.warn(`miss: ${key.text}`);
  return send(res, 404, JSON.stringify({ errorMessages: [`Not in the replay cache: ${key.text}`] }));
}

function record(req, res) {
  const target = new URL(opts.target);
  const url = new URL(req.url, 'http://replay');
  const key = keyOf(req.method, url);

  if (req.method !== 'GET') {
    return send(res, 405, JSON.stringify({ errorMessages: ['The recorder forwards GET only'] }));
  }

  const forward = new URL(url.pathname + url.search, target);
  if (opts.allFields && url.pathname.endsWith('/rest/api/2/search')) {
    forward.searchParams.set('fields', '*all');
  }

  // only what Jira needs; the Authorization header is forwarded, never stored or logged
  const headers = { accept: 'application/json' };
  if (req.headers.authorization) headers.authorization = req.headers.authorization;

  const client = forward.protocol === 'https:' ? https : http;
  const started = Date.now();
  const upstream = client.request(forward, { method: 'GET', headers, timeout: 120_000 }, (answer) => {
    const chunks = [];
    answer.on('data', (c) => chunks.push(c));
    answer.on('end', () => {
      const body = Buffer.concat(chunks).toString('utf8');
      const contentType = answer.headers['content-type'] ?? 'application/json;charset=UTF-8';
      if (answer.statusCode === 200) {
        mkdirSync(cacheDir, { recursive: true, mode: 0o700 });
        writeFileSync(key.file, JSON.stringify({ request: key.text, status: 200, contentType, body }), { mode: 0o600 });
      }
      console.log(`${answer.statusCode} ${Date.now() - started} ms ${url.pathname}${url.searchParams.has('startAt') ? ` startAt=${url.searchParams.get('startAt')}` : ''}`);
      send(res, answer.statusCode ?? 502, body, contentType);
    });
  });
  upstream.on('timeout', () => upstream.destroy(new Error('timeout')));
  upstream.on('error', (e) => send(res, 502, JSON.stringify({ errorMessages: [`Jira did not answer: ${e.message}`] })));
  upstream.end();
}

if (mode === 'stats') {
  const files = existsSync(cacheDir) ? readdirSync(cacheDir).filter((f) => f.endsWith('.json')) : [];
  const counts = {};
  for (const f of files) {
    const path = JSON.parse(readFileSync(join(cacheDir, f), 'utf8')).request.split('?')[0];
    counts[path] = (counts[path] ?? 0) + 1;
  }
  console.log(`${files.length} cached answers in ${cacheDir}`);
  for (const [path, n] of Object.entries(counts)) console.log(`  ${n}  ${path}`);
  process.exit(0);
}

if (mode !== 'record' && mode !== 'replay') fail(`Unknown mode: ${mode ?? '(none)'}`);
if (mode === 'record' && !opts.target) fail('record needs --target, the Jira base URL');

const port = Number(opts.port ?? 8095);
http.createServer(mode === 'record' ? record : replay).listen(port, '127.0.0.1', () => {
  console.log(mode === 'record'
    ? `Recording ${opts.target} on http://127.0.0.1:${port} into ${cacheDir}`
    : `Replaying ${cacheDir} on http://127.0.0.1:${port} (no network)`);
});
