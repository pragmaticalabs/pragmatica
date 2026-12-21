### Fixed (2026-12-21 — #4232: a quorum-lost node's stop outlived Ember's per-node bound)
- **One declared node stop budget** (#4232). The sum of the stop stages' bounds is a single 28 s budget; Ember's and Main's per-node bounds derive from it, so a stop inside its declared bounds settles before either.
