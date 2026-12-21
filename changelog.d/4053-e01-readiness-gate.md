### Fixed (2026-12-21 — #4053: E01 heavy forge test red on WARNINGS x2 from an early deploy)
- **The E01 test deployed before the leader's readiness view listed a READY core**, so the deploy pass met a genuinely empty
  audience and raised the true `placement-audience-empty` warning, closed by `placement-audience-available` one pass later
  (ruling C-E01-AUD: correct behaviour; the product is unchanged).
- `Fsm2DeployE01Test` now gates its deploy on the leader's readiness view listing at least one READY core, and its ledger names
  every `FsmWarningKey` raised or closed during the run. The early-deploy open/close pair is pinned
  [verified: aether/node/src/test/java/org/pragmatica/aether/deployment/cluster/fsm2/EarlyDeployAudienceWarningTest.java]
  (an FSM-harness test, not the live path).
