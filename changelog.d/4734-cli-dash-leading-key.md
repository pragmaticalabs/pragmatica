### Fixed (2026-12-25 — #4734: an API key that begins with a dash is not accepted by the CLI)
- **A key that began with `-` could be read as an option, so the command line was refused.** Interactive mode no longer
  puts the key on a line's arguments: each line takes it from the session's `--api-key`, `AETHER_API_KEY` or the
  context, so a line resolves its key as the same command does outside a session, `--cluster` lines included.
  `[mechanism: a line's arguments carry no key]`
- Newly generated API keys and cluster secrets never begin with `-`; existing ones stay valid.
  `[mechanism: a draw that would begin with '-' is replaced by a new one]`
- A key typed as `--api-key` that resembles a declared option (for example one that begins with `-k`) is still refused;
  `AETHER_API_KEY` takes any key, and the help text says so. The messages do not repeat option values.
