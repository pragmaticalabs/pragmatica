// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.api.routes;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.pragmatica.aether.api.ManagementApiResponses.StreamReplicasResponse;
import org.pragmatica.aether.api.ManagementServerError;
import org.pragmatica.aether.management.route.ManagementRoute;
import org.pragmatica.aether.node.ManageableNode;
import org.pragmatica.aether.slice.PublishOutcomeUnknown;
import org.pragmatica.aether.slice.ReadPreference;
import org.pragmatica.aether.slice.RetentionDimensions;
import org.pragmatica.aether.slice.RetentionPolicy;
import org.pragmatica.aether.slice.StreamConfig;
import org.pragmatica.aether.slice.kvstore.AetherKey.StreamConfigKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.StreamConfigValue;
import org.pragmatica.aether.slice.resource.ResourceAddress;
import org.pragmatica.aether.slice.stream.DeclarationDefaults;
import org.pragmatica.aether.slice.stream.PublishOutcome;
import org.pragmatica.aether.slice.stream.StreamNamespacesService;
import org.pragmatica.aether.slice.stream.StreamRegistry;
import org.pragmatica.aether.slice.stream.StreamRegistryEntry;
import org.pragmatica.aether.slice.stream.StreamVersionSpec;
import org.pragmatica.aether.stream.OffHeapRingBuffer.RawEvent;
import org.pragmatica.aether.stream.StreamCreateOutcome;
import org.pragmatica.aether.stream.StreamError;
import org.pragmatica.aether.stream.StreamPartitionManager;
import org.pragmatica.aether.stream.StreamReadRouter;
import org.pragmatica.aether.stream.StreamWriteRouter;
import org.pragmatica.aether.stream.consumer.ConsumerGroupCoordinator;
import org.pragmatica.aether.stream.consumer.ConsumerGroupCoordinator.ConsumerInfo;
import org.pragmatica.http.HttpError;
import org.pragmatica.http.HttpStatus;
import org.pragmatica.http.routing.PathParameter;
import org.pragmatica.http.routing.QueryParameter;
import org.pragmatica.http.routing.Route;
import org.pragmatica.http.routing.RouteSource;
import org.pragmatica.aether.stream.forward.StreamForwardError;
import org.pragmatica.aether.stream.forward.StreamForwardHandler;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.parse.TimeSpan;
import org.pragmatica.lang.utils.Causes;


/// HTTP route surface for stream namespaces — spec event-stream-namespaces §12.
///
/// Routes are addressed by `(namespace, stream, version)` path segments. The legacy flat
/// `?streamName=` query-string routes were removed in Wave 4A; clients use the path-based
/// shape exclusively.
///
/// `system:*` write enforcement (§12.2 — 405 Method Not Allowed regardless of role) is
/// implemented at the `ManagementServer` security pipeline, not here, so the check
/// short-circuits before role evaluation.
public final class StreamApiRoutes implements RouteSource {
    private static final Cause STREAM_NOT_FOUND = ManagementServerError.NotFound.literal("Stream not found");

    private static final Cause GROUP_NOT_FOUND = ManagementServerError.NotFound.literal("Consumer group not found");

    private static final int DEFAULT_PARTITIONS = 4;

    /// #968: the body-carried create's refusals all carry a status. `Missing stream name` used to be
    /// a bare `Causes.cause`, which `ProblemResponses` renders as 500 — a client error reported as a
    /// server failure. The system-name refusal carries the status the pre-auth path gate answers
    /// with (405, see `ManagementServer.rejectSystemStreamWrite`) for the same reason (#742 review).
    private static final Cause MISSING_STREAM_NAME = HttpError.httpError(HttpStatus.BAD_REQUEST,
                                                                         Causes.cause("Missing stream name"));

    private static final Cause SYSTEM_STREAM_NAME_FORBIDDEN = HttpError.httpError(HttpStatus.METHOD_NOT_ALLOWED,
                                                                                  Causes.cause("Cannot create a stream using a reserved system stream name"));

    /// #524: pre-fix hardwired publish target, preserved as the explicit default for an omitted
    /// `partition` field so existing callers see unchanged behavior.
    private static final int DEFAULT_PUBLISH_PARTITION = 0;

    private final Supplier<ManageableNode> nodeSupplier;
    private final StreamNamespacesService namespacesService;
    private final ConsumerGroupCoordinator coordinator;

    private StreamApiRoutes(Supplier<ManageableNode> nodeSupplier,
                            StreamNamespacesService namespacesService,
                            ConsumerGroupCoordinator coordinator) {
        this.nodeSupplier = nodeSupplier;
        this.namespacesService = namespacesService;
        this.coordinator = coordinator;
    }

    /// Factory keeps `registry` in the signature for compatibility with the upstream wiring point;
    /// it is unused at the route layer in Wave 4A — group enumeration is via the coordinator's
    /// per-group status map. The parameter will become live in Wave 4B when durable group
    /// enumeration lands as a first-class registry query.
    @SuppressWarnings("unused")
    public static StreamApiRoutes streamApiRoutes(Supplier<ManageableNode> nodeSupplier,
                                                  StreamNamespacesService namespacesService,
                                                  ConsumerGroupCoordinator coordinator,
                                                  org.pragmatica.aether.stream.consumer.ConsumerGroupRegistry registry) {
        return new StreamApiRoutes(nodeSupplier, namespacesService, coordinator);
    }

    // ====================== DTOs ======================
    public record StreamSummary(String namespace,
                                String stream,
                                String version,
                                int refCount,
                                long registeredAtEpochMs) {
        static StreamSummary fromEntry(StreamRegistryEntry entry) {
            return new StreamSummary(entry.address().namespace().value(),
                                     entry.address().name().value(),
                                     entry.address().version().asString(),
                                     entry.refCount(),
                                     entry.registeredAtEpochMillis());
        }
    }

    public record StreamListResponse(List<StreamSummary> streams) {}

    public record VersionsListResponse(String namespace, String stream, List<StreamSummary> versions) {}

    public record StreamMetadataResponse(String namespace,
                                         String stream,
                                         String version,
                                         int refCount,
                                         int partitionCount,
                                         long maxEvents,
                                         long maxBytes,
                                         long maxAgeMs,
                                         long registeredAtEpochMs,
                                         String registeredBy) {
        /// #1478: `partitionCount` is the stream's DECLARED count, read by the caller from the committed
        /// stream config — the registry entry does not carry it, and a constant here reported 4 for a
        /// stream created with 1.
        static StreamMetadataResponse fromEntry(StreamRegistryEntry entry, int partitionCount) {
            var retention = entry.retention();

            return new StreamMetadataResponse(entry.address().namespace().value(),
                                              entry.address().name().value(),
                                              entry.address().version().asString(),
                                              entry.refCount(),
                                              partitionCount,
                                              retention.maxCount(),
                                              retention.maxBytes(),
                                              retention.maxAgeMs(),
                                              entry.registeredAtEpochMillis(),
                                              entry.registeredBy().name());
        }
    }

    /// `partition` is optional (absent/`null` on the wire keeps the pre-#524 default: partition 0).
    /// Management-API publish writes UNTYPED bytes — there is no event class to read an
    /// `@PartitionKey` from, so unlike the app publish path (#507) an explicit partition here is the
    /// operator choosing a target directly, never key-based routing.
    public record PublishRequest(String data, Option<Integer> partition) {}

    public record PublishResponse(String address, long offset) {}

    /// #1342: a batch is not atomic, so the response carries one outcome per request item, in request order,
    /// and the counts are derived from them. `published` items are durably in the log at `offset`; an
    /// `OUTCOME_UNKNOWN` item was refused or timed out AFTER it may have been appended (#1236) — retrying it can
    /// duplicate; a `NOT_ATTEMPTED` item was rejected before any write and is safe to retry. The former
    /// `Result.allOf` fold reported one failure and discarded the offsets that DID land.
    ///
    /// #1354 (OWNER ruling): the HTTP status is a function of the item statuses and is derived HERE, nowhere else
    /// ([#httpStatus]): every item `PUBLISHED` answers `200`; anything else — a partial batch, or one where none
    /// is published — answers `207` with this same body. A client that reads only the status can therefore no longer
    /// mistake a partial batch for success.
    public record PublishBatchResponse(String address,
                                       int published,
                                       int notPublished,
                                       List<PublishItemOutcome> outcomes) implements StatusBearingResponse {
        @Override
        public HttpStatus httpStatus() {
            return outcomes.stream()
                           .allMatch(item -> item.status() == PublishItemStatus.PUBLISHED)
                   ? HttpStatus.OK
                   : HttpStatus.MULTI_STATUS;
        }
    }

    public record PublishItemOutcome(int index, PublishItemStatus status, Option<Long> offset, Option<String> cause) {}

    public enum PublishItemStatus {
        PUBLISHED,
        OUTCOME_UNKNOWN,
        NOT_ATTEMPTED
    }

    public record GroupCreateRequest(String groupId, Option<String> initialPosition) {}

    public record GroupResponse(String address, String groupId, String status) {}

    public record GroupListResponse(String address, List<GroupSummary> groups) {}

    public record GroupSummary(String groupId, Map<String, List<ConsumerInfo>> consumersByStream) {}

    /// #1224: `partitions` is optional (absent/`null` on the wire keeps [#DEFAULT_PARTITIONS], the
    /// same default the legacy body-carried create used).
    ///
    /// #3334 (G36): the optional declaration fields `maxAge` (a time span, `"24h"`), `maxBytes` and `maxCount` bound the
    /// stream's retention like `[retention]` does in TOML; absent keeps the declaration defaults
    /// ([DeclarationDefaults]), and a field given is DECLARED so `RetentionEnforcer` cuts by it.
    public record CreateRequest(Option<Integer> partitions,
                                Option<String> maxAge,
                                Option<Long> maxBytes,
                                Option<Long> maxCount) {
        /// The pre-#3334 shape: partitions only, every declaration field at its default.
        public CreateRequest(Integer partitions) {
            this(Option.option(partitions), Option.none(), Option.none(), Option.none());
        }
    }

    /// Legacy body-carried `POST /streams` (#968): `name` is a catalog address `namespace:stream:version`.
    /// The declaration fields are those of [CreateRequest] (#3334).
    public record StreamCreateRequest(String name,
                                      Option<Integer> partitions,
                                      Option<String> maxAge,
                                      Option<Long> maxBytes,
                                      Option<Long> maxCount) {
        /// The pre-#3334 shape: name and partitions only.
        public StreamCreateRequest(String name, Integer partitions) {
            this(name, Option.option(partitions), Option.none(), Option.none(), Option.none());
        }
    }

    public record StreamCreateResponse(String name, int partitions, String status) {}

    public record CreateResponse(String address, String status) {}

    public record DeleteResponse(String address, String status) {}

    /// Spec event-stream-namespaces §16: paginated polling read used by `aether stream tail` and
    /// scripted operator polling. Each request returns events from `fromOffset` (inclusive) up to
    /// `maxEvents` records; the `nextOffset` field tells the caller where to resume on the next
    /// poll, and `hasMore` is `true` iff the page filled to `maxEvents` (meaning the producer
    /// likely has more queued than fit in this page).
    public record StreamEventsResponse(String address, List<EventEntry> events, long nextOffset, boolean hasMore) {}

    public record EventEntry(long offset, Instant timestamp, int partition, String payload) {}

    /// Legacy CLI-facing read shape (`aether stream read`) — a flat event list, distinct from
    /// [StreamEventsResponse]'s offset-cursor pagination used by the newer polling-tail endpoint.
    /// Kept separate rather than consolidated: unifying them is a CLI-facing contract change outside
    /// this migration's scope.
    public record ReadEventsResponse(List<EventRecord> events) {
        static ReadEventsResponse readEventsResponse(List<EventRecord> events) {
            return new ReadEventsResponse(events);
        }
    }

    public record EventRecord(long offset, String data, long timestamp) {
        static EventRecord eventRecord(RawEvent event) {
            return new EventRecord(event.offset(), new String(event.data(), StandardCharsets.UTF_8), event.timestamp());
        }
    }

    @Override
    public Stream<Route<?>> routes() {
        return Stream.of(
        // ---------- Read routes (ALL_AUTHENTICATED via GET) ----------
        ManagementRoutes.<StreamListResponse> route(ManagementRoute.STREAMS_LIST)
                        .withQuery(QueryParameter.aString("namespace"),
                                   QueryParameter.aInteger("limit"),
                                   QueryParameter.aString("cursor"))
                        .toResult(this::listStreams)
                        .asJson(),
                         ManagementRoutes.<VersionsListResponse> route(ManagementRoute.STREAMS_VERSIONS_LIST)
                                         .withPath(PathParameter.aString(),
                                                   PathParameter.aString())
                                         .toResult(this::listVersions)
                                         .asJson(),
                         ManagementRoutes.<StreamMetadataResponse> route(ManagementRoute.STREAMS_LATEST)
                                         .withPath(PathParameter.aString(),
                                                   PathParameter.aString(),
                                                   PathParameter.spacer("latest"))
                                         .toResult(this::resolveLatest)
                                         .asJson(),
                         ManagementRoutes.<StreamMetadataResponse> route(ManagementRoute.STREAMS_METADATA)
                                         .withPath(PathParameter.aString(),
                                                   PathParameter.aString(),
                                                   PathParameter.aString())
                                         .toResult(this::streamMetadata)
                                         .asJson(),
        // #742 fold: registration must reproduce every trailing token
        // ManagementRoute.STREAM_GET/PARTITION/REPLICAS declare via the
        // interleaved-tokens constructor (ManagementRoute.java:400-480), not just
        // the real path params — RequestContext.matchPath binds every declared
        // slot positionally (spacer or real) and RequestRouter's arity check
        // rejects a withPath() that's short one slot. The earlier 4-arg form here
        // omitted the interior literal, making these routes unreachable via the
        // CLI-assembled URL (silent 404, not a dispatch to the wrong handler).
                         ManagementRoutes.<StreamRoutes.StreamInfoResponse> route(ManagementRoute.STREAM_GET)
                                         .withPath(PathParameter.aString(),
                                                   PathParameter.aString(),
                                                   PathParameter.aString(),
                                                   PathParameter.spacer("info"))
                                         .to(this::streamInfo)
                                         .asJson(),
                         ManagementRoutes.<StreamRoutes.PartitionDetail> route(ManagementRoute.STREAM_PARTITION)
                                         .withPath(PathParameter.aString(),
                                                   PathParameter.aString(),
                                                   PathParameter.aString(),
                                                   PathParameter.spacer("partitions"),
                                                   PathParameter.aInteger())
                                         .to(this::partitionDetail)
                                         .asJson(),
                         ManagementRoutes.<StreamRoutes.StreamConsumersResponse> route(ManagementRoute.STREAM_CONSUMERS)
                                         .withPath(PathParameter.aString(),
                                                   PathParameter.aString(),
                                                   PathParameter.aString(),
                                                   PathParameter.spacer("consumers"))
                                         .to(this::streamConsumers)
                                         .asJson(),
                         ManagementRoutes.<StreamReplicasResponse> route(ManagementRoute.STREAM_REPLICAS)
                                         .withPath(PathParameter.aString(),
                                                   PathParameter.aString(),
                                                   PathParameter.aString(),
                                                   PathParameter.spacer("replicas"),
                                                   PathParameter.aInteger())
                                         .toResult(this::replicaDetail)
                                         .asJson(),
        // rc4 FLAG 2 ruling: `from`/`max`/`readPreference` are three independent query
        // params, not the earlier composite `readOptions=from,max,readPreference` string.
        // Raising `Route.PathBuilder4`'s query-arity ceiling (1 -> 3, `PathQueryBuilder4_3`)
        // was additive — `Fn6..Fn15` already existed in `core/Functions`, only the
        // hand-authored combinator was missing — so the composite's reason for existing
        // (the DSL had no room) no longer holds.
        //
        // #742 fold: this registration had the same spacer-interleave defect described
        // above STREAM_GET/PARTITION/REPLICAS — 4 plain path params with no slot for the
        // interior `spacer("read")` literal `ManagementRoute.STREAM_READ` declares, making
        // it unreachable via the CLI-assembled URL. Fixing it needs a 5-path + 3-query
        // builder, one slot past `PathQueryBuilder4_3`'s ceiling — hence `PathQueryBuilder5_3`
        // (integrations/http-routing/Route.java), the same kind of additive extension the
        // comment above already describes. `readLiteral` binds the trailing `spacer("read")`
        // segment — see partitionDetail's `partitionsLiteral` javadoc for why an unused
        // literal parameter is required rather than filtered out.
                         ManagementRoutes.<ReadEventsResponse> route(ManagementRoute.STREAM_READ)
                                         .withPath(PathParameter.aString(),
                                                   PathParameter.aString(),
                                                   PathParameter.aString(),
                                                   PathParameter.spacer("read"),
                                                   PathParameter.aInteger())
                                         .withQuery(QueryParameter.aLong("from"),
                                                    QueryParameter.aInteger("max"),
                                                    QueryParameter.aString("readPreference"))
                                         .to(this::readEvents)
                                         .asJson(),
                         ManagementRoutes.<GroupListResponse> route(ManagementRoute.STREAMS_GROUPS_LIST)
                                         .withPath(PathParameter.aString(),
                                                   PathParameter.aString(),
                                                   PathParameter.aString(),
                                                   PathParameter.spacer("groups"))
                                         .toResult(this::listGroups)
                                         .asJson(),
        // ---------- Tail subscription (Wave 6B: SSE/WebSocket deferred to issue #212) ----------
                         ManagementRoutes.<StreamMetadataResponse> route(ManagementRoute.STREAMS_TAIL)
                                         .withPath(PathParameter.aString(),
                                                   PathParameter.aString(),
                                                   PathParameter.aString(),
                                                   PathParameter.spacer("tail"))
                                         .toResult(this::tailDeferred)
                                         .asJson(),
        // ---------- Polling-based paginated event read (Wave 6B; RC1) ----------
                         ManagementRoutes.<StreamEventsResponse> route(ManagementRoute.STREAMS_EVENTS)
                                         .withPath(PathParameter.aString(),
                                                   PathParameter.aString(),
                                                   PathParameter.aString(),
                                                   PathParameter.spacer("events"))
                                         .withQuery(QueryParameter.aLong("fromOffset"),
                                                    QueryParameter.aInteger("maxEvents"))
                                         .to(this::streamEvents)
                                         .asJson(),
        // ---------- #1399: raw engine-key reads for the reserved-kind (`topic:`, `entity:`) streams ----------
                         ManagementRoutes.<StreamEventsResponse> route(ManagementRoute.STREAM_ENGINE_EVENTS)
                                         .withPath(PathParameter.aString(),
                                                   PathParameter.spacer("events"))
                                         .withQuery(QueryParameter.aLong("fromOffset"),
                                                    QueryParameter.aInteger("maxEvents"))
                                         .to(this::streamEngineEvents)
                                         .asJson(),
                         ManagementRoutes.<StreamRoutes.StreamConsumersResponse> route(ManagementRoute.STREAM_ENGINE_CONSUMERS)
                                         .withPath(PathParameter.aString(),
                                                   PathParameter.spacer("consumers"))
                                         .to(this::streamEngineConsumers)
                                         .asJson(),
        // ---------- Write routes (OPERATOR_AND_ABOVE for /api/streams) ----------
        // #968: the legacy body-carried create, moved here from StreamRoutes so it shares the
        // catalog-registering chain below (createAtAddress) instead of minting rings under a name no
        // catalog read could ever find. Same 0-path-param POST bucket it always had.
                         ManagementRoutes.<StreamCreateResponse> route(ManagementRoute.STREAM_CREATE)
                                         .withBody(StreamCreateRequest.class)
                                         .toResult(this::createStream)
                                         .asJson(),
        // #1224: catalog-addressed create — registers the catalog entry AND materializes the rings,
        // the two writes the old body-carried STREAM_CREATE only did the second of (never appeared in
        // `streams list`, which reads the registry). Same bare 3-path-param shape as STREAMS_DELETE;
        // the POST method alone disambiguates it from STREAMS_METADATA's GET on the same bucket.
                         ManagementRoutes.<CreateResponse> route(ManagementRoute.STREAMS_CREATE)
                                         .withPath(PathParameter.aString(),
                                                   PathParameter.aString(),
                                                   PathParameter.aString())
                                         .withBody(CreateRequest.class)
                                         .toResult(this::createStream)
                                         .asJson(),
                         ManagementRoutes.<PublishResponse> route(ManagementRoute.STREAMS_PUBLISH)
                                         .withPath(PathParameter.aString(),
                                                   PathParameter.aString(),
                                                   PathParameter.aString(),
                                                   PathParameter.spacer("publish"))
                                         .withBody(PublishRequest.class)
                                         .to((ns, stream, version, _, request) -> publishEvent(ns,
                                                                                               stream,
                                                                                               version,
                                                                                               request))
                                         .asJson(),
                         ManagementRoutes.<PublishBatchResponse> route(ManagementRoute.STREAMS_PUBLISH_BATCH)
                                         .withPath(PathParameter.aString(),
                                                   PathParameter.aString(),
                                                   PathParameter.aString(),
                                                   PathParameter.spacer("publish-batch"))
                                         .withBody(PublishRequest[].class)
                                         .to(this::publishBatch)
                                         .asJson(),
                         ManagementRoutes.<GroupResponse> route(ManagementRoute.STREAMS_GROUP_CREATE)
                                         .withPath(PathParameter.aString(),
                                                   PathParameter.aString(),
                                                   PathParameter.aString(),
                                                   PathParameter.spacer("groups"))
                                         .withBody(GroupCreateRequest.class)
                                         .toResult(this::createGroup)
                                         .asJson(),
                         ManagementRoutes.<GroupResponse> route(ManagementRoute.STREAMS_GROUP_DELETE)
                                         .withPath(PathParameter.aString(),
                                                   PathParameter.aString(),
                                                   PathParameter.aString(),
                                                   PathParameter.spacer("groups"),
                                                   PathParameter.aString())
                                         .toResult(this::deleteGroup)
                                         .asJson(),
        // ---------- Destructive (ADMIN_ONLY via override) ----------
                         ManagementRoutes.<DeleteResponse> route(ManagementRoute.STREAMS_DELETE)
                                         .withPath(PathParameter.aString(),
                                                   PathParameter.aString(),
                                                   PathParameter.aString())
                                         .to(this::deleteStream)
                                         .asJson());
    }

    // ============================ Handlers ============================
    private Result<StreamListResponse> listStreams(Option<String> namespace,
                                                   Option<Integer> limit,
                                                   Option<String> cursor) {
        var snapshot = namespacesService.snapshot();
        var filtered = namespace.fold(() -> snapshot,
                                      ns -> snapshot.stream()
                                                    .filter(e -> e.address()
                                                                  .namespace()
                                                                  .value()
                                                                  .equals(ns))
                                                    .toList());
        var capped = limit.fold(() -> filtered,
                                n -> filtered.stream()
                                             .limit(n)
                                             .toList());
        var summaries = capped.stream().map(StreamSummary::fromEntry).toList();

        return Result.success(new StreamListResponse(summaries));
    }

    private Result<VersionsListResponse> listVersions(String namespace, String stream) {
        var versions = namespacesService.snapshot()
                                        .stream()
                                        .filter(e -> e.address()
                                                      .namespace()
                                                      .value()
                                                      .equals(namespace))
                                        .filter(e -> e.address()
                                                      .name()
                                                      .value()
                                                      .equals(stream))
                                        .map(StreamSummary::fromEntry)
                                        .toList();

        if (versions.isEmpty()) {
            return STREAM_NOT_FOUND.result();
        }

        return Result.success(new VersionsListResponse(namespace, stream, versions));
    }

    private Result<StreamMetadataResponse> resolveLatest(String namespace, String stream, String latestLiteral) {
        return RequestParse.asNotFound(namespacesService.resolve(namespace, stream, StreamVersionSpec.latest())).flatMap(this::toMetadataResponse);
    }

    Result<StreamMetadataResponse> streamMetadata(String namespace, String stream, String version) {
        return RequestParse.asRequest(ResourceAddress.resourceAddress(namespace, stream, version))
                           .flatMap(addr -> RequestParse.asNotFound(namespacesService.lookup(addr)
                                                                                     .toResult(StreamRegistry.StreamRegistryError.General.NOT_FOUND)))
                           .flatMap(this::toMetadataResponse);
    }

    private Result<StreamMetadataResponse> toMetadataResponse(StreamRegistryEntry entry) {
        return declaredPartitions(StreamManager.engineKey(entry.address())).map(partitions -> StreamMetadataResponse.fromEntry(entry,
                                                                                                                               partitions));
    }

    /// #1478: the declared partition count comes from the COMMITTED stream config, the same record
    /// `ensureStreamExists` adopts. A stream registered but not yet config-committed falls back to the
    /// count this node's manager materialized; when neither knows it, the answer is a refusal rather than
    /// a fabricated default.
    private Result<Integer> declaredPartitions(String engineKey) {
        return committedPartitions(engineKey).orElse(() -> localPartitions(engineKey))
                                  .toResult(ManagementServerError.StreamUnavailable.literal(engineKey,
                                                                                            "declared partition count is not known"));
    }

    private Option<Integer> committedPartitions(String engineKey) {
        return nodeSupplier.get()
                           .kvStore()
                           .getTyped(StreamConfigKey.streamConfigKey(engineKey),
                                     StreamConfigValue.class)
                           .map(value -> value.config()
                                              .partitions());
    }

    private Option<Integer> localPartitions(String engineKey) {
        return streamManager().streamInfo(engineKey)
                            .map(StreamPartitionManager.StreamInfo::partitions);
    }

    /// `partitionsLiteral` binds the interleaved `spacer("partitions")` trailing segment
    /// [ManagementRoute#STREAM_PARTITION] declares in its tokens() (management-api-versioning-spec.md
    /// §3.2); `RequestContext.matchPath` binds every declared path slot positionally, spacer or real,
    /// so the handler must accept it even though the literal itself (always `"partitions"`) carries
    /// no information here.
    private Promise<StreamRoutes.PartitionDetail> partitionDetail(String namespace,
                                                                  String stream,
                                                                  String version,
                                                                  String partitionsLiteral,
                                                                  Integer partition) {
        return RequestParse.asRequest(ResourceAddress.resourceAddress(namespace, stream, version))
                           .async()
                           .flatMap(addr -> declaredPartition(StreamManager.engineKey(addr),
                                                              partition));
    }

    /// #1753, #1963: STREAM_PARTITION is delegate-routed, so the answering node usually holds no ring for the partition. The
    /// stream is resolved through [#requireKnown] (the catalog, never this node's engine), the partition is checked against
    /// the DECLARED count, and the bounds are the owner's ([#ownerPartitionDetail]) -- the same answer whichever node
    /// received the request. An owner that cannot answer is 503 [ManagementServerError.StreamInfoUnavailable].
    private Promise<StreamRoutes.PartitionDetail> declaredPartition(String engineKey, int partition) {
        return knownStream(engineKey).flatMap(partitions -> requireDeclared(partition, partitions))
                          .async()
                          .flatMap(_ -> ownerPartitionDetail(engineKey, partition));
    }

    /// `GET /streams/{namespace}/{stream}/{version}/consumers` -- the route's path carries the whole catalog address, so the
    /// engine is asked by the key that address maps to, the same one the catalog-scoped stream routes use (#1921).
    /// `consumersLiteral` binds the trailing `spacer("consumers")` segment, which `RequestContext.matchPath` binds
    /// positionally like any other slot. #1963: the catalog decides whether the stream exists and each partition is the
    /// owner's ([#ownerPartitionDetails]); an engine that has not materialized the stream here no longer reads as unknown.
    private Promise<StreamRoutes.StreamConsumersResponse> streamConsumers(String namespace,
                                                                          String stream,
                                                                          String version,
                                                                          String consumersLiteral) {
        return RequestParse.asRequest(ResourceAddress.resourceAddress(namespace, stream, version))
                           .async()
                           .flatMap(addr -> consumersOf(StreamManager.engineKey(addr)));
    }

    private Promise<StreamRoutes.StreamConsumersResponse> consumersOf(String engineKey) {
        return knownStream(engineKey).async()
                          .flatMap(partitions -> ownerPartitionDetails(engineKey, partitions))
                          .map(details -> StreamRoutes.StreamConsumersResponse.streamConsumersResponse(engineKey,
                                                                                                       details));
    }

    /// The ONE answer to "does this stream exist" for every stream route (#1753, #1963): the CLUSTER catalog, never the answering
    /// node's engine. A stream is known when its registry entry exists or its config is committed (the committed config is the
    /// only record a `topic:` or `entity:` stream has, #1399). Unknown means neither has it, 404; an engine that
    /// has not materialized a stream the catalog knows is [#notMaterializedHere], 503, never "no such stream".
    private Result<String> requireKnown(String engineKey) {
        return isKnown(engineKey)
               ? Result.success(engineKey)
               : STREAM_NOT_FOUND.result();
    }

    private boolean isCommitted(String engineKey) {
        return committedPartitions(engineKey).isPresent();
    }

    private boolean isRegistered(String engineKey) {
        return ResourceAddress.resourceAddress(engineKey)
                              .option()
                              .flatMap(namespacesService::lookup)
                              .isPresent();
    }

    /// [#requireKnown], then the declared partition count ([#declaredPartitions]).
    private Result<Integer> knownStream(String engineKey) {
        return requireKnown(engineKey).flatMap(this::declaredPartitions);
    }

    /// #260/#261/#333 replica-state observability, catalog-identity variant — see
    /// [StreamRoutes#replicaDetails] for the flat/LOCAL sibling and [StreamRoutes#toReplicasResponse]
    /// for the shared view-to-DTO mapping. Always succeeds: an unknown address yields an empty
    /// replica set with `servedByOwner=false`, itself the operator-meaningful answer.
    /// `replicasLiteral` binds the interleaved `spacer("replicas")` trailing segment — see
    /// [#partitionDetail]'s `partitionsLiteral` javadoc for why an unused literal parameter is
    /// required rather than filtered out.
    private Result<StreamReplicasResponse> replicaDetail(String namespace,
                                                         String stream,
                                                         String version,
                                                         String replicasLiteral,
                                                         Integer partition) {
        return RequestParse.asRequest(ResourceAddress.resourceAddress(namespace, stream, version)).map(addr -> StreamRoutes.toReplicasResponse(streamReadRouter().replicaSnapshot(StreamManager.engineKey(addr),
                                                                                                                                                                                  partition)));
    }

    /// Catalog-scoped STREAM_GET handler — #742 fold of [StreamRoutes#streamInfo]'s flat-name legacy
    /// handler onto the catalog identity shape (namespace/stream/version). Reuses
    /// [StreamRoutes.StreamInfoResponse] and [StreamRoutes.PartitionDetail] (both package-visible)
    /// so the response shape has one definition, the same reuse pattern as [#replicaDetail] via
    /// [StreamRoutes#toReplicasResponse]. `infoLiteral` binds the trailing `spacer("info")` segment —
    /// see [#partitionDetail]'s `partitionsLiteral` javadoc.
    Promise<StreamRoutes.StreamInfoResponse> streamInfo(String namespace,
                                                        String stream,
                                                        String version,
                                                        String infoLiteral) {
        return RequestParse.asRequest(ResourceAddress.resourceAddress(namespace, stream, version))
                           .async()
                           .flatMap(addr -> buildStreamInfoResponse(StreamManager.engineKey(addr)));
    }

    /// #1478: STREAM_GET is delegate-routed (`taskGroup(STREAMING)`), so the answering node is arbitrary
    /// and usually holds no ring — summing its OWN rings reported `totalEvents: 0` for a stream whose
    /// owner held every event (the defect #1039 fixed for STREAM_REPLICAS). Each partition is therefore
    /// asked through [StreamReadRouter#ownerBounds]: this node's ring only when it IS the owner, else the
    /// resolved owner over the read-forward path — a replica ring that has not backfilled is never authoritative.
    /// `totalBytes` stays this node's own allocation — bytes have no forwarded form — so it is meaningful only on a node that holds the rings. A partition whose owner
    /// cannot answer FAILS the request; it is never rendered as an empty partition.
    private Promise<StreamRoutes.StreamInfoResponse> buildStreamInfoResponse(String engineKey) {
        return knownStream(engineKey).async()
                          .flatMap(partitions -> withOwnerDetails(engineKey, partitions));
    }

    /// #1963: the declared count comes from the catalog ([#knownStream]); a node that has not materialized the stream
    /// holds no bytes for it, so `totalBytes` is 0 there. `totalEvents` is the sum of the owners' counts, not read from here.
    private Promise<StreamRoutes.StreamInfoResponse> withOwnerDetails(String engineKey, int partitions) {
        var localBytes = streamManager().streamInfo(engineKey)
                                      .map(StreamPartitionManager.StreamInfo::totalBytes)
                                      .or(0L);
        var info = StreamPartitionManager.StreamInfo.streamInfo(engineKey, partitions, 0L, localBytes);

        return ownerPartitionDetails(engineKey, partitions).map(details -> StreamRoutes.StreamInfoResponse.streamInfoResponse(info,
                                                                                                                              details));
    }

    private Promise<List<StreamRoutes.PartitionDetail>> ownerPartitionDetails(String engineKey, int partitions) {
        return askOwners(engineKey, partitions).flatMap(StreamApiRoutes::allOrFirstFailure);
    }

    private Promise<List<Result<StreamRoutes.PartitionDetail>>> askOwners(String engineKey, int partitions) {
        return Promise.allOf(IntStream.range(0, partitions)
                                      .mapToObj(partition -> ownerPartitionDetail(engineKey, partition))
                                      .toList());
    }

    /// `firstFailureOf` surfaces the FIRST failure unwrapped: `allOf` would wrap it in a composite, whose
    /// status is not the 503 the owner-unreachable cause carries.
    private static Promise<List<StreamRoutes.PartitionDetail>> allOrFirstFailure(List<Result<StreamRoutes.PartitionDetail>> results) {
        return Result.firstFailureOf(results).async();
    }

    private Promise<StreamRoutes.PartitionDetail> ownerPartitionDetail(String engineKey, int partition) {
        return streamReadRouter().ownerBounds(engineKey, partition)
                               .map(bounds -> StreamRoutes.PartitionDetail.fromBounds(partition, bounds))
                               .mapError(cause -> new ManagementServerError.StreamInfoUnavailable(engineKey,
                                                                                                  partition,
                                                                                                  cause));
    }

    private Promise<ReadEventsResponse> readEvents(String namespace,
                                                   String stream,
                                                   String version,
                                                   String readLiteral,
                                                   Integer partition,
                                                   Option<Long> fromOpt,
                                                   Option<Integer> maxOpt,
                                                   Option<String> preferenceOpt) {
        var max = maxOpt.or(DEFAULT_MAX_EVENTS);
        var preference = preferenceOpt.fold(() -> ReadPreference.GOVERNOR, StreamApiRoutes::parseReadPreference);

        return RequestParse.asRequest(ResourceAddress.resourceAddress(namespace, stream, version))
                           .async()
                           .flatMap(addr -> readEventsAtPartition(StreamManager.engineKey(addr),
                                                                  partition,
                                                                  fromOpt,
                                                                  max,
                                                                  preference));
    }

    /// #1963: the catalog decides whether the stream exists ([#requireKnown]); the engine's `StreamNotFound` after that is
    /// [#notMaterializedHere], 503. A partition the stream does not declare is the caller's error, 400, as on `STREAM_PARTITION`
    /// ([#requireDeclaredIfCounted]); before it, `/read/7` of a 2-partition stream answered 503 and invited a retry that could not succeed.
    private Promise<ReadEventsResponse> readEventsAtPartition(String engineKey,
                                                              Integer partition,
                                                              Option<Long> fromOffset,
                                                              int maxEvents,
                                                              ReadPreference preference) {
        return requireKnown(engineKey).flatMap(_ -> requireDeclaredIfCounted(engineKey, partition))
                           .async()
                           .flatMap(_ -> readFromRequestedOrEarliest(fromOffset,
                                                                     from -> notMaterializedHere(engineKey,
                                                                                                 streamReadRouter().read(engineKey,
                                                                                                                         partition,
                                                                                                                         from,
                                                                                                                         maxEvents,
                                                                                                                         preference))))
                           .map(window -> toReadEventsResponse(window.events()));
    }

    /// The declared-partition check for a route that does not need the count for anything else: enforced when a count is known
    /// (committed config, else this node's ring), skipped when none is, so a stream registered before its config commit stays
    /// readable through the owner. Unlike [#knownStream], an unknown count is not a refusal here: this route has always been
    /// answerable in that window, and the owner answers it.
    private Result<Unit> requireDeclaredIfCounted(String engineKey, int partition) {
        return committedPartitions(engineKey).orElse(() -> localPartitions(engineKey))
                                  .map(count -> requireDeclared(partition, count))
                                  .or(Result.unitResult());
    }

    /// Events read from `from`, which is where the caller asked to start or, when it asked for nothing, where the stream
    /// starts NOW (#1921). A caller that supplied no offset must not be told its cursor expired: retention may have rolled the
    /// tail past 0, so a default of 0 answered 410 to a request that named no offset. The engine's refusal carries the earliest
    /// retained offset, and the read is retried once from there; an offset the caller supplied keeps its 410.
    private static Promise<Window> readFromRequestedOrEarliest(Option<Long> requested,
                                                               Fn1<Promise<List<RawEvent>>, Long> read) {
        var from = requested.or(0L);

        return StreamErrorStatus.typedRead(read.apply(from)
                                               .<Window> fold(result -> result.fold(cause -> afterRefusal(requested,
                                                                                                          cause,
                                                                                                          read),
                                                                                    events -> Promise.success(new Window(from,
                                                                                                                         events)))));
    }

    private static Promise<Window> afterRefusal(Option<Long> requested,
                                                Cause cause,
                                                Fn1<Promise<List<RawEvent>>, Long> read) {
        return requested.isEmpty() && cause instanceof StreamError.CursorExpired expired
               ? read.apply(expired.tailOffset())
                     .map(events -> new Window(expired.tailOffset(),
                                               events))
               : cause.promise();
    }

    private record Window(long from, List<RawEvent> events) {}

    private static ReadEventsResponse toReadEventsResponse(List<RawEvent> events) {
        return ReadEventsResponse.readEventsResponse(events.stream().map(EventRecord::eventRecord).toList());
    }

    private static ReadPreference parseReadPreference(String value) {
        return switch (value.toUpperCase(Locale.ROOT)) {
            case "ANY_REPLICA", "ANY-REPLICA" -> ReadPreference.ANY_REPLICA;
            case "NEAREST" -> ReadPreference.NEAREST;
            case "LINEARIZABLE" -> ReadPreference.LINEARIZABLE;
            default -> ReadPreference.GOVERNOR;
        };
    }

    private Result<GroupListResponse> listGroups(String namespace,
                                                 String stream,
                                                 String version,
                                                 String groupsLiteral) {
        return RequestParse.asRequest(ResourceAddress.resourceAddress(namespace, stream, version)).map(addr -> new GroupListResponse(addr.asString(),
                                                                                                                                     List.of()));
    }

    /// Wave 6B: Tail subscription via SSE/WebSocket is deferred to issue #212 — the streaming
    /// protocol layer requires chunked encoding, keep-alive, and fan-out infrastructure beyond the
    /// scope of RC1. Operators polling for new events should use GET `/events?fromOffset=…` (which
    /// is the always-available polling fallback that the `aether stream tail` CLI now drives).
    private Result<StreamMetadataResponse> tailDeferred(String namespace,
                                                        String stream,
                                                        String version,
                                                        String tailLiteral) {
        return ManagementServerError.NotImplemented.literal("Tail subscription via SSE/WebSocket is deferred to issue #212. "
                                                           + "For polling-based tail, use GET /api/v1/streams/" + namespace
                                                           + "/" + stream
                                                           + "/" + version
                                                           + "/events?fromOffset=N&maxEvents=K.").result();
    }

    /// Spec event-stream-namespaces §16: paginated event read for polling-based tail subscription.
    /// Resolves the address, verifies the catalog knows the stream ([#requireKnown]; 404 otherwise), then reads partition 0 starting at `fromOffset` through the owner-routing
    /// [StreamReadRouter] with [ReadPreference#NEAREST] — local-first, forwarding to the partition owner
    /// when this node is metadata-only (#265) rather than reading its own empty ring. Partition 0 is the
    /// canonical write target for `STREAMS_PUBLISH`/`STREAMS_PUBLISH_BATCH` in this wave; multi-partition
    /// reads are out of scope until partitioning is exposed to the public publish API.
    private Promise<StreamEventsResponse> streamEvents(String namespace,
                                                       String stream,
                                                       String version,
                                                       String eventsLiteral,
                                                       Option<Long> fromOffset,
                                                       Option<Integer> maxEvents) {
        var limit = clampMaxEvents(maxEvents.or(DEFAULT_MAX_EVENTS));

        return RequestParse.asRequest(ResourceAddress.resourceAddress(namespace, stream, version))
                           .async()
                           .flatMap(addr -> readEventsOf(StreamManager.engineKey(addr),
                                                         fromOffset,
                                                         limit));
    }

    /// #1399: [#streamEvents] for a stream whose engine key the `(namespace, stream, version)` grammar cannot carry (the
    /// reserved-kind `topic:` and `entity:` keys). The key is taken raw; it is resolved by the same catalog lookup and
    /// read the same way, so a stream the cluster knows answers alike on every node. `eventsLiteral` binds the trailing
    /// `spacer("events")` segment.
    private Promise<StreamEventsResponse> streamEngineEvents(String engineKey,
                                                             String eventsLiteral,
                                                             Option<Long> fromOffset,
                                                             Option<Integer> maxEvents) {
        return readEventsOf(engineKey, fromOffset, clampMaxEvents(maxEvents.or(DEFAULT_MAX_EVENTS)));
    }

    /// #1399: [#streamConsumers] for a raw engine key; `consumersLiteral` binds the trailing `spacer("consumers")` segment.
    private Promise<StreamRoutes.StreamConsumersResponse> streamEngineConsumers(String engineKey,
                                                                                String consumersLiteral) {
        return consumersOf(engineKey);
    }

    private Promise<StreamEventsResponse> readEventsOf(String streamName, Option<Long> fromOffset, int maxEvents) {
        return requireKnown(streamName).async()
                           .flatMap(_ -> readFromRequestedOrEarliest(fromOffset,
                                                                     from -> notMaterializedHere(streamName,
                                                                                                 streamReadRouter().read(streamName,
                                                                                                                         0,
                                                                                                                         from,
                                                                                                                         maxEvents,
                                                                                                                         ReadPreference.NEAREST))))
                           .map(window -> buildEventsResponse(streamName,
                                                              window.events(),
                                                              window.from(),
                                                              maxEvents));
    }

    /// The catalog has just CONFIRMED this stream exists, so the engine's `StreamNotFound` can only mean it is not materialized on
    /// this node (config committed here, apply lagging; or metadata-only placement): 503, retry. Answering 404 told the caller
    /// that a stream the catalog knows does not exist.
    private static Promise<List<RawEvent>> notMaterializedHere(String engineKey, Promise<List<RawEvent>> read) {
        return read.mapError(cause -> notMaterializedIfNotFound(engineKey, cause));
    }

    /// The same convention for a write: this node appends locally, the catalog admitted the stream, and the engine holds no ring
    /// for it here (not applied yet, or the node could not materialize it, [#admitStream]): 503, retry; never 404.
    private static Cause notMaterializedIfNotFound(String engineKey, Cause cause) {
        return cause instanceof StreamError.StreamNotFound
               ? new ManagementServerError.StreamRefused(HttpStatus.SERVICE_UNAVAILABLE,
                                                         Causes.cause("Stream " + engineKey
                                                                     + " is registered but not materialized on this node yet"))
               : cause;
    }

    private static StreamEventsResponse buildEventsResponse(String address,
                                                            List<org.pragmatica.aether.stream.OffHeapRingBuffer.RawEvent> events,
                                                            long fromOffset,
                                                            int maxEvents) {
        var entries = events.stream().map(StreamApiRoutes::toEventEntry).toList();
        var nextOffset = events.isEmpty()
                         ? fromOffset
                         : events.getLast().offset() + 1;
        var hasMore = events.size() >= maxEvents;

        return new StreamEventsResponse(address, entries, nextOffset, hasMore);
    }

    private static EventEntry toEventEntry(org.pragmatica.aether.stream.OffHeapRingBuffer.RawEvent raw) {
        return new EventEntry(raw.offset(),
                              Instant.ofEpochMilli(raw.timestamp()),
                              0,
                              new String(raw.data(), StandardCharsets.UTF_8));
    }

    private static int clampMaxEvents(int requested) {
        if (requested < 1) {
            return 1;
        }

        if (requested > MAX_EVENTS_PER_PAGE) {
            return MAX_EVENTS_PER_PAGE;
        }

        return requested;
    }

    private static final int DEFAULT_MAX_EVENTS = 100;
    private static final int MAX_EVENTS_PER_PAGE = 1000;

    /// Package-visible for direct unit coverage of the [StreamManager#engineKey] round-trip
    /// property alongside [#createStream(StreamCreateRequest)] and [#deleteStream] — the entry point a real
    /// `POST /streams/{namespace}/{stream}/{version}/events` request also goes through.
    Promise<PublishResponse> publishEvent(String namespace, String stream, String version, PublishRequest request) {
        return RequestParse.asRequest(ResourceAddress.resourceAddress(namespace, stream, version))
                           .async()
                           .flatMap(addr -> publishOne(addr, request).map(offset -> new PublishResponse(addr.asString(),
                                                                                                        offset)));
    }

    /// Package-visible for direct unit coverage, like [#publishEvent].
    Promise<PublishBatchResponse> publishBatch(String namespace,
                                               String stream,
                                               String version,
                                               String publishBatchLiteral,
                                               PublishRequest[] requests) {
        return RequestParse.asRequest(ResourceAddress.resourceAddress(namespace, stream, version))
                           .async()
                           .flatMap(addr -> publishMany(addr, requests));
    }

    /// Every item is written concurrently and reports its own outcome (#1342); a failed item never hides the
    /// offsets of the items that landed. The item promises never fail, so `allOf` yields one outcome per item.
    ///
    /// The stream is ensured ONCE, before the fan-out (#1282): a STREAM-LEVEL admission failure — a reserved
    /// name (`400`), an unavailable stream (`409`) — fails the whole batch with its own typed status and writes
    /// nothing; a per-item `NOT_ATTEMPTED` would erase that refusal. An EMPTY batch publishes nothing and so
    /// ensures (and creates) nothing. Per item only the PARTITION-level admission remains (CTO ruling,
    /// #1342 × #1299): out of range → `NOT_ATTEMPTED`; a router refusal → `OUTCOME_UNKNOWN`.
    private Promise<PublishBatchResponse> publishMany(ResourceAddress addr, PublishRequest[] requests) {
        return requests.length == 0
               ? publishEach(addr, requests)
               : ensureThenPublishEach(addr, requests);
    }

    private Promise<PublishBatchResponse> ensureThenPublishEach(ResourceAddress addr, PublishRequest[] requests) {
        return admitStream(StreamManager.engineKey(addr)).async()
                          .flatMap(_ -> publishEach(addr, requests));
    }

    private Promise<PublishBatchResponse> publishEach(ResourceAddress addr, PublishRequest[] requests) {
        var perItem = Arrays.stream(requests).map(req -> publishOneOutcome(addr, req)).toList();

        return Promise.allOf(perItem).map(outcomes -> batchResponse(addr, outcomes));
    }

    private static PublishBatchResponse batchResponse(ResourceAddress addr, List<Result<PublishOutcome>> outcomes) {
        var items = new ArrayList<PublishItemOutcome>(outcomes.size());

        for (var index = 0; index < outcomes.size(); index++) {
            items.add(itemOutcome(index,
                                  outcomes.get(index).fold(PublishOutcome.OutcomeUnknown::new, outcome -> outcome)));
        }

        var published = (int) items.stream().filter(item -> item.status() == PublishItemStatus.PUBLISHED).count();

        return new PublishBatchResponse(addr.asString(), published, items.size() - published, items);
    }

    private static PublishItemOutcome itemOutcome(int index, PublishOutcome outcome) {
        return switch (outcome) {
            case PublishOutcome.Published(var offset) -> new PublishItemOutcome(index,
                                                                                PublishItemStatus.PUBLISHED,
                                                                                Option.some(offset),
                                                                                Option.none());
            case PublishOutcome.OutcomeUnknown(var cause) -> new PublishItemOutcome(index,
                                                                                    PublishItemStatus.OUTCOME_UNKNOWN,
                                                                                    Option.none(),
                                                                                    Option.some(HttpError.clientMessage(cause)));
            case PublishOutcome.NotAttempted(var cause) -> new PublishItemOutcome(index,
                                                                                  PublishItemStatus.NOT_ATTEMPTED,
                                                                                  Option.none(),
                                                                                  Option.some(HttpError.clientMessage(cause)));
        };
    }

    /// The batch form of [#publishOne]. The stream was ensured by [#publishMany] before the fan-out, so the only
    /// per-item admission left is the partition: an out-of-range item never reached the write and is
    /// [PublishOutcome.NotAttempted]; an item the router refused is [PublishOutcome.OutcomeUnknown], because
    /// the refusal may follow the append (#1236).
    private Promise<PublishOutcome> publishOneOutcome(ResourceAddress addr, PublishRequest request) {
        var streamName = StreamManager.engineKey(addr);
        var partition = request.partition().or(DEFAULT_PUBLISH_PARTITION);

        return validatePartition(streamName, partition).fold(cause -> Promise.success(new PublishOutcome.NotAttempted(cause)),
                                                             _ -> write(streamName, partition, request).fold(result -> Promise.success(PublishOutcome.attempted(result))));
    }

    /// Owner-routed publish to an explicit `partition` (#524: default 0 — unchanged from the earlier
    /// hardwired behavior — when the request omits it). When this node is metadata-only (#265) the
    /// write is forwarded to the partition owner via [StreamWriteRouter] instead of failing
    /// PARTITION_NOT_LOCAL on a local append; an owner node appends locally (and awaits the confirmation
    /// barrier).
    ///
    /// Engine key via [StreamManager#engineKey], not `addr.asString()`: a `system`-namespace address
    /// must resolve to its full address, the name the stream is created under, or this publish
    /// materializes a stream under a different key than the one STREAM_CREATE minted.
    private Promise<Long> publishOne(ResourceAddress addr, PublishRequest request) {
        var streamName = StreamManager.engineKey(addr);
        var partition = request.partition().or(DEFAULT_PUBLISH_PARTITION);

        return admit(streamName, partition).async()
                    .flatMap(_ -> write(streamName, partition, request))
                    .mapError(cause -> retryableRefusal(streamName, cause));
    }

    /// The pre-write admission checks, separated from the write so the batch form can tell "rejected before
    /// writing" from "refused after possibly writing" (#1342).
    private Result<Unit> admit(String streamName, int partition) {
        return admitStream(streamName).flatMap(_ -> validatePartition(streamName, partition));
    }

    /// #3796: STREAM-level write admission answers from the catalog, as every read does, so a publish gets the same answer at
    /// whichever node receives it; the receiving node's own ring decides nothing.
    ///   - committed config: the stream exists and its count is declared. The local ring is materialized so a publish that
    ///     lands on the OWNER before it applied the config can append at once ([#ensureStreamExists] adopts the committed
    ///     config, never a default), but a node that cannot hold it (capacity) does not refuse what the owner would accept.
    ///     Absorbing that failure is FER (degrade forward): the owner's own refusal reaches the caller through the write
    ///     (a local append without a ring answers [#notMaterializedHere]); pinned by
    ///     `StreamRoutesWriteAdmissionTest#publish_nonOwnerCannotMaterializeTheStream_stillAnswersWithTheOwnersOffset`.
    ///   - registered only: the count is not declared yet, so nothing is created over it; [#validatePartition] answers
    ///     from [#declaredPartitions].
    ///   - unknown to the catalog: a management stream, created by this publish ([#ensureStreamExists]).
    private Result<Unit> admitStream(String streamName) {
        return isCommitted(streamName)
               ? ensureStreamExists(streamName).recover(_ -> Unit.unit())
               : admitUncommitted(streamName);
    }

    private Result<Unit> admitUncommitted(String streamName) {
        return isRegistered(streamName)
               ? Result.unitResult()
               : ensureStreamExists(streamName);
    }

    private Promise<Long> write(String streamName, int partition, PublishRequest request) {
        return streamWriteRouter().publish(streamName,
                                           partition,
                                           decodePayload(request.data()),
                                           System.currentTimeMillis())
                                .mapError(cause -> notMaterializedIfNotFound(streamName, cause));
    }

    /// #1564: a single publish refused before the append for want of registered peers answers 503 (retryable), not
    /// a 500 — whether this node is the owner (`NOT_ENOUGH_REPLICAS`) or forwarded to it and the owner answered
    /// retryable (`RemotePublishRetryable`, which the owner sends only for a pre-append refusal). The batch form
    /// reports it per item already (`OUTCOME_UNKNOWN` with the cause).
    ///
    /// #1944: the owner-local admission refusals that are just as transient and just as pre-append map the same way, or
    /// they answered 500: a stream whose committed config this node has not applied yet
    /// ([StreamError.StreamConfigNotYetVisible], refused by `committedLife` before anything reaches the ring, the WAL or a
    /// replica), an owner that has not finished promotion ([StreamError.OwnerNotActivated]) and a node that is not the
    /// committed owner ([StreamError.NotOwnerAppend]). Deliberately an allow-list, not "any `Cause.Transient`": a transient
    /// cause can follow a write (a timeout), and `PublishRetryable` says "refused before writing". No `Retry-After`, as
    /// on this path before (#1735).
    ///
    /// The list is the owner's own: `StreamForwardHandler.isRetryable` is the set of causes the owner answers a FORWARDED
    /// publish with the retryable response for, and a publish this node serves as the owner uses the same predicate, so
    /// a refusal answers the same status on both paths. It includes the transient capacity refusals (`ReshufflePaced`,
    /// `MaterializeBudgetExceeded`, `STREAM_MEMORY_EXCEEDED`, `SEALING_BEHIND`, `SEGMENT_TIER_FULL`; #1980; `REPLICATION_BEHIND`, #263).
    static Cause retryableRefusal(String streamName, Cause cause) {
        return isPreAppendRefusal(cause)
               ? new ManagementServerError.PublishRetryable(streamName, cause)
               : withoutRetryInvitation(cause);
    }

    /// A publish is not idempotent, so only a refusal on the pre-append list may answer a status that invites a retry
    /// (503, 429). Any other raw [StreamError] would take its class status from the management funnel (often 503), so it
    /// is pinned to the 500 a raw stream error answered on this route before the funnel classified stream errors.
    ///
    /// #1750: an unknown outcome ([PublishOutcomeUnknown]) is advised against a retry with the same message ID, which this
    /// route cannot give — its request carries no ID — so the advice is rewritten for the keyless publish.
    private static Cause withoutRetryInvitation(Cause cause) {
        return switch (cause) {
            case StreamError _ -> new ManagementServerError.StreamRefused(HttpStatus.INTERNAL_SERVER_ERROR, cause);
            case PublishOutcomeUnknown unknown -> new ManagementServerError.KeylessPublishOutcomeUnknown(unknown.origin());
            default -> cause;
        };
    }

    /// #2683: a forwarded publish whose frame the transport refused before writing it ([StreamForwardError.PublishNotSent])
    /// is pre-append too: the frame never left this node, so the owner cannot have appended it.
    private static boolean isPreAppendRefusal(Cause cause) {
        return cause instanceof StreamForwardError.RemotePublishRetryable || cause instanceof StreamForwardError.PublishNotSent || StreamForwardHandler.isRetryable(cause);
    }

    /// #524 guard: an out-of-range `partition` on a Management-API publish must fail 4xx naming the
    /// valid range — never a silent write to partition 0, never a 500. #3796: the bound is the DECLARED
    /// count ([#declaredPartitions]: the committed config first, as every read), never this node's ring, so the
    /// answer is the same at the owner and at a node that holds no entry. A count nobody declares is reported
    /// unavailable, never validated against a fabricated default.
    private Result<Unit> validatePartition(String streamName, int partition) {
        return declaredPartitions(streamName).flatMap(partitionCount -> requireDeclared(partition, partitionCount));
    }

    /// A partition the stream does not declare is the caller's error (400), at whichever node it asks.
    private static Result<Unit> requireDeclared(int partition, int partitionCount) {
        return partition >= 0 && partition < partitionCount
               ? Result.unitResult()
               : new ManagementServerError.InvalidPartition(partition, partitionCount).result();
    }

    /// Adapter boundary: JSON `data` may legally be absent (null on the wire). Wrap into Option,
    /// then encode UTF-8. Empty body == empty payload, not an error.
    private static byte[] decodePayload(String data) {
        return Option.option(data)
                     .map(StreamApiRoutes::utf8Bytes)
                     .or(EMPTY_PAYLOAD);
    }

    private static byte[] utf8Bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static final byte[] EMPTY_PAYLOAD = new byte[0];

    /// Publish auto-create guard. When the stream is not yet materialized locally, prefer the committed
    /// `StreamConfig` from applied KV state (which carries the app/blueprint replication factors committed at
    /// slice activation) so a first publish racing ahead of local materialization preserves them rather than
    /// fabricating a management default over it. Falls back to the management default — the cluster's
    /// replication defaults (#1564) — only for a genuinely management-only stream with no committed entry.
    ///
    /// #524 SHOULD-FIX 1: a materialization failure here is never a transient race — the only failure
    /// modes `ensureStreamMaterialized` can return are permanent (capacity exhausted, or STRONG
    /// consistency requiring AHSE storage); the transient config-visibility race belongs to a different
    /// call path entirely. So it must never be swallowed: on success `streams` is guaranteed to hold
    /// the entry (making [#validatePartition]'s read safe), and on failure this reports a typed 409
    /// naming the stream and cause instead of silently proceeding with an unknown partition count.
    ///
    /// #1282: the management default is never fabricated under a reserved kind prefix — a `topic`/`entity`
    /// namespace address yields a `topic:`/`entity:` engine key, which only internal provisioning may
    /// mint. A committed config for such a name is the real resource's and is still adopted.
    Result<Unit> ensureStreamExists(String streamName) {
        return nodeSupplier.get()
                           .kvStore()
                           .getTyped(StreamConfigKey.streamConfigKey(streamName),
                                     StreamConfigValue.class)
                           .map(value -> Result.success(value.config()))
                           .or(() -> managementDefaultConfig(streamName))
                           .flatMap(config -> materializeForPublish(streamName, config));
    }

    private Result<StreamConfig> managementDefaultConfig(String streamName) {
        return ReservedStreamNames.requireUnreserved(streamName).flatMap(unreserved -> ManagementStreamReplication.withClusterDefaults(nodeSupplier.get()
                                                                                                                                                   .kvStore(),
                                                                                                                                       StreamConfig.streamConfig(unreserved,
                                                                                                                                                                 DEFAULT_PARTITIONS,
                                                                                                                                                                 defaultRetention(DEFAULT_PARTITIONS),
                                                                                                                                                                 "latest")));
    }

    private Result<Unit> materializeForPublish(String streamName, StreamConfig config) {
        return streamManager().ensureStreamMaterialized(config)
                            .mapError(cause -> new ManagementServerError.StreamUnavailable(streamName, cause));
    }

    /// #968: `POST /streams` with a body-carried `name`. Before this the handler (in `StreamRoutes`)
    /// only called [StreamPartitionManager#createStream] — rings materialized, `StreamConfigKey`
    /// committed — and answered `"created"` while never writing the [StreamRegistry] catalog that
    /// `GET /streams`, `/streams/namespaces` and every catalog-addressed read consult. #1229 fixed
    /// that for the path-addressed [#createStream(String, String, String, CreateRequest)] only. Now
    /// the body name is parsed as the catalog address `namespace:stream:version` and both routes run
    /// the same [#createAtAddress] chain, so `"created"` means: config committed AND catalog entry
    /// committed, both awaited. A bare name has no catalog address — nothing could list, read or
    /// delete the ring it would mint — so it is refused with `400` naming the form to retype (the
    /// #1044 CLI shape), never answered `"created"`.
    ///
    /// Guard order is unchanged from the `StreamRoutes` handler and pinned by
    /// `StreamRoutesCreateSystemStreamTest` / `StreamRoutesReservedPrefixTest`: the enumerated
    /// system-stream refusal (405) and the reserved-kind-prefix refusal (400) run on the RAW name,
    /// before parsing and before the existence check (#1282: no existence oracle for internally
    /// provisioned streams). Package-visible for direct unit coverage.
    Result<StreamCreateResponse> createStream(StreamCreateRequest request) {
        return Option.option(request.name())
                     .toResult(MISSING_STREAM_NAME)
                     .flatMap(StreamApiRoutes::requireCreatableName)
                     .flatMap(StreamApiRoutes::catalogAddressOf)
                     .flatMap(addr -> createAtAddress(addr,
                                                      new CreateRequest(request.partitions(),
                                                                        request.maxAge(),
                                                                        request.maxBytes(),
                                                                        request.maxCount())).map(response -> legacyResponse(request,
                                                                                                                            addr,
                                                                                                                            response)));
    }

    private static Result<String> requireCreatableName(String name) {
        return ReservedStreamNames.namesSystemStream(name)
               ? Result.failure(SYSTEM_STREAM_NAME_FORBIDDEN)
               : ReservedStreamNames.requireUnreserved(name);
    }

    private static Result<ResourceAddress> catalogAddressOf(String name) {
        return ResourceAddress.resourceAddress(name).mapError(_ -> unaddressableName(name));
    }

    private static Cause unaddressableName(String name) {
        return HttpError.httpError(HttpStatus.BAD_REQUEST,
                                   Causes.cause("'" + name
                                               + "' is not a catalog address, so a stream created under it could never be "
                                               + "listed, read or deleted. Use the full namespace:stream:version — e.g. "
                                               + "'<your-namespace>:" + name
                                               + ":1.0.0'."));
    }

    /// The legacy response shape: `partitions` reports the ring's ACTUAL count — on `"exists"` the
    /// count the stream already has, not the one this request asked for (ticket acceptance); on
    /// `"created"` the mint just ran, so the two agree.
    private StreamCreateResponse legacyResponse(StreamCreateRequest request,
                                                ResourceAddress addr,
                                                CreateResponse response) {
        var partitions = streamManager().streamInfo(StreamManager.engineKey(addr))
                                      .map(StreamPartitionManager.StreamInfo::partitions)
                                      .or(() -> request.partitions()
                                                       .or(DEFAULT_PARTITIONS));

        return new StreamCreateResponse(request.name(), partitions, response.status());
    }

    /// #1224: `aether stream create` / `POST /streams/{namespace}/{stream}/{version}` — the
    /// catalog-addressed replacement for the legacy body-carried `STREAM_CREATE`, which only
    /// materialized rings via [StreamPartitionManager#createStream] and never touched
    /// [StreamRegistry], so a created stream never appeared in `GET /streams` (`streams list`).
    /// This handler does both: materialize, then register — see [#materializeAndRegister].
    ///
    /// Package-private (not `private`), matching [#deleteStream]'s exact visibility, so
    /// `StreamApiRoutesCreateStreamTest` can exercise the full create path — including the
    /// catalog registration this ticket adds — without going through HTTP dispatch.
    Result<CreateResponse> createStream(String namespace, String stream, String version, CreateRequest request) {
        return RequestParse.asRequest(ResourceAddress.resourceAddress(namespace, stream, version)).flatMap(addr -> createAtAddress(addr,
                                                                                                                                   request));
    }

    /// Idempotent on an already-registered address (check-exists-first; shared with the body-carried
    /// [#createStream(StreamCreateRequest)] since #968): a repeat `create` for the same address reports
    /// `"exists"` rather than re-attempting registration and hitting
    /// [StreamRegistry.StreamRegistryError.General#ALREADY_REGISTERED].
    ///
    /// #1282: the reserved-kind refusal runs BEFORE the catalog lookup, so an existing reserved address is
    /// refused rather than reported `"exists"` — no existence oracle for internally provisioned streams.
    private Result<CreateResponse> createAtAddress(ResourceAddress addr, CreateRequest request) {
        return ReservedStreamNames.requireUnreserved(StreamManager.engineKey(addr)).flatMap(engineKey -> createOrReportExisting(addr,
                                                                                                                                engineKey,
                                                                                                                                request));
    }

    private Result<CreateResponse> createOrReportExisting(ResourceAddress addr,
                                                          String engineKey,
                                                          CreateRequest request) {
        return namespacesService.lookup(addr)
                                .map(entry -> existsOrConflict(addr, engineKey, entry, request))
                                .or(() -> materializeAndRegister(addr, engineKey, request));
    }

    /// A repeat create answers `"exists"`, unless its body names a partition count or DECLARES a retention that differs
    /// from the committed one (the registered retention is the enforced one): that is refused with 409 naming both. The
    /// partition count is fixed ([#requireNamedPartitions]); retention changes online through the declaration path
    /// (ST §2.5), never through a repeat create. A repeat naming neither declares nothing and so changes nothing.
    private Result<CreateResponse> existsOrConflict(ResourceAddress addr,
                                                    String engineKey,
                                                    StreamRegistryEntry entry,
                                                    CreateRequest request) {
        return requireNamedPartitions(engineKey, request).flatMap(_ -> sameRetentionAsEntry(addr, entry, request));
    }

    /// #3564: a count the body names must be the committed one; a body naming none takes the committed count.
    private Result<Unit> requireNamedPartitions(String engineKey, CreateRequest request) {
        return request.partitions()
                      .map(requested -> StreamErrorStatus.typed(streamManager().requireCommittedPartitions(engineKey,
                                                                                                           requested)))
                      .or(Result.unitResult());
    }

    private Result<CreateResponse> sameRetentionAsEntry(ResourceAddress addr,
                                                        StreamRegistryEntry entry,
                                                        CreateRequest request) {
        return declaresRetention(request)
               ? declaredRetention(partitionsOf(request), request).flatMap(requested -> sameRetentionOrConflict(addr,
                                                                                                                entry.retention(),
                                                                                                                requested))
               : Result.success(new CreateResponse(addr.asString(), "exists"));
    }

    private static Result<CreateResponse> sameRetentionOrConflict(ResourceAddress addr,
                                                                  RetentionPolicy committed,
                                                                  RetentionPolicy requested) {
        return committed.equals(requested)
               ? Result.success(new CreateResponse(addr.asString(), "exists"))
               : ManagementServerError.Conflict.literal("Stream '" + addr.asString()
                                                       + "' exists with retention " + committed
                                                       + "; refusing the differing retention " + requested
                                                       + ": change retention through the stream declaration").result();
    }

    /// Registers a PERMANENT catalog reference ([StreamRegistryEntry.RegisteredByKind#OPERATOR]): no
    /// deployment owns this address, so nothing in the blueprint release path can ever reach it —
    /// removable only by explicit `stream delete` ([#destroyAtAddress]). Materializes first via the
    /// durable/explicit [StreamPartitionManager#createStream] path (not [StreamPartitionManager#ensureStreamMaterialized],
    /// which is the ASYNC publish-auto-create path used by [#ensureStreamExists]), tolerating its
    /// `STREAM_ALREADY_EXISTS` duplicate-create sentinel via [StreamCreateOutcome] like every other
    /// idempotent caller of that method.
    ///
    /// Reached only through [#createAtAddress], whose reserved-kind refusal has already run on `engineKey`.
    private Result<CreateResponse> materializeAndRegister(ResourceAddress addr,
                                                          String engineKey,
                                                          CreateRequest request) {
        return declaredRetention(partitionsOf(request),
                                 request).flatMap(retention -> mintAndRegister(addr, engineKey, request, retention))
                                .fold(cause -> afterRefusedRegistration(addr, engineKey, request, cause),
                                      _ -> Result.success(new CreateResponse(addr.asString(),
                                                                             "created")));
    }

    /// #4334: another node registered the address while this create was submitted, so this is a repeat create of that entry.
    private Result<CreateResponse> afterRefusedRegistration(ResourceAddress addr,
                                                            String engineKey,
                                                            CreateRequest request,
                                                            Cause cause) {
        return cause instanceof StreamRegistry.StreamRegistryError.RegisteredMeanwhile meanwhile
               ? existsOrConflict(addr, engineKey, meanwhile.entry(), request)
               : cause.result();
    }

    private static int partitionsOf(CreateRequest request) {
        return request.partitions()
                      .or(DEFAULT_PARTITIONS);
    }

    /// The named partition count is checked AFTER the mint, which leaves the stream committed whether this create
    /// minted it or found it (an earlier publish auto-created it), and BEFORE the catalog registration, so a refused
    /// create registers nothing.
    private Result<StreamRegistryEntry> mintAndRegister(ResourceAddress addr,
                                                        String engineKey,
                                                        CreateRequest request,
                                                        RetentionPolicy retention) {
        return mintWithRetention(engineKey,
                                 partitionsOf(request),
                                 retention).flatMap(_ -> requireNamedPartitions(engineKey, request))
                                .flatMap(_ -> registerCatalogEntry(addr,
                                                                   enforcedRetention(engineKey, retention)));
    }

    /// What the engine enforces for the stream: the retention it holds when the stream already existed (an
    /// earlier publish auto-created it, `tolerateAlreadyExists`), else the one just minted.
    private RetentionPolicy enforcedRetention(String engineKey, RetentionPolicy minted) {
        return streamManager().enforcedConfig(engineKey)
                            .map(StreamConfig::retention)
                            .or(minted);
    }

    private Result<Unit> mintWithRetention(String engineKey, int partitions, RetentionPolicy retention) {
        return StreamErrorStatus.typed(ManagementStreamReplication.withClusterDefaults(nodeSupplier.get().kvStore(),
                                                                                       StreamConfig.streamConfig(engineKey,
                                                                                                                 partitions,
                                                                                                                 retention,
                                                                                                                 "latest"))
                                                                  .flatMap(config -> StreamCreateOutcome.tolerateAlreadyExists(streamManager().createStream(config))));
    }

    /// The retention of an API-created stream, resolved as a TOML stream's is (#3334): a body naming no retention field
    /// takes the declaration defaults ([#defaultRetention]); a body naming some declares ONLY those (the age, the bytes,
    /// the count), and an omitted dimension stays at the ring's sizing default, undeclared, as an omitted `max_*` key of a
    /// TOML `compound` section does. A malformed age, or a bound below 1 (refused by the engine at create), is the
    /// caller's input: 400 with the error's own message.
    private static Result<RetentionPolicy> declaredRetention(int partitions, CreateRequest request) {
        return RequestParse.asRequest(declaresRetention(request)
                                      ? namedRetention(request)
                                      : Result.success(defaultRetention(partitions)));
    }

    private static boolean declaresRetention(CreateRequest request) {
        return request.maxAge()
                      .isPresent() || request.maxBytes()
                                             .isPresent() || request.maxCount()
                                                                    .isPresent();
    }

    /// The declaration defaults of a stream minted without a retention declaration: `max_age` 24 h and
    /// `max_bytes = DeclarationDefaults.defaultMaxBytes(partitions)`, both declared (ST §2.2).
    static RetentionPolicy defaultRetention(int partitions) {
        var sizingDefaults = RetentionPolicy.retentionPolicy();

        return RetentionPolicy.retentionPolicy(sizingDefaults.maxCount(),
                                               DeclarationDefaults.defaultMaxBytes(partitions),
                                               DeclarationDefaults.DEFAULT_MAX_AGE_MS,
                                               DeclarationDefaults.DEFAULT_MODE)
                              .withDeclared(RetentionDimensions.retentionDimensions(false, true, true));
    }

    private static Result<RetentionPolicy> namedRetention(CreateRequest request) {
        return parsedAgeMs(request).map(ageMs -> retentionOf(request, ageMs));
    }

    private static Result<Option<Long>> parsedAgeMs(CreateRequest request) {
        return request.maxAge()
                      .map(age -> TimeSpan.timeSpan(age)
                                          .map(TimeSpan::toMillis)
                                          .map(Option::option))
                      .or(() -> Result.success(Option.none()));
    }

    private static RetentionPolicy retentionOf(CreateRequest request, Option<Long> ageMs) {
        var sizingDefaults = RetentionPolicy.retentionPolicy();
        var count = request.maxCount();
        var bytes = request.maxBytes();

        return RetentionPolicy.retentionPolicy(count.or(sizingDefaults.maxCount()),
                                               bytes.or(sizingDefaults.maxBytes()),
                                               ageMs.or(sizingDefaults.maxAgeMs()),
                                               DeclarationDefaults.DEFAULT_MODE)
                              .withDeclared(RetentionDimensions.retentionDimensions(count.isPresent(),
                                                                                    bytes.isPresent(),
                                                                                    ageMs.isPresent()));
    }

    private Result<StreamRegistryEntry> registerCatalogEntry(ResourceAddress addr, RetentionPolicy retention) {
        return namespacesService.registry()
                                .register(StreamRegistryEntry.operator(addr,
                                                                       retention,
                                                                       Instant.now()))
                                .mapError(cause -> mapRegistrationError(addr, cause));
    }

    private static Cause mapRegistrationError(ResourceAddress addr, Cause cause) {
        return cause == StreamRegistry.StreamRegistryError.General.ALREADY_REGISTERED
               ? new ManagementServerError.StreamAlreadyRegistered(addr.asString())
               : cause;
    }

    private Result<GroupResponse> createGroup(String namespace,
                                              String stream,
                                              String version,
                                              String groupsLiteral,
                                              GroupCreateRequest request) {
        return RequestParse.asRequest(ResourceAddress.resourceAddress(namespace, stream, version)).flatMap(addr -> joinGroupAtAddress(addr,
                                                                                                                                      request));
    }

    private Result<GroupResponse> joinGroupAtAddress(ResourceAddress addr, GroupCreateRequest request) {
        var streamName = addr.asString();
        var consumerId = "operator-" + System.nanoTime();

        return CoordinatorRefusal.typed(coordinator.joinGroup(request.groupId(),
                                                              streamName,
                                                              DEFAULT_PARTITIONS,
                                                              consumerId,
                                                              nodeSupplier.get().self())).map(_ -> new GroupResponse(addr.asString(),
                                                                                                                     request.groupId(),
                                                                                                                     "created"));
    }

    private Result<GroupResponse> deleteGroup(String namespace,
                                              String stream,
                                              String version,
                                              String groupsLiteral,
                                              String group) {
        return RequestParse.asRequest(ResourceAddress.resourceAddress(namespace, stream, version)).flatMap(addr -> leaveGroupAtAddress(addr,
                                                                                                                                       group));
    }

    private Result<GroupResponse> leaveGroupAtAddress(ResourceAddress addr, String group) {
        var streamName = addr.asString();
        var status = coordinator.groupStatus(group);

        if (status.isEmpty()) {
            return GROUP_NOT_FOUND.result();
        }

        var consumers = status.getOrDefault(streamName, List.of());
        var leaveResults = consumers.stream()
                                    .map(c -> CoordinatorRefusal.typed(coordinator.leaveGroup(group,
                                                                                              streamName,
                                                                                              c.consumerId())))
                                    .toList();

        return Result.allOf(leaveResults).map(_ -> new GroupResponse(addr.asString(), group, "deleted"));
    }

    Promise<DeleteResponse> deleteStream(String namespace, String stream, String version) {
        return RequestParse.asRequest(ResourceAddress.resourceAddress(namespace, stream, version))
                           .async()
                           .flatMap(this::destroyAtAddress);
    }

    /// Engine key via [StreamManager#engineKey] — same reasoning as [#publishOne]: a `system`-namespace
    /// address must resolve to the full address the engine keys the stream by, or this deletes the wrong key.
    ///
    /// #1224: releases the catalog reference this address holds, in addition to the pre-existing
    /// physical ring teardown — a stream created before this migration (or one this handler itself
    /// never registered, e.g. a legacy `STREAM_CREATE` name) has no catalog entry, so [#releaseCatalogEntry]
    /// tolerates [StreamRegistry.StreamRegistryError.General#NOT_FOUND] as a benign no-op rather than
    /// failing the whole delete.
    private Promise<DeleteResponse> destroyAtAddress(ResourceAddress addr) {
        var streamName = StreamManager.engineKey(addr);

        return retire(streamName).async()
                     .flatMap(_ -> releaseCatalogEntry(addr))
                     .map(_ -> new DeleteResponse(addr.asString(),
                                                  "deleted"));
    }

    /// #3796: the physical teardown answers from the catalog too. A node holding no ring for a stream the catalog knows is not the
    /// owner, and the owner's answer is "deleted": the committed config's removal is what tears the rings down on every node
    /// that applies it ([StreamPartitionManager#destroyUnmaterialized]). A stream neither this node nor the catalog knows
    /// stays [StreamError.StreamNotFound] at every node.
    private Result<Unit> retire(String streamName) {
        return streamManager().destroyStream(streamName)
                            .fold(cause -> retireUnmaterialized(streamName, cause),
                                  _ -> Result.unitResult());
    }

    private Result<Unit> retireUnmaterialized(String streamName, Cause cause) {
        return cause instanceof StreamError.StreamNotFound && isKnown(streamName)
               ? streamManager().destroyUnmaterialized(streamName)
               : cause.result();
    }

    private boolean isKnown(String engineKey) {
        return isCommitted(engineKey) || isRegistered(engineKey);
    }

    private Promise<Unit> releaseCatalogEntry(ResourceAddress addr) {
        return namespacesService.registry()
                                .releaseReference(addr)
                                .fold(StreamApiRoutes::tolerateMissingRegistryEntry);
    }

    private static Promise<Unit> tolerateMissingRegistryEntry(Result<StreamRegistry.ReleaseOutcome> result) {
        return result.fold(StreamApiRoutes::recoverIfNotFound,
                           _ -> Promise.success(Unit.unit()));
    }

    private static Promise<Unit> recoverIfNotFound(Cause cause) {
        return cause == StreamRegistry.StreamRegistryError.General.NOT_FOUND
               ? Promise.success(Unit.unit())
               : cause.promise();
    }

    private StreamPartitionManager streamManager() {
        return nodeSupplier.get()
                           .streamPartitionManager();
    }

    private StreamReadRouter streamReadRouter() {
        return nodeSupplier.get()
                           .streamReadRouter();
    }

    private StreamWriteRouter streamWriteRouter() {
        return nodeSupplier.get()
                           .streamWriteRouter();
    }
}
