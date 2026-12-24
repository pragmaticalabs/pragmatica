### Fixed (2026-12-21 — #4280: a message routed through an unwired `DelegateRouter` threw an NPE into the sender)
- **`MessageRouter.DelegateRouter.route` before `replaceDelegate` threw a `NullPointerException`** on the caller's
  thread (the `delegate` field had no initial value). A sender holding a single-flight flag, such as
  `MembershipDeltaProjector`'s drain loop, was left wedged by that throw and never drained again.
- `integrations/messaging`: the router now starts with a delegate that drops the message and logs one ERROR naming its
  class and saying the router is not wired yet; `route` no longer throws before wiring. `quiesce` keeps its silent drop.
  [verified: integrations/messaging DelegateRouterUnwiredTest; aether-deployment
  MembershipDeltaProjectorTest$SinkThrowBeforeWiring]
- A message routed before wiring is lost, loudly. No production path routes before wiring today: `AetherNode` wires
  its router through `RabiaNode.buildAndWireRouter` while assembling the node. [mechanism: AetherNode.java:4071]
- The `MembershipAssemblyAlertWiringTest` harness, which handed an unwired router to the real `membershipJournal`,
  now wires it before emitting.
