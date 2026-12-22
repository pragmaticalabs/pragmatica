### Changed (2026-12-22 — RHa2: node assemblies no longer require the consensus node type)
- **Type-only change, no behaviour change.** New `WorkerNode` (`ClusterNode` plus transport, leadership and voter configuration);
  node assemblies that need no engine-only member take `WorkerNode` or `ClusterNode` instead of `RabiaNode`.
  `[mechanism: the compiler rejects an engine-only call on a parameter of the narrower type]`
