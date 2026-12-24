### Added (2026-12-21 — #4268: membership W1 L7h part 1, leader quorum heartbeat and node quorum monitor reading)
- **The leader commits a quorum heartbeat every `quorum_heartbeat_interval` (1 s, provisional).** A new `HEARTBEAT` timer of the
  cluster FSM, scheduled at `Rebuild` and re-armed on each firing, feeds the membership step's `HeartbeatTick`; the step commits the
  next `QuorumHeartbeatKey` slot over the committed voters when the leader holds a committed voter record, and nothing otherwise.
  Until genesis (L7-0) commits voter records, production commits no heartbeat (ruling C-W1-GENESIS).
- **Each core feeds its quorum monitor.** The deployment wiring builds `QuorumServingMonitor` over the core's one node-side holder,
  routes every committed `QuorumHeartbeatKey` put to it, and ticks it once per second (15 ticks without a majority heartbeat clear
  serving, a marked guess). Nothing reads the monitor's verdict yet: `QuorumLossDetector` stays the only production halt until
  L7h part 2.
