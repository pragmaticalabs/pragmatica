### Added (2026-12-24 — #4032: build check for raw TOML reads)
- **Build check for raw `TomlDocument` reads.** `RawTomlReadTest` counts the raw reads (by key, by section or table
  array, and of the whole maps) in every main source file and compares them with `raw-toml-reads.txt`. The count per
  file must equal the list: more reads fail the build, and so do fewer. Raising a number is a review matter. A new public
  `TomlDocument` method fails the build until it is counted or listed as reading no value. The check scans source text
  and resolves no types; the forms it does not see are written in the test. The existing reads, about 100 of them in the
  node `ConfigLoader`, are listed and not yet migrated to the key registry.
