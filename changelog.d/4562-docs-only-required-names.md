### Fixed (2026-12-24 — #4562: a documentation-only change no longer leaves required CI checks unreported)
- **`forge-tests` and `stub-suites` report on a documentation-only change**: both jobs start and skip every step, instead of being skipped whole under an unevaluated job name. [verified: tools/test_ci_docs_only.py]
