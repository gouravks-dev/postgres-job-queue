# Postgres Job Queue

A multi-tenant background job queue built on PostgreSQL, with leased workers, automatic retries, a dead letter queue and a live dashboard.

[![CI](https://github.com/gouravks-dev/postgres-job-queue/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/gouravks-dev/postgres-job-queue/actions/workflows/ci.yml)
![Java 21](https://img.shields.io/badge/Java-21-orange)
![Spring Boot 4.2](https://img.shields.io/badge/Spring%20Boot-4.2-6DB33F)
![PostgreSQL 15](https://img.shields.io/badge/PostgreSQL-15-4169E1)
![Redis 7](https://img.shields.io/badge/Redis-7-DC382D)
![React 19](https://img.shields.io/badge/React-19-61DAFB)

Clients submit jobs over REST. Workers claim them from a Postgres table with `FOR UPDATE SKIP LOCKED`, so no separate message broker is needed. Every status change is pushed to the dashboard over WebSocket.

The job itself is simulated: a worker sleeps for two seconds, then succeeds or fails. The project is about the queue around it.

**Contents:** [Features](#features) · [Architecture](#architecture) · [Quick start](#quick-start) · [How it works](#how-it-works) · [API](#api) · [WebSocket events](#websocket-events) · [Configuration](#configuration) · [Observability](#observability) · [Testing](#testing) · [Design decisions](#design-decisions) · [Known limitations](#known-limitations) · [Documents](#project-documents)

## Features

- **Safe concurrent claiming:** workers on any number of instances can poll the same table without claiming the same pending job twice.
- **Crash recovery:** each claim holds a 30-second lease. If a worker dies, the job becomes claimable again when the lease expires.
- **Retries and dead letter queue:** a failed job is retried up to three attempts in total, then moved to `DLQ` with its last error.
- **Idempotent submission:** an optional key, unique per tenant, returns the existing job instead of creating a duplicate.
- **Per-tenant limits:** 10 submissions a minute, counted in Redis, and a target of 5 running jobs.
- **Live dashboard:** React UI with summary counts, status filter, paging and a DLQ tab.

## Architecture

```mermaid
flowchart LR
    UI["React dashboard"] -->|REST| API["Job API"]
    WS["STOMP broker"] -->|live updates| UI
    subgraph backend["Spring Boot instance"]
        API
        W["Worker threads x4"]
        WS
    end
    API -->|rate limit counters| R[("Redis")]
    API -->|insert and query jobs| P[("PostgreSQL")]
    W -->|claim and update jobs| P
    API --> WS
    W --> WS
```

The API and the workers run in the same Spring Boot process. Set `jobs.worker.enabled=false` to run an instance that only serves the API.

| Path | Contents |
|---|---|
| `backend/.../controller`, `service` | REST endpoints, submission and query logic |
| `backend/.../worker` | Polling, claiming, processing, retry and DLQ handling |
| `backend/.../repository` | JPA repository, including the native claim query |
| `backend/.../ratelimit`, `tenant` | Redis rate limiter, tenant resolution from the request header |
| `backend/.../ws`, `metrics` | WebSocket publishing, Micrometer counters |
| `backend/src/main/resources/db/migration` | Flyway schema |
| `frontend/src` | React dashboard and STOMP client |

## Quick start

You need Docker with Compose.

```bash
git clone https://github.com/gouravks-dev/postgres-job-queue.git
cd postgres-job-queue
cp .env.example .env
docker compose up --build
```

| Service | Address |
|---|---|
| Dashboard | http://localhost:5173 |
| API | http://localhost:8080 |
| Health | http://localhost:8080/actuator/health |

Submit a job and watch it move from `PENDING` to `RUNNING` to `DONE`:

```bash
curl -X POST http://localhost:8080/api/jobs \
  -H "Content-Type: application/json" \
  -H "X-Tenant-Id: user1" \
  -d '{"payload": {"type": "demo"}, "idempotencyKey": "job-1"}'
```

Set `"shouldFail": true` in the payload to see retries and the DLQ. Other jobs also fail at random about 10% of the time, on purpose, so that retries show up in normal use. Change this with `RANDOM_FAILURE_PERCENT` in `.env`.

Stop with `docker compose down`. Add `-v` to delete the database as well.

### Run without containers for the apps

Needs JDK 21 or later and Node 20.19 or later. The backend defaults match `.env.example`.

```bash
docker compose up -d postgres redis
(cd backend && sh mvnw spring-boot:run)
(cd frontend && npm ci && npm run dev)     # in a second terminal
```

## How it works

### Job lifecycle

```mermaid
stateDiagram-v2
    [*] --> PENDING: submitted
    PENDING --> RUNNING: claimed, lease set
    RUNNING --> DONE: success
    RUNNING --> PENDING: failed, attempts left
    RUNNING --> RUNNING: lease expired, claimed again
    RUNNING --> DLQ: third failure
    DONE --> [*]
    DLQ --> [*]
```

### Claiming a job

Each worker thread polls once a second. In one short transaction it:

1. Selects the oldest job that is `PENDING`, or `RUNNING` with an expired lease, for a tenant that has fewer than 5 active jobs.
2. Locks that row with `FOR UPDATE SKIP LOCKED`, so other workers pass over it instead of waiting.
3. Sets `status = 'RUNNING'` and `lease_until = now + 30s`, then commits.

The work happens after the commit, so no row lock is held while a job runs.

### Delivery guarantee

Delivery is **at least once**. A job whose worker crashes, or that runs longer than its lease, is claimed again. Real job handlers should therefore be idempotent.

### Idempotent submission

A partial unique index on `(tenant_id, idempotency_key)` enforces one job per key. A repeated request returns the original `jobId` with `"deduplicated": true`. Repeated requests still count towards the rate limit.

## API

Send the tenant in the `X-Tenant-Id` header. Without it, requests use `default-tenant`. A tenant can only read its own jobs.

| Method | Path | Description |
|---|---|---|
| `POST` | `/api/jobs` | Submit a job |
| `GET` | `/api/jobs/{jobId}` | Get one job |
| `GET` | `/api/jobs?status=&page=0&size=20` | List jobs, newest first. `status` is optional: `PENDING`, `RUNNING`, `DONE` or `DLQ` |
| `GET` | `/api/jobs/dlq?page=0&size=20` | List dead-lettered jobs |
| `GET` | `/api/jobs/summary` | Counts by status |

`POST /api/jobs` takes a JSON `payload` (required) and an `idempotencyKey` (optional, up to 200 characters), and returns:

```json
{
  "jobId": "5b0c2f0e-6c0b-4a55-9d0e-0f6c3c1c8a11",
  "status": "PENDING",
  "deduplicated": false
}
```

Errors share one JSON shape: `timestamp`, `status`, `error`, `message`, `path`, `tenantId`.

| Status | `error` | Cause |
|---|---|---|
| 404 | `NOT_FOUND` | The job doesn't exist or belongs to another tenant |
| 429 | `RATE_LIMIT_EXCEEDED` | More than 10 submissions in the current minute. Sends `Retry-After: 60` |
| 429 | `QUOTA_EXCEEDED` | The tenant already has 5 jobs in `RUNNING` |
| 500 | `INTERNAL_ERROR` | Any other error, currently including invalid input |

## WebSocket events

Connect a STOMP client to `ws://localhost:8080/ws` and subscribe to:

| Topic | Event | Fields |
|---|---|---|
| `/topic/tenant/{tenantId}/jobs` | `JOB_UPDATED` | `jobId`, `status`, `attempts`, `maxAttempts`, `updatedAt` |
| `/topic/tenant/{tenantId}/summary` | `SUMMARY_UPDATED` | `pending`, `running`, `done`, `dlq`, `timestamp` |

## Configuration

Worker settings live in `backend/src/main/resources/application.yml` and can be overridden with environment variables.

| Property | Default | Meaning |
|---|---|---|
| `jobs.worker.enabled` | `true` | Run workers in this instance |
| `jobs.worker.concurrency` | `4` | Worker threads per instance |
| `jobs.worker.poll-interval-ms` | `1000` | Delay between polls, per thread |
| `jobs.worker.lease-seconds` | `30` | Lease length. Keep it longer than your slowest job |

The rate limit (10 a minute), running quota (5) and maximum attempts (3) are constants in the code. With the default four threads, a single instance never reaches the quota of 5.

## Observability

- **Health:** `/actuator/health`, with `/liveness` and `/readiness` probes.
- **Metrics:** `/actuator/metrics/{name}` for `jobs_submitted_total`, `jobs_completed_total`, `jobs_failed_total`, `jobs_retried_total`, `jobs_dlq_total` and `jobs_concurrency_quota_blocked_total`.
- **Prometheus:** the same metrics in scrape format at `/actuator/prometheus`.
- **Logs:** key events carry the tenant and job ID, for example `event=JOB_CLAIMED`.

## Testing

Docker must be running, because the backend tests start real Postgres and Redis containers.

```bash
(cd backend && ./mvnw verify)                             # coverage report in target/site/jacoco
(cd frontend && npm ci && npm run lint && npm run build)
bash scripts/smoke-test.sh                                # needs a running stack
```

Set `RANDOM_FAILURE_PERCENT=0` in `.env` before a smoke test, so the job cannot fail by chance.

Every pull request to `main` must pass the backend tests, frontend checks, a full Docker Compose smoke test and a dependency review. CodeQL scans the code as well.

| Area | What the tests prove |
|---|---|
| Claiming | 8 parallel workers never claim one job twice (20 runs), oldest first, expired leases are taken back, valid ones are not |
| Processing | Success, retry, and the dead letter queue after three failures |
| Submission | Idempotency keys per tenant, and the rate limit |
| Queries | Tenants cannot see each other's jobs, filters, paging, summary |
| End to end | Jobs travel from HTTP request to `DONE` or `DLQ` with real workers, and live updates arrive over WebSocket |

## Design decisions

| Decision | Why | Cost |
|---|---|---|
| Postgres as the queue | One durable store, jobs can be inspected with SQL, no broker to run | Throughput is bounded by the database |
| `SKIP LOCKED` claims | Workers never block each other on a locked job | Needs polling, which adds up to about a second of latency |
| Leases instead of long row locks | Survives worker crashes, keeps transactions short | A slow job can run twice |
| Fixed-window rate limit in Redis | One atomic increment, shared by all instances | Allows a burst across a minute boundary |
| STOMP push for the UI | Updates arrive without polling | The in-memory broker only reaches clients on the same instance |

## Known limitations

- **No authentication.** `X-Tenant-Id` is trusted as sent, and WebSocket topics are open. Put an authenticated gateway in front before any real use.
- **The running quota is approximate.** Workers that claim at the same instant read the same count, so a tenant can briefly exceed 5 when several instances are running.
- **Leases are not renewed or checked on completion.** A job that outlives its lease can run twice, and the late worker can still overwrite the result.
- **A crash does not count as an attempt.** A job that kills its worker every time is reclaimed indefinitely and never reaches the DLQ.
- **Retries have no backoff.** A failed job is eligible again at the next poll.
- **Simultaneous requests with the same new idempotency key** create only one job, but the losing request can get a 500 instead of the existing job.
- **Test gaps.** The frontend has no automated tests yet, and the limitations above have no tests until they are fixed.

## Project documents

| Document | Read it for |
|---|---|
| [System design guide](docs/SYSTEM_DESIGN.md) | How the queue works and the concepts behind it, explained from the beginning |
| [Requirements and backlog](docs/PRD.md) | What is planned for v1.0, story by story |
| [Scaling and ideas](docs/SCALING.md) | How the design would change from 100 thousand to 100 million users |

## Roadmap

Version 1.0 fixes the limitations above, then adds a public live demo with an animated view of the queue at work. The full backlog is in [docs/PRD.md](docs/PRD.md).

## License

[MIT](LICENSE)
