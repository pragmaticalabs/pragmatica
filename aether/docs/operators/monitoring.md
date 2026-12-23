# Alerts and Thresholds Guide

Monitor cluster health with configurable alert thresholds that persist across restarts and sync across nodes.

## Overview

Aether's alert system provides:
- **Configurable thresholds** for CPU, memory, and custom metrics
- **Warning and critical severity levels**
- **Cluster-wide persistence** via consensus KV-Store
- **Automatic sync** across all nodes
- **Alert history** for debugging and audit

## Quick Start

```bash
# View current thresholds
aether thresholds list

# Set CPU threshold (warn at 70%, critical at 90%)
aether thresholds set cpu.usage 0.7 0.9

# View active alerts
aether alerts active

```

## Threshold Configuration

### Setting Thresholds

Thresholds have two levels:
- **Warning**: Indicates potential issues
- **Critical**: Requires immediate attention

```bash
# CLI: aether thresholds set <metric> <warning> <critical>
aether thresholds set cpu.usage 0.7 0.9
aether thresholds set heap.usage 0.7 0.85
```

Via REST API:

```bash
curl -X POST http://localhost:8080/api/v1/thresholds \
  -H "Content-Type: application/json" \
  -d '{
    "metric": "cpu.usage",
    "warning": 0.7,
    "critical": 0.9
  }'
```

### Viewing Thresholds

```bash
# CLI
aether thresholds list

# REST API
curl http://localhost:8080/api/v1/thresholds
```

Response:
```json
{
  "cpu.usage": {"warning": 0.7, "critical": 0.9},
  "heap.usage": {"warning": 0.7, "critical": 0.85}
}
```

### Removing Thresholds

```bash
# CLI
aether thresholds remove cpu.usage

# REST API
curl -X DELETE http://localhost:8080/api/v1/thresholds/cpu.usage
```

## Default Thresholds

If no thresholds are configured, these defaults apply:

| Metric | Warning | Critical |
|--------|---------|----------|
| `cpu.usage` | 0.7 (70%) | 0.9 (90%) |
| `heap.usage` | 0.7 (70%) | 0.85 (85%) |

Default thresholds are in-memory only until explicitly set via API.

### Durable-entity checkpoint lag (#1302)

`entity.checkpoint.lag.max` is a node's largest per-(keyspace, partition) checkpoint lag, in log records:
the log head offset minus the COMMITTED checkpoint in consensus KV, over the partitions that node OWNS. It rises
when a checkpointer stalls, and a recovery of that partition would have to replay that many records. The
per-partition values, which say *which* partition, are on `GET /api/v1/entity/checkpoints` (`checkpointLag`).

| Metric | Warning | Critical | Config keys (`[alerts]`) |
|--------|---------|----------|--------------------------|
| `entity.checkpoint.lag.max` | 5,000 | 10,000 | `entity_checkpoint_lag_warning`, `entity_checkpoint_lag_critical` |

**Why these numbers.** An entity partition's ring holds 10,000 records. Within it, recovery replays from
the ring; past it, recovery must read sealed storage and slows (#1240). CRITICAL sits at the ring capacity —
recovery has left the ring — and WARNING at half of it, the headroom to act before that happens. At the 30s
checkpoint interval, a healthy partition taking more than ~166 writes/s also reaches WARNING between ticks:
that is the same recovery-cost signal, and the config keys exist for workloads where it is expected.

The configured value is installed only when the cluster holds no threshold for the metric, so
`aether thresholds set entity.checkpoint.lag.max <warning> <critical>` overrides it. Removing that operator
threshold leaves the metric unthresholded until the node restarts and re-seeds the configured default.
Both config values must be positive with critical ≥ warning; anything else refuses at boot.

## Alert Management

### Viewing Alerts

```bash
# All alerts (active + history)
aether alerts list

# Active alerts only
aether alerts active

# Alert history
aether alerts history
```

Via REST API:

```bash
# All alerts
curl http://localhost:8080/api/v1/alerts

# Active only
curl http://localhost:8080/api/v1/alerts/active

# History only
curl http://localhost:8080/api/v1/alerts/history
```

### Alert Response Format

```json
{
  "active": [
    {
      "metric": "cpu.usage",
      "nodeId": "node-1",
      "value": 0.92,
      "threshold": 0.9,
      "severity": "CRITICAL",
      "triggeredAt": 1704067200000
    }
  ],
  "history": [
    {
      "timestamp": 1704067100000,
      "metric": "cpu.usage",
      "nodeId": "node-1",
      "value": 0.75,
      "severity": "WARNING",
      "status": "RESOLVED"
    }
  ]
}
```

### Clearing Alerts

**There is no clear operation, and this is deliberate (#957).** Threshold alerts are re-derived from
live metrics roughly once per second, so a cleared alert whose metric is still over its threshold
reappears on the next evaluation — clearing could only ever have hidden it for about a second.

An alert clears when its metric falls below its **clear point**, which hysteresis places slightly
below the threshold that raised it. **The clear point differs by severity, and the clamp applies to
CRITICAL only:**

| Alert severity | Clears below | With `cpu.usage` 0.7/0.9 at the default 5% margin |
|---|---|---|
| CRITICAL | `max(critical * (1 - margin), warning)` | **0.855** |
| WARNING | `warning * (1 - margin)` — no clamp | **0.665**, not 0.7 |

The clamp exists so a CRITICAL alert can never clear beneath its own WARNING threshold and immediately
re-raise as WARNING. A WARNING alert needs no clamp because there is no lower rung to invert into.

`margin` defaults to 5% and is configurable as `hysteresis_margin` in the `[alerts]` section. A
`THRESHOLD_CLEARED` event is written to the cluster event log and the alert leaves `GET /alerts/active`.
Removing a metric's threshold ends its active alerts the same way, and so does the death of the alert's node
as the evaluating node's membership sees it; missing or stale metrics alone end nothing.

The all-instances-failed alert leaves `GET /alerts/active` when the failed method records a success again (on the
failed version or, once that has no instance left, on another version of the slice), when the slice's deployment
target is removed, or when the leader that holds it loses leadership. A method that gets no traffic stays listed.

Operator-injected alerts (`POST /alerts/inject`) currently have **no supported dismissal path**. That
was also true before #957 — clearing them appeared to work but did not, since they were re-read from
the replicated event log on the next poll.

## Cluster-Wide Persistence

Thresholds are stored in the consensus KV-Store:
- **Survive node restarts**: Configuration is persisted
- **Sync across nodes**: Changes propagate automatically
- **Consistent view**: All nodes see the same thresholds

### How It Works

1. When you set a threshold, it's written to KV-Store via consensus
2. All nodes receive the update via KVStoreNotification
3. Each node updates its local cache
4. On restart, thresholds are loaded from KV-Store

### Key Format

Thresholds are stored with key format: `alert-threshold/{metricName}`

```
alert-threshold/cpu.usage
alert-threshold/heap.usage
alert-threshold/custom.metric
```

## Custom Metrics

You can define thresholds for any metric name:

```bash
# Custom application metrics
aether thresholds set order.latency.p99 100 500
aether thresholds set queue.depth 1000 5000
aether thresholds set error.rate 0.01 0.05
```

Custom metrics must be emitted by your application code and collected by the metrics system.

## CLI Reference

### thresholds list

List all configured thresholds.

```bash
aether thresholds list
```

### thresholds set

Set or update a threshold.

```bash
aether thresholds set <metric> <warning> <critical>

# Examples:
aether thresholds set cpu.usage 0.7 0.9
aether thresholds set heap.usage 0.7 0.85
```

### thresholds remove

Remove a threshold.

```bash
aether thresholds remove <metric>
```

### alerts list

List all alerts (active and history).

```bash
aether alerts list
```

### alerts active

List active alerts only.

```bash
aether alerts active
```

### alerts history

List alert history.

```bash
aether alerts history
```

## REST API Reference

| Method | Endpoint | Description |
|--------|----------|-------------|
| GET | `/thresholds` | List all thresholds |
| POST | `/thresholds` | Set a threshold |
| DELETE | `/thresholds/{metric}` | Remove a threshold |
| GET | `/alerts` | Get all alerts |
| GET | `/alerts/active` | Get active alerts |
| GET | `/alerts/history` | Get alert history |

See [Management API Reference](../reference/management-api.md) for complete details.

## Integration with Controller

The DecisionTreeController can use alert thresholds for scaling decisions:

```
Alert: cpu.usage CRITICAL (0.92 > 0.9)
  → Controller evaluates scaling rules
  → If CPU high for sustained period, scale up
```

Controller thresholds are separate from alert thresholds. Alert thresholds are set through the API (for notification):

```bash
aether thresholds set cpu.usage 0.7 0.9
```

The controller's scaling thresholds are not set through the management API: `POST /api/v1/controller/config` refuses
`cpuScaleUpThreshold`, `cpuScaleDownThreshold`, `callRateScaleUpThreshold` and `evaluationIntervalMs` with a 400, because the
control loop reads none of them. See `ScalingConfig` (`scaleUpThreshold`, `scaleDownThreshold`, `weights`, `evaluationInterval`).

## Best Practices

### Setting Appropriate Thresholds

1. **Warning** should trigger investigation, not panic
2. **Critical** should indicate imminent service impact
3. Leave headroom between warning and critical

```bash
# Good: Clear separation
aether thresholds set cpu.usage 0.7 0.9    # 20% gap

# Bad: Too close together
aether thresholds set cpu.usage 0.85 0.9   # 5% gap (alert fatigue)
```

### Monitoring Workflow

1. Set thresholds for key metrics
2. Monitor the alerts endpoint (`aether alerts active`) or the `/ws/events` feed
3. Investigate warnings before they become critical
4. Clear resolved alerts to reduce noise

### High-Availability

Thresholds are replicated via consensus:
- Safe to set from any node — the write goes through the single Rabia log, no leader required
- Changes propagate in linearizable commit order, but each node's own read is served from its local
  applied map (sequential, not linearizable) — "within seconds" bounds how far a node can trail the
  committed value, not an instant cluster-wide flip
- No single point of failure **for the write path** — this claim does not extend to leader-pinned
  control-plane operations (deploy, scale, auto-heal) elsewhere in the system, which briefly pause
  during re-election; see [`../reference/guarantees.md`](../reference/guarantees.md) §1, §3

## Troubleshooting

### Thresholds Not Persisting

1. Check cluster quorum: `aether status`
2. Verify consensus is working: `aether nodes`
3. Check for errors in logs

### Alerts Not Triggering

1. Verify thresholds are set: `aether thresholds list`
2. Check metrics are being collected: `curl http://localhost:8080/api/v1/metrics`
3. Verify metric names match exactly

### Too Many Alerts

1. Increase warning threshold to reduce noise
2. Consider if metric is appropriate for alerting
3. Alerts clear themselves once the metric falls below its clear point — see [Clearing Alerts](#clearing-alerts); there is no manual reset
