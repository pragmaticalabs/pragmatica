### Fixed (2026-12-22 — #3864: a late first put after a refused takeover could reopen a failed route row)
- **A put that a refused write had already brought into the leader's mirror was read as a restore.** It reopened route rows that a fatal failure of that attempt had left `Failed`, and they ended `Published`.
- The leader now notes an attempt it learned from a refusal and not yet from a put notification; the first put of that attempt is a new attempt. A rollback restore still reopens the rows. `[verified: RoutesClaimantTest]`
