### Fixed (2026-12-23 — #4448: publish silently ignored blueprint names nothing reads)
- **A misspelled or misplaced setting in a blueprint, including a security override, was accepted and had no effect.** Publish (both routes) and validate now refuse every key and table that nothing reads, naming it and the nearest known name [verified: BlueprintUnappliableValueRefusalTest, BlueprintUnreadNameTest].
- `jbct:generate-blueprint` no longer writes the root `version` line, which nothing read. Regenerate a blueprint produced by an earlier plugin before publishing it; publish refuses the line.
- Stored blueprints are read with the same rule; a blueprint stored with an unread name is refused when it is read again.
- A `[deployment]` table with neither `strategy` nor `schema_required` is now refused if it holds other keys.
- Earlier documentation showed `timeout_ms`, `memory_mb`, `load_balancing`, `affinity_key` and `autoscale.*` on a `[[slices]]` entry. None was ever implemented; publish now refuses them.
