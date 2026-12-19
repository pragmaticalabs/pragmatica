package org.pragmatica.storage;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;
import static org.pragmatica.lang.Unit.unit;

/// #4197, C-STR-Q10: the guard's floors per write class, the ledger of in-flight writes, the startup refusal of a band
/// too small for one seal, and the pressure signal.
class AhseDiskGuardTest {
    private static final long BLOCK = 1_000;
    private static final long ANCHOR = 100;
    private static final long HARD_FLOOR = 10_000;
    private static final long CRITICAL = HARD_FLOOR + BLOCK + ANCHOR;
    private static final long LOW = 50_000;

    /// A volume whose usable space the test sets, and a clock the test moves.
    private static final class Volume {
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
            guard.admit(new AhseDiskGuard.ReclaimProgress(), BLOCK)
                 .onSuccess(reservation -> write(reservation, volume, admitted, lowest));
            done.countDown();
        }

        private void write(AhseDiskGuard.Reservation reservation, Volume volume, AtomicLong admitted, AtomicLong lowest) {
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

    @Nested
    class Startup {
        /// The band must hold one maximum block plus one maximum anchor write.
        @Test
        void ahseDiskGuard_bandSmallerThanOneSeal_isRefused() {
            var tooNarrow = AhseDiskGuard.Watermarks.watermarks(LOW, HARD_FLOOR + BLOCK + ANCHOR - 1, HARD_FLOOR).unwrap();
            var refused = AhseDiskGuard.ahseDiskGuard(() -> Result.success(LOW * 2), () -> 0L, tooNarrow, BLOCK, ANCHOR, (_, _) -> unit());

            assertThat(failureOf(refused)).isInstanceOf(AhseDiskGuard.GuardError.BandTooSmall.class);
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
