### Fixed (2026-12-25 — #4622: a ClusterFsm rig test could time out because its own settle barrier took the planted fault)
- **Test code only, no runtime change.** The rig's planted step and sink faults now name the input whose step throws, so a
  settle barrier cannot take them. [verified: aether/aether-deployment/src/test/java/org/pragmatica/aether/deployment/wiring/ClusterFsmFailedStepLatchTest.java]
