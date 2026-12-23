### Fixed (2026-12-23 — #4360: CI dependency priming failed when no Maven repository was restored)
- **A timed-out cache restore leaves no `~/.m2/repository`**, and the step listing it failed (job 158151548068).
- The listing step and the delta-packing step in `ci.yml` now create the directory first, so the job carries on with an empty baseline. `[mechanism: mkdir -p before cd; each step's script run with an empty HOME]`
