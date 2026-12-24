### Fixed (2026-12-24 — #1032: `cluster destroy` recognised the disruption-budget refusal by its wording)
- **The CLI matched the refusal's message text, so rewording the server message would have turned a node held for quorum into a failed drain that stops the destroy.**
- The CLI now classifies it by the problem `type`, `urn:pragmatica:problem:refusal.budget-not-held`, shared with the server through `DisruptionBudgetRefusal.PROBLEM_TYPE`; the `detail` text is free to change. No server-side bypass of the budget was added. `[mechanism: the type is derived from the drain ledger's refusal class and pinned by the problem-type golden list]`
- A CLI of this version against a node that sends no problem `type` for this refusal reports it as a failed drain.
