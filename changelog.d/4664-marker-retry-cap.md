### Fixed (2026-12-25 — #4664: a node that waited for its storage marker stayed not-ready up to 30 s longer than needed)
- **Nothing wakes the retry of the encryption-marker check when the marker becomes readable**, so the retry delay is the extra
  time a starting node stays not-ready. Its cap is 5 s instead of 30 s; an attempt is one barrier and one small read. [verified:
  `StorageFactoryKvMarkerRetryTest#markerRetryBackoff_neverWaitsLongerThanFiveSeconds`]
- A waiting check no longer logs a WARN line per attempt: the first failed attempt and every twelfth one after it (about one a
  minute at the cap), the others at DEBUG. [verified: `StorageFactoryKvMarkerRetryTest`]
