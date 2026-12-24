### Fixed (2026-12-24 — flaky forward-lane tripwire test)
- **The tripwire's control could fail on a slow first round**, because each round ended after a fixed 4 seconds. A round now
  ends when the catch-up message and every replication message the sender accepted have arrived (bounded), and starts once
  the lane accepts a send. Test-only; no product change.
