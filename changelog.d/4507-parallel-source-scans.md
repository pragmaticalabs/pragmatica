### Performance

- **The three source scans of the build's tests run once per JVM and on all threads (#4507).** `CauseClientTextGuardTest`
  scanned the repository five times and `FlakeScanTest`/`SingleParkSleepTest` once each over the same files; each now
  shares one scan, per-file work runs in parallel with results in file order, and regular expressions that cannot match a
  file or line are no longer run on it. Findings are unchanged.
