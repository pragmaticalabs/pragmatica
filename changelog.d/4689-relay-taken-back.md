### Changed (2026-12-25 — #4689: the relay of a returning node's sign of life is taken back for now)
- The change for #4643 is reverted: a cluster test shows that two nodes can stay connected after holding each other dead. It returns when the reconnect is right.
