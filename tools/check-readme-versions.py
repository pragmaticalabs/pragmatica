#!/usr/bin/env python3
"""The versions a reader copies from README.md are one and the same (#1209).

The README stays on the latest PUBLISHED release while the tree moves ahead, so no pom is read here. The guarantee is
agreement only, between the Quick Start's single `AETHER_VERSION=` and every `<version>` in the file: two places that agree
on an unpublished version pass. Which version that is gets decided at a release (docs/release/release-steps.md).

    check-readme-versions.py [README]
"""
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent


def violation(text):
    """Why the README is refused, or None."""
    quick_start = [value.strip("\"'") for value in re.findall(r"^AETHER_VERSION=(.*?)\s*$", text, re.MULTILINE)]
    if len(quick_start) != 1:
        return f"expected exactly one AETHER_VERSION= line, found {len(quick_start)}"
    declared = re.findall(r"<version>\s*([^<]*?)\s*</version>", text)
    if not declared:
        return "found no <version> element: the Maven dependency block is missing, nothing to compare"
    differing = sorted({version for version in declared if version != quick_start[0]})
    if differing:
        return f"AETHER_VERSION={quick_start[0]} but the Maven dependency block names {', '.join(differing)}"
    return None


def main(argv):
    readme = Path(argv[1]) if len(argv) > 1 else ROOT / "README.md"
    found = violation(readme.read_text(encoding="utf-8"))
    if found:
        print(f"check-readme-versions: {readme}: {found}", file=sys.stderr)
        return 1
    print(f"check-readme-versions: {readme}: one version")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
