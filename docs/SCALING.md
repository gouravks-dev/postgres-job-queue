# Scaling and future ideas

A brainstorm, not a commitment. Nothing here is needed for v1.0. Pick from it later.

---

## Part 1: Growing from 100 thousand to 100 million users

### The assumptions

"Users" alone says nothing about load, so turn it into jobs per second. Change these numbers and the answers change with them.

- 10% of users are active on a given day
- Each active user creates 10 jobs a day
- The peak is 5 times the daily average
- A job runs for 2 seconds and causes about 4 database writes
- A job with its events takes about 2 KB
- 5% of daily active users are connected at the same moment at peak

| Total users | Jobs a day | Average jobs/s | Peak jobs/s | Jobs running at peak | Peak writes/s | Live connections | New data a day |
|---|---|---|---|---|---|---|---|
| 100 thousand | 100 thousand | 1.2 | 6 | 12 | 23 | 500 | 0.2 GB |
| 1 million | 1 million | 12 | 58 | 116 | 231 | 5,000 | 2 GB |
| 10 million | 10 million | 116 | 579 | 1,157 | 2,315 | 50,000 | 20 GB |
| 100 million | 100 million | 1,157 | 5,787 | 11,574 | 23,148 | 500,000 | 200 GB |

"Jobs running at peak" is **Little's law**: arrival rate multiplied by time in the system. It tells you how many worker slots you need.

**The surprise:** a million users is only about 58 jobs a second. A well-indexed Postgres handles that comfortably. The usual mistake is adding Kafka at this stage. The throughput guidance below is reasoning, not measurement, so load test before each step.

### 100 thousand users: keep it simple

**Shape:** one database, two service instances for availability, one Redis.

**What hurts first:** not speed. It's a bad deploy, no backups, or nobody noticing a stuck queue.

**Do**
- Run a paid, always-on database with point-in-time recovery. Practise a restore
- Alert on the age of the oldest waiting job. It's the best single health number for a queue
- Delete or archive finished jobs after 30 days

### 1 million users: separate the parts

**What hurts first:** slow jobs competing with API requests for CPU and connections. Too many database connections. A `jobs` table swollen with finished rows.

**Do**
- Run API and workers as separate deployments, and scale workers on queue age
- Add PgBouncer. Check that nothing depends on session state
- Partition finished jobs by day and drop old partitions, which is far cheaper than deleting rows
- Tune autovacuum for `jobs`, because constant updates leave dead rows behind
- Give slow and fast job types separate worker pools

### 10 million users: reduce the work per job

**What hurts first:** the claim query, called thousands of times a second, and write volume. 50,000 live connections.

**Do**
- Claim jobs in batches, and finish them in batches
- Track tenants that have work in a small "ready" table, so claiming never scans idle tenants
- Keep only live jobs in the hot table. Move history to separate storage
- Give live updates their own service, and send summaries instead of every event
- Read dashboards from a replica
- Measure whether to replace Postgres as the queue. Batching may well be enough

### 100 million users: divide the system

**What hurts first:** one of everything. One database, one region, one place to fail.

**Do**
- Divide tenants into **cells**: complete, independent copies of the system, each serving a share of tenants. A failure hurts one cell, not everyone
- Add a thin routing layer that knows which cell owns a tenant. Give the largest tenants their own
- Consider Kafka or a cloud queue to absorb submissions, with Postgres as the record of state
- Run in several regions, with each tenant living in one
- Send events to an analytics store such as ClickHouse
- Plan capacity, cost per million jobs, and on-call rotas. At this size people and process are part of the design

### Summary

| | 100 thousand | 1 million | 10 million | 100 million |
|---|---|---|---|---|
| Queue | One Postgres | One Postgres, partitioned | Postgres with batching, or a broker | Cells, probably with a broker |
| Workers | In the API service | Separate, autoscaled | Pools by job type | Pools per cell |
| Live updates | In the API service | Same, Redis fan-out | Dedicated service | Dedicated, per region |
| History | Same table, 30 days | Partitions | Object storage | Analytics store |
| Main risk | Operations | Shared resources | Database writes | Failures spreading |

### Would a different queue be better?

| Option | Good when | Watch out for |
|---|---|---|
| Postgres | Jobs must commit together with business data, moderate volume | Table bloat, throughput ceiling |
| RabbitMQ | Many workers, routing, low latency | Another system to run, history is not kept |
| Kafka | Huge ordered streams, many readers, replay | Awkward for single-job retries and delays |
| Amazon SQS | You want none of the operations | Little visibility into waiting jobs, tied to one cloud |
| Temporal | Long processes with many steps | A new programming model to learn |

---

## Part 2: Feature ideas

Effort is relative: S is days, M is a week or two, L is longer.

### Strong next steps

| Idea | Why it's worth it | Effort |
|---|---|---|
| Scheduled and recurring jobs | The most requested queue feature. Raises good questions about time zones and missed runs | M |
| Priorities | Simple to explain, but needs protection so low priority is not starved | S |
| Signed webhooks on completion | Makes it useful to other apps. Must block calls to private addresses | M |
| Job progress | Looks great in the Queue Lab | S |
| API keys | First step from demo to product | M |
| Java client library | Shows API design skill | M |

### Bigger bets

| Idea | Why it's worth it | Effort |
|---|---|---|
| Workflows: run B after A, in parallel, then join | Turns the queue into an orchestrator, with a striking visual | L |
| Failure lab | Visitors slow the database or cut Redis and watch the system cope | L |
| Compare mode | The same burst with and without `SKIP LOCKED`, or with and without jitter, side by side | M |
| AI help for the DLQ | Group similar failures, suggest a cause, wait for human approval before requeueing | M |
| Kubernetes with autoscaling on queue age | Matches platform engineering roles | M |

**Pick first:** compare mode. It's unusual, it teaches the core idea in seconds, and it reuses the browser simulation, so it adds no running cost.

### Choosing what to build

Before moving anything into the PRD, answer three questions:

1. What would a visitor understand, or a client be able to do, that they can't today?
2. What new failure does it introduce?
3. How will you test that failure?
