### Added (2026-12-18 — streams W1 P1: persisted formats)
- **`aether-stream` storage package**: the `PartitionStorage` facade, the sealed stream block codec (`StreamBlockCodec`, format byte, CRC32C trailer) and the anchor block index (`AnchorBlockIndex`, `AnchorBlockIndexCodec`, contiguity and no-overlap enforced). Additive: nothing is wired and nothing is deleted.
