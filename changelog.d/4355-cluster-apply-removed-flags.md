### Fixed (2026-12-24 — #4355: `aether cluster apply` accepted flags it never read)
- `--yes` and `--full-check` are removed from `cluster apply`. Neither changed anything: apply never prompted, and no
  pre-flight check ran. Passing either is now a usage error (exit 2); remove it from scripts.
  [mechanism: the options are no longer declared]
