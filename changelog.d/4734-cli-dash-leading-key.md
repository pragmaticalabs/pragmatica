### Fixed (2026-12-25 — #4734: an API key that begins with a dash is not accepted by the CLI)
- **A key that began with `-` could be read as an option, so the command line was refused.** Interactive mode no longer
  puts the key on a line's arguments: each line takes it from the session's `--api-key`, `AETHER_API_KEY` or the
  context, so a line resolves its key as the same command does outside a session.
  `[mechanism: a line's arguments carry no key]`
- Newly generated API keys and cluster secrets never begin with `-`; existing ones stay valid.
  `[mechanism: a draw that would begin with '-' is replaced by a new one]`
- A key typed as `--api-key` that resembles a declared option (for example one that begins with `-k`) is still refused;
  `AETHER_API_KEY` takes any key, and the help text says so.
- A refused command line or key does not repeat a secret value. A command that fails unexpectedly reports where it
  failed and leaves the error message out. `[mechanism: that report is built from class names and frames only]`
- Connection, file and server-refusal errors name the server or the file and the reason, and the request's API key is
  masked in a refusal's text. `[mechanism: these errors are built from the address or path and the failure]`
- Errors of this command line do not show the user part of an address that was typed or configured.
  `[mechanism: an address holding an @ is replaced whole by "the configured server"]`
