# Job Queue: instructions for Claude Code

A multi-tenant job queue on PostgreSQL. Java and Spring Boot in `backend/`, React in `frontend/`.

## Read first
- `docs/PRD.md`: requirements and stories. Work on one story at a time and stay inside it.
- `docs/SYSTEM_DESIGN.md`: how it works and why.

## Commands
- Everything: `cp .env.example .env && docker compose up --build`
- Backend tests and coverage: `cd backend && ./mvnw verify` (Docker must be running, for Testcontainers)
- Smoke test against a running stack: `bash scripts/smoke-test.sh`
- Frontend: `cd frontend && npm ci && npm run lint && npm run build`

Update this list when a story adds a command.

## How to work
1. Plan first: files, tests, risks. Wait for approval before writing code.
2. Write failing tests from the acceptance criteria, then implement.
3. Run the tests and show the result. Never say something passes without running it.
4. Update the matching section of `docs/SYSTEM_DESIGN.md`.
5. Explain the change in plain words, including what could still go wrong.

Never weaken, skip or delete a test to get a green build. If a requirement looks wrong, say so and stop.

## Rules for the queue (from epic 2 onwards)
- Keep transactions short. Never run a job inside one.
- The three claim statements stay separate, in one READ COMMITTED transaction. Do not merge them.
- Lock tenants with `FOR NO KEY UPDATE`, not `FOR UPDATE`.
- Every write to a running job checks `claim_token`. Zero rows changed means the job was lost: drop the result.
- Count the attempt at claim time.
- Publish events only after commit.
- Test concurrency against real Postgres with Testcontainers, never with mocks or H2.

## Security
- After JQ-303 the tenant comes only from the verified session token, never from a header or body.
- Never commit secrets. Never log payloads or tokens.
- No job type may make network calls or run submitted code.

## Database
- Never edit a merged migration. Add a new one.

## Git
- Branches: `feat/JQ-203-short-name`. Commits: Conventional Commits.
- Never push to `main`, merge, tag or deploy without being asked.
