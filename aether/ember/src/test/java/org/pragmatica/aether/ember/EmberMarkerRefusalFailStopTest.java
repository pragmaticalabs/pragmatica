package org.pragmatica.aether.ember;

import org.junit.jupiter.api.Test;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.storage.EncryptionError;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// #4216, C-D6-1.am4: the filter both Ember fail-stop observers share (the cluster start's abortStart signal and the
/// per-node exit of a held-back, added or relaunched node). `start()` no longer carries the marker refusal
/// (C-D6-1.am2), so a terminal refusal must reach the fail-stop through the check's own promise; a check still retrying
/// (the promise pending, the node only not ready) and a stop's abandon must not.
class EmberMarkerRefusalFailStopTest {
    @Test
    void onMarkerRefusal_failStopsWithTheRefusal_whenTheMarkerCheckRefuses() throws InterruptedException {
        var failStoppedWith = new AtomicReference<Cause>();
        var failStopped = new CountDownLatch(1);
        var check = Promise.<Unit> promise();
        var refusal = new EncryptionError.EncryptedTierRequiresKeyring("artifacts", "k1");

        EmberCluster.onMarkerRefusal(check, cause -> record(cause, failStoppedWith, failStopped));
        assertNull(failStoppedWith.get(), "C-D6-1.am4: a check still retrying (only not ready) must not fail-stop");
        check.fail(refusal);

        assertTrue(failStopped.await(10, TimeUnit.SECONDS),
                   "C-D6-1.am4: a terminal marker refusal must fail-stop the node; a node left not-ready only fails this");
        assertEquals(refusal.message(), failStoppedWith.get().message(), "C-D6-1.am4: the fail-stop carries the refusal text");
    }

    @Test
    void onMarkerRefusal_doesNotFailStop_whenTheCheckWasAbandonedByAStop() throws InterruptedException {
        var failStoppedWith = new AtomicReference<Cause>();
        var failStopped = new CountDownLatch(1);
        var check = Promise.<Unit> promise();

        EmberCluster.onMarkerRefusal(check, cause -> record(cause, failStoppedWith, failStopped));
        check.fail(new EncryptionError.DhtMarkerCheckAbandoned("artifacts"));

        assertFalse(failStopped.await(1, TimeUnit.SECONDS), "a stop's abandon is the cluster's own stop, not a refusal");
        assertNull(failStoppedWith.get());
    }

    private static void record(Cause cause, AtomicReference<Cause> failStoppedWith, CountDownLatch failStopped) {
        failStoppedWith.set(cause);
        failStopped.countDown();
    }
}
