// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether;

import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;

import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.node.AetherNode;
import org.pragmatica.aether.node.OwnRestoreWatchdog;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.testing.PollUntil;
import org.pragmatica.testlogging.LogCapture;

import static org.assertj.core.api.Assertions.assertThat;

/// #4115, ruling C-RHa-2 (a): what `Main` adds around [OwnRestoreWatchdog] for `restoredStateSaveFailure`: the exit
/// code, the bound it passes, the FATAL line, the flush before the halt, and the call that arms it before `start()` is
/// awaited. The halt is an injected `IntConsumer`, so the exit code is asserted without killing the surefire fork.
/// Deleted with the re-persist fence in RHc.
///
/// The arming call sits in `startNodeAndWait`, which needs a started [AetherNode]; it is pinned by reading the
/// source with comments stripped and whitespace removed (the approach of `NodeDepartureWiringTest`), so the pin says
/// the call is PRESENT and ordered before `node.start()`, not that it ran.
class MainOwnRestoreWatchdogTest {
    private static final String LOGGER_NAME = "org.pragmatica.aether.Main";
    private static final Cause SNAPSHOT_FAILED = Causes.cause("KVStore snapshot encode failed: Java heap space");

    private LogCapture capture;

    @BeforeEach
    void setUp() {
        capture = LogCapture.capture(LOGGER_NAME, Level.ERROR, false);
    }

    @AfterEach
    void tearDown() {
        capture.close();
    }

    @Test
    void exitCode_forAFailedRepersist_isSeventyFive() {
        assertThat(AetherNode.EXIT_CONSENSUS_STATE_PERSIST_FAILED).isEqualTo(75);
    }

    @Test
    void exit_haltsWithCodeSeventyFive_afterItsFatal_andTheFlush() {
        var events = new CopyOnWriteArrayList<String>();
        var watchdog = Main.ownRestoreWatchdog(Option::none,
                                               () -> events.add("flush after " + capture.messages().size() + " errors"),
                                               code -> events.add("halt " + code));

        watchdog.exit().accept(SNAPSHOT_FAILED);

        assertThat(capture.messages()).as("the FATAL line is written before the process disappears")
                                      .singleElement()
                                      .satisfies(message -> assertThat(message).startsWith("FATAL: this node restored consensus state but could not persist it")
                                                                               .contains(SNAPSHOT_FAILED.message())
                                                                               .contains("KVStore.makeSnapshot")
                                                                               .contains("code 75")
                                                                               .doesNotContain("disk")
                                                                               .doesNotContain("storage"));
        assertThat(events).as("halt performs no appender flush of its own: the flush runs after the FATAL and before the halt")
                          .containsExactly("flush after 1 errors", "halt 75");
    }

    @Test
    void exit_stillHalts_whenTheFlushThrows() {
        var halted = new CopyOnWriteArrayList<Integer>();
        var watchdog = Main.ownRestoreWatchdog(Option::none, MainOwnRestoreWatchdogTest::throwingFlush, halted::add);

        try {
            watchdog.exit().accept(SNAPSHOT_FAILED);
        } catch (IllegalStateException expected) {
            // the flush failure propagates; what matters is that the halt was not preempted by it
        }

        assertThat(halted).as("a wedged or failing appender must not keep a fenced node alive").containsExactly(75);
    }

    @Test
    void watchdog_isBoundedAtOneHundredTwentySeconds_andSamplesTheNodesAccessor() {
        var watchdog = Main.ownRestoreWatchdog(() -> Option.some(SNAPSHOT_FAILED), () -> {}, _ -> {});

        assertThat(watchdog.boundMillis()).isEqualTo(120_000L).isEqualTo(OwnRestoreWatchdog.BOUND.millis());
        assertThat(watchdog.failure().get()).isEqualTo(Option.some(SNAPSHOT_FAILED));
    }

    @Test
    void startNodeAndWait_armsTheWatchdog_beforeAwaitingStart() {
        // The pinned property is ORDER, not adjacency: C-D6-1.am4 (oss 834a7be21) put failStopOnRefusal between the
        // arming and start(); the watchdog still arms before start(), and so does the marker-refusal observer.
        var code = mainCode();
        var method = code.indexOf("voidstartNodeAndWait(");
        var start = code.indexOf("node.start()", method);
        var arm = code.indexOf("armOwnRestoreWatchdog(node);", method);
        var failStop = code.indexOf("failStopOnRefusal(node.dhtMarkerCheck()", method);

        assertThat(method).as("startNodeAndWait is found in Main.java").isNotNegative();
        assertThat(start).as("startNodeAndWait calls node.start()").isGreaterThan(method);
        assertThat(arm).as("the watchdog is armed in startNodeAndWait, before node.start()").isGreaterThan(method).isLessThan(start);
        assertThat(failStop).as("the marker-refusal observer is wired in startNodeAndWait, before node.start()").isGreaterThan(method).isLessThan(start);
    }

    @Test
    void armOwnRestoreWatchdog_samplesTheNodesAccessor_andHaltsTheRealJvm() {
        assertThat(mainCode()).contains("ownRestoreWatchdog(node::restoredStateSaveFailure,Main::flushLogs,Runtime.getRuntime()::halt).arm(OwnRestoreWatchdog.CHECK_INTERVAL);");
    }

    /// W9: the production clock converts nanoseconds to milliseconds. A wrong divisor moves the bound by orders of
    /// magnitude (a 1_000 divisor would reach the 120 s bound after 120 ms), and nothing else exercises it.
    @Test
    void nanosToMillis_divides_byOneMillion() {
        assertThat(Main.nanosToMillis(5_000_000_000L)).isEqualTo(5_000L);
        assertThat(Main.nanosToMillis(1_999_999L)).isEqualTo(1L);
    }

    @Test
    void productionClock_advancesOneMillisecondPerMillisecond() {
        var watchdog = Main.ownRestoreWatchdog(Option::none, () -> {}, _ -> {});
        var before = watchdog.nowMillis().getAsLong();

        var report = PollUntil.pollUntil(() -> watchdog.nowMillis().getAsLong() - before, ticked -> ticked >= 200L, Duration.ofSeconds(5))
                              .assertMet("the watchdog's clock reads 200 ms");

        assertThat(report.elapsed().toMillis()).as("the clock must not run ahead of real time (a divisor that is too small)")
                                               .isBetween(190L, 5_000L);
    }

    private static void throwingFlush() {
        throw new IllegalStateException("appender wedged");
    }

    /// `Main.java` with line comments removed and all whitespace stripped. An unreadable file fails loudly,
    /// because a pin that scans nothing always passes.
    private static String mainCode() {
        var file = sourceRoot().resolve("org/pragmatica/aether/Main.java");

        assertThat(file).exists();

        return readFile(file).lines()
                             .map(line -> line.replaceFirst("//.*$", ""))
                             .collect(Collectors.joining())
                             .replaceAll("\\s+", "");
    }

    private static String readFile(Path path) {
        try {
            return Files.readString(path);
        } catch (IOException e) {
            throw new AssertionError("Cannot read " + path, e);
        }
    }

    private static Path sourceRoot() {
        try {
            var testClasses = Path.of(MainOwnRestoreWatchdogTest.class.getProtectionDomain()
                                                                      .getCodeSource()
                                                                      .getLocation()
                                                                      .toURI());

            return testClasses.getParent()
                              .getParent()
                              .resolve("src/main/java");
        } catch (URISyntaxException e) {
            throw new AssertionError("Cannot locate module source root", e);
        }
    }
}
