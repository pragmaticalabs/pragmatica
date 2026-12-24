### Security (2026-12-24: the end of an API key)
- **The end of an API key is computed from its stored record**, and a revocation takes the earlier of the end in the record it reads and the requested
  end `[mechanism: every validity check of a stored key compares the clock with one end computed from the record]`. Limit: a revocation decided on a
  copy that is behind can replace a newer record.
- A key with an `expiresAt` stops being valid at that moment, whether or not the leader's sweep has marked the record `EXPIRED`, and a grace period
  never reaches past it.
- A repeated revocation keeps the first `revokedAt` of the record it reads, and `gracePeriodMs` counts from there.
- A revoked record whose `revokedAt + gracePeriodMs` is past the range of a 64-bit integer is refused.
