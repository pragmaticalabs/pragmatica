### Changed (2026-12-22 — #4271: quorum loss gates serving reversibly instead of draining)
- **An FSM2 core that stops receiving the committed quorum heartbeat now refuses new slice execution and stream delivery and
  resumes on the next majority heartbeat, instead of draining and exiting.** The refusal answers 503 (an error reply to an
  inter-node invoke) with its own reason, and each closing edge raises the `quorum-serving-gate-closed` warning (the
  reopening edge raises `quorum-serving-gate-reopened`). Management, DHT and stream reads keep answering during the cut.
  LEGACY cores, workers and an FSM2 core that has not yet served keep the QUORUM_LOSS drain. A core that
  lost the majority does not serve after the heal until it is a voter again. Known gap (#4502): a core that is out of the voters
  after the heal is neither voted back in nor stopped; it stays up with its gate closed until an operator replaces it.
- **A closed serving gate reopens only after a consensus read of the node's own record, submitted after the gate closed, shows it is not
  DEPARTED.** A heartbeat committed before the removal can no longer reopen a removed core. When the read keeps failing or finds no
  record, the core keeps refusing and raises `quorum-serving-gate-reopen-blocked` (ended by `quorum-serving-gate-reopen-unblocked`),
  which names the installed voter roster, the phase of the core's applied record and since when it refuses.
  The read does not cover a gate that is still open: a removed core whose link healed before the gate closed, or whose process was
  paused, can execute slices until it applies the record or its quorum timeout runs out.
  `[mechanism: the shared admission and the consumer fence read the gate; no stream consumer attaches while it is closed, and each gate edge reconciles, so delivery resumes from the committed cursor without a new publish; the quorum-loss chain skips the drain once the monitor has armed]`
