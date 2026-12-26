// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream;

import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.stream.LongStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.pragmatica.aether.slice.ConsumerConfig;
import org.pragmatica.aether.slice.RetentionPolicy;
import org.pragmatica.aether.slice.StreamConfig;
import org.pragmatica.aether.slice.generation.Epoch;
import org.pragmatica.aether.slice.kvstore.AetherValue.StreamPartitionOwnershipValue;
import org.pragmatica.aether.stream.forward.StreamForwardClient;
import org.pragmatica.aether.stream.forward.StreamForwardMessage;
import org.pragmatica.aether.stream.forward.StreamForwardTransport;
import org.pragmatica.aether.stream.replication.ForwardCatchupTransport;
import org.pragmatica.aether.stream.replication.PartitionBackfill;
import org.pragmatica.aether.stream.replication.ReplicaRegistry;
import org.pragmatica.aether.stream.segment.ConsumerCursorStore;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.WriteOutcome;
import org.pragmatica.hlc.HlcTimestamp;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.SharedScheduler;
import org.pragmatica.lang.utils.Time;
import org.pragmatica.testing.ControlledTime;

import static org.assertj.core.api.Assertions.assertThat;

/// #2574 pressure test (CTO, know 89e17399a9): the FORWARD send rate under a refusing lane, F1 vs pre-F1. Each caller class
/// whose next read is driven by its trigger rather than a timer -- the backfill gap trigger, the consumer poll, the owner
/// activation gate -- runs against the REAL forward client, at the production 2 s read timeout, in two arms that differ only
/// in what the transport tells the client:
///
/// - `SILENT_DROP`, pre-F1: the frame is dropped but reported `Sent`, so every read waits out its 2 s timeout;
/// - `REFUSING`, F1: the transport reports `BackpressureRefused`, the read fails at once, and the caller holds by its
///   `RefusalBackoff` (250 ms doubling to 4 s, +-20%).
///
/// All six scenarios run together for 60 s of held time ([ControlledTime]), each triggered every 20 ms, counting the FORWARD
/// frames the client hands the transport. Reported: the first-10 s burst and the sustained 60 s window, each against pre-F1. Asserted, as ruled: the
/// sustained window does not rise (one frame of slack per probed peer for the window edge), and the burst stays within the
/// ruled "slightly above" (sends at about 0, 0.25, 0.75, 1.75, 3.75, 7.75 s against one per 2 s: at most 1.5x + 1).
/// Controls: the pre-F1 arm sends one frame per peer and timeout, so held time did run the timeouts it is compared by; the
/// refusing arm sends no less than its longest holds allow, so a hold that never ends in held time is not taken for a low rate.
@Timeout(value = 180, unit = TimeUnit.SECONDS)
class ForwardRefusalPressureTest {
    private static final NodeId SELF = new NodeId("self");
    private static final NodeId OWNER = new NodeId("owner");
    private static final NodeId PEER_A = new NodeId("peer-a");
    private static final NodeId PEER_B = new NodeId("peer-b");
    private static final String STREAM = "orders";
    private static final TimeSpan READ_TIMEOUT = TimeSpan.timeSpan(2).seconds();
    private static final TimeSpan BURST = TimeSpan.timeSpan(10).seconds();
    private static final TimeSpan SUSTAINED = TimeSpan.timeSpan(60).seconds();
    private static final TimeSpan TRIGGER_EVERY = TimeSpan.timeSpan(20).millis();

    @RegisterExtension
    final ControlledTime time = ControlledTime.controlledTime();

    private enum Arm {
        SILENT_DROP,
        REFUSING
    }

    /// Records when each FORWARD frame was handed to it; delivers none.
    private static final class CountingTransport implements StreamForwardTransport {
        private final Arm arm;
        private final List<Long> sentAtNanos = new CopyOnWriteArrayList<>();

        private CountingTransport(Arm arm) {
            this.arm = arm;
        }

        @Override
        public Promise<WriteOutcome> send(NodeId target, StreamForwardMessage message) {
            sentAtNanos.add(Time.nanos());

            return Promise.success(arm == Arm.REFUSING
                                   ? new WriteOutcome.BackpressureRefused(target)
                                   : new WriteOutcome.Sent(target));
        }
    }

    private record Counts(int burst, int sustained) {}

    /// One caller class in one arm: `trigger` makes it read, `stop` releases what it holds.
    private record Scenario(CountingTransport transport, Runnable trigger, Runnable stop) {
        private Counts counts(long start) {
            return new Counts(sentBefore(start + BURST.nanos()), sentBefore(start + SUSTAINED.nanos()));
        }

        private int sentBefore(long end) {
            return (int) transport.sentAtNanos.stream().filter(at -> at < end).count();
        }
    }

    private static StreamForwardClient client(CountingTransport transport) {
        return StreamForwardClient.streamForwardClient(SELF, transport, READ_TIMEOUT, READ_TIMEOUT);
    }

    @Test
    void refusingLane_sustainedSendRateDoesNotRise_andTheFirst10sBurstStaysSlight_perCallerClass() {
        var classes = List.<Function<Arm, Scenario>>of(ForwardRefusalPressureTest::backfillGapTrigger,
                                                       ForwardRefusalPressureTest::consumerPoll,
                                                       ForwardRefusalPressureTest::ownerActivationGate);
        var names = List.of("backfill gap trigger", "consumer poll", "owner activation gate (2 peers)");
        var peers = List.of(1, 1, 2);
        var silentArm = classes.stream().map(scenario -> scenario.apply(Arm.SILENT_DROP)).toList();
        var refusingArm = classes.stream().map(scenario -> scenario.apply(Arm.REFUSING)).toList();
        var start = Time.nanos();

        try {
            drive(start, silentArm, refusingArm);
        } finally {
            silentArm.forEach(scenario -> scenario.stop().run());
            refusingArm.forEach(scenario -> scenario.stop().run());
        }

        for (var index = 0; index < classes.size(); index++) {
            var silent = silentArm.get(index).counts(start);
            var refusing = refusingArm.get(index).counts(start);
            var slack = peers.get(index);

            System.out.printf("PRESSURE %s readTimeout=2s first10s: silentDrop=%d refusing=%d | sustained60s: silentDrop=%d refusing=%d%n",
                              names.get(index),
                              silent.burst(),
                              refusing.burst(),
                              silent.sustained(),
                              refusing.sustained());
            // Three runs of this test on real time: silent 30 per peer in every run, refusing 17 to 19 per peer.
            assertThat(silent.sustained()).as("%s: CONTROL, pre-F1 sends one frame per peer and 2 s timeout", names.get(index))
                                          .isEqualTo(30 * slack);
            // 16 is what the longest holds (+20%) leave: sends at 0, 0.3, 0.9, 2.1, 4.5 s and then every 4.8 s.
            assertThat(refusing.sustained()).as("%s: CONTROL, the refusing arm sends again after each hold", names.get(index))
                                            .isGreaterThanOrEqualTo(16 * slack);
            assertThat(refusing.sustained()).as("%s: sustained 60 s, refusing vs pre-F1", names.get(index))
                                            .isLessThanOrEqualTo(silent.sustained() + slack);
            assertThat((double) refusing.burst()).as("%s: first 10 s, refusing vs pre-F1", names.get(index))
                                                 .isLessThanOrEqualTo(silent.burst() * 1.5 + slack);
            assertThat(refusing.burst()).as("%s: the refusing arm was exercised", names.get(index)).isPositive();
        }
    }

    /// Triggers every scenario each [#TRIGGER_EVERY] until [#SUSTAINED] after `start`.
    private void drive(long start, List<Scenario> silentArm, List<Scenario> refusingArm) {
        while (Time.nanos() - start < SUSTAINED.nanos()) {
            silentArm.forEach(scenario -> scenario.trigger().run());
            refusingArm.forEach(scenario -> scenario.trigger().run());
            time.advance(TRIGGER_EVERY);
        }
    }

    // ---------------------------------------------------------------- backfill gap trigger

    /// One backfill call per received batch (`ReplicationReceiveHandler` -> `onGap`), here every 20 ms, against the owner.
    private static Scenario backfillGapTrigger(Arm arm) {
        var transport = new CountingTransport(arm);
        var registry = ReplicaRegistry.replicaRegistry();
        var partitions = StreamPartitionManager.streamPartitionManager(Long.MAX_VALUE);

        partitions.createStream(StreamConfig.streamConfig(STREAM));
        registry.registerReplica(STREAM, 0, OWNER);
        registry.updateWatermark(STREAM, 0, OWNER, 4L);
        registry.registerReplica(STREAM, 0, SELF);
        var backfill = PartitionBackfill.partitionBackfill(registry,
                                                           partitions.alignedRecovery(),
                                                           ForwardCatchupTransport.forwardCatchupTransport(client(transport), 64),
                                                           SELF);

        return new Scenario(transport, () -> backfill.backfill(STREAM, 0), partitions::close);
    }

    // ---------------------------------------------------------------- consumer poll

    /// A consumer whose reads are forwarded to the owner (`StreamReadRouter.readFrom` -> `readRemoteValidated`), polled at its
    /// own interval and woken by appends every 20 ms.
    private static Scenario consumerPoll(Arm arm) {
        var transport = new CountingTransport(arm);
        var forwardClient = client(transport);
        var manager = StreamPartitionManager.streamPartitionManager();

        manager.createStream(StreamConfig.streamConfig(STREAM, 1, RetentionPolicy.retentionPolicy(10_000, 1024 * 1024, 60_000), "earliest"));
        var runtime = new ConsumerRuntimeState(manager,
                                               DeadLetterHandler.deadLetterHandler(),
                                               Option.some(inMemoryCursorStore()),
                                               Option.none(),
                                               forwardedReader(forwardClient),
                                               ConsumerRuntimeState.DEAD_LETTER_APPEND_TIMEOUT,
                                               Time::millis,
                                               SharedScheduler::schedule);

        runtime.subscribe(STREAM, 0, ConsumerConfig.consumerConfig("group-1"), (_, _, _) -> Promise.unitPromise());
        var tick = new AtomicInteger();

        return new Scenario(transport,
                            () -> manager.publishLocal(STREAM, 0, ("wake-" + tick.incrementAndGet()).getBytes(), tick.get()),
                            () -> closeConsumer(runtime, manager));
    }

    private static void closeConsumer(StreamConsumerRuntime runtime, StreamPartitionManager manager) {
        runtime.close();
        manager.close();
    }

    /// The consumer's forwarded read, as `StreamReadRouter.forwardValidated` makes it.
    private static StreamConsumerRuntime.PartitionReader forwardedReader(StreamForwardClient forwardClient) {
        return new StreamConsumerRuntime.PartitionReader() {
            @Override
            public Promise<List<OffHeapRingBuffer.RawEvent>> read(String stream, int partition, long from, int max) {
                return forwardClient.readRemote(OWNER, stream, partition, from, max)
                                    .map(_ -> List.of());
            }

            @Override
            public Promise<StreamPartitionManager.EpochRead> readFrom(String stream, int partition, long from, int max, Epoch epoch) {
                return forwardClient.readRemoteValidated(OWNER, stream, partition, from, max, epoch)
                                    .map(result -> new StreamPartitionManager.EpochRead(List.of(), result.ownerEpoch()));
            }
        };
    }

    // ---------------------------------------------------------------- owner activation gate

    /// An owner whose promotion gate probes two peers over the catch-up read class (`OwnerPeerReads.appendedWatermark`, the
    /// production probe), demanded every 20 ms (`admit`, once per owner action).
    private static Scenario ownerActivationGate(Arm arm) {
        var transport = new CountingTransport(arm);
        var forwardClient = client(transport);
        var record = StreamPartitionOwnershipValue.streamPartitionOwnershipValue(SELF, Epoch.epoch(0L, 1L, 0), 1L, HlcTimestamp.ZERO);
        var gate = OwnerActivation.ownerActivation(SELF,
                                                   (_, _) -> Option.some(record),
                                                   (_, _) -> true,
                                                   Option.none(),
                                                   () -> List.of(SELF, PEER_A, PEER_B),
                                                   (target, stream, partition) -> OwnerPeerReads.appendedWatermark(forwardClient::readRemoteCatchup,
                                                                                                                   target,
                                                                                                                   stream,
                                                                                                                   partition,
                                                                                                                   64),
                                                   (_, _) -> -1L,
                                                   (_, _, _, tail) -> Promise.success(tail),
                                                   () -> true,
                                                   (_, _, _, from, to) -> Promise.success(LongStream.rangeClosed(from, to)
                                                                                                    .mapToObj(offset -> OffHeapRingBuffer.RawEvent.rawEvent(offset,
                                                                                                                                                            new byte[]{1},
                                                                                                                                                            1L))
                                                                                                    .toList()),
                                                   _ -> Unit.unit(),
                                                   PromotionTestRanges.NEVER_ALARM);

        gate.clockNanos(Time::nanos);

        return new Scenario(transport, () -> gate.admit(STREAM, 0), () -> {});
    }

    // ---------------------------------------------------------------- shared

    private static ConsumerCursorStore inMemoryCursorStore() {
        var stored = new ConcurrentHashMap<String, Long>();

        return new ConsumerCursorStore() {
            @Override
            public Promise<CommitOutcome> commit(String group, String stream, int partition, long offset) {
                stored.put(group + stream + partition, offset);

                return Promise.success(CommitOutcome.persisted());
            }

            @Override
            public Promise<Option<Long>> fetch(String group, String stream, int partition) {
                return Promise.success(Option.option(stored.get(group + stream + partition)));
            }
        };
    }
}
