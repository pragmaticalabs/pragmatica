### Changed (2026-12-25 — #2527: I/O in the examples and the Conduit acceptance app moved to I/O code)
- **I/O references and `lift(...)` calls in `examples/` and `terra/conduit-acceptance` now sit in `io` packages or in step factories**, as the slice coding guide describes. No behaviour change; this prepares the repository for the `JBCT-IO-*` rules.
