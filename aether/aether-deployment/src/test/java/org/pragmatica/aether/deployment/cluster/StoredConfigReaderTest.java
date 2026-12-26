// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.slice.kvstore.AetherValue.ClusterConfigValue;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.utility.warning.OperatorWarning;
import org.pragmatica.utility.warning.OperatorWarningCode;
import org.pragmatica.utility.warning.OperatorWarningSink;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/// #4398: the warning about an unreadable stored configuration is closed in the event log once a readable one is in force, also when the
/// leader that raised it is gone. Every reader here is one leadership; all of them share one event log.
class StoredConfigReaderTest {
    private static final String UNREADABLE = "stored-cluster-config-unreadable";
    private static final String READABLE = "stored-cluster-config-readable";

    private final SharedLog eventLog = new SharedLog();
    private final OperatorWarningSink sink = OperatorWarningSink.handingOffTo(eventLog::append);

    @Test
    void inForce_sameLeaderReadsTheRepairedText_closesTheWarningOnce() {
        var leader = leader();

        leader.inForce(broken(1L), true, sink);
        leader.inForce(readable(2L), true, sink);
        leader.inForce(readable(2L), true, sink);

        logStays(UNREADABLE, READABLE);
    }

    /// Red when: a leader that reads the repaired text first leaves the warning of the earlier leader open.
    @Test
    void inForce_nextLeaderReadsTheRepairedTextFirst_closesTheWarningOfTheEarlierLeader() {
        leader().inForce(broken(1L), true, sink);
        logBecomes(UNREADABLE);
        var next = leader();

        next.inForce(readable(2L), true, sink);
        next.inForce(readable(2L), true, sink);

        logStays(UNREADABLE, UNREADABLE, READABLE);
        assertThat(eventLog.reads.get()).as("one look at the log per leadership").isEqualTo(1);
    }

    /// Red when: only a readable text closes the warning, and a removed one does not.
    @Test
    void exact_nextLeaderFindsNoStoredText_closesTheWarningOfTheEarlierLeader() {
        leader().inForce(broken(1L), true, sink);
        logBecomes(UNREADABLE);

        leader().exact(Option.none(), sink);

        logStays(UNREADABLE, UNREADABLE, READABLE);
    }

    /// Red when: a log that could not be read, or a recovery that did not land, is taken for "nothing to close".
    @Test
    void inForce_logNotReadableThenRecoveryNotLanded_theNextReadsCloseTheWarning() {
        leader().inForce(broken(1L), true, sink);
        logBecomes(UNREADABLE);
        var next = leader();

        eventLog.readable = false;
        readUntil(next, () -> eventLog.reads.get() >= 2);
        eventLog.landing = false;
        eventLog.readable = true;
        readUntil(next, () -> eventLog.refusedClosings.get() >= 2);
        logStays(UNREADABLE);
        eventLog.landing = true;
        readUntil(next, () -> eventLog.codes.size() > 1);

        logStays(UNREADABLE, UNREADABLE, READABLE);
    }

    /// Red when: the answer of the log is acted on although the text broke again meanwhile, so the log would end in "can be read".
    @Test
    void inForce_textBreaksWhileTheLogIsRead_theWarningStaysOpen() {
        leader().inForce(broken(1L), true, sink);
        logBecomes(UNREADABLE);
        var next = leader();
        var answer = Promise.<Boolean> promise();

        eventLog.pending.set(Option.some(answer));
        next.inForce(readable(2L), true, sink);
        logIsRead();
        next.inForce(broken(3L), true, sink);
        logBecomes(UNREADABLE, UNREADABLE);
        answer.succeed(true);

        logStays(UNREADABLE, UNREADABLE);
    }

    /// Red when: a log read that a finished leadership started closes the warning.
    @Test
    void clear_whileTheLogIsRead_theFinishedLeadershipClosesNothing() {
        leader().inForce(broken(1L), true, sink);
        logBecomes(UNREADABLE);
        var next = leader();
        var answer = Promise.<Boolean> promise();

        eventLog.pending.set(Option.some(answer));
        next.inForce(readable(2L), true, sink);
        logIsRead();
        next.clear();
        answer.succeed(true);

        logStays(UNREADABLE);
    }

    /// Red when: the thread that reads the configuration, which can hold the topology manager's monitor, also reads the log or waits until
    /// the recovery is on disk.
    @Test
    void inForce_closingTheWarningBlocks_returnsToTheCaller() {
        leader().inForce(broken(1L), true, sink);
        logBecomes(UNREADABLE);
        var next = leader();
        var disk = new CountDownLatch(1);

        eventLog.disk.set(disk);

        try {
            var caller = Thread.ofVirtual().start(() -> next.inForce(readable(2L), true, sink));

            await().atMost(Duration.ofSeconds(5)).until(() -> eventLog.blockedClosings.get() == 1);
            await().atMost(Duration.ofSeconds(5)).until(() -> !caller.isAlive());
            assertThat(eventLog.readBy.get()).as("the thread that read the log").isNotSameAs(caller);
            assertThat(eventLog.codes).as("control: the closing still waits").containsExactly(UNREADABLE);
        } finally {
            disk.countDown();
        }

        logStays(UNREADABLE, UNREADABLE, READABLE);
    }

    @Test
    void inForce_nothingOpenInTheLog_raisesNothing() {
        leader().inForce(readable(1L), true, sink);
        logIsRead();

        logStays();
        assertThat(eventLog.reads.get()).as("one look at the log per leadership").isEqualTo(1);
    }

    @Test
    void inForce_follower_doesNotReadTheLog() {
        leader().inForce(broken(1L), true, sink);
        logBecomes(UNREADABLE);

        leader().inForce(readable(2L), false, sink);

        logStays(UNREADABLE);
        assertThat(eventLog.reads.get()).isZero();
    }

    private StoredConfigReader leader() {
        var reader = StoredConfigReader.storedConfigReader();

        reader.closeWarningsIn(eventLog);

        return reader;
    }

    /// The leader reads its configuration again on every pass; the next look at the log waits for the answer of the one before it.
    private void readUntil(StoredConfigReader reader, BooleanSupplier reached) {
        await().atMost(Duration.ofSeconds(5)).until(() -> {
            reader.inForce(readable(2L), true, sink);

            return reached.getAsBoolean();
        });
    }

    private void logIsRead() {
        await().atMost(Duration.ofSeconds(5)).until(() -> eventLog.reads.get() == 1);
    }

    private void logBecomes(String... expected) {
        await().atMost(Duration.ofSeconds(5)).until(() -> eventLog.codes.equals(List.of(expected)));
    }

    private void logStays(String... expected) {
        await().during(Duration.ofMillis(300)).atMost(Duration.ofSeconds(5)).until(() -> eventLog.codes.equals(List.of(expected)));
    }

    private static Option<ClusterConfigValue> broken(long version) {
        return value("[cluster", version);
    }

    private static Option<ClusterConfigValue> readable(long version) {
        return value("""
            config_version = "1.0.0"
            [cluster]
            name = "one"
            version = "1.0.0"
            [source.default]
            type = "forge"
            [source.default.core]
            count = 3
            """, version);
    }

    private static Option<ClusterConfigValue> value(String toml, long version) {
        return Option.some(new ClusterConfigValue(Option.some(toml), "test", "1.0.0", List.of(), 3, 3, "forge", version, 0L));
    }

    /// The event log as every leader sees it. As on a node that never raised the warning, closing raises the warning again first.
    private static final class SharedLog implements OperatorWarningLog {
        private final List<String> codes = new CopyOnWriteArrayList<>();
        private final AtomicInteger reads = new AtomicInteger();
        private final AtomicInteger refusedClosings = new AtomicInteger();
        private final AtomicReference<Option<Promise<Boolean>>> pending = new AtomicReference<>(Option.none());
        private final AtomicInteger blockedClosings = new AtomicInteger();
        private final AtomicReference<CountDownLatch> disk = new AtomicReference<>(new CountDownLatch(0));
        private final AtomicReference<Thread> readBy = new AtomicReference<>();
        private volatile boolean readable = true;
        private volatile boolean landing = true;

        void append(OperatorWarning warning) {
            codes.add(warning.code().code());
        }

        @Override
        public Promise<Boolean> openInLog(OperatorWarningCode condition, OperatorWarningCode closer, String subject) {
            readBy.set(Thread.currentThread());
            reads.incrementAndGet();
            assertThat(subject).isEqualTo("cluster-config");

            return readable
                   ? pending.get().or(() -> Promise.success(!codes.isEmpty() && codes.getLast().equals(condition.code())))
                   : Causes.cause("the log cannot be read").promise();
        }

        @Override
        public Promise<Boolean> raiseClosing(OperatorWarning warning, OperatorWarning closer) {
            awaitDisk();

            if (landing) {
                append(warning);
                append(closer);
            } else {
                refusedClosings.incrementAndGet();
            }

            return Promise.success(landing);
        }

        private void awaitDisk() {
            blockedClosings.incrementAndGet();

            try {
                disk.get().await();
            } catch (InterruptedException _) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
