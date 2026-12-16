### Changed (2026-12-16 — #3759: system properties tests read were invisible to the build cache)
- **Every system property a test reads (83 knobs: `m1.*`, `tla.*`, `f4.*`, `golden.regenerate`, `aether.requireDocker`,
  `aether.deployment.engine`, ...) is now declared in the root pom's surefire and failsafe `systemPropertyVariables`** as
  `<name>${name}</name>`, so a `-D` value is part of the test configuration and changes the build-cache key; before, a run with
  `-Dm1.n=7` could be served a cached result computed without it. A knob nobody passes defaults to the sentinel
  `${test.unset}`; surefire would otherwise hand the fork `""` instead of absent, so `UnsetPropertyPruner` (a
  `TestExecutionListener` in `test-plan-witness`) removes every sentinel-valued property at plan start and tests read `null`
  exactly as before. A `-D` value is not the sentinel and is left alone. Environment paths (`maven.repo.local`) and JVM
  standard properties are deliberately not declared. `UnsetKnobsTest` (script-gate) pins the wiring and the pruner.
