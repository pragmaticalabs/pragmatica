### Changed (2026-12-25 — #3954: cache backend bound tests run on the controllable clock)
- **The cache backend bound tests no longer wait on real time** and keep the same test names.
- The cache interceptor reads elapsed time through the shared time source instead of the system clock `[mechanism: CacheMethodInterceptor]`.
