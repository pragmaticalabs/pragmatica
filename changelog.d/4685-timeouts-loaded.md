### Changed (2026-12-25 — #4685: a node is handed the `[timeouts]` of its config file, and keys it cannot honour are refused)
- **The `[timeouts]` values of a config file now reach the node.** A node started from a config file, and the nodes of
  `forge run` with a sibling `aether.toml`, ran compiled defaults for keys that have a reader, the cluster absence windows
  among them `[mechanism: the loaded record is handed to the node config]`. **A file that already sets such a key now
  changes behaviour on upgrade.** Not yet: `[timeouts.cluster] hello` and `reconciliation_interval`, `[timeouts.dht] operation`,
  the `[timeouts.election]` delays (the election itself), the QUIC transport's use of `ping_interval`, and in Forge the
  `auto_heal_*` keys. They take effect with the next change.
- **Five keys are refused at load, by name:** `[timeouts.cluster] channel_protection`, `[timeouts.deployment]
  max_lifecycle_retries`, and `[dht.replication] cooldown_delay`, `cooldown_delay_ms`, `cooldown_rate`. No node component
  read them. Delete the line to load the file. The unused replication cooldown class is removed.
- **A `[timeouts]` duration below 1 ms is refused at load** (`apply_schema_pause_max = "0s"` stays legal), and so is a
  `ping_interval` that is not strictly less than `core_absence` and `community_absence`
  `[mechanism: checks of the loaded configuration]`.
- **`[timeouts.deployment] activation_chain` below `activating` is refused at load**, defaults included: a file that sets only
  `activating` above `90s` also has to set `activation_chain` `[mechanism: checks of the loaded configuration]`.
