### Fixed (2026-12-25 — a failed row conversion answers with a fixed text)
- **A row which could not be decoded repeated the rejection text, stored value included, in the client answer.**
- A `RowDecodeError` now answers a client with `Database query failed`. Its `message()` and printed form name the
  column or composite field and the cause's type, not the cause's text; the cause object stays on `RowDecode`.
  `[mechanism: every RowDecodeError returns the fixed client text and names a cause by type only]`
- A rejection by a row mapper or a record factory, run by a connector, is now a `RowDecodeError.RowRejected`, so it answers with the same
  fixed text. A column read which fails in the JDBC, PostgreSQL async or jOOQ async PostgreSQL adapter, and a row conversion which
  fails in jOOQ, report the read and the error's class only; the error itself is not kept. Both jOOQ connectors keep
  only the class and the SQLSTATE of a converter's exception or non-fatal `Error`, of a failed column read, of a failed bind
  converter and of what a transaction callback itself throws; over JDBC also of any failure raised after the statement has run.
  Before, such a failure could be a `DatabaseFailure` holding the original. What the driver reports for the statement or the
  connection (syntax, constraint, connection, pool, timeout) is reported as before.
  `[mechanism: the JDBC and PostgreSQL async connectors type a mapper rejection; read failures keep no error text]`
- Limit: a function which throws inside a continuation the callback attaches (`.map` and the like) breaks the contract
  that supplied functions are total. The connector does not handle it: the runtime logs the exception with its text at
  ERROR, and the returned failure's `message()` and cause carry the text. The client text does not.
- Over JDBC, a read through `tx.dsl()` which fails after the statement has run reaches the callback as a jOOQ
  `DataAccessException` with a fixed text and no cause; its `sqlState()` is the SQLSTATE of the failure, or `00000`.
- A JDBC transaction whose callback throws an `Error` is now rolled back, as it was for an exception.
