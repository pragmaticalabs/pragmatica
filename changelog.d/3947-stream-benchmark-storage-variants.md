### Added (2026-12-22 — #3947: AHSE and memory storage variants in the streams benchmark harness)

- `aether/aether-stream-benchmark` measures the AHSE partition storage against the legacy `OffHeapRingBuffer + AppendLog` path, and the memory storage against the legacy ring alone: durable append (1 and 16 partitions, 256 B and 4 KiB, one and two local copies), the read paths of spec §10.2 and recovery of a 1 GiB partition. `CompareRun` runs the engines of each cell back to back over several rounds with alternating order and reports median, minimum and maximum. No product code changes.
