### Fixed (2026-12-26 — #4757: a core removed during a network split kept running after the network healed)
- **A removed core was never told that it was removed.** After the heal the other cores refused its consensus requests and dropped its SWIM messages without an answer, so it could stay up outside the cluster. Only a core that happened to synchronize its whole state again read its own record and stopped.
- A core that drops a SWIM ping or announce now answers with the existing `IdentityRefused` if the sender's committed member record is departed, and the sender stops with exit code 78. A node without such a record gets no answer. No wire change. [verified: `SwimDepartedSenderTest`, `DepartedByRecordTest`]
- A node that is told so while its drain runs finishes the drain first, and the drain ends the process. [verified: `RefusedIdentityDrainTest`, `OwnDepartedHaltBootTest`]
- **With auto-heal off, start new nodes under new node-ids** for the cores that stopped; a removed node-id is not accepted again.
- Not covered: a core that is out of the voter roster while its member record is still active (#4502).
