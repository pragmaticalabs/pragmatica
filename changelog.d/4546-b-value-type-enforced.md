### Changed (2026-12-25 — #4546: the store refuses a value type the write rule table does not name)
- **A put of a value of a type that `AetherKeyWriteRule` does not name for its key is refused.** Every `AetherKey` now declares the value type the store accepts; `ConsumerGroupKey` accepts its assignment and its tombstone through `ConsumerGroupEntry`. Removals are not affected.
