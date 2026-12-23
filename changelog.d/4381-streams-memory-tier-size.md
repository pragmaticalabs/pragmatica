### Changed (2026-12-23 — #4381: the `streams` memory tier evicts and has its own size)
- **The `streams` memory tier now drops its least recently used blocks over the local disk tier** instead of refusing when full.
  A node whose disk tier did not open keeps a tier that refuses and drops nothing. [verified:
  `aether/node/src/test/java/org/pragmatica/aether/node/StreamsMemoryTierWiringTest.java`]
- **`[storage.streams] memory_max_bytes` sizes that tier.** Absent, it is one eighth of the maximum heap between 32 and 128 MiB;
  a written value must be at least 16 MiB and is cut to 25% of the heap with `storage-memory-tier-clamped` when above it. At
  `-Xmx256m` the tier takes 32 MiB, and `artifacts` and `content` take 16 MiB each (before: 16, 24 and 24). Read at boot only.
- **Upgrade: a `memory_max_bytes` already written under `[storage.streams]` was ignored and now takes effect.** A value below
  16777216, or not a number, is now refused when the configuration is loaded.
