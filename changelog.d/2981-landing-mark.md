### Added (2026-12-24 - #2981: the leader records how far partition metadata has landed in the remote backup)
- **Landing mark** (#2981). The leader now records per stream partition which version of its metadata reached the remote backup. The record is written only after the remote confirmed the backup; without a remote nothing is recorded. [verified: `KvBackupLandingMarkTest`]
