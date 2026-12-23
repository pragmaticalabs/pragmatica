package org.pragmatica.storage;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import static org.pragmatica.lang.Unit.unit;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;


/// #4197, C-STR-Q10: the guard's floors per write class, the ledger of in-flight writes, the startup refusal of a band
/// too small for a seal and the compaction after it, and the pressure signal.
class AhseDiskGuardTest {
    static final long BLOCK = 1_000;
    static final long ANCHOR = 100;
    static final long HARD_FLOOR = 10_000;
    static final long CRITICAL = HARD_FLOOR + 3 * BLOCK + 2 * ANCHOR;
    private static final long LOW = 50_000;

    /// A volume whose usable space the test sets, and a clock the test moves.
    static final class Volume {
        final AtomicLong usable = new AtomicLong();
        final AtomicLong nanos = new AtomicLong();
        final List<AhseDiskGuard.Pressure> signals = Collections.synchronizedList(new ArrayList<>());

        Volume(long usable) {
            this.usable.set(usable);
        }

        AhseDiskGuard guard() {
            return AhseDiskGuard.ahseDiskGuard(() -> Result.success(usable.get()),
                                               nanos::get,
                                               watermarks(),
                                               BLOCK,
                                               ANCHOR,
                                               this::signal)
                                .unwrap();
        }

        Unit signal(AhseDiskGuard.Pressure pressure, long available) {
            signals.add(pressure);

            return unit();
        }

        /// Space freed (or taken) on the volume, seen at the next reading once a refresh interval has passed.
        void change(long bytes) {
            usable.addAndGet(bytes);
            nanos.addAndGet(AhseDiskGuard.REFRESH_NANOS);
        }
    }

    private static AhseDiskGuard.Watermarks watermarks() {
        return AhseDiskGuard.Watermarks.watermarks(LOW, CRITICAL, HARD_FLOOR).unwrap();
    }

    private static Cause failureOf(Result<?> result) {
        return result.fold(cause -> cause, _ -> fail("expected a refusal"));
    }

    @Nested
    class Floors {
        /// Must-fail (i) at the guard: at the same usable space, an ordinary write is refused below critical and a seal is
        /// admitted into the band.
        @Test
        void admit_belowCritical_refusesNormalAndAdmitsReclaimProgress() {
            var guard = new Volume(CRITICAL + 10).guard();
            var refused = failureOf(guard.admit(AhseDiskGuard.NORMAL, BLOCK));

            assertThat(refused).isInstanceOf(StorageError.StorageFull.class);
            assertThat(refused.isTransient()).isTrue();
            assertThat(guard.admit(new AhseDiskGuard.ReclaimProgress(), BLOCK).isSuccess()).isTrue();
        }

        /// Must-fail (iii) at the guard: a seal that would go below the hard floor is refused.
        @Test
        void admit_reclaimBelowHardFloor_isRefused() {
            var guard = new Volume(HARD_FLOOR + BLOCK - 1).guard();

            assertThat(failureOf(guard.admit(new AhseDiskGuard.ReclaimProgress(), BLOCK))).isInstanceOf(StorageError.StorageFull.class);
        }

        /// A log's own rewrite uses the band below critical and stops one seal (a block and an anchor) above the hard floor;
        /// a seal is admitted into exactly what it left.
        @Test
        void admit_logRewrite_stopsOneSealAboveTheHardFloor() {
            var guard = new Volume(HARD_FLOOR + BLOCK + ANCHOR + 10).guard();

            assertThat(failureOf(guard.admit(new AhseDiskGuard.LogRewrite(), 11))).isInstanceOf(StorageError.StorageFull.class);
            assertThat(guard.admit(new AhseDiskGuard.LogRewrite(), 10).isSuccess()).isTrue();
            assertThat(guard.admit(new AhseDiskGuard.ReclaimProgress(), BLOCK + ANCHOR).isSuccess()).as("the next seal").isTrue();
        }
    }

    @Nested
    class Ledger {
        /// Must-fail (ii): N seals at once against a band that fits one. Exactly one is admitted, the simulated volume never
        /// goes below the hard floor, and the others succeed on retry once reclaim has freed space.
        @Test
        void admit_concurrentSealsAgainstOneBlockOfBand_neverGoBelowHardFloorAndRetrySucceeds() throws InterruptedException {
            var volume = new Volume(HARD_FLOOR + BLOCK);
            var guard = volume.guard();
            var sealers = 8;
            var start = new CountDownLatch(1);
            var done = new CountDownLatch(sealers);
            var admitted = new AtomicLong();
            var lowest = new AtomicLong(Long.MAX_VALUE);
            var pool = Executors.newFixedThreadPool(sealers);

            for (int i = 0; i < sealers; i++) {
                pool.execute(() -> sealOnce(guard, volume, start, done, admitted, lowest));
            }

            start.countDown();
            assertThat(done.await(10, TimeUnit.SECONDS)).isTrue();
            pool.shutdown();
            assertThat(admitted.get()).isEqualTo(1);
            assertThat(lowest.get()).isGreaterThanOrEqualTo(HARD_FLOOR);
            volume.change(BLOCK * sealers);
            for (int i = 1; i < sealers; i++) {
                var reservation = guard.admit(new AhseDiskGuard.ReclaimProgress(), BLOCK).unwrap();

                reservation.settle(Result.success(unit()));
                assertThat(volume.usable.addAndGet(-BLOCK)).isGreaterThanOrEqualTo(HARD_FLOOR);
            }
        }

        private void sealOnce(AhseDiskGuard guard,
                              Volume volume,
                              CountDownLatch start,
                              CountDownLatch done,
                              AtomicLong admitted,
                              AtomicLong lowest) {
            awaitStart(start);
            guard.admit(new AhseDiskGuard.ReclaimProgress(),
                        BLOCK)
                 .onSuccess(reservation -> write(reservation, volume, admitted, lowest));
            done.countDown();
        }

        private void write(AhseDiskGuard.Reservation reservation,
                           Volume volume,
                           AtomicLong admitted,
                           AtomicLong lowest) {
            admitted.incrementAndGet();
            lowest.accumulateAndGet(volume.usable.addAndGet(-BLOCK), Math::min);
            reservation.settle(Result.success(unit()));
        }

        private void awaitStart(CountDownLatch start) {
            try {
                start.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        /// A failed write gives its reservation back: the next write of the same size is admitted at once, with no new
        /// reading of the volume.
        @Test
        void settle_failedWrite_releasesItsReservation() {
            var guard = new Volume(CRITICAL + BLOCK).guard();
            var first = guard.admit(AhseDiskGuard.NORMAL, BLOCK).unwrap();

            assertThat(failureOf(guard.admit(AhseDiskGuard.NORMAL, BLOCK))).isInstanceOf(StorageError.StorageFull.class);
            first.settle(StorageError.WriteError.writeError("injected").result());
            assertThat(guard.admit(AhseDiskGuard.NORMAL, BLOCK).isSuccess()).isTrue();
        }

        /// A completed write stays counted until a reading sees it: releasing it does not hand its bytes out again.
        @Test
        void settle_completedWrite_staysCountedUntilTheNextReading() {
            var volume = new Volume(CRITICAL + BLOCK);
            var guard = volume.guard();

            guard.admit(AhseDiskGuard.NORMAL, BLOCK).unwrap().settle(Result.success(unit()));
            assertThat(failureOf(guard.admit(AhseDiskGuard.NORMAL, BLOCK))).isInstanceOf(StorageError.StorageFull.class);
            volume.change(0);
            assertThat(guard.admit(AhseDiskGuard.NORMAL, BLOCK).isSuccess()).isTrue();
        }
    }

    /// #4212: the volume is short of space while a maximum block, or a larger ordinary write that was refused, would not fit
    /// above the critical watermark.
    @Nested
    class Short {
        private static final long LARGE = 5 * BLOCK;
        private static final long TOO_LARGE = LOW - CRITICAL + 1;

        @Test
        void isShort_withNothingRefused_beginsOneByteBelowABlockAboveCritical() {
            var volume = new Volume(CRITICAL + BLOCK);
            var guard = volume.guard();

            assertThat(guard.isShort()).isFalse();
            volume.change(-1);
            assertThat(guard.isShort()).isTrue();
        }

        /// A refused anchor larger than a block makes the volume short until the anchor would fit. Its size is then forgotten: the
        /// same usable space is not short again.
        @Test
        void isShort_afterARefusedLargeAnchor_endsWithoutARetryOnceItWouldFit() {
            var volume = new Volume(CRITICAL + LARGE - 1);
            var guard = volume.guard();

            assertThat(guard.isShort()).as("control: nothing refused").isFalse();
            assertThat(failureOf(guard.admit(AhseDiskGuard.NORMAL, LARGE))).isInstanceOf(StorageError.StorageFull.class);
            assertThat(guard.isShort()).isTrue();
            volume.change(1);
            assertThat(guard.isShort()).as("it would fit").isFalse();
            volume.change(-1);
            assertThat(guard.isShort()).as("forgotten").isFalse();
        }

        /// The bytes a failed write gives back count as freed space: the refused size is forgotten with them, before any reading.
        @Test
        void isShort_whenAFailedWriteGivesBackTheRoom_forgetsTheRefusedSize() {
            var volume = new Volume(CRITICAL + LARGE);
            var guard = volume.guard();
            var inFlight = guard.admit(AhseDiskGuard.NORMAL, 1).unwrap();

            assertThat(failureOf(guard.admit(AhseDiskGuard.NORMAL, LARGE))).isInstanceOf(StorageError.StorageFull.class);
            assertThat(guard.isShort()).isTrue();
            inFlight.settle(StorageError.WriteError.writeError("injected").result());
            volume.change(-1);
            assertThat(guard.isShort()).isFalse();
        }

        /// A write larger than the distance between the low and the critical watermark keeps the volume short up to the low
        /// watermark, not longer. It is still refused there, by an error that names its size.
        @Test
        void isShort_afterARefusedWriteTooLargeForTheVolume_endsAtTheLowWatermark() {
            var volume = new Volume(CRITICAL + BLOCK);
            var guard = volume.guard();

            assertThat(failureOf(guard.admit(AhseDiskGuard.NORMAL, TOO_LARGE))).isInstanceOf(StorageError.StorageFull.class);
            volume.change(LOW - CRITICAL - BLOCK - 1);
            assertThat(guard.isShort()).as("one byte below the low watermark").isTrue();
            volume.change(1);
            assertThat(guard.isShort()).as("at the low watermark").isFalse();
            assertThat(failureOf(guard.admit(AhseDiskGuard.NORMAL, TOO_LARGE))).isEqualTo(new StorageError.StorageFull(LOW, TOO_LARGE, CRITICAL));
            assertThat(guard.isShort()).as("nor does the refusal there begin it again").isFalse();
            volume.change(-1);
            assertThat(guard.isShort()).as("nor later").isFalse();
        }

        /// Only ordinary writes are remembered: a refused seal is retried by the reclaim itself.
        @Test
        void isShort_afterARefusedSeal_isDecidedByOneBlock() {
            var volume = new Volume(HARD_FLOOR + BLOCK);
            var guard = volume.guard();

            assertThat(failureOf(guard.admit(new AhseDiskGuard.ReclaimProgress(), LARGE))).isInstanceOf(StorageError.StorageFull.class);
            volume.change(CRITICAL - HARD_FLOOR);
            assertThat(guard.isShort()).isFalse();
        }
    }

    @Nested
    class Startup {
        /// Must-fail (vi): the band must hold three maximum blocks plus two maximum anchor writes; one byte less is refused.
        @Test
        void ahseDiskGuard_bandSmallerThanASealItsCompactionAndTheNextSeal_isRefused() {
            assertThat(failureOf(guardWithBand(3 * BLOCK + 2 * ANCHOR - 1))).isEqualTo(new AhseDiskGuard.GuardError.BandTooSmall(3 * BLOCK + 2 * ANCHOR - 1,
                                                                                                                                 3 * BLOCK + 2 * ANCHOR));
            assertThat(guardWithBand(3 * BLOCK + 2 * ANCHOR).isSuccess()).isTrue();
        }

        private static Result<AhseDiskGuard> guardWithBand(long band) {
            return AhseDiskGuard.ahseDiskGuard(() -> Result.success(LOW * 2),
                                               () -> 0L,
                                               AhseDiskGuard.Watermarks.watermarks(LOW, HARD_FLOOR + band, HARD_FLOOR).unwrap(),
                                               BLOCK,
                                               ANCHOR,
                                               (_, _) -> unit());
        }

        @Test
        void watermarks_outOfOrder_areRefused() {
            assertThat(failureOf(AhseDiskGuard.Watermarks.watermarks(CRITICAL - 1, CRITICAL, HARD_FLOOR))).isInstanceOf(AhseDiskGuard.GuardError.InvalidWatermarks.class);
            assertThat(failureOf(AhseDiskGuard.Watermarks.watermarks(LOW, CRITICAL, CRITICAL))).isInstanceOf(AhseDiskGuard.GuardError.InvalidWatermarks.class);
        }

        @Test
        void watermarks_withoutHardFloor_defaultToHalfTheCriticalWatermark() {
            assertThat(AhseDiskGuard.Watermarks.watermarks(LOW, CRITICAL).unwrap().hardFloorBytes()).isEqualTo(CRITICAL / 2);
        }
    }

    /// Ruling C-A3-1 (c): "or" means either condition crosses a threshold, so the threshold is the larger of the
    /// percentage and the bytes. One volume size per deciding arm.
    @Nested
    class Defaults {
        private static final long GIB = 1L << 30;

        @Test
        void defaults_largeVolume_arePercentageDecided() {
            var volume = 1000 * GIB;
            var marks = AhseDiskGuard.Watermarks.defaults(volume).unwrap();

            assertThat(marks.lowBytes()).isEqualTo(volume / 100 * 10).isGreaterThan(2 * GIB);
            assertThat(marks.criticalBytes()).isEqualTo(volume / 100 * 5).isGreaterThan(GIB);
            assertThat(marks.hardFloorBytes()).isEqualTo(marks.criticalBytes() / 2);
        }

        @Test
        void defaults_smallVolume_areByteDecided() {
            var marks = AhseDiskGuard.Watermarks.defaults(8 * GIB).unwrap();

            assertThat(marks.lowBytes()).isEqualTo(2 * GIB).isGreaterThan(8 * GIB / 100 * 10);
            assertThat(marks.criticalBytes()).isEqualTo(GIB).isGreaterThan(8 * GIB / 100 * 5);
            assertThat(marks.hardFloorBytes()).isEqualTo(GIB / 2);
        }

        /// 100 GiB: 3 GiB free is above the bytes arm of low (2 GiB) but below its percentage arm (10 GiB), and above
        /// critical's bytes arm (1 GiB) but below its percentage arm (5 GiB): the percentage arm alone refuses an ordinary
        /// write.
        @Test
        void admit_largeVolumeAbovePercentArm_isRefusedByPercentageOnly() {
            var volume = new Volume(3 * GIB);
            var guard = guardWith(volume, 100 * GIB);

            assertThat(failureOf(guard.admit(AhseDiskGuard.NORMAL, 1))).isInstanceOf(StorageError.StorageFull.class);
            assertThat(volume.signals).containsExactly(AhseDiskGuard.Pressure.CRITICAL);
        }

        /// 8 GiB: 1.5 GiB free is above both percentage arms (0.8 and 0.4 GiB) but below the low bytes arm (2 GiB): low
        /// pressure by the bytes arm, and the ordinary write is still admitted (critical is 1 GiB).
        @Test
        void admit_smallVolumeBelowBytesArm_isLowPressureByBytesOnly() {
            var volume = new Volume(GIB + GIB / 2);
            var guard = guardWith(volume, 8 * GIB);

            assertThat(guard.admit(AhseDiskGuard.NORMAL, 1).isSuccess()).isTrue();
            assertThat(volume.signals).containsExactly(AhseDiskGuard.Pressure.LOW);
        }

        private AhseDiskGuard guardWith(Volume volume, long volumeBytes) {
            return AhseDiskGuard.ahseDiskGuard(() -> Result.success(volume.usable.get()),
                                               volume.nanos::get,
                                               AhseDiskGuard.Watermarks.defaults(volumeBytes).unwrap(),
                                               BLOCK,
                                               ANCHOR,
                                               volume::signal)
                                .unwrap();
        }
    }

    @Nested
    class PressureSignal {
        @Test
        void refresh_crossingWatermarks_signalsEachChangeOnce() {
            var volume = new Volume(LOW * 2);
            var guard = volume.guard();

            volume.change(-(LOW + 1));
            guard.admit(AhseDiskGuard.NORMAL, 1);
            volume.change(-(LOW - CRITICAL));
            guard.admit(AhseDiskGuard.NORMAL, 1);
            guard.admit(AhseDiskGuard.NORMAL, 1);
            volume.change(LOW);
            guard.admit(AhseDiskGuard.NORMAL, 1);
            assertThat(volume.signals).containsExactly(AhseDiskGuard.Pressure.LOW,
                                                       AhseDiskGuard.Pressure.CRITICAL,
                                                       AhseDiskGuard.Pressure.CLEAR);
        }

        @Test
        void ahseDiskGuard_startingBelowCritical_signalsAtOnce() {
            var volume = new Volume(CRITICAL - 1);

            volume.guard();
            assertThat(volume.signals).containsExactly(AhseDiskGuard.Pressure.CRITICAL);
        }
    }
}
