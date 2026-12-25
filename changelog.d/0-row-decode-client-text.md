### Fixed (2026-12-25 — a failed row conversion answers with a fixed text)
- **A row which could not be decoded repeated the rejection text, stored value included, in the client answer.**
- A `RowDecodeError` now answers a client with `Database query failed`. Its `message()` and printed form name the
  column or composite field and the cause's type, not the cause's text; the cause object stays on `RowDecode`.
  `[verified: aether/resource/api/src/test/java/org/pragmatica/aether/resource/db/RowDecodeErrorTest.java]`
