### Fixed (2026-12-18 — #4168: transaction-mode pool logical connections lost or doubled physical borrows)
- **A logical connection of `PgTransactionPool` now holds at most one physical connection, runs every operation on it
  while held, and returns each borrow exactly once.** Before, a connection-level query, script, prepare or begin inside
  an open transaction borrowed a second physical (the transaction's backend then leaked, and its commit failed); an
  operation on a connection pinned by `LISTEN` took the pinned backend and dropped it; two operations started without
  awaiting borrowed two physicals and leaked one. The physical is now held exactly while an operation runs, a
  transaction level is open or a subscription is live; operations on one logical connection run one at a time, in
  order, on that physical.
- `begin()` on a logical connection with a transaction already open opens a savepoint level; a commit or rollback of
  a transaction that has already ended fails with the new `SqlError.TransactionEnded` instead of a
  `NullPointerException`. `close()` rolls back an open transaction and ends live subscriptions before returning the
  physical; if that cleanup fails, the physical is shut down and its slot freed instead of being pooled. A close with
  nothing held (including one whose pending borrow failed) succeeds without borrowing. A failed outer `COMMIT` or
  `ROLLBACK` likewise has the physical shut down instead of pooled, since its transaction state is unknown.
- `Listening.unlisten()` on a logical connection acts only while its subscription is live, and only on the physical
  that subscription pins: a second call succeeds without borrowing or sending anything. Before, it sent `UNLISTEN` on
  the physical captured at subscribe time, which may by then serve another logical connection (two threads on one
  connection, and that connection's `LISTEN` ended).
- `PgTransactionPool` drops a disconnected physical returned to it and frees its slot even when a borrower is pending
  (before, it handed the dead physical straight to that borrower); the borrower gets a new physical in the freed slot.
- Prepared statements of a logical connection use the physical connection's statement cache (`maxStatements`, which the
  pool previously forced to 0), so a statement executed repeatedly is parsed once per physical. The logical
  connection's own statement registry, which was never consulted, is removed.
