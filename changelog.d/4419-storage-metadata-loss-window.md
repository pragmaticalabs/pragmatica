### Added (2026-12-23 — #4419: what a node crash loses from storage metadata is now documented)
- **A node crash or restart loses the latest object names and block counts.** `guarantees.md` §6a states, per operation,
  what was confirmed after the node's last metadata snapshot and is lost, and how large that window is
  `[mechanism: names and counts reach disk only with the periodic snapshot]`. The behaviour itself is unchanged.
- A manually run benchmark, `MetadataSnapshotCostProbe`, measures what a metadata snapshot costs.
- `known-limitations.md` also states that a drain report with no data at risk does not prove that nothing was lost (#3256).
