# My First Aether Slice

Build, test, and deploy your first slice from scratch.

This tutorial walks you through creating an Aether slice using the JBCT toolchain.
You'll start with a generated project, understand every line of generated code,
modify it to make it your own, and deploy it to a local Forge.

## Prerequisites

| Tool     | Version  | Check            |
|----------|----------|------------------|
| Java     | 25+      | `java --version` |
| Maven    | 3.8+     | `mvn --version`  |
| JBCT CLI | 0.20.0+  | `jbct --version` |
| Aether (Forge) | same release as the JBCT CLI | `aether-forge --help` |

> **Network requirements:** Aether uses QUIC (UDP) for inter-node cluster communication.
> When running a multi-node cluster, ensure UDP ports 8090 (cluster transport) and 8190
> (SWIM failure detection) are open between nodes. For local development with Forge,
> no special configuration is needed. See
> [Networking Requirements](../operators/networking.md) for details.

> **Don't have the JBCT CLI or Forge?** Install both from the GitHub release with the unified installer:
> `curl -fsSL https://raw.githubusercontent.com/pragmaticalabs/pragmatica/main/install.sh | sh`.
> Aether alone (including Forge) is `.../main/aether/install.sh`, the command the [Quick Start](../../../README.md#quick-start) uses.
> Forge always comes from the release; you never build it to follow this guide.

The artifacts a slice project builds against (the slice APIs, the annotation processor and the Maven plugin) are
published to Maven Central. The generated POM references them automatically — no additional
repository configuration needed.

## Step 1: Create Your Slice Project

```bash
jbct init my-first-slice --slice
cd my-first-slice
```

This runs `jbct init` with the `--slice` flag, which generates a complete Aether slice project.
By default it uses `com.example` as the group ID and derives the artifact ID from the directory name.

> **Customizing coordinates:** You can override the defaults:
> ```bash
> jbct init my-first-slice -g org.mycompany -a my-first-slice --slice
> ```

> **Pre-release testing:** To test against a specific pre-release version:
> ```bash
> jbct init my-first-slice --slice --version 0.20.0-SNAPSHOT
> ```

Here's the generated directory tree:

```
my-first-slice/
├── pom.xml                                        # Maven build (Java 25, JBCT plugin)
├── jbct.toml                                      # JBCT formatter/linter config
├── forge.toml                                     # Forge cluster configuration
├── aether.toml                                    # Runtime resource configuration
├── CLAUDE.md                                      # AI agent instructions
├── .gitignore
├── run-forge.sh                                   # Start local Forge server
├── start-postgres.sh                              # Start PostgreSQL container (docker)
├── stop-postgres.sh                               # Stop PostgreSQL container
├── deploy-forge.sh                                # Deploy to local Forge
├── deploy-test.sh                                 # Deploy to test environment
├── deploy-prod.sh                                 # Deploy to production
├── generate-blueprint.sh                          # Generate deployment blueprint
├── schema/
│   └── init.sql                                   # Database initialization script
└── src/
    ├── main/
    │   ├── java/com/example/myfirstslice/
    │   │   └── helloworld/
    │   │       └── HelloWorld.java                # Sample slice (interface + impl)
    │   └── resources/
    │       ├── slices/
    │       │   └── HelloWorld.toml                # Slice runtime config
    │       └── META-INF/dependencies/
    │           └── com.example.myfirstslice.helloworld.HelloWorld
    └── test/
        ├── java/com/example/myfirstslice/
        │   └── helloworld/
        │       └── HelloWorldTest.java            # Unit test
        └── resources/
            └── log4j2-test.xml                    # Test logging config
```

Notice something unusual? There's only **one Java source file** — `HelloWorld.java`
in the `helloworld/` subpackage. Slices are organized in subpackages (matching the
output of `jbct add-slice`). In Aether, the slice interface, request/response types,
error types, factory method, and implementation all live together. This isn't an
accident — it's a deliberate design that keeps related code together and eliminates
scattered files. The generated `HelloWorld` is a starting point that you'll replace
with your own slice in the steps below.

## Step 2: Build and Test

```bash
mvn clean verify
```

This runs the full build pipeline:

1. **Compile** — compiles your source with the slice annotation processor
2. **Annotation processing** — generates the runtime glue that allows the slice to run
   in Aether: a factory class (dependency wiring and resource provisioning), a deployment
   manifest, and HTTP route bindings if `routes.toml` is present
3. **Test** — runs unit tests
4. **Package** — creates implementation JAR
5. **JBCT check** — verifies formatting and linting rules
6. **Slice packaging** — creates separate API and implementation JARs
7. **Blueprint generation** — creates `target/blueprint.toml`
8. **Slice verification** — checks that manifests are well-formed and that Aether runtime
   and slice dependencies use `provided` scope (they're supplied by the runtime, not bundled)

You should see output ending with:

```
[INFO] BUILD SUCCESS
```

After the build, check the generated artifacts:

```bash
ls target/classes/META-INF/slice/
# MyFirstSlice.manifest

ls target/
# my-first-slice-1.0.0-SNAPSHOT.jar
# blueprint.toml
```

### Troubleshooting Build Failures

**`error: invalid source release: 25`**
Your Java version is too old. Aether requires Java 25+. Check with `java --version`.

**`jbct: command not found`**
The JBCT CLI isn't installed or isn't on your PATH. Install it with `mvn dependency:copy` or download from Maven Central.

## Step 3: Understand the Generated Code

Open `src/main/java/com/example/myfirstslice/helloworld/HelloWorld.java` — this is the
generated sample slice. Let's walk through the structure section by section (the tutorial
uses `MyFirstSlice` as the name for the slice you'll build).

### The Full Generated Code

```java
package com.example.myfirstslice;

import org.pragmatica.aether.slice.annotation.Slice;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Verify;

/// MyFirstSlice slice interface.
@Slice
public interface MyFirstSlice {

    /// Request record.
    record Request(String value) {
        public static Result<Request> request(String value) {
            return Verify.ensure(value, Verify.Is::present, ValidationError.emptyValue())
                         .map(Request::new);
        }
    }

    /// Response record.
    record Response(String result) {}

    /// Validation error.
    sealed interface ValidationError extends Cause {
        record EmptyValue() implements ValidationError {
            @Override
            public String message() {
                return "Value cannot be empty";
            }
        }

        static ValidationError emptyValue() {
            return new EmptyValue();
        }
    }

    Promise<Response> process(Request request);

    static MyFirstSlice myFirstSlice() {
        return request -> Promise.success(new Response("Processed: " + request.value()));
    }
}
```

That's a lot to take in. Let's break it down.

### `@Slice` Annotation

```java
@Slice
public interface MyFirstSlice {
```

`@Slice` marks this interface as an Aether slice — a deployable unit of business logic.
The annotation processor reads this at compile time and generates the runtime glue:

- A **factory class** — wires dependencies, provisions resources, and creates slice instances
- A **deployment manifest** — metadata at `META-INF/slice/` for packaging and cluster deployment
- **HTTP route bindings** — if a `routes.toml` is present, generates route classes that map
  HTTP endpoints to slice methods

Everything that defines this slice — its contract, types, errors, and implementation — lives
inside this single interface. This is called the **"single-file slice"** pattern.

### Nested `Request` Record

```java
record Request(String value) {
    public static Result<Request> request(String value) {
        return Verify.ensure(value, Verify.Is::present, ValidationError.emptyValue())
                     .map(Request::new);
    }
}
```

The `Request` record is the input type for your slice. Notice two important things:

1. **The constructor is not used directly.** Instead, callers use the factory method
   `Request.request(value)` which returns `Result<Request>` — not `Request`.

2. **Validation uses the `Verify` API.** `Verify.ensure()` validates the value against a
   predicate (from `Verify.Is`) and produces a failure with a specific `Cause` if the check
   fails. Here, `Verify.Is::present` is a combined check — it rejects null, empty, and
   blank strings in one call. The final `map(Request::new)` constructs the record only when
   the check passes. This is called **"parse, don't validate"**: instead of creating an
   object and checking it later, you ensure it's valid *before* it exists.

**Why not just use the constructor?** Because constructors can't return errors.
A constructor either succeeds or throws an exception. In JBCT, we don't use exceptions
for business errors — we use `Result<T>` to make the possibility of failure explicit
in the type system.

### Nested `Response` Record

```java
record Response(String result) {}
```

The response is simpler — it's always valid by construction (the slice produces it,
so it controls the data). No factory method needed.

### Sealed `ValidationError`

```java
sealed interface ValidationError extends Cause {
    record EmptyValue() implements ValidationError {
        @Override
        public String message() {
            return "Value cannot be empty";
        }
    }

    static ValidationError emptyValue() {
        return new EmptyValue();
    }
}
```

This is how errors are modeled in JBCT — as **sealed interfaces extending `Cause`**, not
as exceptions.

- **`sealed`** means the compiler knows *every possible error variant*. You can't
  accidentally forget to handle one.
- **`extends Cause`** integrates with `Result` and `Promise`. Any `Cause` has convenience
  methods: `cause.result()` creates a `Result.failure(cause)`, and `cause.promise()` creates
  a `Promise.failure(cause)`. You'll see these used instead of calling `Result.failure()`
  or `Promise.failure()` directly.
- **Each variant is a record** with a `message()` method that describes what went wrong.
- **Factory methods** like `emptyValue()` provide clean construction.

**Why not exceptions?** Exceptions are invisible in the type system. A method that throws
`IllegalArgumentException` looks identical to one that doesn't. With sealed `Cause` types,
the errors are explicit — you can see exactly what can go wrong by looking at the type.

### The `process()` Method

```java
Promise<Response> process(Request request);
```

This is the slice's entry point — the method that consumers call. Every slice method must
**return `Promise<T>`** — all operations are async-first. Methods can have any number of
parameters (0, 1, or more). Multi-parameter methods use synthetic request records at the
transport layer. Even if your logic is synchronous today, wrapping it in `Promise` means
it composes with async operations (database queries, other slices) without refactoring.

### Factory Method and Lambda Implementation

```java
static MyFirstSlice myFirstSlice() {
    return request -> Promise.success(new Response("Processed: " + request.value()));
}
```

This is where the implementation lives. Let's unpack the pattern:

- **`static MyFirstSlice myFirstSlice()`** — the factory method follows the JBCT naming
  convention: `TypeName.typeName()` (type name, lowercased first letter). The runtime
  discovers and calls this to create instances.

- **Lambda implementation** — since `MyFirstSlice` has a single abstract method (`process`),
  it's a functional interface. The lambda directly implements that method. This is the
  simplest and preferred form for single-method slices.

- **`Promise.success(response)`** — wraps the result in a successfully resolved `Promise`.

**When your slice needs dependencies**, they become parameters of the factory method:

```java
static MySlice mySlice(SomeDependency dep) {
    return request -> dep.doSomething(request.value());
}
```

**When your slice has multiple methods** (we'll see this in Step 6), lambdas can't work
because they only implement one method. In that case, you switch to an inline record:

```java
static MySlice mySlice(SomeDependency dep) {
    record mySlice(SomeDependency dep) implements MySlice {
        // dep is available as this.dep() or just dep
    }
    return new mySlice(dep);
}
```

## Step 4: Understand the Test

Open `src/test/java/com/example/myfirstslice/MyFirstSliceTest.java`:

```java
package com.example.myfirstslice;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class MyFirstSliceTest {

    private final MyFirstSlice slice = MyFirstSlice.myFirstSlice();

    @Test
    void should_process_request() {
        MyFirstSlice.Request.request("test")
                            .onFailure(Assertions::fail)
                            .onSuccess(request -> slice.process(request)
                                                       .await()
                                                       .onFailure(Assertions::fail)
                                                       .onSuccess(response -> assertThat(response.result()).isEqualTo("Processed: test")));
    }
}
```

Let's trace the flow:

1. **`MyFirstSlice.myFirstSlice()`** — creates an instance via the factory method.
   No `new`, no dependency injection framework — just a method call.

2. **`Request.request("test")`** — creates a validated request. Returns `Result<Request>`.

3. **`.onFailure(Assertions::fail)`** — if validation failed, fail the test.

4. **`.onSuccess(request -> ...)`** — if validation succeeded, call the slice.

5. **`slice.process(request)`** — returns `Promise<Response>`.

6. **`.await()`** — blocks until the `Promise` resolves, returning `Result<Response>`.
   In tests, blocking is fine. In production, you compose `Promise` values with
   `.map()` and `.flatMap()` instead.

7. **`.onSuccess(response -> assertThat(...))`** — verify the response.

## Step 5: Make It Your Own

Let's modify the slice to do something more interesting — a greeting service that takes
a name and a language, validates both, and returns a localized greeting.

### Update the Request

Replace the `Request` record with one that has two fields:

```java
/// Request record.
record Request(String name, String language) {
    private static final java.util.Set<String> SUPPORTED_LANGUAGES =
        java.util.Set.of("en", "es", "fr", "de", "ja");

    public static Result<Request> request(String name, String language) {
        var validName = Verify.ensure(name, Verify.Is::present, ValidationError.emptyName())
                              .map(String::trim);

        var validLanguage = Verify.ensure(language, Verify.Is::present, ValidationError.emptyLanguage())
                                  .flatMap(lang -> Verify.ensure(lang, SUPPORTED_LANGUAGES::contains,
                                                                 ValidationError.unsupportedLanguage(lang)));

        return Result.all(validName, validLanguage)
                     .map(Request::new);
    }
}
```

Notice how multi-field validation works: each field is validated independently into its
own `Result` using `Verify.Is::present` (null + blank in one check), then combined at the
end with `Result.all()` which collects all errors. The language field adds an extra `flatMap`
step to verify it's in the supported set. If any check fails, the overall result is a failure.

### Update the Response

```java
/// Response record.
record Response(String greeting, String language) {}
```

### Add Error Variants

Replace the `ValidationError` with more variants:

```java
/// Validation error.
sealed interface ValidationError extends Cause {
    record EmptyName() implements ValidationError {
        @Override
        public String message() {
            return "Name cannot be empty";
        }
    }

    record EmptyLanguage() implements ValidationError {
        @Override
        public String message() {
            return "Language cannot be empty";
        }
    }

    record UnsupportedLanguage(String language) implements ValidationError {
        @Override
        public String message() {
            return "Unsupported language: " + language;
        }
    }

    static ValidationError emptyName() {
        return new EmptyName();
    }

    static ValidationError emptyLanguage() {
        return new EmptyLanguage();
    }

    static ValidationError unsupportedLanguage(String language) {
        return new UnsupportedLanguage(language);
    }
}
```

### Update the Implementation

```java
private static String greetingFor(String name, String language) {
    return switch (language) {
        case "en" -> "Hello, " + name + "!";
        case "es" -> "Hola, " + name + "!";
        case "fr" -> "Bonjour, " + name + "!";
        case "de" -> "Hallo, " + name + "!";
        case "ja" -> "Konnichiwa, " + name + "!";
        default -> "Hello, " + name + "!";
    };
}

static MyFirstSlice myFirstSlice() {
    return request -> Promise.success(new Response(greetingFor(request.name(), 
                                                               request.language()),
                                                   request.language()));
}
```

Notice how `greetingFor` is extracted as a pure Condition function (one `switch`, one pattern),
while the factory lambda remains a Leaf (wraps the result in a `Promise`). This follows the
JBCT rule: **one structural pattern per function**.

### Update the Test

Replace the test to cover the new functionality:

```java
class MyFirstSliceTest {

    private final MyFirstSlice slice = MyFirstSlice.myFirstSlice();

    @Test
    void process_validEnglishRequest_returnsEnglishGreeting() {
        Request.request("Alice", "en")
               .onFailure(Assertions::fail)
               .onSuccess(request -> slice.process(request)
                                          .await()
                                          .onFailure(Assertions::fail)
                                          .onSuccess(response -> {
                                              assertThat(response.greeting()).isEqualTo("Hello, Alice!");
                                              assertThat(response.language()).isEqualTo("en");
                                          }));
    }

    @Test
    void process_validSpanishRequest_returnsSpanishGreeting() {
        Request.request("Carlos", "es")
               .onFailure(Assertions::fail)
                .onSuccess(request -> slice.process(request)
                                           .await()
                                           .onFailure(Assertions::fail)
                                           .onSuccess(response -> assertThat(response.greeting()).isEqualTo("Hola, Carlos!")));
    }

    @Test
    void request_emptyName_returnsFailure() {
        var result = MyFirstSlice.Request.request("", "en");
        assertThat(result.isFailure()).isTrue();
    }

    @Test
    void request_unsupportedLanguage_returnsFailure() {
        var result = MyFirstSlice.Request.request("Alice", "xx");
        assertThat(result.isFailure()).isTrue();
    }
}
```

### Rebuild

```bash
mvn clean verify
```

All tests should pass, and JBCT formatting/linting should be clean.

## Step 6: Add a Second Method

Slices can have multiple methods. Let's add a `status()` method that returns
information about supported languages.

Add a second request/response pair and method to `MyFirstSlice.java`:

```java
/// Status request (zero-param methods use Unit at transport layer, but a request record
/// is still useful for validation or future parameter additions).
record StatusRequest() {
    public static Result<StatusRequest> statusRequest() {
        return Result.success(new StatusRequest());
    }
}

/// Status response.
record StatusResponse(java.util.List<String> supportedLanguages, int totalLanguages) {}
```

Add the method declaration alongside `process()`:

```java
Promise<StatusResponse> status(StatusRequest request);
```

Now update the factory method. Since the slice has **two methods**, we can no longer use
a lambda — lambdas implement exactly one method. Instead, we switch to an **inline record**:

```java
static MyFirstSlice myFirstSlice() {
    record myFirstSlice() implements MyFirstSlice {
        private static final java.util.List<String> LANGUAGES =
            java.util.List.of("en", "es", "fr", "de", "ja");

        @Override
        public Promise<Response> process(Request request) {
            return Promise.success(new Response(greetingFor(request.name(), 
                                                            request.language()),
                                                request.language()));
        }

        @Override
        public Promise<StatusResponse> status(StatusRequest request) {
            return Promise.success(new StatusResponse(LANGUAGES, LANGUAGES.size()));
        }
    }
    return new myFirstSlice();
}
```

The inline record pattern keeps the implementation private to the factory method — no one
can instantiate it directly. The lowercase name matches the factory method name, making it
clear this is the factory's implementation detail.

Rebuild:

```bash
mvn clean verify
```

After the build, check the manifest:

```bash
cat target/classes/META-INF/slice/MyFirstSlice.manifest
```

The manifest now lists both `process` and `status` methods — the annotation processor
automatically discovered the new method.

## Step 7: Expose via HTTP

Slices communicate over Aether's internal protocol. To expose your slice as an HTTP API,
add a `routes.toml` file that maps HTTP endpoints to slice methods. The annotation processor
reads this file at compile time and generates type-safe route bindings — no hand-written
controllers or servlet code.

### Create `routes.toml`

Create `src/main/resources/routes.toml`:

```toml
prefix = "/api/v1/greetings"

[routes]
process = "POST /"
status  = "GET /status"

[errors]
default = 500
HTTP_400 = ["*Empty*", "*Unsupported*"]
```

Three sections:

- **`prefix`** — a common URL prefix applied to all routes. Here, every endpoint starts
  with `/api/v1/greetings`.

- **`[routes]`** — maps slice method names to HTTP endpoints using a compact DSL.
  The key (`process`, `status`) must exactly match a method declared in the `@Slice` interface.
  The value describes the HTTP method and path.

- **`[errors]`** — maps your `Cause` types to HTTP status codes using glob patterns.
  `"*Empty*"` matches any error type whose name contains "Empty" (like `EmptyName` or
  `EmptyLanguage`). `"*Unsupported*"` matches `UnsupportedLanguage`. Everything else
  falls through to `default = 500`.

### Route DSL

The route DSL format is:

```
METHOD /path/{param:Type}?queryParam:Type&anotherQuery
```

**Path parameters** use `{name}` or `{name:Type}`:

```toml
getUser    = "GET /{id:Long}"
getByName  = "GET /{name}"              # defaults to String
getItem    = "GET /orders/{orderId:Long}/items/{itemId:Long}"
```

**Query parameters** appear after `?`, separated by `&`:

```toml
search = "GET /search?query&limit:Integer&offset:Integer"
```

Query parameters are always optional — they arrive as `Option<T>` in the generated code.

**Body** is implicit for POST, PUT, and PATCH methods — the request record is deserialized
from the JSON body automatically.

**Supported types:** `String` (default), `Integer`, `Long`, `Double`, `Float`, `Boolean`,
`BigDecimal`, `LocalDate`, `LocalDateTime`, `LocalTime`, `OffsetDateTime`, `Duration`.

**Success status** is declared with an inline-table route and `status`. The allowed set is
`200`, `201`, `202` and `204`; `203`, `205`, `206` and any other value fail the build.
`204` is valid only when the method returns `Unit`:

```toml
accept = { route = "POST /jobs", status = 202 }
```

**Location header** is declared with `location`, a template whose `{field}` placeholders name
components of the result record (an `Option` result is read inside). Each field is rendered as
one percent-encoded path segment. A `201` with no `location` sends no header:

```toml
create = { route = "POST /articles", status = 201, location = "/articles/{slug}" }
```

**Defaults:** a method returning `Unit` answers `204` with no body (or the declared status),
an empty `Option` answers `404`, and a `null` success value is a bug answered `500`.

### Error Mapping

The `[errors]` section uses glob patterns to match `Cause` type names to HTTP status codes:

```toml
[errors]
default = 500
HTTP_404 = ["*NotFound*", "*Missing*"]
HTTP_400 = ["*Invalid*", "*Empty*", "*Unsupported*"]
HTTP_409 = ["*Duplicate*", "*AlreadyExists*"]
```

Patterns support `*` wildcards: `*Suffix`, `Prefix*`, `*Contains*`, or `ExactMatch`.
For ambiguous types that match multiple patterns, add an explicit override:

```toml
[errors.explicit]
SomeAmbiguousType = 404
```

Explicit mappings take priority over pattern matches.

### What Gets Generated

Rebuild with `mvn clean verify`. The annotation processor now generates a
`MyFirstSliceRoutes` class alongside the factory. This class:

- Implements `RouteSource` — providing HTTP route definitions to the runtime
- Maps each route to the corresponding slice method with type-safe parameter extraction
- Generates an `ErrorMapper` function — a `switch` expression that converts your sealed
  `Cause` types to HTTP error responses with the configured status codes

For our two routes, the generated code creates:

- `POST /api/v1/greetings` → deserializes JSON body as `Request`, calls `process()`
- `GET /api/v1/greetings/status` → calls `status()` with an empty `StatusRequest`

Error responses follow the pattern mapping:

| Error Type | HTTP Status | Pattern |
|------------|-------------|---------|
| `EmptyName` | 400 | `*Empty*` |
| `EmptyLanguage` | 400 | `*Empty*` |
| `UnsupportedLanguage` | 400 | `*Unsupported*` |
| Everything else | 500 | `default` |

A cause that implements `Cause.Transient` and that no explicit mapping claims answers **503** instead of
the `default` 500, so a client can tell a retryable condition from a server fault (#1737). No
`Retry-After` header is set.

**503 means "transient, retry later" — it does NOT mean "not executed".** `Cause.Transient` covers
refusals that happen before execution (e.g. a stream partition not yet promoted on this node) and also
timeouts where the call may already have run: a slice invocation `TimeoutError`, an `HttpClient` or JDBC
timeout, `CoreError.Timeout`. A client that retries a 503 on a **non-idempotent** operation can repeat
its effect. Retry such calls only with an idempotency key or server-side dedup, or only for refusals the
API documents as pre-execution. `PublishOutcomeUnknown` stays 500 precisely because its outcome is
unknown and it is not retry-safe without a message ID.

**Entity owner-forward refusals (#1973): two different 503s, told apart by the body.** A durable-entity operation on a node that
is not the key's owner is forwarded to the owner. Both of these answer **503** (they are `Cause.Transient`):

| Cause | Body says | Guarantee |
|-------|-----------|-----------|
| `EntityOwnerForward.ForwardNotSent` | "refused at send ... the owner was never reached and nothing was applied; safe to retry" (also "request budget exhausted — the command was never sent") | The command **never left this node** (the transport refused the send, or the caller's budget was already spent): nothing was applied, a retry is safe. |
| `EntityOwnerForward.ForwardTimedOut` | "timed out after the send — outcome unknown: the owner may have applied the command ... retry only an idempotent operation" | The command **was sent** and no answer came in time: the owner may or may not have applied it. A blind retry of a non-idempotent command can repeat its effect. |

`ForwardNotSent` is the only one a client or harness may retry blindly; the 02w harness allow-lists exactly that failure type. A slice that
reports causes as data (the test fixture does) shows them as `failureType` `ForwardNotSent` / `ForwardTimedOut`.

Which mapping wins: an explicit mapping to a status **other than 500** is kept. An explicit `500`
mapping of a transient cause still answers 503, because the runtime cannot tell an explicit 500 from the
generated `default` 500. A failure that is not classified transient (including a transient cause hidden
under a non-transient wrapper) stays 500.

### Inheriting Common Configuration

If multiple slices share error mappings or a common prefix, create a
`src/main/resources/routes-base.toml`:

```toml
[errors]
default = 500
HTTP_404 = ["*NotFound*"]
HTTP_400 = ["*Invalid*"]
```

Each slice's `routes.toml` inherits from the base and can override or extend it.
Child settings take precedence over parent settings.

### JSON Field Naming

Request and response fields are named as their record components are declared. To use another convention, declare
it in `routes.toml` (or `routes-base.toml`):

```toml
[json]
naming = "snake_case"   # as_declared (default) | snake_case | kebab_case | pascal_case
```

Naming is compiled into the slice. The JSON options that can change at deploy time (unknown-field refusal, empty
`Option` handling, limits, generated codecs or Jackson) live in the slice's `[json]` configuration section; see
[JSON Codec Settings](resource-reference.md#json-codec-settings-json).

## Step 8: Add Database Persistence

Aether provisions infrastructure resources — databases, HTTP clients, caches — through a
compile-time mechanism called **resource qualifiers**. You define a small annotation that says
"I need *this type* of resource, configured from *this section*," and the annotation processor
generates the wiring. The runtime provisions the resource, caches it, and injects it into your
slice factory. No dependency injection framework, no runtime reflection.

Let's extend the greeting service to persist every greeting to an H2 database.

### Define a Resource Qualifier

Create a new annotation in your slice source — it can live in `MyFirstSlice.java` alongside
everything else, or in a separate file if you prefer:

```java
import org.pragmatica.aether.slice.annotation.ResourceQualifier;
import org.pragmatica.aether.resource.db.SqlConnector;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

@ResourceQualifier(type = SqlConnector.class, config = "database.greetings")
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.PARAMETER)
@interface GreetingDb {}
```

This is a **meta-annotation** pattern. `@ResourceQualifier` is never placed on parameters
directly — instead, you create a custom annotation (here `@GreetingDb`) that carries the
qualifier metadata:

- **`type`** — the resource interface to provision (`SqlConnector.class`)
- **`config`** — the configuration section in `aether.toml` that holds the connection details
  (`"database.greetings"`)

The annotation processor detects `@ResourceQualifier` on your custom annotation and
generates a `ctx.resources().provide(SqlConnector.class, "database.greetings")` call
in the factory.

> **Built-in convenience:** Aether ships a `@Sql` annotation that points to the
> top-level `"database"` config section — useful for slices with a single database.
> Custom qualifiers like `@GreetingDb` let you target specific config sections when you
> need multiple databases or want descriptive naming.

### Add the Dependency

Update the factory method to accept the annotated `SqlConnector`:

```java
static MyFirstSlice myFirstSlice(@GreetingDb SqlConnector db) {
    record myFirstSlice(SqlConnector db) implements MyFirstSlice {
        // ...
    }
    return new myFirstSlice(db);
}
```

The `@GreetingDb` annotation tells the annotation processor that this parameter is a
resource dependency, not a slice dependency. The generated factory will provision the
`SqlConnector` before creating the slice instance.

### Update the Implementation

Use the connector to save each greeting:

```java
private static String greetingFor(String name, String language) {
    return switch (language) {
        case "en" -> "Hello, " + name + "!";
        case "es" -> "Hola, " + name + "!";
        case "fr" -> "Bonjour, " + name + "!";
        case "de" -> "Hallo, " + name + "!";
        case "ja" -> "Konnichiwa, " + name + "!";
        default -> "Hello, " + name + "!";
    };
}

static MyFirstSlice myFirstSlice(@GreetingDb SqlConnector db) {
    record myFirstSlice(SqlConnector db) implements MyFirstSlice {
        private static final java.util.List<String> LANGUAGES =
            java.util.List.of("en", "es", "fr", "de", "ja");

        @Override
        public Promise<Response> process(Request request) {
            var greeting = greetingFor(request.name(), request.language());

            return db.update(
                "INSERT INTO greetings (name, language, greeting) VALUES (?, ?, ?)",
                request.name(), request.language(), greeting
            ).map(_ -> new Response(greeting, request.language()));
        }

        @Override
        public Promise<StatusResponse> status(StatusRequest request) {
            return Promise.success(new StatusResponse(LANGUAGES, LANGUAGES.size()));
        }
    }
    return new myFirstSlice(db);
}
```

The `db.update()` method returns `Promise<Integer>` (affected row count). We chain
`.map()` to discard the count and return the response. If the insert fails, the
`Promise` carries the failure automatically — no try/catch needed.

### Configure the Database

The runtime reads database configuration from `aether.toml`, under the section path
specified in your qualifier — `database.greetings` in our case:

```toml
[database.greetings]
jdbc_url = "jdbc:h2:mem:greetings;DB_CLOSE_DELAY=-1"
username = "sa"
password = ""

[database.greetings.pool]
min_connections = 1
max_connections = 5
```

The config maps to a `DatabaseConnectorConfig` record. The runtime uses Java SPI to discover
the appropriate `ResourceFactory` — `JdbcSqlConnectorFactory` for JDBC (backed by
HikariCP), `AsyncSqlConnectorFactory` for postgres-async — and provisions the connector.
The result is cached: identical `(type, config)` pairs always return the same instance.

### How Resource Provisioning Works

The `@ResourceQualifier` pattern is not specific to databases. It works for **any**
infrastructure resource:

```java
// HTTP client for an external API
@ResourceQualifier(type = HttpClient.class, config = "http.payment-gateway")
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.PARAMETER)
@interface PaymentGateway {}

// Another database for analytics
@ResourceQualifier(type = SqlConnector.class, config = "database.analytics")
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.PARAMETER)
@interface AnalyticsDb {}
```

The flow is always the same:

1. **Define** a qualifier annotation with `@ResourceQualifier(type, config)`
2. **Annotate** a factory method parameter with it
3. **Configure** the resource in `aether.toml` under the matching section
4. The annotation processor **generates** the provisioning call at compile time
5. The runtime **provisions, caches, and injects** the resource at startup

This keeps infrastructure out of your business logic — the slice sees a `SqlConnector`
or `HttpClient` interface, never a connection pool or HTTP library.

## Step 9: Deploy to Forge

Forge is the Aether development server. It reads slices from your local Maven repository
and runs them.

### Install to Local Repository

```bash
./deploy-forge.sh
```

This script runs `mvn clean install -DskipTests`, which installs your slice JARs
to `~/.m2/repository`.

### Generate Blueprint

```bash
./generate-blueprint.sh
```

This generates `target/blueprint.toml` — the deployment descriptor:

```toml
id = "com.example:my-first-slice:1.0.0-SNAPSHOT"

[[slices]]
artifact = "com.example:my-first-slice:1.0.0-SNAPSHOT"
instances = 3
```

The `instances = 3` comes from `src/main/resources/slices/MyFirstSlice.toml`.

### Start Forge

```bash
./run-forge.sh
```

This starts the Aether Forge development server. Its REST API is available at `http://localhost:8888`.

If Forge is running with `repositories=["local"]`, it automatically picks up the slice.
Your slice is now live and can be called through the Forge API.

## Per-Route Security

Add a `[security]` section to your `routes.toml` to control authentication per route:

```toml
prefix = "/api/v1/urls"

[security]
default = "authenticated"
override_policy = "strengthen_only"

[routes]
resolve = ["GET /{shortCode}", "public"]           # No auth needed
shorten = "POST /"                                   # Uses default: authenticated
adminReset = ["POST /admin/reset", "role:admin"]    # Requires admin role
health = ["GET /health", "public"]                   # Health check, no auth
```

Routes can be:
- **String** (uses default security): `shorten = "POST /"`
- **Array** (explicit security): `resolve = ["GET /{shortCode}", "public"]`

Security levels: `public`, `optional`, `authenticated`, `role:<name>`.

**`optional` -- authenticate if a credential is presented** (#2946; the name is a guess pending review). Use it for a
route that serves everyone but personalises for a signed-in caller (a feed with a `following` flag):

| Request | Outcome |
|---|---|
| no credential (`Authorization` / `X-API-Key` header absent) | served anonymously: the slice's `SecurityContext` parameter is the empty context (`isAuthenticated() == false`) |
| a credential header that is present but fails validation (bare `Bearer`, empty value, unknown scheme, empty `X-API-Key`, malformed, expired, bad signature, wrong `alg`, wrong issuer/audience, unknown key) | `401` with `WWW-Authenticate: <first auth_schemes entry> realm="Aether", error="invalid_token"` -- never downgraded to anonymous |
| a valid credential | served; the slice's `Principal` / `SecurityContext` parameters carry the validated identity |

`public` is unchanged: it never reads a credential, so a bad token on a `public` route is ignored. `authenticated`
and `role:<name>` are unchanged: a missing credential is still `401`. Under `security_mode = "none"` (and `jwt`
without a `jwks_url`) there is nothing to validate a credential against, so an `optional` route is served anonymously
and any credential is ignored. A security override to `optional` is subject to `strengthen_only` like `public`: it
cannot be applied to an undeclared route, and `public` cannot replace `optional`. A JWT 503 (key-set fetch failure)
is still a 503 on an `optional` route.

The `[security]` section is optional. A route with no `[security]` section at all does **not**
default to `public` (#763) -- it inherits the app HTTP server's global `security_mode` (see
"Securing Your Endpoints" below), the same as an authenticated route with no per-route override.
Only an explicit `"public"` -- via `default = "public"` or a per-route `["...", "public"]` array --
bypasses the global policy for that route.

> **Action required if you run `api-key` or `jwt` mode today.** Before this change, a route with
> no `[security]` section answered `200` unauthenticated -- it was silently treated as `public`.
> After upgrading, the same route answers `401`/`403`, because it now inherits the global
> `security_mode` instead. This affects any deployment where `security_mode` is `api-key` or `jwt`
> (the default is `api-key` -- see "Securing Your Endpoints") and at least one slice's `routes.toml`
> has no `[security]` section. As of this release, 16 non-test `routes.toml` files in this repo are
> in that state, all under `examples/` and `aether/e2e-tests/`. **Remedy:** add
> `[security]` / `default = "public"` to any `routes.toml` whose routes should stay open. Deployments
> running `security_mode = "none"` are unaffected -- that mode does not enforce any policy either
> way.
>
> **The trigger is rebuilding your slice with the new `jbct/slice-processor`, not upgrading the
> node runtime.** `.withSecurity(...)` is codegen output baked into your slice's generated Java
> source at *compile* time -- the node reads it from your already-compiled JAR, it never
> re-parses your `routes.toml` at deploy time. Upgrading only the aether-node runtime and
> redeploying an OLD, already-built slice JAR changes nothing: that JAR still carries the old
> `SecurityPolicy.publicRoute()` literal from whichever processor version built it, and stays
> silently public exactly as before. The behavior only flips the moment you **recompile that slice
> against this (or a later) processor version** -- a `mvn clean package` (or your build's
> equivalent) that regenerates `*Routes.java` -- and then deploy the resulting JAR. Two separate
> moments; only the second is under your control at your own schedule, and only the second is
> where this note's "action required" applies.

The `override_policy` controls what operators can change at deploy time via blueprint.toml:
- **`strengthen_only`** (default) -- operators can only make routes more restrictive. On a route
  with no `[security]` section, strength is not comparable (what it enforces is the global
  `security_mode`), so only the direction is judged: an override to `public` is refused, any other
  override is applied. Note that an accepted override governs requests arriving at OTHER nodes; on the
  node hosting the route the local check still uses the route's declared policy. Declare `[security]`
  in `routes.toml` rather than relying on an override alone. See the
  [Management API reference](../reference/management-api.md#undeclared-routes) for the scope limit and
  the residuals this leaves open.
- **`full`** -- operators can change security in any direction
- **`none`** -- no overrides allowed

See the [Management API reference](../reference/management-api.md#security-overrides)
for full details on operator security overrides.

## Injected Parameters

A slice method that is served over HTTP can ask the route for values taken from the request itself, by
declaring a parameter of one of these types. The route supplies it; it is never bound from the path, query or
body, and it does not count as the method's request record.

| Parameter type | Supplied value |
|---|---|
| `Principal` (`org.pragmatica.aether.http.handler.security`) | the authenticated caller |
| `SecurityContext` (same package) | the caller's full security context |
| `RequestHeaders` (`org.pragmatica.aether.http.handler`) | the headers of the request that reached the route |

```java
@Slice
public interface UrlShortener {
    // Path/query/body bound into the record; headers supplied by the route.
    Promise<ShortUrl> resolve(RequestHeaders headers, ResolveRequest request);
}
```

```java
private Promise<ShortUrl> traced(RequestHeaders headers, ResolveRequest request) {
    var traceId = headers.first("x-trace-id").or("none");   // Option<String>
    var accepts = headers.all("accept");                    // List<String>, every value in arrival order
    ...
}
```

- `first(name)` answers an `Option<String>`: empty when the request did not carry the header.
  `all(name)` answers every value of a repeated header, in arrival order, and an empty list when absent.
- A comma-joined header value is kept as ONE value and is never split: `Accept: a/1, b/2` is the single value
  `a/1, b/2`. `all(name)` returns repeated header lines as separate entries, in order.
- `toString()` keeps the names and prints `<redacted>` for the values of `Authorization`, `Proxy-Authorization`,
  `Cookie` and `Set-Cookie`, so logging a `RequestHeaders` does not leak credentials. The accessors still return the
  real values.
- Names are case-insensitive (RFC 9110 section 5.1); `X-Trace-Id` and `x-trace-id` are the same header.
  `RequestHeaders` is immutable.
- The parameter may stand anywhere in the parameter list and may be combined with `Principal` /
  `SecurityContext`. With any injected parameter the method takes at most one other parameter, its request
  record; the build refuses a method with two or more.
- The same declaration works on Aether and on Terra: both serve a slice through the same generated routes.
- **Headers exist at the HTTP edge only.** The route hands them to the method directly from the request it is
  serving. Nothing carries them across a slice-to-slice call: when another slice calls a method that declares
  `RequestHeaders`, that caller supplies the `RequestHeaders` argument like any other, and nothing is added on its
  behalf. A slice that must pass the headers on does so explicitly. A `null` `RequestHeaders` argument on such a
  call is sent as empty headers by the generated proxy rather than failing.

### The caller across slice-to-slice calls

A `SecurityContext` parameter is the caller's identity on every hop, not only at the edge:

- **At the edge** the generated route passes the context the edge validated for this request (and, for a `Principal`
  parameter, its principal) straight into the method. It is taken from the request, never from ambient state, so a
  body decode or any other asynchronous step before the handler cannot lose it. An unauthenticated request gets the
  anonymous context.
- **Across a slice-to-slice call** to a method that declares `SecurityContext`, the caller passes its context as the
  argument, as with any parameter. The generated proxy does not put it in the payload: it travels beside the payload, on
  the invoke message, exactly as the edge validated it (principal, roles, claims). The receiving method gets it in its
  `SecurityContext` parameter, and a `Principal` parameter beside it gets its principal. An unauthenticated or absent
  context travels as "no identity" and arrives as the anonymous context, never as a stand-in principal or a default
  role.
- **Identity, never authorization.** The receiving node's route security never reads a propagated context; it only
  ever authorizes the HTTP requests it serves itself. Treat the context as who is calling, for slice logic and audit.
- A method that declares a `Principal` and no `SecurityContext` receives its `Principal` as an ordinary argument on a
  slice-to-slice call: the caller holds only a principal there, so there is no validated context to carry.
- `SecurityContext.toString()` prints claim names but not claim values, so logging a context does not leak a token.

## Securing Your Endpoints

The app HTTP server defaults to `api-key` mode when `security_mode` is omitted from `aether.toml`
(issue #290, "secure by default"). If no key is provisioned, the first elected leader generates one
random ADMIN key on first startup and prints it once, prominently, to its log:

- **`api-key`** -- authenticate via `X-API-Key` header, reuses management API keys (**default**)
- **`jwt`** -- authenticate via `Authorization: Bearer` header with JWKS validation (RS256/ES256), or with a shared secret
  when `jwt_algorithm = "HS256"` (secret in `AETHER_JWT_SECRET`); `[app-http] auth_schemes`
  (default `["Bearer"]`) names the accepted schemes, matched case-insensitively, and the `401` challenge names the first.
  Forge honours this mode too: see [Application HTTP security](forge-guide.md#application-http-security-aethertoml)
- **`none`** -- no authentication; must be set explicitly, dev/eval only, never for anything
  reachable over an untrusted network (Forge/Ember's in-JVM dev harness hardcodes this for local
  iteration, which is a separate, unrelated default from a real node's `aether.toml`)

Example with API key security:

```toml
[app-http]
enabled = true
security_mode = "api-key"
api_keys = ["my-dev-key"]
```

You can also configure `max_request_size` (default `10MB`, accepts `KB`/`MB`/`GB` units)
to limit request body sizes. Multipart file uploads are supported.

See the [Management API reference](../reference/management-api.md#app-http-security)
for full security configuration details.

## Step 10: What's Next?

You've built, tested, modified, deployed, and connected an Aether slice to infrastructure.
Here's where to go next:

- **[Resource Reference](resource-reference.md)** — adding dependencies on other slices,
  resource provisioning and configuration
- **[Slice Patterns](slice-patterns.md)** — advanced patterns for real-world slices
- **[Testing Slices](testing-slices.md)** — unit testing, integration testing, mocking dependencies
- **[Forge Guide](forge-guide.md)** — running Forge, load testing
- **[Troubleshooting](troubleshooting.md)** — common errors and their solutions
- **Add more slices** — use `jbct add-slice Analytics` to scaffold a new slice into this project
- **Add pub-sub events** — use `jbct add-event order-placed` to generate event annotations and config

## Quick Reference

### JBCT Patterns Used in This Tutorial

| Pattern                              | Where                                               | Why                                                    |
|--------------------------------------|-----------------------------------------------------|--------------------------------------------------------|
| Parse, don't validate                | `Request.request()` uses `Verify.ensure()`          | Invalid objects can never exist                        |
| Verify API                           | `Verify.ensure(value, Verify.Is::present, cause)`   | Declarative validation with typed errors               |
| Sealed error types                   | `ValidationError extends Cause`                     | Compiler-checked exhaustive error handling             |
| `cause.result()` / `cause.promise()` | Error conversion                                    | Idiomatic `Cause` → `Result`/`Promise` conversion      |
| Factory method naming                | `MyFirstSlice.myFirstSlice()`                       | Convention: `TypeName.typeName()`                      |
| Lambda implementation                | `return request -> Promise.success(...)`            | Simplest form for single-method slices                 |
| Inline record                        | `record mySlice() implements MySlice`               | Required for multi-method slices or dependency capture |
| Promise return types                 | `Promise<Response>`                                 | Async-first, composable                                |
| Nested types                         | Request, Response, ValidationError inside interface | Cohesion — everything about this slice lives together  |
| Declarative HTTP routing             | `routes.toml` maps endpoints to slice methods       | No hand-written controllers; compile-time generation   |
| Error-to-HTTP mapping                | `[errors]` section with glob patterns               | Sealed `Cause` types map to HTTP status codes          |
| Resource qualifiers                  | `@ResourceQualifier(type, config)` meta-annotation  | Compile-time provisioning of databases, HTTP clients   |
| Dependency capture                   | `record mySlice(SqlConnector db)`                   | Inline record captures injected resources              |

### Common Commands

```bash
mvn clean verify              # Build + test + lint
mvn compile                   # Compile only (fast iteration)
./deploy-forge.sh             # Install to local Maven repo
./generate-blueprint.sh       # Generate deployment blueprint
jbct format .                 # Auto-format source code
jbct lint .                   # Check for lint violations
jbct add-slice Analytics      # Add a new slice to this project
```
