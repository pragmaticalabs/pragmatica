### Added (2026-12-25 — #4546: every KV key type declares its write rule)
- **`AetherKeyWriteRule.writeRuleOf` names, for each key type, the value types written under it and either the fences the store applies or the reason the last writer wins.** The switch has no default, so a new key type does not compile until it has a rule. No key changes behaviour.
