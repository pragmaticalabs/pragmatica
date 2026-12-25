# Aether Persistence (AEP) — PostgreSQL Persistence Guide

Type-safe PostgreSQL persistence adapters for Aether slices with compile-time SQL validation.

## Overview

Define a persistence interface, annotate it with `@PgSql`, and the annotation processor validates every query against your schema at compile time. If it compiles, the queries work.

```java
@PgSql
public interface OrderPersistence {

    @Query("SELECT id, total, status FROM orders WHERE user_id = :userId")
    Promise<List<OrderRow>> findOrdersByUser(long userId);

    Promise<Option<OrderRow>> findById(long id);

    Promise<OrderRow> save(OrderRow order);
}
```

## Setup

### 1. Add dependencies to your slice POM

```xml
<dependencies>
    <dependency>
        <groupId>org.pragmatica-lite.aether</groupId>
        <artifactId>resource-api</artifactId>
    </dependency>
</dependencies>

<build>
    <plugins>
        <plugin>
            <groupId>org.apache.maven.plugins</groupId>
            <artifactId>maven-compiler-plugin</artifactId>
            <configuration>
                <annotationProcessorPaths>
                    <path>
                        <groupId>org.pragmatica-lite.aether</groupId>
                        <artifactId>pg-codegen</artifactId>
                        <version>${pragmatica.version}</version>
                    </path>
                </annotationProcessorPaths>
            </configuration>
        </plugin>
    </plugins>
</build>
```

Or use `jbct add persistence` to add these automatically.

### 2. Create migration files

Place SQL files in `src/main/resources/schema/`:

```sql
-- schema/V001__create_tables.sql
CREATE TABLE users (
    id BIGSERIAL PRIMARY KEY,
    name TEXT NOT NULL,
    email TEXT NOT NULL UNIQUE,
    active BOOLEAN NOT NULL DEFAULT true,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
```

Files are processed in Flyway version order (`V001__`, `V002__`, etc.).

### 3. Generate record types

```bash
mvn pg:generate
```

This reads your migration files and generates Java records:

```java
// Generated — do not edit manually
public record UserRow(long id, String name, String email, boolean active, Instant createdAt) {}
```

### 4. Define persistence interface

```java
@PgSql
public interface UserPersistence {

    Promise<Option<UserRow>> findById(long id);

    Promise<List<UserRow>> findByActive(boolean active);

    Promise<UserRow> save(UserRow user);

    Promise<Unit> deleteById(long id);
}
```

### 5. Wire into your slice

```java
@Slice
public interface UserService {
    Promise<UserRow> getUser(long id);

    static UserService userService(UserPersistence persistence) {
        // Use persistence methods here
    }
}
```

The slice processor sees `UserPersistence` carries `@PgSql` (a `@ResourceQualifier`), provisions `PgSqlConnector`, creates `UserPersistenceFactory.userPersistence(connector)`, and passes it to the slice factory.

## `@Query` Methods

### Named Parameters

```java
@Query("SELECT * FROM users WHERE email = :email AND active = :active")
Promise<List<UserRow>> findActiveByEmail(String email, boolean active);
```

Parameters use `:paramName` syntax. The processor rewrites to PostgreSQL positional `$N`:

```sql
-- Rewritten: SELECT * FROM users WHERE email = $1 AND active = $2
```

### Validation Rules

- Every `:param` must have a matching method parameter — compilation error if missing
- Every method parameter must be used in the query — compilation error if unused
- Parameter types validated against schema column types
- Return record fields validated against SELECT output columns

### Query Records

Group parameters into records:

```java
record CreateUserRequest(String name, String email, boolean active) {}

@Query("INSERT INTO users (name, email, active) VALUES (:name, :email, :active)")
Promise<Unit> createUser(CreateUserRequest request);
```

Record fields are flattened — field names become parameter names.

### Record Expansion

Reduce boilerplate for INSERT and UPDATE:

```java
// INSERT expansion
@Query("INSERT INTO users VALUES(:request)")
Promise<Unit> createUser(CreateUserRequest request);
// Expands to: INSERT INTO users (name, email, active) VALUES ($1, $2, $3)

// UPDATE SET expansion
@Query("UPDATE users SET :request WHERE id = :id")
Promise<Unit> updateUser(long id, UpdateUserRequest request);
// Expands to: UPDATE users SET name = $1, email = $2 WHERE id = $3
```

### Return Type Mapping

| Return type | Semantics |
|---|---|
| `Promise<T>` | Exactly one row (error if 0) |
| `Promise<Option<T>>` | Zero or one row |
| `Promise<List<T>>` | Zero or more rows |
| `Promise<Unit>` | No result (DML) |
| `Promise<Long>` | Scalar count (an expression such as `count(*)` needs an alias: `SELECT count(*) AS n FROM t`) |
| `Promise<Boolean>` | Scalar boolean (an expression such as `EXISTS(..)` needs an alias: `SELECT EXISTS(..) AS found`; see Nullable Columns) |
| `Promise<V>`, `Promise<Option<V>>`, `Promise<List<V>>` where `V` declares `static ValueMapping<V, P> valueMapping()` | Scalar value object: the single column is read as `P` and decoded through `valueMapping().lift()`; a lift failure is a typed `RowDecode` failure of the method. A bare expression needs an alias, as for `Long` |

**Row records are built through their factory.** A row record returned by `@Query` or a CRUD method must declare the
type-named static factory (`UserRow` -> `static UserRow userRow(long id, String name, ...)`, parameters = components in
order). The generated mapper calls it, never `new`: it returns `UserRow` (joined with `map`) or `Result<UserRow>` when the
record has an invariant (joined with `flatMap`, so a rejected row is the method's failure). A record without it fails the
build with a message naming the expected signature.

**Transactions.** `PgSqlConnector.transactional(c -> ...)` hands the callback a `PgSqlConnector` bound to the
transaction, so generated adapters compose with it directly: `UserPersistenceFactory.userPersistence(c)` inside the callback. Only calls made over `c` take part: an adapter built over the pool connector commits on its own, even when it is called from inside the callback. There is no ambient transaction or propagation setting.

### Query Narrowing

When the return type is a projection (subset of columns), `SELECT *` is rewritten:

```java
record UserName(long id, String name) {}

@Query("SELECT * FROM users WHERE active = true")
Promise<List<UserName>> findActiveNames();
// Rewritten: SELECT id, name FROM users WHERE active = true
```

## Auto-Generated CRUD Methods

Methods without `@Query` are generated from their name using Spring Data conventions.

### Patterns

| Pattern | Generated SQL |
|---|---|
| `findById(id)` | `SELECT ... WHERE id = $1` |
| `findByXx(val)` | `SELECT ... WHERE xx = $1` |
| `findByXxAndYy(x, y)` | `SELECT ... WHERE xx = $1 AND yy = $2` |
| `findAll()` | `SELECT ...` |
| `save(T)` | `INSERT ... ON CONFLICT (pk) DO UPDATE SET ...` |
| `insert(T)` | `INSERT ... VALUES (...)` |
| `deleteById(id)` | `DELETE ... WHERE id = $1` |
| `countByXx(val)` | `SELECT count(*) ... WHERE xx = $1` |
| `existsById(id)` | `SELECT EXISTS(...)` |

### Operators

| Suffix | SQL |
|---|---|
| *(none)* | `=` |
| `GreaterThan` / `After` | `>` |
| `LessThan` / `Before` | `<` |
| `Like` | `LIKE` |
| `In` | `IN (...)` |
| `IsNull` | `IS NULL` |
| `Between` | `BETWEEN $n AND $n+1` |
| `Not` | `!=` |

### OrderBy

```java
Promise<List<OrderRow>> findByActiveOrderByCreatedAtDesc(boolean active);
// SELECT * FROM orders WHERE active = $1 ORDER BY created_at DESC
```

### Table Inference

Table is inferred from the return/input record type. Use `@Table` when ambiguous:

```java
@Table(UserRow.class)
Promise<Option<UserRow>> findById(long id);
```

## Nullable Columns

An `Option<T>` record component reads a nullable column: SQL `NULL` is `Option.none()`, never a default value. An
`Option<T>` parameter (or component of an expanded record) binds empty as `NULL`. `T` is a column type, a value object
with a `ValueMapping`, or a `@Jsonb` document.

```java
// Assumes a nullable column: ALTER TABLE users ADD COLUMN nickname TEXT;
record UserRow(long id, String name, Option<String> nickname) {}

@Query("UPDATE users SET nickname = :nickname WHERE id = :id")
Promise<Unit> rename(long id, Option<String> nickname);
```

A `@Query` output that is not proven non-null and is read into a non-`Option` component or scalar result fails the
build, naming the method, the output, the reason and the fix (`COALESCE(..., <default>)`, or `Option<T>` on a record
component). Nullability is computed per output expression, never from the column alone: a `NOT NULL` column is still
NULL on the nullable side of an outer join, in `max`/`min`/`sum`/`avg` over an empty group, in a `CASE` without `ELSE`,
through `NULLIF`, from an empty scalar subquery, or in a set operation with a nullable branch. Proven non-null: a
`NOT NULL` column of the `FROM` root or of an inner-joined table, `count(..)`, a literal, `EXISTS (..)` and `NOT EXISTS (..)`, a scalar subquery that is a lone `count(..)` with no `GROUP BY`, `HAVING`, set operation, `LIMIT` or `OFFSET` (it always returns one row; a `max(..)` or grouped subquery stays nullable), `COALESCE` whose last
argument is proven, and a cast, sign or parentheses over such an expression. A NULL-rejecting predicate on a bare
column proves that column too (`col IS NOT NULL`, `=`, `<>`, `<`, `>`, `<=`, `>=`, `BETWEEN`, `LIKE`/`ILIKE`, `IN (..)`; a quantified `= ALL (..)`, `op ANY/SOME (..)` and `IS [NOT] DISTINCT FROM`, `IS [NOT] TRUE/FALSE/UNKNOWN` prove nothing),
but only as a top-level `AND` conjunct of the `WHERE` of the same `SELECT`: not under `OR` or `NOT`, not inside a
subquery, not in `HAVING`, not in an outer join's `ON`, and a predicate on an expression (`lower(col) = ..`,
`col::text = ..`) proves nothing. It proves only that column, and a `WHERE` predicate on a column of the nullable side of a
`LEFT JOIN` proves that column (the other columns of that side stay unproven). The converse also holds (#2962): an
`Option<T>` record component on a PROVEN non-null output fails the build, naming the method, the output, the proof (the
rule above that fired) and the fix (declare the plain `T`); declared types match proven nullability in both directions,
and an output that is not proven may still be read into `Option<T>`. A scalar or `@Jsonb` single-output method reads its value through a non-nullable accessor,
so `Promise<Option<T>>` (row optional) does not make a NULL value acceptable; use `COALESCE`. An unaliased output is matched under the name PostgreSQL gives it (`max(total)` is `max`,
`col::text` is `col`), and an output with no certain name is treated as possibly read by any field no named output
covers. `SELECT *` over a derived table or CTE carries each inner output's nullability; when the columns cannot be
listed, every field is unproven. A name that appears twice in the select list and is read by a record component is
a build error (alias the outputs distinctly).

A CRUD-generated method (no `@Query`) is checked per column (#2795): a record component that reads a NULLABLE table
column and is not an `Option<T>` fails the build, naming the method, the column, the component and the fix (declare
`Option<T>`, or declare the column `NOT NULL`). The check is on the column, not on the generated statement, because one
record serves every CRUD method of its table (`findByDeletedAtIsNotNull` does not make `deleted_at` non-null for
`findById`); an `Option<T>` component on a NOT NULL column is accepted on CRUD methods.

Both checks read column nullability from your migrations as PostgreSQL defines it (#2795). A column is NOT NULL when it
says `NOT NULL`, is an identity column, has a serial type (`SERIAL`, `BIGSERIAL`, `SMALLSERIAL`), or belongs to a primary
key, declared on the column, at table level, or by `ALTER TABLE ... ADD [CONSTRAINT ...] PRIMARY KEY (...)`. Dropping the
primary key leaves its columns NOT NULL; `ALTER COLUMN ... DROP NOT NULL` makes a column nullable again. A
`GENERATED ALWAYS AS (...) STORED` column is nullable unless it also says `NOT NULL`. A NOT NULL that comes from a domain
is not seen: declare it on the column. `PRIMARY KEY USING INDEX` is not parsed, so a migration that uses it fails the build.

**Hand-written row mappers.** `RowAccessor.getString` and `getBytes` fail on SQL `NULL`, as `getInt` does; they never
answer `""` or an empty array for it. Read a nullable column with `getOptional(column, type)`, which the PostgreSQL async
and JDBC connectors implement.

## Value Objects in Several Columns

For an amount of money use core `org.pragmatica.lang.vo.Money`. Its mapping has the columns `amount` and `currency` (the
ISO 4217 code), so a component `price` is stored in `price_amount` and `price_currency`. Declare the amount as
`NUMERIC(19,4)`, which holds the fraction digits of every ISO currency: PostgreSQL silently rounds an amount that has
more fraction digits than its column. Reading fails on an amount the currency cannot hold (500.5 JPY). The `Money` below
is a local example of how to declare such a mapping.

A value object stored in several columns declares the same `valueMapping()` with a record of columns as its
representation:

```java
public record Money(BigDecimal amount, String currency) {
    public record Columns(BigDecimal amount, String currency) {
        public static Columns columns(BigDecimal amount, String currency) {
            return new Columns(amount, currency);
        }
    }

    public static Result<Money> money(BigDecimal amount, String currency) {
        return Result.success(new Money(amount, currency));
    }

    public static ValueMapping<Money, Columns> valueMapping() {
        return ValueMapping.valueMapping(money -> Columns.columns(money.amount(), money.currency()),
                                         columns -> money(columns.amount(), columns.currency()));
    }
}

// CREATE TABLE offers (id BIGINT PRIMARY KEY, price_amount NUMERIC(19,2) NOT NULL, price_currency TEXT NOT NULL,
//                      discount_amount NUMERIC(19,2), discount_currency TEXT);
record Offer(long id, Money price, Option<Money> discount) {
    static Offer offer(long id, Money price, Option<Money> discount) {
        return new Offer(id, price, discount);
    }
}

@Query("INSERT INTO offers VALUES(:offer)")
Promise<Unit> add(Offer offer);
// Expands to: INSERT INTO offers (id, price_amount, price_currency, discount_amount, discount_currency) VALUES (...)

@Query("SELECT * FROM offers WHERE id = :id")
Promise<Offer> offer(long id);
```

- **Columns record.** Like a row record it declares its type-named static factory (`columns`), which the generated code
  calls when reading; it and the record must be accessible from the repository's package.
- **Parts.** The components of the columns record are the parts, one column each, in order. A part is a column type, a
  value object stored in one column, or an `Option` of either. A part that is itself stored in several columns, or is a
  JSON document, is a compile error.
- **Array parts.** A part may be a `byte[]` or an array of a reference column type such as `String[]`. Any other
  primitive array (`int[]`, `long[]`) is a compile error, also for a value object that is only ever written.
- **Names.** A component `price` with a part `amount` is the placeholder `:priceAmount` and the column `price_amount`, for
  a record component, a `@Query` parameter and a CRUD `insert` or `save` parameter alike. `:price` itself is a compile
  error. A query whose result is the value object itself returns unprefixed columns (`amount`, `currency`).
- **Writing.** An empty `Option<Money>` binds `NULL` to every column. A value object whose parts are all `Option`
  cannot be wrapped in `Option`, because empty could not be told from present with every part empty.
- **Reading.** The value is built only by `lift`, from all its parts. A plain `Money` needs a value in every column whose
  part is not an `Option`. An `Option<Money>` is empty when every column is `NULL`; a partly `NULL` value fails the read.
- **Limits.** A derived query condition (`findByPrice`) cannot use one, and neither can an HTTP path or query parameter:
  declare each part as its own parameter and build the value object in the slice.

## JSON Documents (`json` / `jsonb`)

A record stored as a JSON document is encoded and decoded by a generated JSON codec: the same compile-time codec
generator the slice router uses for HTTP bodies. There is no reflection and no Jackson.

Where the schema knows the column is `json`/`jsonb`, a record (or `Option` of one) is mapped as a document without any
annotation. Where it does not know, mark the value with `@Jsonb` (from `org.pragmatica.aether.pg.codegen.annotation`).

```sql
-- The table the example below reads and writes
CREATE TABLE user_docs (
    id BIGINT PRIMARY KEY,
    profile JSONB NOT NULL,
    previous JSONB
);
```

```java
record Address(String city, String zip) {}
record Profile(String name, Option<String> nickname, List<Address> addresses) {}
record ProfileProbe(String name) {}

// A row record used by CRUD methods: the table says profile and previous are jsonb, so no marker is needed.
record UserDocRow(long id, Profile profile, Option<Profile> previous) {}

@PgSql
public interface UserDocs {
    @Table(UserDocRow.class)
    Promise<Unit> insert(UserDocRow row);                     // CRUD: components on jsonb columns are encoded
    Promise<Option<UserDocRow>> findById(long id);           // CRUD: components on jsonb columns are decoded

    // `column = :param`: the schema knows the column, so the record param is a document without a marker.
    @Query("UPDATE user_docs SET previous = :previous WHERE id = :id")
    Promise<Unit> replacePrevious(long id, Option<Profile> previous);

    // A method marked @Jsonb reads its single result column as the document.
    @Query("SELECT profile FROM user_docs WHERE id = :id")
    @Jsonb
    Promise<Option<Profile>> profile(long id);

    // A @> operand is not paired with a column, so the parameter is marked.
    @Query("SELECT id, profile, previous FROM user_docs WHERE profile @> :probe")
    Promise<List<UserDocRow>> containing(@Jsonb ProfileProbe probe);
}
```

**How a `@Query` parameter is paired with a column.** The processor reads the statement's syntax tree, from the same
parser that validates the SQL, so comments, whitespace, letter case and clause order never change a pairing. Unquoted
identifiers fold to lower case and quoted identifiers keep theirs, so `PROFILE` is `profile` but `"Doc"` is not `doc`.
A parameter is paired with a column in these places:
- `INSERT INTO t (c1, .., cn) VALUES (..), (..)`: the n-th value of every row goes with the n-th column, when the row
  has as many values as the list has columns. `DEFAULT` keeps its position. The table is the statement's own target,
  so a `FROM` inside an `ON CONFLICT` or `RETURNING` tail never changes it.
- `SET col = :p` and `SET (a, b) = (:p, :q)`, in `UPDATE` and in `ON CONFLICT .. DO UPDATE`.
- A comparison with a bare column on the other side: `col = :p` (either side; `=`, `<>`, `!=`, `<`, `>`, `<=`, `>=`),
  `col IN (:p, ..)`, `col LIKE :p`, `col BETWEEN :p AND :q`, and `col IS [NOT] DISTINCT FROM :p` (either side).

The value must be the parameter alone, possibly in parentheses or under a cast. The column resolves against the
statement's tables: the target (by name or alias), `FROM`/`USING` tables (by name or alias), `EXCLUDED` inside
`ON CONFLICT`, and for a subquery, the tables of each enclosing query. An unqualified column is not paired when two of
those tables have it, or when a subquery, function or CTE in `FROM` might have it. A `WITH` query named like a table
hides that table for the rest of the statement (and inside itself with `RECURSIVE`): its columns are unknown, so they
are not paired.

**Inferred, no marker needed.** A record, enum, `List` or `Map`, or `Option` of one, without a `ValueMapping`, where the schema
knows the column is `json`/`jsonb`:
- a component of a CRUD method's row record (read or written), and a CRUD condition parameter;
- a `@Query` parameter paired with the column without a cast (a parameter cast to `json`/`jsonb` is bound as written);
- a component of a record expanded by `@Query` into `VALUES (:record)` or `SET :record`, which the expanded column
  list pairs.

An enum is written as its JSON string.

**Marker required: the schema cannot tell.**
- A `@Query` result: its column types are unknown, so a document component of its row record, or a method whose
  single result column is a document, is marked.
- A record parameter in `VALUES (:record)` (no column list) or `SET :record` is expanded into its components unless
  marked, in which case it is one document. With a column list, `INSERT INTO t (c) VALUES (:p)`, nothing is expanded:
  `p` is one value for its column, and a record on a `json`/`jsonb` column is a document with no marker. A comment
  before `VALUES` is never taken for a column list.
- A parameter that is not paired: operands of `@>`, `<@`, `?`, function arguments, other expressions,
  `INSERT .. SELECT`, and `INSERT INTO t VALUES (..)` without a column list.
- An interface whose migrations are not on the processor's class path.

**Refused at compile time.**
- A `String`, an `Option<String>` or a value object lowered to `String` that is paired with a `json`/`jsonb` column,
  or is a CRUD insert/save value or condition on one, unless the parameter is cast to `json`/`jsonb`: `:doc::jsonb`,
  `:doc ::jsonb` and `CAST(:doc AS jsonb)` stay allowed.
- Any parameter paired with a `json`/`jsonb` column under a cast to another type (`:doc::text`, `CAST(:doc AS text)`,
  `:doc::jsonb[]`): `json`/`jsonb` take no other type, so PostgreSQL would refuse the statement. The outermost cast
  decides: `:doc::text::jsonb` is allowed, `:doc::jsonb::text` is refused.
- A `String` parameter with an occurrence that is neither paired nor cast, in an `INSERT`, `UPDATE` or `DELETE` that
  references a table with a `json`/`jsonb` column: its target, a `FROM`/`USING` table, a `SELECT` source or a
  subquery. Such a value could reach a `json`/`jsonb` column unseen, so the processor
  refuses it even when it is meant for a text column. Shapes this hits: `INSERT .. SELECT :p`, `VALUES (coalesce(:p,
  ..))`, `:p || :q`, `lower(:p)`, `INSERT INTO t VALUES (..)` without a column list, a `VALUES` row whose length
  differs from the column list, an ambiguous unqualified column, and a comparison with an expression such as
  `profile ->> 'name' = :p`, or an `@>` operand against a table read through `FROM`, `USING` or `INSERT .. SELECT`. Cast
  the parameter (`lower(:p::text)`) or compare it with its column directly. A `::` written right after the operand of
  `@>`, `->`, `->>`, `#>` or `#>>` counts as a cast of that operand (`profile @> :raw::jsonb`,
  `profile ->> :k::text`), as does `CAST(.. AS ..)`; the same parameter without a cast is refused there. A `SELECT`
  stores nothing and is not checked this way.
- A parameter inferred as a document (paired with a `json`/`jsonb` column, no cast) that is also paired with another
  column. One value cannot be a JSON document for one column and plain text for the other.

| Where `@Jsonb` goes | Meaning |
|---|---|
| Record component | That column of a row record, read and written. `Option<T>`: `NULL` reads as empty and empty writes `NULL` |
| Method | The single result column (`Promise<T>`, `Promise<Option<T>>`, `Promise<List<T>>`); needs `@Query`. `Option` means zero or one row: a missing row is empty, but a row whose column is `NULL` fails the read. Read a nullable document through a row record with an `Option<T>` component instead |
| Parameter | The argument is bound as the document instead of being expanded into its components |
| Record or enum declaration | The type is a document wherever it is a parameter or a record component (`Option` of it included), with no marker at the use site, and the processor emits a jOOQ converter for it (see "jOOQ" below) |

- **Types.** A marked type must be a record, an enum, a `List<E>` or a `Map<String, V>`, where `E` and `V` are anything
  the codec generator accepts as a record component. Anything else, a `Set` root included, is a compile error that
  names the reason.
- **Containers.** An empty list is stored as `[]`; `Option<List<E>>` maps `none()` to SQL `NULL`; reading SQL `NULL`
  into a plain `List<E>`, or an array holding `null`, fails the read. Decoded lists, sets and maps are unmodifiable.
  `Promise<List<T>>` on a `@Jsonb` method still means many rows, each a document `T`. The escape hatch is a hand-written value-object mapping to the document text:
  `static ValueMapping<T, JsonText> valueMapping()` on `T`, used without `@Jsonb`.
- **Schema check.** Where the column's type is known (the sites listed under "Inferred"), a `@Jsonb` target must map to
  a `json` or `jsonb` column. Otherwise the build fails.
- **Binding.** A document is bound as `JsonText`, text with no declared type, so one value binds to `json` and `jsonb`
  columns and works as a `jsonb` operator operand (`@>`).
- **Where a `String` still compiles.** In a `SELECT`, and in a write that references no table with a `json`/`jsonb`
  column, a `String` that is not paired compiles. If it reaches a `jsonb` column or operator, the server refuses it
  when the statement is prepared fresh, but accepts it when the driver reuses a statement prepared earlier for the
  same SQL with an untyped parameter. Neither outcome can be relied on; the driver fix is tracked separately (#2402).
- **`String` reads stay allowed.** A `String` component reads a `json`/`jsonb` column as its raw text.
- **Fixed codec settings.** Stored documents use the codec's fixed defaults (component names as written, empty `Option`
  written as `null`). Deploy-time JSON settings for HTTP routes never apply to them, because a stored document is a
  durable contract.
- **Evolving stored documents.** Add new components as `Option<T>` only. A document written before the component
  existed decodes with it empty. A new required component makes every older row unreadable. Renaming a component drops
  the value stored under the old name (or makes older rows unreadable if the new name is required). Removing a
  component is safe: the old field becomes an unknown field, and unknown fields are skipped, which is also why older
  code reads documents written by newer code.
- **Decode failures.** A document the codec refuses fails the row read. The failure names the column.

### jOOQ

`@Jsonb` on a record or enum makes the annotation processor emit, beside the type, `<Type>JsonbConverter` (a nested type
`Outer.Inner` is `Outer_InnerJsonbConverter`): a jOOQ `Converter<JSONB, T>` for a `jsonb` column, and its nested
`<Type>JsonbConverter.Json`, a `Converter<JSON, T>` for a `json` column. Name it in the jOOQ code generation
configuration with the type as `userType`:

```xml
<forcedType>
    <userType>com.acme.Profile</userType>
    <converter>com.acme.ProfileJsonbConverter</converter>
    <includeExpression>.*\.profile</includeExpression>
</forcedType>
```

The converter reads and writes through a codec generated with fixed defaults (the same generator as above), so no
runtime JSON option changes a stored document, and the typed document works through `db-jooq-async` for reads, inserts
and updates. A type the codec generator cannot handle fails the build with a message naming the type and the component.
The type must be compiled before the jOOQ code generation runs, so declare it in a module the jOOQ module depends on.

## Multiple Datasources

Create custom qualifier annotations:

```java
@ResourceQualifier(type = PgSqlConnector.class, config = "database.analytics")
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.PARAMETER, ElementType.TYPE})
public @interface AnalyticsPgSql {}
```

Migration files go in `schema/analytics/V001__*.sql`.

## Compile-Time Error Messages

```
error: [PG-VALIDATE] Column 'nonexistent' not found in table 'users'
  → OrderPersistence.java:15

error: [PG-VALIDATE] Parameter ':status' has no matching method parameter
  → OrderPersistence.java:18

error: [PG-VALIDATE] Type mismatch: 'id' is String but column 'users.id' is bigint
  → OrderPersistence.java:22

error: [PG-VALIDATE] @Jsonb target 'title' maps to column 'docs.title' of type text; a JSON document needs a json or jsonb column
  → DocPersistence.java:12
```

## Migration Linting

The 41 built-in lint rules check your migration SQL for:
- **Lock hazards** — `NOT NULL` without `DEFAULT`, `INDEX` without `CONCURRENTLY`
- **Type design** — `char(n)`, `timestamp without tz`, `money`, `serial`
- **Schema design** — missing PK, FK without index, unnamed constraints
- **Migration practice** — `DROP` without `IF EXISTS`, volatile defaults

Run manually: `mvn pg:lint`

## See Also

- [Resource Reference](resource-reference.md) — all Aether resource types
- [Slice Patterns](slice-patterns.md) — common slice architecture patterns
- [pg-persistence-spec](../specs/pg-persistence-spec.md) — full specification
