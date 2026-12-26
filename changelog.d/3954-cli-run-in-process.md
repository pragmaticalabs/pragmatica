### Changed (2026-12-25 — #3954: the CLI can be run inside a test JVM)
- `AetherCli.run(args, variables, home)` runs one CLI command and returns its exit code; `main` only calls it and exits. The CLI reads environment variables and the home directory in one place. No change in what the CLI does.
