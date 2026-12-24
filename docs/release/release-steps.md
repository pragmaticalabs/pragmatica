# Release steps

Steps a release needs that no build enforces. Add a step here when a release depends on something outside this repository.

1. **Tag `ai-tools-v<version>` in `siy/coding-technology` before the release is cut** (#2363). `jbct init` and jbct update fetch the
   AI tools (Claude Code skills and agents) at the tag `ai-tools-v<jbct version>` of the running build and never from `main`.
   If the tag does not exist when users run the release, `jbct init` exits 1 and jbct update fails, each naming the tag it looked for.
   No `ai-tools-v*` tag exists today (`git ls-remote --tags`, 2026-11-25), so a build of the current branch (version `1.0.0-rc5`)
   refuses until its tag is created. `jbct init --no-ai` is not affected.
2. **Move the README to the release in the commit that gets tagged** (#1209). Until then `README.md` names the latest published
   release, in both places: the Quick Start's `AETHER_VERSION` and every `<version>` of "Using in Your Project". CI
   (`tools/check-readme-versions.py`) holds only that the two agree, not that the version is published, so a version bump does
   not move them. The same check holds `core/README.md` and `jbct/README.md` to that version: move them too, and confirm
   every artifact they name is on Maven Central. Set all of them to the release, then run the Quick Start gate on that commit with
   `tools/quickstart-check.sh --release --ref <commit> --maven-repo <staged repository>`: it refuses a README whose
   `AETHER_VERSION` is not the tree's version. The staged repository is what `tools/quickstart-check.sh stage-repo` builds.
