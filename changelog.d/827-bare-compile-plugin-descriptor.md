### Fixed (2026-12-24 — #827: a bare `mvn compile` from the root failed on a clean tree)
- **The reactor's Maven plugin modules now generate `plugin.xml` in the `compile` phase** (`jbct-maven-plugin`, `pg-maven-plugin`, `terra-maven-plugin`). It was generated in `process-classes`, one phase too late for modules that run the plugin from the same reactor.
