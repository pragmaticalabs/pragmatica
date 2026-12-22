### Fixed (2026-12-22 — #4302: `ListenNotifyTest` waited on fixed sleeps)
- **Listen/notify tests assert after an observable condition**, not after a fixed sleep: the LISTEN acknowledgement,
  the commit or rollback future, and a control notification that proves an absence check's window elapsed with the
  connection live. Test-only; no production behaviour changed.
