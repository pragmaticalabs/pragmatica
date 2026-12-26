### Fixed (2026-12-25 — #3954: no departure exit starts after the attempts deadline)
- **A departing node no longer loops over exit attempts in one call stack** when its attempts deadline has passed and the deadline timer has not yet run `[mechanism: DeparturePushRun.claimExit]`.
