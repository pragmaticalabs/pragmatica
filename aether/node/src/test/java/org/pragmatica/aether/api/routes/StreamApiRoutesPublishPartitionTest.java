// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.api.routes;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.api.ManagementServerError;
import org.pragmatica.aether.node.ManageableNode;
import org.pragmatica.aether.slice.RetentionPolicy;
import org.pragmatica.aether.slice.StreamConfig;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.stream.StreamNamespacesService;
import org.pragmatica.aether.stream.StreamError;
import org.pragmatica.aether.stream.StreamPartitionManager;
import org.pragmatica.aether.stream.forward.StreamForwardError;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.aether.stream.StreamWriteRouter;
import org.pragmatica.aether.stream.consumer.ConsumerGroupCoordinator;
import org.pragmatica.aether.stream.consumer.ConsumerGroupRegistry;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.WriteOutcome;
import org.pragmatica.http.HttpStatus;

import java.lang.reflect.Proxy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;
import static org.pragmatica.aether.stream.StreamPartitionManager.streamPartitionManager;

/// #524: Management-API publish (`StreamApiRoutes#publishOne`) hardwired every write to partition
/// 0, diverging from the app-publish path (#507), which routes by `@PartitionKey`. Management-API
/// publish writes untyped bytes with no event class to extract a key from, so the fix is an
/// explicit `partition` on [StreamApiRoutes.PublishRequest] — never key-based routing — validated
/// against the stream's actual partition count before ever reaching [StreamWriteRouter#publish].
/// This file pins four properties: (1) an omitted `partition` still targets 0 (unchanged
/// behavior), (2) an explicit in-range `partition` targets THAT partition and no other, (3) an
/// out-of-range `partition` fails 4xx naming the valid range instead of silently writing to
/// partition 0 or 500ing, and (4) when the stream's partition count cannot be determined (a genuine
/// materialization failure, not a race) the route reports the stream unavailable rather than
/// validating against a guessed count.
class StreamApiRoutesPublishPartitionTest {
    private static final String NAMESPACE = "com.example.app";
    private static final String STREAM = "orders";
    private static final String VERSION = "1.0.0";
    private static final String STREAM_ADDRESS = NAMESPACE + ":" + STREAM + ":" + VERSION;
    private static final int PARTITIONS = 4;

    private static ManageableNode nodeWith(StreamPartitionManager manager) {
        return (ManageableNode) Proxy.newProxyInstance(ManageableNode.class.getClassLoader(),
                                                       new Class[]{ManageableNode.class},
                                                       (_, method, _) -> stubbed(method.getName(), manager));
    }

    /// `publishOne`'s auto-create guard reads `kvStore()` before falling back to the management
    /// default, and `streamWriteRouter()` needs a real router over the SAME manager to append
    /// locally — both additional to the single `streamPartitionManager()` stub the delete-only
    /// proxy in `StreamApiRoutesDeleteStreamTest` required.
    private static Object stubbed(String method, StreamPartitionManager manager) {
        return switch (method) {
            case "streamPartitionManager" -> manager;
            case "kvStore" -> new KVStore<AetherKey, AetherValue>(null, null, null);
            case "streamWriteRouter" -> StreamWriteRouter.localOnly(manager);
            default -> throw new UnsupportedOperationException("Not stubbed in test proxy: " + method);
        };
    }

    private static StreamApiRoutes routesFor(StreamPartitionManager manager) {
        return StreamApiRoutes.streamApiRoutes(() -> nodeWith(manager),
                                               StreamNamespacesService.inMemory(),
                                               ConsumerGroupCoordinator.noOp(),
                                               ConsumerGroupRegistry.consumerGroupRegistry());
    }

    @Test
    void publish_partitionOmitted_targetsPartitionZero_unchangedBehavior() {
        var manager = streamPartitionManager(Long.MAX_VALUE);
        try {
            manager.createStream(StreamConfig.streamConfig(STREAM_ADDRESS, PARTITIONS, retention(), "latest"))
                   .onFailure(cause -> fail("stream create must succeed: " + cause));

            routesFor(manager).publishEvent(NAMESPACE, STREAM, VERSION, new StreamApiRoutes.PublishRequest("payload", Option.none()))
                              .await()
                              .onFailure(cause -> fail("publish with an omitted partition must succeed: " + cause))
                              .onSuccess(response -> assertThat(response.offset()).isEqualTo(0L));

            manager.readLocal(STREAM_ADDRESS, 0, 0, 10)
                   .onFailure(cause -> fail("partition 0 must hold the event: " + cause))
                   .onSuccess(events -> assertThat(events).hasSize(1));
        } finally {
            manager.close();
        }
    }

    @Test
    void publish_explicitInRangePartition_targetsThatPartitionOnly() {
        var manager = streamPartitionManager(Long.MAX_VALUE);
        try {
            manager.createStream(StreamConfig.streamConfig(STREAM_ADDRESS, PARTITIONS, retention(), "latest"))
                   .onFailure(cause -> fail("stream create must succeed: " + cause));

            routesFor(manager).publishEvent(NAMESPACE, STREAM, VERSION, new StreamApiRoutes.PublishRequest("payload", Option.some(2)))
                              .await()
                              .onFailure(cause -> fail("publish to an in-range partition must succeed: " + cause))
                              .onSuccess(response -> assertThat(response.offset()).isEqualTo(0L));

            manager.readLocal(STREAM_ADDRESS, 2, 0, 10)
                   .onFailure(cause -> fail("partition 2 must hold the event: " + cause))
                   .onSuccess(events -> assertThat(events).hasSize(1));

            manager.readLocal(STREAM_ADDRESS, 0, 0, 10)
                   .onFailure(cause -> fail("partition 0 read must succeed even when empty: " + cause))
                   .onSuccess(events -> assertThat(events).as("an explicit partition must not ALSO write partition 0")
                                                          .isEmpty());
        } finally {
            manager.close();
        }
    }

    @Test
    void publish_outOfRangePartition_fails400NamingValidRange_neverPartitionZeroNever500() {
        var manager = streamPartitionManager(Long.MAX_VALUE);
        try {
            manager.createStream(StreamConfig.streamConfig(STREAM_ADDRESS, PARTITIONS, retention(), "latest"))
                   .onFailure(cause -> fail("stream create must succeed: " + cause));

            routesFor(manager).publishEvent(NAMESPACE, STREAM, VERSION, new StreamApiRoutes.PublishRequest("payload", Option.some(PARTITIONS)))
                              .await()
                              .onSuccess(response -> fail("an out-of-range partition must fail, not publish at offset "
                                                          + response.offset()))
                              .onFailure(cause -> {
                                  assertThat(cause).isInstanceOf(ManagementServerError.InvalidPartition.class);
                                  assertThat(((ManagementServerError.InvalidPartition) cause).httpStatus())
                                          .isEqualTo(HttpStatus.BAD_REQUEST);
                              });

            manager.readLocal(STREAM_ADDRESS, 0, 0, 10)
                   .onFailure(cause -> fail("partition 0 read must succeed even when empty: " + cause))
                   .onSuccess(events -> assertThat(events).as("a rejected out-of-range partition must never silently "
                                                              + "fall back to writing partition 0")
                                                          .isEmpty());
        } finally {
            manager.close();
        }
    }

    /// #524 SHOULD-FIX 1 review finding: `ensureStreamExists`'s prior `.recover(_ -> Unit.unit())`
    /// swallowed a genuine materialization failure, leaving `streamInfo()` empty and letting
    /// `validatePartition` guess a hardcoded partition count instead. A zero-capacity manager forces
    /// `ensureStreamMaterialized`'s very first reservation to fail deterministically (never a
    /// transient race, so this pins a real failure, not a flake) — the route must surface a typed 4xx
    /// naming the stream, never guess a count and either wrongly accept or wrongly reject the request.
    @Test
    void publish_streamMaterializationFails_reportsStreamUnavailable_neverGuessesPartitionCount() {
        var manager = streamPartitionManager(0);
        try {
            routesFor(manager).publishEvent(NAMESPACE, STREAM, VERSION, new StreamApiRoutes.PublishRequest("payload", Option.none()))
                              .await()
                              .onSuccess(response -> fail("materialization must fail when capacity is exhausted, not "
                                                          + "publish at offset " + response.offset()))
                              .onFailure(cause -> {
                                  assertThat(cause).isInstanceOf(ManagementServerError.StreamUnavailable.class);
                                  assertThat(((ManagementServerError.StreamUnavailable) cause).httpStatus())
                                          .isEqualTo(HttpStatus.CONFLICT);
                              });

            assertThat(manager.streamInfo(STREAM_ADDRESS).isEmpty())
                    .as("a failed materialization must never leave a partition count to guess")
                    .isTrue();
        } finally {
            manager.close();
        }
    }

    /// #1564 (R3, v1680 N6): the FIRST publish to a stream that publish auto-creates takes the cluster default CF 2,
    /// and no peer has registered for the new partition yet, so it is refused before the append. Over REST that is a
    /// typed 503 (retryable), not a 500, and nothing is written. The manager's replication manager has an empty
    /// registry — exactly the state right after creation.
    @Test
    void publish_firstToAnAutoCreatedStream_beforeAnyPeerRegisters_is503Retryable_andWritesNothing() {
        var registry = org.pragmatica.aether.stream.replication.ReplicaRegistry.replicaRegistry();
        var replication = org.pragmatica.aether.stream.replication.ReplicationManager.replicationManager(new org.pragmatica.consensus.NodeId("node-0"),
                                                                                                        registry);
        var manager = streamPartitionManager(Long.MAX_VALUE, (_, _, _) -> org.pragmatica.lang.Result.unitResult(), replication);
        try {
            routesFor(manager).publishEvent(NAMESPACE, STREAM, VERSION, new StreamApiRoutes.PublishRequest("payload", Option.none()))
                              .await()
                              .onSuccess(response -> fail("with no registered peer a CF 2 publish must be refused, got offset "
                                                          + response.offset()))
                              .onFailure(cause -> {
                                  assertThat(cause).isInstanceOf(ManagementServerError.PublishRetryable.class);
                                  assertThat(((ManagementServerError.PublishRetryable) cause).httpStatus())
                                          .isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
                              });

            assertThat(manager.nextExpectedOffset(STREAM_ADDRESS, 0)).as("refused before the append").isZero();
        } finally {
            manager.close();
        }
    }

    /// #1564 (v1680 N-r3-4): on a NON-owner the owner's pre-append refusal comes back over the forward as
    /// `RemotePublishRetryable` (the owner answers the floor refusal retryable); it answers 503 like the owner-local
    /// case. A permanent forward failure keeps its own cause, so this mapping does not widen 503 to real errors.
    @Test
    void retryableRefusal_forwardedRetryable_is503_permanentForwardFailureIsNot() {
        var forwarded = StreamApiRoutes.retryableRefusal(STREAM_ADDRESS,
                                                         new org.pragmatica.aether.stream.forward.StreamForwardError.RemotePublishRetryable("Not enough replicas available for requested acknowledgment count"));
        var permanent = new org.pragmatica.aether.stream.forward.StreamForwardError.RemotePublishFailed("boom");

        assertThat(forwarded).isInstanceOf(ManagementServerError.PublishRetryable.class);
        assertThat(((ManagementServerError.PublishRetryable) forwarded).httpStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(StreamApiRoutes.retryableRefusal(STREAM_ADDRESS, permanent)).isSameAs(permanent);
    }

    /// #1944: a publish to a node whose copy of the stream is not yet the committed life (it has not applied the
    /// stream's config) used to answer 500 `Stream config not yet visible on this node`. The condition is transient and
    /// the refusal precedes any append, so it answers the same retryable 503 as the other pre-append refusals. Driven
    /// through the real publish route with the write router refusing exactly as `committedLife` does.
    @Test
    void publish_toANodeThatHasNotAppliedTheStreamConfig_is503Retryable_not500() {
        var manager = streamPartitionManager(Long.MAX_VALUE);
        try {
            manager.createStream(StreamConfig.streamConfig(STREAM_ADDRESS, PARTITIONS, retention(), "latest"))
                   .onFailure(cause -> fail("stream create must succeed: " + cause));
            var refusal = new StreamError.StreamConfigNotYetVisible(STREAM_ADDRESS);

            var result = refusingPublish(manager, refusal).publishEvent(NAMESPACE, STREAM, VERSION, new StreamApiRoutes.PublishRequest("payload", Option.none()))
                                                         .await();

            assertThat(result.isFailure()).isTrue();
            result.onFailure(cause -> {
                assertThat(cause).isInstanceOf(ManagementServerError.PublishRetryable.class);
                assertThat(((ManagementServerError.PublishRetryable) cause).httpStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
                assertThat(cause.message()).as("an accurate problem body: refused before writing, with the cause named")
                                           .contains("refused before writing", "Stream config not yet visible");
            });
        } finally {
            manager.close();
        }
    }

    /// The siblings: the owner has not finished promotion / this node is not the committed owner. Both refuse before any
    /// append, both are transient.
    @Test
    void publish_siblingPreAppendRefusals_are503Retryable() {
        for (Cause refusal : new Cause[]{new StreamError.OwnerNotActivated(STREAM_ADDRESS, 0),
                                        new StreamError.NotOwnerAppend(STREAM_ADDRESS, 0, new org.pragmatica.consensus.NodeId("owner"))}) {
            assertThat(StreamApiRoutes.retryableRefusal(STREAM_ADDRESS, refusal))
                    .as(refusal.getClass().getSimpleName())
                    .isInstanceOfSatisfying(ManagementServerError.PublishRetryable.class,
                                            retryable -> assertThat(retryable.httpStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));
        }
    }

    /// #2683: a forwarded publish whose frame the transport refused before writing it never reached the owner, so it is a
    /// pre-append refusal and answers the retryable 503 ("refused before writing, retry"), never the 503 "outcome unknown"
    /// the expired forward used to answer. An encode failure is known-not-written too but no retry fixes it, so it is NOT
    /// turned into the retry invitation.
    @Test
    void retryableRefusal_publishNotSent_is503Retryable_publishNotEncodedIsNot() {
        var owner = new NodeId("owner");
        Cause notSent = StreamForwardError.PublishNotSent.FACTORY.apply(new WriteOutcome.BackpressureRefused(owner));
        Cause notEncoded = StreamForwardError.PublishNotEncoded.FACTORY.apply(new WriteOutcome.EncodeFailed(owner, "PublishForward"));

        assertThat(StreamApiRoutes.retryableRefusal(STREAM_ADDRESS, notSent))
                .isInstanceOfSatisfying(ManagementServerError.PublishRetryable.class,
                                        retryable -> assertThat(retryable.httpStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));
        assertThat(StreamApiRoutes.retryableRefusal(STREAM_ADDRESS, notSent).message()).contains("refused before writing, retry");
        assertThat(StreamApiRoutes.retryableRefusal(STREAM_ADDRESS, notEncoded)).isSameAs(notEncoded);
    }

    /// Control: the allow-list is not widened to every transient cause or every stream error. A timeout may follow a
    /// write, and an oversize event or an unknown stream is not a refusal to retry, so these are NOT turned into the
    /// retryable 503: a non-stream cause keeps itself, a raw stream error keeps the 500 it answered on publish (the
    /// management funnel would otherwise give it its class status, which for some of them is a retry-inviting 503).
    @Test
    void retryableRefusal_doesNotWidenToOtherTransientOrPermanentCauses() {
        Cause timeout = StreamForwardError.General.FORWARD_TIMEOUT;

        assertThat(StreamApiRoutes.retryableRefusal(STREAM_ADDRESS, timeout)).isSameAs(timeout);
        for (Cause cause : new Cause[]{new StreamError.StreamNotFound("s"), new StreamError.EventTooLarge(2, 1)}) {
            var refused = StreamApiRoutes.retryableRefusal(STREAM_ADDRESS, cause);

            assertThat(ManagementStatus.statusOf(refused)).as(cause.getClass().getSimpleName()).isEqualTo(org.pragmatica.http.HttpStatus.INTERNAL_SERVER_ERROR);
            assertThat(refused.message()).isEqualTo(cause.message());
        }
    }

    private static StreamApiRoutes refusingPublish(StreamPartitionManager manager, Cause refusal) {
        var router = org.mockito.Mockito.mock(StreamWriteRouter.class);

        org.mockito.Mockito.when(router.publish(org.mockito.ArgumentMatchers.anyString(),
                                                org.mockito.ArgumentMatchers.anyInt(),
                                                org.mockito.ArgumentMatchers.any(byte[].class),
                                                org.mockito.ArgumentMatchers.anyLong()))
                           .thenReturn(refusal.<Long> promise());

        var node = (ManageableNode) Proxy.newProxyInstance(ManageableNode.class.getClassLoader(),
                                                           new Class[]{ManageableNode.class},
                                                           (_, method, _) -> method.getName().equals("streamWriteRouter")
                                                                             ? router
                                                                             : stubbed(method.getName(), manager));

        return StreamApiRoutes.streamApiRoutes(() -> node,
                                               StreamNamespacesService.inMemory(),
                                               ConsumerGroupCoordinator.noOp(),
                                               ConsumerGroupRegistry.consumerGroupRegistry());
    }

    private static RetentionPolicy retention() {
        return RetentionPolicy.retentionPolicy();
    }
}
