### Changed (2026-12-23 — #4414: comments and tests only, the reap's E4 read and terminal handlers have no guaranteed order)
- **No behaviour change.** Comments that claimed the E4 read is issued before the terminal handlers or before the identity
  retirement are corrected; no such order holds, and none is needed: the handlers and the retirement remove no input of
  the read `[mechanism: retirement removes only the directive, the departure record and its receipt]`.
