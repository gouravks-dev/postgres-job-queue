#!/usr/bin/env bash
# Checks a running stack from the outside: health, one job from submission to DONE, and the dashboard.
set -euo pipefail

api="${API_URL:-http://localhost:8080}"
ui="${UI_URL:-http://localhost:5173}"

retry() { # retry <seconds> <command...>
  local deadline=$((SECONDS + $1))
  shift
  until "$@"; do
    if ((SECONDS >= deadline)); then
      echo "Timed out: $*" >&2
      return 1
    fi
    sleep 1
  done
}

ready() { curl --fail --silent --output /dev/null --max-time 5 "$1"; }

job_is_done() {
  curl --fail --silent --max-time 5 -H "X-Tenant-Id: smoke" "$api/api/jobs/$job_id" |
    jq --exit-status '.status == "DONE"' >/dev/null
}

retry 120 ready "$api/actuator/health/readiness"
echo "API is ready"

job_id=$(curl --fail --silent --show-error --max-time 10 -X POST "$api/api/jobs" \
  -H "Content-Type: application/json" -H "X-Tenant-Id: smoke" \
  -d '{"payload": {"type": "smoke"}}' | jq --raw-output --exit-status .jobId)
echo "Submitted job $job_id"

retry 60 job_is_done
echo "Job finished"

metrics=$(curl --fail --silent --show-error --max-time 10 "$api/actuator/prometheus")
grep --quiet '^jobs_completed_total ' <<<"$metrics"
echo "Prometheus metrics are exported"

retry 60 ready "$ui"
echo "Dashboard is served"
