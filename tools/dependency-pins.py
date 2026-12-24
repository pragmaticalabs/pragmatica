#!/usr/bin/env python3
"""Dependency pins (#3752): one pin per dependency, and a report of the pins that are behind the newest stable release.

  dependency-pins.py check    offline: FAILS when a dependency or a version property is pinned at two versions in the reactor
  dependency-pins.py report   check, then the pins behind the newest stable release on Maven Central (report only)

A pin is the version a reactor pom resolves for a dependency or plugin, through its own properties and its parents'.
`check` fails on:
  - a version property (`<x.version>`) declared with two different values in two reactor poms: a module's own property
    overrides the root's, so that module silently builds against another version than the rest of the reactor;
  - a dependency groupId:artifactId whose resolved version differs between two reactor poms (a literal `<version>` beside a
    property, or two literals), reactor-internal artifacts excepted. Plugins are not checked here (aether/pom.xml still pins
    several plugins below the root's); a pom with no parent chain to the root pins on its own (examples/step-composition).
`report` adds, per external artifact, the newest stable release within the pin's own line: never a newer major (Testcontainers
2.x, JUnit 6 and Netty 5 are listed apart as "newer major, not an update"), and for Netty never another minor line (4.2.x
stays, owner 2026-11-25). Pre-release qualifiers (alpha, beta, rc, m, cr, ea, preview, snapshot) never count as stable. A
Central lookup that fails is printed as "could not look", never as "current"; the report itself never fails the run.
"""
import argparse
import re
import sys
import urllib.error
import urllib.request
import xml.etree.ElementTree as ET
from pathlib import Path

CENTRAL = "https://repo1.maven.org/maven2"
# Properties that are not dependency pins: an example application's own version.
NOT_A_PIN = {"terra.example.version"}
# Allowed to resolve to two versions, with the reason; delete the entry with its cause.
ALLOWED_TWO_VERSIONS = {
    # r2dbc-h2 1.0.0 (aether/resource/db-*r2dbc) vs 1.1.0 (integrations/db/r2dbc): both families are deleted by #3927.
    ("io.r2dbc", "r2dbc-h2"),
}
# groupId prefixes of the reactor's own artifacts: their version is the release, not a pin.
INTERNAL_GROUPS = ("org.pragmatica-lite",)
# Artifacts whose update line is narrower than the major (owner ruling): pin-prefix kept, e.g. Netty stays on 4.2.x.
MINOR_LINE = {"io.netty"}
PRE_RELEASE = re.compile(r"(?i)(alpha|beta|[.-]rc\d*|[.-]m\d+|milestone|snapshot|preview|[.-]cr\d*|[.-]ea\b|[.-]dev|[.-]pre)")
PLUGIN_GROUP = "org.apache.maven.plugins"


def strip_ns(root):
    for element in root.iter():
        if isinstance(element.tag, str) and "}" in element.tag:
            element.tag = element.tag.split("}", 1)[1]
    return root


def text(element, tag):
    child = element.find(tag)
    return child.text.strip() if child is not None and child.text else None


class Pom:
    def __init__(self, path, root_dir):
        self.path = path
        self.rel = str(path.relative_to(root_dir))
        self.text = path.read_text()
        self.tree = strip_ns(ET.fromstring(self.text))
        props = self.tree.find("properties")
        self.props = {p.tag: (p.text or "").strip() for p in props} if props is not None else {}
        self.parent = None

    def line_of(self, needle):
        for number, line in enumerate(self.text.splitlines(), 1):
            if needle in line:
                return number
        return 0

    def resolve(self, value, seen=()):
        """Resolve ${name} through this pom's properties, then its parents'. Unresolvable stays as written."""
        def replace(match):
            name = match.group(1)
            pom = self
            while pom is not None:
                if name in pom.props and name not in seen:
                    return pom.resolve(pom.props[name], seen + (name,))
                pom = pom.parent
            return match.group(0)
        return re.sub(r"\$\{([^}]+)}", replace, value)


def load_reactor(root_dir):
    root_dir = root_dir.resolve()
    poms = {}
    queue = [root_dir / "pom.xml"]
    while queue:
        path = queue.pop()
        if path in poms or not path.exists():
            continue
        pom = Pom(path, root_dir)
        poms[path] = pom
        modules = pom.tree.find("modules")
        for module in (modules if modules is not None else []):
            if module.tag == "module" and module.text:
                queue.append((path.parent / module.text.strip() / "pom.xml").resolve())
    for path, pom in poms.items():
        if pom.tree.find("parent") is None:
            continue
        directory = path.parent.parent
        while True:
            candidate = directory / "pom.xml"
            if candidate in poms:
                pom.parent = poms[candidate]
                break
            if directory == directory.parent or directory == root_dir.parent:
                break
            directory = directory.parent
    return poms


def in_reactor_tree(pom, root_pom):
    """A pom with no parent chain to the root (examples/step-composition, a copy-me template) pins on its own."""
    while pom is not None:
        if pom is root_pom:
            return True
        pom = pom.parent
    return False


def pins(pom):
    """Yield (groupId, artifactId, resolved version, kind) for every dependency and plugin that states a version."""
    for kind, xpath in (("dependency", ".//dependency"), ("plugin", ".//plugin")):
        for node in pom.tree.iterfind(xpath):
            artifact, version = text(node, "artifactId"), text(node, "version")
            group = text(node, "groupId") or (PLUGIN_GROUP if kind == "plugin" else None)
            if artifact and version and group and "project." not in version:
                yield group, artifact, pom.resolve(version), kind


def check(poms, root_dir=None):
    problems = []
    declared = {}
    root_pom = next((p for p in poms.values() if p.path.parent == root_dir.resolve()), None) if root_dir else None
    tree = [p for p in poms.values() if root_pom is None or in_reactor_tree(p, root_pom)]
    for pom in tree:
        for name, value in pom.props.items():
            if name.endswith("version") and name not in NOT_A_PIN and "${" not in value:
                declared.setdefault(name, []).append((value, pom))
    for name, sites in sorted(declared.items()):
        if len({value for value, _ in sites}) > 1:
            where = " | ".join(f"{value} @ {pom.rel}:{pom.line_of('<' + name + '>')}" for value, pom in sites)
            problems.append(f"property {name} is pinned at two versions: {where}")
    resolved = {}
    for pom in tree:
        for group, artifact, version, kind in pins(pom):
            if kind != "dependency" or group.startswith(INTERNAL_GROUPS) or "${" in version \
                    or (group, artifact) in ALLOWED_TWO_VERSIONS:
                continue
            resolved.setdefault((group, artifact), {}).setdefault(version, set()).add(pom.rel)
    for (group, artifact), versions in sorted(resolved.items()):
        if len(versions) > 1:
            where = " | ".join(f"{v} @ {', '.join(sorted(files)[:3])}" for v, files in sorted(versions.items()))
            problems.append(f"{group}:{artifact} resolves to two versions: {where}")
    return problems


def parse(version):
    match = re.match(r"^(\d+(?:\.\d+)*)(?:[.-]?(.*))?$", version)
    if not match:
        return None
    return tuple(int(p) for p in match.group(1).split(".")), match.group(2) or ""


def newest_within(pinned, candidates, group):
    """(newest stable in the pin's line or None, newest stable of a newer major or None)."""
    base = parse(pinned)
    if base is None:
        return None, None
    numbers, qualifier = base
    line = 2 if group in MINOR_LINE else 1
    same, newer_major = [], []
    for candidate in candidates:
        if PRE_RELEASE.search(candidate):
            continue
        parsed = parse(candidate)
        if parsed is None or parsed[1] != qualifier:
            continue
        if parsed[0][:line] == numbers[:line]:
            same.append(parsed[0])
        elif parsed[0][0] > numbers[0]:
            newer_major.append(parsed[0])
    def show(best):
        return next(c for c in candidates if parse(c) and parse(c)[0] == best and parse(c)[1] == qualifier)
    return (show(max(same)) if same and max(same) > numbers else None,
            show(max(newer_major)) if newer_major else None)


def central_versions(group, artifact):
    url = f"{CENTRAL}/{group.replace('.', '/')}/{artifact}/maven-metadata.xml"
    with urllib.request.urlopen(url, timeout=30) as response:
        return [v.text for v in ET.fromstring(response.read()).iter("version") if v.text]


def report(poms, lookup=central_versions):
    pinned = {}
    for pom in poms.values():
        for group, artifact, version, _ in pins(pom):
            if not group.startswith(INTERNAL_GROUPS) and "${" not in version:
                pinned.setdefault((group, artifact), set()).add(version)
    behind, majors, unknown = [], [], []
    for (group, artifact), versions in sorted(pinned.items()):
        try:
            candidates = lookup(group, artifact)
        except (urllib.error.URLError, OSError, ET.ParseError) as error:
            unknown.append(f"{group}:{artifact} ({error})")
            continue
        for version in sorted(versions):
            newest, major = newest_within(version, candidates, group)
            if newest:
                behind.append(f"{group}:{artifact} {version} -> {newest}")
            if major:
                majors.append(f"{group}:{artifact} {version} (newer major {major}, not an update)")
    return behind, majors, unknown


def main(argv):
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("mode", choices=("check", "report"))
    parser.add_argument("--root", default=".", help="reactor root (default: current directory)")
    args = parser.parse_args(argv)
    root_dir = Path(args.root).resolve()
    poms = load_reactor(root_dir)
    problems = check(poms, root_dir)
    print(f"## Dependency pins ({len(poms)} reactor poms)\n")
    if problems:
        print(f"### FAIL: {len(problems)} pinned at two versions\n")
        for problem in problems:
            print(f"- {problem}")
    else:
        print("One pin per property and per artifact: OK.")
    if args.mode == "report":
        behind, majors, unknown = report(poms)
        print(f"\n### Behind the newest stable in their line ({len(behind)})\n")
        print("\n".join(f"- {line}" for line in behind) or "- none")
        print(f"\n### A newer major exists, not an update ({len(majors)})\n")
        print("\n".join(f"- {line}" for line in majors) or "- none")
        if unknown:
            print(f"\n### Could not look ({len(unknown)})\n")
            print("\n".join(f"- {line}" for line in unknown))
    return 1 if problems else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
