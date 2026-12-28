# Product Requirements Document: Job Queue

| | |
|---|---|
| Status | Draft 1, 27 December 2026 |
| Owner | Gourav Kumar Shaw |
| Repository | `gouravks-dev/postgres-job-queue` |
| Release target | v1.0.0 |
| Related | [System design guide](SYSTEM_DESIGN.md), [Scaling and ideas](SCALING.md), [CLAUDE.md](../CLAUDE.md) |

**How to use this document.** Sections 1 to 7 say what to build and why. Section 8 is the backlog: work through it one story at a time, in order. Section 9 is the workflow for each story.

---

## 1. Summary

A multi-tenant job queue on PostgreSQL, with a public web page where anyone can watch it work. A visitor clicks "Submit 10 jobs" or "Crash this worker" and sees jobs move between the queue, the workers and the dead letter queue, driven by real backend events.

It should do three things at once:

1. **Work correctly** under concurrency, crashes and retries, with tests that prove it.
2. **Teach.** A visitor with no background understands what a job queue does within two minutes.
3. **Show professional engineering:** tests, CI, environments, monitoring, documented decisions.

### Goals

| Goal | How we know |
|---|---|
| Correct core | Every rule in section 4 has an automated test, including concurrent ones |
| Live demo | A public link that always shows something useful, even while the backend is asleep |
| Clear visual explanation | Three people outside software can say what the page showed them |
| Maintainable | A fresh clone runs with one command. Every merge passes CI |

### Not in v1.0

User accounts, billing, scheduled (cron) jobs, workflows with dependencies, running code supplied by visitors, multiple regions. These are in [SCALING.md](SCALING.md).

---

## 2. Users

| User | Wants to |
|---|---|
| **Visitor** (often a student or a curious engineer) | Open a link, click something, understand it. No sign-up |
| **Engineer reviewing the project** | Read the design, check the hard parts, find the tests |
| **API client** | Submit jobs safely, track them, recover failed ones |
| **Operator** (you) | See health, find stuck jobs, deploy and roll back |

---

## 3. Where the project stands

**Working today:** submission with idempotency keys, parallel claiming with `SKIP LOCKED`, 30-second leases, three attempts then a DLQ, Redis rate limit, live updates over WebSocket, a basic dashboard, Docker Compose.

**Problems to fix.** These came from a code review and from running the claim query against Postgres.

| # | Problem | Fixed by |
|---|---|---|
| P1 | The limit of 5 running jobs per tenant is not strict. With 12 workers claiming at once, 9 to 12 jobs ran | JQ-203 |
| P2 | Two simultaneous requests with the same new key: one is likely to get a 500 | JQ-201 |
| P3 | A job that outlives its lease can run twice, and the late worker can overwrite the result | JQ-204 |
| P4 | A job that crashes its worker is never counted as an attempt, so it never reaches the DLQ | JQ-203, JQ-205 |
| P5 | Retries have no delay between them | JQ-205 |
| P6 | `jobs_rate_limit_blocked_total` counts every submission | JQ-207 |
| P7 | Bad input returns 500 instead of 400 | JQ-208 |
| P8 | Anyone can read any tenant's data by changing a header | JQ-303 |
| P9 | WebSocket events are sent before the database commit, and only reach clients on the same instance | JQ-302 |
| P10 | The dashboard hook probably reconnects on every render | JQ-401 |
| P11 | Spring Boot 3.4 no longer receives free security updates | JQ-104 |
| P12 | One test, which only checks that the app starts | All of epic 2 |
| P13 | Submission is rejected when 5 jobs are running. A queue should accept work and let it wait | JQ-206 |

---

## 4. Functional requirements

### Submitting

- **FR-1** Accept a job with a `type`, a JSON `payload` (16 KB maximum) and an optional `idempotencyKey`. Return `201`.
- **FR-2** The same key with the same body returns the original job with `200`. The same key with a different body returns `409`.
- **FR-3** Any number of simultaneous requests with one key create exactly one job, and none of them gets a 5xx.
- **FR-4** Limit submissions per tenant. A replayed key does not use up the allowance.
- **FR-5** Refuse new jobs with `429` when a tenant has 200 pending jobs.

### Processing

- **FR-6** A pending job is claimed by one worker at a time.
- **FR-7** A tenant never has more running jobs than its limit (default 5), whatever the number of workers.
- **FR-8** Tenants with waiting work are served in turn. One busy tenant cannot starve the others.
- **FR-9** A worker renews its lease while it runs a job.
- **FR-10** Only the current holder of a job can finish it. A late worker's result is discarded and recorded.
- **FR-11** An attempt is counted when a job starts, so crashes count.
- **FR-12** A failed job waits before its retry, using exponential backoff with jitter. After the last attempt it goes to the DLQ.
- **FR-13** On shutdown a worker stops claiming, finishes current work for up to 20 seconds, then lets the lease expire.

### Managing

- **FR-14** Get one job, with its full event timeline.
- **FR-15** List jobs with a status filter and cursor paging.
- **FR-16** Cancel a pending job.
- **FR-17** Requeue one DLQ job, or all of them. Attempts restart from zero.

### Demo

- **FR-18** Each visitor gets a private sandbox tenant automatically. It is deleted 24 hours after creation.
- **FR-19** A visitor can crash a worker that is running one of their own jobs. This never affects another sandbox.
- **FR-20** If the backend is unreachable or waking up, the page runs a simulation in the browser, clearly labelled, and switches to live when it can.

---

## 5. Non-functional requirements

Numbers marked * are targets to confirm in JQ-503. Replace them with what you measure.

| Area | Requirement |
|---|---|
| Correctness | Concurrency tests run 20 times in CI with no failures |
| Latency* | Submit p95 under 100 ms. Queue wait p95 under 1.5 s when workers are free |
| Throughput* | 100 jobs a second on a laptop with no-op jobs |
| Recovery | A crashed worker's job is available again within 35 seconds |
| Security | No secrets in the repository. Sandboxes isolated in REST and WebSocket. Payload and rate limits on every public endpoint |
| Accessibility | WCAG 2.1 AA contrast, full keyboard use, respects "reduce motion" |
| Frontend | Lighthouse performance and accessibility at least 90. Animation stays smooth with 100 visible jobs |
| Test coverage | 80% of lines in the queue core. Coverage is a guide, the scenarios in epic 2 are the requirement |
| Running cost | Free to start, about $13 a month if kept always on |

---

## 6. Technical design

### 6.1 Architecture

```mermaid
flowchart LR
    B["Browser"] -->|HTTPS| CF["Static frontend on Cloudflare"]
    B -->|"REST and WebSocket"| A["API"]
    subgraph S["Spring Boot service"]
        A
        W["Workers"]
        M["Reaper and cleanup"]
    end
    A --> P[("PostgreSQL")]
    W --> P
    M --> P
    A --> R[("Redis")]
    W -->|publish events| R
    R -->|fan out to every instance| A
```

One deployable service, organised by feature: `submission`, `queue`, `worker`, `events`, `tenant`, `web`. API and workers can be switched on separately by configuration, so they can be split later without a rewrite.

### 6.2 Decisions

Record each one as a short file in `docs/adr/`.

| ADR | Decision | Main reason |
|---|---|---|
| 001 | Keep Postgres as the queue | Durable, inspectable, one less system. See SCALING.md for when this stops being right |
| 002 | At-least-once delivery | Exactly-once execution is not possible once a job has outside effects. Handlers must be idempotent |
| 003 | Lock the tenant row, then count, then claim | The only one of the simple options that makes the limit strict and gives fairness |
| 004 | Claim token checked on every write | Stops a late worker from overwriting a newer result |
| 005 | Redis pub/sub for live events | Reaches clients on every instance. Losing an event is fine, because the page reloads state on reconnect |
| 006 | Trunk-based development with separate environments | See section 7 |
| 007 | Sandbox sessions instead of accounts | A visitor must see something in seconds |

### 6.3 Schema change

Tested on PostgreSQL 16, on top of the existing `V1` migration.

```sql
-- V2__reliable_queue.sql
CREATE TABLE tenants (
    id              VARCHAR(100) PRIMARY KEY,
    max_running     INT NOT NULL DEFAULT 5 CHECK (max_running > 0),
    last_claimed_at TIMESTAMPTZ,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    expires_at      TIMESTAMPTZ
);
INSERT INTO tenants (id) SELECT DISTINCT tenant_id FROM jobs;

ALTER TABLE jobs
    ADD COLUMN type         VARCHAR(100) NOT NULL DEFAULT 'demo.sleep',
    ADD COLUMN run_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    ADD COLUMN claim_token  UUID,
    ADD COLUMN claimed_by   VARCHAR(100),
    ADD COLUMN started_at   TIMESTAMPTZ,
    ADD COLUMN finished_at  TIMESTAMPTZ,
    ADD COLUMN request_hash CHAR(64),
    ADD CONSTRAINT fk_jobs_tenant FOREIGN KEY (tenant_id)
        REFERENCES tenants (id) ON DELETE CASCADE,
    ADD CONSTRAINT ck_jobs_status CHECK
        (status IN ('PENDING', 'RUNNING', 'DONE', 'DLQ', 'CANCELLED'));

CREATE TABLE job_events (
    id         BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    job_id     UUID NOT NULL REFERENCES jobs (id) ON DELETE CASCADE,
    tenant_id  VARCHAR(100) NOT NULL,
    type       VARCHAR(40) NOT NULL,
    attempt    INT NOT NULL,
    worker_id  VARCHAR(100),
    detail     JSONB,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_job_events_job ON job_events (job_id, id);

CREATE INDEX idx_jobs_ready ON jobs (tenant_id, run_at, id) WHERE status = 'PENDING';
CREATE INDEX idx_jobs_running ON jobs (tenant_id) WHERE status = 'RUNNING';
CREATE INDEX idx_jobs_lease ON jobs (lease_until) WHERE status = 'RUNNING';
CREATE INDEX idx_jobs_list ON jobs (tenant_id, created_at DESC, id DESC);
DROP INDEX idx_jobs_tenant_id, idx_jobs_status, idx_jobs_status_lease;
```

### 6.4 Core queries

Tested with up to 24 parallel workers. `:name` marks a parameter.

**Submit.** If no row comes back, the key already exists: read that job and compare `request_hash`.

```sql
-- submit
INSERT INTO jobs (id, tenant_id, type, payload, status, idempotency_key, request_hash)
VALUES (:id, :tenant, :type, CAST(:payload AS jsonb), 'PENDING', :key, :hash)
ON CONFLICT (tenant_id, idempotency_key) WHERE idempotency_key IS NOT NULL
DO NOTHING
RETURNING id;
```

**Claim.** Three statements in one `READ COMMITTED` transaction. They must stay separate: the second needs a fresh snapshot, taken after the tenant lock is held, or its count can be out of date.

```sql
-- claim_1: pick and lock the tenant that has waited longest
SELECT t.id, t.max_running
FROM tenants t
WHERE EXISTS (SELECT 1 FROM jobs j
              WHERE j.tenant_id = t.id AND j.status = 'PENDING' AND j.run_at <= now())
  AND (SELECT count(*) FROM jobs r
       WHERE r.tenant_id = t.id AND r.status = 'RUNNING') < t.max_running
ORDER BY t.last_claimed_at NULLS FIRST, t.id
LIMIT 1
FOR NO KEY UPDATE OF t SKIP LOCKED;
```

```sql
-- claim_2: count again under the lock, then claim
WITH next AS (
    SELECT j.id FROM jobs j
    WHERE j.tenant_id = :tenant AND j.status = 'PENDING' AND j.run_at <= now()
      AND (SELECT count(*) FROM jobs r
           WHERE r.tenant_id = :tenant AND r.status = 'RUNNING') < :max_running
    ORDER BY j.run_at, j.id
    LIMIT 1
    FOR UPDATE SKIP LOCKED
)
UPDATE jobs
SET status = 'RUNNING', attempts = attempts + 1, claim_token = :token,
    claimed_by = :worker, started_at = now(), updated_at = now(),
    lease_until = now() + make_interval(secs => :lease_seconds)
FROM next
WHERE jobs.id = next.id
RETURNING jobs.id, jobs.attempts;
```

```sql
-- claim_3: send this tenant to the back of the line
UPDATE tenants SET last_claimed_at = clock_timestamp() WHERE id = :tenant;
```

`FOR NO KEY UPDATE` matters. A plain `FOR UPDATE` would conflict with the foreign key check made by every new job, so submissions and claims would block each other.

**Finish, renew, fail.** Each checks the claim token. If zero rows change, this worker has lost the job and must drop its result.

```sql
-- finish
UPDATE jobs SET status = 'DONE', claim_token = NULL, lease_until = NULL,
    last_error = NULL, finished_at = now(), updated_at = now()
WHERE id = :id AND claim_token = :token AND status = 'RUNNING';
```

```sql
-- renew
UPDATE jobs SET lease_until = now() + make_interval(secs => :lease_seconds)
WHERE id = :id AND claim_token = :token AND status = 'RUNNING';
```

```sql
-- fail: full jitter backoff, 2 s base, 60 s cap
UPDATE jobs SET
    status = CASE WHEN attempts >= max_attempts THEN 'DLQ' ELSE 'PENDING' END,
    run_at = now() + random() * make_interval(secs => LEAST(60, 2 * power(2, attempts - 1))),
    finished_at = CASE WHEN attempts >= max_attempts THEN now() END,
    claim_token = NULL, lease_until = NULL, last_error = :error, updated_at = now()
WHERE id = :id AND claim_token = :token AND status = 'RUNNING';
```

```sql
-- reap: every 5 seconds, release jobs whose worker disappeared
WITH expired AS (
    SELECT id FROM jobs
    WHERE status = 'RUNNING' AND lease_until < now()
    ORDER BY lease_until LIMIT 100
    FOR UPDATE SKIP LOCKED
)
UPDATE jobs SET
    status = CASE WHEN attempts >= max_attempts THEN 'DLQ' ELSE 'PENDING' END,
    run_at = now(),
    finished_at = CASE WHEN attempts >= max_attempts THEN now() END,
    claim_token = NULL, lease_until = NULL,
    last_error = 'Lease expired: worker stopped responding', updated_at = now()
FROM expired
WHERE jobs.id = expired.id
RETURNING jobs.id, jobs.status;
```

### 6.5 API

Base path `/api/v1`. Errors use `application/problem+json`. OpenAPI is generated from the code.

| Method | Path | Purpose |
|---|---|---|
| `POST` | `/sessions` | Create a sandbox, returns a signed token |
| `POST` | `/jobs` | Submit |
| `GET` | `/jobs?status=&cursor=&limit=` | List |
| `GET` | `/jobs/{id}` | One job with its timeline |
| `POST` | `/jobs/{id}/cancel` | Cancel a pending job |
| `POST` | `/jobs/{id}/requeue` | Requeue from the DLQ |
| `POST` | `/dlq/requeue` | Requeue all |
| `GET` | `/state` | Everything the visualiser needs: counts, workers, visible jobs |
| `POST` | `/demo/jobs/{id}/crash-worker` | Simulate a crash for this job |

Job types: `demo.sleep` (seconds, up to 10), `demo.flaky` (failure rate), `demo.fail` (always fails), `text.stats` (real work: counts words in submitted text). No type may make network calls or run submitted code.

### 6.6 Live events

STOMP topic `/topic/sessions/{sessionId}/events`. The token is checked on connect and on subscribe.

```json
{
  "eventId": 1842,
  "type": "JOB_CLAIMED",
  "jobId": "5b0c2f0e-6c0b-4a55-9d0e-0f6c3c1c8a11",
  "status": "RUNNING",
  "attempt": 1,
  "workerId": "worker-2",
  "at": "2027-01-10T09:30:00Z",
  "detail": { "leaseUntil": "2027-01-10T09:30:30Z" }
}
```

Types: `JOB_SUBMITTED`, `JOB_DEDUPLICATED`, `JOB_CLAIMED`, `LEASE_RENEWED`, `JOB_DONE`, `RETRY_SCHEDULED`, `LEASE_EXPIRED`, `JOB_DEAD`, `JOB_CANCELLED`, `JOB_REQUEUED`, `STALE_RESULT_DROPPED`, `RATE_LIMITED`.

The client ignores any event whose `eventId` it has already applied. On connect or reconnect it subscribes first, holds events, loads `/state` (which includes `lastEventId`), then applies held events newer than that. `RATE_LIMITED` and `JOB_DEDUPLICATED` are notices, so they carry no `eventId`.

### 6.7 User interface

One main screen, the **Queue Lab**.

```text
+--------------------------------------------------------------------+
| Job Queue              Live o   Speed: 1x      Tour   Docs  GitHub |
+--------------------------------------------------------------------+
| [Submit 1] [Submit 10] [Failing job] [Same key twice] [Crash worker]|
+----------------+-------------------------------+-------------------+
|  WAITING   7   |  WORKERS                      |  DONE        42   |
|  o o o o       |  W1 (o) lease 24 s  attempt 1 |  o o o o o        |
|  o o o         |  W2 (o) lease 11 s  attempt 2 |                   |
|                |  W3  idle                     +-------------------+
|  RETRYING  2   |  W4 (x) crashed               |  DEAD LETTER  1   |
|  o 3 s  o 8 s  |                               |  x   [Requeue]    |
+----------------+-------------------------------+-------------------+
| WHAT JUST HAPPENED                                                 |
| Worker 2 took job 5b0c. It locked the row, so no other worker      |
| could take it.                        [Show the SQL] [Learn more]  |
+--------------------------------------------------------------------+
```

**Behaviour**

- Each job is a small token that keeps its identity as it travels. Its colour shows status, and an icon repeats the meaning for colour-blind users.
- A worker shows a ring that drains with its lease and refills when renewed.
- A failed job visibly returns to Retrying with its countdown.
- "What just happened" explains the latest important event in one or two plain sentences. The SQL is one click away.
- Clicking a job opens a side panel with its timeline.
- A guided tour covers five ideas in order: queueing, parallel workers, retries, crash recovery, idempotency.
- Speed control slows the **display**, not the backend. Events are buffered and replayed.
- Above 100 visible jobs, tokens group into counted stacks.
- With "reduce motion" on, jobs change column without travelling.
- On phones the columns stack vertically and the action buttons stay within thumb reach.

**Look:** calm, technical, one accent colour, generous space, light and dark themes. Numbers and IDs in a monospaced face. No gradients behind text and no decorative motion: if something moves, it means something.

**Stack:** React with TypeScript, Vite, Tailwind CSS, Motion for animation, TanStack Query for server data, a reducer for live state. The reducer is a pure function shared by live mode and the browser simulation.

---

## 7. Environments, branches and hosting

### Branches: no permanent `dev`, `stg`, `prd`

Use one permanent branch, `main`, plus short-lived branches for each story. Permanent environment branches drift apart, need constant merging, and mean production runs a build nobody tested. The environments are real, but they are **deployments of the same build**, not branches.

| Environment | Runs | Updated by |
|---|---|---|
| **Local (dev)** | Docker Compose on your machine | You |
| **Staging** | Every merge to `main` | CI, automatically |
| **Production** | The exact image already tested on staging | A version tag such as `v1.0.0`, plus your approval |

```mermaid
flowchart LR
    F["feature branch"] -->|"pull request, CI passes"| M["main"]
    M -->|"build image once"| S["staging"]
    S -->|"tag and approve"| P["production"]
```

### Hosting

| Part | Service | Free option | Limits to know |
|---|---|---|---|
| Frontend | Cloudflare, at `jobs.gouravks.com` | Yes | Always on |
| API and workers | Render, Docker web service, at `jobs-api.gouravks.com` | Yes | 0.1 CPU, 512 MB. Sleeps after 15 minutes without traffic and takes about a minute to wake, longer for a Java app |
| PostgreSQL | Neon | Yes | 1 GB, 100 compute hours a month, sleeps after 5 minutes idle |
| Redis | Render Key Value | Yes | Small, not persistent. Fine for rate limits and live events |

Checked December 2026. Confirm on [Render](https://render.com/docs/free) and [Neon](https://neon.com/docs/introduction/plans) before setup.

Two consequences shaped this design:

- **The browser simulation (FR-20) hides the wake-up time.** A visitor never lands on a blank page.
- **Workers that poll keep the database awake.** Running all month at the smallest size uses about 180 compute hours, over Neon's free 100. When the backend sleeps the database sleeps too, so the free setup works only while the backend is allowed to sleep. Do not add an uptime pinger to the free setup.

**Always-on upgrade:** a paid Render service with a small Render Postgres, about $13 a month at 2026 prices. Worth it once the demo gets regular visitors.

---

## 8. Backlog

**Points** measure complexity and risk, not hours: 1 trivial, 2 small, 3 normal, 5 involved, 8 large. Nothing is bigger than 8. A sprint here is about 18 points. How long that takes is unknown until you try: after sprint 1, note how many days it took and plan the rest from that.

**Definition of done, for every story**

- [ ] Acceptance criteria met, with automated tests
- [ ] CI is green
- [ ] The matching part of `SYSTEM_DESIGN.md` is updated
- [ ] You can explain the change without notes
- [ ] Merged through a pull request and checked on staging, once staging exists

| Epic | Outcome | When | Stories | Points |
|---|---|---|---|---|
| 1 | Foundation and first live link | Sprint 1 | 5 | 18 |
| 2 | A queue that is actually correct | Sprints 2 and 3 | 9 | 32 |
| 3 | Events and safe public access | Sprint 4 | 6 | 23 |
| 4 | The Queue Lab interface | Sprints 5 and 6 | 7 | 32 |
| 5 | Proof, operations and release | Sprint 7 | 5 | 17 |
| | **Total** | | **32** | **122** |

### Epic 1: Foundation and first live link (Sprint 1)

#### JQ-101 Clean up the repository (2 points)
Depends on: none
- [x] Rename the repository to `postgres-job-queue`
- [x] Update its description
- [x] Add the new `README.md`, `.env.example`, `CLAUDE.md` and `docs/`
- [x] Remove `README2.md`
- [x] Add topics (JQ-105 adds the website link)
- [x] Add an MIT `LICENSE`, a pull request template and issue templates
- [x] Turn on secret scanning and push protection

**Accepted when:** a fresh clone starts with `cp .env.example .env && docker compose up --build`.

#### JQ-102 Protect `main` and create the board (1 point)
Depends on: JQ-101
- [x] Require a pull request and passing checks on `main`
- [x] Create a GitHub Project with Backlog, Ready, In progress, In review, Done
- [x] Create one issue per story, with points, sprint and a parent epic

**Accepted when:** a direct push to `main` is refused.

#### JQ-103 Test harness and CI (5 points)
Depends on: JQ-101
- [x] Add Testcontainers for Postgres and Redis
- [x] Write tests for current behaviour first: submit, claim, retry, DLQ
- [x] GitHub Actions on every pull request: backend tests, frontend lint and build, Docker smoke test
- [x] Dependabot version updates and CodeQL
- [x] Turn on Dependabot alerts in the repository settings

**Accepted when:** a deliberately broken claim query turns CI red.

#### JQ-104 Upgrade the platform (5 points)
Depends on: JQ-103
- [x] Move to the newest supported Spring Boot 4.x and Java 21, following the official migration guide one step at a time
- [x] Rename the package from `com.example.backend` to `com.gouravks.jobqueue`
- [x] Remove the duplicate WebSocket dependency and the debug controllers
- [x] Add the Prometheus registry library

**Accepted when:** all existing behaviour works, and `/actuator/prometheus` responds locally.

#### JQ-105 First deployment (5 points)
Depends on: JQ-104
- [ ] Multi-stage Dockerfile, non-root user, JRE image, memory capped for 512 MB
- [ ] Publish the image to GitHub Container Registry, tagged with the commit
- [ ] Create Neon, Render and Cloudflare projects for staging. **You** create accounts and enter secrets
- [ ] Take the API address and allowed origins from configuration
- [ ] Lock down actuator to health only on public hosts
- [ ] Add the live link to the repository's website field

**Accepted when:** a merge to `main` appears on the staging link without manual steps. Record the cold start time in the README.

### Epic 2: A queue that is actually correct (Sprints 2 and 3)

#### JQ-201 Race-free idempotent submission (3 points)
Depends on: JQ-103
- [ ] Use the `submit` query, with a SHA-256 hash of type and canonical payload
- [ ] Return `201`, `200` or `409` as in FR-1 and FR-2

**Accepted when:** 50 simultaneous requests with one key create one row, and all 50 responses carry the same job ID with no 5xx.

#### JQ-202 Schema migration (3 points)
Depends on: JQ-103
- [ ] Add `V2__reliable_queue.sql` from section 6.3
- [ ] Create a tenant row before its first job
- [ ] Test the migration against a database that already holds V1 data

**Accepted when:** both an empty and a populated V1 database migrate cleanly.

#### JQ-203 Strict, fair claiming (8 points)
Depends on: JQ-202
- [ ] Implement the three claim statements in one short transaction
- [ ] Count the attempt at claim time
- [ ] Write ADR 001, 003

**Accepted when:** with 24 workers and one tenant holding 50 jobs, there are never more than 5 running. With one tenant holding 100 jobs and another holding 1, the single job is claimed within the first two claims.

#### JQ-204 Claim tokens and lease renewal (5 points)
Depends on: JQ-203
- [ ] Renew every 10 seconds from a separate scheduler
- [ ] Check the token on finish, renew and fail
- [ ] Record `STALE_RESULT_DROPPED` when a write affects no rows
- [ ] Write ADR 002, 004

**Accepted when:** a paused worker that wakes after its lease was taken cannot change the job. A 60-second job with a 30-second lease runs once.

#### JQ-205 Retry backoff and reaper (3 points)
Depends on: JQ-204
- [ ] Implement the `fail` and `reap` queries
- [ ] Mark some errors as not worth retrying: these go straight to the DLQ

**Accepted when:** a job that always kills its worker lands in the DLQ after exactly 3 attempts.

#### JQ-206 Backpressure (2 points)
Depends on: JQ-202
- [ ] Remove the check that rejects submissions while 5 jobs run
- [ ] Reject at 200 pending. A small overshoot under concurrency is acceptable

**Accepted when:** 20 jobs submitted at once are all accepted, and at most 5 run together.

#### JQ-207 Rate limiter (3 points)
Depends on: JQ-201
- [ ] Token bucket in one atomic Redis script: burst of 20, refill 1 a second
- [ ] Check for a replayed key first
- [ ] If Redis is down, allow the request, log it and count it
- [ ] Count only requests that were really blocked

**Accepted when:** tests cover burst, refill, replay and Redis being offline.

#### JQ-208 API v1 and error handling (3 points)
Depends on: JQ-201
- [ ] Move to `/api/v1`, validate all input, return problem+json with 400, 404, 409, 429
- [ ] Cursor paging on `(created_at, id)`
- [ ] Never return internal exception messages
- [ ] Publish OpenAPI and Swagger UI

**Accepted when:** no invalid request in the test suite produces a 5xx.

#### JQ-209 Graceful shutdown (2 points)
Depends on: JQ-204
- [ ] Stop claiming on SIGTERM, wait up to 20 seconds, then exit

**Accepted when:** restarting the container under load loses no jobs.

### Epic 3: Events and safe public access (Sprint 4)

#### JQ-301 Job handlers (3 points)
Depends on: JQ-205
- [ ] `JobHandler` interface and a registry by type
- [ ] The four job types in section 6.5, each with payload validation and a time limit

**Accepted when:** adding a new type needs one new class and its test.

#### JQ-302 Event timeline and fan-out (5 points)
Depends on: JQ-205
- [ ] Write a `job_events` row in the same transaction as each status change
- [ ] Publish to Redis after commit, and forward to WebSocket clients on every instance
- [ ] Write ADR 005

**Accepted when:** with two backend instances, a client on one sees events from jobs run on the other. A rolled-back change publishes nothing.

#### JQ-303 Sandbox sessions (5 points)
Depends on: JQ-208
- [ ] `POST /sessions` returns a signed, 24-hour token. The tenant comes only from the token
- [ ] Check it on REST, WebSocket connect and subscribe
- [ ] Limit session creation per IP address
- [ ] Write ADR 007

**Accepted when:** no request with token A can read, change or subscribe to anything in sandbox B.

#### JQ-304 Manage jobs (3 points)
Depends on: JQ-302
- [ ] Cancel, requeue one, requeue all, and the timeline in job details

**Accepted when:** cancelling a job at the moment it is claimed leaves one consistent result.

#### JQ-305 State endpoint and crash control (5 points)
Depends on: JQ-302, JQ-303
- [ ] `/state` returns counts, workers, visible jobs and `lastEventId` from one snapshot
- [ ] Crash control makes the worker abandon that one job without reporting. The process keeps running
- [ ] Use a 10-second lease for sandbox jobs, renewed every 3 seconds, so recovery is quick to watch

**Accepted when:** crashing a worker shows recovery within 20 seconds, and another sandbox is unaffected.

#### JQ-306 Clean-up job (2 points)
Depends on: JQ-303
- [ ] Hourly, delete expired sandboxes in batches

**Accepted when:** an expired sandbox and all its rows are gone after one run.

### Epic 4: The Queue Lab interface (Sprints 5 and 6)

#### JQ-401 Frontend foundation (3 points)
Depends on: JQ-105
- [ ] TypeScript in strict mode, Tailwind, TanStack Query, Vitest, Playwright
- [ ] Design tokens for colour, type and spacing in light and dark
- [ ] Fix the WebSocket hook so it connects once per session

**Accepted when:** 50 events in a row cause no reconnects.

#### JQ-402 Live state reducer (5 points)
Depends on: JQ-305, JQ-401
- [ ] Pure function: state plus event gives new state
- [ ] Ignore duplicates, and resync after a reconnect as in section 6.6

**Accepted when:** tests replay a recorded event log, with duplicates, and reach the same state as `/state`.

#### JQ-403 Queue Lab layout (5 points)
Depends on: JQ-402
- [ ] The screen in section 6.7 with no animation, on desktop and phone
- [ ] Loading, empty, error and offline states
- [ ] Job details panel with timeline

**Accepted when:** every action works by keyboard, and the layout holds at 360 px wide.

#### JQ-404 Motion (8 points)
Depends on: JQ-403
- [ ] Tokens travel between columns, lease rings drain and refill, retries loop back
- [ ] Display speed control: 0.5x, 1x, pause
- [ ] Grouping above 100 jobs, and the reduced motion version

**Accepted when:** submitting 50 jobs stays smooth on a mid-range phone, and no token jumps or duplicates.

#### JQ-405 "What just happened" panel (3 points)
Depends on: JQ-403
- [ ] Plain-language text for each event type, with the SQL and a link to the guide
- [ ] Prioritise rare events (crash, DLQ, duplicate) over routine ones
- [ ] Announce at a calm pace to screen readers

**Accepted when:** someone outside software reads five messages and can explain three.

#### JQ-406 Browser simulation (5 points)
Depends on: JQ-402
- [ ] A small in-browser queue that emits the same events into the same reducer
- [ ] Shown with a "Simulation" label while the backend wakes, then an offer to go live

**Accepted when:** the page is usable within 2 seconds with the backend switched off.

#### JQ-407 Guided tour (3 points)
Depends on: JQ-404, JQ-405
- [ ] Five steps, each asking for one click and then showing its effect
- [ ] Can be skipped and restarted

**Accepted when:** three people finish it without help. Fix what confused them.

### Epic 5: Proof, operations and release (Sprint 7)

#### JQ-501 Metrics and logs (3 points)
Depends on: JQ-302
- [ ] Queue depth, oldest waiting job, wait time, run time, attempts, lease expiries, stale results
- [ ] JSON logs carrying job, session and request IDs. Never log payloads or tokens
- [ ] Grafana dashboard in a separate Compose profile

**Accepted when:** you can find why a given job failed using only logs and metrics.

#### JQ-502 End-to-end tests (3 points)
Depends on: JQ-407
- [ ] Playwright: submit, retry to DLQ and requeue, crash and recover, duplicate key
- [ ] Automated accessibility checks

**Accepted when:** they pass on staging before each release.

#### JQ-503 Load and chaos tests (5 points)
Depends on: JQ-501
- [ ] k6 script for submission, and a script that kills a worker container every few seconds
- [ ] Publish method, machine, results and the first bottleneck in `docs/PERFORMANCE.md`

**Accepted when:** 10,000 jobs with random kills all end in `DONE` or `DLQ`, with none lost.

#### JQ-504 Production release (3 points)
Depends on: JQ-502
- [ ] Production services, version tag workflow with manual approval, custom domain
- [ ] Document and rehearse a rollback
- [ ] Write `docs/RUNBOOK.md`: stuck jobs, DLQ growth, database full, Redis down

**Accepted when:** you roll back to the previous version in under 5 minutes.

#### JQ-505 Final documentation (3 points)
Depends on: JQ-503, JQ-504
- [ ] Check `SYSTEM_DESIGN.md` line by line against the code
- [ ] README with the live link, a short recording and measured numbers
- [ ] Write a post about the hardest bug you fixed

**Accepted when:** an engineer who has never seen the project can explain the claim process after reading the guide.

---

## 9. How to work through a story

1. Move the issue to **In progress**. Create a branch such as `feat/JQ-203-strict-claiming`.
2. Open Claude Code in the repository, in plan mode, and use this prompt:

   > Read CLAUDE.md and story JQ-203 in docs/PRD.md, plus the sections it refers to. Propose a plan: files to change, tests to write first, and risks. Don't write code yet.

3. Question the plan until you understand it. Then:

   > Write the failing tests for the acceptance criteria first and show me that they fail. Then implement until they pass. Stay inside this story.

4. Run it yourself and read every changed line. Then, in a **new** session:

   > Review this branch against story JQ-203. Look for race conditions, missing tests and anything outside the story. List problems only.

5. Commit using Conventional Commits, for example `feat(queue): enforce tenant limit under lock`. Open the pull request, linked to the issue.
6. Wait for CI, squash merge, check staging, close the issue.

**Rules that keep this honest**

- One story per branch and per session.
- Never weaken a test to make it pass.
- If you can't explain the code, the story isn't done.

**What only you can do:** create hosting accounts, enter secrets and payment details, approve releases, judge whether the interface is clear, and run the user tests.

---

## 10. Risks

| Risk | Response |
|---|---|
| Scope grows and nothing ships | Staging is live at the end of sprint 1. New ideas go to SCALING.md |
| Spring Boot 4 upgrade takes too long | Give it two working days, then upgrade in smaller version steps and carry on |
| Java starts slowly on the free 0.1 CPU | Measure in JQ-105. The simulation covers it. Otherwise use the paid instance |
| Animation takes over the project | JQ-403 ships a complete static version first |
| Public demo is abused | Sandbox limits, payload caps, no network calls or submitted code, hourly clean-up |
| Free plans change | Everything is a container plus standard Postgres and Redis, so it can move |

## 11. If time is short

The smallest version worth showing is epic 1, epic 2, then JQ-302, 303, 305, 401, 402, 403 and 406: a correct queue, live, with a clean interface and no travelling animation. Release that as v0.9 and add the rest after.
