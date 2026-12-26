### Fixed (2026-12-23 — #4395: a slice is owned by at most one blueprint)
- **A slice is owned by at most one blueprint, and a blueprint that declares a slice another one owns is refused with 409**, naming the slices and
  their owners. The owner is the blueprint the slice's committed target names; versions of one blueprint are the same owner.
- A publish, of blueprint text or of a blueprint artifact, is refused before anything is stored. [verified: CrossBlueprintDependencyTest]
- The start of a rollout is refused the same way, also for a blueprint that was only registered or was stored before this change.
  [verified: CrossBlueprintDependencyTest]
- A slice target first created by a rollout names its blueprint as the owner. [verified: CrossBlueprintDependencyTest]
- `POST /api/v1/scale` of a slice that is not deployed is refused with 409 and names the way out: deploy the blueprint that declares the slice.
  An automatic rollback of such a slice writes nothing. [verified: SliceRoutesScaleFloorTest,
  RollbackManagerAutoRollbackSafetyTest]
- Two publishes at the same moment can both pass the check and both be stored; the cluster then deploys only the first and raises
  `blueprint-rejected` for the other. [verified: CrossBlueprintDependencyTest]
- A new leader applies the same rule to what it reads from the store: the committed target names the owner, and where there is no target, the blueprint
  published first among those still deploying the slice is the owner. It closes the deployment of a refused blueprint as failed with cause `blueprint-rejected`; the refused
  blueprint owns only the slices it declares whose committed target names it, because a slice belongs to the blueprint its target names, and removing
  it changes nothing of another application's.
  [verified: CrossBlueprintDependencyTest]
- When a publish is refused, the leader holds the stored version of the blueprint and gives it each slice it declares whose committed target names it,
  because a new leader reads the same from the store. [verified: RefusedRepublishTest]
- **Known limit:** A slice target that was still being written when its publish was refused can be missing after a leader change. Publish the wanted version again.
- When the refused version declares another version of a slice that runs, the version that runs keeps its routes, because the slice's committed target
  still names it; a later accepted publish replaces them, and deleting the application removes them. [verified: RefusedUpgradeTest]
- **Known limit:** After a publish that moves a slice to another version and is then refused by the cluster, a rolling update of that slice and its rollback do not declare the running version's route again (the running instances still answer it), and the refused version's route is already declared when the publish is refused. Publish the wanted version again.
- A register-only publish opens no apply and records no deployment in progress. It is refused with 409 while an apply of the same blueprint version
  is open, and removes the apply record and the outcome of an ended one. [verified: CrossBlueprintDependencyTest]
- No version of a blueprint is deleted while any version of it is being rolled out; the request is refused with 409.
  [verified: CrossBlueprintDependencyTest]
- A publish that is under way when a rollout of another version starts does not send its slice target again, so that the re-sent target cannot
  replace the version being rolled out. [verified: CrossBlueprintDependencyTest]
- A version that is only registered keeps no slice target when a deployment is rolled back to it. [verified: CrossBlueprintDependencyTest]
- New operator warning `rollout-dropped-target` (INFO): the start of a rolling update drops the version of an earlier publish that has not taken the
  slice yet, because the rolling update decides which version the slice runs. It names the dropped version, its instance count and the application
  that published it, and says to publish it again after the rolling update if it is still wanted; the leader also logs it at WARN. It is not raised
  when the earlier publish was of the version being rolled out. [verified: CrossBlueprintDependencyTest, EffectTranslatorTest]
- In the rollback of a failed publish only a version published after the failed one keeps a slice from the restored version,
  because an earlier publish has been superseded by the failed one. [verified: RegisteredVersionRolloutTest]
- **Known limit:** The rollback of a failed publish can stop a version that was running, in two cases: (1) a version was registered, then published under the same id, and that publish failed; (2) an older version was published again after a newer one, and that publish, or a later publish of the newer version, failed. Publish the version that was running again.
- **Known limit:** Two publishes of one application whose waits overlap: if the later one misses its deadline (15 minutes by default), it is rolled back, and in some cases nothing runs afterwards, even if the first one had reported success. Publish the wanted version again. Wait until one publish has finished deploying, or has been rolled back, before you start the next.
- The start of a rolling update is refused with 409 while an apply of a version of the blueprint is open, because that apply still decides which
  versions run; start it again once the apply has ended. [verified: CrossBlueprintDependencyTest]
- **Known limit:** Wait until a publish has finished deploying, or has been rolled back, before you start a rolling update of the same application. Otherwise a slice both contain can go to the rolling update while the publish is rolled back, or can end up stopped; complete or roll back the rolling update, then publish again to repair it.
- Nothing is rolled back automatically while any slice the blueprint declares is in a rolling update, because the rolling update decides which
  versions run; the apply stays open and is decided again once the rolling update ends. [verified: SlBlueprintTest, for a failure of the slice
  being updated; mechanism: the check covers every declared slice]
- A publish that would store something is refused while a rolling update of the blueprint is active (409) or no core leader is committed (503),
  and stores nothing. [verified: CrossBlueprintDependencyTest, for the rolling update; mechanism: a publish is one leader transaction, which needs
  a committed leader]
- A register-only publish of a running version with other content is refused with 409, because the running slices belong to the content being
  replaced; publish it to deploy the new content. [verified: RegisteredVersionRolloutTest]
- A version that was only registered applies its security settings once a rollout writes its slice targets, because the settings follow what is
  deployed. [verified: RegisteredVersionRolloutTest]
- **Every slice target names its owning blueprint; recreate a cluster from before this change**, because its stored
  targets may name none.
