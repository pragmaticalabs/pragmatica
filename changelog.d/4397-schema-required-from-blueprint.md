### Fixed (2026-12-23 — #4397: `schema_required = false` in blueprint.toml had no effect)
- **A deployment waited for migrations its author had turned off.** The value from blueprint.toml is now stored with the blueprint at publish and followed on both publish routes, rollback and leader change `[mechanism: resolved once at publish into a field of the stored blueprint, which rollback and restore copy]`. It no longer needs `strategy` beside it.
- `[deployment]` in resources.toml has no effect and now raises the `deployment-table-in-resources` deploy warning.
- A backup from an earlier version that holds a blueprint entry cannot be restored: the stored blueprint record changed shape. `[mechanism: the codec is positional and refuses the old record, StoredBlueprintLayoutTest]`
