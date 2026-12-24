### Fixed (2026-12-24 — a changed `node_config` was dropped by `aether cluster apply`)
- **A configuration whose only change was a source's `node_config` was answered as "no changes" and not stored.** The diff now lists it as `node_config changed` and the apply stores it [verified: `ClusterBootstrapConfigDiffTest`, `ClusterConfigRoutesApplyTest`].
