package org.pragmatica.dht.storage;

import java.util.concurrent.CountDownLatch;

/// Test [OwnerEpochGate] that holds each versioned write in the middle, inside the engine's store step, until [#release]. Nothing is
/// ever stale.
public record HoldingEpochGate(CountDownLatch inside, CountDownLatch released) implements OwnerEpochGate {
    public static HoldingEpochGate holdingEpochGate() {
        return new HoldingEpochGate(new CountDownLatch(1), new CountDownLatch(1));
    }

    @Override
    public boolean isStale(byte[] key, long epochIncarnation, long epochTerm, long epochCounter) {
        return false;
    }

    @Override
    public void advance(byte[] key, long epochIncarnation, long epochTerm, long epochCounter) {}

    @Override
    public boolean epochOrderingEnabled() {
        inside.countDown();
        awaitUninterrupted(released);

        return true;
    }

    public void awaitWriteInside() {
        awaitUninterrupted(inside);
    }

    public void release() {
        released.countDown();
    }

    /// Returns once `thread` waits (for the held write) or has ended (it did not wait).
    public static void awaitParkedOrEnded(Thread thread) {
        while (thread.getState() != Thread.State.WAITING && thread.getState() != Thread.State.TERMINATED) {
            Thread.onSpinWait();
        }
    }

    private static void awaitUninterrupted(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }
}
