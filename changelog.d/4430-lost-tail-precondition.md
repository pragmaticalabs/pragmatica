### Changed (2026-12-23 — #4430: test only, the lost-tail repair test no longer fails when the repair comes at once)
- **No behaviour change.** `EmberLostTailChunkRepairTest` asserted 500 ms after a dropped chunk that the replica still
  missed it; an interval repair inside that window is correct behaviour and failed the test. The replica's head is now read
  when the chunk is dropped, and a successful publish is accepted only if the replica holds the event
  `[verified: EmberLostTailChunkRepairTest]`.
- How long the replica stays behind is no longer asserted: the test does not control the repair's clock.
