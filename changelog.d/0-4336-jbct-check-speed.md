### Changed (2026-12-22 — #4336: `jbct check` was slow on large source sets)
- **Faster CST traversal** (#4336). `CstNodes.stream`/`findAll` walk the syntax tree by index instead of nesting one stream stage per tree level, and `findAncestorPath` follows parent links instead of searching from the root. No finding changes.
- **Progress on long runs** (#4336). `jbct` prints `jbct: <done>/<total> files` on stderr every 500 files; stdout is unchanged.
