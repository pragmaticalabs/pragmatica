// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// See LICENSE in the repository root for full terms.
package org.pragmatica.swim;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;
import org.pragmatica.lang.utils.TimeSource;
import org.pragmatica.utility.warning.OperatorWarning;
import org.pragmatica.utility.warning.OperatorWarningCode;
import org.pragmatica.utility.warning.OperatorWarningSink;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.testing.PollUntil.pollUntil;
import static org.pragmatica.utility.warning.OperatorWarning.operatorWarning;

/// #1200 — the seed-side operator event for a peer that gossips under a key this node does not hold, and its recovery.
class GossipDecryptObserverTest {
    private static final InetSocketAddress STRANDED = new InetSocketAddress("10.0.0.7", 7000);
    private static final InetSocketAddress STRANDED_OTHER_PORT = new InetSocketAddress("10.0.0.7", 7999);
    private static final InetSocketAddress OTHER = new InetSocketAddress("10.0.0.8", 7000);
    private static final String BARRIER_SUBJECT = "hand-off-barrier";

    private final List<OperatorWarning> published = new CopyOnWriteArrayList<>();
    private final OperatorWarningSink sink = OperatorWarningSink.handingOffTo(published::add);
    private final GossipDecryptObserver observer = GossipDecryptObserver.reporting(() -> sink);

    @Test
    void unknownKey_raisesTheWarningOncePerSender_naming_theSenderNotTheKey() throws Exception {
        for (var i = 0; i < 20; i++) {
            observer.unknownKey(STRANDED, 20260914);
        }

        awaitPublished(1);

        assertThat(published).singleElement().satisfies(warning -> {
            assertThat(warning.code()).isEqualTo(OperatorWarningCode.GOSSIP_KEY_UNKNOWN_FROM_PEER);
            assertThat(warning.subject()).isEqualTo("10.0.0.7:7000");
            assertThat(warning.code().code()).as("wire string, as operators match on it").isEqualTo("gossip-key-unknown-from-peer");
            assertThat(warning.code().level()).isEqualTo(org.pragmatica.utility.warning.WarningLevel.WARNING);
            assertThat(warning.message()).contains("10.0.0.7:7000")
                                         .contains("20260914")
                                         .contains("gossip-key-peer-decrypted")
                                         .contains("peer list")
                                         .doesNotContain("AETHER_GOSSIP_KEY")
                                         .doesNotContain("cannot join")
                                         .doesNotContain("leader provision");
        });
    }

    @Test
    void unknownKey_threeSenders_threeWarnings_twoNodesOnOneHostAreTwoSenders() throws Exception {
        observer.unknownKey(STRANDED, 1);
        observer.unknownKey(STRANDED_OTHER_PORT, 1);
        observer.unknownKey(OTHER, 1);

        awaitPublished(3);

        assertThat(published).extracting(OperatorWarning::subject).containsExactlyInAnyOrder("10.0.0.7:7000", "10.0.0.7:7999", "10.0.0.8:7000");
    }

    /// Two nodes on one host (a dev machine, Ember): a decryptable datagram from one must not close the warning raised for the other.
    @Test
    void decrypted_fromAnotherPortOfTheSameHost_doesNotCloseTheOtherNodesWarning() throws Exception {
        observer.unknownKey(STRANDED, 1);
        observer.decrypted(STRANDED_OTHER_PORT);
        observer.decrypted(STRANDED);

        awaitPublished(2);
        awaitHandedOff();

        assertThat(published).extracting(OperatorWarning::subject).containsExactly("10.0.0.7:7000", "10.0.0.7:7000");
        assertThat(published).extracting(OperatorWarning::code)
                             .containsExactly(OperatorWarningCode.GOSSIP_KEY_UNKNOWN_FROM_PEER, OperatorWarningCode.GOSSIP_KEY_PEER_DECRYPTED);
    }

    @Test
    void decrypted_afterAWarning_raisesTheRecoveryOnce_forTheSameSubject() throws Exception {
        observer.unknownKey(STRANDED, 1);
        observer.decrypted(STRANDED);
        observer.decrypted(STRANDED);

        awaitPublished(2);

        assertThat(published).extracting(OperatorWarning::code)
                             .containsExactly(OperatorWarningCode.GOSSIP_KEY_UNKNOWN_FROM_PEER, OperatorWarningCode.GOSSIP_KEY_PEER_DECRYPTED);
        assertThat(published).extracting(OperatorWarning::subject).containsOnly("10.0.0.7:7000");
        assertThat(published.getLast().code().code()).isEqualTo("gossip-key-peer-decrypted");
        assertThat(published.getLast().code().level()).isEqualTo(org.pragmatica.utility.warning.WarningLevel.INFO);
        assertThat(OperatorWarningCode.GOSSIP_KEY_PEER_DECRYPTED.recoveryOf().or(OperatorWarningCode.JSON_CONFIG_APPLIED))
            .as("the recovery is declared as the pair of the warning, which is what lets the event layer close it")
            .isEqualTo(OperatorWarningCode.GOSSIP_KEY_UNKNOWN_FROM_PEER);
    }

    /// A healthy peer's every datagram reports `decrypted`; it must publish nothing unless that sender was warned about.
    @Test
    void decrypted_withoutAWarning_publishesNothing() throws Exception {
        for (var i = 0; i < 20; i++) {
            observer.decrypted(OTHER);
        }
        // control: the sink works (a warning raised afterwards is published), so an empty list above is a real absence
        observer.unknownKey(STRANDED, 1);
        awaitPublished(1);

        assertThat(published).singleElement().extracting(OperatorWarning::code).isEqualTo(OperatorWarningCode.GOSSIP_KEY_UNKNOWN_FROM_PEER);
    }

    /// A sender is warned about again after it recovered and diverged again.
    @Test
    void unknownKey_afterRecovery_raisesAgain() throws Exception {
        observer.unknownKey(STRANDED, 1);
        observer.decrypted(STRANDED);
        observer.unknownKey(STRANDED, 2);

        awaitPublished(3);

        assertThat(published).extracting(OperatorWarning::code)
                             .containsExactly(OperatorWarningCode.GOSSIP_KEY_UNKNOWN_FROM_PEER,
                                              OperatorWarningCode.GOSSIP_KEY_PEER_DECRYPTED,
                                              OperatorWarningCode.GOSSIP_KEY_UNKNOWN_FROM_PEER);
    }

    /// An unknown key id needs no key and a UDP source address is spoofable, so 10,000 distinct senders cost the cluster no more than the window
    /// budget of events, however many arrive, plus ONE summary naming how many were suppressed; and the observer's memory stays within its caps.
    @Test
    void unknownKey_tenThousandSpoofedSenders_raiseOnlyTheWindowBudget_thenOneSummary() throws Exception {
        var clock = new AtomicLong(1_000_000L);
        var flooded = GossipDecryptObserver.reporting(() -> sink, onMillis(clock));

        for (var i = 0; i < 10_000; i++) {
            flooded.unknownKey(spoofed(i), 1);
        }

        awaitPublished(GossipDecryptObserver.Reporting.MAX_NEW_SENDERS_PER_WINDOW);
        awaitHandedOff();

        assertThat(published).as("the window budget, not 10,000")
                             .hasSize(GossipDecryptObserver.Reporting.MAX_NEW_SENDERS_PER_WINDOW)
                             .extracting(OperatorWarning::code)
                             .containsOnly(OperatorWarningCode.GOSSIP_KEY_UNKNOWN_FROM_PEER);
        assertThat(((GossipDecryptObserver.Reporting) flooded).reportedCount()).as("remembered senders stay within the cap")
                                                                                .isLessThanOrEqualTo(GossipDecryptObserver.Reporting.MAX_REPORTED);

        clock.addAndGet(GossipDecryptObserver.Reporting.WINDOW_MILLIS + 1);
        flooded.unknownKey(spoofed(20_000), 1);
        awaitPublished(GossipDecryptObserver.Reporting.MAX_NEW_SENDERS_PER_WINDOW + 2);

        var summaries = published.stream()
                                 .filter(warning -> warning.code() == OperatorWarningCode.GOSSIP_KEY_UNKNOWN_SENDERS_SUPPRESSED)
                                 .toList();

        assertThat(summaries).as("exactly one aggregate event").hasSize(1);
        assertThat(summaries.getFirst().subject()).isEqualTo(GossipDecryptObserver.Reporting.SUPPRESSED_SUBJECT);
        assertThat(summaries.getFirst().code().code()).isEqualTo("gossip-key-unknown-senders-suppressed");
        assertThat(summaries.getFirst().code().level()).isEqualTo(org.pragmatica.utility.warning.WarningLevel.INFO);
        assertThat(summaries.getFirst().message()).as("a lower bound, since the tracking set is capped").startsWith("At least " + GossipDecryptObserver.Reporting.MAX_SUPPRESSED_TRACKED);
        assertThat(published).as("the sender that opened the new window is reported in it")
                             .extracting(OperatorWarning::subject)
                             .contains(subjectOf(spoofed(20_000)));
    }

    @Test
    void unknownKey_aWindowWithinBudget_raisesNoSummary() throws Exception {
        var clock = new AtomicLong(1_000_000L);
        var quiet = GossipDecryptObserver.reporting(() -> sink, onMillis(clock));

        for (var i = 0; i < 5; i++) {
            quiet.unknownKey(spoofed(i), 1);
        }

        clock.addAndGet(GossipDecryptObserver.Reporting.WINDOW_MILLIS + 1);
        quiet.unknownKey(spoofed(100), 1);
        awaitPublished(6);
        awaitHandedOff();

        assertThat(published).hasSize(6).extracting(OperatorWarning::code).containsOnly(OperatorWarningCode.GOSSIP_KEY_UNKNOWN_FROM_PEER);
    }

    /// The reported-sender set evicts its eldest beyond [Reporting#MAX_REPORTED]; an evicted sender that keeps sending is reported again.
    @Test
    void unknownKey_moreSendersThanTheSetHolds_evictsTheEldest_whichIsThenReportedAgain() throws Exception {
        var clock = new AtomicLong(1_000_000L);
        var bounded = GossipDecryptObserver.reporting(() -> sink, onMillis(clock));
        var windows = GossipDecryptObserver.Reporting.MAX_REPORTED / GossipDecryptObserver.Reporting.MAX_NEW_SENDERS_PER_WINDOW + 4;
        var next = 0;

        for (var window = 0; window < windows; window++) {
            for (var i = 0; i < GossipDecryptObserver.Reporting.MAX_NEW_SENDERS_PER_WINDOW; i++) {
                bounded.unknownKey(spoofed(next++), 1);
            }

            clock.addAndGet(GossipDecryptObserver.Reporting.WINDOW_MILLIS + 1);
        }

        assertThat(((GossipDecryptObserver.Reporting) bounded).reportedCount()).as("the set holds exactly its cap").isEqualTo(GossipDecryptObserver.Reporting.MAX_REPORTED);

        var before = windows * GossipDecryptObserver.Reporting.MAX_NEW_SENDERS_PER_WINDOW;

        awaitAllAccountedFor(before);
        var raised = published.size();

        bounded.unknownKey(spoofed(0), 1);
        awaitPublished(raised + 1);

        assertThat(published.getLast().subject()).as("the evicted eldest sender is reported again").isEqualTo(subjectOf(spoofed(0)));
    }

    /// The documented numbers, pinned as numbers: the tests above use the constants, so a changed constant would move test and code together.
    @Test
    void theBoundsAreTheDocumentedNumbers() {
        assertThat(GossipDecryptObserver.Reporting.MAX_NEW_SENDERS_PER_WINDOW).isEqualTo(16);
        assertThat(GossipDecryptObserver.Reporting.WINDOW_MILLIS).isEqualTo(60_000L);
        assertThat(GossipDecryptObserver.Reporting.MAX_SUPPRESSED_TRACKED).isEqualTo(1024);
        assertThat(GossipDecryptObserver.Reporting.MAX_REPORTED).isEqualTo(256);
    }

    /// The window is [start, start + 60 s): 59.999 s in it is still the same window (the 17th new sender is suppressed), exactly 60 s opens the next.
    @Test
    void window_rollsExactlyAtSixtySeconds() throws Exception {
        var clock = new AtomicLong(1_000_000L);
        var windowed = GossipDecryptObserver.reporting(() -> sink, onMillis(clock));

        for (var i = 0; i < GossipDecryptObserver.Reporting.MAX_NEW_SENDERS_PER_WINDOW; i++) {
            windowed.unknownKey(spoofed(i), 1);
        }

        clock.addAndGet(59_999L);
        windowed.unknownKey(spoofed(100), 1);
        awaitPublished(16);
        awaitHandedOff();

        assertThat(published).as("the 17th sender, 59.999 s in, is suppressed").hasSize(16);

        clock.addAndGet(1L);
        windowed.unknownKey(spoofed(101), 1);
        awaitPublished(18);

        assertThat(published).as("at exactly 60 s: the summary of the one suppressed sender, then the new window's first sender")
                             .extracting(warning -> warning.code().code())
                             .endsWith("gossip-key-unknown-senders-suppressed", "gossip-key-unknown-from-peer");
        assertThat(published.get(16).message()).startsWith("1 more sender address(es)");
    }

    /// A later window's summary counts only that window's suppressed senders, not the ones an earlier summary already reported.
    @Test
    void summary_countsOnlyItsOwnWindowsSuppressedSenders() throws Exception {
        var clock = new AtomicLong(1_000_000L);
        var windowed = GossipDecryptObserver.reporting(() -> sink, onMillis(clock));
        var next = 0;

        for (var window = 0; window < 3; window++) {
            for (var i = 0; i < 20; i++) {
                windowed.unknownKey(spoofed(next++), 1);
            }

            clock.addAndGet(GossipDecryptObserver.Reporting.WINDOW_MILLIS);
        }

        windowed.decrypted(OTHER);
        awaitHandedOff();

        var summaries = published.stream().filter(warning -> warning.code() == OperatorWarningCode.GOSSIP_KEY_UNKNOWN_SENDERS_SUPPRESSED).toList();

        assertThat(summaries).hasSize(3).allSatisfy(summary -> assertThat(summary.message()).startsWith("4 more sender address(es)"));
    }

    /// A node that sees only healthy gossip after a flood still gets the summary: a decryptable datagram closes the window too, no timer needed.
    @Test
    void decrypted_closesTheWindow_soTheSummaryNeedsNoFurtherUnknownKeyDatagram() throws Exception {
        var clock = new AtomicLong(1_000_000L);
        var windowed = GossipDecryptObserver.reporting(() -> sink, onMillis(clock));

        for (var i = 0; i < 20; i++) {
            windowed.unknownKey(spoofed(i), 1);
        }

        awaitPublished(16);
        clock.addAndGet(GossipDecryptObserver.Reporting.WINDOW_MILLIS + 1);
        // a sender that was never reported, so this datagram can only roll the window (OTHER is the address of spoofed(8))
        windowed.decrypted(new InetSocketAddress("10.9.9.9", 7000));
        awaitPublished(17);

        assertThat(published).hasSize(17);
        assertThat(published.getLast().code()).isEqualTo(OperatorWarningCode.GOSSIP_KEY_UNKNOWN_SENDERS_SUPPRESSED);
    }

    private static String subjectOf(InetSocketAddress address) {
        return address.getAddress().getHostAddress() + ":" + address.getPort();
    }

    private static InetSocketAddress spoofed(int i) {
        try {
            return new InetSocketAddress(java.net.InetAddress.getByAddress(new byte[]{10, (byte) (i >> 16), (byte) (i >> 8), (byte) i}), 7000);
        } catch (java.net.UnknownHostException e) {
            throw new IllegalStateException(e);
        }
    }

    private void awaitPublished(int expected) {
        pollUntil(published::size, size -> size >= expected, Duration.ofSeconds(10)).assertMet("published " + expected + " warnings");
    }

    /// Everything raised before this call has crossed the hand-off: a barrier warning follows it through the same one-thread FIFO queue, so once
    /// the barrier is published nothing earlier is still in flight. The barrier is removed again, so the caller asserts on its own warnings only.
    private void awaitHandedOff() {
        sink.accept(operatorWarning(OperatorWarningCode.JSON_CONFIG_APPLIED, BARRIER_SUBJECT, "barrier"));
        pollUntil(() -> published.stream().anyMatch(GossipDecryptObserverTest::isBarrier), found -> found, Duration.ofSeconds(10)).assertMet("hand-off barrier published");
        published.removeIf(GossipDecryptObserverTest::isBarrier);
    }

    /// For a burst larger than the hand-off queue: each of `raised` warnings is either published or counted as dropped, so the queue is empty
    /// once the two add up (a barrier could itself be dropped while the queue is full).
    private void awaitAllAccountedFor(int raised) {
        var handOff = (OperatorWarningSink.HandOff) sink;

        pollUntil(() -> published.size() + handOff.dropped(), accounted -> accounted >= raised, Duration.ofSeconds(10)).assertMet(raised + " warnings published or dropped");
    }

    private static TimeSource onMillis(AtomicLong clock) {
        return () -> TimeUnit.MILLISECONDS.toNanos(clock.get());
    }

    private static boolean isBarrier(OperatorWarning warning) {
        return BARRIER_SUBJECT.equals(warning.subject());
    }
}
