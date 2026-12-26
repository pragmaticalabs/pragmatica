### Changed (2026-12-25 — #3954: scheduled task tests run on the controllable clock)
- **Three scheduled task test classes no longer wait on real time** and keep the same test names; observation spans are unchanged.
- The scheduled task manager reads wall time through the shared time source instead of the system clock `[mechanism: ScheduledTaskManager]`.
