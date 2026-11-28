### Fixed (2026-11-28 — #3285: readers of the committed cursor on a worker read an empty mirror)
- **A worker reported a rewind the core had committed as "not committed", and the topic status read "none committed"**: a
  worker's replica excludes cursor checkpoints and delivers no put notification for one, yet four readers took their
  answer from that mirror or from a notification. Each now reads the committed cursor through ONE authoritative read
  (the #3283 consensus read on a worker; a core still reads its own committed state): the rewind witness
  (`RewindNotCommitted` on a rewind the core accepted), the rewind mint (a worker's second rebuild minted an epoch that
  was not strictly newer, which the applier refused silently), the `groups` route's committed cursor and epoch, and the
  projection's cursor follow (below). `ProjectionNodeSupport` takes the authoritative read as its only cursor source, so
  the local mirror cannot be handed to it.
- A read that fails is never taken as "none committed": a rewind or a mint that cannot read fails with the read's own
  cause, and a `groups` row reports `committedCursorUnreadable` (the cause, `""` when the read answered) with no cursor
  and no epoch. The new field is additive in the `groups` JSON.
- A worker-hosted projection whose assignment moved away mid-rebuild now leaves REBUILDING on the group's committed
  cursor: the cursor hook pulls the committed cursor on the reconcile cadence (5 s), for each hosted projection that is
  REBUILDING and each of its rebuilding partitions only, through the same read. A worker with no rebuilding projection
  sends nothing; a core reads its own state (the put notification still reports there at once). An unreadable or absent
  answer reports nothing and the next tick reads again, so a failed read costs promptness only.
