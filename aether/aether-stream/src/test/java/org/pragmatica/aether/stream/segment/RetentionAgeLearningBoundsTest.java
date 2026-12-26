// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.segment;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import javax.crypto.AEADBadTagException;

import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.Test;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Contract;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.CoreError;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.storage.BlockId;
import org.pragmatica.storage.EncryptionError;
import org.pragmatica.storage.MemoryTier;
import org.pragmatica.storage.MetadataStore;
import org.pragmatica.storage.StorageError;
import org.pragmatica.storage.StorageInstance;
import org.pragmatica.storage.StorageTier;
import org.pragmatica.storage.TierLevel;
import org.pragmatica.testing.Pause;
import org.pragmatica.testlogging.LogCapture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.stream.segment.SealedSegment.sealedSegment;
import static org.pragmatica.aether.stream.segment.StorageSegmentSink.storageSegmentSink;

/// #1616 R2/R3: learning the age of pre-restart segments reads whole blocks into heap, so it is bounded, a pass
/// never runs twice at once, and a block that cannot be read is read once per process, not once per pass.
class RetentionAgeLearningBoundsTest {
    private static final int SEGMENTS = 400;
    private static final long WINDOW_MS = 60 * 60 * 1000L;

    /// The verifier's P7: 400 pre-restart segments peaked at 400 concurrent block reads in one pass.
    @Test
    void aPassOverManyUnknownAges_keepsAtMostTheBoundInFlight_andLearnsThemAll() {
        var tier = new CountingTier();
        var setup = restartedWith(tier, SEGMENTS);

        setup.enforcer().enforceNow().await();

        assertThat(tier.peak.get()).as("peak in-flight block reads").isLessThanOrEqualTo(RetentionEnforcer.AGE_READ_CONCURRENCY);
        assertThat(setup.index().listSegments("orders", 0)).hasSize(SEGMENTS)
                                                         .allSatisfy(ref -> assertThat(ref.maxTimestamp()).isPositive());
    }

    /// Fixed-rate ticks can overlap a long pass: the second call joins the running pass instead of starting its
    /// own. Counted by passes, not by block reads -- the storage instance already coalesces concurrent reads of
    /// one block, so read counts cannot tell one pass from two. Each pass under pressure runs the pressure relief
    /// exactly once, so the relief count IS the pass count.
    @Test
    void overlappingPasses_runOnce() {
        var tier = new CountingTier();
        var setup = restartedWith(tier, SEGMENTS);
        var passes = new AtomicInteger();
        var enforcer = RetentionEnforcer.retentionEnforcer(setup.storage(),
                                                           setup.index(),
                                                           WINDOW_MS,
                                                           RetentionEnforcer.SegmentRetentionFloor.NONE,
                                                           RefDurability.LIVE,
                                                           SegmentReader.segmentReader(setup.storage(), setup.index()),
                                                           () -> 0.9,
                                                           passes::incrementAndGet);
        tier.holdReads();

        var first = enforcer.enforceNow();
        var second = enforcer.enforceNow();

        tier.releaseReads();
        first.await();
        second.await();
        assertThat(passes.get()).as("one pass ran; the overlapping call joined it").isEqualTo(1);
    }

    /// A block that cannot be read (a missing key, a damaged block) is remembered: the next pass does not read
    /// it again, and it stays withheld rather than aging out.
    @Test
    void anUnreadableBlock_isReadOnce_andStaysWithheld() {
        var tier = new CountingTier();
        var storage = StorageInstance.storageInstance("age", List.of(tier), MetadataStore.inMemoryMetadataStore("age"));
        var missing = BlockId.blockId(new byte[]{42}).unwrap();

        storage.createRef("streams/orders/0/0-2", missing).await();

        var index = new SegmentIndex();

        index.rebuildFromRefs(storage.resolveRef("streams/orders/0/0-2")
                                     .map(id -> Map.of("streams/orders/0/0-2", id))
                                     .unwrap());
        var enforcer = enforcer(storage, index);

        enforcer.enforceNow().await();
        enforcer.enforceNow().await();

        assertThat(tier.reads.get()).as("read on the first pass only").isEqualTo(1);
        assertThat(storage.resolveRef("streams/orders/0/0-2").isPresent()).as("withheld, not aged out").isTrue();
    }

    /// #1616 R3, narrowed: a TRANSIENT read failure (an I/O error, a timeout) is not remembered -- the next pass
    /// retries and learns the age, so one bad read cannot pin a segment against age-out until a restart. A
    /// SECONDARY unit pin of `StorageError.ReadError` (an exception thrown out of a tier read); the production I/O
    /// error from the disk tier, `FileError.ReadFailed`, is pinned on the real tier in `RetentionAgeDiskReadTest`.
    @Test
    void aTransientReadFailure_isRetriedOnTheNextPass() {
        assertRetried(new StorageError.ReadError("injected I/O error"));
    }

    /// #1630: a timeout is transient too.
    @Test
    void aReadTimeout_isRetriedOnTheNextPass() {
        assertRetried(new CoreError.Timeout("injected read timeout"));
    }

    /// #1639: a tier not yet admitted for reads (the DHT marker check still pending) is a bounded wait: retried.
    @Test
    void aTierNotYetAdmitted_isRetriedOnTheNextPass() {
        assertRetried(new StorageError.TierNotAdmitted("streams", 30_000));
    }

    /// #1639 nit: an exhausted VM while reading or decoding a block reaches here as the escape `Promise` wraps
    /// (#1311) before rethrowing; it says nothing about the block, so it is retried, never remembered.
    @Test
    void anExhaustedVm_isRetriedOnTheNextPass() {
        assertRetried(new CoreError.Exception("heap exhausted decoding a block", new OutOfMemoryError("probe")));
    }

    /// #1630: the classification is inverted -- anything that is not a timeout or an I/O error is deterministic. A
    /// block that fails its content check is read once, withheld, and counted, never re-read every pass. Red under
    /// "the old allow-list" (only a missing block and a corrupt record remembered).
    @Test
    void anIntegrityFailure_isDeterministic_readOnce() {
        var tier = new CountingTier();
        var setup = restartedWith(tier, 1);

        tier.corruptReads.set(true);
        setup.enforcer().enforceNow().await();
        setup.enforcer().enforceNow().await();

        assertThat(tier.failures.get()).as("the corrupt block is read on the first pass only").isEqualTo(1);
        assertUnknownAged(setup);
    }

    /// #1630: a block this node cannot decrypt (a missing or wrong key) is deterministic: read once, withheld,
    /// counted. Before, it was re-read on every pass, withheld, and logged only at DEBUG. Red under "the old
    /// allow-list".
    @Test
    void aDecryptionFailure_isDeterministic_readOnce() {
        var tier = new CountingTier();
        var setup = restartedWith(tier, 1);

        tier.failAlways.set(Option.some(new EncryptionError.DecryptionFailed(new AEADBadTagException("no key"))));
        setup.enforcer().enforceNow().await();
        setup.enforcer().enforceNow().await();

        assertThat(tier.failures.get()).as("the undecryptable block is read on the first pass only").isEqualTo(1);
        assertUnknownAged(setup);
    }

    /// #1649: only a `VirtualMachineError` escape is transient. Any other throwable escaping the read or decode (an
    /// ordinary decode bug, here an `IllegalStateException` wrapped as `CoreError.Exception` the way `Promise` wraps
    /// an escape) says something about the block: it is read once over three passes, withheld, counted, never
    /// retried silently forever. Red under "any escape is transient" (`exhaustedVm` true for every
    /// `CoreError.Exception`).
    @Test
    void anOrdinaryEscape_isDeterministic_readOnceOverThreePasses() {
        var tier = new CountingTier();
        var setup = restartedWith(tier, 1);

        tier.failAlways.set(Option.some(new CoreError.Exception("decode bug", new IllegalStateException("probe"))));
        setup.enforcer().enforceNow().await();
        setup.enforcer().enforceNow().await();
        setup.enforcer().enforceNow().await();

        assertThat(tier.failures.get()).as("the block is read on the first pass only").isEqualTo(1);
        assertUnknownAged(setup);
    }

    private static void assertUnknownAged(Setup setup) {
        assertThat(setup.index().listSegments("orders", 0)).singleElement()
                                                         .extracting(SegmentIndex.SegmentRef::maxTimestamp)
                                                         .as("withheld, never aged")
                                                         .isEqualTo(0L);
    }

    private static void assertRetried(Cause failure) {
        var tier = new CountingTier();
        var setup = restartedWith(tier, 1);

        tier.failWith.set(Option.some(failure));
        tier.failNextReads.set(1);
        setup.enforcer().enforceNow().await();
        assertThat(setup.index().listSegments("orders", 0)).singleElement()
                                                         .extracting(SegmentIndex.SegmentRef::maxTimestamp)
                                                         .as("unknown after the failed read")
                                                         .isEqualTo(0L);

        setup.enforcer().enforceNow().await();
        assertThat(setup.index().listSegments("orders", 0)).singleElement()
                                                         .extracting(SegmentIndex.SegmentRef::maxTimestamp)
                                                         .as("learned on the retry")
                                                         .satisfies(timestamp -> assertThat(timestamp).isPositive());
    }

    /// #1616 R2d: a pass frees its slot BEFORE resuming the callers waiting on it, so a waiter that immediately
    /// asks for another pass gets a new one rather than the result of the pass that just ended. The waiter here
    /// is a JOINER: it holds the pass's own promise, whose continuations run as it resolves.
    @Test
    void aWaitersImmediateCall_startsANewPass() {
        var tier = new CountingTier();
        var setup = restartedWith(tier, 16);
        var passes = new AtomicInteger();
        var enforcer = RetentionEnforcer.retentionEnforcer(setup.storage(),
                                                           setup.index(),
                                                           WINDOW_MS,
                                                           RetentionEnforcer.SegmentRetentionFloor.NONE,
                                                           RefDurability.LIVE,
                                                           SegmentReader.segmentReader(setup.storage(), setup.index()),
                                                           () -> 0.9,
                                                           passes::incrementAndGet);

        tier.holdReads();

        var first = enforcer.enforceNow();
        var joined = enforcer.enforceNow();
        var followUp = joined.flatMap(_ -> enforcer.enforceNow());

        tier.releaseReads();
        followUp.await();
        first.await();

        assertThat(passes.get()).as("the joiner's follow-up call ran a pass of its own").isEqualTo(2);
    }

    /// A scheduled pass that fails reclaims nothing and reports no disk pressure: the tick says so once, and again after a pass succeeded in
    /// between. Mutation: drop the `onFailure` of `noted`, or never clear its once-guard.
    @Test
    void enforce_aFailedPass_isSaidOnce_andAgainAfterASuccess() {
        var setup = restartedWith(new CountingTier(), 1);
        var broken = new AtomicBoolean(true);
        var enforcer = RetentionEnforcer.retentionEnforcer(setup.storage(),
                                                           setup.index(),
                                                           WINDOW_MS,
                                                           RetentionEnforcer.SegmentRetentionFloor.NONE,
                                                           RefDurability.LIVE,
                                                           SegmentReader.segmentReader(setup.storage(), setup.index()),
                                                           () -> pressureOrThrow(broken),
                                                           () -> 0);

        try (var capture = LogCapture.capture(RetentionEnforcer.class, Level.WARN, false)) {
            enforcer.enforce();
            enforcer.enforceNow().await();
            enforcer.enforce();
            enforcer.enforceNow().await();
            assertThat(capture.messages()).singleElement().asString().contains("Retention pass failed");

            broken.set(false);
            enforcer.enforce();
            enforcer.enforceNow().await();
            broken.set(true);
            enforcer.enforce();
            enforcer.enforceNow().await();
            assertThat(capture.messages()).hasSize(2);
        }
    }

    /// A pass still running when the node stops has no next tick, so its failure is not said. Mutation: drop the `closed` check of
    /// `reportFailedPass`.
    @Test
    void enforce_aPassThatFailsAfterTheStop_isSilent() {
        var setup = restartedWith(new CountingTier(), 1);
        var stop = new AtomicReference<Runnable>(() -> {});
        var enforcer = RetentionEnforcer.retentionEnforcer(setup.storage(),
                                                           setup.index(),
                                                           WINDOW_MS,
                                                           RetentionEnforcer.SegmentRetentionFloor.NONE,
                                                           RefDurability.LIVE,
                                                           SegmentReader.segmentReader(setup.storage(), setup.index()),
                                                           () -> stopThenThrow(stop.get()),
                                                           () -> 0);

        stop.set(enforcer::close);

        try (var capture = LogCapture.capture(RetentionEnforcer.class, Level.WARN, false)) {
            assertThat(enforcer.enforceNow().await().isFailure()).as("the pass did fail").isTrue();
            assertThat(capture.messages()).isEmpty();
        }
    }

    private static double stopThenThrow(Runnable stop) {
        stop.run();

        return pressureOrThrow(new AtomicBoolean(true));
    }

    private static double pressureOrThrow(AtomicBoolean broken) {
        if (broken.get()) {
            throw new IllegalStateException("pressure gauge failed");
        }

        return 0.0;
    }

    private static Setup restartedWith(CountingTier tier, int segments) {
        var storage = StorageInstance.storageInstance("age", List.of(tier), MetadataStore.inMemoryMetadataStore("age"));
        var sink = storageSegmentSink(storage, new SegmentIndex());
        var eventTime = System.currentTimeMillis() - WINDOW_MS / 2;

        for (var offset = 0; offset < segments; offset++) {
            sink.seal(sealedSegment("orders", 0, offset, offset, 1, eventTime, eventTime, encoded(offset, eventTime))).await();
        }

        tier.reads.set(0);

        var index = new SegmentIndex();

        index.rebuildFromRefs(allRefs(storage, segments));

        return new Setup(storage, index, enforcer(storage, index));
    }

    private static Map<String, BlockId> allRefs(StorageInstance storage, int segments) {
        var refs = new HashMap<String, BlockId>();

        for (var offset = 0; offset < segments; offset++) {
            var name = "streams/orders/0/" + offset + "-" + offset;

            storage.resolveRef(name).onPresent(id -> refs.put(name, id));
        }

        return refs;
    }

    private static RetentionEnforcer enforcer(StorageInstance storage, SegmentIndex index) {
        return RetentionEnforcer.retentionEnforcer(storage,
                                                   index,
                                                   WINDOW_MS,
                                                   RetentionEnforcer.SegmentRetentionFloor.NONE,
                                                   SegmentReader.segmentReader(storage, index));
    }

    private static byte[] encoded(long offset, long eventTime) {
        return ByteBuffer.allocate(21).order(ByteOrder.BIG_ENDIAN).putLong(offset).putLong(eventTime).putInt(1).put((byte) offset).array();
    }

    private record Setup(StorageInstance storage, SegmentIndex index, RetentionEnforcer enforcer) {}

    /// A memory tier whose reads take a moment and are counted, with the peak number in flight at once. A test that
    /// needs a pass to be still running holds the reads: the pass cannot end before they are released (#4848).
    private static final class CountingTier implements StorageTier {
        private final MemoryTier delegate = MemoryTier.memoryTier(64L * 1024 * 1024, TierLevel.MEMORY);
        final AtomicInteger reads = new AtomicInteger();
        final AtomicInteger inFlight = new AtomicInteger();
        final AtomicInteger peak = new AtomicInteger();
        final AtomicInteger failNextReads = new AtomicInteger();
        final AtomicInteger failures = new AtomicInteger();
        final AtomicReference<Option<Cause>> failWith = new AtomicReference<>(Option.none());
        final AtomicReference<Option<Cause>> failAlways = new AtomicReference<>(Option.none());
        final AtomicBoolean corruptReads = new AtomicBoolean();
        private final AtomicReference<Promise<Unit>> readGate = new AtomicReference<>(Promise.unitPromise());

        @Contract
        void holdReads() {
            readGate.set(Promise.promise());
        }

        @Contract
        void releaseReads() {
            readGate.get().succeed(Unit.unit());
        }

        @Override
        public Promise<Option<byte[]>> get(BlockId id) {
            if (corruptReads.get()) {
                failures.incrementAndGet();

                return Promise.success(Option.some(new byte[]{1, 2, 3}));
            }

            if (failAlways.get().isPresent()) {
                failures.incrementAndGet();

                return failAlways.get().unwrap().promise();
            }

            if (failNextReads.getAndDecrement() > 0) {
                failures.incrementAndGet();

                return failWith.get().or(() -> Causes.cause("injected failure")).promise();
            }

            reads.incrementAndGet();
            peak.accumulateAndGet(inFlight.incrementAndGet(), Math::max);

            return readGate.get()
                           .flatMap(_ -> Promise.lift(Causes::fromThrowable, this::pause))
                           .flatMap(_ -> delegate.get(id))
                           .fold(this::released);
        }

        /// Counted out as a DEPENDENT step, before whoever awaits the read sees it complete.
        private Promise<Option<byte[]>> released(Result<Option<byte[]>> result) {
            inFlight.decrementAndGet();

            return Promise.resolved(result);
        }

        private Unit pause() {
            Pause.pause(Duration.ofMillis(2));

            return Unit.unit();
        }

        @Override
        public Promise<Unit> put(BlockId id, byte[] content) {
            return delegate.put(id, content);
        }

        @Override
        public Promise<Unit> delete(BlockId id) {
            return delegate.delete(id);
        }

        @Override
        public Promise<Boolean> exists(BlockId id) {
            return delegate.exists(id);
        }

        @Override
        public TierLevel level() {
            return delegate.level();
        }

        @Override
        public long usedBytes() {
            return delegate.usedBytes();
        }

        @Override
        public long maxBytes() {
            return delegate.maxBytes();
        }
    }
}
