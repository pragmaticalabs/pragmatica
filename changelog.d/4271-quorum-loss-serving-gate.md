### Changed (2026-12-22 — #4271: quorum loss gates serving reversibly instead of draining)
- **An FSM2 core that stops receiving the committed quorum heartbeat now refuses new slice invocations and stream delivery and
  resumes after the next majority heartbeat, once a consensus read of its own record answers ACTIVE or DRAINING while it is a
  voter, instead of draining and exiting.** The refusal answers 503 (an error reply to an
  inter-node invoke) with its own reason, and each closing edge raises the `quorum-serving-gate-closed` warning (the
  reopening edge raises `quorum-serving-gate-reopened`). Management, DHT and stream reads keep answering during the cut.
  Not gated: durable-entity mutators run by forwarded commands and timers, config-change notify, and an operator's projection
  rebuild over the management API.
  Workers and an FSM2 core that has not yet served keep the QUORUM_LOSS drain. Known gap
  (#4502): nothing ensures that a core that is out of the voters after the heal is voted in again, and nothing stops it; a core whose
  closed gate finds it out of the voters stays up and closed until it is voted in again or an operator replaces it.
- **A closed serving gate does not reopen unless the core is a voter then.** It reopens only when a consensus read of the node's own
  record, submitted after the gate closed, answers ACTIVE or DRAINING while the voter roster its consensus engine has installed
  contains the node. Neither a heartbeat committed before the removal nor a record that still reads ACTIVE after it reopens a
  removed core. When the read keeps failing or finds no record, or the core stays out of the roster, the core keeps refusing and raises `quorum-serving-gate-reopen-blocked` (ended by `quorum-serving-gate-reopen-unblocked`),
  which names the installed voter roster, the phase of the core's applied record and since when it refuses.
  Leaving the roster does not close an open gate: a removed core whose link healed before the gate closed, whose process was paused,
  or whose removal applies after it reopened, can execute slices until it applies its DEPARTED record or its quorum timeout runs
  out, while the same slices may run elsewhere.
  `[mechanism: the shared admission and the consumer fence read the gate; no stream consumer attaches while it is closed, and each gate edge reconciles, so delivery resumes from the committed cursor without a new publish; the quorum-loss chain skips the drain once the monitor has armed]`
