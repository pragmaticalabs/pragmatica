### Fixed (2026-12-25 — #3374: a slot of a worker declared Dead was refilled while that worker could still be running it)
- **A slot of a worker declared Dead is refilled only after that worker's stop bound has passed** (17 s at the default timeouts). The Dead verdict says only that the worker is not heard from; refilling at once could put two instances of a slice side by side. `[verified: aether/node/src/test/java/org/pragmatica/aether/deployment/cluster/fsm2/DepartureHoldTest.java]`
- A new leader restarts the wait for the departures it finds recorded. While a slot is held it counts as missing, not as active.
- Limits: a worker process paused for longer than the wait is not covered, and on a cut-off worker a request that runs longer than the drain grace is killed.
