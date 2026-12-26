// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.deployment;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import io.netty.buffer.ByteBuf;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.artifact.ArtifactBase;
import org.pragmatica.aether.artifact.Version;
import org.pragmatica.aether.deployment.cluster.fsm2.ClusterInput;
import org.pragmatica.aether.deployment.cluster.fsm2.MembershipSlice;
import org.pragmatica.aether.deployment.membership.committed.NodeRecordApplier.NodeSide;
import org.pragmatica.aether.deployment.membership.committed.NodeSideHolder;
import org.pragmatica.aether.deployment.membership.committed.OwnRecordRead;
import org.pragmatica.aether.deployment.node.machine.NodeFsmInput;
import org.pragmatica.aether.slice.blueprint.BlueprintId;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceDesiredKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SliceObservedKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.Generation;
import org.pragmatica.aether.slice.kvstore.AetherValue.ProcessIncarnation;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceDesiredValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceGoal;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedState;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SliceTargetValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.VersionRoutingValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.NodeRecordValue;
import org.pragmatica.aether.slice.kvstore.BootToken;
import org.pragmatica.aether.slice.kvstore.NodePhase;
import org.pragmatica.aether.slice.kvstore.NodeRecordRole;
import org.pragmatica.aether.slice.MethodName;
import org.pragmatica.aether.slice.resource.ResourceAddress;
import org.pragmatica.cluster.state.kvstore.IncarnationTag;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVNotificationRouter;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.LeaderKey;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.cluster.state.kvstore.ReplicaEntry;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.net.BootTokens;
import org.pragmatica.dht.api.CommunityId;
import org.pragmatica.dht.api.RingId;
import org.pragmatica.lang.Option;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;

import static org.assertj.core.api.Assertions.assertThat;

/// W-01 (the KV routes: the cluster set derived from `F2/Indexer` at test time, the node set), W-02 (the own-node desired filter), W-03
/// (`knownToken` at delivery), and the stamp read synchronously inside the KVStore dispatch (PR C obligation 1): driven by the **real**
/// `processCommitted` across a snapshot, never by a rig. MT-02 (each registration), MT-03, MT-04.
class Fsm2RoutesTest {
    private static final BlueprintId TARGET_OWNER = BlueprintId.blueprintId("org.example:owner:1.0.0").unwrap();
    private static final NodeId SELF = NodeId.nodeId("core-1").unwrap();
    private static final NodeId PEER = NodeId.nodeId("core-2").unwrap();
    private static final Artifact ORDERS = Artifact.artifact("org.example:orders:1.0.0").unwrap();
    private static final BlueprintId BLUEPRINT = BlueprintId.blueprintId("org.example:app:1.0.0").unwrap();
    private static final ResourceAddress TOPIC = ResourceAddress.resourceAddress("org.example", "orders", "1.0.0").unwrap();
    private static final Path INDEXER = Path.of("..", "aether-deployment", "src", "main", "java", "org", "pragmatica", "aether", "deployment", "cluster", "fsm2", "Indexer.java");
    private static final AetherValue HARMLESS = new AetherValue.DeploymentApplyValue("attempt", Option.none(), 1L);

    private record Delivered<I>(I input, long revision, boolean replay) {}

    /// The routes over a real store and a real notification router, with recording sinks; `delivery` commits at increasing slots.
    private static final class Rig {
        final MessageRouter.MutableRouter router = MessageRouter.mutable();
        final KVStore<AetherKey, AetherValue> store = new KVStore<>(router, new Serializer() {
            @Override
            public <T> void write(ByteBuf buffer, T value) {}
        }, new Deserializer() {
            @Override
            public <T> T read(ByteBuf buffer) {
                return null;
            }
        });
        final BootTokens tokens = BootTokens.bootTokens(1L);
        final List<Delivered<NodeFsmInput>> node = Collections.synchronizedList(new ArrayList<>());
        final List<Delivered<ClusterInput>> cluster = Collections.synchronizedList(new ArrayList<>());
        final NodeSideHolder holder = NodeSideHolder.nodeSideHolder(NodeSide.nodeSide(SELF, MembershipSlice.GLOBAL_RING));
        long slot;

        Rig() {
            this((UnaryOperator<Supplier<Long>>) read -> read);
        }

        /// `hop` runs the stamp read; the identity is the production behaviour (the dispatching thread), a mutant moves it elsewhere.
        Rig(UnaryOperator<Supplier<Long>> hop) {
            this(hop, null);
        }

        /// `replaying` stands in for the store's replay flag when given: a test sets it on the committing thread, as the store does for a replayed
        /// notification, so a route that reads it elsewhere reads `false`.
        Rig(UnaryOperator<Supplier<Long>> hop, BooleanSupplier replaying) {
            this((Function<Rig, Fsm2Routes.Targets>) rig -> new Fsm2Routes.Targets(SELF,
                                               () -> hop.apply(() -> rig.store.notificationRevision().or(0L)).get(),
                                               replaying == null
                                               ? rig.store::isReplaying
                                               : replaying,
                                               rig.tokens::tokenOf,
                                               rig::toNode,
                                               rig::toCluster));
        }

        /// The routes over the targets `targets` builds from this rig's store and sinks.
        Rig(Function<Rig, Fsm2Routes.Targets> targets) {
            var routes = Fsm2Routes.fsm2Routes(targets.apply(this));
            var builder = KVNotificationRouter.<AetherKey, AetherValue> builder(AetherKey.class);

            routes.register(builder);
            routes.registerNodeRecords(builder, holder);
            builder.build().asRouteEntries().forEach(this::register);
            routes.leaderEntries().forEach(this::register);
        }

        /// The routes as the deployment wiring builds them (`DeploymentWiring.routeTargets`), over `seam`.
        static Rig throughTheWiring(AdmissionSeam seam) {
            return new Rig((Function<Rig, Fsm2Routes.Targets>) rig -> DeploymentWiring.routeTargets(new DeploymentWiring.Node(SELF,
                                                                                          () -> rig.store.notificationRevision().or(0L),
                                                                                          rig.store::isReplaying,
                                                                                          seam,
                                                                                          OwnRecordRead.unwired()),
                                                                rig::toNode,
                                                                rig::toCluster));
        }

        boolean toNode(NodeFsmInput input, long revision, boolean replay) {
            return node.add(new Delivered<>(input, revision, replay));
        }

        boolean toCluster(ClusterInput input, long revision, boolean replay) {
            return cluster.add(new Delivered<>(input, revision, replay));
        }

        @SuppressWarnings({"unchecked", "rawtypes"})
        private void register(MessageRouter.Entry<?> entry) {
            entry.entries().forEach(route -> router.addRoute((Class) route.first(), (Consumer) route.last()));
        }

        @SuppressWarnings({"unchecked", "rawtypes"})
        void put(AetherKey key, AetherValue value) {
            var raw = (KVStore) store;

            if (key instanceof AetherKey.DirectiveReceiptKey || key instanceof AetherKey.NodeRecordKey || key instanceof AetherKey.RingStateKey
                || key instanceof AetherKey.AdmissionEpochKey || !key.valueType().isInstance(value)) {
                // The family tests send one harmless value under any key; the applier refuses a value of another type (#4546).
                plantEffect(new KVCommand.Put(key, value));
                return;
            }

            raw.processCommitted(raw.createBatch(List.of(new KVCommand.Put(key, value))), ++slot);
        }

        @SuppressWarnings({"unchecked", "rawtypes"})
        void putLeader(LeaderValue leader) {
            var raw = (KVStore) store;

            raw.processCommitted(raw.createBatch(List.of(new KVCommand.Put(LeaderKey.INSTANCE, leader))), ++slot);
        }

        /// A `LeaderValue` committed under a key that is NOT `LeaderKey`: the leader route must read the key as well as the value.
        @SuppressWarnings({"unchecked", "rawtypes"})
        void putLeaderValueUnder(AetherKey key, LeaderValue leader) {
            var raw = (KVStore) store;

            raw.processCommitted(raw.createBatch(List.of(new KVCommand.Put(key, leader))), ++slot);
        }

        /// Planted through applyEffects: production has no receipt writer and the applier refuses a receipt put and a lone removal by design
        /// (#3860); the notification reaches the routes like a commit's.
        @SuppressWarnings({"unchecked", "rawtypes"})
        void plantEffect(KVCommand effect) {
            var raw = (KVStore) store;
            var revision = raw.committedRevision();

            raw.applyEffects(new ReplicaEntry(IncarnationTag.NONE, revision, revision, "plant", List.of(effect)));
            slot = revision;
        }

        /// A leader-authorized write: one `LeaderTransaction` under the committed leader, as the cluster FSM writes.
        @SuppressWarnings({"unchecked", "rawtypes"})
        void leaderPut(AetherKey key, AetherValue value) {
            var raw = (KVStore) store;

            if (key instanceof AetherKey.DirectiveReceiptKey) {
                plantEffect(new KVCommand.Put(key, value));
                return;
            }

            LeaderValue leader = (LeaderValue) raw.getTyped(LeaderKey.INSTANCE, LeaderValue.class).unwrap();

            raw.processCommitted(raw.createBatch(List.of(new KVCommand.LeaderTransaction(key,
                                                                                         "tx-" + (slot + 1),
                                                                                         leader,
                                                                                         List.of(),
                                                                                         List.of(new KVCommand.Mutation(key, raw.get(key), Option.some(value)))))),
                                 ++slot);
        }

        /// A leader-authorized remove: a `LeaderTransaction` whose mutation has no replacement.
        @SuppressWarnings({"unchecked", "rawtypes"})
        void leaderRemove(AetherKey key) {
            var raw = (KVStore) store;

            if (key instanceof AetherKey.DirectiveReceiptKey) {
                plantEffect(new KVCommand.Remove(key, raw.get(key).map(v -> (Object) v)));
                return;
            }

            LeaderValue leader = (LeaderValue) raw.getTyped(LeaderKey.INSTANCE, LeaderValue.class).unwrap();

            raw.processCommitted(raw.createBatch(List.of(new KVCommand.LeaderTransaction(key,
                                                                                         "tx-" + (slot + 1),
                                                                                         leader,
                                                                                         List.of(),
                                                                                         List.of(new KVCommand.Mutation(key, raw.get(key), Option.none()))))),
                                 ++slot);
        }

        /// A witnessed remove: the remover presents the committed value it removes.
        @SuppressWarnings({"unchecked", "rawtypes"})
        void removeWitnessed(AetherKey key) {
            var raw = (KVStore) store;

            raw.processCommitted(raw.createBatch(List.of(new KVCommand.Remove(key, raw.get(key)))), ++slot);
        }

        @SuppressWarnings({"unchecked", "rawtypes"})
        void remove(AetherKey key) {
            var raw = (KVStore) store;

            if (key instanceof AetherKey.DirectiveReceiptKey || key instanceof AetherKey.NodeRecordKey || key instanceof AetherKey.RingStateKey
                || key instanceof AetherKey.AdmissionEpochKey) {
                plantEffect(new KVCommand.Remove(key, raw.get(key).map(v -> (Object) v)));
                return;
            }

            raw.processCommitted(raw.createBatch(List.of(new KVCommand.Remove(key))), ++slot);
        }
    }

    private static SliceDesiredValue desired() {
        return new SliceDesiredValue(SliceGoal.ACTIVE, new Generation(1L, 1L), 1L);
    }

    private static SliceObservedValue observed(long version) {
        return new SliceObservedValue(SliceObservedState.ACTIVE, version, new Generation(1L, 1L), new ProcessIncarnation(1L, 5L), Option.none(), false, 0, List.of(), 1L);
    }

    // -- W-01: the cluster set, derived from the Indexer ----------------------------------------------------------------------
    /// One sample key per key family the Indexer names. A family the Indexer learns without a sample here fails by name, loudly.
    private static Map<String, AetherKey> samples() {
        return Map.ofEntries(Map.entry("AppBlueprintKey", AetherKey.AppBlueprintKey.appBlueprintKey(BLUEPRINT)),
                             Map.entry("SliceTargetKey", AetherKey.SliceTargetKey.sliceTargetKey(ORDERS.base())),
                             Map.entry("VersionRoutingKey", AetherKey.VersionRoutingKey.versionRoutingKey(ORDERS.base())),
                             Map.entry("SliceDesiredKey", SliceDesiredKey.sliceDesiredKey(PEER, ORDERS)),
                             Map.entry("SliceObservedKey", SliceObservedKey.sliceObservedKey(PEER, ORDERS)),
                             Map.entry("ActivationDirectiveKey", AetherKey.ActivationDirectiveKey.activationDirectiveKey(PEER)),
                             Map.entry("CommunityKey", AetherKey.CommunityKey.communityKey("c1")),
                             Map.entry("GovernorAnnouncementKey", AetherKey.GovernorAnnouncementKey.forCommunity("c1")),
                             Map.entry("NodeDepartureKey", AetherKey.NodeDepartureKey.nodeDepartureKey(PEER)),
                             Map.entry("NodeRecordKey", AetherKey.NodeRecordKey.nodeRecordKey(PEER)),
                             Map.entry("RingStateKey", AetherKey.RingStateKey.ringStateKey(RingId.Global.global())),
                             Map.entry("QuorumHeartbeatKey", AetherKey.QuorumHeartbeatKey.INSTANCE),
                             Map.entry("AdmissionEpochKey", AetherKey.AdmissionEpochKey.INSTANCE),
                             Map.entry("DirectiveReceiptKey", AetherKey.DirectiveReceiptKey.directiveReceiptKey(PEER)),
                             Map.entry("ArtifactJudgmentKey", AetherKey.ArtifactJudgmentKey.artifactJudgmentKey(ORDERS)),
                             Map.entry("DeploymentApplyKey", AetherKey.DeploymentApplyKey.deploymentApplyKey(BLUEPRINT)),
                             Map.entry("DeploymentOutcomeKey", AetherKey.DeploymentOutcomeKey.deploymentOutcomeKey(BLUEPRINT)),
                             Map.entry("SchemaVersionKey", AetherKey.SchemaVersionKey.schemaVersionKey("orders-db")),
                             Map.entry("SchemaMigrationLockKey", AetherKey.SchemaMigrationLockKey.schemaMigrationLockKey("orders-db")),
                             Map.entry("NodeRoutesKey", AetherKey.NodeRoutesKey.nodeRoutesKey(PEER, ORDERS)),
                             Map.entry("NodePlacementKey", new AetherKey.NodePlacementKey(PEER)),
                             Map.entry("CommunityPlacementOperationKey", new AetherKey.CommunityPlacementOperationKey("c1")),
                             Map.entry("TopicSubscriptionKey", AetherKey.TopicSubscriptionKey.topicSubscriptionKey(TOPIC, ORDERS, MethodName.methodName("onOrder").unwrap(), PEER)),
                             Map.entry("TopicPublisherKey", AetherKey.TopicPublisherKey.topicPublisherKey(TOPIC, ORDERS, PEER)),
                             Map.entry("FsmWarningKey", AetherKey.FsmWarningKey.fsmWarningKey("invalid-placement", ORDERS.asString())),
                             Map.entry("ClusterConfigKey", AetherKey.ClusterConfigKey.clusterConfigKey(1L)),
                             Map.entry("DeclaredRouteKey", AetherKey.DeclaredRouteKey.declaredRouteKey(ORDERS, "GET", "/orders").unwrap()));
    }

    /// The families `Indexer.indexPut` / `indexRemove` switch on, read from the Indexer's own source.
    private static List<String> indexerFamilies(String method, String until) {
        try {
            var text = Files.readString(INDEXER);
            var from = text.indexOf("static ClusterModel " + method + "(");
            var to = text.indexOf(until, from);
            var section = text.substring(from, to);

            return Pattern.compile("case (?:AetherKey\\.)?(\\w+Key)\\b").matcher(section).results().map(match -> match.group(1)).collect(Collectors.toCollection(TreeSet::new)).stream().toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Nested
    class ClusterFamilies {
        @Test
        void everyFamilyTheIndexerReads_yieldsExactlyOneInputPerCommittedPut_andPerCommittedRemove() {
            var puts = indexerFamilies("indexPut", "static ClusterModel indexRemove(");
            var removes = indexerFamilies("indexRemove", "// -- blueprints, targets, routings");
            var samples = samples();

            assertThat(puts).as("the scan read the Indexer's put switch").hasSizeGreaterThanOrEqualTo(20);
            assertThat(removes).as("and its remove switch").hasSizeGreaterThanOrEqualTo(19);
            assertThat(samples.keySet()).as("a sample key exists for every family the Indexer names").containsAll(puts);
            var rig = new Rig();

            puts.forEach(family -> {
                var before = rig.cluster.size();

                rig.put(samples.get(family), HARMLESS);
                assertThat(rig.cluster).as("a committed put of " + family).hasSize(before + 1);
                assertThat(rig.cluster.getLast().input()).isEqualTo(new ClusterInput.KvPut(samples.get(family), HARMLESS));
            });
            removes.forEach(family -> {
                var before = rig.cluster.size();

                rig.remove(samples.get(family));
                assertThat(rig.cluster).as("a committed remove of " + family).hasSize(before + 1);
                assertThat(rig.cluster.getLast().input()).isEqualTo(new ClusterInput.KvRemove(samples.get(family)));
            });
            assertThat(Fsm2Routes.CLUSTER_PUT_FAMILIES.stream().map(Class::getSimpleName)).as("the routes are exactly the Indexer's set").containsExactlyInAnyOrderElementsOf(puts);
            assertThat(Fsm2Routes.CLUSTER_REMOVE_FAMILIES.stream().map(Class::getSimpleName)).containsExactlyInAnyOrderElementsOf(removes);
        }

        /// The positive control: a key the FSMs do not read yields nothing, so a route that fired for everything could not pass.
        @Test
        void aKeyNoFsmReads_yieldsNothing() {
            var rig = new Rig();

            rig.put(new AetherKey.AlertThresholdKey("cpu"), HARMLESS);
            rig.remove(new AetherKey.AlertThresholdKey("cpu"));

            assertThat(rig.cluster).isEmpty();
            assertThat(rig.node).isEmpty();
        }

        /// #3828 lane 3a: the directive receipt reaches the cluster FSM on a put and on a remove, and not the node FSM. Red when: the family is
        /// missing from the cluster routes, so the leader's mirror of it is never told.
        @Test
        void aDirectiveReceipt_isDeliveredToTheClusterFsm_onPutAndOnRemove() {
            var rig = new Rig();
            var key = AetherKey.DirectiveReceiptKey.directiveReceiptKey(PEER);
            var value = AetherValue.DirectiveReceiptValue.directiveReceiptValue("WORKER");

            rig.putLeader(new LeaderValue(SELF, 1L));
            rig.cluster.clear();
            rig.leaderPut(key, value);
            rig.leaderRemove(key);

            assertThat(rig.cluster).extracting(Delivered::input).containsExactly(new ClusterInput.KvPut(key, value), new ClusterInput.KvRemove(key));
            assertThat(rig.node).isEmpty();
        }

        /// #4226 I-EPOCH: the admission epoch high-water reaches the cluster FSM on a put and on a remove, and not the node FSM. Red when: the family
        /// is missing from the cluster routes, so the leader's mirror never sees a committed high-water and every next admission draft expects a
        /// stale value until a refusal re-reads it.
        @Test
        void anAdmissionEpochHighWater_isDeliveredToTheClusterFsm_onPutAndOnRemove() {
            var rig = new Rig();
            var key = AetherKey.AdmissionEpochKey.INSTANCE;
            var value = AetherValue.AdmissionEpochValue.admissionEpochValue(4L);

            rig.putLeader(new LeaderValue(SELF, 1L));
            rig.cluster.clear();
            rig.leaderPut(key, value);
            rig.leaderRemove(key);

            assertThat(rig.cluster).extracting(Delivered::input).containsExactly(new ClusterInput.KvPut(key, value), new ClusterInput.KvRemove(key));
            assertThat(rig.node).isEmpty();
        }

        /// B8: the committed `LeaderValue` is the only source of `viewSequence`.
        @Test
        void aCommittedLeader_isDeliveredAsLeaderObserved() {
            var rig = new Rig();
            var leader = new LeaderValue(SELF, 9L);

            rig.putLeader(leader);

            assertThat(rig.cluster).extracting(Delivered::input).containsExactly(new ClusterInput.LeaderObserved(leader));
        }

        /// F1 survivor nodedep-Fsm2Routes-01 (`key instanceof LeaderKey && value instanceof LeaderValue`, the key conjunct made `true`): only the
        /// `LeaderKey` row is the leader; a `LeaderValue` committed under any other key is not delivered as `LeaderObserved`.
        @Test
        void aLeaderValueUnderAnotherKey_isNotDeliveredAsLeaderObserved() {
            var rig = new Rig();

            rig.putLeaderValueUnder(new AetherKey.AlertThresholdKey("cpu"), new LeaderValue(SELF, 9L));

            assertThat(rig.cluster).isEmpty();
        }
    }

    // -- W-02, W-03 ------------------------------------------------------------------------------------------------------------
    @Nested
    class NodeFamilies {
        /// W-02 / MT-03: another node's goal never reaches this node's FSM; this node's own does, put and remove.
        @Test
        void desiredRows_reachTheNodeFsmForThisNodeOnly() {
            var rig = new Rig();

            rig.putLeader(new LeaderValue(SELF, 1L));
            rig.cluster.clear();
            rig.leaderPut(SliceDesiredKey.sliceDesiredKey(PEER, ORDERS), desired());
            rig.leaderRemove(SliceDesiredKey.sliceDesiredKey(PEER, ORDERS));
            assertThat(rig.node).as("another node's goal").isEmpty();

            rig.leaderPut(SliceDesiredKey.sliceDesiredKey(SELF, ORDERS), desired());
            rig.leaderRemove(SliceDesiredKey.sliceDesiredKey(SELF, ORDERS));

            assertThat(rig.node).extracting(Delivered::input).containsExactly(new NodeFsmInput.DesiredPut(ORDERS, desired()), new NodeFsmInput.DesiredRemove(ORDERS));
        }

        /// W-03 / MT-04: the boot token is the registry's for the writer AT DELIVERY. A later admission does not rewrite an input already
        /// delivered, and the token of this node is not substituted for the writer's.
        @Test
        void observedRows_carryTheWritersTokenAtDelivery_notLaterOneAndNotSelfs() {
            var rig = new Rig();

            rig.put(SliceObservedKey.sliceObservedKey(PEER, ORDERS), observed(1L));
            rig.tokens.admit(PEER, 77L);
            rig.put(SliceObservedKey.sliceObservedKey(PEER, ORDERS), observed(2L));
            rig.put(SliceObservedKey.sliceObservedKey(SELF, ORDERS), observed(1L));
            rig.removeWitnessed(SliceObservedKey.sliceObservedKey(PEER, ORDERS));

            assertThat(rig.node).extracting(Delivered::input)
                                .containsExactly(new NodeFsmInput.ObservedPut(PEER, ORDERS, observed(1L), 0L),
                                                 new NodeFsmInput.ObservedPut(PEER, ORDERS, observed(2L), 77L),
                                                 new NodeFsmInput.ObservedPut(SELF, ORDERS, observed(1L), 0L),
                                                 new NodeFsmInput.ObservedRemove(PEER, ORDERS));
        }

        /// Delta 7 (CTO ruling 9f854db8b): the wiring's routes read the writer's token through the node's admission seam, never a source of
        /// their own. Red when an `ObservedPut` routed through the wiring does not carry the seam's (distinctive) token for the writer.
        @Test
        void observedRows_throughTheWiring_carryTheAdmissionSeamsToken() {
            var rig = Rig.throughTheWiring(AdmissionSeam.admissionSeam(node -> node.equals(PEER)
                                                                               ? 0x5EA4L
                                                                               : 0L,
                                                                       _ -> 0L));

            rig.put(SliceObservedKey.sliceObservedKey(PEER, ORDERS), observed(1L));

            assertThat(rig.node).extracting(Delivered::input).containsExactly(new NodeFsmInput.ObservedPut(PEER, ORDERS, observed(1L), 0x5EA4L));
        }

        @Test
        void targetsAndRoutings_reachTheNodeFsm_putAndRemove() {
            var rig = new Rig();
            var version = ORDERS.version();
            var other = Version.version("2.0.0").unwrap();

            rig.put(AetherKey.SliceTargetKey.sliceTargetKey(ORDERS.base()), SliceTargetValue.sliceTargetValue(version, 3, 1, TARGET_OWNER));
            rig.remove(AetherKey.SliceTargetKey.sliceTargetKey(ORDERS.base()));
            rig.put(AetherKey.VersionRoutingKey.versionRoutingKey(ORDERS.base()), VersionRoutingValue.versionRoutingValue(version, other));
            rig.remove(AetherKey.VersionRoutingKey.versionRoutingKey(ORDERS.base()));

            assertThat(rig.node).extracting(Delivered::input)
                                .containsExactly(new NodeFsmInput.TargetPut(ORDERS.base(), version),
                                                 new NodeFsmInput.TargetRemove(ORDERS.base()),
                                                 new NodeFsmInput.RoutingPut(ORDERS.base(), version, other),
                                                 new NodeFsmInput.RoutingRemove(ORDERS.base()));
        }
    }

    // -- obligation 1: the stamp is read synchronously, inside the dispatch --------------------------------------------------
    @Nested
    class SynchronousStamp {
        /// Every notification of a batch carries the batch's slot, read on the dispatching thread.
        @Test
        void everyNotification_carriesThe_slotOfItsBatch_readInsideTheDispatch() {
            var rig = new Rig();

            rig.put(SliceObservedKey.sliceObservedKey(SELF, ORDERS), observed(1L));
            rig.put(SliceObservedKey.sliceObservedKey(SELF, ORDERS), observed(2L));
            rig.put(SliceObservedKey.sliceObservedKey(SELF, ORDERS), observed(3L));

            assertThat(rig.node).extracting(Delivered::revision).containsExactly(1L, 2L, 3L);
            assertThat(rig.node).extracting(Delivered::replay).containsOnly(false);
        }

        /// Obligation 1, every route: the cluster puts and removes of every family, the committed leader, and the node routes all read the slot AND
        /// the replay flag inside the dispatch. The flag is set on the committing thread, as the store sets it for a replayed notification; a route that
        /// read either value after a hop would deliver `0` / `false` here.
        @Test
        void everyRoute_readsTheSlotAndTheReplayFlag_insideTheDispatch() {
            var replaying = ThreadLocal.withInitial(() -> Boolean.FALSE);
            var rig = new Rig(read -> read, replaying::get);

            replaying.set(true);
            samples().values().forEach(key -> rig.put(key, HARMLESS));
            samples().values().forEach(rig::remove);
            rig.putLeader(new LeaderValue(SELF, 9L));
            rig.put(SliceDesiredKey.sliceDesiredKey(SELF, ORDERS), desired());
            rig.put(SliceObservedKey.sliceObservedKey(PEER, ORDERS), observed(1L));
            rig.remove(SliceDesiredKey.sliceDesiredKey(SELF, ORDERS));
            rig.remove(SliceObservedKey.sliceObservedKey(PEER, ORDERS));

            assertThat(rig.cluster).as("cluster inputs delivered").hasSizeGreaterThan(30);
            assertThat(rig.node).as("node inputs delivered").hasSizeGreaterThanOrEqualTo(4);
            assertThat(rig.cluster).extracting(Delivered::revision).as("cluster slots").allMatch(revision -> revision > 0L);
            assertThat(rig.node).extracting(Delivered::revision).as("node slots").allMatch(revision -> revision > 0L);
            assertThat(rig.cluster).extracting(Delivered::replay).as("cluster replay flags").containsOnly(true);
            assertThat(rig.node).extracting(Delivered::replay).as("node replay flags").containsOnly(true);
        }

        /// MT: a handler that moves the stamp read to another thread reads the dispatch-scoped stamp outside the dispatch, which is `0`. The
        /// positive control of the test below: it shows the zero a hop would produce.
        @Test
        void aHop_readsZero_outsideTheDispatch() {
            var rig = new Rig((UnaryOperator<Supplier<Long>>) read -> () -> hopped(read));

            rig.put(SliceObservedKey.sliceObservedKey(SELF, ORDERS), observed(1L));

            assertThat(rig.node).extracting(Delivered::revision).containsExactly(0L);
        }

        private Long hopped(Supplier<Long> read) {
            var holder = new Long[1];
            var thread = Thread.ofPlatform().start(() -> holder[0] = read.get());

            try {
                thread.join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }

            return holder[0];
        }
    }

    /// Lane L7a: the core's one node-side holder is fed by this node's committed `NodeRecordKey` puts as `NodeApplyRecord`.
    @Nested
    class NodeRecords {
        /// Must-fail: this node's record reaches the holder; another node's does not (`m.to = n`), and a remove applies
        /// nothing (the model has no node action for a removed record).
        @Test
        void ownRecordPuts_reachTheHolder_peerRecordsAndRemovesDoNot() {
            var rig = new Rig();

            rig.put(AetherKey.NodeRecordKey.nodeRecordKey(PEER), nodeRecord(3L, NodePhase.ACTIVE, Option.none()));
            assertThat(rig.holder.nodeSide().applied().ep()).as("another node's record").isZero();

            rig.put(AetherKey.NodeRecordKey.nodeRecordKey(SELF), nodeRecord(2L, NodePhase.ACTIVE, Option.none()));
            var applied = rig.holder.nodeSide();

            assertThat(applied.applied().ep()).isEqualTo(2L);
            assertThat(applied.applied().phase().map(Enum::name)).isEqualTo(Option.some("ACTIVE"));

            rig.remove(AetherKey.NodeRecordKey.nodeRecordKey(SELF));
            assertThat(rig.holder.nodeSide()).as("a removed record").isEqualTo(applied);
            assertThat(rig.cluster).as("the cluster routes still see every record").hasSize(3);
        }

        /// Must-fail: a snapshot install replays the committed record as a replay-flagged put, and the route applies it (the
        /// FSM interpreters drop replay-flagged inputs; the holder must not, or a node that installed a snapshot never
        /// learns its own record).
        @Test
        void aReplayedRecord_isApplied() {
            var rig = new Rig(read -> read, () -> true);

            rig.put(AetherKey.NodeRecordKey.nodeRecordKey(SELF), nodeRecord(4L, NodePhase.ACTIVE, Option.none()));

            assertThat(rig.holder.nodeSide().applied().ep()).isEqualTo(4L);
        }

        /// Design-out pin: a record that does not project (a community record carries a `communityId`) is not a record of
        /// the model and leaves the holder unchanged; a later projectable one still applies.
        @Test
        void anUnprojectableRecord_leavesTheHolderUnchanged() {
            var rig = new Rig();

            rig.put(AetherKey.NodeRecordKey.nodeRecordKey(SELF), nodeRecord(2L, NodePhase.ACTIVE, Option.some(CommunityId.communityId("c1"))));
            assertThat(rig.holder.nodeSide()).isEqualTo(NodeSide.nodeSide(SELF, MembershipSlice.GLOBAL_RING));

            rig.put(AetherKey.NodeRecordKey.nodeRecordKey(SELF), nodeRecord(3L, NodePhase.ACTIVE, Option.none()));
            assertThat(rig.holder.nodeSide().applied().ep()).isEqualTo(3L);
        }

        private static NodeRecordValue nodeRecord(long epoch, NodePhase phase, Option<CommunityId> community) {
            return NodeRecordValue.nodeRecordValue(epoch,
                                                   phase,
                                                   NodeRecordRole.CORE,
                                                   community,
                                                   Option.none(),
                                                   Option.none(),
                                                   Option.some(BootToken.bootToken(0xB1L)),
                                                   Option.none(),
                                                   Option.none(),
                                                   Option.none(),
                                                   0L,
                                                   0,
                                                   Option.none());
        }
    }
}
