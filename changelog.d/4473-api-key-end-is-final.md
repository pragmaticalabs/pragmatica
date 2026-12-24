### Security (2026-12-24: the end of an API key is final)
- **A revoked or expired API key does not become valid again.** Once a key has passed its `expiresAt` or the end of its grace period, no later
  revocation or expiry of that record makes it valid `[mechanism: every validity check of a stored key compares the clock with one end computed
  from the record, and a revocation takes the earlier of the current and the requested end]`.
- A key with an `expiresAt` stops being valid at that moment, whether or not the leader's sweep has marked the record `EXPIRED`, and a grace period
  never reaches past it.
- Revoking a key a second time can only bring its end closer. The record keeps the first `revokedAt`, and `gracePeriodMs` counts from there.
