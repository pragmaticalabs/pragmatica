### Fixed (2026-12-13 — #3980: an at-risk drain was recorded as COMPLETED)
- **A drain whose departure push failed, threw, or left sole-copy pages unacked could read as a clean `COMPLETED`.** The drain still
  proceeds to exit exactly as before (no exit gate moved); what changed is that "not every page was acked" is never turned into `COMPLETED`.
  A failed or thrown push now yields `COMPLETED_WITH_DATA_AT_RISK` in `DrainProcedure`, the push-settled emitter receives the outcome, and
  the drain ledger's E1 settle requires a `SettleOutcome` and records an at-risk one as the new `EndCause.COMPLETED_WITH_DATA_AT_RISK`,
  which `plannedGone` does not read. `[verified: aether/node DrainAtRiskEndRedTest, aether-deployment HoldAnswerSeamTest, aether/slice DrainLedgerTransitionsTest, integrations/consensus DrainViewPlannedGoneTest]`
- **Wire:** the new `EndCause` constant sits before the `UNKNOWN` sentinel. Ordinals 0..4 are unchanged; an older node reads the new ordinal
  as `UNKNOWN`, never `COMPLETED`. `[verified: integrations/consensus DrainWireTest]` The node's `SETTLED` pong value is unchanged: no reader
  of it acts on the outcome, so none is carried on the wire. `[mechanism: every consumer matches it through NodeReportedState.isDraining]` `WIRE_GENERATION` is 22 (D1 took 21).`
