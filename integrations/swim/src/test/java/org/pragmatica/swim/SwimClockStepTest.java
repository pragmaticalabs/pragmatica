/*
 *  Copyright (c) 2020-2026 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */
package org.pragmatica.swim;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.NodeInfo;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.utils.OwnerLifetime;
import org.pragmatica.lang.utils.TimeSource;
import org.pragmatica.net.tcp.NodeAddress;
import org.pragmatica.swim.SwimMember.MemberState;
import org.pragmatica.swim.SwimMessage.Ack;
import org.pragmatica.swim.SwimMessage.Announce;
import org.pragmatica.swim.SwimMessage.AppGossip;
import org.pragmatica.swim.SwimMessage.MembershipUpdate;
import org.pragmatica.swim.SwimMessage.Ping;
import org.pragmatica.swim.SwimMessage.PingReq;
import org.pragmatica.swim.SwimProtocolTest.RecordingTransport;
import org.pragmatica.swim.SwimSelfIsolationLatchAtomicityTest.SilentListener;
import org.pragmatica.swim.SwimSelfIsolationLatchAtomicityTest.SilentTransport;
import org.pragmatica.swim.SwimStopLifetimeTest.FakeScheduler;
import org.pragmatica.utility.warning.OperatorWarning;
import org.pragmatica.utility.warning.OperatorWarningSink;

import org.junit.jupiter.api.Test;

import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.pragmatica.swim.SwimConfig.swimConfig;
import static org.pragmatica.testing.PollUntil.pollUntil;
import static org.assertj.core.api.Assertions.assertThat;


/// #4559: a duration inside SWIM does not change when the wall clock steps. A test cannot set the machine's wall clock, so
/// each direction is the same disagreement between the two clocks, made with the injected [ManualTime]:
/// - forward step: the wall clock runs past the window while the time source stands still, so no time has passed;
/// - step back: the time source runs past the window while the wall clock has hardly moved, as after a step that cancels it.
///
/// Suspicion and residency are decided by the protocol's real tick, fired by hand from the fake scheduler
/// [SwimProtocol#start] armed it on. The forward tests use short windows, the only real time spent; the step-back tests use
/// windows of minutes, so the wall clock cannot reach them during a test.
class SwimClockStepTest {
    private static final NodeId SELF_ID = new NodeId("node-self");
    private static final NodeId NODE_A = new NodeId("node-a");
    private static final NodeId NODE_B = new NodeId("node-b");
    private static final InetSocketAddress SELF_ADDR = new InetSocketAddress("127.0.0.1", 9200);
    private static final InetSocketAddress ADDR_A = new InetSocketAddress("127.0.0.1", 9201);
    private static final InetSocketAddress ADDR_B = new InetSocketAddress("127.0.0.1", 9202);
    private static final long SHORT_MS = 100;
    private static final long LONG_MS = 600_000;
    private static final int CHANNEL = 7;
    private static final String ABSENT = "ABSENT";
    private static final InetSocketAddress OTHER_HOST = new InetSocketAddress("127.0.0.2", 9201);
    private static final InetSocketAddress THIRD_HOST = new InetSocketAddress("127.0.0.3", 9201);
    private static final long CONFLICT_REPORT_WINDOW_MS = Duration.ofMinutes(1).toMillis();
    /// Three probe timeouts of the config [#startedProtocol] builds.
    private static final long RELAY_TIMEOUT_MS = 300;

    private final ManualTime time = new ManualTime();
    private final FakeScheduler scheduler = new FakeScheduler();

    @Test
    void suspectedPeer_staysSuspect_whenWallClockStepsForwardPastTheWindow() {
        var protocol = startedProtocol(SHORT_MS);
        var windowMs = suspectNodeA(protocol);

        wallClockRuns(windowMs + 1);
        tick();
        assertThat(stateOfA(protocol)).as("no time passed: the wall clock alone must not expire the suspicion")
                  .isEqualTo("SUSPECT");
    }

    @Test
    void suspectedPeer_turnsFaultyWhenTheWindowPassed_whenWallClockStepsBack() {
        var protocol = startedProtocol(LONG_MS);
        var windowMs = suspectNodeA(protocol);

        time.pass(windowMs - 1);
        tick();
        assertThat(stateOfA(protocol)).as("one ms short of the window").isEqualTo("SUSPECT");
        time.pass(1);
        tick();
        assertThat(stateOfA(protocol)).as("the window has really passed: a step back must not hold a dead peer SUSPECT")
                  .isEqualTo("FAULTY");
    }

    @Test
    void joiningPeer_staysWithinGrace_whenWallClockStepsForwardPastTheGrace() {
        var protocol = startedProtocol(SHORT_MS);

        introduceNodeA(protocol);
        wallClockRuns(SHORT_MS + 1);
        assertThat(protocol.withinJoinGrace(NODE_A)).as("no time passed: the wall clock alone must not end the join grace")
                  .isTrue();
    }

    @Test
    void joiningPeer_leavesGraceWhenItPassed_whenWallClockStepsBack() {
        var protocol = startedProtocol(LONG_MS);

        introduceNodeA(protocol);
        time.pass(LONG_MS - 1);
        assertThat(protocol.withinJoinGrace(NODE_A)).as("one ms short of the grace").isTrue();
        time.pass(1);
        assertThat(protocol.withinJoinGrace(NODE_A)).as("the grace has really passed: a step back must not extend it")
                  .isFalse();
    }

    @Test
    void faultyMember_staysResident_whenWallClockStepsForwardPastTheResidency() {
        var protocol = startedProtocol(SHORT_MS);

        condemnNodeA(protocol);
        wallClockRuns(residencyMs(SHORT_MS) + 1);
        tick();
        assertThat(stateOfA(protocol)).as("no time passed: the wall clock alone must not sweep a FAULTY member")
                  .isEqualTo("FAULTY");
    }

    @Test
    void faultyMember_isSweptWhenTheResidencyPassed_whenWallClockStepsBack() {
        var protocol = startedProtocol(LONG_MS);

        condemnNodeA(protocol);
        time.pass(residencyMs(LONG_MS));
        tick();
        assertThat(stateOfA(protocol)).as("at the residency, not past it").isEqualTo("FAULTY");
        time.pass(1);
        tick();
        assertThat(stateOfA(protocol)).as("the residency has really passed: a step back must not keep the member")
                  .isEqualTo(ABSENT);
    }

    /// The time source starts negative: a last-bump stamp of `0` would lie in the future, and no bump would come.
    @Test
    void atRiskSelf_bumpsItsIncarnationOnceTheWindowPassed_whenTimeStartsNegative() {
        var protocol = startedProtocol(LONG_MS);

        protocol.announceJoin(NodeInfo.nodeInfo(SELF_ID, new NodeAddress("127.0.0.1", 9200), Map.of()),
                              "",
                              1L,
                              List.of());
        time.pass(LONG_MS / SwimConfig.AT_RISK_WINDOW_DIVISOR - 1);
        tick();
        assertThat(protocol.selfIncarnation()).as("one ms short of the at-risk window").isEqualTo(1L);
        time.pass(1);
        tick();
        assertThat(protocol.selfIncarnation()).as("the at-risk window has passed").isEqualTo(2L);
        tick();
        assertThat(protocol.selfIncarnation()).as("at most one bump per window").isEqualTo(2L);
    }

    /// The time source starts negative: a window start of `0` would lie in the future, and the window would never roll.
    @Test
    void appGossip_isAcceptedAgainWhenTheRateWindowPassed_whenTimeStartsNegative() {
        var protocol = startedProtocol(LONG_MS);

        protocol.putMemberForTest(NODE_B, ADDR_B, MemberState.ALIVE);
        protocol.registerGossipChannel(CHANNEL, new SilentChannel());
        time.pass(700);
        appGossip(protocol, 9);
        assertThat(protocol.appGossipStats().received()).as("8 of 9 in one window").isEqualTo(8);
        time.pass(999);
        appGossip(protocol, 1);
        assertThat(protocol.appGossipStats().received()).as("one ms short of the window its first datagram opened")
                  .isEqualTo(8);
        time.pass(1);
        appGossip(protocol, 1);
        assertThat(protocol.appGossipStats().received()).as("the window has passed").isEqualTo(9);
    }

    /// The expiry pass a test asks for is that far from the protocol's own now, not a time of another clock.
    @Test
    void expiryPassAskedForByATest_isMeasuredFromTheProtocolsNow() {
        var protocol = startedProtocol(LONG_MS);
        var windowMs = suspectNodeA(protocol);

        protocol.expireSuspectMembersForTest(windowMs - 1);
        assertThat(stateOfA(protocol)).as("one ms short of the window").isEqualTo("SUSPECT");
        protocol.expireSuspectMembersForTest(windowMs);
        assertThat(stateOfA(protocol)).as("at the window").isEqualTo("FAULTY");
    }

    /// The residency window of [SwimProtocol]'s FAULTY sweep.
    @Test
    void addressConflict_isReportedAgainOnlyWhenTheReportWindowPassed_onTheTimeSource() {
        var warnings = new CopyOnWriteArrayList<OperatorWarning>();
        var protocol = startedProtocol(LONG_MS);

        protocol.setOperatorWarningSink(OperatorWarningSink.handingOffTo(warnings::add));
        pinNodeA(protocol);
        gossipNodeAFrom(protocol, OTHER_HOST, 1);
        time.pass(CONFLICT_REPORT_WINDOW_MS - 1);
        gossipNodeAFrom(protocol, OTHER_HOST, 2);
        // The hand-off keeps the order, so a report from another host marks that the repeat above raised nothing.
        gossipNodeAFrom(protocol, THIRD_HOST, 3);
        assertThat(reportedHosts(warnings, 2)).as("one ms short of the window the repeat is not reported")
                  .containsExactly(OTHER_HOST.getHostString(),
                                   THIRD_HOST.getHostString());
        time.pass(1);
        gossipNodeAFrom(protocol, OTHER_HOST, 4);
        assertThat(reportedHosts(warnings, 3)).as("at the window the repeat is reported")
                  .containsExactly(OTHER_HOST.getHostString(),
                                   THIRD_HOST.getHostString(),
                                   OTHER_HOST.getHostString());
    }

    @Test
    void relayedProbe_isForgottenOnlyWhenItsAgePassedTheRelayTimeout_onTheTimeSource() {
        var transport = new RecordingTransport();
        var protocol = startedProtocol(LONG_MS, transport);

        protocol.putMemberForTest(NODE_A, ADDR_A, MemberState.ALIVE);
        protocol.putMemberForTest(NODE_B, ADDR_B, MemberState.ALIVE);
        var kept = relayToNodeA(protocol, transport, 71L);

        time.pass(RELAY_TIMEOUT_MS);
        tick();
        answerRelay(protocol, kept);
        assertThat(acksForwardedToB(transport)).as("at the relay timeout the relay is still held").containsExactly(71L);
        var expired = relayToNodeA(protocol, transport, 72L);

        time.pass(RELAY_TIMEOUT_MS + 1);
        tick();
        answerRelay(protocol, expired);
        assertThat(acksForwardedToB(transport)).as("one ms past it the relay is gone").containsExactly(71L);
    }

    private static long residencyMs(long suspectTimeoutMs) {
        return suspectTimeoutMs * 3;
    }

    /// `windowMs` is both the suspect timeout and the join grace.
    private SwimProtocol startedProtocol(long windowMs) {
        return startedProtocol(windowMs, new SilentTransport());
    }

    private SwimProtocol startedProtocol(long windowMs, SwimTransport transport) {
        var config = swimConfig(timeSpan(200).millis(),
                                timeSpan(100).millis(),
                                3,
                                timeSpan(windowMs).millis(),
                                8,
                                timeSpan(200).millis()).withJoinGrace(timeSpan(windowMs).millis());

        return SwimTestProtocols.swimProtocolOnTimeSource(config,
                                                          transport,
                                                          new SilentListener(),
                                                          SELF_ID,
                                                          SELF_ADDR,
                                                          () -> OwnerLifetime.ownerLifetime(scheduler),
                                                          time)
                                .flatMap(SwimProtocol::start)
                                .unwrap();
    }

    private void tick() {
        scheduler.periodic().wrapper().run();
    }

    /// Returns once the machine's wall clock has moved by at least `millis`; the injected time source does not move.
    private static void wallClockRuns(long millis) {
        var until = System.currentTimeMillis() + millis;

        pollUntil(System::currentTimeMillis, now -> now >= until, Duration.ofSeconds(30)).assertMet("the wall clock ran past the window");
    }

    /// B accuses A by gossip. Returns the window A's suspicion expires on.
    private static long suspectNodeA(SwimProtocol protocol) {
        gossipAboutResidentA(protocol, MemberState.SUSPECT);

        return protocol.effectiveSuspicionWindowForTest(NODE_A)
                       .unwrap();
    }

    private static void condemnNodeA(SwimProtocol protocol) {
        gossipAboutResidentA(protocol, MemberState.FAULTY);
    }

    private static void gossipAboutResidentA(SwimProtocol protocol, MemberState state) {
        protocol.putMemberForTest(NODE_A, ADDR_A, MemberState.ALIVE);
        protocol.putMemberForTest(NODE_B, ADDR_B, MemberState.ALIVE);
        gossipAboutA(protocol, state);
        assertThat(stateOfA(protocol)).as("control: the gossiped state was taken").isEqualTo(state.name());
    }

    private static void introduceNodeA(SwimProtocol protocol) {
        protocol.putMemberForTest(NODE_B, ADDR_B, MemberState.ALIVE);
        gossipAboutA(protocol, MemberState.ALIVE);
        assertThat(protocol.withinJoinGrace(NODE_A)).as("control: A was first seen just now").isTrue();
    }

    private static void gossipAboutA(SwimProtocol protocol, MemberState state) {
        protocol.onMessage(ADDR_B,
                           new Ping(NODE_B,
                                    1L,
                                    List.of(MembershipUpdate.membershipUpdate(NODE_A, state, 0, ADDR_A))));
    }

    private static void pinNodeA(SwimProtocol protocol) {
        var info = NodeInfo.nodeInfo(NODE_A, new NodeAddress("127.0.0.1", ADDR_A.getPort()), Map.of());

        protocol.announceFromPinnedSourceForTest(ADDR_A, Announce.announce(info, "", 1L, 4242L));
    }

    private static void gossipNodeAFrom(SwimProtocol protocol, InetSocketAddress claimed, int sequence) {
        protocol.onMessage(ADDR_B,
                           new Ping(NODE_B,
                                    sequence,
                                    List.of(MembershipUpdate.membershipUpdate(NODE_A,
                                                                              MemberState.ALIVE,
                                                                              1L + sequence,
                                                                              claimed))));
    }

    /// Waits for `count` warnings, then returns the refused host each one names, in the order raised.
    private static List<String> reportedHosts(List<OperatorWarning> warnings, int count) {
        pollUntil(warnings::size, size -> size >= count, Duration.ofSeconds(30)).assertMet("the warnings were handed off");

        return warnings.stream()
                       .map(warning -> refusedHost(warning.message()))
                       .toList();
    }

    private static String refusedHost(String message) {
        return Stream.of(OTHER_HOST.getHostString(),
                         THIRD_HOST.getHostString())
                     .filter(message::contains)
                     .findFirst()
                     .orElse(message);
    }

    /// B asks for an indirect probe of A. Returns the sequence of the relayed Ping sent to A.
    private static long relayToNodeA(SwimProtocol protocol, RecordingTransport transport, long requestSequence) {
        protocol.onMessage(ADDR_B, PingReq.pingReq(NODE_B, NODE_A, requestSequence));
        var sent = transport.sentMessages.getLast();

        assertThat(sent.target()).as("control: the probe was relayed to A").isEqualTo(ADDR_A);

        return ((Ping) sent.message()).sequence();
    }

    private static void answerRelay(SwimProtocol protocol, long relaySequence) {
        protocol.onMessage(ADDR_A,
                           Ack.ack(NODE_A, relaySequence, List.of()));
    }

    private static List<Long> acksForwardedToB(RecordingTransport transport) {
        return transport.sentMessages.stream()
                                     .filter(sent -> sent.target()
                                                         .equals(ADDR_B) && sent.message() instanceof Ack)
                                     .map(sent -> ((Ack) sent.message()).sequence())
                                     .toList();
    }

    private static void appGossip(SwimProtocol protocol, int count) {
        IntStream.range(0, count).forEach(_ -> protocol.onMessage(ADDR_B,
                                                                  AppGossip.appGossip(NODE_B, CHANNEL, new byte[]{1})));
    }

    private static String stateOfA(SwimProtocol protocol) {
        var member = protocol.members().get(NODE_A);

        return member == null
               ? ABSENT
               : member.state()
                       .name();
    }

    private static final class SilentChannel implements GossipChannel {
        @Override
        public Option<byte[]> outgoing(int budgetBytes) {
            return Option.none();
        }

        @Override
        public void incoming(NodeId from, byte[] payload) {}
    }

    /// Time that passes only when a test says so. It starts negative, as `System.nanoTime` may.
    static final class ManualTime implements TimeSource {
        private final AtomicLong nanos = new AtomicLong(-Duration.ofHours(1).toNanos());

        @Override
        public long nanoTime() {
            return nanos.get();
        }

        void pass(long millis) {
            nanos.addAndGet(Duration.ofMillis(millis).toNanos());
        }
    }
}
