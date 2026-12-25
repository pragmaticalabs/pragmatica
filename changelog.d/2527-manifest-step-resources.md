### Fixed (2026-12-25 — #2527: the slice manifest omitted resources declared on step factories)
- **A missing config section of a resource declared on a step factory is now refused** by the blueprint build and by deploy preflight, as for a slice factory parameter. Add the named section to `resources.toml` or the deployment config. `[mechanism: the manifest is written from the same analyses the slice factory is generated from]`
- Publishers and stream resources declared on step factories now appear in the manifest's `publish.topic` and `stream.*` entries.
- **A method-interceptor config section (`@ResourceQualifier` on a method) is now listed too**, so a missing one is refused the same way. Before, the slice was accepted and the section was missing at activation.
