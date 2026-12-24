# Aether Streaming: Implementation Specification

## Version: 1.0
## Status: Implementation-Ready (DESIGN only — see the inert-configuration warning below)
## Target Release: Post Passive Worker Pools Phase 1
## Last Updated: 2026-11-14 (#3269: a blueprint carrying a #576 inert key is refused at publish with HTTP 422; #677 descoped the keys from 1.0)

> **⚠️ NOT EVERY KEY IN THIS SPEC IS WIRED, AND THE UNWIRED ONES ARE REJECTED.** The
> "Implementation-Ready" status above describes the DESIGN. Several `[streams.X]` configuration keys
> documented below — the whole per-consumer tuning family in §3.2/§3.3, plus `compression` and a
> non-default `encryption_key_id` — are read by nothing at runtime, and since **#576** a blueprint
> declaring them is **refused by blueprint validation** rather than silently accepted. **That refusal
> blocks the publish (#3269)** — the rules `inert-stream-config-key` and `inert-consumer-config-key` are in
> `StreamResourceValidator.GATING_SECTION_RULES`, so the publish answers HTTP 422 naming the rule and commits
> nothing. Copying an example from those sections into a real `resources.toml` therefore fails the
> deployment. A key leaves the gated set when it is wired. Every such key is flagged in place. **#677 descoped them for 1.0** (2026-09-14): they
> stay rejected, `encryption_key_id` waits on #253's production key source, and compression plus the
> per-consumer tuning family are a post-GA epic — a design target, not a 1.0 promise. The
> authoritative per-operation statement of what streaming actually guarantees is
> [`../reference/guarantees.md`](../reference/guarantees.md) §4, which is honest about these keys.

---

## Table of Contents

1. [Overview](#1-overview)
2. [Slice API](#2-slice-api)
3. [Blueprint Declaration](#3-blueprint-declaration)
4. [Annotation Processor Changes](#4-annotation-processor-changes)
5. [KV-Store Types](#5-kv-store-types)
6. [Ring Buffer Implementation](#6-ring-buffer-implementation)
7. [Partition Ownership](#7-partition-ownership)
8. [Produce Path](#8-produce-path)
9. [Consume Path](#9-consume-path)
10. [Cursor Management](#10-cursor-management)
11. [CDM Integration](#11-cdm-integration)
12. [CDC Adapter](#12-cdc-adapter)
13. [Module Structure](#13-module-structure)
14. [Implementation Phases](#14-implementation-phases)
15. [Testing Strategy](#15-testing-strategy)

---

## 1. Overview

### 1.1 Purpose

This specification defines the concrete implementation plan for Aether Streaming. It translates the design decisions in the [exploratory spec](in-memory-streams-spec.md) into API signatures, data structures, module layouts, and processor changes that a developer can implement directly.

### 1.2 Relationship to Existing Pub/Sub

Aether already has a pub/sub resource (`Publisher<T>` / `Subscriber`) for fire-and-forget fan-out messaging. Streaming adds ordered, replayable, consumer-paced semantics on top of the same `@ResourceQualifier` pattern. The two resources are complementary and share no runtime infrastructure beyond the annotation processor's model detection.

| Dimension | Pub/Sub | Streaming |
|-----------|---------|-----------|
| Resource qualifier type | `Publisher.class` / `Subscriber.class` | `StreamPublisher.class` / `StreamSubscriber.class` / `StreamAccess.class` |
| Config section prefix | `messaging.*` | `streams.*` |
| Ordering | None | Per-partition strict |
| Replay | No | Yes, within retention window |
| Consumer groups | No | Yes |
| Delivery | Push (fire-and-forget) | Push (annotated consumer) or pull (`StreamAccess`) |

### 1.3 Phase Scope

**Phase 1 (this spec):** In-memory ring buffer, standard consistency (governor-local sequencing), consumer groups, partition assignment via consensus, annotation processor integration, CDC adapter.

**Phase 2:** Replication (governor-push), persistent storage via AHSE (sealed segments → local disk → S3), strong consistency (Rabia path), log compaction. These are explicitly out of scope for Phase 1 but the Phase 1 design must not preclude them (see Section 17 of the exploratory spec and [AHSE spec](future/hierarchical-storage-spec.md) §8.1 for constraints).

**Phase 3:** Transactional cursor commits (PostgreSQL), exactly-once consumer semantics, compound retention policies. *Status (#2201): `PgTransactionalCursorCommit` exists but has no production caller; no stream path is exactly-once today, and "exactly-once" here names a goal, not a delivered guarantee. See `reference/known-limitations.md`.*

---

## 2. Slice API

### 2.1 StreamPublisher<T>

Functional interface for producing events to a stream. Injected as a parameter-level resource via `@ResourceQualifier`.

```java
package org.pragmatica.aether.slice;

import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;

/// Functional interface for publishing events to a stream partition.
///
/// Provisioned via `@ResourceQualifier(type = StreamPublisher.class, config = "streams.xxx")`
/// on a slice factory method parameter. The runtime creates a publisher that
/// routes events to the correct partition owner (governor).
///
/// Partition routing:
/// - If the event type has a `@PartitionKey` field, hash of that field determines the partition.
/// - Otherwise, round-robin across partitions.
///
/// Example:
/// ```{@code
/// @ResourceQualifier(type = StreamPublisher.class, config = "streams.order-events")
/// @Retention(RUNTIME) @Target(PARAMETER)
/// public @interface OrderStream {}
///
/// static OrderService orderService(@OrderStream StreamPublisher<OrderEvent> stream) { ... }
/// }```
@FunctionalInterface
public interface StreamPublisher<T> {
    Promise<Unit> publish(T event);
}
```

**Design notes:**
- REQ-SP-01: Returns `Promise<Unit>`, not `Promise<Long>` (offset). Offset is an internal detail; producers that need it use `StreamAccess<T>`.
- REQ-SP-02: The generic type `T` is extracted by the annotation processor from the parameter declaration, exactly as `Publisher<T>` works today.
- REQ-SP-03: No `publish(key, event)` overload. The partition key is extracted from the event via `@PartitionKey` annotation. If no `@PartitionKey` field exists, round-robin is used.

### 2.2 StreamSubscriber

Marker type for stream subscription annotations. Method-level annotation, analogous to `Subscriber`.

```java
package org.pragmatica.aether.slice;

/// Marker type for stream subscription annotations.
///
/// Used with `@ResourceQualifier` on method annotations to declare stream consumers.
/// The annotated method receives stream events. Two delivery modes:
///
/// - **Single event:** method takes `T` — called once per event.
/// - **Batch:** method takes `List<T>` — called with a batch of events.
///
/// Batch size is configurable per consumer group in TOML (`batch_size`).
///
/// The method must return `Promise<Unit>`.
///
/// Example (single event):
/// ```{@code
/// @ResourceQualifier(type = StreamSubscriber.class, config = "streams.order-events")
/// @Retention(RUNTIME) @Target(METHOD)
/// public @interface OrderStreamConsumer {}
///
/// @OrderStreamConsumer
/// Promise<Unit> processOrder(OrderEvent event);
/// }```
///
/// Example (batch):
/// ```{@code
/// @OrderStreamConsumer
/// Promise<Unit> processOrderBatch(List<OrderEvent> events);
/// }```
public interface StreamSubscriber {}
```

**Design notes:**
- REQ-SS-01: Consumer group name defaults to `{sliceName}-{methodName}` but can be overridden in TOML via `consumer-group` in the stream's consumer section.
- REQ-SS-02: Batch vs single is detected by the annotation processor: if the parameter type is `List<T>`, it is batch mode; otherwise single.
- REQ-SS-03: The method must return `Promise<Unit>`. This is validated at compile time by the processor (same validation as `Subscriber`).

### 2.3 StreamAccess<T>

Advanced access interface for manual cursor control, replay, and seek. Injected as a parameter-level resource.

```java
package org.pragmatica.aether.slice;

import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;

import java.util.List;

/// Advanced stream access for manual cursor management, replay, and seek.
///
/// Provisioned via `@ResourceQualifier(type = StreamAccess.class, config = "streams.xxx")`
/// on a slice factory method parameter.
///
/// Example:
/// ```{@code
/// @ResourceQualifier(type = StreamAccess.class, config = "streams.order-events")
/// @Retention(RUNTIME) @Target(PARAMETER)
/// public @interface OrderStreamAccess {}
///
/// static AuditService auditService(@OrderStreamAccess StreamAccess<OrderEvent> stream) { ... }
/// }```
public interface StreamAccess<T> {

    /// Publish an event to the stream. Returns the assigned offset.
    Promise<Long> publish(T event);

    /// Fetch events starting from the given offset (inclusive).
    /// Returns up to `maxEvents` events.
    Promise<List<StreamEvent<T>>> fetch(long fromOffset, int maxEvents);

    /// Fetch events from a specific partition starting at the given offset.
    Promise<List<StreamEvent<T>>> fetch(int partition, long fromOffset, int maxEvents);

    /// Commit the consumer cursor for the given consumer group.
    /// The offset represents the last successfully processed event.
    Promise<Unit> commit(String consumerGroup, int partition, long offset);

    /// Get the current committed offset for a consumer group on a partition.
    Promise<Option<Long>> committedOffset(String consumerGroup, int partition);

    /// Get stream metadata: partition count, retention config, head/tail offsets.
    Promise<StreamMetadata> metadata();

    /// Event wrapper with offset and timestamp metadata.
    record StreamEvent<T>(long offset, long timestamp, int partition, T payload) {}

    /// Stream metadata.
    record StreamMetadata(
        String streamName,
        int partitionCount,
        List<PartitionInfo> partitions
    ) {}

    /// Per-partition metadata.
    record PartitionInfo(int partition, long headOffset, long tailOffset, long eventCount) {}
}
```

**Design notes:**
- REQ-SA-01: `StreamAccess<T>` is for advanced use cases (audit, replay, manual offset management). Most consumers should use `StreamSubscriber` annotations.
- REQ-SA-02: The `fetch` methods return deserialized `T` objects, not raw bytes. Codec is applied automatically.
- REQ-SA-03: The `commit` method writes through to the consensus cursor checkpoint (same path as automatic consumer commits).

### 2.4 @PartitionKey Annotation

Marks a record field as the partition key. The annotation processor generates a key extractor at compile time.

```java
package org.pragmatica.aether.slice.annotation;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/// Marks a record component as the partition key for stream routing.
///
/// When a record with `@PartitionKey` is published to a stream, the runtime
/// hashes the annotated field's value to determine the target partition.
/// This ensures events with the same key always land in the same partition,
/// preserving per-key ordering.
///
/// At most one field per record may be annotated with `@PartitionKey`.
/// The field type must implement a stable `hashCode()` (records, String,
/// boxed primitives, UUID all qualify).
///
/// Example:
/// ```{@code
/// @Codec
/// public record OrderEvent(
///     @PartitionKey String orderId,
///     String customerId,
///     BigDecimal amount
/// ) {}
/// }```
///
/// If no `@PartitionKey` is present on the event type, the stream publisher
/// uses round-robin partition assignment.
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.RECORD_COMPONENT)
public @interface PartitionKey {}
```

**Design notes:**
- REQ-PK-01: Only one `@PartitionKey` per record. The annotation processor enforces this at compile time.
- REQ-PK-02: The processor generates a `PartitionKeyExtractor` functional interface implementation for each annotated type, invoked at publish time.
- REQ-PK-03: `@PartitionKey` on a non-record component is a compile error.
- REQ-PK-04: The hash function is `Math.floorMod(field.hashCode(), partitionCount)`. Same approach as Kafka's default partitioner.

### 2.5 Resource Qualifier Annotations (User-Defined)

Users define their own annotations using the `@ResourceQualifier` meta-annotation, following the established pattern from `@Sql`, `@Http`, `@OrderPublisher`, etc.

**Producer annotation:**
```java
@ResourceQualifier(type = StreamPublisher.class, config = "streams.order-events")
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.PARAMETER)
public @interface OrderStream {}
```

**Consumer annotation:**
```java
@ResourceQualifier(type = StreamSubscriber.class, config = "streams.order-events")
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface OrderStreamConsumer {}
```

**Advanced access annotation:**
```java
@ResourceQualifier(type = StreamAccess.class, config = "streams.order-events")
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.PARAMETER)
public @interface OrderStreamAccess {}
```

### 2.6 Complete Slice Example

```java
@Slice
public interface OrderProcessor {

    Promise<OrderResult> placeOrder(PlaceOrderRequest request);

    @OrderStreamConsumer
    Promise<Unit> processOrderEvent(OrderEvent event);

    @OrderStreamConsumer
    Promise<Unit> processOrderBatch(List<OrderEvent> events);

    static OrderProcessor orderProcessor(
            @OrderStream StreamPublisher<OrderEvent> stream,
            @PrimaryDb SqlConnector db) {
        record orderProcessor(StreamPublisher<OrderEvent> stream,
                              SqlConnector db) implements OrderProcessor {
            @Override
            public Promise<OrderResult> placeOrder(PlaceOrderRequest request) {
                return stream.publish(new OrderEvent(request.orderId(),
                                                     request.customerId(),
                                                     request.amount()))
                             .map(ignored -> new OrderResult(request.orderId(), "PLACED"));
            }

            @Override
            public Promise<Unit> processOrderEvent(OrderEvent event) {
                return db.update("INSERT INTO order_events (order_id, amount) VALUES (?, ?)",
                                 event.orderId(), event.amount())
                         .map(ignored -> Unit.unit());
            }

            @Override
            public Promise<Unit> processOrderBatch(List<OrderEvent> events) {
                // Batch insert
                return db.batchUpdate("INSERT INTO order_events (order_id, amount) VALUES (?, ?)",
                                      events.stream()
                                            .map(e -> new Object[]{e.orderId(), e.amount()})
                                            .toList())
                         .map(ignored -> Unit.unit());
            }
        }
        return new orderProcessor(stream, db);
    }
}
```

**Event type with partition key:**
```java
@Codec
public record OrderEvent(
    @PartitionKey String orderId,
    String customerId,
    BigDecimal amount
) {}
```

---

## 3. Blueprint Declaration

### 3.1 Stream Declaration (TOML)

Streams are declared in the blueprint's `resources.toml` alongside other resource configurations, under the `[streams.*]` section.

```toml
[streams.order-events]
partitions = 6                    # Number of partitions (default: 4)
retention = "time"                # "time", "count", "size" or "compound" (default: "count")
retention_value = "5m"            # Duration for time, integer for count, size string for size
max_event_size = "64KB"           # Maximum serialized event size (default: "1MB")
```

Since #1549 every key above reaches the runtime through the same parser that validates it, and a key the parser does not read
is refused (`unknown-stream-key`). Deploy validation applies the parser's rules to the blueprint's `resources.toml` only; at slice activation the same parser, with the same typed refusals, reads the slice's composite configuration (`resources.toml` plus `slice.toml`, node configuration, the KV overlay and environment), so a value an overlay contributes is validated at activation, not at deploy.
The `backpressure`, `storage` and `storage-instance` keys of the table below are among the refused keys:
they were never read, and used to be ignored silently.

### 3.2 Consumer Group Configuration

Consumer groups are configured inline under the stream section. Each consumer group maps to a consumer annotation's config section.

> **⚠️ EVERY KEY IN THIS EXAMPLE IS REFUSED BY BLUEPRINT VALIDATION (#576).** None of the
> per-consumer tuning keys below is read at runtime, and `StreamResourceValidator.guardInertConfig`
> fails them as inert configuration, and that verdict blocks the publish (#3269): the answer is HTTP 422
> naming `inert-consumer-config-key` or `inert-stream-config-key`, and nothing is committed. The block is
> retained as a post-GA DESIGN target (descoped from 1.0 in #677), not as a working example. `auto_offset_reset` is the sharpest
> case: the only value the validator accepts is `"earliest"`, because a never-committed consumer always
> starts at offset 0 **by the #478 ruling, permanently** — so the `"latest"` shown here (and named as
> the default) is precisely the value that will be refused.

```toml
# DESIGN TARGET — every key below is refused as inert (#576, #677); that refusal blocks the publish (#3269).
[streams.order-events.consumers.analytics]
auto_offset_reset = "latest"     # REJECTED: only "earliest" is accepted (#478 makes it permanent)
checkpoint_interval = "1s"       # REJECTED as inert: not read at runtime
batch_size = 100                 # REJECTED as inert
processing = "ordered"           # REJECTED as inert
on_failure = "retry"             # REJECTED as inert
max_retries = 3                  # REJECTED as inert
dead_letter = "order-events-dlq" # REJECTED as inert

[streams.order-events.consumers.audit]
auto_offset_reset = "earliest"   # the one accepted value
checkpoint_interval = "5s"       # REJECTED as inert
processing = "ordered"           # REJECTED as inert
on_failure = "stall"             # REJECTED as inert
```

### 3.3 Configuration Reference

#### Stream-Level Properties

| Property | Type | Default | Description |
|----------|------|---------|-------------|
| `partitions` | int | `4` | Number of partitions. Immutable after creation (Phase 1). |
| `retention` | string | `"count"` | Retention mode: `"time"`, `"count"`, `"size"` or `"compound"` (`max_age`, `max_count`, `max_bytes`, `retention_mode` = `any`/`all`). **`time`/`size` retention also cap at the default count/bytes unless declared; eviction at whichever limit is hit first** (#1549) — `time` keeps the default 100,000 events and 256 MB, `size` the default 100,000 events and 24 h, and `compound` the default for any of `max_count`/`max_bytes`/`max_age` it omits (under `retention_mode = "all"` a partition is evicted only once every limit is exceeded). The ring's index is sized from the count, so it can never be unbounded; a count it cannot index is refused (`RetentionCountUnindexable`). `count` keeps no byte or age cap. **The age limit applies to the in-memory ring on a 60 s node tick (PR-0c):** for a `time`, `size` or `compound` stream, and for an API-created stream with the default policy (24 h), events older than `max_age` leave the ring even when it is not full, as the periodic sweep hands them to the sealer, so a consumer positioned older than `max_age` reads them from the sealed tier; granularity is the tick, not the instant of expiry. A `count`-typed stream declares no age and a durable entity's log ring is excluded, so both keep space eviction only (capacity pressure). The rule covers every non-entity stream with a finite age, including durable-topic streams, their dead-letter streams (14 d) and the cluster-events stream (24 h). The count and byte limits still bound the ring at append time only. |
| `retention_value` | string/int | `"100000"` (count) | Value interpreted by retention mode. Time: duration string. Count: integer. Size: byte size string. |
| `max_event_size` | string | `"1MB"` | Maximum serialized event size. Events exceeding this are rejected at publish. A value above the one-frame ceiling (32 MiB transport frame, less its transfer reserve, less a 4 KiB message envelope: 33,484,800 bytes) is refused at config validation, because a single event travels alone in one replication or catch-up frame (#1937). |
| `backpressure` | string | — | **Not implemented; refused as `unknown-stream-key` since #1549** (design: `"block"`, `"drop-oldest"`, `"reject"`). |
| `storage` | string | — | **Not implemented; refused as `unknown-stream-key` since #1549** (design: `"memory"` or `"persistent"`, AHSE-backed). |
| `storage-instance` | string | — | **Not implemented; refused as `unknown-stream-key` since #1549** (design: AHSE instance name, see [AHSE spec](future/hierarchical-storage-spec.md)). |

#### Consumer-Level Properties

The `Status` column records what the RUNTIME does with each key today, which is not what the `Default`
column describes — the defaults are the design's, and #576 turned the gap between them into a loud
validation-time rejection rather than silence (loud in the validator's verdict only — it does not block
the publish; see the header). `Default` is therefore the post-GA design target (#677
descoped the wiring from 1.0), not current behaviour.

| Property | Type | Default | Status today | Description |
|----------|------|---------|--------------|-------------|
| `auto_offset_reset` | string | `"latest"` | **Only `"earliest"` accepted** — anything else rejected (#576). A never-committed consumer always starts at offset 0, permanently, by the **#478 ruling**; wiring this key means reopening #478. Note `StreamConfig.DEFAULT` still declares `"latest"`, a value the validator refuses. | Start position for new consumers: `"latest"` or `"earliest"`. |
| `checkpoint_interval` | string | `"1s"` | **Rejected as inert** for declarative streams. Honoured only for programmatically built consumers; durable-topic groups get 500 ms from `DurableGroupIdentity`. | How often cursors are checkpointed to consensus. |
| `batch_size` | int | `1` | **Rejected as inert** (#576). | Number of events per delivery for batch consumers. Ignored for single-event consumers. |
| `processing` | string | `"ordered"` | **Rejected as inert** (#576). | `"ordered"`: sequential within partition. `"parallel"`: virtual thread per partition. |
| `on_failure` | string | `"retry"` | **Rejected as inert** (#576). | `"retry"`: retry with backoff. `"skip"`: skip failed event. `"stall"`: stop consuming until manual intervention. |
| `max_retries` | int | `3` | **Rejected as inert** (#576). | Maximum retry attempts before dead-letter or skip. Only applies when `on_failure = "retry"`. |
| `dead_letter` | string | (none) | **Rejected as inert** (#576) for declarative streams. Durable TOPICS get a DLQ unconditionally (`topic:<address>.dlq`, durable-pubsub-spec §9) — that path does not read this key. | Stream name to publish failed events to. If omitted and retries exhausted, event is logged and skipped. |
| `consumer-group` | string | auto-generated | Wired. Durable-topic groups are version-stable (`groupId:artifactId#method`). | Override the consumer group name. Default: `{sliceName}-{methodName}`. |

### 3.4 Duration and Size String Formats

**Duration:** `"30s"`, `"5m"`, `"1h"`, `"1d"`. Parsed by the existing `TimeSpan` utility.

**Size:** `"64KB"`, `"1MB"`, `"512MB"`, `"2GB"`. Parsed with standard SI suffixes (powers of 1024).

---

## 4. Annotation Processor Changes

### 4.1 New Type Constants

Add to `DependencyModel.java`:

```java
private static final String STREAM_PUBLISHER_TYPE = "org.pragmatica.aether.slice.StreamPublisher";
private static final String STREAM_ACCESS_TYPE = "org.pragmatica.aether.slice.StreamAccess";
```

Add to `MethodModel.java`:

```java
private static final String STREAM_SUBSCRIBER_TYPE = "org.pragmatica.aether.slice.StreamSubscriber";
```

### 4.2 DependencyModel Extensions

**New detection methods:**

```java
/// Check if this dependency is a StreamPublisher resource.
public boolean isStreamPublisher() {
    return resourceQualifier.map(q -> STREAM_PUBLISHER_TYPE.equals(q.resourceType().toString()))
                            .or(false);
}

/// Check if this dependency is a StreamAccess resource.
public boolean isStreamAccess() {
    return resourceQualifier.map(q -> STREAM_ACCESS_TYPE.equals(q.resourceType().toString()))
                            .or(false);
}

/// Extract event type from StreamPublisher<T> or StreamAccess<T> generic parameter.
public Option<String> streamEventType() {
    if ((!isStreamPublisher() && !isStreamAccess()) || !(interfaceType instanceof DeclaredType dt)) {
        return Option.none();
    }
    var typeArgs = dt.getTypeArguments();
    return typeArgs.isEmpty() ? Option.none() : Option.some(typeArgs.getFirst().toString());
}
```

### 4.3 MethodModel Extensions

Add `STREAM_SUBSCRIBER_TYPE` to `classifyAnnotation`:

```java
private static void classifyAnnotation(ResourceQualifierModel model,
                                        List<ResourceQualifierModel> interceptors,
                                        List<ResourceQualifierModel> subscriptions,
                                        List<ResourceQualifierModel> scheduled,
                                        List<ResourceQualifierModel> streamSubscriptions) {
    if (SUBSCRIBER_TYPE.equals(model.resourceType().toString())) {
        subscriptions.add(model);
    } else if (SCHEDULED_TYPE.equals(model.resourceType().toString())) {
        scheduled.add(model);
    } else if (STREAM_SUBSCRIBER_TYPE.equals(model.resourceType().toString())) {
        streamSubscriptions.add(model);
    } else {
        interceptors.add(model);
    }
}
```

**Stream subscription validation:**

- REQ-AP-01: Stream consumer method must have exactly one parameter: either `T` (single event) or `List<T>` (batch).
- REQ-AP-02: Return type must be `Promise<Unit>`.
- REQ-AP-03: If the parameter is `List<T>`, the method is marked as batch mode in the manifest. The element type `T` is extracted from the generic argument.

**Batch detection logic:**

```java
/// Returns true if the method parameter is List<T> (batch consumer).
public boolean isBatchStreamConsumer() {
    if (streamSubscriptions.isEmpty() || parameters.size() != 1) {
        return false;
    }
    var paramType = parameters.getFirst().type();
    return paramType instanceof DeclaredType dt
           && dt.asElement().toString().equals("java.util.List");
}

/// Extract the stream event type from consumer method parameter.
/// For single: parameter type T.
/// For batch: element type T from List<T>.
public Option<String> streamConsumerEventType() {
    if (streamSubscriptions.isEmpty() || parameters.size() != 1) {
        return Option.none();
    }
    var paramType = parameters.getFirst().type();
    if (paramType instanceof DeclaredType dt) {
        if (dt.asElement().toString().equals("java.util.List") && !dt.getTypeArguments().isEmpty()) {
            return Option.some(dt.getTypeArguments().getFirst().toString());
        }
        return Option.some(dt.toString());
    }
    return Option.none();
}
```

### 4.4 @PartitionKey Processing

The annotation processor scans event types referenced by `StreamPublisher<T>` and `StreamSubscriber` methods for `@PartitionKey` annotations on record components.

**Generated partition key extractor:**

For a record `OrderEvent` with `@PartitionKey String orderId`, the processor generates:

```java
// Inside the factory class, as a private static method
private static int orderEventPartitionKey(OrderEvent event, int partitionCount) {
    return Math.floorMod(event.orderId().hashCode(), partitionCount);
}
```

The generated factory wires this extractor into the `StreamPublisher` provisioning call.

**Processor validation:**
- REQ-PK-AP-01: At most one `@PartitionKey` per record. Multiple = compile error.
- REQ-PK-AP-02: `@PartitionKey` on a non-record-component = compile error.
- REQ-PK-AP-03: The annotated field type must not be a primitive (use boxed types). Primitives lack stable `hashCode()` semantics across the cluster. [ASSUMPTION: Java record components with primitive types auto-box correctly for `hashCode()`. If this is acceptable, this constraint can be relaxed.]

### 4.5 ManifestGenerator Extensions

New properties written to the slice manifest:

```properties
# Stream publisher metadata
stream.publishers.count=1
stream.publisher.0.config=streams.order-events
stream.publisher.0.eventType=com.example.OrderEvent
stream.publisher.0.partitionKeyField=orderId
stream.publisher.0.partitionKeyExtractor=orderEventPartitionKey

# Stream subscription metadata
stream.subscriptions.count=2
stream.subscription.0.config=streams.order-events
stream.subscription.0.method=processOrderEvent
stream.subscription.0.eventType=com.example.OrderEvent
stream.subscription.0.batch=false
stream.subscription.1.config=streams.order-events
stream.subscription.1.method=processOrderBatch
stream.subscription.1.eventType=com.example.OrderEvent
stream.subscription.1.batch=true

# Stream access metadata
stream.access.count=0

# Stream event codec classes (for codec registration)
stream.event.classes=com.example.OrderEvent
```

### 4.6 Envelope Version

The current `ENVELOPE_FORMAT_VERSION` is `6`. Adding stream metadata to the manifest changes the manifest structure.

**Decision: Bump to `ENVELOPE_FORMAT_VERSION = 7`.**

The runtime's `SliceManifest` parser must handle version 7 manifests (with stream properties) and remain backward-compatible with version 6 (no stream properties = no streams for that slice).

### 4.7 FactoryClassGenerator Extensions

**StreamPublisher provisioning:**

```java
// Generated code for @OrderStream StreamPublisher<OrderEvent> stream parameter:
var streamPublisher_stream = ctx.resources()
    .provide(StreamPublisher.class, "streams.order-events",
             ProvisioningContext.streamPublisher(
                 OrderEventCodec.INSTANCE,
                 OrderProcessor::orderEventPartitionKey));
```

**StreamSubscriber registration:**

The generated factory registers stream subscription handlers in the same pattern as topic subscriptions. The runtime receives:
- Config section (stream name)
- Method reference (the consumer handler)
- Event type codec
- Batch mode flag

**StreamAccess provisioning:**

```java
// Generated code for @OrderStreamAccess StreamAccess<OrderEvent> access parameter:
var streamAccess_access = ctx.resources()
    .provide(StreamAccess.class, "streams.order-events",
             ProvisioningContext.streamAccess(OrderEventCodec.INSTANCE));
```

### 4.8 Codec Generation

Stream event types must be annotated with `@Codec`. The existing codec processor generates serializer/deserializer classes. No changes to the codec processor are needed -- the stream event types are regular records.

The annotation processor validates that stream event types are `@Codec`-annotated. If not, it emits a compile error:

> Stream event type `com.example.OrderEvent` must be annotated with `@Codec` for serialization.

---

## 5. KV-Store Types

### 5.1 New AetherKey Variants

Add to the `AetherKey` sealed interface:

#### StreamMetadataKey

```
stream-meta/{streamName}
```

Stores stream existence, partition count, configuration. Written by CDM when a blueprint with streams is deployed.

```java
record StreamMetadataKey(String streamName) implements AetherKey {
    private static final String PREFIX = "stream-meta/";

    @Override
    public String asString() {
        return PREFIX + streamName;
    }

    @SuppressWarnings("JBCT-VO-02")
    public static StreamMetadataKey streamMetadataKey(String streamName) {
        return new StreamMetadataKey(streamName);
    }

    public static Result<StreamMetadataKey> streamMetadataKey(String key, boolean isKey) {
        if (!key.startsWith(PREFIX)) {
            return STREAM_METADATA_KEY_FORMAT_ERROR.apply(key).result();
        }
        var name = key.substring(PREFIX.length());
        if (name.isEmpty()) {
            return STREAM_METADATA_KEY_FORMAT_ERROR.apply(key).result();
        }
        return success(new StreamMetadataKey(name));
    }
}
```

#### ConsumerAssignmentKey (was `StreamPartitionAssignmentKey`)

> **Status (#1271, verified at `13cab2ceb`):** the per-stream `StreamPartitionAssignmentKey` designed
> below was never written or read by anything; #1271 removed it and reused its tags for the
> per-PARTITION `ConsumerAssignmentKey`, whose committed value is the one authority for which node
> delivers a `(group, partition)`. The leader writes it from the same reconcile computation every node
> used to act on alone; every node attaches only where the record names it; and the consensus applier
> admits a `StreamCursorCheckpointKey` write only from the record's assignee at the record's epoch
> (`KVStore.unassignedWrite`). The original design text is kept as history below the shipped shape.

```
consumer-assign/{streamName}/{partitionIndex}/{consumerGroup}
```

```java
record ConsumerAssignmentKey(String streamName,
                             int partitionIndex,
                             String consumerGroup) implements AetherKey {
    private static final String PREFIX = "consumer-assign/";

    @Override
    public String asString() {
        return PREFIX + streamName + "/" + partitionIndex + "/" + consumerGroup;
    }
}
```

Original design (not shipped):

```
stream-assign/{streamName}/{consumerGroup}
```

Maps partitions to consumer nodes for a consumer group.

```java
record StreamPartitionAssignmentKey(String streamName,
                                     String consumerGroup) implements AetherKey {
    private static final String PREFIX = "stream-assign/";
    // ... one record per (stream, group) holding every partition's assignee
}
```

#### StreamCursorCheckpointKey

```
stream-cursor/{streamName}/{partitionIndex}/{consumerGroup}
```

Periodic cursor checkpoint for a consumer group on a specific partition.

```java
record StreamCursorCheckpointKey(String streamName,
                                  int partitionIndex,
                                  String consumerGroup) implements AetherKey {
    private static final String PREFIX = "stream-cursor/";

    @Override
    public String asString() {
        return PREFIX + streamName + "/" + partitionIndex + "/" + consumerGroup;
    }

    @SuppressWarnings("JBCT-VO-02")
    public static StreamCursorCheckpointKey streamCursorCheckpointKey(String streamName,
                                                                      int partitionIndex,
                                                                      String consumerGroup) {
        return new StreamCursorCheckpointKey(streamName, partitionIndex, consumerGroup);
    }

    public static Result<StreamCursorCheckpointKey> streamCursorCheckpointKey(String key) {
        if (!key.startsWith(PREFIX)) {
            return STREAM_CURSOR_CHECKPOINT_KEY_FORMAT_ERROR.apply(key).result();
        }
        var content = key.substring(PREFIX.length());
        var parts = content.split("/");
        if (parts.length != 3) {
            return STREAM_CURSOR_CHECKPOINT_KEY_FORMAT_ERROR.apply(key).result();
        }
        return Number.parseInt(parts[1])
                     .map(partition -> new StreamCursorCheckpointKey(parts[0], partition, parts[2]));
    }
}
```

#### StreamRegistrationKey

```
stream-reg/{streamName}/{configSection}/{groupId}:{artifactId}:{version}/{methodName}
```

Maps stream subscriptions to slice method handlers, analogous to `TopicSubscriptionKey`.

```java
record StreamRegistrationKey(String streamName,
                              String configSection,
                              Artifact artifact,
                              MethodName methodName) implements AetherKey {
    private static final String PREFIX = "stream-reg/";

    @Override
    public String asString() {
        return PREFIX + streamName + "/" + configSection + "/"
               + artifact.asString() + "/" + methodName.name();
    }

    // ... standard factory methods and parser following existing patterns
}
```

### 5.2 New AetherValue Variants

Add to the `AetherValue` sealed interface:

#### StreamMetadataValue

```java
record StreamMetadataValue(String streamName,
                            int partitionCount,
                            String retention,
                            String retentionValue,
                            String maxEventSize,
                            String backpressure,
                            BlueprintId owningBlueprint,
                            long createdAt) implements AetherValue {
    public static StreamMetadataValue streamMetadataValue(String streamName,
                                                          int partitionCount,
                                                          String retention,
                                                          String retentionValue,
                                                          String maxEventSize,
                                                          String backpressure,
                                                          BlueprintId owningBlueprint) {
        return new StreamMetadataValue(streamName, partitionCount, retention, retentionValue,
                                       maxEventSize, backpressure, owningBlueprint,
                                       System.currentTimeMillis());
    }
}
```

#### ConsumerAssignmentValue (was `StreamPartitionAssignmentValue`)

> **Status (#1271, verified at `13cab2ceb`):** shipped as one record per partition, epoch-bearing so a
> deposed assignee cannot commit an old epoch over a newer one, and carrying the `AssignmentToken`
> (`assignee`, `epoch`) that a `StreamCursorCheckpointValue` must match to be admitted.

```java
record ConsumerAssignmentValue(NodeId assignee,
                               Epoch epoch,
                               long assignmentTerm,
                               HlcTimestamp assignedAt) implements AetherValue, EpochBearing<Epoch>, AssignmentTokenBearing {
    public record AssignmentToken(NodeId assignee, Epoch epoch) {}
}
```

Original design (not shipped):

```java
record StreamPartitionAssignmentValue(
    List<PartitionAssignment> assignments,
    long updatedAt
) implements AetherValue {

    public record PartitionAssignment(int partition, NodeId consumerNode) {}
}
```

#### StreamCursorCheckpointValue

```java
record StreamCursorCheckpointValue(long committedOffset,
                                    long commitTimestamp) implements AetherValue {
    public static StreamCursorCheckpointValue streamCursorCheckpointValue(long committedOffset) {
        return new StreamCursorCheckpointValue(committedOffset, System.currentTimeMillis());
    }
}
```

#### StreamRegistrationValue

```java
record StreamRegistrationValue(NodeId nodeId,
                                String consumerGroup,
                                boolean batchMode,
                                String eventType) implements AetherValue {
    public static StreamRegistrationValue streamRegistrationValue(NodeId nodeId,
                                                                   String consumerGroup,
                                                                   boolean batchMode,
                                                                   String eventType) {
        return new StreamRegistrationValue(nodeId, consumerGroup, batchMode, eventType);
    }
}
```

### 5.3 Error Constants

Add to `AetherKey`:

```java
Fn1<Cause, String> STREAM_METADATA_KEY_FORMAT_ERROR =
    Causes.forOneValue("Invalid stream-meta key format: %s");
Fn1<Cause, String> STREAM_PARTITION_ASSIGNMENT_KEY_FORMAT_ERROR =
    Causes.forOneValue("Invalid stream-assign key format: %s");
Fn1<Cause, String> STREAM_CURSOR_CHECKPOINT_KEY_FORMAT_ERROR =
    Causes.forOneValue("Invalid stream-cursor key format: %s");
Fn1<Cause, String> STREAM_REGISTRATION_KEY_FORMAT_ERROR =
    Causes.forOneValue("Invalid stream-reg key format: %s");
```

### 5.4 Cardinality Analysis

For a typical deployment:

| Key Type | Formula | Example (20 streams, 8 partitions, 5 consumer groups) |
|----------|---------|-------------------------------------------------------|
| `StreamMetadataKey` | S | 20 |
| `ConsumerAssignmentKey` (#1271; the designed `StreamPartitionAssignmentKey` was S x G) | S x P x G | 800 |
| `StreamCursorCheckpointKey` | S x P x G | 800 |
| `StreamRegistrationKey` | S x G (one per consumer method) | 100 |
| **Total** | | **1,020** |

Well within consensus KV-Store budget (typical limit: ~100K keys).

---

## 6. Ring Buffer Implementation

### 6.1 OffHeapRingBuffer

The core data structure for each partition. Uses `java.lang.foreign.MemorySegment` with `Arena.ofShared()` for off-heap allocation.

```java
package org.pragmatica.aether.stream;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/// Off-heap ring buffer for a single stream partition.
///
/// Memory layout:
/// ```
/// [Header: 64 bytes] [Index: 16 bytes * capacity] [Data: variable]
/// ```
///
/// Header (64 bytes, cache-line aligned):
///   offset 0:  headOffset    (long) — next write position (monotonic)
///   offset 8:  tailOffset    (long) — oldest readable position
///   offset 16: eventCount    (long) — current number of events in buffer
///   offset 24: dataWritePos  (long) — current write position in data region
///   offset 32: dataSize      (long) — total data region size in bytes
///   offset 40: capacity      (long) — max number of events (for count-based retention)
///   offset 48: reserved      (long) — future use
///   offset 56: reserved      (long) — future use
///
/// Index (16 bytes per slot):
///   offset 0: dataOffset    (long) — position in data region
///   offset 8: dataLength    (int)  — serialized event size
///   offset 12: reserved     (int)  — padding / future use
///
/// Data (circular region):
///   Raw serialized event bytes, appended sequentially.
///   When the data region wraps, old data is overwritten.
public final class OffHeapRingBuffer {
    // ... implementation details below
}
```

### 6.2 Memory Layout Constants

```java
// Header words: held by RingHeader, the only code that names them (offset 8 is unused: there is no tail word)
private static final long HEADER_HEAD_OFFSET = 0;
private static final long HEADER_EVENT_COUNT = 16;
private static final long HEADER_DATA_WRITE_POS = 24;
private static final long HEADER_DATA_SIZE = 32;
private static final long HEADER_CAPACITY = 40;
private static final long HEADER_DATA_TAIL_POS = 48;
private static final long HEADER_SIZE = 64;

// The tail is not a header word: it is a field of the immutable value R (RemovalLedger), which RingHeader holds in one
// volatile field. R also records what was removed below the tail and why.

// Index entry layout
private static final long INDEX_ENTRY_SIZE = 16;
private static final long INDEX_DATA_OFFSET = 0;
private static final long INDEX_DATA_LENGTH = 8;

// Derived offsets
private final long indexStart;  // HEADER_SIZE
private final long dataStart;   // HEADER_SIZE + INDEX_ENTRY_SIZE * capacity
```

### 6.3 Construction

```java
/// Create a new off-heap ring buffer.
///
/// @param capacity maximum number of events (for count-based retention)
/// @param dataRegionSize size of the data region in bytes (for size-based retention)
/// @param arena shared arena for memory lifecycle
public static OffHeapRingBuffer offHeapRingBuffer(long capacity,
                                                   long dataRegionSize,
                                                   Arena arena) {
    var indexSize = INDEX_ENTRY_SIZE * capacity;
    var totalSize = HEADER_SIZE + indexSize + dataRegionSize;
    var segment = arena.allocate(totalSize, 64); // 64-byte alignment for cache lines
    // Initialize header (RingHeader.initialize); R is EMPTY from construction
    header.initialize(dataRegionSize, capacity);  // head -1 (no events yet), count 0, positions 0, size, capacity
    return new OffHeapRingBuffer(segment, capacity, dataRegionSize);
}
```

### 6.4 Append Operation

```java
/// Append a serialized event to the buffer.
/// Returns the assigned offset or an error if the event exceeds max size or buffer rejects.
///
/// Thread safety: single-writer (governor thread). No concurrent appends.
/// Consumers may read concurrently (memory segment is shared).
public Result<Long> append(byte[] serializedEvent, long timestamp) {
    if (serializedEvent.length > maxEventSize) {
        return StreamError.eventTooLarge(serializedEvent.length, maxEventSize).result();
    }

    var currentHead = headOffset();
    var newOffset = currentHead + 1;
    var slotIndex = Math.floorMod(newOffset, capacity);

    // Evict if at capacity (count-based)
    while (eventCount() >= capacity) {
        evictOldest();
    }

    // Evict if data region would overflow (size-based)
    while (dataWritePos() + serializedEvent.length > dataRegionSize && eventCount() > 0) {
        evictOldest();
    }

    // Write data to data region (circular)
    var dataPos = Math.floorMod(dataWritePos(), dataRegionSize);
    var dataSegment = segment.asSlice(dataStart + dataPos, serializedEvent.length);
    MemorySegment.copy(MemorySegment.ofArray(serializedEvent), 0,
                       dataSegment, 0, serializedEvent.length);

    // Write index entry
    var indexPos = indexStart + slotIndex * INDEX_ENTRY_SIZE;
    segment.set(ValueLayout.JAVA_LONG, indexPos + INDEX_DATA_OFFSET, dataPos);
    segment.set(ValueLayout.JAVA_INT, indexPos + INDEX_DATA_LENGTH, serializedEvent.length);

    // Update header (RingHeader.appended: refused when newOffset is below the tail of R)
    header.appended(newOffset, serializedEvent.length);

    return Result.success(newOffset);
}
```

*Implementation note (#1248, verified at `ccba0dba5`):* the `asSlice` above only addresses the write target; the payload is **copied** into off-heap memory. The shipped `OffHeapRingBuffer.append` writes through `writeDataBytes` / `copyIntoData` across a segmented data region, then writes the WAL frame in the same ordered section (`StreamPartitionManager.logAndReplicate`) and awaits the fsync outside it (`awaitDurable`); no listener fires at append (#1235). See `reference/streaming-performance-analysis.md` §3.1.

### 6.5 Read Operation

```java
/// Read events starting from the given offset.
/// Returns up to maxEvents events. If fromOffset < tailOffset, returns CURSOR_EXPIRED error.
///
/// Thread safety: safe for concurrent reads (no mutation).
public Result<List<RawEvent>> read(long fromOffset, int maxEvents) {
    var tail = tailOffset();
    var head = headOffset();

    if (fromOffset < tail) {
        return StreamError.cursorExpired(fromOffset, tail).result();
    }
    if (fromOffset > head) {
        return Result.success(List.of()); // no new events
    }

    var count = (int) Math.min(maxEvents, head - fromOffset + 1);
    var events = new ArrayList<RawEvent>(count);

    for (long offset = fromOffset; offset < fromOffset + count; offset++) {
        var slotIndex = Math.floorMod(offset, capacity);
        var indexPos = indexStart + slotIndex * INDEX_ENTRY_SIZE;
        var dataPos = segment.get(ValueLayout.JAVA_LONG, indexPos + INDEX_DATA_OFFSET);
        var dataLen = segment.get(ValueLayout.JAVA_INT, indexPos + INDEX_DATA_LENGTH);

        var eventBytes = new byte[dataLen];
        MemorySegment.copy(segment, dataStart + dataPos,
                           MemorySegment.ofArray(eventBytes), 0, dataLen);

        events.add(new RawEvent(offset, eventBytes));
    }

    return Result.success(List.copyOf(events));
}

record RawEvent(long offset, byte[] data) {}
```

### 6.6 Eviction

```java
/// Evict the oldest `count` events from the buffer.
/// Moves the tail by publishing ONE new value R (tail and removal cause together), and decrements eventCount.
/// Refused (before any hand-over to the eviction listener) when the new tail is above head + 1.
private void evictOldest(long count, RemovalCause cause) {
    var tail = header.ledger().tail();
    var to = tail + count;
    if (to > headOffset() + 1) {
        return; // refused: RingStateViolated
    }
    header.setEventCount(eventCount() - count);
    header.publish(header.ledger().removed(to, cause)); // volatile store of R, then storeStoreFence, then slots are overwritten
}
```

### 6.6a Segment Sealing (Phase 2 — AHSE Integration Point)

Phase 1 eviction discards events. Phase 2 introduces segment sealing: before eviction, the evicted range is packaged as an immutable `SealedSegment` and written to the AHSE storage instance.

The ring buffer interface must support a `sealAndEvict` operation that:
1. Reads events from `tailOffset` to `tailOffset + segmentSize`
2. Serializes them into a `SealedSegment` block
3. Writes the block to AHSE via `StorageInstance.put()`
4. Only then advances `tailOffset`

This is a Phase 2 concern, but the Phase 1 eviction path must be replaceable (interface, not hardcoded) to enable this swap. See: [hierarchical-storage-spec.md](future/hierarchical-storage-spec.md) §8.1

### 6.7 Time-Based Retention

For time-based retention, a periodic sweep runs on the governor thread:

```java
/// Evict events older than the retention duration.
/// Called periodically: interval = min(retentionDuration / 10, 1 second).
public void evictByTime(long retentionMs) {
    var cutoff = System.currentTimeMillis() - retentionMs;
    // Events are stored with timestamps in the index.
    // Walk from tail forward, evicting until we find an event within retention.
    while (eventCount() > 0) {
        var tailSlot = Math.floorMod(tailOffset(), capacity);
        var timestamp = readTimestamp(tailSlot);
        if (timestamp >= cutoff) {
            break;
        }
        evictOldest();
    }
}
```

[ASSUMPTION: Timestamps are stored as an additional field in the index entry. The index entry size should be increased to 24 bytes to accommodate: dataOffset (8) + dataLength (4) + timestamp (8) + padding (4). This changes the memory layout from the initial 16-byte description.]

**Revised index entry (24 bytes):**

| Offset | Type | Field |
|--------|------|-------|
| 0 | long | dataOffset |
| 8 | int | dataLength |
| 12 | int | reserved |
| 16 | long | timestamp |

### 6.8 Memory Accounting

Each ring buffer reports its memory usage:

```java
/// Total memory allocated for this buffer (header + index + data).
public long allocatedBytes() {
    return segment.byteSize();
}

/// Current memory used by live events in the data region.
/// This is an approximation (does not account for fragmentation in circular data region).
public long usedBytes() {
    return HEADER_SIZE + INDEX_ENTRY_SIZE * eventCount() + estimatedDataUsage();
}
```

The governor aggregates per-partition memory usage into its `WorkerGroupHealthReport` for CDM visibility.

### 6.9 Co-Located Direct Delivery — NOT IMPLEMENTED

> **Status (#1248, verified at `ccba0dba5`): nothing in this section exists.** There is no `DirectConsumer` type, no direct-delivery list in `StreamPartitionManager`, and no path on which a consumer receives the producer's object reference. A co-located consumer is notified by an append listener and then receives **copies**: three `byte[]` copies per event (`OffHeapRingBuffer.readDataBytes`, the `RawEvent` constructor's `clone()`, and the `RawEvent.data()` accessor's `clone()`), followed by a decode, a re-encode and a second decode on the way into the target slice (`StreamConsumerManager.deliver` → `SliceInvoker.invokeLocal` → `invokeViaBridge`). Storage is off-heap; delivery copies to heap. See `reference/streaming-performance-analysis.md` §4.3. The requirements below are retained as the original design, not as a description of the code.

When producer and consumer are in the same JVM (same node, same classloader), the design proposed that the runtime bypass serialization:

- REQ-RB-01: The producer passes the Java object directly to the consumer's handler.
- REQ-RB-02: The object is still serialized into the ring buffer for durability and replay, but the consumer receives the original object reference.
- REQ-RB-03: This optimization is transparent -- the `StreamPublisher` implementation detects co-located consumers and maintains a list of direct delivery targets alongside the ring buffer append.

**Proposed implementation (never built):** The `StreamPartitionManager` on the governor would maintain a `Map<String, List<DirectConsumer>>` keyed by consumer group. When a produce arrives from a local slice, the manager would:
1. Serializes and appends to ring buffer (for replay and remote consumers).
2. Delivers the original Java object to each local `DirectConsumer`.

---

## 7. Partition Ownership

### 7.1 Mapping to DHT Hash Ring

Stream partitions map to governors via the existing consistent hash ring. The partition key is:

```
hash(streamName + ":" + partitionIndex)
```

Each partition hashes to a position on the ring. The governor whose ring segment contains that position owns the partition. This reuses the DHT infrastructure with zero new machinery.

### 7.2 PartitionOwnershipTable

The governor maintains a local lookup table mapping `(streamName, partitionIndex)` to the owning governor:

```java
record PartitionOwner(String streamName, int partitionIndex, NodeId governorId) {}
```

This table is rebuilt when:
- A stream is created or destroyed (KV-Store watch on `stream-meta/*`).
- The hash ring changes (governor join/leave).

### 7.3 Partition Assignment to Consumers

Phase 1 uses **consensus-coordinated assignment** (Option A from exploratory spec, Section 9.3).

When CDM deploys a stream consumer group:
1. CDM reads the `StreamMetadataValue` to get partition count.
2. CDM reads registered consumers from `StreamRegistrationKey` entries.
3. CDM computes a round-robin assignment: partition N -> consumer N % consumerCount.
4. CDM writes the assignment to `StreamPartitionAssignmentKey/Value`. *(Shipped, #1271: the LEADER's `StreamConsumerManager` reconcile writes one `ConsumerAssignmentKey/Value` per partition; there is no CDM step.)*
5. Consumers watch `stream-assign/*` for their group and begin consuming assigned partitions. *(Shipped: every node's reconcile reads the committed `ConsumerAssignmentKey` records and attaches only where they name it.)*

### 7.4 Rebalancing Protocol

When a consumer joins or leaves a group:

1. CDM detects membership change (node join/leave, or slice deployment change).
2. CDM recomputes partition assignment.
3. CDM writes new `StreamPartitionAssignmentValue`. *(Shipped, #1271: the leader writes a new `ConsumerAssignmentValue` at the next epoch; the deposed node's checkpoints are refused by the applier from that commit on.)*
4. Consumers draining old partitions:
   a. Complete in-flight event processing.
   b. Checkpoint cursor.
   c. Release partition.
5. Consumers receiving new partitions:
   a. Read last committed cursor from `StreamCursorCheckpointKey`.
   b. Begin fetching from committed offset.

**Cooperative rebalancing:** Only partitions that change ownership are paused. Consumers keeping their partitions are uninterrupted.

---

## 8. Produce Path

### 8.1 Standard Consistency (Phase 1)

The governor is the single sequencer for each partition it owns. Offset assignment is a local atomic increment.

```
Producer Slice              Local Governor              Owning Governor
     |                           |                           |
     |--[publish(event)]-------->|                           |
     |                           |                           |
     |                  [is local governor the               |
     |                   partition owner?]                   |
     |                           |                           |
     |            YES: [assign offset]                       |
     |                 [append to ring buffer]               |
     |                 [deliver to local consumers]          |
     |                           |                           |
     |            NO:  |--[RouteProduceRequest]------------>|
     |                           |            [assign offset]|
     |                           |            [append]       |
     |                           |<--[ProduceAck]-----------|
     |                           |                           |
     |<--[Promise.success()]-----|                           |
```

### 8.2 Partition Routing

```java
/// Determine target partition for an event.
///
/// If the event type has a @PartitionKey field, use the generated extractor.
/// Otherwise, use round-robin.
int routeToPartition(T event, int partitionCount) {
    if (partitionKeyExtractor != null) {
        return partitionKeyExtractor.apply(event, partitionCount);
    }
    return roundRobinCounter.getAndIncrement() % partitionCount;
}
```

### 8.3 Cross-Governor Produce Routing

Phase 1 uses **routing via core** (Option A from exploratory spec, Section DD-4).

When the producer's local governor does not own the target partition:
1. Local governor forwards the produce request to a core node.
2. Core node routes to the owning governor.
3. Owning governor assigns offset, appends, and returns ACK.

This reuses the existing mutation forwarding path. Latency: +1 hop through core (~1-2ms same-DC).

### 8.4 Co-Located Producer Optimization

If the producer slice runs on the same node as the partition-owning governor:

```
Producer Slice           Governor (same node)
     |                        |
     |--[direct method call]->|
     |                        |  [assign offset]
     |                        |  [serialize + append to ring buffer]
     |                        |  [deliver original object to local consumers]
     |<-[Promise.success()]---|
```

No serialization for local consumer delivery. Serialization happens only for the ring buffer (replay) and remote consumers.

---

## 9. Consume Path

### 9.1 Push Subscription (Default for Annotated Consumers)

Annotated `@StreamSubscriber` methods receive events via push from the governor. The runtime manages the subscription lifecycle.

```
Governor (partition owner)          Consumer Runtime (worker node)
     |                                       |
     |  [new event appended]                 |
     |                                       |
     |--[EventBatch]----------------------->|
     |   events[], highWaterMark             |
     |                                       |  [deserialize]
     |                                       |  [invoke handler method]
     |                                       |  [on success: advance local cursor]
     |                                       |
     |<--[BatchAck]-------------------------|
     |   lastProcessedOffset                 |
```

### 9.2 Pull-Based Fetch (StreamAccess)

`StreamAccess<T>` provides explicit pull semantics:

```java
// Fetch from a partition
stream.fetch(partition, fromOffset, maxEvents)
    .onSuccess(events -> {
        // process events
        stream.commit(consumerGroup, partition, lastOffset);
    });
```

### 9.3 Single Event vs Batch Delivery

**Single event mode** (method takes `T`):
- Runtime invokes the handler once per event.
- Events are delivered sequentially within a partition.
- Natural backpressure: next event is not delivered until the handler's `Promise<Unit>` completes.

**Batch mode** (method takes `List<T>`):
- Runtime accumulates up to `batch_size` events before invoking the handler.
- If fewer events are available, the runtime delivers what it has after a short timeout (100ms).
- Batch delivery is still sequential within a partition (one batch at a time).

### 9.4 Processing Modes

**`processing = "ordered"` (default):**
- Single virtual thread per assigned partition per consumer.
- Events within a partition are processed strictly in order.
- No concurrency within a partition.

**`processing = "parallel"`:**
- One virtual thread per partition, but multiple partitions process concurrently.
- Within each partition, events are still ordered.
- Cross-partition ordering is not guaranteed (same as Kafka).

Implementation:

```java
// Ordered: single executor for all partitions assigned to this consumer
var executor = Executors.newSingleThreadExecutor(Thread.ofVirtual().factory());

// Parallel: one virtual thread per partition
for (var partition : assignedPartitions) {
    Thread.ofVirtual().start(() -> consumePartition(partition));
}
```

### 9.5 Error Handling

#### `on_failure = "retry"` (default)

```
Event processing failed
  |
  v
Retry with exponential backoff (100ms, 200ms, 400ms, ...)
  |
  v
Max retries exceeded?
  |
  YES --> dead-letter configured?
  |         |
  |         YES --> publish to dead-letter stream, advance cursor
  |         NO  --> log error, skip event, advance cursor
  |
  NO  --> retry
```

Retry backoff: `100ms * 2^(attempt - 1)`, capped at 10 seconds.

#### `on_failure = "skip"`

Failed event is logged and skipped immediately. Cursor advances.

#### `on_failure = "stall"`

Consumer stops processing. Event remains at the head of the consumer's queue. Manual intervention required (via Management API: reset cursor or skip event).

### 9.6 Dead-Letter Stream

When `dead_letter` is configured, the dead-letter stream must be declared in the same blueprint:

```toml
[streams.order-events-dlq]
partitions = 1
retention = "time"
retention_value = "24h"
```

Failed events are published to the DLQ stream with metadata headers:
- Original stream name
- Original partition
- Original offset
- Consumer group name
- Failure reason (cause message)
- Retry count

The DLQ event wraps the original serialized bytes. A dedicated `@StreamSubscriber` on the DLQ stream can process failures.

---

## 10. Cursor Management

### 10.1 Governor-Local Tracking

Each consumer maintains its cursor in memory on the governor node:

```java
/// Governor-local cursor state for one consumer-partition pair.
record PartitionCursor(
    String consumerGroup,
    int partition,
    long lastDeliveredOffset,    // last offset delivered to consumer
    long lastAcknowledgedOffset, // last offset ACK'd by consumer
    long lastCheckpointedOffset  // last offset written to consensus
) {}
```

### 10.2 Checkpoint Protocol

Cursors are periodically checkpointed to the consensus KV-Store:

```
Consumer processes events, ACKs to governor
  |
  v
Governor tracks lastAcknowledgedOffset in memory
  |
  v
Checkpoint timer fires (configured by checkpoint_interval)
  |
  v
If lastAcknowledgedOffset > lastCheckpointedOffset:
  |
  v
Write StreamCursorCheckpointValue to consensus KV-Store
  |
  v
Update lastCheckpointedOffset
```

**Design versus shipped (#1385).** The diagram is the timer-driven design. The shipped consumer evaluates the checkpoint trigger only on a delivery (`ConsumerRuntimeState.advanceCursor` -> `checkpointIfNeeded`), so no timer starts a commit on a partition that has gone quiet; a partition whose events all arrive inside its first interval after attach holds no checkpoint, and an ungraceful move replays it from offset 0. At-least-once is preserved; the bound in §10.3 and §10.4 is not, for such a partition.

**Consensus checkpoint is a standard KV mutation** -- forwarded through the existing worker -> governor -> core -> consensus path. At a 1-second checkpoint interval, this adds ~1 KV mutation per consumer-partition pair per second.

### 10.3 Checkpoint Interval Configuration

| Setting | Tradeoff |
|---------|----------|
| Short (100ms-500ms) | Less reprocessing on failover. More consensus load. |
| Medium (1s-5s, default 1s) | Good balance. At most 1s of reprocessing on failover. |
| Long (10s-60s) | Minimal consensus load. Up to 60s of reprocessing on failover. |

The reprocessing figures above hold while the partition keeps receiving events; the shipped consumer starts a commit on a delivery, a dead letter, or once after a rewound resume's catch-up (timers only retry or follow up a commit already requested), so a quiet partition keeps its last commit (or none) until the next delivery or a graceful detach (#1385).

### 10.4 Recovery on Governor Failover

When a governor fails and a new governor takes over:

1. New governor reads `StreamCursorCheckpointKey/Value` from consensus for all consumer groups on affected partitions.
2. Consumers reconnect and resume from last checkpointed offset.
3. Events between last checkpoint and failure are redelivered (at-least-once). The checkpoint window bounds this only while the partition keeps receiving events: the shipped consumer evaluates the checkpoint trigger on delivery (a dead letter and one catch-up commit after a rewound resume also request one; timers only retry or follow up a commit already requested), so a partition that goes quiet within its first interval after attach has no checkpoint and replays from offset 0 (#1385; the timer-driven diagram in §10.2 is the design, the trailing commit is not yet implemented).
4. Consumer handlers must be idempotent; the checkpoint window bounds redelivery only while the partition keeps receiving events (see item 3).

**Phase 1 limitation:** Ring buffer data is lost on governor failure (no replication). Consumers resume from checkpoint offset but events between checkpoint and failure are gone. Consumers receive `CURSOR_EXPIRED` if the new governor's buffer does not contain the checkpointed offset, and fall back to `auto_offset_reset` policy.

**Phase 2 improvement (AHSE):** With hierarchical storage, sealed segments are persisted to AHSE local disk tier. On governor failover, the new governor loads sealed segments from AHSE — only the current unsealed segment (events since last seal) requires replica recovery. Data loss is bounded to one segment rather than the entire partition.

### 10.5 Stream Replication Durability

Replication durability is governed by two independent stream-level knobs. Both count the owner; `consistency-mode` (Section 3.3) remains the orthogonal *read* knob and is unaffected. Since #1564 they are the unified replication policy shared by streams, durable topics and durable entities, with the same keys in every section (`guarantees.md` §4a); the two replication keys are snake_case, while the other `[streams.X]` keys stay dashed for now.

| Property | Type | Default | Description |
|----------|------|---------|-------------|
| `replication_factor` | int | cluster `[replication] replication_factor` (built-in `3`) | Replication factor (RF): total copies of each partition **including the owner**. The owner plus `replication_factor − 1` follower replicas are placed by HRW (highest-random-weight) over the eligible nodes. A value below 3 is accepted only when the stream declares it (LOUD warning `replication-factor-below-three`: under terminal removal a dead owner never returns, so fewer copies lose a dead owner's partitions); an RF below 3 that came from a default is refused. An RF above the cluster's DESIRED core count is refused (`replication-exceeds-core-count`). |
| `confirmation_factor` | int | `min(cluster [replication] confirmation_factor, RF)` (built-in `2`) | Confirmation factor (CF): copies, **the owner included**, that hold a write before it is client-acked. The owner appends (WAL fsync), then awaits `CF − 1` distinct non-self acks. CF 1 acks on the owner's append alone: one copy is durable, the append and the owner read keep the activation gate, and the ack skips the node lease, the ack-time re-check of lease and ownership, and the owner-role check on the visible advance (warning `confirmation-factor-owner-only`); CF == RF refuses writes when any one replica is lost (warning `confirmation-equals-replication-factor`). |

**Invariant:** `1 ≤ confirmation_factor ≤ replication_factor`. A violation, an RF below 3 taken from a default, or an RF above the desired core count is refused, typed, at deploy (rule `replication-policy-invalid`, or `replication-exceeds-core-count`: the alias is rejected as a binding, the blueprint still publishes with it under `rejectedStreamBindings`, and a slice that uses the alias then fails to load with `UnboundStreamAlias`) and again at activation. The factors resolve once, when the stream's config is committed; a later change of the cluster default affects only streams declared afterwards, and redeclaring a live stream with different factors is refused (`ChangedOnLiveResource` — deploy a new stream to change the policy). Streams created through the Management API take the cluster defaults. `[mechanism: ReplicationDeclaration.resolve]`

**Breaking default (#1564).** A stream that declared no factor used to ack on the owner alone (the old `min-sync-replicas` default 0). CF now defaults to 2, so a publish needs one registered peer. A cluster whose desired core count is below 3 cannot take the default RF (it exceeds the core count), so its streams declare their factors.

**One parse, deploy and runtime (#1549).** A `[streams.X]` section is parsed by `StreamConfigParser` both when the blueprint is validated and when the slice's stream resources are provisioned, so the committed config carries every declared key. Deploy validation applies the parser's rules to the blueprint's `resources.toml` only; at slice activation the same parser, with the same typed refusals, reads the slice's composite configuration (`resources.toml` plus `slice.toml`, node configuration, the KV overlay and environment), so a value an overlay contributes is validated at activation, not at deploy. The accepted keys are exactly `version`, `source`, `role`, `partitions`, `retention`, `retention_value`, `retention_mode`, `max_age`, `max_count`, `max_bytes`, `auto_offset_reset`, `max_event_size`, `consistency`, `replication_factor`, `confirmation_factor`, `compression` and `encryption_key_id`; any other key directly in the section (a record-component name such as `max_event_size_bytes`, or a removed #1564 key — `replicas`, `min-sync-replicas`, `min_sync_replicas` — which is refused naming its replacement, with no alias) is refused under `unknown-stream-key`, naming the key it resembles, and a non-integer value for `partitions`, `replication_factor` or `confirmation_factor` under `stream-key-invalid` (a malformed, overflowing, non-integer or below-minimum value). Before #1549 the provisioning path used the generic record binder, which read snake_case component names and silently resolved everything else from `StreamConfig.DEFAULT`: the then write-ack floor (`min-sync-replicas`, superseded by #1564) was provisioned as 0 and `max_event_size`, `retention*`, `auto_offset_reset`, `consistency`, `compression` and `encryption_key_id` as their defaults, whatever the blueprint declared.

**Durability guarantee (storage):** a write that has been client-acked is held by CF distinct copies before the ack returns, so the *data* survives up to `CF − 1` simultaneous replica failures (owner included) `[design intent — unverified]`. Whether a *promotion* recovers all of it is scoped below. With `confirmation_factor = replication_factor` every follower is caught up to the last acked offset, so any of them can be promoted with zero loss.

**Failover (HRW-elect + catch-up-before-serve):** on owner death the new owner is the next HRW-ranked survivor — election is placement-driven, not ISR-membership-driven. A lagging promotee is held non-authoritative until it catches up to the highest `confirmedOffset` among surviving replicas, then serves. **Losslessness scope:** with `CF = RF`, every client-acked record is on every surviving in-sync replica, so the promoted owner serves the complete acked history (this is the acceptance proven by the `02-chaos` `test-stream-replica-failover.sh` suite). With `CF < RF`, distinct acked offsets may reside on different followers; the multi-survivor catch-up of §10.6 and #1555's promotion gate (the new owner catches up from the highest-head live member before it serves) are the mechanism that makes promotion lossless for every acked record held by a live replica `[design intent — unverified]`.

### 10.6 Multi-survivor promotion catch-up — coverage-union design (#411, 2026-07-04)

Closes the §10.5 losslessness gap for `RF > 2 ∧ CF < RF`. (Written against the pre-#1564 knobs `replicas`/`min-sync`; they are `replication_factor` (RF) and `confirmation_factor` (CF) since #1564.)

**Why a single ahead-survivor is insufficient.** Each surviving replica `r` holds a contiguous
interval `[e_r, w_r]` of the partition — contiguous because live replication applies in order
(`applyContiguous`) and backfill fills from a starting offset; but `e_r > 0` is possible (a
replica placed late by the reconcile edge backfills from the then-earliest retained offset and
holds a **suffix**). With per-record ack quorums of size `CF − 1 < RF − 1`, different
acked records may be held by different followers. Max-tail-only catch-up pulls one interval and
can miss acked records that only another survivor holds.

**Coverage-union catch-up (normative):**

1. **Probe all** registered non-self replicas — `ReplicaWatermarkProbe` extended to return the
   full held interval `(earliestAvailable, confirmedTail)`, not the tail alone.
2. Needed range = `[promotee_tail + 1 .. max_r(w_r)]`.
3. **Plan per-run sources**: walk the needed range in offset order; for each uncovered run pick a
   reachable survivor whose interval covers it (prefer the survivor covering the longest run —
   fewest source switches). Pull through the existing `CatchupTransport`; appends use the
   epoch-adopting recovery path (§10.5 fence intact); apply strictly in offset order across
   source switches.
4. Promote to `CAUGHT_UP@max_tail` only when the union is applied contiguously.
5. **Uncoverable run** (no reachable survivor holds it): hold non-authoritative in the bounded
   wait (`escapeOwnerCatchup`) while the holder is merely unreachable; once membership confirms
   the holder dead, promote at the highest contiguously-covered offset and emit an explicit,
   operator-visible **`PROMOTION_GAP` event** (offset range + last known holder) — degraded
   recovery is reported, never silent.

**Guarantee statement (post-implementation):** promotion recovers *every acked record held by at
least one reachable surviving replica* — the information-theoretic maximum. Acked records whose
entire ack quorum (CF copies) is lost are unrecoverable by any mechanism and are reported
via `PROMOTION_GAP`; their exposure is bounded by the CF the writer chose (§10.5).

**Validation gate:** implementing this section was the precondition for relaxing the
`CF == RF` constraint in `durable-pubsub-spec.md` §3, and requires an `RF = 3,
CF = 2` failover scenario in `02-chaos` (kill the owner after acks routed via different
followers; assert union recovery). (The relaxation itself is superseded by #1564, know 267792392: durable
topics accept CF < RF, lossless via #1555's promotion gate; the `02-chaos` scenario is not claimed here.)

**Companion #411 items (decided):**
- `KVStoreSerializer` stream-config wire format gains a leading **schema-version tag** and
  per-stream skip-on-parse-fail (quarantine + log, not map-wide abort) **before** it is wired to
  any snapshot/persistence path. (Today: test-only, zero production callers.)
- Startup **WARN** when `RF ≥ 3 ∧ CF ≤ 1` (placement redundancy with a zero peer-ack
  floor — legal, Kafka-consistent, surprising; §10.5 note made loud at boot). (Superseded by #1564: CF 1 raises
  the declaration warning `confirmation-factor-owner-only` at deploy and activation.)
- `@Contract` on `PartitionBackfill.ackBackfillToOwner` / `DefaultReplicationManager.recordSurvivorConfirmed`
  — fold into the same-file touch that implements this section.

---

## 11. CDM Integration

### 11.1 Stream Lifecycle

CDM manages stream lifecycle alongside slices:

**On blueprint deploy:**
1. CDM reads `[streams.*]` sections from the blueprint's `resources.toml`.
2. For each stream, CDM writes a `StreamMetadataKey/Value` to consensus.
3. CDM computes partition-to-governor mappings using the hash ring.
4. Governors watching `stream-meta/*` create `OffHeapRingBuffer` instances for their assigned partitions.

**On blueprint undeploy:**
1. CDM deletes `StreamMetadataKey` from consensus.
2. Governors destroy ring buffers and release memory.
3. CDM deletes associated `StreamPartitionAssignmentKey` (shipped as `ConsumerAssignmentKey`, #1271) and `StreamCursorCheckpointKey` entries.

### 11.2 Consumer Group Management

When CDM detects a slice with stream subscription manifest entries:
1. CDM reads the `stream.subscriptions.*` properties from the manifest.
2. CDM writes `StreamRegistrationKey/Value` to consensus.
3. CDM computes or updates partition assignments (`StreamPartitionAssignmentKey/Value`; shipped as the leader's per-partition `ConsumerAssignmentKey/Value`, #1271).
4. The consumer runtime on the assigned node begins consuming.

### 11.3 Consumer Lag-Based Autoscaling

CDM extends its existing autoscaling logic with consumer lag as a signal:

```java
/// Scaling decision for stream consumer slices.
///
/// Inputs:
///   - consumerLag: events behind head per partition, aggregated
///   - lagGrowthRate: is lag increasing, stable, or decreasing?
///   - currentInstances: current consumer slice instance count
///   - maxInstances: max from blueprint config
///
/// Decision:
///   if (consumerLag > lagThreshold && lagGrowthRate > 0 && currentInstances < maxInstances)
///       -> scale up
///   if (consumerLag == 0 && currentInstances > minInstances)
///       -> scale down (with cooldown)
```

**Lag threshold:** Configurable per consumer group. Default: `1000` events sustained for 30 seconds.

**Scaling limits:** Consumer instances cannot exceed partition count (each partition is assigned to at most one consumer in a group).

### 11.4 Stream Health Metrics

The governor reports stream metrics in `WorkerGroupHealthReport`:

```java
record StreamPartitionMetrics(
    String streamName,
    int partitionIndex,
    long headOffset,
    long tailOffset,
    long eventCount,
    long memoryUsedBytes,
    double produceRatePerSecond,    // windowed 1-minute average
    Map<String, Long> consumerLag   // consumer group -> events behind head
) {}
```

These metrics feed into:
- CDM autoscaling decisions (consumer lag).
- Management API / CLI stream status.
- Micrometer metrics export (Prometheus).

### 11.5 Management API Extensions

New endpoints for stream management:

| Method | Path | Description |
|--------|------|-------------|
| GET | `/api/v1/streams` | List all streams with partition counts and status |
| GET | `/api/v1/streams/{namespace}/{stream}/{version}` | Stream detail: partitions, offsets, consumer groups |
| GET | `/api/v1/streams/{namespace}/{stream}/{version}/consumers` | Consumer groups with lag and assignment details |
| POST | `/api/v1/streams/{namespace}/{stream}/{version}/consumers/{group}/reset` (proposed; not implemented) | Reset consumer group cursor to earliest/latest |
| POST | `/api/v1/streams/{namespace}/{stream}/{version}/consumers/{group}/skip` (proposed; not implemented) | Skip current event (for stalled consumers) |

---

## 12. CDC Adapter

### 12.1 KV-Store Change Notification to Typed Stream

A thin adapter that bridges KV-Store change notifications to a typed stream. When a KV-Store key matching a pattern changes, the adapter publishes a change event to a stream.

### 12.2 Configuration

```toml
[streams.kv-changes]
partitions = 4
retention = "time"
retention_value = "1h"

[cdc.kv-to-stream]
source = "kv-store"
key-pattern = "slice-target/*"     # KV key pattern to watch
target-stream = "kv-changes"       # Target stream name
```

### 12.3 Change Event Type

```java
@Codec
public record KvChangeEvent(
    @PartitionKey String key,
    String oldValue,    // serialized, empty for creates
    String newValue,    // serialized, empty for deletes
    ChangeType changeType,
    long timestamp
) {
    public enum ChangeType { PUT, DELETE }
}
```

### 12.4 Implementation

The CDC adapter runs on core nodes (which have direct access to KV-Store state). It watches the KV-Store for changes matching the configured pattern and publishes `KvChangeEvent` instances to the target stream.

```java
/// CDC adapter: watches KV-Store changes and publishes to a stream.
/// Runs on the leader node (CDM host) to avoid duplicate change events.
///
/// Integration point: registers as a KV-Store mutation listener
/// in the consensus module.
```

### 12.5 Resource Qualifier

```java
// No user-facing resource qualifier needed for CDC.
// CDC is configured in TOML and runs automatically as part of the runtime.
// Consumers of CDC events use standard @StreamSubscriber annotations
// on the target stream.
```

---

## 13. Module Structure

### 13.1 New Maven Modules

#### `aether/aether-stream` (core streaming runtime)

```xml
<artifactId>aether-stream</artifactId>
```

**Contains:**
- `OffHeapRingBuffer` — ring buffer implementation
- `StreamPartitionManager` — partition lifecycle, produce/consume coordination
- `StreamConsumerRuntime` — push subscription, cursor management, error handling
- `StreamProducerProxy` — `StreamPublisher<T>` implementation
- `StreamAccessProxy` — `StreamAccess<T>` implementation
- `StreamResourceFactory` — SPI `ResourceFactory` for stream resource provisioning

**Dependencies:**
- `aether/slice` (KV types, AetherKey/AetherValue)
- `aether/slice-api` (StreamPublisher, StreamSubscriber, StreamAccess, PartitionKey)
- `core` (Result, Option, Promise)
- `integrations/serialization` (Codec runtime)

#### `aether/slice-api` (API additions only)

Add to existing module:
- `StreamPublisher<T>` interface
- `StreamSubscriber` marker interface
- `StreamAccess<T>` interface
- `@PartitionKey` annotation

No new module needed -- these are API types used by slice developers.

### 13.2 Modified Modules

| Module | Changes |
|--------|---------|
| `aether/slice-api` | Add `StreamPublisher`, `StreamSubscriber`, `StreamAccess`, `@PartitionKey` |
| `aether/slice` | Add new `AetherKey`/`AetherValue` variants for stream state |
| `jbct/slice-processor` | Add stream publisher/subscriber/access detection, manifest generation, `@PartitionKey` processing, bump `ENVELOPE_FORMAT_VERSION` to 7 |
| `aether/aether-invoke` | Add `StreamResourceFactory` SPI (or add to existing `ResourceFactory` registry) |
| `aether/aether-deployment` | CDM stream lifecycle, partition assignment, consumer lag scaling |
| `aether/aether-control` | Management API routes for stream status, cursor reset |
| `aether/node` | Wire `aether-stream` into node startup, register stream resource factories |
| `aether/cli` | CLI commands for stream management |

### 13.3 Dependency Graph

```
slice-api (interfaces + annotations)
    |
    v
slice (KV types)
    |
    v
aether-stream (runtime implementation)
    |
    +---> aether-invoke (resource factory registration)
    +---> aether-deployment (CDM integration)
    +---> aether-control (management API)
    +---> node (wiring)
```

---

## 14. Implementation Phases

### Phase 1: Core Streaming (8-10 weeks)

**Sprint 1 (2 weeks): API + Processor**
- Add `StreamPublisher<T>`, `StreamSubscriber`, `StreamAccess<T>`, `@PartitionKey` to `slice-api`
- Annotation processor changes: detection, validation, manifest generation
- Bump `ENVELOPE_FORMAT_VERSION` to 7
- Unit tests for processor

**Sprint 2 (2 weeks): Ring Buffer + KV Types**
- `OffHeapRingBuffer` implementation with full test suite
- New `AetherKey`/`AetherValue` types
- `StreamPartitionManager` with produce/consume operations
- Retention modes (time, count, size)
- Unit tests and benchmarks

**Sprint 3 (2 weeks): Consumer Runtime**
- `StreamConsumerRuntime`: push subscriptions, cursor tracking
- Single event + batch delivery
- Error handling (retry, skip, stall)
- Consumer group assignment via CDM
- Checkpoint protocol

**Sprint 4 (2 weeks): CDM + Integration**
- CDM stream lifecycle (create/destroy)
- Partition assignment and rebalancing
- Management API endpoints
- CLI commands
- Integration tests with Forge

**Sprint 5 (1 week): Polish**
- Co-located direct delivery (§6.9) — not implemented at `ccba0dba5`
- Cross-governor produce routing
- Dead-letter stream support
- Documentation

### Phase 1+ (2-3 weeks)

- Consumer lag-based autoscaling in CDM
- CDC adapter (KV-Store change notifications to stream)
- Micrometer metrics for streams (produce rate, consumer lag, buffer usage)

### Phase 2 (6-8 weeks)

- Governor-push replication to worker replicas
- Governor failover recovery from replicas
- Strong consistency (Rabia produce path)
- Consumer read_preference (leader vs replica)
- AHSE integration: sealed ring buffer segments stored as content-addressed blocks through `storage.stream-events` instance (ring buffer becomes read cache)
- Tier-aware retention: memory + disk + S3 retention configured independently per AHSE storage instance

### Phase 3 (8-10 weeks)

- Transactional cursor commits via PostgreSQL (exactly-once consumer semantics) — *not wired in production (#2201); consumers are at-least-once today*
- Log compaction (AHSE-native: compact blocks per key, store result as new block)
- Compound retention policies
- Cold-tier replay: consumers reading historical data served from AHSE disk/S3 tiers transparently (same API, higher latency)

### Total Effort Estimate

| Phase | Scope | Duration |
|-------|-------|----------|
| Phase 1 | Core streaming | 8-10 weeks |
| Phase 1+ | CDM autoscaling, CDC, metrics | 2-3 weeks |
| Phase 2 | Replication, strong consistency | 6-8 weeks |
| Phase 3 | Persistence, transactions, compaction | 8-10 weeks |

---

## 15. Testing Strategy

### 15.1 Unit Tests

| Component | Tests |
|-----------|-------|
| `OffHeapRingBuffer` | Append/read, capacity eviction, time-based eviction, size-based eviction, concurrent read, empty buffer, full buffer, offset wraparound |
| `@PartitionKey` processing | Single field, no field (round-robin), multiple fields (compile error), non-record (compile error) |
| Partition routing | Key-based routing determinism, round-robin distribution, partition count changes |
| Cursor management | Checkpoint write/read, recovery from checkpoint, expired cursor handling |
| Error handling | Retry with backoff, skip, stall, dead-letter publish |
| Manifest generation | Stream publisher/subscriber/access properties, event type classes, batch flag |

**Naming convention:** `methodName_scenario_expectation()` per project standard.

### 15.2 Integration Tests (Forge)

| Test | Description |
|------|-------------|
| `publishAndConsume_singlePartition_eventsDeliveredInOrder` | Single-partition stream, one producer, one consumer. Verify ordering. |
| `publishAndConsume_multiPartition_eventsRoutedByKey` | Multi-partition stream, publish events with partition keys. Verify key-based routing. |
| `consumerGroup_multipleConsumers_partitionsDistributed` | Deploy multiple consumer instances. Verify each gets a subset of partitions. |
| `consumerRebalance_consumerLeaves_partitionsReassigned` | Remove a consumer instance. Verify orphaned partitions reassigned. |
| `cursorCheckpoint_governorRestart_consumeResumesFromCheckpoint` | Checkpoint cursors, restart governor, verify consumption resumes from checkpoint. |
| `batchConsumer_batchSize10_eventsDeliveredInBatches` | Configure batch_size=10, verify handler receives lists of 10. |
| `retention_timeBasedEviction_oldEventsRemoved` | Publish events, wait for retention window, verify old events are evicted. |
| `errorHandling_retryExhausted_eventSentToDeadLetter` | Configure retry + DLQ, fail processing, verify event appears in DLQ stream. |

### 15.3 E2E Tests (Multi-Node Cluster)

| Test | Description |
|------|-------------|
| `crossNodeProduce_producerOnDifferentNode_eventDelivered` | Producer on node A, partition owner on node B. Verify event is routed and delivered. |
| `governorFailover_partitionOwnerDies_consumptionResumes` | Kill governor owning partitions. Verify new governor takes over, consumers resume. |
| `scalingTest_consumerLag_autoscaleUp` | Generate high produce rate, verify CDM scales up consumer instances based on lag. |

### 15.4 Performance Benchmarks

| Benchmark | Target |
|-----------|--------|
| Single-partition produce throughput | > 500K events/s (co-located, 100B events) |
| Single-partition produce latency (co-located) | < 10 microseconds p99 |
| Cross-node produce latency | < 2ms p99 |
| Ring buffer memory overhead per event | < 40 bytes (index entry + header amortization) |
| Checkpoint consensus overhead | < 1ms per checkpoint |

---

## References

### Internal
- [In-Memory Streams Exploratory Spec](in-memory-streams-spec.md) -- full design exploration and decision rationale
- [Hierarchical Storage Engine (AHSE) Spec](future/hierarchical-storage-spec.md) -- tiered storage for streaming persistence, content store, and artifact storage
- [KV-Store Scalability Analysis](../.internal/kv-store-scalability.md) -- consensus data budget
- [Slice API Reference](../reference/slice-api.md) -- `@ResourceQualifier`, manifest format, factory generation
- [Envelope Versioning](../contributors/envelope-versioning.md) -- `ENVELOPE_FORMAT_VERSION` policy

### External
- [Apache Kafka Partitioner](https://kafka.apache.org/documentation/#producerconfigs_partitioner.class) -- key-based partition routing reference
- [LMAX Disruptor](https://lmax-exchange.github.io/disruptor/) -- ring buffer mechanical sympathy patterns
- [Java Foreign Function & Memory API](https://docs.oracle.com/en/java/javase/22/core/foreign-function-and-memory-api.html) -- `MemorySegment`, `Arena` usage
- [Chronicle Queue](https://chronicle.software/chronicle-queue/) -- off-heap queue patterns for Java
