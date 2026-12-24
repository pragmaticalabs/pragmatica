### Added (2026-12-24 — #4032: build check for raw TOML reads)
- **A new raw `TomlDocument` read fails the build.** `RawTomlReadTest` counts the reads by section and key in every
  main source file and compares them with `raw-toml-reads.txt`; more reads than listed fails, and so does fewer, so the
  list only shrinks. It scans source text and resolves no types; the forms it does not see are written in the test.
  The existing reads, about 100 of them in the node `ConfigLoader`, are listed and not yet migrated to the key registry.
