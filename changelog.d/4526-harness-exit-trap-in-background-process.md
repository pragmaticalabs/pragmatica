### Fixed (2026-12-24 — #4526: a background process of the integration harness could run the suite's EXIT cleanup)
- A background process signalled right after the fork, before bash had reset the traps it took over, ran its parent's EXIT trap. The trap installed by the process registry in `lib/common.sh` now does nothing in any other process, and is installed before the library forks.
- The first `poll_until` call under a zero deadline now gets a full second.
