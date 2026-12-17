#!/bin/bash
# Soak Test Report Generator — queries Prometheus and produces a markdown report.
# Usage: ./soak-report.sh [output-file]
# If no output file specified, writes to stdout.
#
# A criterion passes only on observed data (#4057): missing data prints n/a and the verdict is UNKNOWN,
# which counts against the overall result. Env: PROM_URL, MGMT_URL, SOAK_CSV (the k6 CSV written by run.sh).
set -euo pipefail

PROM_URL="${PROM_URL:-http://localhost:9090}"
MGMT_URL="${MGMT_URL:-http://localhost:8080}"
SOAK_CSV="${SOAK_CSV:-}"
OUTPUT="${1:-/dev/stdout}"

# shellcheck source=soak-common.sh
source "$(dirname "${BASH_SOURCE[0]}")/soak-common.sh"

# ── Helpers ────────────────────────────────────────────────────────────────────

# Percent change label; ABSENT or n/a input is "unknown", never "stable".
trend_label() {
    local change="$1"
    if [ "$change" = "n/a" ]; then
        echo "unknown"
    elif [ "$(echo "$change < -5" | bc)" = "1" ]; then
        echo "improving"
    elif [ "$(echo "$change > 10" | bc)" = "1" ]; then
        echo "degrading"
    else
        echo "stable"
    fi
}

# err_pct = errors * 100 / total; n/a when either is absent or nothing was served.
compute_error_pct() {
    local err="$1" total="$2"
    if ! all_present "$err" "$total" || [ "$(echo "$total > 0" | bc)" != "1" ]; then
        echo "n/a"
    else
        echo "scale=2; $err * 100 / $total" | bc
    fi
}

# PASS/FAIL from a bc condition over present inputs, UNKNOWN when any input is absent.
verdict_of() {
    local fail_condition="$1"
    shift
    if ! all_present "$@"; then
        echo "UNKNOWN"
    elif [ "$(echo "$fail_condition" | bc)" = "1" ]; then
        echo "FAIL"
    else
        echo "PASS"
    fi
}

# ── Gather All Metrics ────────────────────────────────────────────────────────

# Heap
heap_hour1=$(prom_query_all 'max_over_time(jvm_memory_used_bytes{area="heap"}[30m] offset 3h)')
heap_hour2=$(prom_query_all 'max_over_time(jvm_memory_used_bytes{area="heap"}[30m] offset 2h)')
heap_hour3=$(prom_query_all 'max_over_time(jvm_memory_used_bytes{area="heap"}[30m] offset 1h)')
heap_hour4=$(prom_query_all 'max_over_time(jvm_memory_used_bytes{area="heap"}[30m])')
heap_hour1_mb=$(fmt_bytes_to_mb "$heap_hour1" 0)
heap_hour2_mb=$(fmt_bytes_to_mb "$heap_hour2" 0)
heap_hour3_mb=$(fmt_bytes_to_mb "$heap_hour3" 0)
heap_hour4_mb=$(fmt_bytes_to_mb "$heap_hour4" 0)
heap_change=$(fmt_pct_change "$heap_hour1" "$heap_hour4")

# GC
gc_max_s=$(prom_query 'max(max_over_time(jvm_gc_pause_seconds_max[1h]))')
if is_absent "$gc_max_s"; then
    gc_max_ms="n/a"
else
    gc_max_ms=$(echo "scale=1; $gc_max_s * 1000" | bc)
fi

# P99 latency per hour: k6's own http_req_duration P99 (ms) from the k6 CSV; the node emits no
# request-latency histogram.
p99_h1_ms=$(k6_p99_ms "$SOAK_CSV" 1)
p99_h2_ms=$(k6_p99_ms "$SOAK_CSV" 2)
p99_h3_ms=$(k6_p99_ms "$SOAK_CSV" 3)
p99_h4_ms=$(k6_p99_ms "$SOAK_CSV" 4)
p99_change=$(fmt_pct_change "$p99_h1_ms" "$p99_h4_ms")
p99_h1_ms=$(fmt_ms "$p99_h1_ms")
p99_h2_ms=$(fmt_ms "$p99_h2_ms")
p99_h3_ms=$(fmt_ms "$p99_h3_ms")
p99_h4_ms=$(fmt_ms "$p99_h4_ms")

# Error rate and request rate per hour. No 5xx series is a real zero (`or vector(0)`); a missing request
# total is not.
err_h1=$(prom_query 'sum(rate(aether_http_requests_total{status=~"5.."}[1h] offset 3h)) or vector(0)')
req_h1=$(prom_query 'sum(rate(aether_http_requests_total[1h] offset 3h))')
err_h2=$(prom_query 'sum(rate(aether_http_requests_total{status=~"5.."}[1h] offset 2h)) or vector(0)')
req_h2=$(prom_query 'sum(rate(aether_http_requests_total[1h] offset 2h))')
err_h3=$(prom_query 'sum(rate(aether_http_requests_total{status=~"5.."}[1h] offset 1h)) or vector(0)')
req_h3=$(prom_query 'sum(rate(aether_http_requests_total[1h] offset 1h))')
err_h4=$(prom_query 'sum(rate(aether_http_requests_total{status=~"5.."}[1h])) or vector(0)')
req_h4=$(prom_query 'sum(rate(aether_http_requests_total[1h]))')

err_pct_h1=$(compute_error_pct "$err_h1" "$req_h1")
err_pct_h2=$(compute_error_pct "$err_h2" "$req_h2")
err_pct_h3=$(compute_error_pct "$err_h3" "$req_h3")
err_pct_h4=$(compute_error_pct "$err_h4" "$req_h4")

# RPS per hour (the request totals above)
rps_h1=$(fmt_ms "$req_h1")
rps_h2=$(fmt_ms "$req_h2")
rps_h3=$(fmt_ms "$req_h3")
rps_h4=$(fmt_ms "$req_h4")

# Node count
node_count=$(prom_query 'max(aether_cluster_nodes) or count(up{job=~"aether.*"} == 1)')

# Targets up
targets_up=$(prom_query 'count(up{job=~"aether.*"} == 1)')
total_targets=$(prom_query 'count(up{job=~"aether.*"})')
down_targets=$(prom_query 'count(up{job=~"aether.*"} == 0) or vector(0)')

# Membership check via management API
non_members=$(non_member_count)

# Trends
heap_trend=$(trend_label "$heap_change")
latency_trend=$(trend_label "$p99_change")

# ── Verdict Table ─────────────────────────────────────────────────────────────

heap_verdict=$(verdict_of "$heap_hour4 > $heap_hour1 * 1.1" "$heap_hour1" "$heap_hour4")
gc_verdict=$(verdict_of "$gc_max_ms >= 500" "$gc_max_s")
p99_verdict=$(verdict_of "$p99_h4_ms > $p99_h1_ms * 1.1" "$p99_h1_ms" "$p99_h4_ms")

overall_err=$(compute_error_pct "$(prom_query 'sum(rate(aether_http_requests_total{status=~"5.."}[4h])) or vector(0)')" \
                                "$(prom_query 'sum(rate(aether_http_requests_total[4h]))')")
err_verdict=$(verdict_of "$overall_err >= 1" "$overall_err")

swim_verdict="UNKNOWN"
if all_present "$non_members" "$total_targets" "$down_targets" && [ "$(echo "$total_targets > 0" | bc)" = "1" ]; then
    swim_verdict="PASS"
    { [ "$non_members" != "0" ] || [ "$(echo "$down_targets > 0" | bc)" = "1" ]; } && swim_verdict="FAIL"
fi

node_verdict=$(verdict_of "$node_count < 12" "$node_count")

fail_count=0
unknown_count=0
for v in "$heap_verdict" "$gc_verdict" "$p99_verdict" "$err_verdict" "$swim_verdict" "$node_verdict"; do
    [ "$v" = "FAIL" ] && fail_count=$((fail_count + 1))
    [ "$v" = "UNKNOWN" ] && unknown_count=$((unknown_count + 1))
done

if [ "$fail_count" -eq 0 ] && [ "$unknown_count" -eq 0 ]; then
    overall="PASS"
else
    overall="FAIL (${fail_count} criteria failed, ${unknown_count} unknown for want of data)"
fi

# Quorum check during hour 3 (rolling restart)
# If node count stayed >= 3 (majority of 5 cores), quorum was maintained
min_nodes_h3=$(prom_query 'min_over_time(aether_cluster_nodes[1h] offset 1h)')
if is_absent "$min_nodes_h3"; then
    quorum_maintained="unknown (no data)"
elif [ "$(echo "$min_nodes_h3 < 3" | bc)" = "1" ]; then
    quorum_maintained="no (min: ${min_nodes_h3})"
else
    quorum_maintained="yes"
fi

# n/a for display
overall_err_text=$(fmt_ms "$overall_err")
non_members_text=$(fmt_ms "$non_members")
node_text=$(fmt_ms "$node_count")
targets_up_text=$(fmt_ms "$targets_up")

# ── Generate Report ───────────────────────────────────────────────────────────

cat > "$OUTPUT" <<REPORT
# Soak Test Report

**Date:** $(date '+%Y-%m-%d %H:%M:%S')
**Duration:** 4 hours
**Load:** 100 VUs sustained
**Cluster:** 5 core + 7 worker nodes

## Summary

| Criterion                    | Result | Details |
|------------------------------|--------|---------|
| Heap growth (< 10%)          | ${heap_verdict}   | Hour 1: ${heap_hour1_mb}MB, Hour 4: ${heap_hour4_mb}MB (${heap_change}%) |
| GC max pause (< 500ms)       | ${gc_verdict}   | Max: ${gc_max_ms}ms |
| P99 latency drift (< 10%)    | ${p99_verdict}   | Hour 1: ${p99_h1_ms}ms, Hour 4: ${p99_h4_ms}ms (${p99_change}%) |
| Error rate (< 1%)            | ${err_verdict}   | ${overall_err_text}% |
| SWIM FAULTY (0 after warmup) | ${swim_verdict}   | ${non_members_text} non-Member nodes |
| Node count (12 in hour 4)    | ${node_verdict}   | ${node_text}/12 |

**Overall: ${overall}**

## Phase Analysis

### Hour 1: Baseline
- Avg RPS: ${rps_h1}
- P99 latency: ${p99_h1_ms}ms
- Error rate: ${err_pct_h1}%
- Heap max: ${heap_hour1_mb}MB

### Hour 2: Worker Kill Chaos
- Worker-8 killed at T+60m
- Error spike: ${err_pct_h2}% error rate
- P99 latency: ${p99_h2_ms}ms
- Heap during chaos: ${heap_hour2_mb}MB
- Avg RPS: ${rps_h2}

### Hour 3: Rolling Restart
- Node-2 restarted at T+120m
- Node-3 restarted at T+125m
- Quorum maintained: ${quorum_maintained}
- Error spike: ${err_pct_h3}% error rate
- P99 latency: ${p99_h3_ms}ms
- Heap during restart: ${heap_hour3_mb}MB
- Avg RPS: ${rps_h3}

### Hour 4: Recovery
- All metrics targets up: ${targets_up_text}/12
- Heap trend: ${heap_trend}
- Latency trend: ${latency_trend}
- Error rate: ${err_pct_h4}%
- P99 latency: ${p99_h4_ms}ms
- Heap: ${heap_hour4_mb}MB
- Avg RPS: ${rps_h4}

## Verdict

**${overall}**
REPORT
