# Resource Reference

## How Resource Provisioning Works

Slices access infrastructure — databases, HTTP clients, caches — through **resource qualifiers**. You annotate factory method parameters, and the annotation processor generates the provisioning code. You never create connections or clients manually.

### Built-In Qualifiers

Aether ships these built-in qualifiers:

| Annotation | Resource Type | Config Section |
|------------|--------------|----------------|
| `@PgSql` | `PgSqlConnector` | `"database"` |
| `@Sql` | `SqlConnector` | `"database"` |
| `@Http` | `HttpClient` | `"http"` |
| `@Notify` | `NotificationSender` | `"notification"` |
| `@Jwt` | `JwtSigner` | `"jwt"` (no keys read) |

### Aether Persistence (AEP) — PostgreSQL Persistence (`@PgSql`)

Type-safe persistence with compile-time SQL validation. Define an interface, annotate with `@PgSql`, and the annotation processor validates queries against your schema. See the [AEP Guide](persistence-guide.md) for full documentation.

```java
@PgSql
public interface OrderPersistence {
    Promise<Option<OrderRow>> findById(long id);
    Promise<List<OrderRow>> findByStatus(String status);
    Promise<OrderRow> save(OrderRow order);
}
```

### Generic SQL (`@Sql`)

```java
import org.pragmatica.aether.resource.db.Sql;
import org.pragmatica.aether.resource.db.SqlConnector;

@Slice
public interface UserRepository {

    record FindRequest(long userId) {}
    record User(long id, String name, String email) {}

    Promise<User> findUser(FindRequest request);

    static UserRepository userRepository(@Sql SqlConnector db) {
        return request -> db.query(
            "SELECT id, name, email FROM users WHERE id = ?",
            request.userId()
        ).map(UserRepository::toUser);
    }

    private static User toUser(/* row mapping */) {
        // Map database row to User record
    }
}
```

The `@Sql` annotation tells the processor this parameter is a resource dependency configured from the `"database"` section of `aether.toml`. At runtime, the generated factory calls `ctx.resources().provide(SqlConnector.class, "database")` and passes the result to your factory.

### Custom Qualifiers

When you need multiple databases or want descriptive naming, create custom qualifier annotations:

```java
@ResourceQualifier(type = SqlConnector.class, config = "database.orders")
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.PARAMETER)
@interface OrderDb {}

@ResourceQualifier(type = SqlConnector.class, config = "database.analytics")
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.PARAMETER)
@interface AnalyticsDb {}
```

Use them on factory parameters:

```java
@Slice
public interface OrderAnalytics {

    record ReportRequest(String period) {}
    record Report(int orderCount, double totalRevenue) {}

    Promise<Report> generateReport(ReportRequest request);

    static OrderAnalytics orderAnalytics(@OrderDb SqlConnector orders,
                                         @AnalyticsDb SqlConnector analytics) {
        record orderAnalytics(SqlConnector orders,
                              SqlConnector analytics) implements OrderAnalytics {
            @Override
            public Promise<Report> generateReport(ReportRequest request) {
                return Promise.all(
                    countOrders(request.period()),
                    sumRevenue(request.period())
                ).map(Report::new);
            }

            private Promise<Integer> countOrders(String period) {
                return orders.query("SELECT count(*) FROM orders WHERE period = ?", period)
                             .map(OrderAnalytics::extractCount);
            }

            private Promise<Double> sumRevenue(String period) {
                return analytics.query("SELECT sum(revenue) FROM sales WHERE period = ?", period)
                                .map(OrderAnalytics::extractSum);
            }
        }
        return new orderAnalytics(orders, analytics);
    }

    private static Integer extractCount(/* row */) { /* ... */ }
    private static Double extractSum(/* row */) { /* ... */ }
}
```

Each qualifier maps to a separate configuration section in `aether.toml`:

```toml
[database.orders]
jdbc_url = "jdbc:postgresql://localhost:5432/orders"
username = "app"
password = "secret"

[database.analytics]
jdbc_url = "jdbc:postgresql://localhost:5432/analytics"
username = "app"
password = "secret"
```

### Dependency Classification

The annotation processor classifies factory parameters automatically:

| Parameter Pattern | Classification | What Happens |
|-------------------|----------------|--------------|
| `@Sql SqlConnector db` | Resource dependency | Provisioned from `aether.toml` |
| `InventoryService inventory` | Slice dependency | Proxy generated for remote calls |
| `OrderValidator validator` | Plain interface | Factory method called directly |

### Configuration Section Naming

Resource configuration is layered, not single-file. A slice may bundle its own
`META-INF/resources.toml` inside the JAR — **slice-intrinsic defaults**, parsed by `SliceStore`
with `${secrets:...}` placeholders resolved (see [Secret Handling](#secret-handling) below). The
operator/node-level `aether.toml` (plus the KV-Store config overlay above it) is the **deployment
layer**; it wins over the slice's intrinsic defaults when both define the same key [mechanism:
first-wins `LayeredConfigProvider`, node-composite listed first].

Both layers use the same section pattern, `[type.qualifier]`:

```toml
[http.payment-gateway]
base_url = "https://api.payments.example.com"

[database.orders]
type = "postgresql"
host = "db.example.com"
database = "orders"
```

The `type` prefix determines which `ResourceFactory` handles provisioning. The `qualifier` suffix distinguishes multiple instances of the same resource type.

### Deploy-Time Validation

Deploying a blueprint runs a pre-flight check over every slice's generic resource dependencies
(`[type.qualifier]` sections — database, cache, HTTP client, idempotency store, and any other
resource declared via `@ResourceQualifier`) before any node activates a slice. If one or more
declared sections are in none of the layers the slice loader would consult for that slice — the
operator KV-Store overlay, `aether.toml`, and the slice jar's own `META-INF/resources.toml` — the deploy
fails up front with the complete list of missing sections, naming the slice, the resource type, and the
section — not one node at a time, discovered only when that node's `SpiResourceProvider` tries to load
the resource [mechanism: `ConfigSectionPreflightValidator` over `SliceStore.layerSliceComposite`, aggregated
via `Result.allOf`]. A section shipped only in the slice's own jar passes, because the loader resolves it
there (#1067) [verified: `BlueprintPublishOwnershipTest.ConfigPreflight.publish_succeeds_whenDeclaredSectionShipsOnlyInTheSliceJar`].

**Scope and honest limits:**
- Only generic resources are checked. Pub-sub topics (publishers and subscribers) are exempt from
  this pre-flight — see the fallback note below and [Pub-Sub Messaging](#pub-sub-messaging-subscriber).
- The check verifies *presence*, not environmental correctness — a `[database.orders]` section that
  resolves but points at an unreachable host still passes. It checks the **leader's** composite
  configuration view (KV-Store operator overlay layered over the leader's own `aether.toml`) plus each
  slice jar's own `resources.toml`, checked once at deploy time — a section present there but absent
  from a *different* node's local config file is not caught here `[design intent — unverified]`. A
  failing check's message names this exact view so it is not mistaken for a cross-node homogeneity
  guarantee.
- The view is per slice: a section one slice ships in its jar does not satisfy another slice. A slice
  `resources.toml` that does not parse contributes nothing, as at load, where provisioning then answers
  from the node's own configuration alone
  [verified: `ConfigSectionPreflightValidatorTest.SliceJarLayer`].
- `${secrets:...}` placeholders in a slice's `resources.toml` are not resolved by the check. At load, one
  secret that fails to resolve drops that slice's whole file on that node, so a section present only
  there passes this check and still fails at provisioning `[unverified: no test drives that path]`.
- If the node has no configuration provider at all, the check fails **open** — deploy proceeds
  unchanged, since absence of a provider means "not checkable," not "not configured." This is a
  quiet gate by construction, so the skip itself is not: the node logs a warning naming how many
  declared resource sections went unchecked, so a successful deploy's logs distinguish "checked and
  passed" from "not checked"
  [verified: `BlueprintPublishOwnershipTest.ConfigPreflight.publishFromArtifact_logsVisibleSkipWarning_whenNoConfigurationProviderIsWired`].
- A slice whose declared sections are all present deploys unchanged; this check introduces no new
  failure mode for a correctly-configured blueprint.

**One resource type is exempt by design, not by omission.** A slice's publisher-side `TopicConfig`
resource derives its topic name from the manifest (the generated factory already knows the `Topic<T>`
constant it provisions), so a missing `resources.toml` section for it falls back to a topic named
after the section instead of failing — there is nothing to synthesise, since the runtime never
needed the operator to supply that value in the first place. See `SpiResourceProvider.topicNameFallback`
for the mechanism. Every other resource type in this reference has no such fallback: a missing
section is always a hard failure, either at this deploy-time pre-flight or, for pub-sub resources
specifically, at slice activation.

### Health Check (`health`)

A node checks the resources its slices have open every 10 s. Three failed checks in a row make a resource unhealthy, one good
answer makes it healthy again. The key `health` in the resource's own section says what an unhealthy resource does:

```toml
[database.main]
health = "required"
```

| `health` | Effect while the resource is unhealthy |
|---|---|
| absent or `"warn"` | the warning `resource-unhealthy`, closed by `resource-healthy`; `/health/ready` shows the component `resources` as DEGRADED and still answers 200 |
| `"required"` | the same warning, and `/health/ready` of this node answers 503 until the resource is healthy again |
| anything else | the slice fails to load; the error names the key and the value |

**Why `"required"` is not the default.** A database is usually shared, so when it dies it is unhealthy on every node at once.
With `"required"`, one dead shared database takes every node out of the load balancer at the same time, together with the
routes that never use it. Choose it only when a node without this resource can serve nothing useful.

- **What is checked:** the SQL and jOOQ database connectors. Other types report `NOT_CHECKED`, and `"required"` on such a type
  fails the load, because nothing would ever check it.
- **A shared pool** is checked once per node, and it is required if the section of one of its users says so.
- **How it is checked:** over a short connection of its own, not through the pool, so a fully leased pool is not reported as a
  dead database. For the same reason a pool that leaks its connections is not found this way. The JDBC connectors ask the
  driver (`Connection.isValid`) rather than run a query such as `SELECT 1`.
- **What it never changes:** the node's cluster state, membership, placement and `/health/live`. No slice is moved or restarted
  because a resource is unhealthy.

### Secret Handling

String values containing `${secrets:path/to/secret}` are resolved eagerly at load time by
`SecretResolvingConfigurationProvider` [verified: `AetherNode.java` — eager resolution against the
node-composite provider]. This applies to `aether.toml`, the KV-Store overlay, **and a slice's
bundled `resources.toml`** — the slice-intrinsic layer is resolved with the same node-configured
secrets resolver [mechanism: `SliceStore.resolveIntrinsicSecrets` wraps the slice-intrinsic
provider in `ConfigurationProvider.withSecretResolution` using the same resolver `node.toml` uses].

**Failure is all-or-nothing per layer.** If any `${secrets:...}` key in a slice's `resources.toml`
fails to resolve, the **entire slice-intrinsic layer is dropped**, not just the failed key — the
same convention already used for a malformed `resources.toml`. A resource declared *only* in the
slice's `resources.toml` (not overridden by `aether.toml`/KV) then fails as not-configured at
provision time; the node log names the slice, the failed key, and this consequence. Resources whose
config also appears in `aether.toml`/KV are unaffected, since the deployment layer still wins over
the (now-missing) slice-intrinsic layer.

If no secrets resolver is configured on the node at all, a literal `${secrets:...}` placeholder in
`resources.toml` passes through unresolved, as before — put secrets that must always resolve in the
operator-level `aether.toml` if a node may run without a secrets integration configured.

```toml
[database.orders]
username = "app_user"
password = "${secrets:database/orders/password}"
```

### Environment Variable Layering

`EnvironmentConfigSource` imports environment variables with the `AETHER_` prefix at priority 100. Variables are converted from `SCREAMING_SNAKE_CASE` to `dot.notation.lowercase`:

| Environment Variable | Config Key |
|---------------------|------------|
| `AETHER_DATABASE_HOST` | `database.host` |
| `AETHER_SERVER_PORT` | `server.port` |
| `AETHER_HTTP_PAYMENT_GATEWAY_BASE_URL` | `http.payment.gateway.base.url` |

The system does **not** support `${env:...}` syntax. Environment variables are imported automatically via `EnvironmentConfigSource` and merged with other configuration sources by priority.

---

## JWT Signer

**Resource type:** `JwtSigner` (package `org.pragmatica.aether.resource.token`, module `resource-api`; the runtime provider is `resource-jwt`)
**Config prefix:** `jwt` (no keys are read)
**Qualifier:** `@Jwt`
**Factory:** `JwtSignerFactory`

A slice that issues its own tokens declares `@Jwt JwtSigner signer` as a factory parameter. The signer is provisioned from an extension the runtime stamps from the **same `JwtConfig` its own authenticator is built from**, so a token the slice signs verifies on that runtime's HTTP endpoints, and a token signed with any other secret does not. The slice never receives the signing secret: `JwtSigner` has one operation, `sign(JwtClaims)`, which returns the compact JWS or the runtime's security failure; a slice compiles against `resource-api` only (`@Jwt`, `JwtSigner`, `JwtClaims`; `JwtClaims.jwtClaims(...)` refuses bad claims with a `JwtClaimsError`); no method, `toString` or serialization of the signer or the stamped extension yields key material, and the factory reads no configuration section.

### When provisioning refuses

The runtime stamps the extension only when the node's `[app-http]` security mode is `jwt` and its `JwtConfig` carries an HS256 shared secret. In every other case `@Jwt` provisioning fails at slice load with a `SecurityError` whose message names signing (a failure at provision, never a signer that throws on first use):

| Runtime state | Refusal |
|---------------|---------|
| `security_mode` is `api_key` or `none`, or JWT mode without a JWT config | no signing source stamped |
| JWKS mode (`jwks_url` only) | signing needs HS256 mode |
| HS256 mode without a secret | no HS256 shared secret is configured |
| Secret shorter than 32 bytes | secret shorter than the minimum |

### Usage

```java
@Slice
public interface TokenIssuer {
    Promise<Token> issue(IssueRequest request);

    static TokenIssuer tokenIssuer(@Jwt JwtSigner signer) {
        return request -> issueWith(signer, request);
    }
}
```

On Terra, the application declares the runtime provider `resource-jwt` as a dependency (as it does `resource-db-jdbc`) and sets `[jwt] algorithm = "HS256"` with the secret supplied through `TERRA_JWT__SECRET`; see the launcher README.

> The signing secret is not readable as configuration: `jwt.secret` is a runtime-owned key and is absent from the slice's configuration provider (`ctx.config()`, resource factories), together with the other secrets the runtime itself reads (cluster and API keys, cloud credentials, TLS key material). An application that read `jwt.secret` through its configuration facade must use `@Jwt` instead; secrets the application declares itself (its `resources.toml`, its own settings) stay readable.

---

## HTTP Client

**Resource type:** `HttpClient`
**Config prefix:** `http`
**Built-in qualifier:** `@Http`
**Factory:** `HttpClientFactory`

### Configuration

| Field | Type | Default | Description |
|-------|------|---------|-------------|
| `base_url` | `String` (optional) | none | Base URL prepended to all request paths |
| `connect_timeout` | duration | `10s` | TCP connection timeout |
| `request_timeout` | duration | `30s` | Full request timeout |
| `follow_redirects` | `NORMAL` / `ALWAYS` / `NEVER` | `NORMAL` | HTTP redirect policy |
| `default_headers.*` | `Map<String, String>` | empty | Headers added to every request |
| `json.naming` | `CAMEL_CASE` / `SNAKE_CASE` / `KEBAB_CASE` | `CAMEL_CASE` | JSON property naming strategy |
| `json.null_inclusion` | `INCLUDE` / `EXCLUDE` / `NON_EMPTY` | `NON_EMPTY` | Null value inclusion policy |
| `json.fail_on_unknown` | `boolean` | `false` | Fail on unknown JSON properties |

### API

`HttpClient` provides raw HTTP methods that return `Promise<HttpResult<String>>` (or `Promise<HttpResult<byte[]>>` for binary):

| Method | Signature |
|--------|-----------|
| GET | `get(path)`, `get(path, headers)` |
| POST | `post(path, body)`, `post(path, body, headers)` |
| PUT | `put(path, body)`, `put(path, body, headers)` |
| DELETE | `delete(path)`, `delete(path, headers)` |
| PATCH | `patch(path, body)`, `patch(path, body, headers)` |
| GET (binary) | `getBytes(path)`, `getBytes(path, headers)` |

All methods accept an optional `Map<String, String> headers` parameter that is merged with `defaultHeaders` from configuration.

### Error Handling

`HttpClientError` is a sealed interface with four variants:

| Variant | When |
|---------|------|
| `SerializationFailed` | JSON serialization of request body failed |
| `DeserializationFailed` | JSON deserialization of response body failed |
| `RequestFailed` | HTTP response returned non-2xx status code |
| `RequestFailedWithBody` | Non-2xx status with a parseable error body |

### TOML Examples

**Payment gateway:**
```toml
[http.payment-gateway]
base_url = "https://api.payments.example.com/v1"
connect_timeout = "5s"
request_timeout = "15s"
follow_redirects = "NEVER"

[http.payment-gateway.default_headers]
Authorization = "Bearer ${secrets:payment/api-key}"
X-Idempotency-Version = "2024-01"

[http.payment-gateway.json]
naming = "SNAKE_CASE"
null_inclusion = "EXCLUDE"
fail_on_unknown = false
```

**Webhook sender:**
```toml
[http.webhook-sender]
base_url = "https://hooks.example.com"
connect_timeout = "3s"
request_timeout = "10s"

[http.webhook-sender.json]
naming = "CAMEL_CASE"
null_inclusion = "NON_EMPTY"
```

**Inventory service (internal):**
```toml
[http.inventory]
base_url = "http://inventory.internal:8080/api"
request_timeout = "5s"
```

---

## Database Connector

**Resource types:** `SqlConnector`, `JooqConnector`
**Config prefix:** `database`
**Built-in qualifiers:** `@Sql`, `@Jooq`
**Factories:** `AsyncSqlConnectorFactory` (priority 20), `JdbcSqlConnectorFactory`, `JdbcJooqConnectorFactory`

Transport is selected automatically by priority:
1. If `async_url` is present, **postgres-async** transport is used (native Netty, highest priority)
2. Otherwise, **JDBC** transport (default)

The supported set is postgres-async and JDBC, each with plain SQL and jOOQ. R2DBC and JPA are not shipped (#3927). The `r2dbc_url` key was removed with the R2DBC transport: a datasource section that still sets it is refused at load (`RemovedConfigKey`), so delete it and use `async_url` or `jdbc_url`.

### Configuration

| Field | Type | Default | Description |
|-------|------|---------|-------------|
| `name` | `String` | required | Connector name for identification and metrics |
| `type` | `DatabaseType` | required | Database type (see table below) |
| `host` | `String` | required | Database host |
| `port` | `int` | type default | Database port (0 uses type default) |
| `database` | `String` | required | Database name |
| `username` | `String` (optional) | none | Connection username |
| `password` | `String` (optional) | none | Connection password |
| `jdbc_url` | `String` (optional) | none | Override JDBC URL (replaces host/port/database) |
| `async_url` | `String` (optional) | none | Override async URL — selects postgres-async transport (highest priority) |
| `application_name` | `String` (optional) | `aether-<node id>` (else `aether-<datasource name>`) | PostgreSQL `application_name` of every session the postgres-async transport opens, visible in `pg_stat_activity`. Non-blank, at most 63 UTF-8 bytes, no NUL; an invalid value refuses the configuration at load. Characters outside printable ASCII (`0x20`-`0x7E`: control characters, non-ASCII letters, emoji) are sent as `?` (one per code point), because PostgreSQL would otherwise rewrite them to `\xNN` in `pg_stat_activity`; a derived default longer than 63 characters is cut. Honoured by the postgres-async transport only (#2948) |
| `pool_scope` | `"node"` or `"slice"` (optional) | `"node"` | Who shares this datasource's pool (#2973). `"node"`: slices on one node whose datasource section resolves to the same connection settings share one pool per connector type (see "Shared pools" below). `"slice"`: this slice keeps a private pool. Case-insensitive; any other value fails the slice load and never falls back to a default. Belongs in the datasource section, not in `pool_config`; overlays can set it per slice |
| `properties.*` | `Map<String, String>` | empty | Additional driver-specific properties |

**Overrides and precedence (#769):**
- Each URL override (`jdbc_url`, `async_url`) takes precedence over the discrete
  `host`/`port`/`database` fields for the transport it selects — e.g. if `async_url` embeds its
  own port, that port is used even when a discrete `port` is also set.
- When **more than one URL kind is set**, each connector reads host, port, database, credentials and database type
  from **its own** URL: the JDBC connector from `jdbc_url`, the async connector
  from `async_url` (#784). Which transport connects is the best one on the slice's classpath, so a datasource may
  carry, say, a MySQL `jdbc_url` and a PostgreSQL `async_url` and each connector gets its own. A connector whose own
  URL is absent, or cannot supply a value (no port, say), falls through to the other URLs in the transport-selection
  priority above, then to the discrete fields; a single URL kind behaves as before. The provisioning log line shows
  the values of the transport the priority would pick.

### Database Types

| Type | Default Port | JDBC Driver |
|------|-------------|-------------|
| `POSTGRESQL` | 5432 | `org.postgresql.Driver` |
| `MYSQL` | 3306 | `com.mysql.cj.jdbc.Driver` |
| `MARIADB` | 3306 | `org.mariadb.jdbc.Driver` |
| `H2` | 9092 | `org.h2.Driver` |
| `SQLITE` | N/A | `org.sqlite.JDBC` |
| `ORACLE` | 1521 | `oracle.jdbc.OracleDriver` |
| `SQLSERVER` | 1433 | `com.microsoft.sqlserver.jdbc.SQLServerDriver` |
| `DB2` | 50000 | `com.ibm.db2.jcc.DB2Driver` |
| `COCKROACHDB` | 26257 | `org.postgresql.Driver` |

### Schema Migration

The migration engine creates and manages **tables**, not databases. Each datasource database must exist before migration runs.

#### Schema Directory Convention

Migration scripts live in the `schema/` directory of your blueprint artifact. The directory structure determines which datasource config section each script targets:

| Directory | Config Section | Annotation |
|-----------|---------------|------------|
| `schema/V001__create_users.sql` | `[database]` | `@Sql` |
| `schema/analytics/V001__create_events.sql` | `[database.analytics]` | `@ResourceQualifier(config="database.analytics")` |
| `schema/orders/V001__create_orders.sql` | `[database.orders]` | `@ResourceQualifier(config="database.orders")` |

**Single-datasource zero-config:** If your slice uses only `@Sql` (the default database), place migration scripts directly in `schema/`. They map to the `[database]` section in `aether.toml` — the same section that `@Sql` uses. No subdirectory needed.

**Multi-datasource:** Create a subdirectory for each named datasource. The subdirectory name must match the qualifier suffix in `[database.<name>]`.

#### Strict Datasource Resolution

Every schema directory must have a corresponding `[database]` or `[database.<name>]` config section. There is no fallback or derivation — a missing config section causes an explicit failure with a descriptive error message. This prevents silent misconfiguration.

#### One Migrator Per Datasource

Datasource names are **cluster-global**, not per-blueprint: the zero-config layout above names the
datasource `database` for *every* blueprint, and all of them resolve it against the same
`[database]` section on the node. Deploying a second blueprint whose `schema/` directory claims a
datasource another blueprint already migrates is therefore **refused with HTTP 409** — two
blueprints interleaving unrelated version sequences against one physical database is not a
supported configuration. The check runs at deploy time and is not atomic against a simultaneous
competing publish, so it reliably refuses the sequential case; do not rely on it to arbitrate two
publishes racing each other.

- Republishing the *same* blueprint at a newer version is fine; ownership matches on
  `group:artifact` with the version stripped.
- Reading and writing a shared datasource stays legal. Only declaring **migrations** for it is
  exclusive: a blueprint with no `schema/` directory is never in conflict.
- To give a second blueprint its own schema, give it its own named datasource — a
  `schema/<name>/` subdirectory plus the matching `[database.<name>]` section.

`aether schema status` shows the current owner of each datasource in its `OWNING BLUEPRINT`
column. That owner also determines whose slices wait: while a datasource's migration is `PENDING`,
`MIGRATING` or `FAILED`, only the **owning** blueprint's slices are withheld from activation.

#### Migration Script Types

Migration scripts use Flyway-style naming: versioned (`V`), repeatable (`R`), undo (`U`), and baseline (`B`). They are applied automatically when a blueprint is deployed. Schema history is tracked per datasource in the `aether_schema_history` table. A migration refused while it runs adds, changes or removes no migration entry, but the layout of an old history table may already have been changed.

#### Database Fence (PostgreSQL, MySQL/MariaDB)

A migration on PostgreSQL or MySQL/MariaDB runs on **one dedicated database session that holds a database lock for the whole run** (`pg_try_advisory_lock(0x41455448, 1)` per database on PostgreSQL; `GET_LOCK('aether_mig:<hash of the schema>', 0)` on MySQL/MariaDB). The lock lives exactly as long as that session, so a second runner, from this cluster or from any other client running Aether's migrations against the same database, is refused before it reads or writes anything.

- **Another session holds the lock:** the attempt fails with `MigrationFencedInDatabase` naming the holder (PostgreSQL `pid` and `application_name aether-mig:<node>`, MySQL connection `id`). It does not consume a migration attempt: the schema stays `PENDING` and is retried with a backoff of at most 45 s. From the third consecutive fenced attempt on, each one raises the operator warning `schema-migration-fence-held`.
- **Connection poolers: transaction-mode pooling is unsupported.** Point a migrating datasource at the database directly, or at a pooler in session mode. A pooler that shares one server session between clients (PgBouncer `pool_mode = transaction` or `statement`) breaks the "one session holds the lock" premise, and both locks are re-entrant. The runner refuses such a session with `FenceUnavailable`, the schema goes `FAILED` (`aether schema status`), and the leader logs the reason at ERROR (`Schema migration failed (permanent)`, also in the audit log as a failed migration): "this server session already held the fence before taking it: a connection pooler shares server sessions…" when it is handed a session that already holds the lock, or "this session does not hold the fence it took: a connection pooler swapped the session…" when it is moved to another session mid-run. The refusal is a backstop, not support: a pooler that does neither during a run is not detected. A refused runner never releases the lock, so it cannot drop the holder's lock on a shared session.
- **Refused topologies:** Galera (`wsrep_on=ON`) and multi-primary group replication, where `GET_LOCK` is node-local, fail with `FenceUnavailable`.
- **CockroachDB configured as `POSTGRESQL`** has no working advisory lock, so its migrations run **without** the database fence (the cluster's own migration lease still applies). Every such operation logs a warning and raises the operator warning `schema-migration-unfenced`.
- **Bounds (PostgreSQL):** the session sets `statement_timeout` and `lock_timeout` to the migration timeout before the first statement, overriding any role or database default; a zero bound is set explicitly as `0` (unbounded).

#### Local Development

Forge no longer provides an embedded H2 database. For local development, start an external PostgreSQL instance using the `start-postgres.sh` script provided in example projects:

```bash
./start-postgres.sh          # Start PostgreSQL container
./run-forge.sh               # Start Forge (connects to external Postgres)
```

The `start-postgres.sh` script creates the required database automatically. If you add a new named datasource with schema migrations, add a `CREATE DATABASE` statement to your `start-postgres.sh` script.

### Shared pools (#2973)

By default (`pool_scope = "node"`) a node keeps **one pool per node per datasource per connector type**: slices on
the node whose datasource section resolves to the same connection settings share it, whatever the section is called.
- **What "the same settings" means:** the transport's effective endpoint (URL, or host, port and database), user,
  resolved password, the database type, every `pool_config` value, `properties` and the application name the connector sends. An absent
  default and the same default written out (port `5432`, say) count as the same. A datasource `name` does not. Any
  difference gives a separate pool; a rotated or dynamic secret gives each resolution its own pool.
- **Per connector type:** `SqlConnector`, `PgSqlConnector` and jOOQ over one datasource are separate pools.
- **Isolation:** pooled connections are shared across slices. A slice that changes session state (`SET`, temporary
  tables, session advisory locks outside `pinned`) must restore it, or use `pool_scope = "slice"`. One slice's long
  transactions or leaked connections can starve the others on that datasource.
- **Handles:** each slice receives its own handle on the shared pool. Its `stop()`/`close()` releases only that slice's
  handle, and later async calls on it fail with `HandleReleased`; the pool closes when the last slice using it releases it
  (or the slice unloads). A provisioned connector is a handle, so casting it to a concrete connector class fails. The
  jOOQ handle's `dsl()` is a synchronous accessor: it is not guarded and keeps returning the pool's `DSLContext` (for
  JDBC, bound to the shared `DataSource`), so do not use a `DSLContext` you kept after `stop()`.
- **Bundled connectors:** a slice that bundles its own DB connector module or driver keeps a private pool. Drivers for
  shared pools come from the node classpath.
- **Attribution:** pool sessions and `pg_stat_activity` attribute connections to the node and datasource
  (`application_name` defaults per node), not to a slice.
- **Verifying it:** the node log reports `opened shared pool <section>@<host>:<port>/<db> (<user>) for <slice>`,
  `<slice> joined shared pool … (holders=n)`, `<slice> left shared pool (holders=n)` and `closed shared pool …`.
- **Server limit check:** after each pool opens (shared or per slice), the node compares its pools' demand on that
  PostgreSQL server with what the server allows (`max_connections` minus the reserved connections). If the sum of
  warm-ups or of `max_connections` exceeds it, or the server refuses the check with SQLSTATE `53300`, the node logs a
  WARN and raises the operator warning `datasource-demand-exceeds-server-limit` or
  `datasource-server-refused-connection` (subject `<addr>:<port>`). It never refuses a pool. Only this node's pools
  are counted; the server's limit is shared with every other node and client. Each warning has an INFO recovery for the
  same subject: `datasource-demand-within-server-limit` once a later probe answer or a pool close finds the sums back
  within the limit, and `datasource-server-accepting-connections` once a later probe of that server is answered
  [verified: `PoolDemandGuardTest`]. Recovery action: size
  `max_connections` per node per datasource for the node's peak concurrent work, keep pools shared, or raise the
  server limit (compare against a connection pooler's limits if one sits in front).

### Connection Pool Configuration

Nested under `pool_config` in the database section. With shared pools (the default) these values size **the node's
pool for that datasource**, not one slice's: 19 slices at `max_connections = 32` share one pool of up to 32
connections on each node.

| Field | Type | Default | Description |
|-------|------|---------|-------------|
| `min_connections` | `int` | `4` | Sessions the postgres-async transport opens at provisioning, so the first requests do not pay connection setup (#2948). Best effort: a database that is unreachable at provisioning, or slower than `connection_timeout`, leaves the pool to open sessions on demand and provisioning still succeeds. Must satisfy `0 <= min_connections <= max_connections` (and `max_connections >= 1`); otherwise the configuration is refused at load, so a `max_connections` below the default `min_connections` of `4` needs an explicit `min_connections` |
| `max_connections` | `int` | `20` | Maximum connections allowed |
| `connection_timeout` | duration | `30s` | Maximum wait time for a connection |
| `idle_timeout` | duration | `10m` | Maximum idle time before closing |
| `max_lifetime` | duration | `30m` | Maximum lifetime of a connection |
| `validation_query` | `String` (optional) | none | SQL query to validate connections |
| `leak_detection_timeout` | duration | `0` (disabled) | Time after which leak warnings are logged |
| `io_threads` | `int` | `0` (auto) | Netty IO threads for async transport. `0` = `max(availableProcessors, 8)` |

### SqlConnector API

| Method | Return Type | Description |
|--------|-------------|-------------|
| `queryOne(sql, mapper, params...)` | `Promise<T>` | Single result (fails if 0 or >1 rows) |
| `queryOptional(sql, mapper, params...)` | `Promise<Option<T>>` | Optional result |
| `queryList(sql, mapper, params...)` | `Promise<List<T>>` | All matching rows |
| `update(sql, params...)` | `Promise<Integer>` | Affected row count |
| `batch(sql, paramsList)` | `Promise<int[]>` | Batch update counts |
| `transactional(callback)` | `Promise<T>` | Auto-commit/rollback |

### Documents on Postgres (`json` / `jsonb`)

PostgreSQL is the document store for slices: keep a document in a `jsonb` column and map it to a record.

- **`@PgSql` interfaces:** where the schema knows the column is json/jsonb (CRUD tables, `@Query` params paired with
  the column on the SQL syntax tree: `INSERT` values, `SET` items, comparisons; record expansions), a record, enum, `List` or `Map` is
  mapped as a document without an annotation. Elsewhere (`@Query` results, `@>` operands, function arguments,
  expressions) mark it `@Jsonb`. The generated factory encodes and decodes the document with a generated codec.
  Binding a `String` to a column the schema knows is json/jsonb is a compile error, and so is an unpaired `String` in
  an `INSERT`, `UPDATE` or `DELETE` that references a table with json/jsonb columns; casts to json/jsonb in the SQL stay
  allowed, and a cast to any other type on a json/jsonb column is a compile error. See
  [JSON Documents](persistence-guide.md#json-documents-json--jsonb). `@Jsonb` on a record or enum also generates a
  jOOQ converter for `db-jooq-async` forced types ([jOOQ](persistence-guide.md#jooq)).
- **Hand-written queries on the async transport (`async_url`):** bind a document as `JsonText`
  (`org.pragmatica.aether.resource.db.JsonText`) and read it with `row.getObject(column, JsonText.class)`. `JsonText`
  is sent as text with no declared type, so it fits `json` and `jsonb` columns and `jsonb` operators such as `@>`. A
  `String` parameter is declared `varchar`: `jsonb` refuses it on a freshly prepared statement, but accepts it when the
  connection reuses a statement already prepared for the same SQL with an untyped parameter. Do not rely on either
  outcome.
- **Nullable columns:** `row.getOptional(column, type)` reads SQL `NULL` as `Option.none()`. The async transport and the
  slice test kit's fake connector implement it. Other row accessors refuse it rather than guess.
- **Index for containment:** `CREATE INDEX ... USING gin (column jsonb_path_ops)` serves `@>` queries.
- jOOQ (`JooqConnector`) has no document mapping yet.

### JooqConnector API

| Method | Return Type | Description |
|--------|-------------|-------------|
| `dsl()` | `DSLContext` | jOOQ context for type-safe query building |
| `fetchOne(query)` | `Promise<R>` | Single record (fails if 0 or >1) |
| `fetchOptional(query)` | `Promise<Option<R>>` | Optional record |
| `fetch(query)` | `Promise<List<R>>` | All records |
| `execute(query)` | `Promise<Integer>` | Affected row count |
| `transactional(callback)` | `Promise<T>` | Auto-commit/rollback |

### Error Handling

`DatabaseConnectorError` is a sealed interface with these variants:

| Variant | When |
|---------|------|
| `ConnectionFailed` | Connection to database failed |
| `QueryFailed` | Query execution failed |
| `ConstraintViolation` | Unique, foreign key, or other constraint violated |
| `TimedOut` | Operation exceeded timeout |
| `TransactionRolledBack` | Deadlock, serialization failure, etc. |
| `TransactionNotActive` | Transaction required but not active |
| `ResultNotFound` | Query returned 0 rows when 1 expected |
| `MultipleResults` | Query returned >1 rows when 1 expected |
| `ConfigurationError` | Invalid configuration |
| `PoolExhausted` | No connections available |
| `DatabaseFailure` | Catch-all for unexpected errors |

A failure keeps what the database reported:

- `sqlState()` returns the server's SQLSTATE (`Option<String>`) on `ConstraintViolation`, `QueryFailed`, `ConnectionFailed` and `TransactionRolledBack`.
- Whether a retry may help is the type, never the message: `ConnectionFailed`, `TimedOut`, `TransactionRolledBack` and `PoolExhausted` are `Cause.Transient`, so `retry_on = "TRANSIENT"` retries them and leaves a `ConstraintViolation` alone. The SQLSTATE mapping: class `23` is a `ConstraintViolation`; class `40` a `TransactionRolledBack`; `08001/08003/08004/08006`, `57P01-57P03` and class `53` a `ConnectionFailed`; `08007` (transaction resolution unknown), `08P01` and `57014` (cancelled) are never retried.
- A cause that is already typed reaches the caller unchanged: a `RowDecodeError.RowDecode` from a generated row mapper, a `ResultNotFound`, or a failure your transaction callback returns. No connector reduces a cause to its message.
- `DatabaseFailure` carries the original `Throwable` of a failure no variant describes; it is never built from a message.

Each connector family keeps its own error types (no second mapping into `DatabaseConnectorError`), but whether a SQLSTATE is worth a retry is one decision, `org.pragmatica.lang.utils.SqlStates`, called by `DatabaseConnectorError.fromSqlState` (JDBC, jOOQ), whatever type a connector returns. postgres-async (`async_url`) surfaces its driver's `SqlError` (`SqlError.ServerError` with `response().code()` as the SQLSTATE; its transience comes from the same `SqlStates`); R2DBC surfaces `R2dbcError`.

| Connector | Driver failures a slice sees | Row-decode failure | No row for `queryOne` |
|-----------|------------------------------|--------------------|-----------------------|
| postgres-async (`async_url`) | `SqlError` | `RowDecodeError` | `DatabaseConnectorError.ResultNotFound` |
| JDBC (`jdbc_url`) | `DatabaseConnectorError` | `RowDecodeError` | `DatabaseConnectorError.ResultNotFound` |
| jOOQ over JDBC | `DatabaseConnectorError` | a failure your transaction callback returns is passed through | `DatabaseConnectorError.ResultNotFound` |
| jOOQ over postgres-async | **cannot run a query today (#2431)**; the error mapping is verified only at the `toConnectorError` level, not through `fetchOne`/`fetch`/`execute` | a failure your transaction callback returns is passed through | not reachable until #2431 is fixed |

### TOML Examples

**Primary database (postgres-async — recommended for PostgreSQL):**
```toml
[database.primary]
name = "primary"
type = "POSTGRESQL"
host = "db.example.com"
port = 5432
database = "myapp"
username = "app_user"
password = "${secrets:database/primary/password}"
async_url = "postgresql://db.example.com:5432/myapp"

[database.primary.pool_config]
min_connections = 5
max_connections = 20
connection_timeout = "10s"
idle_timeout = "5m"
max_lifetime = "30m"
leak_detection_timeout = "30s"
io_threads = 0
```

**Primary database (JDBC):**
```toml
[database.primary]
name = "primary"
type = "POSTGRESQL"
host = "db.example.com"
port = 5432
database = "myapp"
username = "app_user"
password = "${secrets:database/primary/password}"

[database.primary.pool_config]
min_connections = 5
max_connections = 20
connection_timeout = "10s"
idle_timeout = "5m"
max_lifetime = "30m"
leak_detection_timeout = "30s"
io_threads = 0
```

**Analytics database (postgres-async):**
```toml
[database.analytics]
name = "analytics"
type = "postgresql"
async_url = "postgresql://analytics.internal:5432/metrics"
username = "analytics_reader"
password = "${secrets:database/analytics/password}"

[database.analytics.pool_config]
min_connections = 2
max_connections = 5
```

**A private pool for one slice (`pool_scope`, #2973):** by default the slices on a node share one pool per
datasource; a slice that changes session state, or must not be starved by the others, keeps its own. `pool_scope`
sits in the datasource section itself, never under `pool_config`. The spellings `pool-scope`, `poolScope` and `pool_config.pool_scope` fail the slice load with an error that names `pool_scope` (file-backed config layers only; environment and system-property layers are not checked, and other unknown keys in a datasource section are ignored) [verified: `PoolScopeRefusalTest`]:
```toml
[database.reporting]
name = "reporting"
async_url = "postgresql://db.example.com:5432/reports"
username = "report_user"
password = "${secrets:database/reporting/password}"
pool_scope = "slice"

[database.reporting.pool_config]
max_connections = 4
```

**H2 in-memory (testing):**
```toml
[database.test]
name = "test"
type = "h2"
host = "localhost"
database = "mem:testdb"
```

**Using JDBC URL override:**
```toml
[database.legacy]
name = "legacy"
jdbc_url = "jdbc:oracle:thin:@//oracle.corp:1521/LEGACY"
username = "legacy_user"
password = "${secrets:database/legacy/password}"
```

---

## Notification Sender

**Resource type:** `NotificationSender`
**Config prefix:** `notification`
**Built-in qualifier:** `@Notify`
**Factory:** `NotificationSenderFactory`

### Configuration

Two backends are supported: `smtp` (direct SMTP) and `http` (vendor API).

| Field | Type | Default | Description |
|-------|------|---------|-------------|
| `backend` | `String` | required | Backend type: `"smtp"` or `"http"` |

#### SMTP Backend

`smtpConfig` is declared `Option<SmtpConfig>` — the binder derives its section from the
component name (camelCase → snake_case), so it reads `[notification.smtp_config]`, not
`[notification.smtp]` (#671).

Nested under `[notification.smtp_config]`. Only `host` is required; the other four settings have
per-field defaults (the binder reads `SmtpConfig.DEFAULT_<COMPONENT>` constants by name; there is no
whole-record default, because that would also supply a host):

| Field | Type | Default | Description |
|-------|------|---------|-------------|
| `host` | `String` | required | SMTP server hostname |
| `port` | `int` | `587` | SMTP server port |
| `tls_mode` | `SmtpTlsMode` | `STARTTLS` | TLS mode: `NONE`, `STARTTLS`, `IMPLICIT` |
| `auth.username` | `String` (optional, nested) | none | AUTH PLAIN username — under `[notification.smtp_config.auth]` |
| `auth.password` | `String` (optional, nested) | none | AUTH PLAIN password — under `[notification.smtp_config.auth]` |
| `connect_timeout` | duration | `10s` | TCP connection timeout |
| `command_timeout` | duration | `30s` | SMTP command timeout |

Omitting `host` from a present `[notification.smtp_config]` fails with
`Required config field 'notification.smtp_config.host' is missing (SmtpConfig.host has no default)`
(#822); it used to report `Config section not found: NotificationConfig.smtpConfig`, which told an
operator who had written the section that it did not exist. The same applies to any required field of any
nested record, `Option`-wrapped or not.

#### HTTP Vendor Backend

`httpConfig` is declared `Option<HttpEmailConfig>`, so for the same reason it reads
`[notification.http_config]`, not `[notification.http]` (#671).

Nested under `[notification.http_config]`:

| Field | Type | Default | Description |
|-------|------|---------|-------------|
| `provider_hint` | `String` | required | Vendor: `"sendgrid"`, `"mailgun"`, `"postmark"`, `"resend"` |
| `api_key` | `String` | required | Vendor API key |
| `endpoint` | `String` (optional) | vendor default | Override API endpoint URL |
| `from_address` | `String` (optional) | none | Default sender address |

#### Retry Configuration

`retryConfig` is declared `Option<RetryConfig>`, so it reads `[notification.retry_config]`,
not `[notification.retry]` (#671). The delay fields bind as `TimeSpan` (duration-string
values like `"500ms"` or `"2s"`, or a bare number of seconds), not a raw millisecond `long`.

Nested under `[notification.retry_config]`:

| Field | Type | Default | Description |
|-------|------|---------|-------------|
| `max_attempts` | `int` | `3` | Maximum delivery attempts |
| `initial_delay` | duration | `1s` | Initial retry delay |
| `max_delay` | duration | `30s` | Maximum retry delay |
| `backoff_multiplier` | `double` | `2.0` | Exponential backoff multiplier |

The schedule applies to **transient** failures only. A failure the backend has classified as
permanent — SMTP: any **5yz reply on any command** (the greeting, EHLO, STARTTLS, AUTH, MAIL
FROM, RCPT TO, DATA — every refusal record carries the reply code and RFC 5321 §4.2.1 decides),
a 3yz where a completion was expected (a challenge this client cannot answer), or a local TLS
setup failure (`TlsSetupFailed` — in a TLS mode the send fails BEFORE any connection is opened;
the client never falls back to cleartext); HTTP: `AuthError` (401/403), `VendorNotFound`, or a
`RequestFailed` with any 4xx status other than 408 and 429 — is not retried: the same request
would get the same answer, and `DeliveryFailed` is returned after the first attempt (#271).
SMTP **4yz replies on any command** (`454 Temporary authentication failure`, `454 TLS not
available due to temporary reason`, `421` at the greeting or EHLO, `451` at MAIL FROM),
connection failures and timeouts, and HTTP 5xx/408/429 take the full schedule. `DeliveryFailed`
carries the backend's last cause and its classification (`isTerminal()`/`isTransient()`), so a
`[retry.<name>]` interceptor on the calling method sees the difference.

### API

`NotificationSender` provides a single method:

| Method | Signature | Description |
|--------|-----------|-------------|
| `send` | `Promise<NotificationResult> send(Notification notification)` | Send a notification |

`Notification` is a sealed interface. Phase 1 supports `Notification.Email`:

```java
var notification = Notification.Email.email(
    "noreply@example.com",
    List.of("user@example.com"),
    "Order Confirmed",
    NotificationBody.Text.text("Your order #1234 has been confirmed.")
).withCc(List.of("admin@example.com"))
 .withReplyTo("support@example.com");

sender.send(notification)
      .onSuccess(result -> log.info("Sent via {}: {}", result.backend(), result.messageId()));
```

`NotificationBody` is a sealed interface with two variants:

| Variant | Factory | Description |
|---------|---------|-------------|
| `Text` | `NotificationBody.Text.text(content)` | Plain text body |
| `Html` | `NotificationBody.Html.html(content)` or `html(content, fallback)` | HTML body with optional text fallback |

### Error Handling

`NotificationError` is a sealed interface with three variants:

| Variant | When |
|---------|------|
| `BackendNotConfigured` | Unknown backend or missing backend-specific configuration |
| `UnsupportedChannel` | Notification type not supported by this backend |
| `DeliveryFailed` | Retry attempts exhausted, or a permanent failure on the first attempt (see Retry Configuration) |

### TOML Examples

**SMTP (direct):**
```toml
[notification]
backend = "smtp"

[notification.smtp_config]
host = "smtp.example.com"
port = 587
tls_mode = "STARTTLS"
connect_timeout = "10s"
command_timeout = "30s"

[notification.smtp_config.auth]
username = "noreply@example.com"
password = "${secrets:smtp/password}"

[notification.retry_config]
max_attempts = 3
```

**SendGrid (HTTP vendor):**
```toml
[notification]
backend = "http"

[notification.http_config]
provider_hint = "sendgrid"
api_key = "${secrets:sendgrid/api-key}"
from_address = "noreply@example.com"

[notification.retry_config]
max_attempts = 5
initial_delay = "2s"
```

**Mailgun (HTTP vendor):**
```toml
[notification]
backend = "http"

[notification.http_config]
provider_hint = "mailgun"
api_key = "${secrets:mailgun/api-key}"
```

### Slice Usage

```java
import org.pragmatica.aether.resource.notification.Notify;
import org.pragmatica.aether.resource.notification.NotificationSender;

@Slice
public interface AlertService {

    record AlertRequest(String recipient, String subject, String message) {}

    Promise<Unit> sendAlert(AlertRequest request);

    static AlertService alertService(@Notify NotificationSender sender) {
        record alertService(NotificationSender sender) implements AlertService {
            @Override
            public Promise<Unit> sendAlert(AlertRequest request) {
                var notification = Notification.Email.email(
                    "alerts@example.com",
                    List.of(request.recipient()),
                    request.subject(),
                    NotificationBody.Text.text(request.message())
                );
                return sender.send(notification).map(_ -> Unit.unit());
            }
        }
        return new alertService(sender);
    }
}
```

### Custom Qualifiers

For multiple notification backends:

```java
@ResourceQualifier(type = NotificationSender.class, config = "notification.transactional")
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.PARAMETER)
@interface TransactionalEmail {}

@ResourceQualifier(type = NotificationSender.class, config = "notification.marketing")
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.PARAMETER)
@interface MarketingEmail {}
```

### Supported HTTP Vendors

| Vendor | ID | Auth | Format |
|--------|----|------|--------|
| SendGrid | `sendgrid` | Bearer token | JSON (`personalizations` array) |
| Mailgun | `mailgun` | Basic auth (`api:<key>`) | Form-encoded |
| Postmark | `postmark` | `X-Postmark-Server-Token` header | JSON |
| Resend | `resend` | Bearer token | JSON |

Custom vendors can be added via `VendorMapping` SPI (ServiceLoader in `integrations/email-http`).

---

## Cache Interceptor

**Resource type:** `CacheMethodInterceptor`
**Config prefix:** interceptor-specific (applied via aspect configuration)
**Factory:** `CacheInterceptorFactory`

### Configuration

| Field | Type | Default | Description |
|-------|------|---------|-------------|
| `cache_name` | `String` | `"default"` | Logical cache name (shared name = shared cache instance). Sections sharing a name must agree on `mode`, `ttl_seconds` and `max_entries` (`strategy` itself may differ); a section that disagrees with an earlier one is refused at provisioning, naming the setting and both values. The key and cached value types are compared only between sections whose slice factory supplied type tokens (`[key, response]`), and the value type only between sections whose strategy stores the result (not `WRITE_AROUND`); the type each name is held to is the first such typed section's, whatever was provisioned before it. A section without type tokens (for example a single-`@Key`-parameter method such as the banking `getBalance`) is not checked on type (#697) |
| `strategy` | `CacheStrategy` | `CACHE_ASIDE` | Caching strategy (see table below) |
| `ttl_seconds` | `int` | `300` | Time-to-live for cached entries, in the local store and in the DHT. A `DISTRIBUTED` entry (and `TIERED`'s L2) carries the writing node's wall-clock expiry and a read past it is a miss, so clock skew between nodes moves the expiry by that much |
| `max_entries` | `int` | `10000` | Maximum number of entries in the local store — a hard cap with least-recently-used eviction (#279); `DISTRIBUTED` storage is bounded by the DHT, not by this field |
| `mode` | `CacheMode` | `LOCAL` | Cache storage mode |
| `backend` | `String` | follows `mode` | The store behind the mode: `memory` or `dht` (see Cache Backends). Absent, `LOCAL` uses `memory` and `DISTRIBUTED`/`TIERED` use `dht`, so a section without the key behaves as before. `[guess: key name and values, #3658]` |

### Cache Strategies

| Strategy | On Hit | On Miss/Write |
|----------|--------|---------------|
| `CACHE_ASIDE` | Return cached | Call method, cache result |
| `READ_THROUGH` | Return cached | Call method, cache result |
| `WRITE_THROUGH` | N/A | Call method, cache result in chain |
| `WRITE_BACK` | N/A | Call method, cache result as side-effect |
| `WRITE_AROUND` | N/A | Call method, invalidate cached entry |

### Cache Modes

| Mode | Storage | Description |
|------|---------|-------------|
| `LOCAL` | In-memory on local node | Fastest, no network overhead |
| `DISTRIBUTED` | DHT across the cluster | Shared cache, survives node loss. A backend failure reads as a miss and the method runs — the cache is fail-open, so a DHT outage slows the slice rather than failing it (#279) |
| `TIERED` | Local L1 + distributed L2 | Best of both: fast local reads, falls back to the distributed L2 on a local miss [gap: no cross-node invalidation yet, so a write on one node can leave a stale L1 entry on another — tracked in #279; don't rely on cross-node consistency] |

### A backend that does not answer

A cache call waits at most 5 seconds for each backend call. An unanswered `get` reads as a miss and the method runs; an
unanswered `put` or `remove` is given up and the method's result is returned. The limit is fixed (there is no setting).
It applies per backend call, so with a backend that answers nothing `CACHE_ASIDE` and `READ_THROUGH` can add up to
15 seconds (`get`, `put`, then the `remove` that follows a failed put), `WRITE_THROUGH` up to 10, `WRITE_AROUND` up to 5,
and `WRITE_BACK`, which does not wait, adds none. Each cache interceptor logs a `WARN` naming the cache and the
operation at most once per 30 seconds; every case is logged at `DEBUG`.

Giving up does not cancel the backend's work. A write that was given up can still be applied later, after a newer
invalidation, and bring back a stale value. For a `put` the interceptor removes the key again once the backend reports
that write finished. Stale reads remain possible between the late write and that removal; until the entry expires, if
the backend never reports or reports before the write is applied; and in `TIERED` mode, where a late answer to a
given-up `get` still copies the shared value into the local tier. Operator action: none clears a single key; wait out
`ttl_seconds`.

A given-up `remove` succeeds, and the old value stays served until the backend applies it, or until expiry if it never
does. This covers a `WRITE_AROUND` invalidation and the `remove` after a failed or given-up `put`. In `TIERED` mode the
local tier is cleared and the shared one is not: a read before the shared `remove` applies copies the old value back, and
that copy is served until it expires (`ttl_seconds` from the copy), even after the shared entry is gone. The removal
after a late `put` is one attempt: if it fails or is not answered, the stale value stays until expiry.

These limits cover the cache interceptor only. The idempotency interceptor waits for its store as long as the store takes.

### Cache Backends

The cache and the idempotency store (`[idempotency.*]` sections take the same `mode` and `backend` keys) obtain
their store through one selection seam (`CacheBackends`, #3658). `mode` is the topology; `backend` is the store.

| Backend | Fits mode | Aether | Terra | What it promises |
|---------|-----------|--------|-------|------------------|
| `memory` | `LOCAL` (and the L1 of every `TIERED`) | yes | yes | Per instance: each node, or each Terra process, holds its own entries; nothing is shared and everything is lost on restart `[mechanism: InMemoryCache is a per-factory heap map]` |
| `dht` | `DISTRIBUTED`, `TIERED` (as L2) | yes | **no** | As the `DISTRIBUTED` row above for a cache. An idempotency store writes the replicated DHT at the committed `[replication]` factors, not the cache namespace (#1777) |

Refusals are typed, terminal, and raised when the resource is provisioned (slice start); the provisioning
wrapper adds the section, and each cause text names: for an unknown `backend` (`UnknownBackend`) the backend and the store;
for a `backend` that does not fit `mode` (`ModeConflict`: `LOCAL` with `dht`, `DISTRIBUTED`/`TIERED` with `memory`)
the store, the mode and the backend; for `dht` on Terra, which has no cluster (`BackendUnavailable`, whether `dht`
is named or implied by `DISTRIBUTED`/`TIERED`) the backend, the store and the runtime. Only `BackendUnavailable`
names the runtime. The Terra refusal
at a real application start is `[verified: terra/examples/src/test/java/org/pragmatica/terra/example/TerraExamplesTest.java]`;
the unknown and conflict refusals are `[mechanism: CacheBackends selects before any backend is built; both factories call only it]`.
Recovery: set `mode = "LOCAL"` (and `backend = "memory"` or no `backend`) for that section on Terra, or fix the
named key. `terra:assemble --check` does not yet report these; the refusal is at slice start.

### TOML Example

```toml
[cache.product-catalog]
cache_name = "products"
strategy = "CACHE_ASIDE"
ttl_seconds = 600
max_entries = 50000
mode = "TIERED"
```

---

## Aspects (Interceptors)

Aspects are cross-cutting concerns applied to slice method invocations via configuration. Each aspect is a `ResourceFactory` that provisions a method interceptor.

> **Limitation on pub-sub handlers:** an interceptor wraps a handler as `Fn1<Promise<Unit>, T>`,
> typed on the event alone. A subscriber that takes a
> [`MessageContext`](#delivery-context-durable-topics-only-386) therefore cannot also carry
> interceptors — the chain has nowhere to put the context. Declaring both is a compile error rather
> than a silent loss of the context.

### Retry

**Resource type:** `RetryMethodInterceptor`
**Factory:** `RetryInterceptorFactory`

| Field | Type | Default | Description |
|-------|------|---------|-------------|
| `max_attempts` | `int` | required | Maximum attempts at the method, the first one included (must be positive; `1` means no retry — and a transient failure under a budget of 1 still logs the loop's one "giving up" WARN per call, since the budget was spent) |
| `backoff_strategy` | `BackoffStrategy` | exponential (3 attempts) | Backoff strategy between retries |
| `retry_on` | `RetryOn` | `TRANSIENT` | Which failures are retried. `TRANSIENT`: only a cause that implements `Cause.Transient` (promise timeouts, refused connections, exhausted pools — what infrastructure failures classify as; an HTTP-client request timeout or a mid-request reset is deliberately NOT classified, because the server may already have executed the call); an unclassified cause, which is what every business verdict is, is returned after the first attempt, so a non-idempotent method is never re-driven on its own verdict (#280). `NON_TERMINAL`: retry anything that is not `Cause.Terminal` — the behaviour before #280; opt in for a method whose failures are all infrastructural but not yet classified |

`backoff_strategy` is a **discriminated sub-section**: `[retry.<name>.backoff_strategy]` with a
`type` key selecting the shape. A **wholly absent** `[retry.<name>]` section fails loud
(`ConfigError.sectionNotFound`) — the binder's `hasSection` gate runs before any per-field default
and never consults `RetryConfig.DEFAULT`. A **present** section that omits `backoff_strategy`
entirely instead falls back component-wise to `RetryConfig.DEFAULT.backoffStrategy()` (3 attempts,
exponential) — the per-field fallback that `CircuitBreakerConfig`/`RetryConfig`'s public `DEFAULT`
exists to serve. These are opposite outcomes for what looks like the same "nothing configured"
intent; don't conflate them
[verified: `RetryConfigTomlBindingTest#config_whollyAbsentSection_failsLoud_doesNotFallBackToDefault`,
`RetryConfigTomlBindingTest#config_presentSectionOmittingBackoffStrategy_fallsBackToRetryConfigDefault`, #278].

| `type` | Required fields | Optional fields (default) |
|--------|-----------------|----------------------------|
| `fixed` | `interval` (duration) | — |
| `exponential` | — | `initial_delay` (`100ms`), `max_delay` (`10s`), `factor` (`2.0`), `with_jitter` (`false`) |
| `linear` | `initial_delay`, `increment`, `max_delay` (all durations) | — |

```toml
[retry.payment-calls]
max_attempts = 3
retry_on = "TRANSIENT"

[retry.payment-calls.backoff_strategy]
type = "exponential"
initial_delay = "200ms"
max_delay = "5s"
factor = 2.0
```

### Circuit Breaker

**Resource type:** `CircuitBreakerMethodInterceptor`
**Factory:** `CircuitBreakerInterceptorFactory`

| Field | Type | Default | Description |
|-------|------|---------|-------------|
| `failure_threshold` | `int` | `5` | Failures before opening the circuit |
| `reset_timeout` | duration | `30s` | Time in open state before half-open transition |
| `test_attempts` | `int` | `3` | Successful calls in half-open needed to close |

```toml
[circuit-breaker.external-api]
failure_threshold = 10
reset_timeout = "60s"
test_attempts = 5
```

**Scope.** The breaker is **per node and per provision**: each node hosting the slice keeps its own failure count and
state, and nodes open and close independently. `failure_threshold` is therefore a per-node threshold: a cluster of N
nodes hosting the slice trips after up to `failure_threshold x N` failures cluster-wide.

**Metrics** (#280 R27). Registered when the node has a metrics registry (`management_port > 0`) and the slice is
attributed; otherwise the breaker runs unmetered and provisioning still succeeds. Tags: `slice`, `section`. Nothing is
tagged per method, because one breaker serves every method that names the section; two sections of one slice have
separate series. The meters are removed when the slice unloads; a new instance of the same slice and section provisioned before the old one is closed takes over the series, and the old close leaves them alone.

| Meter | Type | Tags | Meaning |
|-------|------|------|---------|
| `aether.interceptor.circuit_breaker.state` | gauge | `slice`, `section` | `0` closed, `1` open, `2` half-open (a fixed mapping, independent of the order of the core enum); read live from the breaker |
| `aether.interceptor.circuit_breaker.transitions` | counter | `slice`, `section`, `from`, `to` | Every state change, counted by the breaker's own listener when it makes the change (the open to half-open change after the reset timeout included): none missed, merged or invented |
| `aether.interceptor.circuit_breaker.rejected` | counter | `slice`, `section` | Calls refused while open; the method did not run |

[verified: `CircuitBreakerMetersTest`, #280]

### Rate Limit

**Resource type:** `RateLimitMethodInterceptor`
**Factory:** `RateLimitInterceptorFactory`

| Field | Type | Default | Description |
|-------|------|---------|-------------|
| `max_requests` | `int` | required | Maximum requests allowed in the window |
| `window` | duration | required | Time window for rate limiting |
| `burst` | `int` | required | Additional burst capacity above base rate |

`RateLimitConfig` declares no `DEFAULT` static field either, so all three keys above are mandatory —
omitting one fails config binding rather than falling back to a built-in value.

```toml
[rate-limit.api-calls]
max_requests = 200
window = "1m"
burst = 50
```

**Scope.** The limiter is **per node and per provision**: each node hosting the slice keeps its own token bucket. A
cluster of N nodes hosting the slice admits up to `max_requests x N` calls per window cluster-wide (`burst x N` of burst
capacity). The distributed limiter is #144.

**Metrics** (#280 R27). Registered when the node has a metrics registry (`management_port > 0`) and the slice is
attributed; otherwise the limiter runs unmetered and provisioning still succeeds. Tags: `slice`, `section` (nothing per
method: one bucket serves every method naming the section). The meters are removed when the slice unloads; a new instance of the same slice and section provisioned before the old one is closed takes over the series, and the old close leaves them alone.

| Meter | Type | Tags | Meaning |
|-------|------|------|---------|
| `aether.interceptor.rate_limit.admitted` | counter | `slice`, `section` | Calls the limiter let through |
| `aether.interceptor.rate_limit.rejected` | counter | `slice`, `section` | Calls the limiter refused; the method did not run |

[verified: `RateLimitMetersTest`, #280]

### Rate Guard (author-invoked SPI)

**SPI type:** `RateGuard` (published in `slice-api`)
**Error:** `RateGuardError` (`slice-api`)
**Factory:** `RateGuardFactory` → `DefaultRateGuard`
**Config:** `RateGuardConfig`

`RateGuard` is a **second, distinct** rate limiter — do not conflate it with `[rate-limit.*]` above. Where `[rate-limit.*]` is a **declarative whole-method interceptor**, `RateGuard` is an **imperative SPI** the author calls to wrap one specific operation:

```java
public interface RateGuard {
    <T> Promise<T> guard(Supplier<Promise<T>> operation);
}
```

`guard(...)` runs the operation when a token is available, otherwise short-circuits with a typed `RateGuardError.LimitExceeded` carrying retry metadata — `retryAfterMs`, `limit`, `remaining`, `resetAtEpochMs`, plus `retryAfterSeconds()` / `resetAtEpochSeconds()` — so the caller can surface a precise `Retry-After`.

**Mechanism:** a local, in-process **token bucket** (`DefaultRateGuard` over Pragmatica Core's `RateLimiter`), scoped per resource instance / per JVM. The config `type` field (`"local"`, the only value today) is the seam for the DHT-backed **distributed** RateGuard tracked by #144 — this SPI is the local half of that story.

| Field | Type | Default | Description |
|-------|------|---------|-------------|
| `requestsPerSecond` | `int` | `100` | Sustained rate; must be positive. Fixed 1-second window |
| `burst` | `int` | `20` | Extra capacity above the base rate; must be non-negative |
| `type` | `String` | `"local"` | Limiter implementation; only `"local"` (in-process) ships today |

Provisioned by `RateGuardFactory` (`ResourceFactory<RateGuard, RateGuardConfig>`) like any other resource. The slice processor classifies a `RateGuard`-qualified method as reactive category **`rate-guard`** and keeps it **route-coverage-relevant** (a rate guard is an interceptor on an HTTP route, not a transport — `SliceProcessor`), so a rate-guarded HTTP method still needs its declared route.

**Choosing between them:**

| | `[rate-limit.*]` | `RateGuard` |
|--|------------------|-------------|
| Style | Declarative method interceptor | Imperative SPI (`guard(...)`) |
| Granularity | Whole method | A specific operation you wrap |
| Type | `RateLimitMethodInterceptor` | `RateGuard` (`slice-api`) |
| Config | `max_requests`, `window`, `burst` | `requestsPerSecond`, `burst`, `type` |
| On limit | Interceptor rejects the invocation | Returns `RateGuardError.LimitExceeded` with retry metadata |
| Scope today | Local | Local (`type="local"`); distributed is #144 |

> **Status:** the `RateGuard` / `RateGuardError` SPI ships in author-facing `slice-api` and is unit-tested (`RateGuardTest`), but no bundled slice declares one yet — it is local infrastructure the distributed rate limiter (#144) extends. Treat it as experimental until #144 lands the declaration and distribution surface.

### Metrics

**Resource type:** `MetricsMethodInterceptor`
**Factory:** `MetricsInterceptorFactory`

| Field | Type | Default | Description |
|-------|------|---------|-------------|
| `name` | `String` | required | Metric name prefix |
| `record_timing` | `boolean` | `true` | Record a timer `<name>.success` / `<name>.failure` per call |
| `record_counts` | `boolean` | `true` | Record a counter `<name>.success.count` / `<name>.failure.count` per call (a separate meter: Micrometer refuses two meter types under one id) |
| `tags` | `List<String>` | empty | Additional metric tags (key-value pairs) |

The `MeterRegistry` is not a config field — it is resolved from the node's real, Management-API-backed
registry via `ProvisioningContext.extension(MeterRegistry.class)` at provision time, so metrics
recorded by a slice interceptor land in the same registry `/metrics` scrapes
[mechanism: `MetricsInterceptorFactory.provision`, #278]. **Requires `management_port > 0`**: the
extension is registered only when the node's management server starts, so a slice declaring
`[metrics.*]` on a node with the management port disabled fails to provision that interceptor today
[design intent — unverified; open question, not yet resolved: fail-loud vs. a no-op fallback
registry when management is disabled].

`tags` binds as a comma-joined scalar, not a native TOML array — the generic binder now has a
`List<String>` handler [mechanism: `ProviderBasedConfigService.collectListValue`, #278]. Each entry
must be a **`"key=value"` pair** (`tags = "region=eu,tier=gold"`), not a bare label
(`tags = "region"`) — `MetricsInterceptorFactory#parseTags` parses every entry once at provisioning
time and hands the result to Micrometer's `MeterRegistry.timer(String, Tags)`, which requires named
dimensions. A bare-label entry fails provisioning (a `Result`, not a thrown exception) with the
offending value named, rather than surfacing on the interceptor's first invocation
[verified: `MetricsConfigTomlBindingTest#metricsInterceptorFactory_failsProvisioning_whenTagMissingEqualsSign`, #278].

```toml
[metrics.order-processing]
name = "order.processing"
record_timing = true
record_counts = true
tags = "region=eu,tier=gold"
```

### Logging

**Resource type:** `LoggingMethodInterceptor`
**Factory:** `LoggingInterceptorFactory`

| Field | Type | Default | Description |
|-------|------|---------|-------------|
| `name` | `String` | required | Logger name — each injection point logs through `LoggerFactory.getLogger(name)`, so its level is tuned per method in the logging configuration (#280) |
| `level` | `LogLevel` | required | Log level (`TRACE`, `DEBUG`, `INFO`, `WARN`, `ERROR`) |
| `log_args` | `boolean` | required | Log method arguments — the request's `toString()`, unredacted. Treat it as personal data: leave `false` unless the request type is known to carry none |
| `log_result` | `boolean` | required | Log method results — the result's `toString()`, truncated to 100 characters, unredacted. Same caution as `log_args` |
| `log_duration` | `boolean` | required | Log execution duration |

`LogConfig` declares no `DEFAULT` static field, so the generic config binder treats every key above
as mandatory — there is no config-level fallback if a key is omitted from TOML. The programmatic
factories (`LogConfig.logConfig(name[, level])`) default `log_args` and `log_result` to `false`
(#280). Both lines carry the request-id the invocation put in the SLF4J MDC (`requestId`, rendered
as `[rid=…]` by the node's log4j layout): the entry line always did, and the exit line now
re-applies the entry's MDC around itself, because the promise usually resolves on a thread whose
MDC is empty (#280). Under the privacy defaults the exit line still names the OUTCOME — `ok`, or
`failed <CauseType>` (the cause's type, never its message).

```toml
[logging.payment-flow]
name = "payment.flow"
level = "DEBUG"
log_args = true
log_result = false
log_duration = true
```

---

## Pub-Sub Messaging (Subscriber)

**Marker type:** `Subscriber`
**Config prefix:** bare kebab-case topic name (e.g., `orders`)

The topic namespace is auto-derived from the blueprint's Maven coordinates. Use the bare topic name (e.g., `orders`); supply an explicit `namespace:name:version` 3-part form only when a different namespace is required.

Pub-sub subscriptions are declared on methods using `@ResourceQualifier(type = Subscriber.class, ...)`. The annotated method becomes a message handler that receives events published to the configured topic.

### Declaration

```java
@ResourceQualifier(type = Subscriber.class, config = "orders")
@Retention(RUNTIME) @Target(METHOD)
public @interface OrderEvents {}
```

### Usage

```java
@Slice
public interface OrderProcessor {
    @OrderEvents
    Promise<Unit> handleOrderEvent(OrderEvent event);
}
```

### Delivery context (durable topics only, #386)

A handler on a **durable** topic may take a second parameter to receive the delivery's envelope:

```java
@Slice
public interface OrderProcessor {
    @OrderEvents
    Promise<Unit> handleOrderEvent(OrderEvent event, MessageContext context);
}
```

`MessageContext(String messageId, String topic, int partition, long offset)` — `messageId` is the
publisher-assigned identity of the EVENT and the key a subscriber-side guard can deduplicate on; nothing in the
platform deduplicates on it for you (see the note on publish retries below). It survives dead-letter
redrive. `partition` and `offset` locate *this delivery* and are not identities — a redelivery or a
redrive can present different values for the same event, so never key on them.

The one-argument shape remains the default and is unchanged. Two rules apply to the two-argument
shape, both enforced at compile time:

- **The topic must declare `durability = "durable"`.** On an ephemeral topic the declaration is a
  compile error: ephemeral dispatch carries no envelope, so the message id, partition and offset
  would be fabricated. If the processor cannot read `resources.toml` at all it refuses too, and says
  so distinctly — an unreadable declaration is not evidence of an ephemeral one.
- **The topic's publisher must declare it durable too (#1337).** The compile-time rule reads only the *subscriber's*
  `resources.toml`. A publisher in another jar that leaves the topic ephemeral (no `durability`, which is the
  default) would hand the handler a bare event, so the **blueprint is refused when it is published**: the response
  names the topic, the publishing slice and the subscribing method (`Deploy refused, topic tier mismatch: ...`),
  and nothing is deployed. Declare the topic `durable` in the publisher's `resources.toml`, or drop the
  `MessageContext` parameter. A bare handler on an ephemeral topic is not affected. The same check holds when the
  publisher and subscriber are deployed separately, in either order: each slice's activation records the topic and tier it
  publishes or needs, and an activation that conflicts with a standing row fails with the same message. (A delivery that still
  reaches a mismatch, e.g. two activations at the same instant, is refused per delivery at runtime and counted on
  `aether.topic.delivery.undelivered`, with the `topic-tier-mismatch` operator warning.)
- **A handler cannot carry both interceptors and `MessageContext`.** Aspects (`@WithRetry`,
  `@WithCache`, and the rest of the [Aspects](#aspects-interceptors) section) wrap a handler as
  `Fn1<Promise<Unit>, T>` — typed on the event alone, with nowhere to carry the context. Declaring
  both is a compile error rather than a silent loss of the context. Use one or the other.

### Publishing to a durable topic (#1236, #1237)

A slice publishes through the injected `Publisher<T>` (or the typed `TypedPublisher<T>` facade). On a
**durable** topic the returned `Promise<Unit>` resolves one of three ways:

| Outcome | Meaning | What to do |
|---------|---------|------------|
| success | The event is held by `confirmation_factor` copies, the owner included | nothing |
| failure (e.g. `NOT_ENOUGH_REPLICAS`) | The event is **not** in the log — the replica floor (`confirmation_factor − 1` registered peers) is checked before the append | a retry is a new publish |
| `PublishOutcomeUnknown` | The owner appended but the floor was not confirmed (e.g. peer acks timed out): the event **may** be in the log | retry only with the same key |

One known exception to "failure = not in the log": a WAL fsync failure after the owner's ring append
(#1235).

`publish(event)` mints a fresh message ID per call, so retrying it after `PublishOutcomeUnknown` writes
a second event with a new ID. `publish(event, idempotencyKey)` uses your key as the message ID — choose
one that names the logical event (e.g. `"order-42-placed"`); a blank key is refused. A stable key is
**necessary** for a retry to be deduplicated, not sufficient: `[unverified: messageId is not yet
delivered to subscribers — #1295]`, and because durable topics route events round-robin, a retry may
land on a different partition from the first copy and be processed concurrently with it.

**The key does not deduplicate on publish.** `publish(event, idempotencyKey)` only sets the event's message ID
(`DurableTopicPublisher.publish(T, String)` calls `stream.publish(envelope(messageId, message))` with no lookup of
prior keys), so publishing the same key twice appends two events with the same ID. Whether a subscriber collapses
the pair depends on a subscriber-side guard you opt into (`IdempotencyMethodInterceptor`, or a projection's claim
store), and no production claim store backs the projection guard yet (durable-pubsub-spec §8; tracked in #2201).

```java
var key = "order-" + order.id() + "-placed";

// Re-sending under the SAME key is safe whichever way the first attempt failed: after a clean
// failure the first copy is not in the log, after PublishOutcomeUnknown the copies share one ID.
publisher.publish(event, key)
         .orElse(() -> publisher.publish(event, key));
```

`PublishOutcomeUnknown` is deliberately not transient, so the default retry policy
(`RetryOn.TRANSIENT`) leaves it alone; `RetryOn.NON_TERMINAL` does retry it, which is safe only for a
keyed publish. On an **ephemeral** topic the key is ignored (there is no log and no message ID).

### Configuration

| Field | Type | Default | Description |
|-------|------|---------|-------------|
| `topic_name` | `String` | required | Topic name for message routing |
| `durability` | `String` | `"ephemeral"` | Delivery tier (#386): `"ephemeral"` keeps the RPC fan-out; `"durable"` backs the topic with a replicated stream |
| `partitions` | `Integer` | `1` | Durable only. Partition count of the backing stream (per-partition ordering unit) |
| `replication_factor` | `Integer` | cluster `[replication]` default (built-in `3`) | Durable only. Copies of each partition, owner included (#1564). Below 3 only when declared here, with a LOUD warning; above the cluster's desired core count is refused |
| `confirmation_factor` | `Integer` | `min(cluster default, replication_factor)` (built-in default `2`) | Durable only. Copies, owner included, that hold an event before `publish` resolves (#1564). Must satisfy `1 <= confirmation_factor <= replication_factor`; `1` and `= replication_factor` are accepted with a warning |
| `retention` | `Duration` | `"7d"` | Durable only. Time retention of the backing stream (e.g. `"7d"`, `"12h"`). The effective replay window is min(this, the stream's ring count/byte sizing caps) |

Declaring any of the four stream knobs on an ephemeral topic is a **deploy-time error** (the keys
would be inert — same stance as #576): either declare `durability = "durable"` or remove them. An
invalid durable declaration fails slice activation loudly; it never silently downgrades to
ephemeral delivery.

**Replication policy (#1564).** Durable topics, streams and durable entities share one policy with the
same two keys (see `guarantees.md` §4a). The factors resolve once, when the topic's config is committed;
a later change of the cluster `[replication]` default affects only topics declared afterwards, and
redeclaring a live topic with different factors is refused at slice activation (`ChangedOnLiveResource` —
declare a new topic instead; the blueprint publish does not check it). A declaration the policy refuses fails the blueprint publish and slice activation with
its typed cause. The warnings — `replication-factor-below-three` (an explicit RF below 3; LOUD),
`confirmation-equals-replication-factor` (losing any one replica refuses publishes) and
`confirmation-factor-owner-only` (the owner's death loses events it acknowledged but had not
replicated) — appear as WARN logs and in the publish response's `warnings`. The topic's dead-letter
stream inherits its RF and CF. The removed keys `replicas` and `min_sync_replicas` have no aliases: a
section still using one fails the bind as an unrecognized key. Earlier revisions forced
`min_sync_replicas == replicas` (the "v1 constraint until #411"); that is superseded by #1564, and
`confirmation_factor < replication_factor` is accepted.

**Unrecognized keys in a topic's own section are rejected, not ignored** (#738). A mistyped key —
most commonly a dashed spelling where the table above expects an underscore, e.g.
`confirmation-factor` instead of `confirmation_factor` — used to bind silently as if the key had never
been written. On an ephemeral topic this meant the deploy-time inert-key rejection above never
fired: the mistyped knob was invisible to it, so a likely-durable declaration was silently dropped
instead of raising the loud error it should have. (Durability-tier selection itself is unaffected
by key spelling — it reads the `durability` field alone.) The bind now fails at parse, naming the
nearest correctly-spelled key when one is close enough (unrelated keys get no suggestion), and
reports every unrecognized key in the section together, not just the first. The check only looks
at the keys this table lists, and only at the static/file-backed configuration (the section's TOML
declaration); a nested sub-section under the same topic (for example a consumer group table) is
unaffected however it is spelled, and so is an environment variable, system property, or
KV-overlay entry that happens to land at the same path.
[verified: aether/resource/api/src/test/java/org/pragmatica/aether/resource/TopicConfigTest.java (tomlBinding_rejectsDashedKey_namingCorrectSpelling, tomlBinding_rejectsDashedTopicLevelKey_evenWithNestedConsumerSubsectionPresent, tomlBinding_ignoresSystemPropertyKeyAtTopicSection_neverFailsStrictBind)]

**Known limitation**: a quoted key with a literal dot (e.g. `"a.b" = 1`) is, once parsed,
indistinguishable from a nested sub-table (`[<topic>.a]` / `b = 1`) — the check never flags it as
unrecognized, for the same reason it never inspects a genuine nested sub-section. Avoid quoted
dotted keys in a topic section; use a nested table if the grouping is intentional.

### TOML Example

```toml
[orders]
topic_name = "order-events"

[audit]
topic_name = "audit-events"
durability = "durable"
partitions = 4
retention = "14d"
```

### Behavior

- The runtime registers the handler in the cluster KV-Store when the slice activates (Rabia-replicated write — the registration itself is crash-durable and survives leader change)
- Multiple slices can subscribe to the same topic; each is delivered to independently
- Subscriptions are automatically removed when the slice deactivates

**Ephemeral topics (the default):**
- On publish, each subscribing slice receives one delivery, round-robined across that slice's live instances — not broadcast to every node that happens to have the handler loaded
- **Delivery is at-most-once, unordered, and best-effort — not durable.** A publish that finds no live instance of a subscribing slice drops the message silently (the publish call still reports success); a delivery that fails mid-flight is not retried. Nothing is queued or persisted, so a subscriber that is down when a message is published misses it permanently, even after it comes back up. If your handler needs guaranteed processing, declare the topic durable — or build idempotent recovery on top (e.g. reconcile against a durable source). See `guarantees.md` §5.

**Durable topics (`durability = "durable"`, #386):**
- `publish` resolves when the event is persisted at the declared confirmation factor (owner append + `confirmation_factor − 1` distinct peer acks) — NOT when subscribers process it. A subscriber down at publish time reads the event from the log when it returns.
- Delivery is **at-least-once per subscribing slice**: your handler's returned `Promise<Unit>` IS the acknowledgment — success advances the group cursor, failure or timeout triggers redelivery (5 attempts with backoff), and an event that exhausts its retries lands in the topic's durable dead-letter stream (`topic:<address>.dlq`) attributed to your consumer group, never silently dropped.
- Events of one partition are processed **in order** by your group; different partitions process independently. **Duplicates are possible** (crash-window redelivery, retry racing a slow attempt) — write handlers idempotent; the framework idempotency aspect for topics arrives with a later batch.
- A slice upgrade keeps its consumer position (groups are version-stable) — no reprocessing storm on deploy.
- Operator surfaces for the DLQ (list/inspect/redrive) and lag/stall alarms are a pending batch; see `guarantees.md` §5 for the current per-operation contract and its verification status.

---

## Scheduled Invocation (Scheduled)

**Marker type:** `Scheduled`
**Config prefix:** user-defined (e.g., `scheduling.cleanup`)

Scheduled invocations are declared on zero-parameter methods using `@ResourceQualifier(type = Scheduled.class, ...)`. The annotated method is invoked periodically by the runtime.

### Declaration

```java
@ResourceQualifier(type = Scheduled.class, config = "scheduling.cleanup")
@Retention(RUNTIME) @Target(METHOD)
public @interface CleanupSchedule {}
```

### Usage

```java
@Slice
public interface OrderService {
    @CleanupSchedule
    Promise<Unit> cleanupExpiredOrders();
}
```

### Configuration

| Field | Type | Default | Description |
|-------|------|---------|-------------|
| `interval` | `String` | — | Fixed-rate interval: `"30s"`, `"5m"`, `"1h"`, `"1d"`, `"2w"` |
| `cron` | `String` | — | Standard 5-field cron: `minute hour dom month dow` |
| `execution_mode` | `ExecutionMode` | `single` | `single`: started by the leader only, one run at a time while the node running it is not declared dead and the run ends within the completion bound (see [Overlap Protection](#overlap-protection)); `all`: every quorum-participating node |

Exactly one of `interval` or `cron` must be specified; the other key can be left out. Before #1438 an
omitted key failed the section's bind, and the slice reached ACTIVE with no task published. A section
with neither key fails the slice's activation (the slice reports FAILED) instead of activating without
a task. `execution_mode` replaces the earlier `leaderOnly: boolean` design — see #272/#273
[mechanism: `ScheduleConfig`, `ExecutionMode`, and `SliceLegBuilders.scheduledPut`, which parses `cron` when `interval`
is empty; publication and invalid strings are unit-tested by `SliceLegBuildersTest` and `SliceRuntimeAdapterTest`, not
end to end].

### TOML Examples

**Interval-based (every 5 minutes):**
```toml
[scheduling.cleanup]
interval = "5m"
execution_mode = "single"
```

**Cron-based (daily at midnight):**
```toml
[scheduling.report]
cron = "0 0 * * *"
execution_mode = "single"
```

**Runs on every node (not leader-only):**
```toml
[scheduling.local-cache-refresh]
interval = "30s"
execution_mode = "all"
```

### Cron Expression Format

Standard 5-field format: `minute hour day-of-month month day-of-week`

| Field | Allowed Values | Special Characters |
|-------|---------------|-------------------|
| Minute | 0-59 | `*`, `,`, `-`, `/` |
| Hour | 0-23 | `*`, `,`, `-`, `/` |
| Day of Month | 1-31 | `*`, `,`, `-`, `/` |
| Month | 1-12 | `*`, `,`, `-`, `/` |
| Day of Week | 0-6 (0=Sunday) | `*`, `,`, `-`, `/` |

Examples: `*/5 * * * *` (every 5 min), `0 9 * * 1-5` (weekdays at 9am), `0 0 1 * *` (monthly)

### Behavior

- Scheduled tasks are registered in the cluster KV-Store on slice activation
- `execution_mode = "single"`: only the leader's timer fires, invoking via `SliceInvoker`
  [verified: `aether/aether-invoke/.../ScheduledTaskManager.java` — `shouldRunInCurrentState`,
  `state instanceof Leading`]
- `execution_mode = "all"`: every node currently participating in the quorum (leader or follower)
  runs its own timer and executes the task independently — not "each node with the slice," but
  specifically quorum members [verified: same file, `state instanceof Following || state instanceof Leading`]
- Timers are quorum-gated: cancelled on quorum loss, restarted on quorum establishment
- Schedule changes via Management API trigger automatic timer restart
- Interval tasks use fixed-rate scheduling; cron tasks use one-shot timers that re-schedule after each execution
- Supported interval units: `s` (seconds), `m` (minutes), `h` (hours), `d` (days), `w` (weeks)

### Operational Controls

Scheduled tasks can be managed at runtime via the Management API and CLI:

- **Pause** — suspends a task's timer without removing the schedule. The task will not fire until resumed
- **Resume** — restarts a paused task's timer from the current time
- **Manual trigger** — fires a task immediately regardless of schedule or paused state, unless a run is already in flight (an automatic fire or another manual trigger), in which case it is refused with `409 Conflict` naming the task rather than run concurrently [mechanism: `ScheduledTaskManager.tryClaim`/`release`; pinned by `ScheduledTaskRoutesTriggerTest#ConflictGuard` — component-level, not a live multi-node run]

Pause/resume state is persisted in the KV-Store through consensus — it survives leader failover and node restarts.

See [Management API](../reference/management-api.md) and [CLI Reference](../reference/cli.md) for endpoint and command details.

### Execution State

The runtime tracks execution metrics for each scheduled task:

| Metric | Description |
|--------|-------------|
| `lastExecutionAt` | Epoch millis of the most recent execution |
| `nextFireAt` | Epoch millis of the next scheduled fire — computed for both interval and cron tasks [verified: `ScheduledTaskManagerTest` — `fireFixedRate`/`fireCron` write a real `nextFireAt` on every fire, not a placeholder] |
| `consecutiveFailures` | Number of consecutive failed executions; resets to `0` on the next success |
| `totalExecutions` | Lifetime execution count |
| `skippedOverlaps` | Count of fires skipped because the previous run of the same task was still in flight — fixed-rate tasks only; see Overlap Protection below |
| `lastFailureMessage` | Error message from the most recent failure |

Execution state is written to the KV-Store after each execution via a read-modify-write against the prior state entry (fire-and-forget write, but the counters themselves are accumulated, not overwritten) [verified: `aether/aether-invoke/.../ScheduledTaskManagerTest.java` — `FireBehavior` nested class]. Query via `GET /api/v1/scheduled-tasks/state/{section}/{artifact}/{methodName}`.

As of #841, `execution_mode = "all"` tasks accumulate this state **per node** — each quorum member reads and writes its own node-scoped KV entry, so two nodes firing the same task concurrently never share one counter and neither can lose the other's update; `execution_mode = "single"` keeps the original unscoped key unchanged: the leader that starts the runs writes their outcomes in turn, whichever node executes them. If the executing node is declared dead, its run is recorded as a failure and a later completion is not counted, so `totalExecutions` can be lower than the number of runs that completed. `GET /api/v1/scheduled-tasks/executions-by-node/{section}/{artifact}/{methodName}` in the Management API returns the literal per-node breakdown, one row per node; the tasks-list summary (`GET /api/v1/scheduled-tasks`) and this section's own `GET .../state` endpoint instead report one *combined* row per task, applying a fixed per-field rule: `totalExecutions` and `skippedOverlaps` are summed across nodes, `consecutiveFailures` and `lastExecutionAt` take the max, `nextFireAt` takes the min, and `lastFailureMessage` (together with `updatedAt`) is taken from whichever node's row has the newest `updatedAt`
[mechanism: `ScheduledTaskManager.TaskOps.stateKeyFor(ctx, task)` keys ALL-mode writes by `ctx.self()`; `ScheduledTaskRoutes.toSummary`/`buildStateResponse`/`buildExecutionsByNode` all scan the same node-scoped rows to build their respective views; pinned by `ScheduledTaskManagerTest.java#MultiNodeStateIsolation` and `ScheduledTaskRoutesAllModeAggregationTest.java` — component-level, not a live multi-node run]. **Rolling-upgrade note:** the pre-#841 global entry for an ALL-mode task is left in the KV-Store untouched but is excluded by all three surfaces above, so a task's per-node counters restart at zero after upgrading rather than continuing from the old shared total. The dev-only `POST /api/v1/scheduled-tasks/inject` route (see Management API) now keys an `all`-mode task's write by `ctx.self()` too, mirroring the automatic path, so its writes are visible on all three surfaces above; a `single`-mode task's `/inject` call takes the task's claim for the whole invocation (#1155), so the injected run cannot overlap a fire, but its state write is not bound to that claim and still races the leader's automatic fire on the same unscoped entry as a read-modify-write (`/trigger` writes no state entry at all, so it is not a racer on this key) — a documented TOCTOU caveat, not addressed by this change.

### Overlap Protection

- **Fixed-rate (`interval`) tasks skip a fire while the previous run of the same task is still executing**, rather than allowing concurrent overlapping runs. A skipped fire increments `skippedOverlaps` and does not touch `totalExecutions` or `consecutiveFailures` [verified: `ScheduledTaskManagerTest#fixedRate_overlappingFire_recordsSkipInsteadOfDoubleExecution`].
- **Cron tasks re-schedule after the previous execution completes**, not after the fire is launched — so a slow execution delays the next cron fire rather than launching two runs concurrently; there is nothing to skip and `skippedOverlaps` never increments for cron tasks.
- This is a fixed default (skip, not queue or run concurrently); there is no per-task configuration knob.
- **A `single` task can still run twice at the same time.** A started run cannot be cancelled. When the node executing it is declared dead (as early as about 4-5 s after it is cut off, with default timings; computed from the settings, not measured), the leader ends that run as a failure and the next tick, interval or cron, may start it on another node, while the first run goes on for as long as it takes. The same can happen to a run on another node that outlasts the 10-minute completion bound: it is recorded as unknown and the next tick fires. A task with effects must therefore be idempotent or carry its own fence [verified: `ScheduledSingleModeNoOverlapTest` — component level, not a live multi-node run].

### Clock Source

Cron next-fire times are computed from the **node's own wall clock** (`Instant.now()`, read as UTC by
`CronExpression`); there is no cluster clock, and the HLC is not consulted [mechanism:
`ScheduledTaskManager.TaskOps.nextCronFireAt`, `CronExpression.nextFireTime(Instant)`]. Consequences, stated
rather than solved:

- `execution_mode = "all"`: each node fires a cron boundary at its own reading of it, so clock skew between
  nodes is skew between their fires. Nothing aligns them.
- `execution_mode = "single"`: the leader's clock is the reference; a leader change moves the reference
  clock along with the timer, so the phase of a boundary can shift by the skew between the two leaders.
- A clock that steps across a minute boundary on one node can fire that boundary twice or skip it once on that
  node. Nothing detects or compensates this. Keep node clocks NTP-disciplined if cron boundaries matter.

Interval tasks are affected only in phase, not in period: the interval itself is measured by the node's
scheduler (`SharedScheduler.scheduleAtFixedRate`), so a clock step does not stretch or shrink the period, but the
`nextFireAt` reported in state is `System.currentTimeMillis() + interval` — a node-local wall-clock reading that
shifts with the clock.

### Schedule Validation

The `interval`/`cron` string is **node-local configuration** (`ScheduleConfig`, resolved per node from its own config document), not something the blueprint DSL parser can see — blueprint validation happens strictly earlier and has no access to per-node config. The earliest point an invalid interval/cron string can be rejected is therefore **slice activation**, not blueprint validation.

An invalid string (fails `CronExpression.parse` or `ScheduledTaskManager.IntervalParser.parse`) fails activation before any scheduled task is written to the KV store — the malformed schedule is never registered. The failure is observable the same way any other activation failure is: it surfaces as a WARNING-severity `DeploymentFailed` event (via the existing `ClusterEventAggregator.handleDeploymentFailed` path) naming the task, the offending string, and the parser's error message — no separate plumbing was added for this
[mechanism: `SliceLegBuilders.scheduledPut` fails the `BUILD_LEGS` step; unit-tested by `SliceRuntimeAdapterTest#buildLegs_failsTheStep_forAnInvalidScheduleString`, not end to end].

### Method Constraints

Validated at compile time by the annotation processor:
- Zero parameters
- Return type `Promise<Unit>`

---

## JSON Codec Settings (`[json]`)

**Resource type:** `JsonCodecSettings` (provisioned implicitly; never declared)
**Config section:** `json`
**Factory:** `JsonCodecSettingsFactory` (module `resource-json`, shipped inside the node)

Every slice with HTTP routes encodes and decodes its JSON request bodies and responses with its generated codecs, and
falls back to Jackson for the types they do not cover. The `[json]` section chooses which codec its routes use and
the deploy-time options applied to it. The generated factory provisions it for every routed slice: there is no
`@ResourceQualifier` to write. A slice without `[json]` keys gets the generated codecs under default options, which
is exactly the behaviour before the section existed.

**`json` is a reserved section name for routed slices.** A slice with HTTP routes must not use a section named `json`
for a resource of its own: its keys are read as JSON codec settings, refused as unknown, and the slice fails at
activation (the deploy pre-flight does not catch it, because the section is implicit). Rename such a section.

### Configuration

```toml
[json]
default = "strict"                 # which declared codec the routes use; optional when exactly one is declared

[json.codecs.strict]
implementation = "generated"       # generated | jackson (required)
null_inclusion = "exclude"         # include (default) | exclude: an empty Option component is written as null, or left out
fail_on_unknown = true             # default false: refuse an object member no component declares
fail_on_duplicate = true           # default false: refuse a key repeated within one object
max_depth = 64                     # default 1000
max_string_length = 65536          # default unlimited; at least 64
max_number_length = 100            # default unlimited
max_document_size = 1048576        # default unlimited (bytes)

[json.codecs.lenient]
implementation = "jackson"
```

| Key | Values | Default | Description |
|-----|--------|---------|-------------|
| `default` | a declared codec name | the only declared codec | The codec the slice's routes use. Required when two or more codecs are declared. |
| `codecs.<name>.implementation` | `generated` / `jackson` | none (required) | `generated`: the slice's generated codecs, with Jackson for uncovered types. `jackson`: Jackson for every type. |
| `codecs.<name>.null_inclusion` | `include` / `exclude` | `include` | What an empty `Option` record component becomes on write. |
| `codecs.<name>.fail_on_unknown` | `boolean` | `false` | Refuse an unknown object member instead of skipping it. |
| `codecs.<name>.fail_on_duplicate` | `boolean` | `false` | Refuse a repeated key instead of keeping its last value. |
| `codecs.<name>.max_depth` | `int` ≥ 1 | `1000` | Deepest nesting of objects and arrays accepted. |
| `codecs.<name>.max_string_length` | `int` ≥ 64 | unlimited | Longest string accepted, in UTF-16 characters. |
| `codecs.<name>.max_number_length` | `int` ≥ 1 | unlimited | Most digits a number may have. |
| `codecs.<name>.max_document_size` | `int` ≥ 1 | unlimited | Largest document accepted, in bytes. |

The options apply alike to the generated codecs and to the Jackson fallback, so covered and uncovered types accept,
refuse and write the same documents. A request refused under these options is answered `400`.

**Validation.** Any key under `json.` makes the section present, and a present section is strict: one read reports
every fault, each naming its key and value. An unknown key (including an option written directly under `[json]`
instead of under a codec), an unknown implementation, a missing `implementation`, a `default` naming no declared codec,
two or more codecs without a `default`, and an option that does not parse or is below its minimum are all refused.
At provisioning, a refused section fails the slice's activation.

**Naming is build-time.** `json.naming` is refused: field names are compiled into the generated codecs. Declare it in
the slice's `routes.toml` instead, where the slice processor reads it:

```toml
[json]
naming = "snake_case"   # as_declared (default) | snake_case | kebab_case | pascal_case
```

`routes.toml` `[json]` holds only `naming`; a deploy-time option there is a compile error rather than silently
ignored. The same naming applies to the Jackson fallback of the slice's routes. `@JsonName` on a record component or
an enum constant overrides it.

### Changing it at runtime

The section is read through the slice's configuration provider, so a codec selected or changed through the
cluster's configuration store (`aether config set json.default lenient`) applies without a redeploy:

- **What a request sees.** Each request takes one codec when it starts and uses it to decode the body and encode the
  response, so a change never splits one request between two codecs. A request that started before the change
  completes under the old one.
- **When it applies.** Each node applies the committed change on its own; nodes do not switch at the same instant.
- **An invalid change is not applied.** The routes keep the selection they had. The node logs the refusal at ERROR
  with every fault and the selection kept, and raises the `json-config-rejected` operator event (CRITICAL, subject
  `<slice artifact>/json`) once, on the transition into refusal; `json-config-applied` (INFO) follows once a valid
  configuration is adopted. Each refresh reads the whole section as it stands, so a sequence of writes that passes
  through an invalid state (`default` written before its codec) converges on the last valid one.
- **The same configuration fails the next provisioning.** Whatever is refused live fails the slice's next
  activation (restart, redeploy), so fix or remove the keys rather than leaving them.

**Configuration-store keys are cluster-wide.** A `json.*` key set through the configuration store (without
`--node`) applies to every routed slice in the cluster, because the configuration store has no per-slice scope. A
slice whose own `resources.toml` does not declare the codec that `json.default` names keeps its previous selection
live (the change is refused for it, with the operator event above), and fails at its next provisioning. Select a
codec cluster-wide only when every routed slice declares it, or declare per-slice choices in each slice's
`resources.toml`.

## ResourceFactory SPI

All resource types are discovered via Java `ServiceLoader`. Each factory implements `ResourceFactory<T, C>`:

```java
public interface ResourceFactory<T, C> {
    Class<T> resourceType();
    Class<C> configType();
    Promise<T> provision(C config);

    default int priority() { return 0; }       // Higher = preferred
    default boolean supports(C config) { return true; }
}
```

When multiple factories support the same resource type, the one with the highest `priority()` that returns `true` from `supports(config)` is selected. This is how postgres-async vs JDBC transport is chosen automatically for database connectors.

Factories are registered in `META-INF/services/org.pragmatica.aether.resource.ResourceFactory`.

---

## Related Documents

- [Slice Patterns](slice-patterns.md) — structural patterns, error modeling, routing
- [Getting Started](getting-started.md) — build your first slice from scratch
- [Testing Slices](testing-slices.md) — unit and integration testing
