### Removed (2026-12-16 — #3862: testing carried an unused exception class, outside the JBCT gate)
- **`org.pragmatica.testing.GenerationException` is removed.** Nothing in the repository threw or caught it, and it was the one JBCT-EX-01 lint error of the `testing` module.
- The `testing` module is now inside the CI JBCT format + lint gate (`jbct.skip=false` in its pom); `jbct:check` on its 12 main files reports 0 format issues and 0 lint errors.
