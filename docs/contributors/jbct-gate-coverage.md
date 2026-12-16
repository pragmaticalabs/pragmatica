# What the JBCT gate examines (and what it deliberately does not)

A green `JBCT format + lint gate` says nothing about a module the gate does not examine. This page is the list of
what it examines, and the reason for every module it does not. The table below is **generated from the poms** by
`tools/jbct-gate-coverage.py`; CI runs `python3 tools/jbct-gate-coverage.py check-docs`, which fails when the table is
stale or when a module is outside the gate with no reason in `tools/jbct-gate-exclusions.txt`. No module is outside the
gate merely because nobody noticed: an unexplained exclusion fails the build.

## What CI runs

| CI step (`.github/workflows/ci.yml`) | Command | Reaches |
|---|---|---|
| `JBCT format + lint gate` | `mvn org.pragmatica-lite:jbct-maven-plugin:check -B -pl '!jbct'` | the default reactor (step `default` below), minus the `jbct` aggregator pom itself |
| `JBCT format + lint gate, forge-tests` | `mvn ...:check -B -Pwith-e2e -pl aether/forge/forge-tests` | the one module the `with-e2e` profile adds that has sources (step `with-e2e`) |
| `JBCT check standalone test blueprints and examples` | `mvn -B jbct:check -f <pom>` per `aether/tests/blueprints/*/pom.xml`, `examples/url-shortener`, `examples/url-shortener-v2` | the poms no `<modules>` list reaches (step `standalone`) |

Three facts per module decide what a run does, and none of them is visible in the command line:

1. **`jbct.skip`**, effective down the parent chain. The root pom defaults it to `true` (the linter is built from this
   repository, so a gate inside the bootstrap of its own build would be a reactor cycle). Every module inherits that
   unless a pom on its chain sets `false`: `aether/pom.xml` and `integrations/pom.xml` do, so their trees are gated;
   a module outside them runs the goal, prints `Skipping JBCT check` and exits green.
2. **Main sources.** The goal examines `src/main/java`. A module with only test sources examines nothing unless
   `jbct.includeTests` is `true` (policy: it is not flipped globally, see #880: that would turn hundreds of known
   findings into a red gate at once). A not-skipped module with test files, no main files and `includeTests=false`
   logs `JBCT check examined NOTHING in <module>` and exits green: status **VACUOUS**.
3. **File filters.** The root `jbct.toml` `[files]` excludes and `maxFileSize` (default 1 MB) drop files before the count
   `Running JBCT check on N Java file(s)` is printed. Those files are examined by nobody; the second table lists
   them, and the reason for each is the comment beside it in `jbct.toml`.

Statuses in the table:

| Status | Meaning |
|---|---|
| GATED | the goal runs and examines the sources (column "Main" and "Test" say which; the counts are computed, never stored here) |
| SKIPPED | the module has Java files and `jbct.skip` is `true`: examined by nothing. Needs a reason below |
| VACUOUS | not skipped, but only test sources and `includeTests=false`: the goal runs and examines nothing. Needs a reason |
| PROFILE-ONLY | only a Maven profile that no CI step activates adds the module: the gate never sees it. Needs a reason |
| NO-SOURCES | an aggregator, or a module with no Java: nothing to examine, nothing to explain |

## The list

<!-- BEGIN GENERATED: python3 tools/jbct-gate-coverage.py table -->
<!-- END GENERATED -->

Regenerate with `python3 tools/jbct-gate-coverage.py write-docs`. Add or change a reason in
`tools/jbct-gate-exclusions.txt` (`module path | reason`); the generated table carries it.

## How the list was verified, and what it cannot do

The Maven output of the real gate matches the list. `tools/jbct-gate-coverage.py check-log LOG --only <module path>...`
compares a run's `Running JBCT check on N Java file(s)`, `Skipping JBCT check`, `examined NOTHING` and `No Java files
found` lines with what the poms and sources predict: the number of modules that examined files, the files examined, the
modules skipped, the modules that examined nothing. The CI gate runs module-parallel (`-T 1C`), so the plugin's log
lines are not adjacent to their module's banner and the comparison is on totals, not per module.

Two limits. First, the check goal built from this repository (`jbct/jbct-maven-plugin`) cannot be named on the command
line of the same invocation that builds it: Maven resolves a command-line goal's plugin before the reactor has built
it, so a run that tries to do both silently runs nothing. The verification runs used the published `1.0.0-rc4` plugin for
the file counts, skips and `examined NOTHING` lines (that machinery is the same); violation counts from such a run are
rc4's rules, not the head's. Second, the table says what is *examined*, not that the examined code is *clean*: a module
may be gated with its findings pinned to warnings in its own `jbct.toml`.

CI hook (not wired here, for the lane that owns `ci.yml`): add `python3 tools/jbct-gate-coverage.py check-docs` and
`python3 -B -m unittest discover -s tools -p test_jbct_gate_coverage.py` to the static-gates job next to the other
`tools/` checks, and pipe the gate step's output into `check-log` so a run that stops examining what the list says
fails.
