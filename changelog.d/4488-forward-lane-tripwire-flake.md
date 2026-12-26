### Fixed (2026-12-24 — flaky forward-lane tripwire test)
- **The tripwire's control could fail on a slow round** (#4488), because each round ended after a fixed 4 seconds. A round
  now ends when the catch-up message and every replication message the sender accepted have arrived, and the lane accepts
  a send again (both bounded). Test-only; no product change.
