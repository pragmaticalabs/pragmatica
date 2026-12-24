### Fixed (2026-12-23 — #3936: the CLI reads `AETHER_ENDPOINT`)

- `aether` now takes its endpoint from, in order: `-c`/`--connect` or `--config`, then `AETHER_ENDPOINT` (a blank value
  counts as unset), then the active cluster context, then `localhost:8080`. Before, the variable that the getting-started
  guide and the `jbct init` deploy scripts name was not read, so those commands went to the active context. An endpoint
  from the variable gets no context credential. `deploy`, `blueprints deploy` and `artifacts deploy` print the endpoint
  and its source on stderr.
  [verified: aether/cli/src/test/java/org/pragmatica/aether/cli/AetherCliEndpointPrecedenceTest.java]
- `cluster destroy` and `cluster rotate-key` without `--cluster` are refused when `AETHER_ENDPOINT` is set or
  `-c`/`--connect` is given: they work on the active context, which the address may not name. Before, `destroy` ignored
  both and destroyed the context's cluster, and `rotate-key --connect` filed the other cluster's key under the context.
  `--config` on these two commands is refused the same way, and beside `--cluster` when the file's address is not that
  cluster's registered endpoint (before, `destroy` did not compare it). `-c`/`--connect` beside `--cluster` is now refused
  by every command that takes a cluster name
  (before, the name silently won); `AETHER_ENDPOINT` beside `--cluster` is ignored. To clear the refusal, remove the
  address and pass `--cluster <name>`.
  [verified: aether/cli/src/test/java/org/pragmatica/aether/cli/AetherCliEndpointPrecedenceTest.java]
- A REPL line that carries `--config` is refused: the option is read only when a session is started, so the line ran
  against the session's cluster with the file ignored, `cluster destroy` and `cluster rotate-key` included. Remove it, or
  leave the session and give `--config` on the command line.
  [verified: aether/cli/src/test/java/org/pragmatica/aether/cli/AetherCliEndpointPrecedenceTest.java]
- `cluster rotate-key --cluster <name>` saved the new key under the active context instead of `<name>`.
  [verified: aether/cli/src/test/java/org/pragmatica/aether/cli/AetherCliEndpointPrecedenceTest.java]
