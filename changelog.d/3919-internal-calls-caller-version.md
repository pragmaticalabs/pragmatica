### Changed (2026-12-23 — #3919: internal calls stay on the caller's version)
- **Internal slice-to-slice calls use exactly the version the caller names.** A rollout no longer splits internal
  traffic; before, a call could be sent to a node hosting only the other version, where a typed call failed with
  `Slice not found` and a fire-and-forget call was reported as successful and never ran.
  `[verified: aether/aether-invoke/src/test/java/org/pragmatica/aether/invoke/SliceInvokerCallerVersionTest.java, unit level with a stub transport]`
- A call naming a version with no registered instance fails in every form.
- A fire-and-forget hand-over is still not acknowledged: a node that stopped hosting the version after being chosen
  is not reported to the caller.
