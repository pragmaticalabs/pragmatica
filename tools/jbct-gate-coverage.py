#!/usr/bin/env python3
"""What the CI JBCT gate (`mvn jbct-maven-plugin:check -pl '!jbct'`, plus its with-e2e step) examines, computed from the poms (#880, #938, #984).

The gate's coverage is decided by three facts per module, none of them visible in the CI command line:
  - the effective `jbct.skip` (root pom default true, overridden down the parent chain: `Skipping JBCT check`);
  - whether the module has Java under src/main/java (the goal examines nothing without it);
  - the effective `jbct.includeTests` (default false: test sources are examined only when it is true).
A module that is not skipped, has no main sources and does not include tests is VACUOUS: the goal runs, WARNs
`examined NOTHING` when test files exist, and exits green. A green exit then says nothing about that module.

This script is the single source of truth for that list. Three modes:
  table                    print the per-module coverage table (what docs/contributors/jbct-gate-coverage.md holds)
  check-docs [FILE]        fail when the checked-in FILE (default docs/contributors/jbct-gate-coverage.md) differs from the poms
                           or when a module is excluded/vacuous without a documented reason in tools/jbct-gate-exclusions.txt
  check-log LOG [LOG...]   read a gate run's Maven output and fail when a module the poms say is covered did not examine files,
                           when any module reports `examined NOTHING`, or when a module was skipped that is not documented as
                           excluded; prints the total file count examined

Exit 1 with one line per violation.
"""
from pathlib import Path
import re
import sys
import xml.etree.ElementTree as ET

NS = {"m": "http://maven.apache.org/POM/4.0.0"}
ROOT = Path(__file__).resolve().parent.parent
DOC = "docs/contributors/jbct-gate-coverage.md"
EXCLUSIONS = "tools/jbct-gate-exclusions.txt"
DEFAULT_PROFILE_STEP = "default"


def text(element, path):
    found = element.find(path, NS)
    return found.text.strip() if found is not None and found.text else None


class Module:
    def __init__(self, pom, step, profile):
        self.pom = pom
        self.dir = pom.parent
        self.step = step        # "default" (the main gate step) or the profile that puts it in a reactor
        self.profile = profile
        self.root = ET.parse(pom).getroot()
        self.artifact_id = text(self.root, "m:artifactId")
        self.packaging = text(self.root, "m:packaging") or "jar"
        self.parent_pom = None
        parent = self.root.find("m:parent", NS)
        if parent is not None:
            relative_element = parent.find("m:relativePath", NS)
            if relative_element is None or (relative_element.text or "").strip():
                relative = relative_element.text.strip() if relative_element is not None else ".."
                candidate = (pom.parent / relative).resolve()
                candidate = candidate / "pom.xml" if candidate.is_dir() else candidate
                if candidate.is_file():
                    self.parent_pom = candidate

    def path(self):
        return self.dir.relative_to(ROOT).as_posix() or "."

    def own_property(self, name):
        return text(self.root, "m:properties/m:" + name)

    def java_files(self, source_root):
        directory = self.dir / source_root
        return sorted(directory.rglob("*.java")) if directory.is_dir() else []


def reactor(root_pom):
    """Every module reachable from the root pom's <modules> and its profiles' <modules>, each with the step that reaches it."""
    modules = {}

    def walk(pom, profile):
        pom = pom.resolve()
        if pom in modules:
            return
        module = Module(pom, profile or DEFAULT_PROFILE_STEP, profile)
        modules[pom] = module
        for name in module.root.findall("m:modules/m:module", NS):
            child = pom.parent / name.text.strip()
            walk(child / "pom.xml" if child.is_dir() else child, profile)
        if profile is None:
            for candidate in module.root.findall("m:profiles/m:profile", NS):
                profile_id = text(candidate, "m:id")
                for name in candidate.findall("m:modules/m:module", NS):
                    child = pom.parent / name.text.strip()
                    walk(child / "pom.xml" if child.is_dir() else child, profile_id)

    walk(root_pom, None)
    return modules


def effective_property(module, modules, name, default):
    """The property's value down the parent chain, nearest definition first; `default` when no pom defines it."""
    seen = set()
    current = module
    while current is not None and current.pom not in seen:
        seen.add(current.pom)
        value = current.own_property(name)
        if value is not None:
            return value
        current = modules.get(current.parent_pom) if current.parent_pom else None
    return default


def classify(module, modules):
    """(status, main file count, test file count, skip, includeTests); the counts are for the reader, never stored in the doc."""
    skip = effective_property(module, modules, "jbct.skip", "true") == "true"
    include_tests = effective_property(module, modules, "jbct.includeTests", "false") == "true"
    main = len(module.java_files("src/main/java"))
    tests = len(module.java_files("src/test/java"))
    if skip:
        status = "SKIPPED"
    elif main > 0:
        status = "GATED"
    elif include_tests and tests > 0:
        status = "GATED"
    elif tests > 0:
        status = "VACUOUS"
    else:
        status = "NO-SOURCES"
    return status, main, tests, skip, include_tests


def rows(root_pom):
    modules = reactor(root_pom)
    result = []
    for module in modules.values():
        status, main, tests, skip, include_tests = classify(module, modules)
        tests_gated = "-" if status in ("SKIPPED", "NO-SOURCES") else ("yes" if include_tests else "no")
        if status == "GATED" and main == 0:
            main_gated = "-"
        elif status in ("SKIPPED", "NO-SOURCES", "VACUOUS"):
            main_gated = "-"
        else:
            main_gated = "yes"
        result.append({"path": module.path(), "artifact": module.artifact_id, "step": module.step, "status": status,
                       "main": main, "tests": tests, "main_gated": main_gated, "tests_gated": tests_gated,
                       "has_main": main > 0, "has_tests": tests > 0})
    return sorted(result, key=lambda row: (row["step"] != DEFAULT_PROFILE_STEP, row["step"], row["path"]))
