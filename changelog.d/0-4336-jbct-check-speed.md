### Changed (2026-12-22 — #4336: `jbct check` was slow on large source sets)
- **Faster CST traversal** (#4336). `CstNodes.stream`/`findAll` walk the syntax tree by index instead of nesting one stream stage per tree level, and `findAncestorPath` follows parent links instead of searching from the root. No finding changes.
- **Progress on long runs** (#4336). `jbct` prints `jbct: <done>/<total> files` on stderr every 500 files; stdout is unchanged.
- **Files in parallel** (#4336). `check`, `lint`, `score`, `format --check` and `format --dry-run` process 4 files at a time (fewer on a smaller host). `--threads` and `-Djbct.threads` set the count. Findings do not depend on it; runs that write files stay on one thread.
- **Path order** (#4336). Source files are listed, and so reported, in path order on every host. Output order can differ once from earlier releases.
- **Launcher heap** (#4336). The `jbct` launchers pass `-Xmx1g` before `JBCT_OPTS`, so a `-Xmx` there still wins. A launcher written by `install.sh` changes only when `install.sh` runs again.
