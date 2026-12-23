### Fixed (2026-12-23 — #3936: the CLI reads `AETHER_ENDPOINT`)

- `aether` now takes its endpoint from, in order: `-c`/`--connect` or `--config`, then `AETHER_ENDPOINT` (a blank value
  counts as unset), then the active cluster context, then `localhost:8080`. Before, the variable that the getting-started
  guide and the `jbct init` deploy scripts name was not read, so those commands went to the active context. An endpoint
  from the variable gets no context credential. `deploy`, `blueprints deploy` and `artifacts deploy` print the endpoint
  and its source on stderr. `cluster rotate-key` without `--cluster` is refused when the endpoint comes from the variable;
  clear it by passing `--cluster <name>` or unsetting `AETHER_ENDPOINT`.
  [verified: aether/cli/src/test/java/org/pragmatica/aether/cli/AetherCliEndpointPrecedenceTest.java]
- `cluster rotate-key --cluster <name>` saved the new key under the active context instead of `<name>`.
  [verified: aether/cli/src/test/java/org/pragmatica/aether/cli/AetherCliEndpointPrecedenceTest.java]
