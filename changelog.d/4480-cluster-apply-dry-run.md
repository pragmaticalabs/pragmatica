### Fixed (2026-12-24 — #4480: `aether cluster apply --dry-run` stored the configuration)
- The apply request had no dry-run field, so a dry run was an ordinary apply: over the configuration a node had
  written for itself, it replaced it with the file. `POST /api/v1/cluster/config` now takes `dryRun`. When it is true
  nothing is stored, and the answer is what a real apply would do: the planned changes, `UNCHANGED`, or the same
  refusal. A change of leader or a competing write between the dry run and the apply is not predicted.
  [mechanism: every write of the apply route goes through one method, which decides the dry run]
- Apply responses carry `outcome` (`STORED`, `UNCHANGED`, `WOULD_STORE`) and the CLI prints it, where it used to print
  `Applied successfully.` whatever had happened.
- A node that predates the field is expected to ignore it and apply. The CLI exits 1 when the answer to a dry run
  carries no `outcome`; it cannot undo the write. Upgrade the nodes before relying on `--dry-run`.
