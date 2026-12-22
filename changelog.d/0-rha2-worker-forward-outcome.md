### Fixed (2026-12-22 — RHa2: a forwarded write with no answer reports an unknown outcome)
- **A worker reported a forward that got no answer as a plain failure, which an automatic retry could submit a second time
  although the core may already have applied it.** `ForwardingClusterNode.apply` now fails with
  `ForwardingError.OutcomeUnknown` when its 30 s wait ends, or when the node stops with the forward pending. The cause is
  terminal and not transient, so `Retry` does not re-send it.
  `[mechanism: OutcomeUnknown fixes isTerminal() to true and isTransient() to false whatever its origin]`
  A caller that sets its own shorter timeout on `apply` still gets that timeout, which is transient.
- **Recovery:** the commands may have been applied. Read the state back before submitting them again.
- An `apply` on a stopped node is refused and nothing is sent.
  `[mechanism: apply re-checks the stopped flag after registering the forward, before the send]`
