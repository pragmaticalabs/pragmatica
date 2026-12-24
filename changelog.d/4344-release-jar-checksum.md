### Security (2026-12-24 — #4344: three paths installed a release JAR without checking its checksum)
- **`jbct upgrade`, the JVM node cloud-init and `tools/build-aether-vm-snapshot.sh` installed a downloaded JAR
  unchecked.** Each now requires the release's `SHA256SUMS` to list the JAR with the hash of the downloaded bytes and
  refuses it otherwise, naming the reason `[mechanism: download aside, compare, then rename]`. The sums come from the
  same release as the JAR, so this does not prove who published it. A release without `SHA256SUMS` is refused.
- New `[runtime.<name>] jar_sha256` and `--jar-sha256` give the expected hash for a JAR from another URL; without it
  the JAR is installed and reported as not verified.
- The snapshot script no longer leaves its build VM running when the build fails after creating it.
- A failed `jbct upgrade` download or install leaves no temporary file and keeps the installed JAR, also when the
  temporary directory is on another file system.
