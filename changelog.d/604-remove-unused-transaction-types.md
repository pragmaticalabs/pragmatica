### Removed (2026-12-24 — #604: five transaction types that nothing used)

- `IsolationLevel`, `TransactionConfig`, `TransactionContext`, `TransactionError` and `TransactionPropagation` are removed from `org.pragmatica.aether.resource.aspect`. Nothing in the runtime read them, so no propagation or isolation setting was ever applied; a slice that imported one no longer compiles. `Key` stays.
- Transactions are unchanged: `PgSqlConnector.transactional(c -> ...)` hands the callback a connector bound to the transaction, and generated `@PgSql` adapters built over `c` commit or roll back with it. A new test covers this against a real PostgreSQL.
