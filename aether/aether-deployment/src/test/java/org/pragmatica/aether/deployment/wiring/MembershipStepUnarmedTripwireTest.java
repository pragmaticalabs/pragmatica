// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.wiring;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.deployment.cluster.fsm2.Admission;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterInput;
import org.pragmatica.aether.deployment.cluster.fsm2.Timing;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeRecordKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.RingStateKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRecordValue;
import org.pragmatica.aether.slice.kvstore.NodePhase;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.testlogging.SourceWalk;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.pragmatica.aether.deployment.wiring.MembershipSliceRebuildTest.active;
import static org.pragmatica.aether.deployment.wiring.MembershipSliceRebuildTest.admitted;
import static org.pragmatica.aether.deployment.wiring.MembershipSliceRebuildTest.GLOBAL_RING_STATE;
import static org.pragmatica.aether.deployment.wiring.MembershipSliceRebuildTest.commit;
import static org.pragmatica.aether.deployment.wiring.MembershipSliceRebuildTest.commitRing;
import static org.pragmatica.aether.deployment.wiring.MembershipSliceRebuildTest.fencedRingState;
import static org.pragmatica.aether.deployment.wiring.MembershipSliceRebuildTest.model;
import static org.pragmatica.aether.deployment.wiring.WiringFixtures.SELF;
import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;

/// Ruling C-L5A-1: every node-originated membership input (AdmitStatic, NodeReady, JoinTimeout) is handled by the slice but NOT armed in
/// production until lane L7 wires the node sender. Arming it before a sender exists departs live legacy-joined nodes: no `NodeReady` ever
/// arrives, so `join_timeout` departs every admitted record. The production assembly (`ClusterFsm.clusterFsm`, built as `Fsm2System`
/// builds it) must therefore submit no `NodeRecordKey` transaction, whatever the committed records say. Lane L5b2 extends it to the drain
/// (ruling C-L5B-1 am.1): no `RingStateKey` write and no `DRAINING` record, even with a committed fence the activation reads. Production
/// constructors of the nine drain `Input`s: 0 (they are built only in tests until L6b/L7). Lane L6b extends it to the node half of
/// the drain (ruling C-L5B-1 am.2): no production source constructs or names `NodeDrainRunner`, so no `NodeDrainGate`-driven push
/// runs in production; and no production source implements, binds or reads the GLOBAL-epoch port `AppliedGlobalEpoch` beyond the
/// drain types that declare it as a dependency (CTO 12-19: DHT W2a binds it and flips that check). The leader half (C-L6B-1):
/// no production source constructs `DrainCommandSender` or `DrainCommandMessage`, so no core `DrainCommand` is sent. Lane L9 extends it
/// to the quorum-serving path (ruling C-L9-1): no production source constructs `HeartbeatTick`, so the leader commits no
/// `QuorumHeartbeatKey` heartbeat, and none constructs `QuorumServingMonitor`, so no node reads one; and the monitor reaches no serving
/// halt, so `QuorumLossDetector` stays the only production halt authority until lane L7 flips this.
class MembershipStepUnarmedTripwireTest {
    private static final NodeId JOINER = NodeId.nodeId("member-7").unwrap();
    private static final AetherValue.ProcessIncarnation JOINER_PROCESS = new AetherValue.ProcessIncarnation(3L, 0x0BL);
    private static final int TICKS_PAST_JOIN_TIMEOUT = 10;

    /// ENABLED tripwire: asserts today's behaviour. When it fails, the step was armed: flip it in L7 with the NodeReady sender.
    @Test
    void productionAssembly_activationRebuildLegacyJoinAndDeparture_submitsNoNodeRecordTransaction() {
        try (var rig = new ClusterRig()) {
            commit(rig, SELF, none(), some(active(7L)));
            commit(rig, JOINER, none(), some(admitted(41L)));
            commitRing(rig, none(), fencedRingState());
            rig.activate();

            assertThat(model(rig).membership()
                                 .state()
                                 .leaderReady()).as("the slice is ready to act: only the missing arming keeps it inert")
                                                .isTrue();
            assertThat(model(rig).membership()
                                 .committedRing(GLOBAL_RING_STATE)).as("activation read the committed fence")
                                                                   .isEqualTo(some(fencedRingState()));

            rig.interpreter.deliver(new ClusterInput.NodeJoined(JOINER, Admission.admission(JOINER_PROCESS)));
            rig.settle();
            rig.interpreter.deliver(new ClusterInput.NodeRemoved(ClusterRig.CORE_2));
            rig.settle();
            rig.interpreter.deliver(new ClusterInput.Flush());
            rig.settle();
            pastAnyJoinTimeout(rig);

            assertThat(nodeRecordTransactions(rig)).as("flip in L7 with the NodeReady sender")
                                                   .isEmpty();
            assertThat(appliedMutations(rig).filter(mutation -> mutation.key() instanceof RingStateKey)
                                            .count()).as("no RingStateKey write, though activation read a committed fence: the drain is unarmed until L7")
                                                     .isZero();
            assertThat(appliedMutations(rig).flatMap(mutation -> mutation.replacement()
                                                                         .stream())
                                       .filter(NodeRecordValue.class::isInstance)
                                       .map(NodeRecordValue.class::cast)
                                       .filter(value -> value.phase() == NodePhase.DRAINING)
                                       .toList()).as("no DRAINING record: the drain is unarmed until L7")
                                                .isEmpty();
            assertThat(rig.drainCommands()).as("no DrainCommand projected (C-L6B-1): nothing is commanded without a DRAINING record, until L7")
                                           .isEmpty();
        }
    }

    /// The real assertion, for L7: a legacy-joined node's admitted record reaches ACTIVE through its `NodeReady`.
    @Disabled("L7: enable with the NodeReady sender (ruling C-L5A-1); the tripwire above flips in the same change")
    @Test
    void productionAssembly_legacyJoin_recordReachesActiveThroughNodeReady() {
        try (var rig = new ClusterRig()) {
            commit(rig, SELF, none(), some(active(7L)));
            commit(rig, JOINER, none(), some(admitted(41L)));
            rig.activate();
            rig.interpreter.deliver(new ClusterInput.NodeJoined(JOINER, Admission.admission(JOINER_PROCESS)));
            rig.settle();

            await().untilAsserted(() -> assertThat(rig.store.get(NodeRecordKey.nodeRecordKey(JOINER))
                                                            .map(NodeRecordValue.class::cast)
                                                            .map(NodeRecordValue::phase)).isEqualTo(some(NodePhase.ACTIVE)));
        }
    }

    /// The production sources that may name the node half of the drain: its own declaration. Every other production
    /// mention is a caller, and there is none until lane L7 arms the node-originated drain.
    private static final Set<String> NODE_HALF_DECLARATIONS = Set.of("NodeDrainRunner.java");

    /// The production sources that may name the GLOBAL-epoch port: the port and the drain types taking it as a dependency.
    /// A binding (an implementation, a lambda or method reference handed to them) lives in an assembly file, and there is none
    /// until DHT W2a binds `GlobalRingAuthority`'s applied view.
    private static final Set<String> GLOBAL_EPOCH_PORT_DECLARATIONS = Set.of("AppliedGlobalEpoch.java",
                                                                             "NodeDrainRunner.java",
                                                                             "DrainCommandSender.java");

    /// The production sources that may name the leader's DrainCommand transport: its own declaration. Every other production
    /// mention constructs it, and there is none until lane L7 arms the transport.
    private static final Set<String> SENDER_DECLARATIONS = Set.of("DrainCommandSender.java");

    /// The production sources that may name the DrainCommand message: its declaration, the sender that builds it, and the
    /// wire-tag table that pins it (3150). Every other production mention sends or routes it, and there is none until L7.
    private static final Set<String> MESSAGE_DECLARATIONS = Set.of("DrainCommandMessage.java",
                                                                   "DrainCommandSender.java",
                                                                   "SystemTags.java");

    /// The production sources that may name the leader's heartbeat input: its declaration. Every other mention would construct
    /// it (`HeartbeatTick.heartbeatTick()`, `new HeartbeatTick()`, or the factory by a static import); the slice and the lifecycle
    /// handle the input by its pattern and never name the factory.
    private static final Set<String> HEARTBEAT_TICK_DECLARATIONS = Set.of("Input.java");
    /// Lane L7h: the leader's `HEARTBEAT` timer arm, the one production producer of `HeartbeatTick`.
    private static final String HEARTBEAT_TICK_PRODUCER = "Lifecycle.java";

    /// The production sources that may name the node-side quorum monitor: its own declaration. Every other mention constructs it.
    private static final Set<String> QUORUM_MONITOR_DECLARATIONS = Set.of("QuorumServingMonitor.java");
    /// Lane L7h: the core's wiring, the one production constructor of the monitor.
    private static final String QUORUM_MONITOR_CONSTRUCTOR = "DeploymentWiring.java";
    /// Lane L7h: the production sources naming the monitor: its constructor and the heartbeat route it registers.
    private static final Set<String> QUORUM_MONITOR_READERS = Set.of("DeploymentWiring.java", "Fsm2Routes.java");

    /// The node-side quorum path: the monitor and the pure rule it drives.
    private static final List<String> QUORUM_PATH_SOURCES = List.of("QuorumServingMonitor.java", "QuorumServingRule.java");

    /// The serving halts of the production node: the quorum-loss drain assembly and what it drives and is driven by.
    private static final List<String> SERVING_HALT_SYMBOLS = List.of("DrainAssembly",
                                                                     "quorumLossDrain",
                                                                     "DrainProcedure",
                                                                     "DrainReason",
                                                                     "QuorumLossDetector",
                                                                     "QuorumLossIntent");

    /// Flipped in L7h (C-L9-1): the leader's `HEARTBEAT` timer (`Lifecycle.onTimer`) is the one production producer of
    /// `HeartbeatTick`. When it fails, a second producer appeared or the timer arm was removed.
    @Test
    void productionSources_produceHeartbeatTickOnlyFromTheLeaderTimer() {
        assertThat(productionFilesNaming("HeartbeatTick.heartbeatTick(", HEARTBEAT_TICK_DECLARATIONS)).as("armed in L7h: the leader heartbeat timer")
                  .containsExactly(HEARTBEAT_TICK_PRODUCER);
        assertThat(productionFilesNaming("new HeartbeatTick(", HEARTBEAT_TICK_DECLARATIONS)).as("only the factory constructs it")
                  .isEmpty();
        assertThat(productionFilesNaming("HeartbeatTick::", HEARTBEAT_TICK_DECLARATIONS)).as("only the factory constructs it")
                  .isEmpty();
        assertThat(productionFilesNaming("heartbeatTick(", HEARTBEAT_TICK_DECLARATIONS)).as("armed in L7h: the leader heartbeat timer")
                  .containsExactly(HEARTBEAT_TICK_PRODUCER);
    }

    /// Flipped in L7h (C-L9-1): the core's deployment wiring is the one production constructor of `QuorumServingMonitor`
    /// (over its one `NodeSideHolder`), and the KV routes that deliver the committed heartbeat are the only other production
    /// source naming it. When it fails, a second monitor (a second node side) or an unlisted reader appeared.
    @Test
    void productionSources_constructTheQuorumServingMonitorOnlyInTheWiring() {
        assertThat(productionFilesNaming("QuorumServingMonitor.quorumServingMonitor(", QUORUM_MONITOR_DECLARATIONS)).as("armed in L7h: one monitor per core")
                  .containsExactly(QUORUM_MONITOR_CONSTRUCTOR);
        assertThat(productionFilesNaming("QuorumServingMonitor", QUORUM_MONITOR_DECLARATIONS)).as("armed in L7h: the wiring and its heartbeat route")
                  .containsExactlyInAnyOrderElementsOf(QUORUM_MONITOR_READERS);
    }

    /// ENABLED tripwire (C-L9-1): the quorum-serving path reaches no serving halt, so even a constructed monitor halts nothing
    /// while `QuorumLossDetector` is the only authority. When it fails, the monitor or the rule names a halt: that is the L7 switch.
    @Test
    void quorumServingPath_namesNoServingHalt() {
        SERVING_HALT_SYMBOLS.forEach(symbol -> assertThat(productionFilesNaming(symbol, Set.of())).as("flip in L7 with the QuorumLossDetector switch: " + symbol)
                  .doesNotContainAnyElementsOf(QUORUM_PATH_SOURCES));
    }

    /// ENABLED tripwire (C-L5B-1 am.2): no production path reaches the node half of the drain. When it fails, a production
    /// assembly constructs `NodeDrainRunner`: flip it in L7 with the node drain sender.
    @Test
    void productionSources_constructNoNodeDrainRunner() {
        assertThat(productionFilesNaming("NodeDrainRunner", NODE_HALF_DECLARATIONS)).as("flip in L7 with the node drain sender")
                  .isEmpty();
    }

    /// ENABLED tripwire (CTO 12-19): nothing in production binds or reads the GLOBAL-epoch port. When it fails, a production
    /// source binds `AppliedGlobalEpoch`: flip it in DHT W2a with `GlobalRingAuthority`.
    @Test
    void productionSources_bindNoAppliedGlobalEpoch() {
        assertThat(productionFilesNaming("AppliedGlobalEpoch", GLOBAL_EPOCH_PORT_DECLARATIONS)).as("flip in DHT W2a with GlobalRingAuthority")
                  .isEmpty();
    }

    /// ENABLED tripwire (C-L6B-1): no production path sends a core DrainCommand. When it fails, a production assembly
    /// constructs the DrainCommand transport or routes its message: flip it in L7 with the leader's drain sender.
    @Test
    void productionSources_constructNoDrainCommandSender() {
        assertThat(productionFilesNaming("DrainCommandSender", SENDER_DECLARATIONS)).as("flip in L7 with the DrainCommand transport")
                  .isEmpty();
        assertThat(productionFilesNaming("DrainCommandMessage", MESSAGE_DECLARATIONS)).as("flip in L7 with the DrainCommand route")
                  .isEmpty();
    }

    /// The scan is live: it finds the declarations it exempts, so an empty result is not a scan of nothing.
    @Test
    void productionScan_findsTheExemptDeclarations() {
        assertThat(productionFilesNaming("NodeDrainRunner", Set.of())).containsAll(NODE_HALF_DECLARATIONS);
        assertThat(productionFilesNaming("AppliedGlobalEpoch", Set.of())).containsAll(GLOBAL_EPOCH_PORT_DECLARATIONS);
        assertThat(productionFilesNaming("DrainCommandSender", Set.of())).containsAll(SENDER_DECLARATIONS);
        assertThat(productionFilesNaming("DrainCommandMessage", Set.of())).containsAll(MESSAGE_DECLARATIONS);
        assertThat(productionFilesNaming("heartbeatTick(", Set.of())).containsAll(HEARTBEAT_TICK_DECLARATIONS);
        assertThat(productionFilesNaming("QuorumServingMonitor", Set.of())).containsAll(QUORUM_MONITOR_DECLARATIONS);
        assertThat(productionFilesNaming("QuorumServingRule", Set.of())).containsAll(QUORUM_PATH_SOURCES);
        assertThat(productionFilesNaming("quorumLossDrain", Set.of())).contains("DrainAssembly.java");
        assertThat(productionFilesNaming("QuorumLossDetector", Set.of())).contains("AetherNode.java");
    }

    private static List<String> productionFilesNaming(String symbol, Set<String> exempt) {
        try {
            return SourceWalk.files(repoRoot())
                             .stream()
                             .filter(MembershipStepUnarmedTripwireTest::isMainSource)
                             .filter(path -> !exempt.contains(path.getFileName().toString()))
                             .filter(path -> code(path).contains(symbol))
                             .map(path -> path.getFileName().toString())
                             .sorted()
                             .toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static Path repoRoot() {
        var dir = Path.of("").toAbsolutePath();

        while (dir != null && !(Files.isDirectory(dir.resolve("aether")) && Files.isDirectory(dir.resolve("integrations")))) {
            dir = dir.getParent();
        }

        return dir;
    }

    private static boolean isMainSource(Path path) {
        return path.toString()
                   .endsWith(".java")
               && path.toString()
                      .contains("/src/main/java/")
               && !path.toString()
                       .contains("/target/");
    }

    /// The source without its comment lines, so a javadoc mention is not a caller.
    private static String code(Path path) {
        try {
            return Files.readAllLines(path)
                        .stream()
                        .filter(line -> !line.stripLeading()
                                             .startsWith("//"))
                        .reduce("",
                                (all, line) -> all + line + "\n");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /// Verifier v4137a m1: a `JOIN_TIMEOUT` armed by any timer would leave the assertion green if the clock never moved. The spec gives
    /// `join_timeout` no value (membership.md:262-263), so the span is [#TICKS_PAST_JOIN_TIMEOUT] reconcile ticks (5 min at the 30 s
    /// default): far past any plausible join window. It advances one tick at a time and settles after each, because
    /// `ManualTimerService.advance` runs only the entries present when called, so a timer scheduled in reaction to a tick fires on a later call.
    private static void pastAnyJoinTimeout(ClusterRig rig) {
        for (var tick = 0; tick < TICKS_PAST_JOIN_TIMEOUT; tick++) {
            rig.clock.advance(Timing.DEFAULT.tick());
            rig.settle();
        }
    }

    private static List<KVCommand.LeaderTransaction<?, ?>> nodeRecordTransactions(ClusterRig rig) {
        return rig.cluster.applied.stream()
                                  .flatMap(List::stream)
                                  .filter(KVCommand.LeaderTransaction.class::isInstance)
                                  .<KVCommand.LeaderTransaction<?, ?>> map(KVCommand.LeaderTransaction.class::cast)
                                  .filter(MembershipStepUnarmedTripwireTest::writesNodeRecord)
                                  .toList();
    }

    private static Stream<KVCommand.Mutation<?, ?>> appliedMutations(ClusterRig rig) {
        return rig.cluster.applied.stream()
                                  .flatMap(List::stream)
                                  .filter(KVCommand.LeaderTransaction.class::isInstance)
                                  .<KVCommand.LeaderTransaction<?, ?>> map(KVCommand.LeaderTransaction.class::cast)
                                  .flatMap(transaction -> transaction.mutations()
                                                                     .stream());
    }

    private static boolean writesNodeRecord(KVCommand.LeaderTransaction<?, ?> transaction) {
        return transaction.mutations()
                          .stream()
                          .anyMatch(mutation -> mutation.key() instanceof NodeRecordKey);
    }
}
