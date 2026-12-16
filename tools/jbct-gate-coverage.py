#!/usr/bin/env python3
"""What the CI JBCT gate (`mvn jbct-maven-plugin:check -pl '!jbct'`, plus its with-e2e step) examines, computed from the poms (#880, #938, #984).

The gate's coverage is decided by three facts per module, none of them visible in the CI command line:
  - the effective `jbct.skip` (root pom default true, overridden down the parent chain: `Skipping JBCT check`);
  - whether the module has Java under src/main/java (the goal examines nothing without it);
  - the effective `jbct.includeTests` (default false: test sources are examined only when it is true);
  - the root jbct.toml `[files]` excludes and `maxFileSize` (default 1 MB): a file that matches or is larger is dropped before
    the `Running JBCT check on N Java file(s)` count, so it is examined by nobody.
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
import tomllib
import xml.etree.ElementTree as ET

NS = {"m": "http://maven.apache.org/POM/4.0.0"}
ROOT = Path(__file__).resolve().parent.parent
DOC = "docs/contributors/jbct-gate-coverage.md"
EXCLUSIONS = "tools/jbct-gate-exclusions.txt"
DEFAULT_PROFILE_STEP = "default"
STANDALONE_STEP = "standalone"
IGNORED_DIRS = {".git", ".m2-local", "target", "node_modules", "wt"}
# The steps ci.yml runs the gate for: the default reactor, the with-e2e profile (forge-tests), and the poms outside any reactor.
# A module that only a profile outside this set adds is never examined by CI whatever its jbct.skip says.
CI_STEPS = (DEFAULT_PROFILE_STEP, "with-e2e", STANDALONE_STEP)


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

    def all_java_files(self, source_root):
        directory = self.dir / source_root
        return sorted(directory.rglob("*.java")) if directory.is_dir() else []

    def java_files(self, source_root):
        """The files the gate examines under source_root: every *.java the plugin's collector keeps (excludes and size applied)."""
        config = files_config()
        return [file for file in self.all_java_files(source_root) if excluding_pattern(file, config) is None and not oversized(file, config)]


DEFAULT_MAX_FILE_SIZE = 1_048_576   # FilesConfig.DEFAULT.maxFileSize: the plugin skips larger files


def files_config():
    """([(glob, regex)], max file size) of the root jbct.toml `[files]` table, the only one the repository has."""
    path = ROOT / "jbct.toml"
    files = tomllib.loads(path.read_text()).get("files", {}) if path.is_file() else {}
    return [(pattern, glob_regex(pattern)) for pattern in files.get("excludes", [])], int(files.get("maxFileSize", DEFAULT_MAX_FILE_SIZE))


def glob_regex(pattern):
    """java.nio `glob:` semantics for the subset the repository uses: `**` crosses `/`, `*` and `?` do not."""
    out, index = [], 0
    while index < len(pattern):
        if pattern.startswith("**", index):
            out.append(".*")
            index += 2
        elif pattern[index] == "*":
            out.append("[^/]*")
            index += 1
        elif pattern[index] == "?":
            out.append("[^/]")
            index += 1
        else:
            out.append(re.escape(pattern[index]))
            index += 1
    return re.compile("".join(out) + r"\Z")


def excluding_pattern(file, config):
    """The jbct.toml exclude glob that drops this file (matching its path or its bare name, as FileCollector does), or None."""
    for pattern, regex in config[0]:
        if regex.match(str(file)) or regex.match(file.name):
            return pattern
    return None


def oversized(file, config):
    return config[1] > 0 and file.stat().st_size > config[1]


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
    # Poms no <modules> list reaches (standalone blueprints and example apps): the gate sees them only if a CI step names them.
    for pom in sorted(ROOT.rglob("pom.xml")):
        pom = pom.resolve()
        if pom not in modules and not set(pom.relative_to(ROOT).parts) & IGNORED_DIRS:
            modules[pom] = Module(pom, STANDALONE_STEP, None)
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
    if main == 0 and tests == 0:
        status = "NO-SOURCES"
    elif skip:
        status = "SKIPPED"
    elif main > 0:
        status = "GATED"
    elif include_tests and tests > 0:
        status = "GATED"
    elif tests > 0:
        status = "VACUOUS"
    return status, main, tests, skip, include_tests


def rows(root_pom):
    modules = reactor(root_pom)
    result = []
    for module in modules.values():
        status, main, tests, skip, include_tests = classify(module, modules)
        if module.step not in CI_STEPS and status != "NO-SOURCES":
            status = "PROFILE-ONLY"
        result.append({"path": module.path(), "artifact": module.artifact_id, "step": module.step, "status": status,
                       "main": main, "tests": tests, "include_tests": include_tests})
    return sorted(result, key=lambda row: (CI_STEPS.index(row["step"]) if row["step"] in CI_STEPS else len(CI_STEPS), row["step"], row["path"]))


NEEDS_REASON = ("SKIPPED", "VACUOUS", "PROFILE-ONLY")


def exclusions(path):
    """{module path: reason} from the exclusions file: `path | reason` lines, `#` comments."""
    found = {}
    if not path.is_file():
        return found
    for number, line in enumerate(path.read_text().splitlines(), 1):
        line = line.strip()
        if not line or line.startswith("#"):
            continue
        key, separator, reason = (part.strip() for part in line.partition("|"))
        if not separator or not reason:
            raise SystemExit(f"{path}:{number}: expected `module path | reason`")
        found[key] = reason
    return found


def exclude_hits(root_pom):
    """{exclude glob: [module paths holding a file it drops]} for the root jbct.toml `[files]` excludes, in file order."""
    config = files_config()
    hits = {pattern: set() for pattern, _ in config[0]}
    for module in reactor(root_pom).values():
        for source_root in ("src/main/java", "src/test/java"):
            for file in module.all_java_files(source_root):
                dropping = excluding_pattern(file, config)
                if dropping is not None:
                    hits[dropping].add(module.path())
    return {pattern: sorted(paths) for pattern, paths in hits.items()}


def render_excludes(root_pom):
    lines = ["| jbct.toml `[files]` exclude | Module(s) it drops files from |", "|---|---|"]
    for pattern, paths in exclude_hits(root_pom).items():
        lines.append(f"| `{pattern}` | {', '.join(paths) if paths else '(no file: delete the pattern)'} |")
    return "\n".join(lines)


def render_table(root_pom, reasons):
    lines = ["| Module | Artifact | Step | Main sources examined | Test sources examined | Status | Why not (when not GATED) |",
             "|---|---|---|---|---|---|---|"]
    for row in rows(root_pom):
        main = "yes" if row["status"] == "GATED" and row["main"] > 0 else "-"
        tests = "yes" if row["status"] == "GATED" and row["include_tests"] and row["tests"] > 0 else "no" \
            if row["status"] in ("GATED", "VACUOUS") and row["tests"] > 0 else "-"
        why = reasons.get(row["path"], "") if row["status"] in NEEDS_REASON else ""
        lines.append(f"| {row['path']} | {row['artifact']} | {row['step']} | {main} | {tests} | {row['status']} | {why} |")
    return "\n".join(lines) + "\n\n" + render_excludes(root_pom)


BEGIN = "<!-- BEGIN GENERATED: python3 tools/jbct-gate-coverage.py table -->"
END = "<!-- END GENERATED -->"


def doc_violations(root_pom, doc_path, reasons_path):
    reasons = exclusions(reasons_path)
    problems = []
    needing = {row["path"] for row in rows(root_pom) if row["status"] in NEEDS_REASON}
    for path in sorted(needing - set(reasons)):
        problems.append(f"{path}: not examined by the gate and no reason in {reasons_path.name} (no module is excluded because nobody noticed)")
    for path in sorted(set(reasons) - needing):
        problems.append(f"{path}: has a reason in {reasons_path.name} but the poms now gate it or it no longer exists: delete the entry")
    for pattern, paths in exclude_hits(root_pom).items():
        if not paths:
            problems.append(f"jbct.toml [files] exclude `{pattern}` matches no file: a dead pattern hides nothing and misleads the reader; delete it")
    for toml in sorted(ROOT.rglob("jbct.toml")):
        if toml != ROOT / "jbct.toml" and not set(toml.relative_to(ROOT).parts) & IGNORED_DIRS \
                and "files" in tomllib.loads(toml.read_text()):
            problems.append(f"{toml.relative_to(ROOT)}: a `[files]` table outside the root jbct.toml; this tool models only the root's (merge semantics unmodelled)")
    doc = doc_path.read_text() if doc_path.is_file() else ""
    if BEGIN not in doc or END not in doc:
        problems.append(f"{doc_path}: generated block markers missing")
    else:
        held = doc.split(BEGIN, 1)[1].split(END, 1)[0].strip()
        if held != render_table(root_pom, reasons).strip():
            problems.append(f"{doc_path}: stale against the poms; regenerate with `python3 tools/jbct-gate-coverage.py write-docs`")
    return problems


RUNNING = re.compile(r"Running JBCT check on (\d+) Java file")
SKIPPING = re.compile(r"Skipping JBCT check")
NOTHING = re.compile(r"JBCT check examined NOTHING in (\S+?):")
NO_FILES = re.compile(r"No Java files found")


def expected_outcome(module, modules):
    """What the check goal prints at this module: ("running", files) | ("skipped", 0) | ("nothing", 0) | ("nofiles", 0)."""
    status, main, tests, skip, include_tests = classify(module, modules)
    if skip:
        return "skipped", 0
    if main > 0 or (include_tests and tests > 0):
        return "running", main + (tests if include_tests else 0)
    return ("nothing", 0) if tests > 0 else ("nofiles", 0)


def tally(lines):
    """The outcome counts a Maven log holds: {"running": (lines, files), "skipped": n, "nothing": [modules], "nofiles": n}.

    The gate runs module-parallel (`-T 1C` in .mvn/maven.config), so a plugin's log lines are NOT adjacent to the
    `--- jbct:check @ module ---` header that owns them (the next module's banner lands between them); a per-module
    attribution of the lines is not possible, and the totals are. `examined NOTHING` names its module in the message."""
    running, files, skipped, nofiles, nothing = 0, 0, 0, 0, []
    for line in lines:
        found = RUNNING.search(line)
        if found:
            running += 1
            files += int(found.group(1))
        elif SKIPPING.search(line):
            skipped += 1
        elif NOTHING.search(line):
            nothing.append(NOTHING.search(line).group(1))
        elif NO_FILES.search(line):
            nofiles += 1
    return {"running": (running, files), "skipped": skipped, "nothing": nothing, "nofiles": nofiles}


def log_violations(root_pom, reasons_path, step, log_lines, only=(), exclude=()):
    """(violations, summary): the gate run's Maven output against what the poms say that run's reactor holds.

    `only` restricts the expected modules to those paths (the `-pl` of a step that selects some), `exclude` drops paths
    (`-pl '!jbct'`)."""
    modules = reactor(root_pom)
    selected = [m for m in modules.values() if m.step == step and not (only and m.path() not in only) and m.path() not in exclude]
    outcomes = [(m, expected_outcome(m, modules)) for m in selected]
    got = tally(log_lines)
    problems = []
    want_running = [(m, o) for m, o in outcomes if o[0] == "running"]
    want_files = sum(o[1] for _, o in want_running)
    want_skipped = sum(1 for _, o in outcomes if o[0] == "skipped")
    want_nothing = sorted(m.artifact_id for m, o in outcomes if o[0] == "nothing")
    want_nofiles = sum(1 for _, o in outcomes if o[0] == "nofiles")
    reasons = exclusions(reasons_path)
    documented = sorted(m.artifact_id for m, o in outcomes if o[0] == "nothing" and m.path() in reasons)
    for module in sorted(set(got["nothing"]) - set(documented)):
        problems.append(f"{module}: the gate reported `examined NOTHING` here, so a green result says nothing about it, and "
                        f"{EXCLUSIONS} does not document it as deliberately vacuous")
    if sorted(got["nothing"]) != want_nothing:
        problems.append(f"modules that examined NOTHING: the log has {sorted(got['nothing'])}, the poms say {want_nothing}")
    if got["running"][0] != len(want_running):
        problems.append(f"modules that examined files: the log has {got['running'][0]}, the poms say {len(want_running)}: "
                        "a module the list says is gated did not run the check, or one it says is not gated did")
    if got["running"][1] != want_files:
        problems.append(f"Java files examined: the log has {got['running'][1]}, the poms and sources say {want_files}")
    if got["skipped"] != want_skipped:
        problems.append(f"modules skipped (jbct.skip): the log has {got['skipped']}, the poms say {want_skipped}")
    if got["nofiles"] != want_nofiles:
        problems.append(f"modules with no Java files: the log has {got['nofiles']}, the poms say {want_nofiles}")
    summary = (f"JBCT gate step '{step}': examined {got['running'][1]} Java file(s) in {got['running'][0]} module(s); "
               f"{got['skipped']} module(s) skipped by jbct.skip, {len(got['nothing'])} examined NOTHING, "
               f"{got['nofiles']} had no Java files (what is excluded and why: {DOC})")
    return problems, summary


def main():
    arguments = sys.argv[1:]
    root_pom = ROOT / "pom.xml"
    reasons_path = ROOT / EXCLUSIONS
    doc_path = ROOT / DOC
    if not arguments or arguments[0] not in ("table", "write-docs", "check-docs", "check-log"):
        print(__doc__)
        return 2
    if arguments[0] == "table":
        print(render_table(root_pom, exclusions(reasons_path)))
        return 0
    if arguments[0] == "write-docs":
        doc = doc_path.read_text()
        head, rest = doc.split(BEGIN, 1)
        tail = rest.split(END, 1)[1]
        doc_path.write_text(head + BEGIN + "\n\n" + render_table(root_pom, exclusions(reasons_path)) + "\n\n" + END + tail)
        return 0
    if arguments[0] == "check-docs":
        problems = doc_violations(root_pom, doc_path, reasons_path)
        for problem in problems:
            print(problem)
        if not problems:
            print("JBCT gate coverage doc matches the poms")
        return 1 if problems else 0
    step = DEFAULT_PROFILE_STEP
    only, exclude, logs = [], [], []
    index = 1
    while index < len(arguments):
        if arguments[index] in ("--step", "--only", "--exclude"):
            {"--step": lambda v: None, "--only": only.append, "--exclude": exclude.append}[arguments[index]](arguments[index + 1])
            if arguments[index] == "--step":
                step = arguments[index + 1]
            index += 2
        else:
            logs.append(arguments[index])
            index += 1
    lines = [line for log in logs for line in Path(log).read_text(errors="replace").splitlines()]
    problems, summary = log_violations(root_pom, reasons_path, step, lines, only, exclude)
    print(summary)
    for problem in problems:
        print("VIOLATION " + problem)
    return 1 if problems else 0


if __name__ == "__main__":
    sys.exit(main())
