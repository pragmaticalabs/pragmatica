### Fixed (2026-12-23 — #1209: the README names the published release)

- The "Using in Your Project" dependency block named `1.0.0-rc5`, which is not on Maven Central. It now names `1.0.0-rc4`,
  the same release as the Quick Start. A CI check refuses a README where the two differ; it does not check that the version
  is published. `tools/quickstart-check.sh` requires the Quick Start version to equal the tree's only with `--release`.
  [mechanism: CI step "README versions agree" runs `tools/check-readme-versions.py`]
- `core/README.md` and `jbct/README.md` named `1.0.0-rc5` too; they now name `1.0.0-rc4`, except `micrometer`, which was not
  published for rc4 and names `1.0.0-rc3`. The same CI step refuses another `org.pragmatica*` version or Maven badge in
  these two files. [mechanism: `module_violation` in `tools/check-readme-versions.py`]
- Dependency blocks in other module READMEs no longer name `1.0.0-rc5`: `slice-annotations` names `1.0.0-rc4`; `cluster`,
  `consensus`, `dht`, `messaging` and `serialization` name `1.0.0-rc3`, the latest release on Maven Central that has them.
  No CI check reads these files.
