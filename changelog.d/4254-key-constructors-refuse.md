### Fixed (2026-12-22 — #4254: canonical record constructors bypassed the key factories' checks)
- **A key built with `new` could hold a field its own factory refuses** (a negative stream partition or holder attempt, a global
  delete log partition outside the ring, a blank encryption namespace, a pointer version holding `/`, a non-alphabetic route method),
  and so render key text its own parser refuses. The compact constructors of `GlobalDeleteLogKey`, `EncryptionMarkerKey`,
  `ArtifactPointerKey`, `DeclaredRouteKey` and `Streams.PartitionMetaKey`, `CursorKey`, `EntityCheckpointKey`, `StreamHolderKey` now
  run the factory's check and throw `IllegalArgumentException` on a refused value; the factories still return the same typed `Cause`.
  [verified: aether/slice/src/test/java/org/pragmatica/aether/slice/kvstore/KeyConstructorBypassTest.java] (unit level)
  [mechanism: the generated codec rebuilds a record through its canonical constructor, so a decoded value meets the same check]
