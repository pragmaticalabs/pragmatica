### Security (2026-12-22 — #3939: install.sh and upgrade.sh installed binaries they had not verified)
- **What was wrong**, `aether/install.sh` and `aether/upgrade.sh` went on when `SHA256SUMS` could not be downloaded or had no line for a file, and `jbct/install.sh` verified nothing.
- `aether/install.sh`, `aether/upgrade.sh` and `jbct/install.sh` now exit non-zero, before writing to the install directory, when `SHA256SUMS` cannot be
  downloaded, has no line for a file, the hash differs, a download fails, or neither `sha256sum` nor `shasum` exists
  `[verified: tools/ci/test-install-checksums.sh]`. A previous installation is left in place.
- A failed extract or link step in `aether/install.sh` now ends the run with an error instead of reporting success. That step runs after the
  previous installation has been removed, so run the script again.
- `install.sh` now fails when a JBCT or Aether installer cannot be downloaded in full, instead of reporting that all tools were installed.
  A refused platform archive names `--jar-only`.
- To recover from a refusal, run the script again. A release whose `SHA256SUMS` does not list the file is refused: 1.0.0-rc4 lists no platform
  archives, so it installs only with `--jar-only`.
