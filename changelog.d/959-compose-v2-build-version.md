### Fixed (2026-12-24 — #959: compose guide failed as written; locally built images were labelled `dev`)
- **The compose file now passes `AETHER_VERSION` to the image builds**, so a locally built image carries the right version label.
- The guide and the compose file name the Compose v2 plugin, use `docker compose`, and give the jar build step before `--build`.
