### Fixed (2026-12-18 — #4122, #4139: Ember cluster tests lost their ports to a concurrent allocator)
- **Ember test port blocks were probed free and released before the cluster bound them**, so a second allocator, a test
  thread or another test JVM on the same host (CI runs a module-parallel reactor), could pick the same block in between, or
  bind a port between a cluster's stop and its restart on the same ports (#4122: "Failed to bind to port 1070"; #4139: a
  control re-probe of a released block). `EmberTestPorts.freeBase` now claims every port of the selected block through
  `EmberPortAllocator.tryClaim` (a JVM-wide registry plus byte-range locks in one shared lock file) and holds the claim
  until the test instance that owns the cluster ends; the bind probe stays behind the claim for binders that do not use the
  lock file. [verified: aether/ember/src/test/java/org/pragmatica/aether/ember/EmberTestPortsConcurrentAllocatorsTest.java]
  for two allocators in one JVM and across two JVMs; the restart window follows from the claim's lifetime
  [mechanism: the claim is released only after the owning instance's teardown has stopped its cluster].
