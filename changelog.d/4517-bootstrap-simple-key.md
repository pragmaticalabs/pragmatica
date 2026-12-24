### Fixed (2026-12-24 — #4517: cluster bootstrap picked a VIEWER key from the simple `api_keys` list)
- **With only simple `api_keys` entries configured, `aether cluster bootstrap` could not store the cluster configuration with Management API security on.** It preferred the first simple entry, which has role `VIEWER` on the node, over the `ADMIN` key derived from the cluster secret.
- A configured key is now used only when its `[app-http.api-keys.<key>]` entry has role `ADMIN`; otherwise the derived key is used. [verified: `BootstrapPhaseFormationDerivedKeyTest`]
