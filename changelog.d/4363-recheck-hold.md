### Fixed (2026-12-23 — #4363: the CTM tenure tests could let a second re-check tick pass a held one)
- **Test double only; no production change.** The hold on the unconfirmed re-check was a one-shot hook that re-armed itself, so a second tick could pass unheld.
- The hold now stands until the test releases it, for every tick of every tenure that reaches it after it is set. [verified: aether/aether-deployment/src/test/java/org/pragmatica/aether/deployment/cluster/CtmTenureInterleavingTest.java]
