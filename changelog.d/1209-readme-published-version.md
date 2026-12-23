### Fixed (2026-12-23 — #1209: the README names the published release)

- The "Using in Your Project" dependency block named `1.0.0-rc5`, which is not on Maven Central. It now names `1.0.0-rc4`,
  the same release as the Quick Start. A CI check refuses a README where the two differ; it does not check that the version
  is published. `tools/quickstart-check.sh` requires the Quick Start version to equal the tree's only with `--release`.
  [mechanism: CI step "README versions agree" runs `tools/check-readme-versions.py`]
