### Removed
- **`org.pragmatica-lite:jdbc` and `org.pragmatica-lite:jooq`** (`integrations/db/jdbc`, `integrations/db/jooq`) are dropped (D2). The runtime's `aether/resource/db-jdbc` carries what it needs: `JdbcParameters` moved in, and its row accessor reads `Instant` columns via `getObject(col, Instant.class)` with a UTC calendar. The work is preserved on `historical/db-jdbc-jooq`.
