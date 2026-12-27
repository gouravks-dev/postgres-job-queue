# How this job queue works

A guide to the system and the ideas behind it. You need to know what a database and an API are. Everything else is explained here.

> **Status:** this describes the v1.0 design in [PRD.md](PRD.md). Each section is marked **Built** or **Planned**. Change the mark, and check the text against the code, as each story is merged.

| Section | Status | Story |
|---|---|---|
| 1. Why queues exist | Concept | |
| 2. The life of a job | Built, except cancel and requeue | JQ-304 |
| 3. Claiming without collisions | Built, tenant limit planned | JQ-203 |
| 4. Surviving crashes | Leases built, tokens and renewal planned | JQ-204 |
| 5. Retrying sensibly | Retries and DLQ built, backoff planned | JQ-205 |
| 6. Submitting safely | Built, race fix planned | JQ-201 |
| 7. Sharing fairly | Planned | JQ-203 |
| 8. Protecting the system | Basic version built | JQ-206, JQ-207 |
| 9. Showing it live | Basic version built | JQ-302 |

---

## 1. Why queues exist

Suppose a user uploads a video and your server must convert it, which takes two minutes. If the server does this while the user waits, the browser may time out, a restart loses the work, and a hundred uploads at once overwhelm the machine.

A job queue separates **accepting** work from **doing** it:

1. The API writes down "convert this video" and answers immediately.
2. A **worker** picks up the note later and does the work.
3. The user sees progress along the way.

Think of a restaurant. The waiter doesn't cook. They pin an order to the rail and go back to serving. Cooks take orders when they are free. If it gets busy, the rail fills up, but nobody is turned away at the door.

The rest of this guide is about one question: **what can go wrong with the rail?** Two cooks may take the same order. A cook may walk out halfway through. One table may order fifty dishes and starve everyone else.

---

## 2. The life of a job

```mermaid
stateDiagram-v2
    [*] --> PENDING: submitted
    PENDING --> RUNNING: claimed
    RUNNING --> DONE: finished
    RUNNING --> PENDING: failed or crashed, attempts left
    RUNNING --> DLQ: no attempts left
    PENDING --> CANCELLED: cancelled
    DLQ --> PENDING: requeued by a person
```

A job is one row in the `jobs` table, and its `status` says where it is. A row in a database survives restarts, which is the first promise of a queue: **once accepted, a job is not forgotten.**

**Why a database table and not Kafka or RabbitMQ?** They are excellent tools, but each is another system to run, secure and learn. Postgres is already durable, already understood, and lets you inspect the queue with ordinary SQL. The price is a lower ceiling. [SCALING.md](SCALING.md) covers when that ceiling matters.

---

## 3. Claiming without collisions

Two workers look for work at the same moment. The obvious code is wrong:

```sql
SELECT id FROM jobs WHERE status = 'PENDING' LIMIT 1;   -- both workers see job 7
UPDATE jobs SET status = 'RUNNING' WHERE id = 7;        -- both run job 7
```

This is a **race condition**: the answer was true when read, and out of date when used. It rarely shows up on a laptop, and reliably shows up in production.

The first fix is to lock the row while reading it, with `FOR UPDATE`. Now the second worker waits. That is correct but slow, since every worker queues behind the same row.

The real fix adds two words:

```sql
SELECT id FROM jobs
WHERE status = 'PENDING'
ORDER BY run_at
LIMIT 1
FOR UPDATE SKIP LOCKED;
```

`SKIP LOCKED` means "if someone else is holding that row, pretend it isn't there and give me the next one". Workers never wait for each other and never take the same job.

> **We tested this.** 16 workers claimed 400 jobs at the same time. All 400 were claimed, none twice.

**The lock is held for milliseconds only.** The worker marks the job `RUNNING`, commits, and *then* does the work. Holding a database lock through a two-minute job would tie up a connection and stop the database cleaning up old rows.

But this creates the next problem: once the lock is gone, what happens if the worker dies?

---

## 4. Surviving crashes

A worker claims a job and its machine loses power. The row says `RUNNING` forever. Nobody is running it.

### Leases

Instead of owning a job, a worker **borrows** it: "this is mine for 30 seconds". If the lease runs out, a background task called the **reaper** puts the job back.

A long job would outlive its lease, so a healthy worker **renews** it every few seconds. Renewal is a heartbeat: silence means trouble.

### The worker that wasn't dead

Now a subtle case. Worker A pauses for 40 seconds, perhaps on a slow garbage collection. Its lease expires and worker B takes the job. Then A wakes up, unaware, and writes its result over B's.

No timeout can prevent this, because **you cannot tell a dead worker from a slow one**. That is a basic fact of distributed systems, not a flaw in this one.

The answer is a **claim token**, a new random ID issued with every claim. Every write must present it:

```sql
UPDATE jobs SET status = 'DONE'
WHERE id = :id AND claim_token = :my_token AND status = 'RUNNING';
```

A's token is out of date, so its update changes zero rows and the result is dropped. This idea is known as **fencing**.

### At least once

Notice what the token does *not* do. It protects our table, but if the job sent an email, both A and B may have sent it. So the honest promise is **at-least-once** delivery: every job runs, and occasionally one runs twice.

That is why job handlers should be **idempotent**: doing it twice has the same effect as doing it once. "Set the balance to 100" is idempotent. "Add 10 to the balance" is not.

---

## 5. Retrying sensibly

Some failures fix themselves: a network blip, a busy service. Others never will: a corrupt file.

**Backoff.** Retrying at once usually hits the same problem, so each retry waits longer, up to 2 seconds, then 4, then 8, with a cap.

**Jitter.** Suppose a service goes down and 1,000 jobs fail together. With fixed delays all 1,000 retry together, and knock it over again. This is a **thundering herd**. Picking a random wait between zero and the limit spreads them out.

**The dead letter queue.** After three attempts we stop. The job moves to `DLQ` with its last error, out of the way of healthy work, until a person looks at it and requeues it.

**Counting attempts at the start.** If attempts were counted only when a job reports failure, a job that crashes its worker would never be counted and would come back forever. Such a job is called a **poison message**. Counting when the job *starts* catches it.

---

## 6. Submitting safely

A client submits a job and the connection drops before the reply. Did it work? The client can't know, so it sends again. Now there may be two jobs, and maybe two payments.

The client attaches an **idempotency key**, a unique ID for this intention. The server promises one job per key, however often it is sent.

The tempting version checks first and inserts second. That is the race from section 3 again. So the database decides, with a unique index:

```sql
INSERT INTO jobs (...) VALUES (...)
ON CONFLICT (tenant_id, idempotency_key) WHERE idempotency_key IS NOT NULL
DO NOTHING;
```

One request wins. The others insert nothing, read the winner's job and return it.

> **We tested this.** 50 simultaneous requests with one key: 50 successful answers, one job.

**A general lesson:** when correctness matters under concurrency, let one place decide, and make it the place that can do so atomically.

---

## 7. Sharing fairly

A **tenant** is a customer, or here a visitor's sandbox. They share the workers, so one tenant submitting 10,000 jobs should not block everyone else. That is the **noisy neighbour** problem.

Two rules handle it.

**A limit.** Each tenant may run at most 5 jobs at once. This is harder than it sounds. The first version counted running jobs and claimed one in a single query. When 12 workers did that together, each saw a low count and each claimed. We measured 9 to 12 running jobs against a limit of 5.

`SKIP LOCKED` could not help, because the workers were taking *different* job rows. They were breaking a rule about the **group**, and nothing was protecting the group. This kind of bug is called **write skew**.

The fix is to lock something that stands for the group: the tenant's own row. Lock the tenant, count, claim, release. Only one worker at a time can decide for a given tenant, and different tenants never block each other.

> **We tested this.** 24 workers, 50 waiting jobs, 20 runs: never more than 5 running.

**Taking turns.** Workers pick the tenant that was served longest ago. With one tenant holding 100 jobs and another holding 1, the single job is served second, not 101st.

---

## 8. Protecting the system

**Rate limiting** controls how fast work arrives. We use a **token bucket**: a bucket holds 20 tokens, each submission takes one, and one drips back every second. Short bursts are fine, sustained floods are not. The older approach, counting per minute, allows a double burst either side of the minute boundary.

The count lives in Redis, so every server shares it. Reading and updating happen in one atomic script, for the reason you now expect.

**Backpressure** controls how much work is waiting. A queue that accepts everything doesn't solve overload, it hides it, and jobs finish hours late. At 200 waiting jobs we say no with a `429`, so the client can react.

**When Redis fails**, submissions are allowed through. The limiter protects the service and is not worth an outage of its own. That is called **failing open**. A login check should do the opposite and fail closed.

---

## 9. Showing it live

The page updates without asking repeatedly, because the server pushes events over a **WebSocket**.

**Commit first, announce second.** If we announced "job done" and the database then rolled back, the page would show something that never happened.

**Several servers.** A worker on server 1 finishes a job, but the browser is connected to server 2. So events go through Redis, which passes them to every server.

**Lost events.** A phone in a lift misses some. Rather than guarantee delivery of every message, the page reloads the full state when it reconnects, then continues from there. Snapshot plus stream is simpler than a perfect stream, and it repairs itself.

---

## 10. A job from start to finish

```mermaid
sequenceDiagram
    participant B as Browser
    participant A as API
    participant P as Postgres
    participant W as Worker
    B->>A: Submit job with key
    A->>P: Insert, or find the existing job
    A-->>B: 201 with job ID
    W->>P: Lock tenant, count, claim job
    P-->>W: Job and claim token
    W-->>B: JOB_CLAIMED
    loop every 10 seconds
        W->>P: Renew lease
    end
    W->>P: Finish, with token
    W-->>B: JOB_DONE
```

---

## 11. What this design gives up

Every choice costs something.

| We chose | We gave up |
|---|---|
| Postgres as the queue | Very high throughput |
| Polling | Instant pickup, since a job may wait up to a second |
| At-least-once | The comfort of exactly-once, which can't really be had |
| One lock per tenant | Maximum claim speed for a single huge tenant |
| Fairness between tenants | Strict first-in, first-out order overall |

## 12. Test yourself

1. Why isn't `FOR UPDATE` alone enough?
2. A worker finishes a job after its lease expired. What happens to its result?
3. Why is an attempt counted at the start?
4. `SKIP LOCKED` stops double claims. Why doesn't it enforce the tenant limit?
5. Which parts of an "email the invoice" job would you make idempotent, and how?

## 13. Words to know

| Term | Meaning |
|---|---|
| At-least-once | Every job runs, sometimes more than once |
| Backoff | Waiting longer after each failure |
| Backpressure | Refusing work before the system is overwhelmed |
| Dead letter queue | Where jobs go after their last attempt |
| Fencing | Rejecting writes from an outdated owner |
| Idempotent | Doing it twice has the same effect as once |
| Jitter | Randomness that stops retries lining up |
| Lease | Temporary ownership with an expiry time |
| Poison message | A job that fails every time it is tried |
| Race condition | A result that depends on accidental timing |
| Write skew | Separate changes that are each valid but break a shared rule together |

**Go deeper:** the PostgreSQL manual on [explicit locking](https://www.postgresql.org/docs/current/explicit-locking.html), and *Designing Data-Intensive Applications* by Martin Kleppmann, on transactions and distributed systems.
