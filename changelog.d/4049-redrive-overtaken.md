### Fixed (2026-12-24 — #4049: an older version of an application could come back after a leader change)
- **When two versions of an application were published shortly after each other, a new leader, or the rollback of the older one, could put the older version back over the newer.** The version published last now stays, and the outcome of the older deployment names the version that overtook it.
