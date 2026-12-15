# Cache baseline benchmark: Phase 1 findings and execution plan

Status: **Phase 1 complete. Awaiting approval before any code change.**
Source inspected: commit `bac0cad` (branch `debug`). Three uncommitted files (`VisitService`, `VisitsRoutes`,
`WorkService`) hold debug edits unrelated to CalcService. The benchmark does not build from them (see §3.1).

---

## 1. Phase 1 findings (verified against source)

### 1.1 How many CalcService instances exist

**Exactly 2 today: one per verticle.** Configs B and C (more than one HTTP instance) are not deployable as
the code stands.

| Owner | Created at | Notes |
|---|---|---|
| `HttpServerVerticle` | `HttpServerVerticle.java:177` | One per HTTP verticle instance. |
| `SchedulerVerticle` | `SchedulerVerticle.java:86` | Exactly one (`setInstances(1)`). |

- `Main.java:64` deploys **`new HttpServerVerticle()`**, a single object, with no `setInstances`. Vert.x
  4.5.36 refuses `instances > 1` when given an object instead of a class name or supplier. So **N HTTP
  instances need a benchmark-only launcher** that deploys `HttpServerVerticle::new` with `setInstances(N)`.
  `docs/architecture/01-HLD-DATAFLOW-AND-VERTX.md` §3.2 already says this.
- With N HTTP instances, each one also does the following. These are side effects of scaling beyond the cache itself:
  - runs its own `closeEndedPeriods()` at start and then hourly (`HttpServerVerticle.java:100-114`). The
    races are tolerated by `SnapshotStore.freeze` throwing `IllegalStateException`.
  - calls `module.start(ctx)` and `webhooks.start(ctx)` again.
  - registers 3 more event-bus consumers per CalcService (`calc.invalidate`, `pulse.imports.committed`,
    `pulse.imports.undone`). Every published invalidation therefore fans out to **N + 1** caches.
- The `JobRunner` behind the Admin "run now" route (`HttpServerVerticle.java:186`) uses the **HTTP**
  verticle's CalcService, not the scheduler's. A manually triggered job fills an HTTP cache. Only cron ticks
  and after-sync runs fill the scheduler cache.
- `HttpServerVerticle` has no `stop()`, so its CalcService consumers are never unregistered. This doesn't
  matter for the benchmark.

### 1.2 Cache structures per instance (`calc/core/CalcService.java`)

| Field | Line | Type | Contents | Bounded? |
|---|---|---|---|---|
| `cache` | 85 | `ConcurrentHashMap<String, Entry>` | `Entry(Future<Object> value, Set<String> topics)`. One per formula call, **top-level and nested**. | No |
| `snapshots` | 87 | `ConcurrentHashMap<String, Future<JsonObject>>` | Closed-period snapshot rows by key (`s:S42`, `q:2026-Q2`). A missing snapshot is cached as `null`. | No (tiny) |
| `rules` | 89 | `volatile Future<JsonObject>` | Rule version and rule set in force | 1 value |
| `calendar` | 91 | `volatile Future<PeriodCalendar>` | Sprints and releases. Reloaded when `today` changes (l.697). | 1 value |

The cached values are `JsonObject`, `JsonArray`, boxed numbers or other formula outputs, plus a
`ConcurrentHashMap.newKeySet()` of topic strings for each entry.

### 1.3 Cache key format

`cacheKey` (l.665):

```
<formula>|<params as JSON with sorted keys>|v<ruleVersion>|<today>[|live:<periodKey>]
```

- Only the parameters a formula declares (`Formula.params()`) go into the key.
- `period` is canonicalised first (`q:Q3` and `q:2026-Q3` produce the same key).
- `|live:` marks a closed period that is being recomputed to freeze or recalculate it.
- `today` is part of the key, so after midnight the old day's entries **stay in memory** until an
  invalidation that matches their topics removes them. That could be the 06:00 `work.stale-signal-refresh`
  (topic `work.issues` only), a sync (`ALL`) or a rule change. In the demo, `PULSE_TODAY` is pinned, so this
  doesn't show up in the benchmark. I'll note it as a production risk that I can't measure.

### 1.4 In-flight deduplication (`raw`, l.516-580)

1. `cache.get(key)`. A hit returns the stored `Future`, even if it hasn't completed yet. That is the
   coalescing.
2. On a miss, a `Promise` and an `Entry` are created, then `cache.putIfAbsent`. The winner evaluates. A
   loser coalesces onto the winner's future.
3. On failure, `cache.remove(key, fresh)` (l.562), so errors are never cached.

All of this is **per instance**. Two instances that ask for the same key at the same moment compute it twice.

`ResultGuard.guard` deep-copies the result at the public `get()` boundary. Nested reads
(`Context.get` → `raw`) hand the **raw cached objects** to the calling formula. This doesn't matter today,
because each cache is only touched from its own event loop. A shared cache across event loops would expose
those objects to concurrent formulas. I'll flag it for the recommendation.

### 1.5 Invalidation and dependency propagation

- **Topics:** each entry starts with `f.topics() + RULES`. `evaluate` adds `SPRINTS` or `SNAPSHOTS` when
  the formula reads the calendar or a snapshot. When a nested result succeeds, the child's topics are
  copied into the parent's set (l.576). A parent is therefore dropped whenever any of its children's
  topics changes. The parent records the child's topics at the time it reads them.
- **`invalidate(topics…)`** (l.195):
  - `RULES` or `ALL` clears everything: cache, snapshots, rules and calendar.
  - `SPRINTS` resets the calendar.
  - `SNAPSHOTS` clears snapshots and every `|live:` key.
  - Otherwise, `removeIf` runs over all entries. That is a full scan, O(entries × topics).
- **Delivery:** `CalcService.publish` sends on `calc.invalidate`, so every instance including the
  publisher receives it. Some call sites call `calc.invalidate(X)` locally **and** `publish(X)`:
  `ExtraDetection.java:83-85`, `ProgressService.java:246-248`, `EffortService` (per the HLD doc). The
  publishing instance therefore scans twice. Import commits and undos arrive on their own addresses, and
  a `users` import invalidates `ALL`.

### 1.6 Size limits, expiry and cleanup

**None.** There is no maximum size, no TTL, no LRU and no periodic sweep. Entries leave only through
invalidation or a failed evaluation.

### 1.7 Do the scheduler and HTTP compute overlapping keys?

Tracing the code, **top-level keys rarely match, but shared nested formulas probably do**:

| Scheduler job (cron) | Calc calls | HTTP counterpart |
|---|---|---|
| `effort` extra detection (hourly at :35, and after Jira/TFS sync) | `work.extraDetected {person, period=current quarter, includeSaved:true}` for every person | HTTP screens don't pass `includeSaved:true`, so the top-level keys differ. The nested formulas they call (issues, people, calendar-driven ones) are likely the same. |
| `work` hygiene refresh (hourly at :20, and after Jira sync) | leave-days and visit-days ports `{person}` for every person | Attendance and visits screens |
| `progress` weekly prompt | achievements, next steps, trends, utilization trend, `people.trainingOverall`, `work.thresholds` | Progress screens |
| `work.stale-signal-refresh` (06:00) | Only publishes `work.issues`. No calc reads. | n/a |

Under the default config (`jobs.enabled` true, real wall clock), the scheduler cache fills **only when a
job fires**. Nothing warms it at start. The overlap therefore has to be measured on **all** keys, nested
ones included, not just top-level calls. The instrumentation dumps the full key set (§2.2).

### 1.8 Existing infrastructure

- **Tests:** `CalcServiceTest` (6 tests) and module and oracle tests. There is no performance or load test,
  JMH setup or benchmark directory.
- **Dataset:** the demo seed (`PULSE_DEMO_SEED=true`) is anonymous and reproducible. It has **8 people**,
  "today" is pinned (`PULSE_TODAY=2026-09-28`, Sprint 43 live, Sprint 42 closed) and every account's
  password is `demo123`. `scripts/demo.sh` and `frontend/e2e/start-backend.sh` show how the app is launched.
- **Tools available:** JDK 21 (`jcmd`, `jfr`, `jmap`, `jstat`), PostgreSQL 16 (local, no Docker), Node 20+,
  Maven, 8 CPUs, 15 GB RAM (about 4 GB free right now).
  - **Not available:** wrk, hey, k6, ab, Eclipse MAT and `pg_stat_statements` (not in
    `shared_preload_libraries`; enabling it needs a Postgres restart).
- **Limits that would distort a load test:** 600 requests per IP and 300 per user per minute. These are
  config-only (`http.ipPerMinute`, `http.userPerMinute`), and `Main` passes an empty config. The launcher
  must set them.
- **Background activity to control:** scheduler ticks (`jobs.enabled`), HTTP `closePeriods` (on by default
  through `calc.closePeriods`), live polls and webhooks (none configured in the demo seed), and the
  webhook debouncer.

---

## 2. Phase 2 plan: instrumentation (benchmark-only, reversible)

### 2.1 Isolation

- Everything lives under **`benchmarks/cache-baseline/`**. **No file in `backend/` changes on any branch.**
- The Java changes are one patch file, `benchmarks/cache-baseline/instrumentation.patch`. `run.sh` does this:
  1. creates a throw-away `git worktree` of the recorded commit under the scratch directory;
  2. applies the patch there;
  3. builds `pulse-backend-bench.jar` in that worktree.

  Your working tree, including your uncommitted edits, is never touched. Reverting means deleting the
  `benchmarks/` directory.

### 2.2 What the patch adds

The patch is small and gated by `-Dpulse.bench=true`. Without the flag it does nothing.

1. **`BenchMain`** (new class). It copies `Main.start` (migrations, then deploy) but deploys
   `HttpServerVerticle::new` with `setInstances(N)` (`-Dbench.httpInstances=N`). It passes a fixed config:
   - rate limits raised (`http.ipPerMinute`, `http.userPerMinute` = 1,000,000);
   - `jobs.enabled=false` (no cron ticks);
   - `calc.closePeriods=false` (periods are frozen once in the template database instead; see §3.2).
2. **CalcService counters.** Each counter is a `LongAdder`; together they are a few hundred bytes per
   instance. Nothing grows per request or per key:
   - instance id and owner (`http-0…http-N-1` or `scheduler`);
   - top-level and nested **hits** (entry found, already complete);
   - **coalesced** (entry found but still in flight, or lost the `putIfAbsent` race);
   - **misses**;
   - formula **executions** (`run`) versus **snapshot-served** results;
   - failures;
   - **invalidation calls** and entries removed;
   - an execution-time histogram (fixed log₂ buckets in µs);
   - **calc-attributable SQL queries**: a counting `SqlExecutor` given only to CalcService and its
     `Context.sql()`, over the same pool.
3. **Static registry** of live CalcService instances (`WeakReference`), and a **`/__bench/calc`** route.
   The route exists only when the flag is set and answers only on loopback. It has these actions:
   - `GET stats`: counters per instance, plus entry counts for `cache` and `snapshots`.
   - `GET keys`: per instance, the formula name and a **SHA-256 hash** of the rest of the key. No person
     ids or parameter values leave the process; overlap is computed on the hashes.
   - `POST clear?instance=…`: calls `invalidate(ALL)` on one instance or on all of them. This is used to
     measure retained memory.
   - `POST scheduler/run?job=…`: sends an event-bus message that **SchedulerVerticle's own `JobRunner`**
     handles. This is the only way to fill the scheduler cache on demand; the HTTP "run now" route would
     fill an HTTP cache.
   - `GET dist`: requests served per HTTP instance, to verify load spreading.

   Request counts per instance come from a handler the patch adds at the top of the bench router.

Effect on cache behaviour: the counters don't change control flow, key format, coalescing or invalidation.
Hashing only happens when `/keys` is called, not on the hot path.

### 2.3 JVM-side measurement (no code)

- `jcmd <pid> GC.run`, then `GC.heap_info` and `GC.class_histogram`, for **cold** and **warm** heap.
- JFR throughout each run (`-XX:StartFlightRecording=settings=profile`), summarised with `jfr print`:
  GC pauses, allocation rate and heap after GC.
- `jstat -gcutil` sampled every second.
- **Retained heap of the caches.** There is no MAT, so I'll use a **differential** method:
  1. GC, then measure used heap (A);
  2. `clear` one instance, GC, measure (B). A − B is the memory **retained exclusively** by that
     instance's cache;
  3. repeat for each instance, then clear all and measure.

  Values are never shared between instances, so this is real retained memory, not entries × size.
  I'll take the median of 3 GCs per point.
  **Optional:** if you approve downloading Eclipse MAT (about 80 MB), I'll also take a heap dump per
  config and report the dominator-tree retained size of each `CalcService.cache` as a cross-check.
- **Database:** before and after each phase, I'll take deltas of `pg_stat_database` for the bench
  database (`xact_commit`, `tup_returned`, `tup_fetched`) as a **global** count, next to the
  calc-attributable counter. `pg_stat_statements` stays unavailable unless you want Postgres reconfigured
  and restarted.

---

## 3. Phase 3 plan: execution

### 3.1 Build and environment (fixed across every run)

- **Code:** commit `bac0cad` (or whatever HEAD is when you approve; it's recorded in `env.json`) plus the
  patch.
- **JVM:**
  - `-Xms2g -Xmx2g -XX:+UseG1GC -XX:+AlwaysPreTouch`, JFR on;
  - default Vert.x event loops (16, which covers 8 HTTP instances);
  - same `PULSE_DB_POOL_SIZE` for every config. The pool is shared by name across instances, so database
    concurrency stays constant.
  - Heap and pool sizes will be fixed after the A validation run.
- **App settings:** `PULSE_PROFILE=development`, `PULSE_DEMO_SEED=true`, `PULSE_TODAY=2026-09-28`.
- **Recorded in `env.json`:** CPU, RAM, kernel, JDK, Postgres version, git SHA, patch hash and all flags.

### 3.2 Dataset (reset before every run)

- Create `pulse_bench_tpl` once: a fresh database, migrations and demo seed, then run `closeEndedPeriods`
  once so the snapshots exist.
- Each run starts from `CREATE DATABASE pulse_bench_run TEMPLATE pulse_bench_tpl`. Every run therefore
  sees identical data, even after jobs write rows.
- **The `pulse_live` database is not used.**

### 3.3 Workload (Node load generator, `loadgen.mjs`)

- Built on undici, which ships with Node; nothing new is installed.
- A fixed number of connections, at least 4 × N HTTP instances, so the Vert.x round-robin across instances
  gets connections to spread.
- Fixed seed for the random order, so every config replays the **identical request sequence**.
- **Sign-in:** demo HR or admin plus one manager account, logged in once. Session cookies are reused.
  Credentials come from env vars and aren't written to results.
- **Endpoints:** authenticated GETs that call CalcService. Each candidate is smoke-tested first; one that
  doesn't touch calc (zero calc requests in `stats`) is dropped and the drop is logged. Candidates:
  - `work/people/:id/overview`
  - `effort/people/:id`
  - `attendance/people/:id`
  - `culture/people/:id`
  - `bugs/people/:id`
  - `pull_requests/people/:id`
  - `roadmap/people/:id`
  - `effort/team`
  - `utilization/team`
  - `/periods`
- **Periods:** live Sprint 43, closed Sprint 42 (served from snapshot), the current quarter and the
  previous quarter.

Each scenario has these phases, each recorded separately:

| Phase | What |
|---|---|
| P0 cold | Startup; GC; heap, key and stats snapshot. |
| **S1 repeated keys** | 1 person × 1 period × the endpoint set, repeated for 2,000 requests. This measures duplication: each HTTP instance should build the same keys. |
| **S2 mixed** | All 8 people × 4 periods × the endpoint set, 6,000 requests in seeded random order. Same sequence in every config. |
| S3 scheduler | Through the bench route, run `effort` extra detection and `work` hygiene refresh on the **scheduler**. Then replay one S2 pass so HTTP and scheduler overlap can be measured. |
| P1 warm | GC; heap, keys, stats, per-instance differential clear; JFR dump. |
| **S4 invalidation** (separate) | Re-warm, then publish one targeted topic (`work.extraItems`) and then `all`. Record how many instances received each invalidation, entries removed and scan time, then the re-warm cost: executions, calc SQL and latency for one S2 pass. |

Each config (A: N=1, B: N=2, C: N=4, optional D: N=8) gets **3 runs**. That is 12 JVM runs; I expect
roughly 15 to 20 minutes each, so 3 to 4 hours of wall time, run in the background.

Distribution check: a run is marked invalid in the results if any HTTP instance serves less than half of
its fair share of requests (`dist`).

### 3.4 Validation first

One run of config A only. I'll check:

- the harness, the patch and the counters line up (executions ≤ misses; hits + misses + coalesced =
  requests);
- the endpoint list;
- heap and pool sizing.

I'll show you the summary before running the matrix.

---

## 4. Phase 4: outputs

```
benchmarks/
  PLAN.md                     ← this file
  cache-baseline/
    CACHE-BASELINE.md         report, method, limits, recommendation
    README.md                 how to reproduce
    instrumentation.patch     benchmark-only Java changes
    run.sh                    build worktree + jar, template DB, one config × one run
    matrix.sh                 every config × 3 runs
    loadgen.mjs               workload, latency CSV
    analyze.mjs               overlap, percentiles, aggregation
    env.json                  machine, JVM, DB, git SHA
    results/<config>/<run>/   stats-*.json, keys-*.json (hashed), heap-*.txt, latency.csv,
                              pgstat-*.json, jstat.log, recording.jfr (gitignored if large), summary.json
    results/summary.csv       one row per config × run × phase
```

`CACHE-BASELINE.md` will report every metric you listed. The duplicate count is computed from hashed keys
across instances, as duplicate keys ÷ total entries. Duplicate *keys* and duplicate *retained memory*
(from the differential method) are reported separately. Anything I can't measure is marked
**unavailable**, with the reason.

### Limitations I already expect

- **Small dataset.** 8 people make the absolute memory figures small. Ratios such as duplication %, extra
  executions and extra SQL are still meaningful. The report won't extrapolate to production size.
- **Midnight rollover.** Old-day entries left in memory can't be observed with a pinned "today".
- **No production profile.** The workload is a synthetic but representative screen mix, not production
  traffic.
- **Shared machine.** Postgres and the load generator share the 8 CPUs with the JVM, so latency is
  relative across configs, not absolute.

---

## 5. Decisions I need from you

1. **Approve the patch-in-a-worktree approach**, with no edits under `backend/`.
2. **Approve creating local databases** `pulse_bench_tpl` and `pulse_bench_run`. They are dropped and
   recreated on every run.
3. **Build from HEAD `bac0cad`**, without your uncommitted debug edits (recommended), or include them?
4. **Optional:** download Eclipse MAT for dominator-tree retained-heap analysis, or use the differential
   method only (recommended unless you want the cross-check)?
5. **Optional:** add config D (8 HTTP instances)? Memory looks fine with a 2 GB heap.

---

## 6. Approval and validation (2026-12-14)

Approved: worktree patch, bench databases, build from HEAD `bac0cad` (debug edits excluded), no MAT, config D added.

### Harness built
`cache-baseline/`: `instrumentation.patch` (6 files, +446/−2), `run.sh`, `matrix.sh`, `bench.mjs`, `analyze.mjs`.
The patched build passes the existing calc test suite against a real DB: 537 tests, 0 failures, 0 skipped.

### Deviations from the plan, found during validation
1. **Scheduler fixture.** The demo seed links no live-tool account (`external_accounts` is empty) and has
   only `seed`-sourced issues. So both scheduler calc jobs (`effort.detect-extra`, `work.jira-hygiene-refresh`)
   processed **0 people** and made **0 calc calls**.
   - The template now links one synthetic Jira account per person (`bench-1…8`), as production would.
     This is controlled by `BENCH_LINK_ACCOUNTS=1`, the default; set it to 0 for the pure demo seed.
   - It is the same for every config. It is a **dataset change** and is documented as one.
2. **Periods.** `/periods` lists sprints and months, not quarters. The workload uses the live sprint
   S43, the closed sprint S42, the live quarter 2026-Q3, the closed quarter 2026-Q2 and the month
   2026-09.
   - Each route accepts only some formats; the smoke matrix keeps the 316 combinations that answer 200.
   - `culture.person` accepts quarters only.
3. **Retained-heap noise.** An empty cache measured up to ±250 KB with a 3-GC median. I now use a
   5-GC median plus a no-change control measurement (`noiseControlKb`), and treat values within the
   noise as zero.
4. **JFR settings.** The recording uses `settings=default`, which has lower overhead than `profile`.

### Validation results (one run each; not the reported baseline)
| | A (1 HTTP) | B (2 HTTP) |
|---|---|---|
| S1 entries / unique / dup | 512 / 512 / 0 % | 1024 / 512 / **50 %** |
| S2 entries / unique / dup | 1866 / 1866 / 0 % | 3732 / 1866 / **50 %** |
| S2 retained per HTTP cache | 14.4 MB | 14.2 + 14.3 MB |
| Scheduler entries after its jobs | 24, all also in HTTP | same |
| Load split per HTTP instance | n/a | 1009 / 991 (S1), 3010 / 2990 (S2) |
| Invalidation fan-out (one publish) | 2 caches | 3 caches |

Consistency checks pass:
- misses = executions + snapshot-served in every phase;
- the per-instance request counter equals the requests sent;
- a fully warm pass issues 0 calc SQL;
- the double local-plus-publish invalidation is visible (the scheduler counted 2 invalidations for 1 job).

**Next:** the full matrix: A, B, C, D × 3 runs, interleaved, about 6 minutes per run and 75 minutes in total.

---

## 7. Status (2026-12-14): matrix not run, superseded

The full matrix was **not run**. The A/B validation results above (50 % duplicate entries with 2 HTTP instances,
invalidation fan-out to N+1 caches) were enough to decide on one shared in-memory cache per JVM (`CalcCache`).
That change has since been made on branch `debug`.

The harness and the validation results stay here for a possible later before/after comparison. Note that
`instrumentation.patch` targets `CalcService` at `bac0cad` (per-instance cache fields). It **no longer applies**
to the shared-cache code and would need to be re-cut against `CalcCache`. `.work/` (worktree, bench jar) is
temporary and is not to be committed.
