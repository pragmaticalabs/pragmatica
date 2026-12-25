### Changed (2026-12-25 — #4557: tests waited out two fixed 30-second limits)
- **The drain by-id read bound and the route publication attempt bound can be supplied at construction.** The shipped default of each stays 30 seconds, there is no configuration key, and production behaviour is unchanged [verified: `DrainE4AnswerTest`, `HttpRoutePublisherConsensusRetryTest`].
