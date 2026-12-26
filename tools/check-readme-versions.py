#!/usr/bin/env python3
"""The versions a reader copies from a README are one and the same (#1209).

The READMEs stay on the latest PUBLISHED release while the tree moves ahead, so no pom is read here. The guarantee is
agreement only: every `<version>` of the root README, and every `org.pragmatica*` version and Maven badge of the module
READMEs in MODULE_READMES, equals the root Quick Start's single `AETHER_VERSION=` (exceptions: NOT_PUBLISHED). Places that agree on an unpublished
version pass, and prose sentences are not read. Which version that is gets decided at a release
(docs/release/release-steps.md).

    check-readme-versions.py [ROOT_README]    (module READMEs are read relative to its directory)
"""
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
MODULE_READMES = ("core/README.md", "jbct/README.md")
# (release, artifact) -> the version a module README names instead, because Central has no such artifact at that release.
# The entry stops applying when AETHER_VERSION moves.
NOT_PUBLISHED = {("1.0.0-rc4", "micrometer"): "1.0.0-rc3"}
# A Maven dependency or plugin of ours, a Gradle coordinate of ours, and the badge (which doubles each hyphen).
OWN_VERSIONS = (
    r"<groupId>\s*org\.pragmatica[\w.-]*\s*</groupId>(?:(?!<groupId>|</dependency>|</plugin>).)*?<version>\s*([^<]*?)\s*</version>",
    r"\borg\.pragmatica[\w.-]*:[\w.-]+:(\d[\w.-]*)",
    r"img\.shields\.io/badge/Maven-((?:[^-)\s]|--)+)-",
)


def quick_start_versions(text):
    return [value.strip("\"'") for value in re.findall(r"^AETHER_VERSION=(.*?)\s*$", text, re.MULTILINE)]


def violation(text):
    """Why the README is refused, or None."""
    quick_start = quick_start_versions(text)
    if len(quick_start) != 1:
        return f"expected exactly one AETHER_VERSION= line, found {len(quick_start)}"
    declared = re.findall(r"<version>\s*([^<]*?)\s*</version>", text)
    if not declared:
        return "found no <version> element: the Maven dependency block is missing, nothing to compare"
    differing = sorted({version for version in declared if version != quick_start[0]})
    if differing:
        return f"AETHER_VERSION={quick_start[0]} but the Maven dependency block names {', '.join(differing)}"
    return None


def module_violation(text, published):
    """Why a module README is refused, or None."""
    for (release, artifact), latest in NOT_PUBLISHED.items():
        if release == published:
            block = rf"(<artifactId>{artifact}</artifactId>\s*)<version>{re.escape(latest)}</version>"
            text = re.sub(block, r"\1", text)
    named = [version.replace("--", "-") for pattern in OWN_VERSIONS for version in re.findall(pattern, text, re.DOTALL)]
    if not named:
        return "found no org.pragmatica version: the install block is missing, nothing to compare"
    differing = sorted({version for version in named if version != published})
    if differing:
        return f"AETHER_VERSION={published} but this README names {', '.join(differing)}"
    return None


def report(readme, found):
    if found:
        print(f"check-readme-versions: {readme}: {found}", file=sys.stderr)
        return 1
    print(f"check-readme-versions: {readme}: one version")
    return 0


def main(argv):
    readme = Path(argv[1]) if len(argv) > 1 else ROOT / "README.md"
    text = readme.read_text(encoding="utf-8")
    if report(readme, violation(text)):
        return 1
    published = quick_start_versions(text)[0]
    modules = [readme.parent / name for name in MODULE_READMES]
    return max([report(module, module_violation(module.read_text(encoding="utf-8"), published)) for module in modules])


if __name__ == "__main__":
    sys.exit(main(sys.argv))
