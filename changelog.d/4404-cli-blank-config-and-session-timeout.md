### Fixed (2026-12-24 — #4404: a blank `--config` and a REPL session's `--request-timeout`)

- **A blank `--config` is refused by name** as a usage error, as a blank `--connect` and `--cluster` are. It was read as no option at all, so the command went to `localhost:8080`, taking an explicit `--api-key` with it. [verified: aether/cli/src/test/java/org/pragmatica/aether/cli/AetherCliEndpointPrecedenceTest.java]
- **A REPL session can be started with `--request-timeout`, and its lines run under that limit.** The command printed the usage help instead of starting a session. A line's own `--request-timeout` still applies to that line. [verified: aether/cli/src/test/java/org/pragmatica/aether/cli/AetherCliEndpointPrecedenceTest.java]
