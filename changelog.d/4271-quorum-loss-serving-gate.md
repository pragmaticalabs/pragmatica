### Changed (2026-12-22 — #4271: quorum loss gates serving reversibly instead of draining)
- **An FSM2 core that stops receiving the committed quorum heartbeat now refuses new slice execution and stream delivery and
  resumes on the next majority heartbeat, instead of draining and exiting.** The refusal answers 503 (an error reply to an
  inter-node invoke) with its own reason, and each closing edge raises the `quorum-serving-gate-closed` warning (the
  reopening edge raises `quorum-serving-gate-reopened`). Management, DHT and stream reads keep answering during the cut.
  LEGACY cores, workers and an FSM2 core that has not yet served keep the QUORUM_LOSS drain. A core the majority removed
  stays refusing and does not exit by itself: stop it, or let the provider reap it.
  `[mechanism: the shared admission and the consumer fence read the gate; no stream consumer attaches while it is closed, and each gate edge reconciles, so delivery resumes from the committed cursor without a new publish; the quorum-loss chain skips the drain once the monitor has armed]`
