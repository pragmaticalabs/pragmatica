// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.cluster.fsm2;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import org.pragmatica.aether.config.TimeoutsConfig.ClusterTimeouts;
import org.pragmatica.aether.config.WorkerConfig.SwimSettings;
import org.pragmatica.aether.deployment.cluster.DeploymentAtomicity;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterInput.DeadSet;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterInput.KvPut;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterInput.Settlement;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterInput.SuspicionReported;
import org.pragmatica.aether.deployment.membership.MembershipConfig;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeRecordKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRecordValue;
import org.pragmatica.aether.slice.kvstore.BootToken;
import org.pragmatica.aether.slice.kvstore.DrainCause;
import org.pragmatica.aether.slice.kvstore.DrainOutcome.NoneUnplannedFailure;
import org.pragmatica.aether.slice.kvstore.DrainSpec;
import org.pragmatica.aether.slice.kvstore.NodePhase;
import org.pragmatica.aether.slice.kvstore.NodeRecordRole;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.LeaderKey;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.dht.api.RingId.Global;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;
import org.pragmatica.swim.SwimConfig;

import io.netty.buffer.ByteBuf;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static org.pragmatica.lang.Option.none;
import static org.pragmatica.lang.Option.some;
import static org.assertj.core.api.Assertions.assertThat;


/// Failure departures through the leader's state machine: suspicion reports in, `DEPARTED` record transactions out. The rule itself is
/// tested in `SuspicionTallyTest`; here it is the tenure (`Rebuild` starts with no report) and the one unplanned departure in flight.
class SuspicionDepartureTest {
    private static final NodeId SELF = node("core-1");
    private static final NodeId B = node("core-2");
    private static final NodeId C = node("core-3");
    private static final NodeId D = node("core-4");
    private static final NodeId E = node("core-5");
    private static final LeaderValue LEADER = LeaderValue.leaderValue(SELF, 7L);
    private static final LeaderValue RENEWED = LeaderValue.leaderValue(SELF, 9L);
    private static final LeaderValue OTHER_LEADER = LeaderValue.leaderValue(B, 8L);
    private static final long WALL = 1_760_000_000_000L;
    private static final long MS = 1_000_000L;

    // -- the tenure ----------------------------------------------------------------------------------------------------
    /// Failing input: the new leader's own membership holds D dead when it activates, and only its own report names D.
    @Test
    void rebuild_withLocalDead_departsNobodyBeforeReports() {
        var rig = Rig.activated(DeadSet.deadSet(Set.of(D), Set.of()),
                                actives(SELF, B, C, D));

        rig.report(SELF, D);
        assertThat(rig.departed()).isEmpty();
        rig.reports(Set.of(D), B, C, SELF);
        assertThat(rig.departed()).as("control: a majority's reports depart it").containsExactly(D);
    }

    /// Failing input: a majority's reports arrive before the `Rebuild`; only the leader reports after it.
    @Test
    void reportsWhileRebuilding_areDropped() {
        var rig = Rig.rebuilding();

        rig.reports(Set.of(D), B, C);
        rig.rebuild(DeadSet.NONE, actives(SELF, B, C, D));
        rig.report(SELF, D);
        assertThat(rig.departed()).isEmpty();
        rig.reports(Set.of(D), B, C, SELF);
        assertThat(rig.departed()).as("control: the same reports count after the Rebuild").containsExactly(D);
    }

    // -- the queued drain ----------------------------------------------------------------------------------------------
    /// Failing input: a queued drain is departed through the input for an ACTIVE node, which changes nothing.
    @Test
    void queuedDrainFailure_departsUnplanned() {
        var rig = Rig.activated(DeadSet.NONE, List.of(active(SELF), draining(B, 1L), draining(C, 2L), active(D)));

        rig.reports(Set.of(C), B, D, SELF);
        assertThat(rig.departed()).containsExactly(C);
        assertThat(rig.lastDeparture().value().drainOutcome()).isEqualTo(some(NoneUnplannedFailure.noneUnplannedFailure()));
    }

    // -- one departure in flight -----------------------------------------------------------------------------------------
    /// Failing input: a majority reports two dead cores, and the tally is evaluated again before the first departure reached the model.
    @Test
    void twoSuspects_oneDepartureAtATime() {
        var rig = fiveCores();

        rig.reports(Set.of(D, E), B, C, SELF);
        assertThat(rig.departed()).containsExactly(D);
        rig.reports(Set.of(E), B, C, SELF);
        assertThat(rig.departed()).as("the first is in flight").containsExactly(D);
        rig.settle(new Settlement.Accepted());
        rig.report(SELF, E);
        assertThat(rig.departed()).as("accepted, but its record has not reached the model").containsExactly(D);
        rig.commitLastDeparture();
        rig.report(SELF, E);
        assertThat(rig.departed()).as("the first has left the voter set").containsExactly(D, E);
    }

    /// Failing input: a refusal of the departure's own CAS keeps the slot, so E never departs.
    @Test
    void refusedDeparture_releasesTheSlot() {
        var rig = departingD();

        rig.settle(new Settlement.Refused(some(LEADER), Map.of()));
        rig.reports(Set.of(E), B, C, SELF);
        assertThat(rig.departed()).containsExactly(D, E);
    }

    /// Failing input: a failed submission keeps the slot, so E never departs.
    @Test
    void failedDeparture_releasesTheSlot() {
        var rig = departingD();

        rig.settle(new Settlement.Failed("test"));
        rig.reports(Set.of(E), B, C, SELF);
        assertThat(rig.departed()).containsExactly(D, E);
    }

    /// Failing input: a refusal that names another leader keeps the slot, so this node departs nobody once it leads again.
    @Test
    void deposedDeparture_releasesTheSlot() {
        var rig = departingD();

        rig.settle(new Settlement.Refused(some(OTHER_LEADER), Map.of()));
        rig.step(new ClusterInput.LeaderObserved(RENEWED));
        rig.reports(Set.of(E), B, C, SELF);
        assertThat(rig.departed()).containsExactly(D, E);
    }

    /// Failing input: this node is elected again under a new view, and the refused departure is submitted again although its reports
    /// are withdrawn.
    @Test
    void staleWitnessRefusal_isNotSubmittedAgain() {
        var rig = departingD();

        rig.reports(Set.of(), B, C, SELF);
        rig.settle(new Settlement.Refused(some(RENEWED), Map.of()));
        assertThat(rig.departed()).as("no report names D any more").containsExactly(D);
        rig.reports(Set.of(D), B, C, SELF);
        assertThat(rig.departed()).as("control: a majority's new reports depart it").containsExactly(D, D);
    }

    /// Failing input: a departure dropped unsent by a suspension keeps the slot, so this node departs nobody once it leads again.
    @Test
    void departureDroppedUnsent_releasesTheSlot() {
        var rig = fiveCores();

        rig.stepUnflushed(new ClusterInput.LeaderObserved(OTHER_LEADER));
        rig.reports(Set.of(D), B, C, SELF);
        assertThat(rig.departed()).as("suspended: nothing is submitted").isEmpty();
        rig.step(new ClusterInput.LeaderObserved(RENEWED));
        rig.reports(Set.of(E), B, C, SELF);
        assertThat(rig.departed()).containsExactly(E);
    }

    /// Failing input: a submission that expires with no outcome keeps the slot, so E never departs.
    @Test
    void departureWithNoOutcome_releasesTheSlot() {
        var rig = departingD();

        End.EXPIRED.reach(rig);
        rig.reports(Set.of(E), B, C, SELF);
        assertThat(rig.departed()).containsExactly(D, E);
    }

    /// Failing input: D's record reaches the model past DEPARTED (a leader that caught up by snapshot), so the slot is never given back.
    @Test
    void recordPastDeparted_releasesTheSlot() {
        var rig = departingD();

        rig.settle(new Settlement.Accepted());
        rig.step(put(D, NodePhase.TERMINATED, none()));
        rig.reports(Set.of(E), B, C, SELF);
        assertThat(rig.departed()).containsExactly(D, E);
    }

    /// Failing input: any committed record of D gives the slot back, one that leaves D in the voter set included.
    @Test
    void recordStillInTheVoterSet_keepsTheSlot() {
        var rig = departingD();

        rig.step(active(D));
        rig.reports(Set.of(E), B, C, SELF);
        assertThat(rig.departed()).as("D is ACTIVE").containsExactly(D);
        rig.step(draining(D, 1L));
        rig.report(SELF, E);
        assertThat(rig.departed()).as("D is DRAINING").containsExactly(D);
    }

    // -- at most one commits ---------------------------------------------------------------------------------------------
    /// Failing input: D's departure ends with an unknown outcome and commits late, after or before E's, which was counted against
    /// the same five voters.
    @ParameterizedTest
    @EnumSource(End.class)
    void twoDeparturesFromOneVoterSet_onlyTheFirstCommits(End end) {
        var rig = departingD();

        end.reach(rig);
        rig.reports(Set.of(E), B, C, SELF);
        assertThat(rig.departed()).as("precondition: both are submitted").containsExactly(D, E);

        var first = rig.departures.getFirst().submit().transaction();
        var second = rig.departures.getLast().submit().transaction();

        assertThat(CommittedStore.fiveCores().accepts(first, second)).as("D's, then E's").containsExactly(true, false);
        assertThat(CommittedStore.fiveCores().accepts(second, first)).as("E's, then D's").containsExactly(true, false);
    }

    /// Failing input: the departure leaves out the record of a DRAINING voter, or witnesses its own suspect or a node outside the voter set.
    @Test
    void departure_witnessesEveryOtherVoterAndNoOtherNode() {
        var rig = Rig.activated(DeadSet.NONE,
                                List.of(active(SELF),
                                        active(B),
                                        draining(C, 1L),
                                        active(D),
                                        active(E),
                                        put(node("core-6"), NodePhase.DEPARTED, none())));

        rig.reports(Set.of(D), B, E, SELF);
        assertThat(rig.departed()).as("precondition: D's departure is submitted").containsExactly(D);
        assertThat(rig.lastDeparture().submit().transaction().guards()).extracting(guard -> (Object) guard.key())
                                                                       .containsExactlyInAnyOrder(NodeRecordKey.nodeRecordKey(SELF),
                                                                                                  NodeRecordKey.nodeRecordKey(B),
                                                                                                  NodeRecordKey.nodeRecordKey(C),
                                                                                                  NodeRecordKey.nodeRecordKey(E));
    }

    // -- a departure that does not commit ----------------------------------------------------------------------------------
    /// Failing input: the leader holds D's life dead after a departure that failed, so D's later planned drain is never commanded.
    @Test
    void failedDeparture_leavesALaterDrainCommanded() {
        var rig = departingD();

        rig.settle(new Settlement.Failed("test"));
        rig.step(draining(D, 1L));
        assertThat(rig.commandedDrains()).contains(D);
    }

    // -- fixtures --------------------------------------------------------------------------------------------------------
    /// How the leader stops waiting for a departure that may still commit.
    private enum End {
        FAILED {
            @Override void reach(Rig rig) {
                rig.settle(new Settlement.Failed("test"));
            }
        },
        EXPIRED {
            @Override void reach(Rig rig) {
                rig.advance(Settings.DEFAULT_SUBMISSION_EXPIRY);
                rig.step(new ClusterInput.Reconcile());
            }
        },
        REBUILT {
            @Override void reach(Rig rig) {
                rig.rebuild(DeadSet.NONE, actives(SELF, B, C, D, E));
            }
        };

        abstract void reach(Rig rig);
    }

    /// The replicated store the submitted transactions are applied to, holding the leader and the records the rig was built from.
    private static final class CommittedStore {
        private final KVStore<AetherKey, AetherValue> store = new KVStore<>(MessageRouter.mutable(), new Serializer() {
            @Override public <T> void write(ByteBuf buffer, T value) {}
        }, new Deserializer() {
            @Override public <T> T read(ByteBuf buffer) { return null; }
        });

        static CommittedStore fiveCores() {
            var committed = new CommittedStore();

            committed.apply(List.of(new KVCommand.Put<>(LeaderKey.INSTANCE, LEADER)));
            assertThat(committed.accepts(records(actives(SELF, B, C, D, E)))).as("precondition: the records are committed").containsExactly(true);

            return committed;
        }

        /// A node record is written only by the leader, so a plain put of one is dropped.
        private static KVCommand.LeaderTransaction<AetherKey, AetherValue> records(List<KvPut> puts) {
            return new KVCommand.LeaderTransaction<>(puts.getFirst().key(),
                                                     "records",
                                                     LEADER,
                                                     List.of(),
                                                     puts.stream()
                                                         .map(put -> new KVCommand.Mutation<>(put.key(), Option.<AetherValue> none(), some(put.value())))
                                                         .toList());
        }

        /// Whether each of `transactions` was accepted, applied in this order.
        List<Boolean> accepts(KVCommand<?>... transactions) {
            return apply(List.of(transactions)).stream()
                                               .map(KVCommand.TransactionResult.class::cast)
                                               .map(KVCommand.TransactionResult::accepted)
                                               .toList();
        }

        @SuppressWarnings({"unchecked", "rawtypes"})
        private List<Object> apply(List<? extends KVCommand<?>> commands) {
            return ((KVStore) store).process(((KVStore) store).createBatch((List) commands));
        }
    }

    private static Rig fiveCores() {
        return Rig.activated(DeadSet.NONE, actives(SELF, B, C, D, E));
    }

    /// Five cores, with the departure of D in flight.
    private static Rig departingD() {
        var rig = fiveCores();

        rig.reports(Set.of(D), B, C, SELF);
        assertThat(rig.departed()).as("precondition: D's departure is in flight").containsExactly(D);

        return rig;
    }

    private static NodeId node(String id) {
        return NodeId.nodeId(id).unwrap();
    }

    private static List<KvPut> actives(NodeId... nodes) {
        return Stream.of(nodes)
                     .map(SuspicionDepartureTest::active)
                     .toList();
    }

    private static KvPut active(NodeId node) {
        return put(node, NodePhase.ACTIVE, none());
    }

    private static KvPut draining(NodeId node, long seq) {
        return put(node,
                   NodePhase.DRAINING,
                   some(DrainSpec.drainSpec(Global.global(),
                                            seq,
                                            WALL + Timing.DEFAULT.drainTimeout(),
                                            DrainCause.COMMANDED)));
    }

    private static KvPut put(NodeId node, NodePhase phase, Option<DrainSpec> drain) {
        return new KvPut(NodeRecordKey.nodeRecordKey(node),
                         NodeRecordValue.nodeRecordValue(1L,
                                                         phase,
                                                         NodeRecordRole.CORE,
                                                         none(),
                                                         none(),
                                                         none(),
                                                         some(BootToken.bootToken(7L)),
                                                         drain,
                                                         none(),
                                                         none(),
                                                         WALL,
                                                         0,
                                                         none()));
    }

    private static AbsenceBounds bounds() {
        var swim = SwimConfig.DEFAULT;

        return AbsenceBounds.derive(swim.suspectTimeout(),
                                    SwimSettings.swimSettings().suspectTimeout(),
                                    swim.lhmMaxScore(),
                                    SwimConfig.MAX_CLUSTER_SIZE_WINDOW_MULTIPLIER,
                                    TimeSpan.timeSpan(30).seconds(),
                                    ClusterTimeouts.clusterTimeouts().communityAbsence(),
                                    TimeSpan.timeSpan(5)
                                            .seconds()
                                            .plus(swim.period())
                                            .plus(MembershipConfig.membershipConfig().splitTimeout()))
                            .unwrap();
    }

    /// One submitted transaction that writes a `DEPARTED` node record.
    private record SubmittedDeparture(ClusterEffect.Submit submit, NodeRecordKey key, NodeRecordValue value) {
        static Stream<SubmittedDeparture> submittedDeparture(ClusterEffect.Submit submit) {
            return submit.transaction()
                         .mutations()
                         .stream()
                         .flatMap(mutation -> mutation.replacement()
                                                      .stream())
                         .filter(NodeRecordValue.class::isInstance)
                         .map(NodeRecordValue.class::cast)
                         .filter(value -> value.phase() == NodePhase.DEPARTED)
                         .map(value -> new SubmittedDeparture(submit,
                                                              (NodeRecordKey) submit.transaction()
                                                                                    .mutations()
                                                                                    .getFirst()
                                                                                    .key(),
                                                              value));
        }
    }

    /// The leader `SELF`'s state machine, driven one input at a time; every input is its own mailbox drain, so a `Flush` follows it.
    private static final class Rig {
        private final List<SubmittedDeparture> departures = new ArrayList<>();
        private final List<NodeId> commandedDrains = new ArrayList<>();
        private long monoNs = 1L;

        private final ClusterFsm fsm = ClusterFsm.clusterFsm(Settings.settings(SELF,
                                                                               DeploymentAtomicity.ALL_OR_NOTHING,
                                                                               Set.of(),
                                                                               bounds()),
                                                             () -> WALL,
                                                             () -> monoNs);

        private ClusterState state = new ClusterState.Dormant(0L);
        private long seq = 0L;

        static Rig rebuilding() {
            var rig = new Rig();

            rig.stepUnflushed(new ClusterInput.Activate());

            return rig;
        }

        static Rig activated(DeadSet dead, List<KvPut> records) {
            var rig = rebuilding();

            rig.rebuild(dead, records);

            return rig;
        }

        void rebuild(DeadSet dead, List<KvPut> records) {
            step(new ClusterInput.Rebuild(ClusterInput.Snapshot.snapshot(records,
                                                                         Seams.UNWIRED,
                                                                         Map.of(),
                                                                         some(LEADER),
                                                                         dead)));
        }

        /// One report of `voter`, naming `suspected`.
        void report(NodeId voter, NodeId... suspected) {
            step(SuspicionReported.suspicionReported(voter, ++seq, Set.of(suspected)));
        }

        /// One report of each of `voters` in order, all naming `suspected`; the leader's own, given last, evaluates them.
        void reports(Set<NodeId> suspected, NodeId... voters) {
            for (var voter : voters) {
                report(voter, suspected.toArray(NodeId[]::new));
            }
        }

        void step(ClusterInput input) {
            stepUnflushed(input);
            stepUnflushed(new ClusterInput.Flush());
        }

        void stepUnflushed(ClusterInput input) {
            var stepped = fsm.step(state, input);

            state = stepped.state();
            stepped.effects()
                   .stream()
                   .filter(ClusterEffect.Submit.class::isInstance)
                   .map(ClusterEffect.Submit.class::cast)
                   .flatMap(SubmittedDeparture::submittedDeparture)
                   .forEach(departures::add);
            stepped.effects()
                   .stream()
                   .filter(ClusterEffect.SendDrainCommand.class::isInstance)
                   .map(ClusterEffect.SendDrainCommand.class::cast)
                   .map(ClusterEffect.SendDrainCommand::node)
                   .forEach(commandedDrains::add);
        }

        void advance(long ms) {
            monoNs += ms * MS;
        }

        /// The last departure's submission ends with `settlement`.
        void settle(Settlement settlement) {
            step(new ClusterInput.WriteSettled(lastDeparture().submit().correlationId(),
                                               lastDeparture().submit().incarnation(),
                                               settlement));
        }

        /// The record the last departure wrote arrives as a committed put.
        void commitLastDeparture() {
            step(new KvPut(lastDeparture().key(), lastDeparture().value()));
        }

        /// The nodes sent a drain command, in order.
        List<NodeId> commandedDrains() {
            return commandedDrains;
        }

        SubmittedDeparture lastDeparture() {
            return departures.getLast();
        }

        /// The nodes of the submitted departures, in submission order.
        List<NodeId> departed() {
            return departures.stream()
                             .map(departure -> departure.key()
                                                        .nodeId())
                             .toList();
        }
    }
}
