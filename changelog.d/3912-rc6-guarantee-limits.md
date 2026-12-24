### Changed (2026-12-23 — #3912: documentation states the limits of current guarantees)
- **State entity checkpoints: the reference and known limitations now describe the drain loss case and the DHT segment cap.**
- Claims the code does not support were removed or narrowed: sealed-segment retention, management key count, request routing, schema evolution across versions, dead blueprint keys, encryption at rest per storage tier, and the init wizard's `--lb` flag (#3932, #1197, #990). `[mechanism: read against the code]`
- `SECURITY.md` describes recovery after a `cluster_secret` leak and marks it as not tested (#2474).
- Shipped rows left the feature catalog's Planned section, and `scripts/catalog-stats.sh --check` now rejects such a row (#955).
- The Hetzner end-to-end spec's node unit now shows `Restart=no` (#1434).
- The node operations reference says to replace a node under a fresh NodeId after exit codes 3, 70 and 75 instead of restarting it (#1434). `[mechanism: boot-token gate]`
