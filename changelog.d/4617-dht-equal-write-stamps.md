### Fixed (2026-12-25 — #4617: two DHT writers with equal write stamps could lose a confirmed write)
- **A confirmed write could be lost after one node failure when two nodes wrote the same key in the same millisecond.**
- A DHT write's version is now the writer's hybrid logical clock reading followed by the writer's node id, so two nodes
  never produce equal versions: every replica keeps the same value, and the rollback of a failed write no longer removes
  the other node's entry. [verified: integrations/dht/src/test/java/org/pragmatica/dht/DHTEqualWriteStampTest.java]
