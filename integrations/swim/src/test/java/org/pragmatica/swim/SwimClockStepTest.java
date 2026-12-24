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
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.lang.utils.OwnerLifetime;
import org.pragmatica.swim.SwimMember.MemberState;
import org.pragmatica.swim.SwimMessage.MembershipUpdate;
import org.pragmatica.swim.SwimMessage.Ping;
import org.pragmatica.swim.SwimSelfIsolationLatchAtomicityTest.SilentListener;
import org.pragmatica.swim.SwimSelfIsolationLatchAtomicityTest.SilentTransport;
import org.pragmatica.swim.SwimStopLifetimeTest.FakeScheduler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.pragmatica.swim.SwimConfig.swimConfig;

/// #4559: a duration inside SWIM does not change when the wall clock steps. [SteppedClock#stepWall] sets the wall clock while
/// no time passes; [SteppedClock#pass] lets time pass on both clocks. Every decision is taken by the protocol's real tick,
/// fired by hand from the fake scheduler [SwimProtocol#start] armed it on, so nothing here waits or races.
class SwimClockStepTest {
    private static final NodeId SELF_ID = new NodeId("node-self");
    private static final NodeId NODE_A = new NodeId("node-a");
    private static final NodeId NODE_B = new NodeId("node-b");
    private static final InetSocketAddress SELF_ADDR = new InetSocketAddress("127.0.0.1", 9200);
    private static final InetSocketAddress ADDR_A = new InetSocketAddress("127.0.0.1", 9201);
    private static final InetSocketAddress ADDR_B = new InetSocketAddress("127.0.0.1", 9202);
    private static final long SUSPECT_TIMEOUT_MS = 1_000;
    private static final long JOIN_GRACE_MS = 2_000;
    /// The residency window of [SwimProtocol]'s FAULTY sweep.
    private static final long RESIDENCY_MS = SUSPECT_TIMEOUT_MS * 3;
    private static final String ABSENT = "ABSENT";

    private final SteppedClock clock = new SteppedClock();
    private final FakeScheduler scheduler = new FakeScheduler();
    private final SwimProtocol protocol = startedProtocol();

    @Nested
    class Suspicion {
        @Test
        void suspectedPeer_staysSuspect_whenWallClockStepsForwardPastTheWindow() {
            var windowMs = suspectNodeA();

            clock.stepWall(windowMs);
            tick();
            assertThat(stateOfA()).as("no time passed: a wall step of one window must not expire the suspicion")
                                  .isEqualTo("SUSPECT");

            clock.pass(windowMs - 1);
            tick();
            assertThat(stateOfA()).as("one ms short of the window").isEqualTo("SUSPECT");

            clock.pass(1);
            tick();
            assertThat(stateOfA()).as("the window has really passed").isEqualTo("FAULTY");
        }

        @Test
        void suspectedPeer_turnsFaultyWhenTheWindowPassed_whenWallClockStepsBack() {
            var windowMs = suspectNodeA();

            clock.stepWall(-windowMs);
            clock.pass(windowMs);
            tick();
            assertThat(stateOfA()).as("the window has really passed: a step back must not hold a dead peer SUSPECT")
                                  .isEqualTo("FAULTY");
        }

        /// Control: without a step both clocks agree, so the harness itself expires a suspicion exactly at its window.
        @Test
        void suspectedPeer_turnsFaultyAtTheWindow_whenNoClockSteps() {
            var windowMs = suspectNodeA();

            clock.pass(windowMs - 1);
            tick();
            assertThat(stateOfA()).isEqualTo("SUSPECT");

            clock.pass(1);
            tick();
            assertThat(stateOfA()).isEqualTo("FAULTY");
        }
    }

    @Nested
    class JoinGrace {
        @Test
        void joiningPeer_staysWithinGrace_whenWallClockStepsForwardPastTheGrace() {
            introduceNodeA();

            clock.stepWall(JOIN_GRACE_MS);
            assertThat(protocol.withinJoinGrace(NODE_A)).as("no time passed: a wall step must not end the join grace")
                                                        .isTrue();
        }

        @Test
        void joiningPeer_leavesGraceWhenItPassed_whenWallClockStepsBack() {
            introduceNodeA();

            clock.stepWall(-JOIN_GRACE_MS);
            clock.pass(JOIN_GRACE_MS);
            assertThat(protocol.withinJoinGrace(NODE_A)).as("the grace has really passed: a step back must not extend it")
                                                        .isFalse();
        }

        /// Control: without a step the grace ends exactly at its length.
        @Test
        void joiningPeer_leavesGraceAtItsEnd_whenNoClockSteps() {
            introduceNodeA();

            clock.pass(JOIN_GRACE_MS - 1);
            assertThat(protocol.withinJoinGrace(NODE_A)).isTrue();

            clock.pass(1);
            assertThat(protocol.withinJoinGrace(NODE_A)).isFalse();
        }
    }

    @Nested
    class FaultyResidency {
        @Test
        void faultyMember_staysResident_whenWallClockStepsForwardPastTheResidency() {
            expireNodeA();

            clock.stepWall(RESIDENCY_MS + 1);
            tick();
            assertThat(stateOfA()).as("no time passed: a wall step must not sweep a FAULTY member that can still refute")
                                  .isEqualTo("FAULTY");
        }

        @Test
        void faultyMember_isSweptWhenTheResidencyPassed_whenWallClockStepsBack() {
            expireNodeA();

            clock.stepWall(-RESIDENCY_MS);
            clock.pass(RESIDENCY_MS + 1);
            tick();
            assertThat(stateOfA()).as("the residency has really passed: a step back must not keep the member")
                                  .isEqualTo(ABSENT);
        }

        /// Control: without a step the member is swept as soon as its residency is exceeded.
        @Test
        void faultyMember_isSweptAfterTheResidency_whenNoClockSteps() {
            expireNodeA();

            clock.pass(RESIDENCY_MS);
            tick();
            assertThat(stateOfA()).isEqualTo("FAULTY");

            clock.pass(1);
            tick();
            assertThat(stateOfA()).isEqualTo(ABSENT);
        }
    }

    private SwimProtocol startedProtocol() {
        var config = swimConfig(timeSpan(200).millis(),
                                timeSpan(100).millis(),
                                3,
                                timeSpan(SUSPECT_TIMEOUT_MS).millis(),
                                8,
                                timeSpan(200).millis()).withJoinGrace(timeSpan(JOIN_GRACE_MS).millis());

        return SwimTestProtocols.swimProtocolOnClock(config,
                                                     new SilentTransport(),
                                                     new SilentListener(),
                                                     SELF_ID,
                                                     SELF_ADDR,
                                                     () -> OwnerLifetime.ownerLifetime(scheduler),
                                                     clock)
                                .flatMap(SwimProtocol::start)
                                .unwrap();
    }

    private void tick() {
        scheduler.periodic().wrapper().run();
    }

    /// B accuses A by gossip. Returns the window A's suspicion expires on.
    private long suspectNodeA() {
        protocol.putMemberForTest(NODE_A, ADDR_A, MemberState.ALIVE);
        protocol.putMemberForTest(NODE_B, ADDR_B, MemberState.ALIVE);
        gossipAboutA(MemberState.SUSPECT);
        assertThat(stateOfA()).as("control: A is SUSPECT").isEqualTo("SUSPECT");

        return protocol.effectiveSuspicionWindowForTest(NODE_A).unwrap();
    }

    private void expireNodeA() {
        clock.pass(suspectNodeA());
        tick();
        assertThat(stateOfA()).as("control: A is FAULTY and resident").isEqualTo("FAULTY");
    }

    private void introduceNodeA() {
        protocol.putMemberForTest(NODE_B, ADDR_B, MemberState.ALIVE);
        gossipAboutA(MemberState.ALIVE);
        assertThat(protocol.withinJoinGrace(NODE_A)).as("control: A was first seen just now").isTrue();
    }

    private void gossipAboutA(MemberState state) {
        protocol.onMessage(ADDR_B, new Ping(NODE_B, 1L, List.of(MembershipUpdate.membershipUpdate(NODE_A, state, 0, ADDR_A))));
    }

    private String stateOfA() {
        var member = protocol.members().get(NODE_A);

        return member == null
               ? ABSENT
               : member.state().name();
    }

    /// Two clocks with unrelated origins; the monotonic one starts negative, as `System.nanoTime` may.
    private static final class SteppedClock implements SwimClock {
        private final AtomicLong monotonic = new AtomicLong(-5_000_000L);
        private final AtomicLong wall = new AtomicLong(1_800_000_000_000L);

        @Override
        public long monotonicMillis() {
            return monotonic.get();
        }

        @Override
        public long wallMillis() {
            return wall.get();
        }

        void pass(long millis) {
            monotonic.addAndGet(millis);
            wall.addAndGet(millis);
        }

        void stepWall(long millis) {
            wall.addAndGet(millis);
        }
    }
}
