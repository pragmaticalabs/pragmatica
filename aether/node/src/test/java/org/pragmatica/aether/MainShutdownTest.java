// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.node.AetherNode;
import org.pragmatica.aether.node.StopReport;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.storage.EncryptionError;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntConsumer;

import org.mockito.Mockito;
import org.apache.logging.log4j.Level;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.testlogging.LogCapture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// #838 review round 1 pins the expiry path of [Main#shutdownNode] directly, without touching the real
/// 30s [Main#SHUTDOWN_TIMEOUT] or the shared log4j2 context in the surefire fork:
///   - BLOCKING 1: `System.exit()` from a shutdown hook deadlocks (proven by the reviewer), so the expiry
///     path halts through an injected `IntConsumer` seam instead -- these tests assert it is invoked
///     (or not) rather than exercising a real JVM halt.
///   - SHOULD-FIX: [ThreadMXBean#dumpAllThreads] omits virtual threads; [Main#captureThreadDump] must
///     include them.
class MainShutdownTest {

    /// #1052 fix round 2 (N-2): SIGTERM while the DHT encryption-marker check is still retrying runs the
    /// shutdown hook, whose `stop()` ends `start()` with `DhtMarkerCheckAbandoned`. Before the fix that
    /// reached `exitWithError` -- "Failed to start node" at ERROR plus a second `System.exit(1)` from a
    /// non-hook thread -- for what was the operator's own stop. Pins: the abandon cause does NOT exit;
    /// every other start failure still does, with its own message.
    @Nested
    class StartFailure {

        @Test
        void onStartFailure_doesNotExit_whenTheNodeWasStoppedBeforeStartCompleted() {
            var exitedWith = new AtomicReference<String>();

            Main.onStartFailure(new EncryptionError.DhtMarkerCheckAbandoned("artifacts"), exitedWith::set);

            assertNull(exitedWith.get(), "a stop issued by the operator during start must not be turned into "
                                         + "a boot failure exit -- the shutdown hook that stopped the node owns the exit");
        }

        @Test
        void onStartFailure_exitsWithTheCauseMessage_forAnyOtherStartFailure() {
            var exitedWith = new AtomicReference<String>();
            var refusal = new EncryptionError.EncryptedTierRequiresKeyring("artifacts", "k1");

            Main.onStartFailure(refusal, exitedWith::set);

            assertEquals(refusal.message(), exitedWith.get(),
                         "a definite marker refusal must still exit(1) with its own message (#858 kept by #1052)");
        }

        /// #4216, C-D6-1.am4: start() no longer carries the marker refusal (C-D6-1.am2), so Main observes the check's own
        /// promise. A terminal refusal exits with its text; a check still retrying (the promise pending, the node only
        /// not ready) and a stop's abandon do not exit.
        @Test
        void failStopOnRefusal_exitsWithTheRefusalText_whenTheMarkerCheckRefuses() throws InterruptedException {
            var exitedWith = new AtomicReference<String>();
            var exited = new CountDownLatch(1);
            var check = Promise.<Unit> promise();
            var refusal = new EncryptionError.EncryptedTierRequiresKeyring("artifacts", "k1");

            Main.failStopOnRefusal(check, message -> recordExit(message, exitedWith, exited));
            assertNull(exitedWith.get(), "C-D6-1.am4: a check still retrying (only not ready) must not exit");
            check.fail(refusal);

            assertTrue(exited.await(10, TimeUnit.SECONDS),
                       "C-D6-1.am4: a terminal marker refusal must reach exitWithError; a node left not-ready only fails this");
            assertEquals(refusal.message(), exitedWith.get(), "C-D6-1.am4: the exit carries the refusal text");
        }

        @Test
        void failStopOnRefusal_doesNotExit_whenTheCheckWasAbandonedByAStop() throws InterruptedException {
            var exitedWith = new AtomicReference<String>();
            var exited = new CountDownLatch(1);
            var check = Promise.<Unit> promise();

            Main.failStopOnRefusal(check, message -> recordExit(message, exitedWith, exited));
            check.fail(new EncryptionError.DhtMarkerCheckAbandoned("artifacts"));

            assertFalse(exited.await(1, TimeUnit.SECONDS), "a stop's abandon is the operator's own stop, not a boot failure");
            assertNull(exitedWith.get());
        }

        private static void recordExit(String message, AtomicReference<String> exitedWith, CountDownLatch exited) {
            exitedWith.set(message);
            exited.countDown();
        }
    }

    @Nested
    class ShutdownNodeGate {

        @Test
        void shutdownNode_logsAndDoesNotHalt_whenStopResolvesInTime() {
            var node = Mockito.mock(AetherNode.class);
            Mockito.when(node.stop()).thenReturn(Promise.success(StopReport.clean()));

            var flushed = new AtomicBoolean(false);
            var haltedWith = new AtomicInteger(-1);

            Main.shutdownNode(node, timeSpan(200).millis(), () -> flushed.set(true), haltedWith::set);

            assertFalse(flushed.get(), "log flush must run only on the timeout path, not on a clean stop");
            assertEquals(-1, haltedWith.get(), "halt must not be invoked when stop() resolves in time");
        }

        @Test
        void shutdownNode_logsAtInfo_whenTheStopIsClean() {
            var capture = LogCapture.capture(Main.class, Level.INFO, false);

            try {
                Main.shutdownNode(stoppingWith(StopReport.clean()), timeSpan(200).millis(), () -> {}, _ -> {});

                assertTrue(capture.entries().contains(new LogCapture.Entry(Level.INFO, "Node stopped")),
                           "a clean stop logs 'Node stopped' at INFO, got " + capture.entries());
                assertTrue(capture.entries().stream().noneMatch(entry -> entry.level() == Level.WARN),
                           "a clean stop must not log a WARN, got " + capture.entries());
            } finally {
                capture.close();
            }
        }

        @Test
        void shutdownNode_logsAtWarnWithTheFailures_whenTheStopCompletedWithFailures() {
            var capture = LogCapture.capture(Main.class, Level.INFO, false);
            var report = StopReport.of(List.of(StopReport.StepFailure.stepFailure("App HTTP server",
                                                                                   Causes.cause("Promise timed out after 2000ms"))));

            try {
                Main.shutdownNode(stoppingWith(report), timeSpan(200).millis(), () -> {}, _ -> {});

                assertTrue(capture.messages(Level.WARN).stream().anyMatch(message -> message.contains("Node stopped with 1 step failure(s)")
                                                                                    && message.contains("App HTTP server: Promise timed out after 2000ms")),
                           "a stop completed with failures logs WARN with the failures, got " + capture.entries());
                assertTrue(capture.entries().stream().noneMatch(entry -> entry.level() == Level.INFO && entry.message().startsWith("Node stopped")),
                           "...and not at INFO, got " + capture.entries());
            } finally {
                capture.close();
            }
        }

        private static AetherNode stoppingWith(StopReport report) {
            var node = Mockito.mock(AetherNode.class);
            Mockito.when(node.stop()).thenReturn(Promise.success(report));
            return node;
        }

        @Test
        void shutdownNode_flushesLogsThenHalts_withTimeoutExitCode_whenStopNeverResolves() {
            var node = Mockito.mock(AetherNode.class);
            Mockito.when(node.stop()).thenReturn(Promise.promise()); // never resolves

            var flushed = new AtomicBoolean(false);
            var haltedWith = new AtomicInteger(-1);
            // #838 review round 1: pin the ORDER, not just that both eventually happened -- the halt
            // seam itself asserts flushed is already set at the moment it fires, so a regression that
            // halts before (or without) flushing fails here even if both flags end up true afterward.
            IntConsumer haltFn = code -> {
                assertTrue(flushed.get(), "halt must fire strictly after the flush completes");
                haltedWith.set(code);
            };

            Main.shutdownNode(node, timeSpan(200).millis(), () -> flushed.set(true), haltFn);

            assertTrue(flushed.get(), "log flush must run BEFORE halt -- halt() runs no appender flush of its own");
            assertEquals(Main.SHUTDOWN_TIMEOUT_EXIT_CODE, haltedWith.get(),
                         "the shutdown-timeout path must use its own exit code, distinct from the "
                         + "drain-completed self-exit's code 2 (AetherNode.java:415,437)");
        }
    }

    /// Exit (s), KVStore dispatcher design §3.2 step 3: the production dispatcher failure sink flushes the log before
    /// it halts, with its own exit code. Mutation: drop the flush (the halt seam's own assertion goes red).
    @Nested
    class KvDispatcherSink {

        @Test
        void kvDispatcherSink_flushesLogsThenHalts_withTheDispatcherExitCode() {
            var flushed = new AtomicBoolean(false);
            var haltedWith = new AtomicInteger(-1);
            IntConsumer haltFn = code -> {
                assertTrue(flushed.get(), "halt must fire strictly after the flush completes");
                haltedWith.set(code);
            };

            Main.kvDispatcherSink(() -> flushed.set(true), haltFn)
                .stopNode("kv-dispatcher-failed", new StackOverflowError("handler"));

            assertTrue(flushed.get(), "log flush must run BEFORE halt -- halt() runs no appender flush of its own");
            assertEquals(AetherNode.EXIT_KV_DISPATCHER_FAILED, haltedWith.get(),
                         "a dispatcher failure halts with its own exit code");
        }

        @Test
        void kvDispatcherSink_haltsEvenWhenTheFlushThrows() {
            var haltedWith = new AtomicInteger(-1);

            try {
                Main.kvDispatcherSink(() -> {
                                          throw new IllegalStateException("appender");
                                      },
                                      haltedWith::set)
                    .stopNode("kv-dispatcher-failed", new StackOverflowError("handler"));
            } catch (IllegalStateException expected) {
                // the flush failure propagates after the halt seam ran in the finally
            }

            assertEquals(AetherNode.EXIT_KV_DISPATCHER_FAILED, haltedWith.get(),
                         "the halt is in a finally, so a throwing flush cannot keep the process alive");
        }
    }

    /// The peers refuse a restarted node's new boot token (exit 78), so the FATAL line an operator reads asks for a new node, never for a restart.
    @Nested
    class FatalLineAdvice {

        @Test
        void kvDispatcherFailure_asksForAFreshNodeId() {
            assertAsksForAFreshNodeId(() -> Main.exitKvDispatcherFailed("kv-dispatcher-failed", new StackOverflowError("handler"), () -> {}, _ -> {}));
        }

        @Test
        void consensusStatePersistFailure_asksForAFreshNodeId() {
            assertAsksForAFreshNodeId(() -> Main.exitConsensusStatePersistFailed(Causes.cause("encode"), () -> {}, _ -> {}));
        }

        /// Exit 3: the halted process held its identity like any other, so the next process under its NodeId is refused as well.
        @Test
        void shutdownTimeout_asksForAFreshNodeId() {
            var node = Mockito.mock(AetherNode.class);

            Mockito.when(node.stop()).thenReturn(Promise.promise());

            assertAsksForAFreshNodeId(() -> Main.shutdownNode(node, timeSpan(50).millis(), () -> {}, _ -> {}));
        }

        private static void assertAsksForAFreshNodeId(Runnable exit) {
            try (var logs = LogCapture.capture(Main.class, Level.ERROR, false)) {
                exit.run();

                var fatal = logs.entries().getFirst().message();

                assertTrue(fatal.contains("replace the node under a fresh NodeId"), fatal);
                assertFalse(fatal.contains("re-sync"), fatal);
            }
        }
    }

    @Nested
    class ThreadDumpGate {

        @Test
        void captureThreadDump_includesAParkedVirtualThread() throws Exception {
            var latch = new CountDownLatch(1);
            var markerName = "mainshutdowntest-marker-vt-" + System.nanoTime();
            var vt = Thread.ofVirtual().name(markerName).start(() -> {
                try {
                    latch.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });

            try {
                // Give the scheduler a moment to actually mount and park the virtual thread before dumping.
                Thread.sleep(150);

                // #838 review round 1, JBCT-EX-01: captureThreadDump() returns Result<List<String>>, not a
                // throwing List<String> -- unwrap via Result#or rather than relying on an unchecked throw.
                List<String> dump = Main.captureThreadDump().or(List.of());

                assertTrue(dump.stream().anyMatch(line -> line.contains(markerName)),
                           "HotSpotDiagnosticMXBean#dumpThreads must include virtual threads -- "
                           + "ThreadMXBean#dumpAllThreads (the prior implementation) does not");
            } finally {
                latch.countDown();
                vt.join();
            }
        }
    }
}
