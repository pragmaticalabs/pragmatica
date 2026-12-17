### Fixed (2026-12-17 — #4046: a leaked FSM timer's ERROR landed in a later test's log capture)
- **Test-only.** No test in `aether-deployment` ended the FSMs it built, so the re-arming timers of the cluster FSM's `Active`
  (1 s, 2 s, 5 s) and of the node FSM outlived their test and fired inside a later one. #3995 filtered the capture by thread,
  which hid the symptom (and hid real ERRORs from the test's own timers). Now `FsmTestHarness` collects the harnesses built
  between `beginScope()`/`endScope()` and an autodetected JUnit extension (`EndsFsmLifetimes`) dispatches `Shutdown`, the
  production stop, to each at the end of every test; the thread filter is gone and the log counts are exact.
