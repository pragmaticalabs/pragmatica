### Fixed (2026-12-25 — a configuration change is delivered after a read that gave up)
- A watched configuration section: when the read for a delivery or a registration gave up because other configuration writes were in progress, the change is no longer dropped. The read is repeated until it succeeds or the subscription is released; an operator warning is raised only after 5 seconds.
