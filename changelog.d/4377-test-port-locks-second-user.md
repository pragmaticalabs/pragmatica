### Fixed (2026-12-23 — #4377: cluster test ports on a build host shared by two users)

- **What was wrong:** the test port allocator of `aether/node` counts a port as taken when it cannot open the port's lock file under `/tmp/aether-test-ports`. Lock files are never deleted and were created writable by their owner only, so on a host where a second user runs the tests nearly every port looked taken and the allocator ran out of candidates.
- A lock file another user owns is now locked through a `<port>.foreign.lock` companion plus a shared lock on the original, and new lock files are writable by every user. No file is deleted. Test-only change [verified: aether/node/src/test/java/org/pragmatica/aether/node/ClusterTestPortsTest.java].
