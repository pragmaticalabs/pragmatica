### Removed (2026-12-24 — #297: bootstrap cleanup entries that only printed)

- The floating-IP and remote-configuration entry types of the bootstrap resource ledger are gone. Nothing recorded them, and their cleanup printed a line and reported success. Attaching a floating IP during bootstrap is unchanged.
- A `bootstrap-state.json` that names one of them is refused as an unknown type, so the entry is not skipped in silence. Remove that resource by hand, then delete the entry from the file.
- Documentation: floating IPs are no longer listed as cleaned up on failure; `tools/cloud-reaper.sh` covers Hetzner only, and leftovers on other providers are removed by hand.
