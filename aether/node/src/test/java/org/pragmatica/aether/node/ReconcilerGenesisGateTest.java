// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.

package org.pragmatica.aether.node;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.deployment.cluster.CoreVoterReconciler;
import org.pragmatica.aether.deployment.cluster.fsm2.MembershipSlice;
import org.pragmatica.aether.deployment.membership.committed.Input;
import org.pragmatica.aether.deployment.membership.committed.NodeLifecycle;
import org.pragmatica.aether.deployment.membership.committed.Transition;
import org.pragmatica.aether.deployment.membership.fsm.MembershipFsm;
import org.pragmatica.aether.node.assembly.TopologyAssembly;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.DrainLedgerKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeRecordKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.DrainLedger;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRecordValue;
import org.pragmatica.aether.slice.kvstore.BootToken;
import org.pragmatica.aether.slice.kvstore.NodePhase;
import org.pragmatica.aether.slice.kvstore.NodeRecordRole;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.StructuredKey;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.drain.DeadLife;
import org.pragmatica.consensus.rabia.ClusterConfig;
import org.pragmatica.consensus.rabia.VoterConfiguration;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Unit;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.Serializer;
import io.netty.buffer.ByteBuf;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;

/// C-W1-GENESIS F1a (#4272, ruling (a), genesis-touchpoint addendum 1, md5 e64a2142): the core voter reconciler takes no
/// reconfiguration step before membership genesis. Its gate reads the COMMITTED node records through the production seam
/// ([TopologyAssembly#genesisCommitted]), so neither path that could install Rabia epoch 1 first runs: (ii) a step toward a
/// desired count above the epoch-0 roster, (i) the removal of a voter the pre-genesis drain ledger holds `Gone`. Each test
/// arms its path (the input that would reconfigure is present) and ends with a control or a genesis that shows the gate
/// alone held it.
class ReconcilerGenesisGateTest {
    private static final NodeId A = NodeId.nodeId("core-a").unwrap();
    private static final NodeId B = NodeId.nodeId("core-b").unwrap();
    private static final NodeId C = NodeId.nodeId("core-c").unwrap();
    private static final NodeId D = NodeId.nodeId("core-d").unwrap();
    private static final NodeId E = NodeId.nodeId("core-e").unwrap();
    private static final int PASSES = 3;

    /// Path (ii): a fresh boot, desired five (an odd count: the selection is empty for an even one) over the epoch-0 roster
    /// {a,b,c}, with d and e admitted and READY before genesis.
    @Test
    void freshBoot_desiredAboveTheRosterWithAReadyCandidate_reconfiguresNothingBeforeGenesis_andGenesisThenCommits() {
        var store = new StubKvStore();
        var engine = new Engine(List.of(A, B, C));
        var reconciler = reconciler(store, engine, 5, Set.of(D, E), Set::of);

        passes(reconciler);

        assertThat(engine.requested).as("(ii) no reconfiguration before genesis: no voter record is committed")
                                    .isEmpty();
        assertThat(engine.installed.get().epoch()).as("Rabia stays at epoch 0, so genesis gate (c) holds")
                                                  .isZero();

        var genesis = genesis(engine.installed.get());

        assertThat(genesis.state().committedVoters()).as("genesis then commits the epoch-0 roster")
                                                     .containsExactlyInAnyOrder(A, B, C);

        commit(store, genesis);
        passes(reconciler);

        assertThat(engine.requested).as("control: with the genesis records committed, the same passes add the ready candidates")
                                    .isNotEmpty();
        assertThat(engine.requested.getFirst()).as("one voter per change: the first step adds one ready candidate to the roster")
                                               .hasSize(4)
                                               .containsAll(Set.of(A, B, C));
    }

    /// Path (i): the drain ledger commits a `Gone` for roster member c before genesis (the legacy SWIM-driven writer has no
    /// node-record precondition), and removing c would keep the floor of three.
    @Test
    void preGenesisDrainLedgerGone_reconfiguresNothing() {
        var store = new StubKvStore();
        var fsm = MembershipFsm.membershipFsm();
        var engine = new Engine(List.of(A, B, C, D));
        var deadVoters = CommittedDeadVoters.committedDeadVoters(store, () -> some(fsm));

        died(fsm, C, 1L);
        store.put(DrainLedgerKey.INSTANCE, deadLives(DeadLife.deadLife(C, 1L)));

        assertThat(deadVoters.get()).as("arming: the committed Gone feeds the dead-voter removal")
                                    .containsExactly(C);

        passes(reconciler(store, engine, 4, Set.of(), deadVoters));

        assertThat(engine.requested).as("(i) no reconfiguration before genesis: no voter record is committed")
                                    .isEmpty();
        assertThat(engine.installed.get().epoch()).as("Rabia stays at epoch 0")
                                                  .isZero();
    }

    /// The gate as one table (v4272b F-A): every [NodePhase] x {`CORE`, `WORKER`}, one committed record of roster member a
    /// each, over the path (ii) arming. The gate opens only for a `CORE` record in a voter phase (`ACTIVE` or `DRAINING`);
    /// any other record alone, such as an `ADMITTED` or `DEPARTED` `CORE` record or a voter-phase `WORKER` record, keeps
    /// it closed and the reconciler requests nothing. The open rows are the control: the same passes then reconfigure.
    @Test
    void genesisCommitted_oneCommittedRecordPerPhaseAndRole_opensOnlyForACoreVoterPhase() {
        var softly = new SoftAssertions();

        for (var role : List.of(NodeRecordRole.CORE, NodeRecordRole.WORKER)) {
            for (var phase : NodePhase.values()) {
                gateRow(softly, role, phase);
            }
        }

        softly.assertAll();
    }

    private static void gateRow(SoftAssertions softly, NodeRecordRole role, NodePhase phase) {
        var store = new StubKvStore();
        var engine = new Engine(List.of(A, B, C));
        var opens = role == NodeRecordRole.CORE && (phase == NodePhase.ACTIVE || phase == NodePhase.DRAINING);

        store.put(NodeRecordKey.nodeRecordKey(A), nodeRecord(phase, role, token(A)));

        softly.assertThat(TopologyAssembly.genesisCommitted(store)
                                          .getAsBoolean())
              .as("row %s/%s: the gate is %s", role, phase, opens ? "open" : "closed")
              .isEqualTo(opens);

        passes(reconciler(store, engine, 5, Set.of(D, E), Set::of));

        softly.assertThat(engine.requested.isEmpty())
              .as("row %s/%s: the reconciler %s", role, phase, opens ? "reconfigures" : "requests nothing")
              .isEqualTo(!opens);
    }

    // -- fixtures ------------------------------------------------------------------------------------------------------
    /// The production reconciler shape: leader, gated on the committed records of `store`, installed and settled the engine's
    /// roster, no swap, floor 3.
    static CoreVoterReconciler reconciler(KVStore<AetherKey, AetherValue> store,
                                          Engine engine,
                                          int desired,
                                          Set<NodeId> ready,
                                          Supplier<Set<NodeId>> deadVoters) {
        return CoreVoterReconciler.coreVoterReconciler(A,
                                                       () -> true,
                                                       TopologyAssembly.genesisCommitted(store),
                                                       () -> some(engine.installed.get()),
                                                       () -> some(engine.installed.get()),
                                                       () -> desired,
                                                       () -> ready,
                                                       Map::of,
                                                       Set::of,
                                                       Set::of,
                                                       deadVoters,
                                                       () -> TopologyAssembly.DEFAULT_VOTER_FLOOR,
                                                       engine::reconfigure);
    }

    static void passes(CoreVoterReconciler reconciler) {
        for (var pass = 0; pass < PASSES; pass++) {
            assertThat(reconciler.reconcile().await().isSuccess()).as("pass %s", pass)
                                                                  .isTrue();
        }
    }

    /// Membership genesis over the installed configuration, attempted by the `LeaderValue` holder a with every live token known.
    static Transition genesis(VoterConfiguration installed) {
        var state = MembershipSlice.emptySlice()
                                   .state()
                                   .withLeader(A, 1L);
        var roster = Set.copyOf(installed.members());
        var tokens = new HashMap<NodeId, Long>();

        roster.forEach(node -> tokens.put(node, token(node)));

        return NodeLifecycle.step(state,
                                  Input.GenesisAttempt.genesisAttempt(A,
                                                                      installed.epoch(),
                                                                      roster,
                                                                      tokens,
                                                                      MembershipSlice.GLOBAL_RING));
    }

    /// The rows the genesis batch commits: one `ACTIVE` `CORE` record per committed voter, at record epoch 1, with its token.
    static void commit(StubKvStore store, Transition genesis) {
        genesis.state()
               .committedVoters()
               .forEach(node -> store.put(NodeRecordKey.nodeRecordKey(node), activeCore(token(node))));
    }

    /// Membership's production sequence for a voter whose life `life` ends: admitted at that life by a healthy SWIM
    /// observation, then DEAD.
    static void died(MembershipFsm fsm, NodeId node, long life) {
        fsm.onSwimHealthy(node, life);
        fsm.onSwimDeparted(node, life);
    }

    static DrainLedger deadLives(DeadLife... lives) {
        return DrainLedger.drainLedger(List.of(), List.of(), List.of(), List.of(lives));
    }

    private static long token(NodeId node) {
        return (node.id()
                    .hashCode() & 0xFFFFL) + 0x100L;
    }

    private static NodeRecordValue activeCore(long token) {
        return nodeRecord(NodePhase.ACTIVE, NodeRecordRole.CORE, token);
    }

    private static NodeRecordValue nodeRecord(NodePhase phase, NodeRecordRole role, long token) {
        return NodeRecordValue.nodeRecordValue(1L,
                                               phase,
                                               role,
                                               none(),
                                               none(),
                                               none(),
                                               some(BootToken.bootToken(token)),
                                               none(),
                                               none(),
                                               none(),
                                               0L,
                                               0,
                                               none());
    }

    /// A Rabia engine stand-in: `reconfigure` records the requested roster and installs it at the next epoch, as
    /// `RabiaEngine.reconfigure` does once the command commits.
    static final class Engine {
        final AtomicReference<VoterConfiguration> installed;
        final List<Set<NodeId>> requested = new ArrayList<>();

        Engine(List<NodeId> roster) {
            installed = new AtomicReference<>(VoterConfiguration.voterConfiguration(0L, roster)
                                                                .unwrap());
        }

        Promise<Unit> reconfigure(ClusterConfig target) {
            requested.add(Set.copyOf(target.members()));
            installed.set(VoterConfiguration.voterConfiguration(installed.get()
                                                                         .epoch() + 1,
                                                                target.members())
                                            .unwrap());
            return Promise.unitPromise();
        }
    }

    /// A committed KV content: the whole-store read ([KVStore#snapshot]) and the typed read ([KVStore#getTyped]) over one map.
    static final class StubKvStore extends KVStore<AetherKey, AetherValue> {
        private final Map<AetherKey, AetherValue> content = new HashMap<>();

        StubKvStore() {
            super(MessageRouter.mutable(),
                  new Serializer() {
                      @Override
                      public <T> void write(ByteBuf byteBuf, T object) {}
                  },
                  null);
        }

        void put(AetherKey key, AetherValue value) {
            content.put(key, value);
        }

        @Override
        public Map<AetherKey, AetherValue> snapshot() {
            return Map.copyOf(content);
        }

        @Override
        public <VV> Option<VV> getTyped(StructuredKey key, Class<VV> valueClass) {
            return Option.option(content.get(key))
                         .filter(valueClass::isInstance)
                         .map(valueClass::cast);
        }
    }
}
