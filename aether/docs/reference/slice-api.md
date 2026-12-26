# Slice Reference

Complete reference for annotations, generated artifacts, manifest formats, and CLI commands.

## @Slice Annotation

```java
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.SOURCE)
public @interface Slice {}
```

### Requirements

The annotated interface must:

1. **Be a public interface**
2. **Have a static factory method** that returns one of:
   - The interface type directly (`T`)
   - `Result<T>` — for validation during construction
   - `Option<T>` — for conditional construction
   - `Promise<T>` — for async construction
3. **All non-static, non-default methods** must:
   - Return `Promise<T>` where `T` is the response type

### Valid Examples

```java
@Slice
public interface OrderService {
    // API methods - will be included in generated API interface
    Promise<OrderResult> placeOrder(PlaceOrderRequest request);
    Promise<OrderStatus> getStatus(StatusRequest request);

    // Factory method returning direct type - not included in API, used for wiring
    static OrderService orderService(InventoryService inventory) {
        return OrderServiceImpl.orderServiceImpl(inventory);
    }

    // Default methods - not included in API
    default Promise<OrderResult> placeOrderWithDefaults(String customerId) {
        return placeOrder(new PlaceOrderRequest(customerId, List.of(), null));
    }
}

// Factory returning Result<T> - validation during construction
@Slice
public interface ValidatedService {
    Promise<Response> process(Request request);

    static Result<ValidatedService> validatedService(Config config) {
        return config.validate().map(ValidatedServiceImpl::new);
    }
}

// Factory returning Promise<T> - async initialization
@Slice
public interface AsyncService {
    Promise<Response> query(QueryRequest request);

    static Promise<AsyncService> asyncService(@PrimaryDb DatabaseConnector db) {
        return db.connect().map(conn -> new AsyncServiceImpl(conn));
    }
}
```

### Invalid Examples

```java
// Missing factory method
@Slice
public interface BadService {
    Promise<String> doSomething(Request r);
}

// Factory returns wrong type
@Slice
public interface BadService {
    Promise<String> doSomething(Request r);
    static OtherService factory() { return OtherServiceImpl.otherServiceImpl(); }
}

// Method doesn't return Promise
@Slice
public interface BadService {
    String doSomething(Request r);  // Must return Promise<T>
    static BadService factory() { return BadServiceImpl.badServiceImpl(); }
}

// Overloaded methods
@Slice
public interface BadService {
    Promise<String> doSomething(String a);
    Promise<String> doSomething(int b);  // Overloads are rejected at compile time
    static BadService factory() { return BadServiceImpl.badServiceImpl(); }
}
```

### Types in Signatures and Records

A slice signature and the records it reaches travel between nodes, so each type needs a codec on the receiving node.

| Use | Types |
|-----|-------|
| Java language | primitives and their boxes, `String`, `byte[]`, your own `enum`, records and sealed interfaces |
| Numbers | `java.math.BigInteger`, `java.math.BigDecimal` |
| Time | `Instant`, `LocalDate`, `LocalTime`, `LocalDateTime`, `OffsetDateTime`, `ZonedDateTime`, `ZoneId`, `ZoneOffset`, `Duration`, `Period` (all in `java.time`) |
| Identifiers and locale | `java.util.UUID`, `java.net.URI`, `java.util.Locale`, `java.util.Currency` |
| Containers | `java.util.List`, `Set`, `Map`, `org.pragmatica.lang.Option`, `Result`, `Unit` |

The sending node refuses a `Locale` that its language tag cannot carry, and a `URI` whose string does not read back
equal (such as a relativized `b:c`). The receiving node refuses a `Set` or `Map` that holds fewer elements or keys on
arrival than were sent, which happens when two of them arrive equal. A `String` with an unpaired surrogate arrives with
`?` in its place, and a `java.net.InetSocketAddress` arrives unresolved (below); every other `String` arrives equal.

These have no codec on purpose. Declare the replacement:

| Not supported | Declare |
|---------------|---------|
| `java.util.Date`, `java.sql.Timestamp` | `java.time.Instant` |
| `java.util.Optional`, `OptionalInt`, `OptionalLong`, `OptionalDouble` | `org.pragmatica.lang.Option` |
| `java.net.URL` (its `equals` resolves host names) | `java.net.URI` |
| `java.net.InetAddress` | `String` |

A `java.net.InetSocketAddress` arrives unresolved, so not equal to a resolved one that was sent: send the host and the
port instead (the build warns).

The build warns for a type without a codec that a signature names or reaches, and names the type and the path to it.
It does not warn for:

- `Object`, an unbounded `?` and a method's own type variable;
- `Patch<T>`, which is not covered and has no codec;
- an interface or abstract class that a supported type implements, such as `Number`, `CharSequence` or `Collection`: a
  value crosses only if its class is supported;
- interfaces and abstract classes from `org.pragmatica` packages, such as `Cause`;
- your own types, and `org.pragmatica` ones, that a signature names directly: the slice fails to load if the node has no
  codec for a concrete class, and an interface or abstract class is not checked;
- `SecurityContext` and `Principal` parameters, which do not travel.

Declare a collection as `List`, `Set` or `Map`. A subtype (`ArrayList`, `TreeMap`, `SortedSet`, your own subclass) is
written by the interface's codec and read back as its value, so a call that crosses nodes fails. The build warns and
names the type and the path to it.

## @ResourceQualifier Meta-Annotation

```java
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.ANNOTATION_TYPE)
public @interface ResourceQualifier {
    Class<?> type();    // Resource interface class
    String config();    // Config section path in aether.toml
}
```

### Creating Custom Qualifiers

Define annotations that bind a resource type to a configuration section:

```java
@ResourceQualifier(type = DatabaseConnector.class, config = "database.primary")
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.PARAMETER)
public @interface PrimaryDb {}

@ResourceQualifier(type = HttpClient.class, config = "http.external")
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.PARAMETER)
public @interface ExternalHttp {}
```

### Usage in Slice Factory

```java
@Slice
public interface OrderRepository {
    Promise<Order> findOrder(FindOrderRequest request);

    static OrderRepository orderRepository(
            @PrimaryDb DatabaseConnector db,
            InventoryService inventory) {
        return new orderRepository(db, inventory);
    }
}
```

The processor generates:
- `ctx.resources().provide(DatabaseConnector.class, "database.primary")` for `@PrimaryDb`
- Proxy record with `MethodHandle` for `InventoryService`

### Transitive Provisioning

When a plain interface (non-@Slice with factory method) has @ResourceQualifier params in its factory, those are provisioned transitively:

```java
public interface KycStep {
    static KycStep kycStep(@KycProvider HttpClient httpClient) { ... }
}

@Slice
public interface LoanService {
    static LoanService loanService(KycStep kycStep) { ... }
}
// Generated: provisions HttpClient for KycStep, then passes it
```

### Factory Dependency Types

| Type | Detection | Generated Code |
|------|-----------|---------------|
| Resource | @ResourceQualifier on parameter | `ctx.resources().provide(Type.class, "config")` |
| Slice | External interface, no factory method | Proxy record with `MethodHandle` via `ctx.invoker()` |
| Plain interface | Has static factory method | `Interface.factoryMethod()` (direct call) |
| Plain interface (with resources) | Factory has @ResourceQualifier params | Provision resources, then `Interface.factoryMethod(args)` |

## Generated Artifacts

### API Interface

**Location:** `{package}.api.{SliceName}`

The generated API interface contains:
- All non-static, non-default methods from the `@Slice` interface
- No factory method
- No default methods

**Input:**
```java
package org.example.order;

@Slice
public interface OrderService {
    Promise<OrderResult> placeOrder(PlaceOrderRequest request);
    static OrderService orderService(Inventory inv) { ... }
    default void helper() { ... }
}
```

**Output:**
```java
package org.example.order.api;

public interface OrderService {
    Promise<OrderResult> placeOrder(PlaceOrderRequest request);
}
```

### Factory Class

**Location:** `{package}.{SliceName}Factory`

Generated factory with two methods:

```java
public final class OrderServiceFactory {
    private OrderServiceFactory() {}

    /**
     * Create typed slice instance.
     */
    public static Promise<OrderService> orderService(SliceCreationContext ctx) { ... }

    /**
     * Create Slice wrapper for Aether runtime.
     */
    public static Promise<Slice> orderServiceSlice(SliceCreationContext ctx) { ... }
}
```

**Parameter:**
- `SliceCreationContext`: Runtime-provided context containing invoker for cross-slice calls and resource provider for infrastructure resources

### Slice Manifest

**Location:** `META-INF/slice/{SliceName}.manifest`

Properties file with slice metadata:

```properties
# Identity
slice.name=OrderService
slice.artifactSuffix=order-service
slice.package=org.example.order

# Classes for packaging
api.classes=org.example.order.api.OrderService
impl.classes=org.example.order.OrderService,\
             org.example.order.OrderServiceFactory

request.classes=org.example.order.PlaceOrderRequest
response.classes=org.example.order.OrderResult

# Artifact coordinates
base.artifact=org.example:commerce
api.artifactId=commerce-order-service-api
impl.artifactId=commerce-order-service

# Dependencies
dependencies.count=2
dependency.0.interface=org.example.inventory.InventoryService
dependency.0.artifact=org.example:inventory-service
dependency.0.version=1.0.0
dependency.0.external=true
dependency.1.interface=org.example.order.validation.Validator
dependency.1.artifact=
dependency.1.version=
dependency.1.external=false

# Slice configuration file path
config.file=slices/OrderService.toml

# Metadata
processor.version=0.4.8
```

### API Manifest

**Location:** `META-INF/slice-api.properties`

Maps artifact to API interface:

```properties
api.artifact=org.example:commerce:api
slice.artifact=org.example:commerce
api.interface=org.example.order.api.OrderService
impl.interface=org.example.order.OrderService
```

## Manifest Properties Reference

### Identity Properties

| Property | Description | Example |
|----------|-------------|---------|
| `slice.name` | Simple name of slice interface | `OrderService` |
| `slice.artifactSuffix` | Suffix for generated artifactId | `order-service` |
| `slice.package` | Package containing the slice | `org.example.order` |

### Class Lists

| Property | Description |
|----------|-------------|
| `api.classes` | Classes for API JAR (comma-separated) |
| `impl.classes` | Classes for Impl JAR (comma-separated) |
| `request.classes` | Request types (included in Impl JAR) |
| `response.classes` | Response types (included in Impl JAR) |

### Artifact Properties

| Property | Description | Example |
|----------|-------------|---------|
| `base.artifact` | Base Maven coordinates | `org.example:commerce` |
| `api.artifactId` | API artifact ID | `commerce-order-service-api` |
| `impl.artifactId` | Implementation artifact ID | `commerce-order-service` |

### Dependency Properties

| Property | Description |
|----------|-------------|
| `dependencies.count` | Number of dependencies |
| `dependency.N.interface` | Fully qualified interface name |
| `dependency.N.artifact` | Maven coordinates (groupId:artifactId) |
| `dependency.N.version` | Version |
| `dependency.N.external` | `true` if external dependency |

### Message Properties

Written for each binding `P`: `publish.topic.N`, `stream.publisher.N`, `stream.access.N`, and `reactive.N` of a topic
subscriber or stream consumer.

| Property | Description |
|----------|-------------|
| `P.config` | Config section of the topic or stream |
| `P.messageType` | Message type of a topic, if the binding names one |
| `P.eventType` | Event type of a stream, if the binding names one |
| `P.format.fingerprint` | Hash of the written format of the message type and of every type reachable from it |
| `P.format.lines` | The named lines the fingerprint is made from, separated by line breaks |

A component whose content the build cannot see is a build warning that names the topic or stream, the path and the reason:
a change in it does not change the fingerprint.
The warning never fails the build. One of the reasons is that the type expands without end or is too large to follow. A
sealed type that nests itself in a variant with a longer type argument each time
(`record Link<K>(Chain<List<K>> next) implements Chain<K>`) is such a type. The build follows sealed types with the type
arguments of their use until the distinct spellings met in one message type, such as `Chain<String>` and
`Chain<List<String>>`, hold 1000 types in all. The sealed type that no longer fits has its variants named as declared,
with `?` for each type variable.

## Blueprint Format

`blueprint.toml` format for Aether deployment:

```toml
# Generated by jbct:generate-blueprint
# Regenerate with: mvn jbct:generate-blueprint

id = "org.example:commerce:1.0.0"

[[slices]]
artifact = "org.example:inventory-service:1.0.0"
instances = 3
# transitive dependency

[[slices]]
artifact = "org.example:payment-service:1.0.0"
instances = 3

[[slices]]
artifact = "org.example:commerce-order-service:1.0.0"
instances = 3
```

### Blueprint Properties

| Property | Description |
|----------|-------------|
| `id` | Blueprint identifier (Maven coordinates of source project) |
| `[[slices]]` | Array of slice entries |
| `artifact` | Full Maven coordinates (groupId:artifactId:version) |
| `instances` | Number of instances to deploy (default: 3). At least 3; fewer is refused when the blueprint is parsed (#1495), so one drain or node failure leaves a slice at two or more instances `[mechanism: placement puts at most one instance of a slice on a node]` |

Slices are listed in **topological order** (dependencies before dependents).

## Slice Configuration

Per-slice configuration files define runtime properties for blueprint generation.

### Location

`src/main/resources/slices/{SliceName}.toml`

For a slice named `OrderService`, create `src/main/resources/slices/OrderService.toml`.

### Format

```toml
# Slice configuration for OrderService

[blueprint]
# Required: number of slice instances
instances = 3
```

### Configuration Properties

| Section | Property | Type | Default | Description |
|---------|----------|------|---------|-------------|
| `[blueprint]` | `instances` | int | `3` | Number of slice instances (at least 3, see above) |

### Default Behavior

If no config file exists for a slice, defaults are used:
- `instances = 3`

The plugin logs an info message when using defaults.

## Maven Plugin Goals

### jbct:collect-slice-deps

**Phase:** `generate-sources`

Collects provided dependencies to `slice-deps.properties`:

```bash
mvn jbct:collect-slice-deps
```

Creates `target/classes/slice-deps.properties`:
```properties
org.example\:inventory-service\:api=1.0.0
org.example\:pricing-engine\:api=2.1.0
```

### jbct:package-slices

**Phase:** `package`

Creates separate JARs from manifests:

```bash
mvn jbct:package-slices
```

For each manifest, creates:
- `{artifactId}-api-{version}.jar`
- `{artifactId}-{version}.jar`

### jbct:install-slices

**Phase:** `install`

Installs slice JARs to local Maven repository:

```bash
mvn jbct:install-slices
```

### jbct:deploy-slices

**Phase:** `deploy`

Deploys slice JARs to remote repository:

```bash
mvn jbct:deploy-slices
```

### jbct:generate-blueprint

**Phase:** `package`

Generates `blueprint.toml` from manifests:

```bash
mvn jbct:generate-blueprint
```

**Parameters:**

| Parameter | Property | Default | Description |
|-----------|----------|---------|-------------|
| blueprintFile | `jbct.blueprint.output` | `target/blueprint.toml` | Output file path |
| blueprintId | `jbct.blueprint.id` | Project GAV | Blueprint identifier |
| additionsFile | `jbct.blueprint.additions` | `src/main/blueprint/additions.toml` | TOML written into the generated blueprint, for `[deployment]`, `[security]` and `[security.overrides]`; `id`, `version`, `slices`, unknown sections and quoted top-level keys containing a dot fail the build. A missing default file changes nothing; a named file must exist |
| skip | `jbct.skip` | `false` | Skip execution |

For the additions file, the build checks form and section names, publishing checks the values.

### jbct:verify-slice

**Phase:** `verify`

Validates slice configuration:

```bash
mvn jbct:verify-slice
```

Checks:
- `@Slice` interface has factory method
- Factory method returns `T`, `Result<T>`, `Option<T>`, or `Promise<T>` where `T` is the interface type
- All methods return `Promise<T>`
- No overloaded method names

## CLI Commands

### jbct init --slice

Create new slice project:

```bash
jbct init --slice my-service
jbct init --slice my-service --package org.example.myservice
jbct init --slice my-service --group-id com.company
```

**Options:**

| Option | Description | Default |
|--------|-------------|---------|
| `--package` | Java package | Derived from artifactId |
| `--group-id` | Maven groupId | `org.example` |
| `--version` | Initial version | `1.0.0-SNAPSHOT` |

**Generated files:**
- `pom.xml` with all jbct plugin goals configured
- `jbct.toml` configuration
- `@Slice` interface with sample implementation
- Request/response records
- Slice config (`src/main/resources/slices/{SliceName}.toml`)
- Unit test
- Deploy scripts (`deploy-forge.sh`, `deploy-test.sh`, `deploy-prod.sh`)
- `generate-blueprint.sh`

### jbct verify-slice

Validate existing slice project:

```bash
jbct verify-slice
jbct verify-slice /path/to/project
```

## SliceInvokerFacade

Interface for inter-slice communication:

```java
public interface SliceInvokerFacade {
    /**
     * Invoke a method on a remote slice.
     *
     * @param sliceArtifact Maven coordinates of target slice
     * @param methodName    Method to invoke
     * @param request       Request object (single parameter)
     * @param responseType  Expected response class
     * @return Promise of response
     */
    <R> Promise<R> invoke(String sliceArtifact,
                          String methodName,
                          Object request,
                          Class<R> responseType);
}
```

Implemented by Aether runtime. Handles:
- Serialization/deserialization
- Network transport
- Load balancing
- Retries and circuit breaking

## SliceCreationContext

Unified context for slice creation, providing access to both cross-slice invocation and resource provisioning:

```java
public interface SliceCreationContext {
    SliceInvokerFacade invoker();
    ResourceProviderFacade resources();
}
```

Implemented by Aether runtime. Passed to generated factory methods.

## ResourceProviderFacade

Interface for resource provisioning:

```java
public interface ResourceProviderFacade {
    <T> Promise<T> provide(Class<T> resourceType, String configSection);
    <T> Promise<T> provide(Class<T> resourceType, String configSection, ProvisioningContext context);
}
```

Resources are discovered via SPI (`ResourceFactory` implementations), configured via `aether.toml`, and cached by (type, config) key.

## Slice Interface

Wrapper for Aether runtime:

```java
public interface Slice {
    List<SliceMethod<?, ?>> methods();
}

public record SliceMethod<Req, Resp>(
    MethodName name,
    Function<Req, Promise<Resp>> handler,
    TypeToken<Resp> responseType,
    TypeToken<Req> requestType
) {}
```

Created by `orderServiceSlice()` factory method. Used internally by Aether for routing.

## POM Configuration

### Slice Project pom.xml

Generated by `jbct init --slice` with all configuration inlined:

```xml
<project>
    <groupId>org.example</groupId>
    <artifactId>my-service</artifactId>
    <version>1.0.0-SNAPSHOT</version>
    <packaging>jar</packaging>

    <properties>
        <java.version>25</java.version>
        <pragmatica-lite.version>1.0.0-rc3</pragmatica-lite.version>
        <jbct.version>1.0.0-rc3</jbct.version>
    </properties>

    <dependencies>
        <dependency>
            <groupId>org.pragmatica-lite</groupId>
            <artifactId>core</artifactId>
            <version>${pragmatica-lite.version}</version>
        </dependency>
        <dependency>
            <groupId>org.pragmatica-lite</groupId>
            <artifactId>slice-api</artifactId>
            <version>${pragmatica-lite.version}</version>
        </dependency>
    </dependencies>

    <build>
        <plugins>
            <plugin>
                <groupId>org.pragmatica-lite</groupId>
                <artifactId>jbct-maven-plugin</artifactId>
                <version>${jbct.version}</version>
                <executions>
                    <execution>
                        <id>jbct-check</id>
                        <goals>
                            <goal>format-check</goal>
                            <goal>lint</goal>
                        </goals>
                    </execution>
                    <execution>
                        <id>slice-deps</id>
                        <phase>generate-sources</phase>
                        <goals>
                            <goal>collect-slice-deps</goal>
                        </goals>
                    </execution>
                    <execution>
                        <id>slice-package</id>
                        <goals>
                            <goal>package-slices</goal>
                            <goal>generate-blueprint</goal>
                        </goals>
                    </execution>
                    <execution>
                        <id>slice-install</id>
                        <goals>
                            <goal>install-slices</goal>
                        </goals>
                    </execution>
                    <execution>
                        <id>slice-verify</id>
                        <goals>
                            <goal>verify-slice</goal>
                        </goals>
                    </execution>
                </executions>
            </plugin>
        </plugins>
    </build>
</project>
```

### Adding External Slice Dependency

```xml
<dependency>
    <groupId>org.example</groupId>
    <artifactId>other-service-api</artifactId>
    <version>1.0.0</version>
    <scope>provided</scope>
</dependency>
```

**Note:** Use `provided` scope for slice API dependencies. They're resolved at runtime by Aether.
