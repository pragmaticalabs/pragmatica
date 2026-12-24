### Fixed (2026-12-23 — #4259: a stalled deployment state machine held a node stop past its budget)
- **The close of the deployment state machines ends inside its bound.** With a stalled consumer, `stop()` waited up to 10 s for each of
  the two interpreters, and closed the cluster one a second time outside `STOP_BUDGET`. Both closes now share what is left of
  `DEPLOYMENT_WIRING_STOP_BOUND` (3 s), and a close that does not end in time is reported as a failed step of the stop.
  `[verified: AetherNodeStopWedgeBootTest]`
- **The drain that suspends the node's slices has a declared bound.** It could hold the caller of `stop()` for 10 s that no budget
  counted. It now has `DEPLOYMENT_DRAIN_STOP_BOUND` (3 s), a term of `STOP_BUDGET`; the budget stays 28 s. Past the bound the
  stop goes on with the `deployment-fsm-stop-timeout` warning, as before. `[verified: AetherNodeStopWedgeBootTest, StopBudgetTest]`
- **An orderly stop commits its stream consumers' cursors.** The final commits were issued after the router had stopped carrying
  consensus writes, so on a cluster of several nodes none settled, and every event since the last checkpoint was delivered again. They now
  run before it, for at most `CONSUMER_CURSOR_STOP_FLUSH_BOUND` (3 s), beside the drain, so the budget stays 28 s; the later close no longer waits
  5 s. A handler still running at the flush keeps its event uncommitted, and that event is delivered again (at-least-once).
  `[verified: EmberStopCommitsConsumerCursorTest, StreamConsumerRuntimeTest, StopBudgetTest]`
- **The backup stop ends its wait for git itself, and reports a git it could not kill.** The kill behind the final backup flush was
  given 60 s while the stop waited 1 s for it, so the node was gone before `BACKUP_STOP_FLUSH_FAILED` could say that a push may still
  land. The kill now gets `BACKUP_STOP_REAP_BOUND` (1 s) and the report is made before the stop completes, unless the flush has
  used up its own 10 s as well. A git that cannot be killed still outlives the stop. `[verified: AetherNodeStopBackupWedgeBootTest, KvBackupStopOrderTest]`
- **A webhook forwarder that does not close is named in the stop's report.** The result of its close was dropped. The stop now waits for it
  for at most `COMPONENT_TEARDOWN_STOP_BOUND` (5 s), beside the other components. `[verified: AetherNodeAlertForwarderShutdownTest]`
- **Exit code 3 no longer advises a restart**, for the reason given for 70 and 75 below. `[verified: MainShutdownTest]`
- **Exit codes 70 and 75 no longer advise a restart.** The peers refuse a restarted node's new boot token and it exits 78, so the
  FATAL lines and the operations reference now say to replace the node under a fresh NodeId. `[verified: MainShutdownTest]`
