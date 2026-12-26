### Changed (2026-12-24 — #4543: a documentation-only change skips the cluster, consensus and simulator CI jobs)
- **A pull request or queue entry that changes only documentation** no longer runs `forge-tests`, the ember and consensus shards, `stub-suites` or `quarantine`; every required check name still reports. [verified: tools/test_ci_docs_only.py]
