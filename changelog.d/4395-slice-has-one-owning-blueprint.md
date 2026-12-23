### Fixed (2026-12-23 — #4395: a rollout could unload a slice version another blueprint's running slice was compiled against)
- **A slice is owned by at most one blueprint, and a blueprint that declares a slice another one owns is refused with 409**, naming the slices and
  their owners. The owner is the blueprint the slice's committed target names; versions of one blueprint are the same owner.
- A publish, of blueprint text or of a blueprint artifact, is refused before anything is stored. Before, the blueprint was stored and only the
  cluster's deployment logic declined to deploy it. [verified: CrossBlueprintDependencyTest]
- The start of a rollout is refused the same way, also for a blueprint that was only registered or was stored before this change.
  [verified: CrossBlueprintDependencyTest]
- A slice target first created by a rollout or by a scale request now names its blueprint as the owner; before, it named none.
  [verified: CrossBlueprintDependencyTest, SliceRoutesScaleOrderingTest]
- Two publishes at the same moment can both pass the check and both be stored; the cluster then deploys only the first and raises
  `blueprint-rejected` for the other. [verified: CrossBlueprintDependencyTest]
