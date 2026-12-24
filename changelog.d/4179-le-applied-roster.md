### Fixed (2026-12-18 — #4179: a departing leader skipped its re-elected replacement)
- **A Passive node (including a leader just removed from the voter roster) now admits and keeps a committed leader by its APPLIED voter roster, not its transport view.** A departing leader follows its successor and acks its drain; before, a replacement that won re-election was skipped and ended FAILED_KEPT_BOTH.
- **A Led follower still drops a leader that leaves the transport view (failure detection), unchanged.**
- **The skip log names the source that refused** (stored view in local mode, applied roster in cluster mode).
