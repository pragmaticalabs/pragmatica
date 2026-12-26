### Fixed (2026-12-25 — #4690: the Kafka bridge order test failed on a new topic; limit documented, and a missing partition is retriable)
- **Named limit:** with `acks=ALL`, the first records sent to a partition that was just created can fail with
  "outcome unknown" while later ones are stored. The order test now awaits one record per partition first. See
  `known-limitations.md`.
- **A send to a partition that the topic metadata does not show is now `Retriable`** (nothing was sent); it was
  `OutcomeUnknown`.
