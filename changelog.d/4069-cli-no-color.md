### Fixed (2026-12-24 — #4069: `aether --no-color` had no effect)

- **`--no-color` turns off the colour of help and usage errors**, in any position, with or without a value (`--no-color=true`), for a REPL session and for a single line of one. It was accepted and read by nothing. [verified: aether/cli/src/test/java/org/pragmatica/aether/cli/AetherCliColorTest.java]
