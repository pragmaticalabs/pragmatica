### Changed (2026-12-24 — #3792: every bare sleep in the integration scripts is a wait for a condition or says why)
- **Lint rule R6 now covers `aether/tests/integration/lib/`, `suites/` and `scripts/`**, not only the stub suites; a `sleep` without `# sleep-ok: <reason>` fails the lint. `[verified: aether/tests/integration/test/test-lint-r6-bare-sleep.sh]`
- Three fixed sleeps became deadline waits; the other 81 are annotated with what their duration is for.
