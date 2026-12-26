### Fixed (2026-12-25 — a failed row conversion answers with a fixed text)
- **A row which could not be decoded repeated the rejection text, stored value included, in the client answer.**
- A `RowDecodeError` now answers a client with `Database query failed`. Its `message()` and printed form name the
  column or composite field and the cause's type, not the cause's text; the cause object stays on `RowDecode`.
  `[mechanism: every RowDecodeError returns the fixed client text and names a cause by type only]`
- A rejection by a row mapper or a record factory, run by a connector, is now a `RowDecodeError.RowRejected`, so it answers with the same
  fixed text. A column read which fails in the JDBC, PostgreSQL async or jOOQ async PostgreSQL adapter, and a row conversion which
  fails in jOOQ, report the read and the error's class only; the error itself is not kept. The same holds for a converter
  or field read which fails inside a jOOQ fetch, over JDBC and over R2DBC; over JDBC this covers any error raised after the
  statement has run, and the SQLSTATE still classifies it. A statement the database refuses is reported as before. `[mechanism: the JDBC and PostgreSQL async connectors type a mapper rejection; read failures keep no error text]`
