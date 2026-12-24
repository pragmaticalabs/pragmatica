### Removed (2026-12-24 — #4355: dead client-side rollout helpers)
- **Four helpers with no production caller are deleted**: `CloudProviderSupport.provisionVia`, `destroyVia` and `provisionSpecFor`, and `ClusterBootstrapConfigDiff.formatPlan`, together with the code only they used (including the `NodeGroupConfig` record). `toProvisionedNode` and `firstAddress` are now private.
- No behaviour change: the bootstrap provisions through `CloudProviderSupport.provisionOne`, and the tests that pinned node identity and the provision spec now drive that path.
