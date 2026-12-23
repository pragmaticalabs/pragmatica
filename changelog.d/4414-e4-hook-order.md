### Fixed (2026-12-23 — #4414: a drain's reap could retire the node before the reap's E4 read was issued)
- **The E4 read was attached as an independent consumer**, so nothing ordered it before the two handlers of the reap's
  answer when the provider answered asynchronously.
- The read is now issued before either handler runs, on a confirmed and on a failed reap; its answer is still not
  awaited `[verified: aether/aether-deployment/src/test/java/org/pragmatica/aether/deployment/cluster/DrainE4CallersTest.java]`
