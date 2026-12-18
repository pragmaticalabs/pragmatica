### Changed (2026-12-16 — #3759: system properties tests read were not declared in the build configuration)
- **Every system property a test reads (92 knobs: `m1.*`, `tla.*`, `f4.*`, `golden.regenerate`, `aether.requireDocker`,
  `aether.deployment.engine`, ...) is now declared in the root pom's surefire and failsafe `systemPropertyVariables`** as
  `<name>${name}</name>`, so every test-read knob is visible and checked in one place and a `-D` value is part of the effective surefire configuration (a build-cache
  extension, if one is enabled, keys on that configuration; none is configured in the repo today). A knob nobody passes defaults to the sentinel
  `${test.unset}`; surefire would otherwise hand the fork `""` instead of absent, so `UnsetPropertyPruner` (a
  `TestExecutionListener` in `test-plan-witness`) removes every sentinel-valued property at plan start and tests read `null`
  exactly as before. A `-D` value is not the sentinel and is left alone. Environment paths (`maven.repo.local`) and JVM
  standard properties are deliberately not declared. `UnsetKnobsTest` (script-gate) pins the wiring and the pruner.
