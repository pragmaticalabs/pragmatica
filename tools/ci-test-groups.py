#!/usr/bin/env python3
"""The build-and-test module groups: every reactor module with tests is tested by exactly one CI job.

build-and-test used to run every module's tests in one reactor, where each module's tests waited for its upstream
modules' tests (node started 25 min into a 45 min reactor). The test-group-N jobs each install their modules' upstream
with -DskipTests and test only their own modules, in parallel; the build-and-test job aggregates them.

  ci-test-groups.py check                          every module with tests has exactly one owner; ci.yml agrees; no IT*/*ITCase class names
  ci-test-groups.py modules --group G              G's modules, comma-separated, for `mvn -pl`
  ci-test-groups.py has-examples --group G         `yes` when G runs the standalone examples build, else `no`
  ci-test-groups.py verify-reports DIR             every grouped module wrote a report under DIR (merged artifacts), and failsafe every *IT class
  ci-test-groups.py regenerate --dir D --run R [--groups N]   rebalance the groups from run R's reports under D

tools/ci-test-groups.txt has one line per module: `<owner> <module path>`. An owner is a test group (a test-group matrix
entry in ci.yml) or `job:<ci.yml job id>` for a module another job tests (ember-shard, consensus-shard).
"""
import argparse
import re
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
GROUPS = ROOT / "tools/ci-test-groups.txt"
DOC_READERS = ROOT / "tools/ci-doc-readers.txt"
CI = ROOT / ".github/workflows/ci.yml"
# The standalone `mvn verify -f examples/pom.xml` runs in the group holding these modules, so they stay together.
EXAMPLES = "examples/"
# surefire's default includes plus failsafe's (*IT, IT*, *ITCase): a module whose only tests are ITs still has tests.
TEST_NAME = re.compile(r"^(Test.*|.*Test|.*Tests|.*TestCase|.*IT|IT.*|.*ITCase)$")
HAS_TESTS = re.compile(r"@(Test|ParameterizedTest|RepeatedTest|TestFactory|TestTemplate)\b")
# A class tagged with an excluded group at class level runs nothing in a required job (the root pom's excludedGroups), so a
# module whose every test class is tagged so writes no report: it is not a module with tests (ember-shard.py's same rule).
EXCLUDED_CLASS_TAG = re.compile(r'^@Tag\("(Infinite|Slow|Benchmark|S3|quarantine)"\)', re.MULTILINE)
QUARANTINED_CLASS = re.compile(r'^@Tag\("quarantine"\)', re.MULTILINE)  # the one tag the root pom's failsafe excludes
# *IT classes whose every testcase is skipped in CI, with the reason. An entry fails verify-reports once its class runs or is gone.
SKIPPED_ITS = {
    "org.pragmatica.aether.environment.hetzner.HetznerCloudIT": "needs a paid Hetzner Cloud account",
}


def _pom_modules(text):
    """A pom's default <modules>: comments and <profiles> removed, as the default reactor reads them."""
    text = re.sub(r"<profiles>.*?</profiles>", "", re.sub(r"<!--.*?-->", "", text, flags=re.S), flags=re.S)
    block = re.search(r"<modules>(.*?)</modules>", text, re.S)
    return re.findall(r"<module>\s*([^<\s]+)\s*</module>", block.group(1)) if block else []


def reactor_modules(root=ROOT, module=""):
    """Every project of the default reactor, as paths relative to the root ("" is the root itself)."""
    found = [module]
    for child in _pom_modules((root / module / "pom.xml").read_text()):
        found += reactor_modules(root, f"{module}/{child}" if module else child)
    return found


def has_tests(module_dir):
    tests = module_dir / "src/test/java"
    return tests.is_dir() and any(TEST_NAME.match(p.stem) and _runs_tests(p.read_text(errors="replace"))
                                  for p in tests.rglob("*.java"))


def _runs_tests(text):
    return bool(HAS_TESTS.search(text)) and not EXCLUDED_CLASS_TAG.search(text)


def modules_with_tests(root=ROOT):
    return sorted(m for m in reactor_modules(root) if has_tests(root / m))


def it_classes(root=ROOT):
    """(module, class name) of every src/test/java/**/*IT.java in the reactor that a CI group must run. A class tagged
    quarantine at class level is the quarantine job's; every other *IT class counts, whatever its text says. The package is
    the declared one: javac accepts a source whose directory differs from it, and the report carries the declared name."""
    found = []
    for module in reactor_modules(root):
        for path in sorted((root / module / "src/test/java").rglob("*IT.java")):
            text = path.read_text(errors="replace")
            package = re.search(r"^package\s+([\w.]+)\s*;", text, re.MULTILINE)
            if not QUARANTINED_CLASS.search(text):
                found.append((module, f"{package.group(1)}.{path.stem}" if package else path.stem))
    return found


def misnamed_its(root=ROOT):
    """(module, path) of IT*.java and *ITCase.java classes in reactor modules: the root failsafe includes only **/*IT.java."""
    found = []
    for module in reactor_modules(root):
        tests = root / module / "src/test/java"
        if tests.is_dir():
            found += [(module, p.relative_to(tests).as_posix()) for p in tests.rglob("*.java")
                      if re.fullmatch(r"IT.*|.*ITCase", p.stem)]
    return sorted(found)


def read_groups(path=GROUPS):
    """[(owner, module)] in file order; a trailing `# ...` is provenance."""
    rows = []
    for line in path.read_text().splitlines():
        body = line.split("#", 1)[0].strip()
        if body:
            owner, module = body.split()
            rows.append((owner, module))
    return rows


def matrix_groups(ci_text):
    """The test-group job's matrix list in ci.yml."""
    job = re.search(r"^  test-group:\n(.*?)(?=^  \S|\Z)", ci_text, re.MULTILINE | re.DOTALL)
    if not job:
        return []
    listed = re.search(r"group: \[([^\]]*)\]", job.group(1))
    return [g.strip() for g in listed.group(1).split(",")] if listed else []


def ci_jobs(ci_text):
    jobs = ci_text[re.search(r"^jobs:", ci_text, re.MULTILINE).start():]
    return set(re.findall(r"^  ([A-Za-z0-9_-]+):\s*$", jobs, re.MULTILINE))


def check(root=ROOT, groups_file=GROUPS, ci_file=CI):
    """The problems that make the grouping unsound; empty when every module with tests has exactly one owner."""
    rows, ci_text = read_groups(groups_file), ci_file.read_text()
    problems = [f"{module}/src/test/java/{path} is named IT*/*ITCase, which the failsafe includes (**/*IT.java) never select: "
                f"it runs in no build" for module, path in misnamed_its(root)]
    tested = modules_with_tests(root)
    owners = {}
    for owner, module in rows:
        owners.setdefault(module, []).append(owner)
    for module in tested:
        if module not in owners:
            problems.append(f"{module} has tests and no owner: add `<group> {module}` to {groups_file.name}")
        elif len(owners[module]) > 1:
            problems.append(f"{module} has {len(owners[module])} owners ({', '.join(owners[module])}): it would run twice")
    for module in sorted(set(owners) - set(tested)):
        problems.append(f"{module} is listed but is not a default-reactor module with tests")
    groups = sorted({o for o, _ in rows if not o.startswith("job:")})
    matrix = matrix_groups(ci_text)
    if sorted(matrix) != groups:
        problems.append(f"ci.yml test-group matrix {sorted(matrix)} differs from the groups in {groups_file.name} {groups}")
    jobs = ci_jobs(ci_text)
    for owner in sorted({o for o, _ in rows if o.startswith("job:")}):
        if owner[len("job:"):] not in jobs:
            problems.append(f"{owner} names no ci.yml job")
    example_groups = sorted({o for o, m in rows if m.startswith(EXAMPLES)})
    if len(example_groups) > 1:
        problems.append(f"examples modules are split across {example_groups}: the standalone examples build needs one group")
    if "maven.test.skip" in ci_text:
        problems.append("ci.yml uses maven.test.skip, which drops the statemachine test-jar that five modules test-depend on")
    return problems


def group_modules(group, rows):
    """A test group's modules; a `job:` owner is not a group, so it names none."""
    return [] if group.startswith("job:") else [m for o, m in rows if o == group]


def verify_reports(report_dir, rows):
    """(problems, per-group (modules, testcases)) for the merged group artifacts under report_dir."""
    problems, totals = [], {}
    for owner, module in rows:
        if owner.startswith("job:"):
            continue
        reports = [p for kind in ("surefire-reports", "failsafe-reports")
                   for p in (Path(report_dir) / module / "target" / kind).glob("TEST-*.xml")]
        if not reports:
            problems.append(f"{module} (group {owner}) wrote no TEST-*.xml: its tests did not run")
        cases = sum(1 for p in reports for _ in ET.parse(p).getroot().iter("testcase"))
        modules, count = totals.get(owner, (0, 0))
        totals[owner] = (modules + 1, count + cases)
    return problems, totals


def verify_its(report_dir, rows, root=ROOT, exceptions=SKIPPED_ITS):
    """(problems, executed, skipped, unjudged) for the reactor's *IT classes against the failsafe reports under report_dir (#3517).
    The reports say what Maven ran, so no pom is read here: an unbound, skipped or excluded class has no testcase, whatever caused
    it. The classes come from the sources of the whole reactor, so one in a module that no group tests is a problem too.
    `skipped`: every testcase skipped, and `exceptions` says why. `unjudged`: the class's group left no plan file
    (test-group-<group>.txt, in every group's artifact), so the group did not run and its silence says nothing."""
    owners = {module: owner for owner, module in rows if not owner.startswith("job:")}
    classes = it_classes(root)
    problems = [f"{name} is in SKIPPED_ITS and is no *IT class of the reactor: remove its entry"
                for name in sorted(set(exceptions) - {n for _, n in classes})]
    executed, skipped, unjudged = [], [], []
    for module, name in classes:
        if module in owners and not (Path(report_dir) / f"test-group-{owners[module]}.txt").is_file():
            unjudged.append(f"{name} ({owners[module]})")
            continue
        cases = [c for p in (Path(report_dir) / module / "target/failsafe-reports").glob("TEST-*.xml")
                 for c in ET.parse(p).getroot().iter("testcase") if c.get("classname", "").split("$")[0] == name]
        if any(c.find("skipped") is None for c in cases):
            executed.append(name)
            if name in exceptions:
                problems.append(f"{module}: {name} is in SKIPPED_ITS and runs: remove its entry")
        elif cases and name in exceptions:
            skipped.append(name)
        elif cases:
            problems.append(f"{module}: {name} skipped every testcase: make it run, or add it to SKIPPED_ITS with the reason")
        else:
            problems.append(f"{module}: {name} has no testcase in any test group's failsafe reports: it ran nowhere. Give the module a "
                            f"test group, bind maven-failsafe-plugin in it and check its skip, phase, includes and excludes; rename a "
                            f"class that is no test; tag the class when all its tests are quarantined")
    return problems, executed, skipped, unjudged


def module_seconds(report_dir):
    """Summed <testsuite time> per module, from TEST-*.xml under <dir>/<module>/target/{surefire,failsafe}-reports."""
    seconds = {}
    for report in Path(report_dir).rglob("TEST-*.xml"):
        rel = report.relative_to(report_dir).as_posix()
        if "/target/" not in rel:
            continue
        module = rel.split("/target/")[0]
        time = ET.parse(report).getroot().get("time")
        if time is None:
            sys.exit(f"{report}: <testsuite> has no time attribute; refusing to weigh its module at 0 s")
        seconds[module] = seconds.get(module, 0.0) + float(time.replace(",", ""))
    return seconds


def regenerate(rows, seconds, groups, run):
    """Longest-processing-time first over the grouped modules; the examples modules move as one unit."""
    owned = [(o, m) for o, m in rows if o.startswith("job:")]
    units = {}
    for _, module in [(o, m) for o, m in rows if not o.startswith("job:")]:
        units.setdefault("examples" if module.startswith(EXAMPLES) else module, []).append(module)
    weight = {u: sum(seconds.get(m, 0.0) for m in ms) for u, ms in units.items()}
    bins = [{"total": 0.0, "modules": []} for _ in range(groups)]
    for unit in sorted(units, key=lambda u: (-weight[u], u)):
        target = min(bins, key=lambda b: b["total"])
        target["modules"] += units[unit]
        target["total"] += weight[unit]
    bins.sort(key=lambda b: -b["total"])
    out = [f"# build-and-test module groups: LPT over summed surefire+failsafe suite time per module from run {run}.\n"
           f"# Generated by tools/ci-test-groups.py regenerate; checked by tools/ci-test-groups.py check.\n"]
    for i, b in enumerate(bins, 1):
        out.append(f"# g{i}: {b['total'] / 60:.1f} min serial, {len(b['modules'])} modules\n")
    for i, b in enumerate(bins, 1):
        for m in sorted(b["modules"]):
            out.append(f"g{i} {m}  # {seconds.get(m, 0.0):.1f} s at run {run}\n")
    for owner, module in owned:
        out.append(f"{owner} {module}\n")
    return "".join(out), [b["total"] for b in bins]


# A string literal that names a document: a *.md file, the docs tree, the release notes.
DOCUMENT = re.compile(r'''"(?:(?:[^" \n]*/)?[A-Za-z0-9_.-]*\.md|(?:\.\./)*(?:aether/|core/|jbct/)?docs(?:/[^" \n]*)?|changelog\.d)"''')
COMMENT_LINE = re.compile(r"^\s*(?://|/\*|\*).*$", re.M)


def read_doc_readers(path=DOC_READERS):
    """({module: {class or "*"}}, {(module, class): {literals}}): what a documentation change runs, and what it need not."""
    listed, excused = {}, {}
    for line in path.read_text().splitlines():
        words = line.split("#")[0].split()
        if not words:
            continue
        if words[0] == "excuse":
            excused[(words[1], words[2])] = set(words[3:])
        else:
            listed[words[0]] = set(words[1].split(","))
    return listed, excused


def unlisted_readers(root=ROOT, modules=None, listed=None, excused=None):
    """Test sources of the grouped modules that name a document and that a documentation change would not run. A source that
    surefire does not run by name (a helper, an *IT) is covered only when its whole module is listed."""
    if modules is None:
        modules = {m for owner, m in read_groups() if not owner.startswith("job:")}
    if listed is None:
        listed, excused = read_doc_readers()
    problems = []
    for module in sorted(modules):
        # the `testing` module's helpers are shared by the tests of the others
        for tree in ("src/test/java", "src/main/java") if module == "testing" else ("src/test/java",):
            for source in sorted((root / module / tree).rglob("*.java")):
                literals = set(DOCUMENT.findall(COMMENT_LINE.sub("", source.read_text(errors="replace"))))
                names = listed.get(module, set())
                runs = "*" in names or (source.stem in names and source.stem.endswith(("Test", "Tests")))
                if literals - excused.get((module, source.stem), set()) and not runs:
                    problems.append(f"{source.relative_to(root)} names {', '.join(sorted(literals))}: "
                                    f"add it to {DOC_READERS.name}, or a documentation change merges without running it")
    return problems


def docs_plan(group, rows, listed):
    """The listed modules of one group: all of them, those run whole, those run by class, and the classes."""
    modules = [m for m in group_modules(group, rows) if m in listed]
    classed = [m for m in modules if "*" not in listed[m]]
    return {"modules": ",".join(modules), "whole": ",".join(m for m in modules if m not in classed),
            "classed": ",".join(classed), "tests": ",".join(sorted({name for m in classed for name in listed[m]}))}


def verify_doc_reports(report_dir, rows, listed):
    """Every listed module of a group, and every listed class, wrote a report."""
    problems = []
    for owner, module in rows:
        if owner.startswith("job:") or module not in listed:
            continue
        ran = set()
        for kind in ("surefire-reports", "failsafe-reports"):
            for report in (Path(report_dir) / module / "target" / kind).glob("TEST-*.xml"):
                names = [report.stem] + [case.get("classname", "") for case in ET.parse(report).getroot().iter("testcase")]
                ran |= {name.split("$")[0].split(".")[-1] for name in names}
        missing = (set() if ran else {"any test"}) if "*" in listed[module] else listed[module] - ran
        if missing:
            problems.append(f"{module} (group {owner}) wrote no report for: {', '.join(sorted(missing))}")
    return problems


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = ap.add_subparsers(dest="command", required=True)
    sub.add_parser("check")
    for name in ("modules", "has-examples", "docs-plan"):
        sub.add_parser(name).add_argument("--group", required=True)
    verify = sub.add_parser("verify-reports")
    verify.add_argument("dir")
    verify.add_argument("--docs-only", action="store_true", help="require only what tools/ci-doc-readers.txt lists")
    regen = sub.add_parser("regenerate")
    regen.add_argument("--dir", required=True)
    regen.add_argument("--run", required=True)
    regen.add_argument("--groups", type=int, default=4)
    args = ap.parse_args(argv)
    rows = read_groups()
    if args.command == "check":
        problems = check()
        print(f"ci-test-groups: {len(modules_with_tests())} module(s) with tests, {len(rows)} owner line(s), "
              f"{len(problems)} problem(s)", file=sys.stderr)
        if problems:
            sys.exit("\n".join(problems))
    elif args.command in ("modules", "has-examples"):
        modules = group_modules(args.group, rows)
        if not modules:
            sys.exit(f"group {args.group} has no modules in {GROUPS}")
        print(",".join(modules) if args.command == "modules"
              else ("yes" if any(m.startswith(EXAMPLES) for m in modules) else "no"))
    elif args.command == "docs-plan":
        for key, value in docs_plan(args.group, rows, read_doc_readers()[0]).items():
            print(f"{key}={value}")
    elif args.command == "verify-reports" and args.docs_only:
        problems = verify_doc_reports(args.dir, rows, read_doc_readers()[0])
        if problems:
            sys.exit("\n".join(problems))
        print("documentation only: every listed document reader wrote its report; nothing else was tested", file=sys.stderr)
    elif args.command == "verify-reports":
        problems, totals = verify_reports(args.dir, rows)
        for group, (modules, cases) in sorted(totals.items()):
            print(f"{group}: {modules} module(s), {cases} testcase(s)", file=sys.stderr)
        print(f"total: {sum(c for _, c in totals.values())} testcase(s)", file=sys.stderr)
        it_problems, executed, skipped, unjudged = verify_its(args.dir, rows)
        problems += it_problems
        print(f"*IT classes: {len(executed)} executed, {len(skipped)} skipped as listed, {len(it_problems)} problem(s)\n"
              + "".join(f"  skipped: {name}: {SKIPPED_ITS[name]}\n" for name in skipped) +
              f"*IT classes not judged, their group did not run: {', '.join(unjudged) or 'none'}\n"
              f"not seen here: modules outside the default reactor (profiles), classes tagged quarantine, single skipped tests",
              file=sys.stderr)
        if problems:
            sys.exit("\n".join(problems))
    else:
        seconds = module_seconds(args.dir)
        if not seconds:
            sys.exit(f"no module reports under {args.dir}: refusing to rewrite {GROUPS} from nothing")
        text, totals = regenerate(rows, seconds, args.groups, args.run)
        GROUPS.write_text(text)
        print(f"{GROUPS}: {args.groups} groups, {', '.join(f'{t / 60:.1f}' for t in totals)} min serial", file=sys.stderr)


if __name__ == "__main__":
    main()
