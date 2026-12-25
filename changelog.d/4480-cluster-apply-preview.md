### Fixed (cluster apply --dry-run stores nothing, #4480)

- **`aether cluster apply --dry-run` stored the configuration** (#4480). A dry run is now its own request, `POST /api/v1/cluster/config/preview`, which plans the apply, refusals included, and stores nothing. The apply answers carry an `outcome` field (`STORED`, `UNCHANGED`, `WOULD_STORE`) and the CLI prints what the server reports, so an apply that changed nothing no longer says "Applied successfully." Against a node without the preview route, `--dry-run` fails and nothing is stored.
