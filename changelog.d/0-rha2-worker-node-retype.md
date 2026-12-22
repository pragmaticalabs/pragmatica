### Changed (2026-12-22 — RHa2: node assemblies no longer require the consensus node type)
- **The retype itself changes no behaviour.** New `WorkerNode` (`ClusterNode` plus transport, leadership and voter configuration);
  node assemblies that need no engine-only member take `WorkerNode` or `ClusterNode` instead of `RabiaNode`.
  `[mechanism: the compiler rejects an engine-only call on a parameter of the narrower type]`
- New `WorkerClusterNode`, a `WorkerNode` with no consensus engine. No assembly builds it yet.
  `[mechanism: it has no engine or RabiaNode field and its routes name no engine message]`
