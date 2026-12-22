### Security (2026-12-22 — #3939: install.sh and upgrade.sh installed binaries they had not verified)
- **What was wrong**, `aether/install.sh` and `aether/upgrade.sh` went on when `SHA256SUMS` could not be downloaded or had no line for a file, and `jbct/install.sh` verified nothing.
- `aether/install.sh`, `aether/upgrade.sh` and `jbct/install.sh` now exit non-zero, before writing to the install directory, when `SHA256SUMS` cannot be
  downloaded, has no line for a file, the hash differs, a download fails, or neither `sha256sum` nor `shasum` exists
  `[verified: tools/ci/test-install-checksums.sh]`. A previous installation is left in place.
- To recover, run the script again. A release whose `SHA256SUMS` does not list the file is refused: 1.0.0-rc4 lists no platform
  archives, so it installs only with `--jar-only`.
