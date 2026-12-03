#!/usr/bin/env node
// Record and replay Jira Server REST answers, so mapping changes can be tried with full syncs without
// reading the office Jira again. No dependencies; Node 18+.
//
//   node scripts/jira-replay.mjs record --target http://<jira-host>:8080 [--port 8095] [--all-fields]
//   node scripts/jira-replay.mjs replay [--port 8095] [--fields .pulse/jira-fields.json]
//   node scripts/jira-replay.mjs stats
//
// record  forwards every GET to --target and stores each 200 answer under .pulse/jira-cache/ (gitignored).
//         The Authorization header is passed through and never written. --all-fields asks Jira for
//         fields=*all on search pages, so later mapping changes that read another field still find it in
//         the cache (bigger pages: Jira already takes 6-17 s per page with the normal fields).
// replay  answers from the cache only and never opens a network connection, the way live Jira would answer:
//         a request is matched by path and query without fields= (the fields list changes with the
//         connection's field ids). A full read (no updated clause) is the recorded pages as they are. An
//         incremental read (JQL with AND updated >= "yyyy-MM-dd HH:mm") gets only the recorded issues
//         updated since then, newest version of each, ordered by updated and paged again with their own
//         total, as Jira would answer it. Answers the recording lacks are made up from what is known:
//         GET /rest/api/2/user?key= from the user objects in the recorded issues (404 when none shows the
//         key), GET /rest/api/2/field from --fields (the field catalogue scripts/replay.sh writes from the
//         ids live syncs stored in pulse_live) and GET /rest/api/2/myself as a replay account. Any other
//         miss answers 404 with the request in the message.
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
  else if (arg === '--target' || arg === '--port' || arg === '--fields') opts[arg.slice(2)] = rest[++i];
  else fail(`Unknown option: ${arg}`);
}

function fail(message) {
  console.error(message);
  console.error('Usage: jira-replay.mjs record --target <jira base url> [--port 8095] [--all-fields] | replay [--port 8095] [--fields <catalogue.json>] | stats');
  process.exit(2);
}

const SINCE = /\s+AND\s+updated\s*>=\s*"([^"]*)"/i;

/** The JQL without the incremental clause: the full read an incremental read is cut from. */
function fullJql(jql) {
  return jql.replace(SINCE, '');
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

/** Jira's updated time ("2026-11-27T11:30:00.000+0530") in epoch ms. */
function epochOf(jiraTime) {
  return Date.parse(String(jiraTime).replace(/([+-]\d\d)(\d\d)$/, '$1:$2'));
}

const fullReads = new Map();

/**
 * Every recorded issue of the full read the request is cut from (same query, startAt 0, 50, ... until a
 * page is missing), the newest version of each key, ordered by updated. Read once per query.
 */
function recordedIssues(url) {
  const base = new URL(url);
  base.searchParams.set('jql', fullJql(url.searchParams.get('jql')));
  base.searchParams.delete('startAt');
  const id = keyOf('GET', base).text;
  if (fullReads.has(id)) return fullReads.get(id);

  const byKey = new Map();
  const size = Number(url.searchParams.get('maxResults') ?? 50);
  for (let start = 0; ; start += size) {
    base.searchParams.set('startAt', String(start));
    const page = keyOf('GET', base);
    if (!existsSync(page.file)) break;
    const issues = JSON.parse(JSON.parse(readFileSync(page.file, 'utf8')).body).issues ?? [];
    for (const issue of issues) {
      const seen = byKey.get(issue.key);
      if (!seen || epochOf(issue.fields?.updated) >= epochOf(seen.fields?.updated)) byKey.set(issue.key, issue);
    }
    if (issues.length < size) break;
  }

  const all = [...byKey.values()].sort((a, b) => epochOf(a.fields?.updated) - epochOf(b.fields?.updated));
  fullReads.set(id, all);
  console.log(`${all.length} recorded issues for incremental reads of ${fullJql(url.searchParams.get('jql'))}`);
  return all;
}

/** An incremental search: the recorded issues updated since the JQL's time, paged as Jira pages them. */
function incremental(url, since) {
  const all = recordedIssues(url);
  // the JQL time is in the Jira user's zone: the offset the recorded updated times carry
  const offset = String(all[0]?.fields?.updated ?? '').match(/([+-]\d\d)(\d\d)$/);
  const from = Date.parse(`${since.replace(' ', 'T')}:00${offset ? `${offset[1]}:${offset[2]}` : 'Z'}`);
  const hits = all.filter((issue) => epochOf(issue.fields?.updated) >= from);
  const startAt = Number(url.searchParams.get('startAt') ?? 0);
  const maxResults = Number(url.searchParams.get('maxResults') ?? 50);
  console.log(`incremental since ${since}: ${hits.length} issues, startAt=${startAt}`);
  return JSON.stringify({
    expand: 'schema,names',
    startAt,
    maxResults,
    total: hits.length,
    issues: hits.slice(startAt, startAt + maxResults),
  });
}

let catalogue = null;

/** The field catalogue of --fields, read once; null without one. */
function fieldCatalogue() {
  if (catalogue === null && opts.fields && existsSync(opts.fields)) {
    catalogue = readFileSync(opts.fields, 'utf8');
    console.log(`${JSON.parse(catalogue).length} fields in the catalogue ${opts.fields}`);
  }
  return catalogue;
}

function replay(req, res) {
  const url = new URL(req.url, 'http://replay');
  const key = keyOf(req.method, url);

  const since = url.pathname.endsWith('/rest/api/2/search') ? (url.searchParams.get('jql') ?? '').match(SINCE) : null;
  if (req.method === 'GET' && since) {
    return send(res, 200, incremental(url, since[1]));
  }

  if (existsSync(key.file)) {
    const hit = JSON.parse(readFileSync(key.file, 'utf8'));
    return send(res, hit.status, hit.body, hit.contentType);
  }

  const userKey = url.pathname.endsWith('/rest/api/2/user') ? url.searchParams.get('key') : null;
  if (req.method === 'GET' && userKey) {
    const user = usersByKey().get(userKey);
    if (user) return send(res, 200, JSON.stringify(user));
  }

  if (req.method === 'GET' && url.pathname.endsWith('/rest/api/2/field') && fieldCatalogue()) {
    return send(res, 200, fieldCatalogue());
  }

  if (req.method === 'GET' && url.pathname.endsWith('/rest/api/2/myself')) {
    return send(res, 200, JSON.stringify({ key: 'replay', name: 'replay', displayName: 'Replay (recorded Jira)', emailAddress: null, active: true }));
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
