### Changed (2026-12-23 — #1746: a node does not re-fetch an artifact of a remote repository)
- **A `-SNAPSHOT` version is no longer resolved from a remote repository.** A node caches the first download of a
  coordinate in its own local Maven repository and does not refresh it, so a SNAPSHOT stayed at whatever that node fetched
  first. The remote repository now refuses it with an error that names the local repository, which keeps serving SNAPSHOTs
  `[mechanism: the version is checked before the cache is read]`.
  Not re-fetching holds per node: a node that already holds the jar keeps it, one without it downloads what the remote
  serves now. Not changing a published version is the publisher's obligation; the remote repository does not enforce it.
