### Changed (2026-12-23 — #1746: artifacts of a remote repository are immutable)
- **A `-SNAPSHOT` version is no longer resolved from a remote repository.** The first download of a coordinate is cached
  in the local Maven repository and never refreshed, so a SNAPSHOT stayed at whatever was fetched first. The remote
  repository now refuses it with an error that names the local repository, which keeps serving SNAPSHOTs
  `[verified: aether/slice/src/test/java/org/pragmatica/aether/slice/repository/maven/RemoteRepositoryCacheWiringTest.java]`.
