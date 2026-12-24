### Fixed (2026-12-22 — #4297: the entity-create retry stub test could fail on a slow runner)
- **The retry cases of `test-entity-create-retry.sh` now run on a virtual clock that only the script's own backoff advances.** Their verdicts and request counts no longer depend on how fast the runner is. Test-only; no product change.
