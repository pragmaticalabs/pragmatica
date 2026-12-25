### Changed (2026-12-24 — #1605, #2665, #799: consensus, config-listener and boot-gate tests)
- **Test-only; no product behaviour changes.** `RabiaEnginePauseResumeTest` waits for the engine executor instead of sleeping, and the two "handler is not executed" tests in `PromiseTest` now wait for the handler batch, so they can fail (#1605).
- New pins for the order in which config applied-listeners run (#2665), and for the cluster-name, cluster-size and WAL-path refusals reached through `Main.run` (#799).
