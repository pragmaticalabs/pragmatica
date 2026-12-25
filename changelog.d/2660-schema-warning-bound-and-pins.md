### Changed (2026-12-24 — #2660, #3429: schema warning bound documented; unpinned schema and config paths tested)
- **The operator documentation now states that a leader change can leave a schema fence warning open**, and what to check.
- Tests now pin by behaviour the schema orchestrator's operator-warning sink, the held-slices report for a failed migration, and the string read of the legacy config adapter [verified: `SchemaOrchestratorWarningSinkWiringTest`, `SchemaRouteStatusTest`, `ConfigServiceConfigFacadeNumericTest`].
