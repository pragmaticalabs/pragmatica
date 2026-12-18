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
  physical.
- Prepared statements of a logical connection use the physical connection's statement cache (`maxStatements`, which the
  pool previously forced to 0), so a statement executed repeatedly is parsed once per physical. The logical
  connection's own statement registry, which was never consulted, is removed.
