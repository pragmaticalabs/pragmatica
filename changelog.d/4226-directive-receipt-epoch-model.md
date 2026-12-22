### Changed (2026-12-22 — #4226: the DirectiveReceipt TLA+ model covers the admission epoch reset, P2b)
- **No runtime behaviour change**: model text in Java doc comments, the writer table, the row tables and checker tests only.
- The model carries the record's process token, an `ADMIT_EPOCH` switch and a pinned termination decide, and checks `TrRemovesOnlyDecided`. Row `epochreset` is known-bad; rows `epochhw` and `epochtoken` pass [verified: `tools/tla/models.tsv`, the DirectiveReceipt small run].
