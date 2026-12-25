### Changed (2026-12-25 — #3954: the CLI starts faster)
- Every `aether` command does less before it runs: the arguments are parsed once ahead of execution instead of three times, and the HTTP client and the JSON mapper are built when first used. No change in what commands print or in their exit codes.
