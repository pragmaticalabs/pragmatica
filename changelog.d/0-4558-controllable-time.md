### Added (2026-12-24, #4558: tests can own the clock)

- `org.pragmatica.lang.utils.Time` is the one place core reads the clock, arms timers and starts threads of its own.
  On the system clock behaviour is unchanged. The `testing` library adds `ControlledTime`, a JUnit extension that
  holds time and moves it by hand, so a 30 s timeout is tested in milliseconds. The wall clock can also be stepped alone,
  forward or back.
