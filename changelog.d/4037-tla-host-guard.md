### Changed (2026-12-16 — #4037: TLC launch guarded to GitHub CI and the marked TLA host)
- **TLC could run on any host**, including the Mac, voiding results. `tools/tla/check.sh` and `trace.py` now refuse (exit 2, read as ERROR by `run.sh`) unless `GITHUB_ACTIONS=true` or the root-owned `/etc/pragmatica-tla-host` exists. [verified: tools/tla/hostguard.selftest.sh]
