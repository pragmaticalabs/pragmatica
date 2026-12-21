### Fixed (2026-12-21 — #4243: EmberPublishReplyLegRefusedTest published before the owner promoted)
- **Test gate** (#4243). The first publish of the reply-leg-refused test now waits for the owner's promotion gate, not only a committed full ISR.
