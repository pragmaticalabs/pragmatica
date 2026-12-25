### Added (2026-12-25 — #4545: a build check for CLI options and management request fields that nothing reads)
- **A new CLI option or management request field with no reader in main code now fails the build** (#4545). The check names the class and member, and carries the inputs that are unread today in a list that can only shrink. "Is read" does not prove "has an effect".
