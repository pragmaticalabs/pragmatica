### Fixed (2026-12-23 — #4401, #4411: a canary keeps and follows its own stages)
- **The stages a canary was started with were lost on a leader change**, and later promotes followed the default stages.
  They are now stored in the deployment record, and a new leader or a cluster restored from a backup continues with them.
  `[verified: aether/aether-invoke/src/test/java/org/pragmatica/aether/update/CanaryStagesResumeTest.java]`
- The first `promote` records the first stage; before, it was skipped. A canary started from the CLI therefore takes two
  promotes to reach 100 %.
  `[verified: aether/aether-invoke/src/test/java/org/pragmatica/aether/update/CanaryStageAdvanceTest.java]`
- Stages must be from 1 to 100 % and each higher than the one before it; a start with other stages is refused with `400`.
  `[verified: aether/node/src/test/java/org/pragmatica/aether/api/routes/DeployRouteStatusTest.java]`
- A deployment record with a corrupt field is no longer read with defaults or answered as `404`: `status`, `promote` and
  `complete` answer `500` and name the field. The deployment can still be rolled back while its versions, state, strategy
  and slices are readable, and until then its slices cannot be rolled out again. The refusal names the rollback, and
  `aether deploy list` shows the deployment with the state `UNREADABLE`.
  `[verified: aether/aether-invoke/src/test/java/org/pragmatica/aether/update/UnreadableDeploymentRecordTest.java, aether/node/src/test/java/org/pragmatica/aether/api/routes/DeployRouteStatusTest.java]`
- The format of the stored deployment record changed: two lists of stage percentages and observation minutes replace the
  strategy settings text. The formats are not compatible: do not run nodes built before and after this change in one
  cluster. A backup taken before this change that holds a deployment record cannot be restored.
