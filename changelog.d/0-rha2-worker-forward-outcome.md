### Fixed (2026-12-22 — RHa2: a forwarded write with no answer reports an unknown outcome)
- **A worker reported a forward that got no answer as a plain failure, which an automatic retry could submit a second time
  although the core may already have applied it.** `ForwardingClusterNode.apply` now fails with
  `ForwardingError.OutcomeUnknown` when its 30 s wait ends, or, from L2b, when the node stops with the forward pending. The cause is
  terminal and not transient, so `Retry` does not re-send it.
  `[mechanism: OutcomeUnknown fixes isTerminal() to true and isTransient() to false whatever its origin]`
  A caller that sets its own shorter timeout on `apply` still gets that timeout, which is transient.
- **Recovery:** the commands may have been applied. Read the state back before submitting them again.
- From L2b, an `apply` on a stopped node is refused and nothing is sent.
  `[mechanism: apply re-checks the stopped flag after registering the forward, before the send]`
- **HTTP:** on a worker, a write whose forward gets no answer within 30 s answers 500; before it answered 503.
  `[mechanism: ErrorMapper answers 503 only for a transient cause]`
- **One caller repeats after an unknown outcome:** the boot-time encryption-marker check. It reads the committed marker again,
  decides by it if present, and writes again only if it is absent; a committed marker of the other mode still refuses the boot.
  `[mechanism: the marker key is write-once at the applier, so a repeated write of the same mode changes nothing]`
