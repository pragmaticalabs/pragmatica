### Changed (2026-12-25 — #3954: a drain window is measured on the shared time source)
- The drain procedure reads its start and end times through the shared time source instead of the system clock, the same source the departure push reads to honour the window `[mechanism: DrainProcedure]`. The drain procedure tests run on the controllable clock.
