### Fixed (2026-12-25 — a configuration change is delivered after a read that gave up)
- A watched configuration section: when the read for a delivery gave up because other configuration writes were in progress, the change is no longer dropped. The read is repeated until it succeeds or the subscription is released; an operator warning is raised only after 5 seconds.
- Registration of a watched section waits for such a read for at most 5 seconds, then fails with a cause naming the section; a subscription released in the meantime receives no callback.
