### Fixed (2026-12-24 — #3867: Terra management settings that the server could not act on were accepted)

- **An unknown or unserved endpoint id now stops the load, naming the setting and the id.** `management.endpoints.web.exposure.include` accepts only served endpoints (the launcher serves `health` and `info`); `exclude` and `management.endpoint.<id>.enabled` also accept `metrics` and `prometheus`. A configuration that started before with a mistyped id, or with `metrics` in `include`, is now refused.
- **The environment and `-Dterra.` now override `terra.toml` for `management.*` keys in either spelling** (`base_path` over `base-path`); the load stops only when one source writes both with different values. Names under `management.opentelemetry.resource-attributes.` keep `_`, and resource attributes set in the environment now reach the metric sinks.
- An `Accept` quality value above 1, such as `q=1.5`, is ignored as invalid.
