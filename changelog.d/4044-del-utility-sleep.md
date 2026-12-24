### Removed (2026-12-17 — #4044: pre-GA deletions in core and utility, item Sleep)
- **`org.pragmatica.utility.Sleep` (`Sleep.sleep(TimeSpan)`) is removed**; it duplicated `TimeSpan.sleep()` in core, which has the same interrupt handling. Callers use `span.sleep()`. Its only user was test code in `integrations/cluster` (`LocalNetwork`), switched to `faultInjector.messageDelay().sleep()`.
