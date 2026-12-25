### Changed (2026-12-25 — #4534: one open deployment per application)
- **A blueprint has at most one open deployment, across all its versions; another publish of it is refused with 409** until that deployment
  ends. This holds for deploying and register-only publishes. The refusal names the open version, its attempt and when it opened.
  [verified: SecondPublishTest]
- Of two publishes of one blueprint sent at the same moment, one commits and the other is refused. [verified: SecondPublishTest]
- A deployment that fails, or that the cluster refuses after accepting the publish, is rolled back to the version named by the targets of the
  slices it declares. When they name none, the same version comes back if it was registered only or still runs; otherwise the blueprint is
  removed. [verified: SecondPublishTest, CrossBlueprintDependencyTest]
- Limit: a publish records one predecessor. If 2.0.0 replaced only some slices of 1.0.0, and 1.0.0 is then published again and fails, 2.0.0
  comes back and the slices that only 1.0.0 declares are removed. [verified: SecondPublishTest]
