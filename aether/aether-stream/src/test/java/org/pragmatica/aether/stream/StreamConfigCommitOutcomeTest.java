// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import org.pragmatica.aether.slice.ConsistencyMode;
import org.pragmatica.aether.slice.ReplicationFactors;
import org.pragmatica.aether.slice.ReplicationFactorsError.ChangedOnLiveResource;
import org.pragmatica.aether.slice.RetentionPolicy;
import org.pragmatica.aether.slice.StreamConfig;
import org.pragmatica.aether.slice.StreamDeclaration;
import org.pragmatica.aether.slice.TruncationDeclaration;
import org.pragmatica.aether.slice.TruncationPolicy;
import org.pragmatica.aether.slice.fence.OwnershipEpochHighWater;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.StreamConfigKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.StreamConfigValue;
import org.pragmatica.aether.stream.replication.ReplicationManager;
import org.pragmatica.cluster.node.ClusterNode;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValuePut;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValueRemove;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.topology.TopologyManager;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;
import org.pragmatica.storage.AppendLog;

import io.netty.buffer.ByteBuf;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import static org.pragmatica.aether.stream.StreamPartitionManager.streamPartitionManager;
import static org.assertj.core.api.Assertions.assertThat;


/// #3564: whatever two creates of one stream race, the committed config is one that the node holding the stream and a node
/// that first sees it from the KV store both enforce, and the create whose settings lost is told so. Every commit goes
/// through a real [KVStore], whose applier decides.
@Timeout(60)
class StreamConfigCommitOutcomeTest {
    private static final String STREAM = "orders";
    private static final StreamConfigKey KEY = StreamConfigKey.streamConfigKey(STREAM);
    private static final ReplicationFactors COMMITTED = new ReplicationFactors(3, 2);
    private static final ReplicationFactors LOWER = new ReplicationFactors(3, 1);
    private static final ReplicationFactors HIGHER = new ReplicationFactors(5, 3);

    @TempDir
    Path walDir;

    private final List<StreamPartitionManager> listening = new CopyOnWriteArrayList<>();
    private final List<StreamPartitionManager> opened = new ArrayList<>();
    private KVStore<AetherKey, AetherValue> store;
    private LateNode node;
    private StreamPartitionManager manager;

    @BeforeEach
    void setUp() {
        var router = MessageRouter.mutable();

        store = new KVStore<>(router, NO_SERIALIZER, NO_DESERIALIZER);
        routeNotifications(router);
        node = new LateNode(store);
        manager = opened(streamPartitionManager(Long.MAX_VALUE, node));
        listening.add(manager);
    }

    @AfterEach
    void tearDown() {
        opened.forEach(StreamPartitionManager::close);
    }

    /// P1 race (a): the first create times out, its `Put` commits just before the retry's, and the retry carries other factors.
    @Test
    void retryAfterATimeout_withOtherFactors_declared_isRefusedByName_andTheFirstConfigStands() {
        for (var factors : List.of(LOWER, HIGHER)) {
            var first = timedOutCreate();

            assertThat(causeOf(manager.createDeclaredStream(config(factors)))).isEqualTo(new ChangedOnLiveResource("stream '" + STREAM
                                                                                                                  + "'",
                                                                                                                   COMMITTED,
                                                                                                                   factors));
            assertEveryNodeEnforces(first);
            manager.destroyStream(STREAM);
            assertThat(store.get(KEY).isEmpty()).as("fixture: destroyed between the rounds").isTrue();
        }
    }

    @Test
    void retryAfterATimeout_withOtherFactors_undeclared_isTheAlreadyExistsAnswer_withAWarn() {
        var lines = new CopyOnWriteArrayList<String>();
        var detach = LogCapture.warningsOf(StreamPartitionManager.class, lines);

        try {
            var first = timedOutCreate();

            assertThat(causeOf(manager.createStream(config(LOWER)))).isEqualTo(StreamError.General.STREAM_ALREADY_EXISTS);
            assertEveryNodeEnforces(first);
            assertThat(lines).anyMatch(line -> line.contains(STREAM) && line.contains("NOT applied"));
        } finally {
            detach.run();
        }
    }

    @Test
    void retryAfterATimeout_withOtherFactors_onThePublishPath_keepsTheFirstConfig_withAWarn() {
        var lines = new CopyOnWriteArrayList<String>();
        var detach = LogCapture.warningsOf(StreamPartitionManager.class, lines);

        try {
            var first = timedOutCreate();

            assertThat(manager.ensureStreamMaterialized(config(LOWER)).isSuccess()).as("the publish goes on into the committed stream")
                      .isTrue();
            assertEveryNodeEnforces(first);
            assertThat(lines).anyMatch(line -> line.contains(STREAM) && line.contains("NOT applied"));
        } finally {
            detach.run();
        }
    }

    /// The pair of the refusals: a retry that changes only what may change commits, and is adopted.
    @Test
    void retryAfterATimeout_withALargerRetention_commits_andIsAdopted() {
        var first = timedOutCreate();

        assertThat(causeOf(manager.createDeclaredStream(config(COMMITTED, 5_000)))).isEqualTo(StreamError.General.STREAM_ALREADY_EXISTS);
        assertThat(committed().retention().maxCount()).isEqualTo(5_000);
        assertThat(committed().incarnation()).isEqualTo(first.incarnation());
        assertEveryNodeEnforces(committed());
    }

    /// The hole of the adoption rule: the first create's `Put` is lost for good, so the retry's factors are the first committed
    /// ones of the life. The holder built the stream from the first proposal and must take them, as every other node does.
    @Test
    void retryAfterALostProposal_withOtherFactors_commits_andTheHolderTakesThem() {
        for (var factors : List.of(LOWER, HIGHER)) {
            var proposal = lostCreate();

            assertThat(causeOf(manager.createDeclaredStream(config(factors)))).isEqualTo(StreamError.General.STREAM_ALREADY_EXISTS);
            assertEveryNodeEnforces(proposal.withReplication(factors));
            assertThat(manager.confirmationFactorFor(STREAM)).isEqualTo(factors.confirmationFactor());
            manager.destroyStream(STREAM);
            assertThat(store.get(KEY).isEmpty()).as("fixture: destroyed between the rounds").isTrue();
        }
    }

    /// The announcer asks before the config is applied: over a proposal the answer is the committed factor, and there is no
    /// committed config yet that the incoming one could fail to change.
    @Test
    void overAProposal_theCommittedFactorIsPredicted_andNothingCommittedIsEnforcedYet() {
        for (var factors : List.of(LOWER, HIGHER)) {
            var incoming = lostCreate().withReplication(factors);

            assertThat(manager.confirmationFactorAfter(incoming)).as("predicted")
                      .isEqualTo(factors.confirmationFactor());
            assertThat(manager.enforcedCommittedConfig(STREAM)).as("a proposal").isEqualTo(Option.none());
            manager.onStreamConfigPut(putOf(incoming));
            assertThat(manager.confirmationFactorFor(STREAM)).as("enforced").isEqualTo(factors.confirmationFactor());
            assertThat(manager.enforcedCommittedConfig(STREAM)).as("committed").isEqualTo(Option.some(incoming));
            manager.destroyStream(STREAM);
        }
    }

    /// The consistency mode may change on an existing stream, so the holder takes it as a fresh node does: a holder that kept
    /// EVENTUAL would accept a write that every other node refuses.
    @Test
    void committedStream_offeredAnotherConsistencyMode_takesIt_onEveryNode() {
        assertThat(manager.createDeclaredStream(config(COMMITTED)).isSuccess()).as("fixture: created").isTrue();
        var eventual = committed();
        var strong = withConsistency(eventual, ConsistencyMode.STRONG);

        commit(strong);
        assertEveryNodeEnforces(strong);
        assertThat(causeOf(manager.ensureWritableConsistency(STREAM))).isEqualTo(StreamError.General.CONSENSUS_PATH_UNAVAILABLE);
        commit(eventual);
        assertEveryNodeEnforces(eventual);
        assertThat(manager.ensureWritableConsistency(STREAM).isSuccess()).as("writable again").isTrue();
    }

    /// A committed stream offered other factors, past every check of the manager: the applier keeps the committed config, and
    /// the holder asked directly gives the same answer.
    @Test
    void committedStream_offeredOtherFactors_keepsItsOwn_onEveryNode() {
        assertThat(manager.createDeclaredStream(config(COMMITTED)).isSuccess()).as("fixture: created").isTrue();
        var life = committed();

        for (var factors : List.of(LOWER, HIGHER)) {
            var offered = life.withReplication(factors);

            commit(offered);
            assertEveryNodeEnforces(life);
            assertThat(manager.confirmationFactorAfter(offered)).as("predicted")
                      .isEqualTo(COMMITTED.confirmationFactor());
            manager.onStreamConfigPut(putOf(offered));
            assertThat(manager.enforcedConfig(STREAM)).as("the holder alone").isEqualTo(Option.some(life));
        }
    }

    /// P1 race (b): two nodes declare one stream with different factors, and neither has seen the other's commit.
    @Test
    void secondManager_withOtherFactors_isRefusedByName_andAdoptsTheCommittedLife() {
        assertThat(manager.createDeclaredStream(config(COMMITTED)).isSuccess()).as("fixture: the first declaration commits")
                  .isTrue();
        var first = committed();

        for (var factors : List.of(LOWER, HIGHER)) {
            var second = opened(streamPartitionManager(Long.MAX_VALUE, new LateNode(store)));

            assertThat(causeOf(second.createDeclaredStream(config(factors)))).isEqualTo(new ChangedOnLiveResource("stream '" + STREAM
                                                                                                                 + "'",
                                                                                                                  COMMITTED,
                                                                                                                  factors));
            second.onStreamConfigPut(putOf(first));
            assertThat(second.enforcedConfig(STREAM)).isEqualTo(Option.some(first));
        }

        assertEveryNodeEnforces(first);
    }

    @Test
    void secondManager_withAnotherPartitionCount_isRefusedByName() {
        manager.createDeclaredStream(config(COMMITTED));
        var second = opened(streamPartitionManager(Long.MAX_VALUE, new LateNode(store)));

        assertThat(causeOf(second.createDeclaredStream(config(COMMITTED).withPartitions(2)))).isEqualTo(new StreamError.ImmutableKeyChanged(STREAM,
                                                                                                                                            "partitions",
                                                                                                                                            "1",
                                                                                                                                            "2"));
    }

    /// One setting fixed for a stream's life, declared differently: with the committed row applied the declared create is
    /// refused before it proposes, with the row not applied the KV applier's answer refuses it. Both name the setting.
    @Test
    void declaredCreate_overTheAppliedRow_withAnotherFixedSetting_isRefusedByName() {
        for (var setting : FixedSetting.values()) {
            manager.createDeclaredStream(config(COMMITTED));
            var second = opened(streamPartitionManager(Long.MAX_VALUE, new LateNode(store)));

            second.onStreamConfigPut(putOf(committed()));
            assertRefusedNaming(second.createDeclaredStream(setting.changed(config(COMMITTED))),
                                setting);
            manager.destroyStream(STREAM);
            assertThat(store.get(KEY).isEmpty()).as("fixture: destroyed between the rounds").isTrue();
        }
    }

    @Test
    void declaredCreate_racingTheRow_withAnotherFixedSetting_isRefusedByName() {
        for (var setting : FixedSetting.values()) {
            manager.createDeclaredStream(config(COMMITTED));
            var second = opened(streamPartitionManager(Long.MAX_VALUE, new LateNode(store)));

            assertRefusedNaming(second.createDeclaredStream(setting.changed(config(COMMITTED))),
                                setting);
            manager.destroyStream(STREAM);
            assertThat(store.get(KEY).isEmpty()).as("fixture: destroyed between the rounds").isTrue();
        }
    }

    @Test
    void declaredCreate_overTheAppliedRow_withAnotherRetention_isAdmitted() {
        manager.createDeclaredStream(config(COMMITTED));
        var second = opened(streamPartitionManager(Long.MAX_VALUE, new LateNode(store)));

        second.onStreamConfigPut(putOf(committed()));
        assertThat(StreamCreateOutcome.tolerateAlreadyExists(second.createDeclaredStream(config(COMMITTED, 2_000))).isSuccess()).isTrue();
    }

    /// A slice's publisher or consumer binding routes by the committed partition count (#3263), so a declaration that
    /// names another count, and nothing else, is not refused: neither over the applied row nor when it raced it.
    @Test
    void bindingCreate_overTheAppliedRow_withAnotherPartitionCount_routesByTheCommittedCount() {
        manager.createDeclaredStream(config(COMMITTED));
        var second = opened(streamPartitionManager(Long.MAX_VALUE, new LateNode(store)));

        second.onStreamConfigPut(putOf(committed()));
        assertBindingRoutesByTheCommittedCount(second);
    }

    @Test
    void bindingCreate_racingTheRow_withAnotherPartitionCount_routesByTheCommittedCount() {
        manager.createDeclaredStream(config(COMMITTED));
        var second = opened(streamPartitionManager(Long.MAX_VALUE, new LateNode(store)));

        assertBindingRoutesByTheCommittedCount(second);
    }

    @Test
    void bindingCreate_overTheAppliedRow_withAnotherFixedSettingAndCount_isRefusedNamingTheSetting() {
        for (var setting : FixedSetting.besidesPartitions()) {
            manager.createDeclaredStream(config(COMMITTED));
            var second = opened(streamPartitionManager(Long.MAX_VALUE, new LateNode(store)));

            second.onStreamConfigPut(putOf(committed()));
            assertRefusedNaming(StreamCreateOutcome.ensureExists(second,
                                                                 setting.changed(config(COMMITTED).withPartitions(2))),
                                setting);
            manager.destroyStream(STREAM);
            assertThat(store.get(KEY).isEmpty()).as("fixture: destroyed between the rounds").isTrue();
        }
    }

    @Test
    void bindingCreate_racingTheRow_withAnotherFixedSettingAndCount_isRefusedNamingTheSetting() {
        for (var setting : FixedSetting.besidesPartitions()) {
            manager.createDeclaredStream(config(COMMITTED));
            var second = opened(streamPartitionManager(Long.MAX_VALUE, new LateNode(store)));

            assertRefusedNaming(StreamCreateOutcome.ensureExists(second,
                                                                 setting.changed(config(COMMITTED).withPartitions(2))),
                                setting);
            manager.destroyStream(STREAM);
            assertThat(store.get(KEY).isEmpty()).as("fixture: destroyed between the rounds").isTrue();
        }
    }

    /// With the committed count only the other setting differs, and that binding is refused by name all the same.
    @Test
    void bindingCreate_racingTheRow_withAnotherFixedSettingAndTheCommittedCount_isRefusedNamingTheSetting() {
        for (var setting : FixedSetting.besidesPartitions()) {
            manager.createDeclaredStream(config(COMMITTED));
            var second = opened(streamPartitionManager(Long.MAX_VALUE, new LateNode(store)));

            assertRefusedNaming(StreamCreateOutcome.ensureExists(second, setting.changed(config(COMMITTED))),
                                setting);
            manager.destroyStream(STREAM);
            assertThat(store.get(KEY).isEmpty()).as("fixture: destroyed between the rounds").isTrue();
        }
    }

    @Test
    void bindingCreate_racingTheRow_withOtherFactorsAndTheCommittedCount_isRefusedByName() {
        for (var factors : List.of(LOWER, HIGHER)) {
            manager.createDeclaredStream(config(COMMITTED));
            var second = opened(streamPartitionManager(Long.MAX_VALUE, new LateNode(store)));

            assertThat(causeOf(StreamCreateOutcome.ensureExists(second, config(factors)))).isEqualTo(new ChangedOnLiveResource("stream '" + STREAM
                                                                                                                              + "'",
                                                                                                                               COMMITTED,
                                                                                                                               factors));
            manager.destroyStream(STREAM);
            assertThat(store.get(KEY).isEmpty()).as("fixture: destroyed between the rounds").isTrue();
        }
    }

    @Test
    void bindingCreate_withOtherFactorsAndCount_isRefusedByName_appliedAndRaced() {
        for (var applied : List.of(true, false)) {
            for (var factors : List.of(LOWER, HIGHER)) {
                manager.createDeclaredStream(config(COMMITTED));
                var second = opened(streamPartitionManager(Long.MAX_VALUE, new LateNode(store)));

                if (applied) {
                    second.onStreamConfigPut(putOf(committed()));
                }

                assertThat(causeOf(StreamCreateOutcome.ensureExists(second, config(factors).withPartitions(2)))).isEqualTo(new ChangedOnLiveResource("stream '" + STREAM
                                                                                                                                                    + "'",
                                                                                                                                                     COMMITTED,
                                                                                                                                                     factors));
                manager.destroyStream(STREAM);
                assertThat(store.get(KEY).isEmpty()).as("fixture: destroyed between the rounds").isTrue();
            }
        }
    }

    private void assertBindingRoutesByTheCommittedCount(StreamPartitionManager node) {
        var declared = config(COMMITTED).withPartitions(2);
        var outcome = StreamCreateOutcome.ensureExists(node, declared);

        assertThat(outcome.isSuccess()).as(outcome.toString()).isTrue();
        // The committed row's notification, as the node's applier delivers it: a raced create has not had it from this
        // fixture, and its own ring of the declared count gives way to the committed life.
        node.onStreamConfigPut(putOf(committed()));
        assertThat(node.enforcedCommittedConfig(STREAM).map(StreamConfig::partitions)).isEqualTo(Option.some(1));
        assertThat(StreamPublisherFactory.routedPartitions(node, declared).unwrap()).isEqualTo(1);
        assertThat(committed().partitions()).isEqualTo(1);
    }

    private void assertRefusedNaming(Result<Unit> outcome, FixedSetting setting) {
        assertThat(causeOf(outcome)).isInstanceOfSatisfying(StreamError.ImmutableKeyChanged.class,
                                                            refusal -> assertThat(refusal.key()).as(setting.name())
                                                                                 .isEqualTo(setting.key));
    }

    @Test
    void secondManager_withTheSameSettings_isTheAlreadyExistsAnswer() {
        manager.createDeclaredStream(config(COMMITTED));
        var second = opened(streamPartitionManager(Long.MAX_VALUE, new LateNode(store)));

        assertThat(causeOf(second.createDeclaredStream(config(COMMITTED)))).isEqualTo(StreamError.General.STREAM_ALREADY_EXISTS);
    }

    /// Stale re-adoption: a create reads the applied config, a newer one is applied, and only then does the create reconcile.
    @Test
    void create_overtakenByANewerConfig_keepsTheNewerOne() {
        var follower = managerWithNoEntryFor(config(COMMITTED, 9_000).withIncarnation(7L));
        var newer = config(COMMITTED, 2_000).withIncarnation(7L);

        follower.adoptionGateForTest(_ -> follower.onStreamConfigPut(putOf(newer)));
        assertThat(causeOf(follower.createStream(config(COMMITTED)))).isEqualTo(StreamError.General.STREAM_ALREADY_EXISTS);
        assertThat(follower.enforcedConfig(STREAM)).isEqualTo(Option.some(newer));
    }

    @Test
    void create_overtakenByTheRemovalOfTheStream_doesNotBringItBack() {
        var follower = managerWithNoEntryFor(config(COMMITTED).withIncarnation(7L));

        follower.adoptionGateForTest(_ -> follower.onStreamConfigRemove(new ValueRemove<>(new KVCommand.Remove<>(KEY),
                                                                                          Option.empty())));
        assertThat(causeOf(follower.createStream(config(COMMITTED)))).isEqualTo(new StreamError.StreamConfigNotYetVisible(STREAM));
        assertThat(follower.streamInfo(STREAM).isEmpty()).as("the destroyed stream is not hydrated again").isTrue();
    }

    /// The first create's `Put` is submitted, its answer never comes, and it commits right before the next submission.
    private StreamConfig timedOutCreate() {
        node.loseNextAnswer();
        assertThat(causeOf(manager.createDeclaredStream(config(COMMITTED)))).isEqualTo(StreamError.General.STREAM_CONFIG_COMMIT_FAILED);
        assertThat(store.get(KEY).isEmpty()).as("fixture: the first Put is still in flight").isTrue();

        return manager.enforcedConfig(STREAM)
                      .unwrap();
    }

    /// The first create's `Put` never reaches the cluster: the manager holds an uncommitted entry of its own life.
    private StreamConfig lostCreate() {
        node.loseNextCommand();
        assertThat(causeOf(manager.createDeclaredStream(config(COMMITTED)))).isEqualTo(StreamError.General.STREAM_CONFIG_COMMIT_FAILED);

        return manager.enforcedConfig(STREAM)
                      .unwrap();
    }

    /// Submits `config` as a peer without the manager's checks would.
    private void commit(StreamConfig config) {
        node.apply(List.of(new KVCommand.Put<>(KEY, StreamConfigValue.streamConfigValue(config))));
    }

    /// The committed config is `expected`; the node that holds the stream and a node that starts from the KV store enforce it.
    private void assertEveryNodeEnforces(StreamConfig expected) {
        var fresh = opened(streamPartitionManager(Long.MAX_VALUE, new LateNode(store)));

        fresh.onStreamConfigPut(putOf(committed()));
        assertThat(committed()).as("committed").isEqualTo(expected);
        assertThat(manager.enforcedConfig(STREAM)).as("the holder").isEqualTo(Option.some(expected));
        assertThat(fresh.enforcedConfig(STREAM)).as("a fresh node").isEqualTo(Option.some(expected));
    }

    /// A node that applied `applied` while its WAL could not be opened, so it holds the committed life without an entry.
    private StreamPartitionManager managerWithNoEntryFor(StreamConfig applied) {
        var refuseOnce = new AtomicBoolean(true);
        var directory = AppendLog.Opener.directory(walDir);
        AppendLog.Opener flaky = (name, promise) -> refuseOnce.getAndSet(false)
                                                    ? Causes.cause("WAL refused once").result()
                                                    : directory.open(name, promise);
        var follower = opened(streamPartitionManager(Long.MAX_VALUE,
                                                     EvictionListener.NOOP,
                                                     ReplicationManager.NONE,
                                                     new LateNode(store),
                                                     OwnershipEpochHighWater.ownershipEpochHighWater(store),
                                                     StreamOwnerEpochSource.zero(),
                                                     CommittedEpochStarts.NONE,
                                                     Option.some(flaky),
                                                     LastSealedOffsetSource.none(),
                                                     DurableSealedOffsetSource.none()));

        follower.onStreamConfigPut(putOf(applied));
        assertThat(follower.streamInfo(STREAM).isEmpty()).as("fixture: the refused WAL left no entry").isTrue();

        return follower;
    }

    private StreamPartitionManager opened(StreamPartitionManager created) {
        opened.add(created);

        return created;
    }

    private StreamConfig committed() {
        return store.getTyped(KEY, StreamConfigValue.class)
                    .map(StreamConfigValue::config)
                    .unwrap();
    }

    private static Cause causeOf(Result<Unit> outcome) {
        return outcome.fold(cause -> cause, _ -> Causes.cause("the create reported success"));
    }

    private static StreamConfig withConsistency(StreamConfig config, ConsistencyMode mode) {
        return new StreamConfig(config.name(),
                                config.partitions(),
                                config.retention(),
                                config.autoOffsetReset(),
                                config.maxEventSizeBytes(),
                                mode,
                                config.replicationFactor(),
                                config.confirmationFactor(),
                                config.compression(),
                                config.encryptionKeyId(),
                                config.incarnation(),
                                config.declaration());
    }

    private static ValuePut<StreamConfigKey, StreamConfigValue> putOf(StreamConfig config) {
        return new ValuePut<>(new KVCommand.Put<>(KEY, StreamConfigValue.streamConfigValue(config)), Option.none());
    }

    private static StreamConfig config(ReplicationFactors factors) {
        return config(factors, 1_000);
    }

    private static StreamConfig config(ReplicationFactors factors, long maxCount) {
        return StreamConfig.streamConfig(STREAM,
                                         1,
                                         RetentionPolicy.retentionPolicy(maxCount, 8L * 1024 * 1024, 600_000),
                                         "earliest")
                           .withReplication(factors);
    }

    private enum FixedSetting {
        PARTITIONS("partitions"),
        MAX_EVENT_SIZE("max_event_size"),
        ENCRYPTION_KEY("encryption_key_id"),
        TRUNCATION("[truncation]");
        private final String key;
        FixedSetting(String key) {
            this.key = key;
        }
        static List<FixedSetting> besidesPartitions() {
            return List.of(MAX_EVENT_SIZE, ENCRYPTION_KEY, TRUNCATION);
        }
        StreamConfig changed(StreamConfig config) {
            return switch (this) {
                case PARTITIONS -> config.withPartitions(2);
                case MAX_EVENT_SIZE -> resized(config, 2_048, config.encryptionKeyId());
                case ENCRYPTION_KEY -> resized(config, config.maxEventSizeBytes(), Option.some("another-key"));
                case TRUNCATION -> config.withDeclaration(truncatedUntilConsumed());
            };
        }
        private static StreamConfig resized(StreamConfig config, long maxEventSize, Option<String> encryptionKeyId) {
            return new StreamConfig(config.name(),
                                    config.partitions(),
                                    config.retention(),
                                    config.autoOffsetReset(),
                                    maxEventSize,
                                    config.consistencyMode(),
                                    config.replicationFactor(),
                                    config.confirmationFactor(),
                                    config.compression(),
                                    encryptionKeyId,
                                    config.incarnation(),
                                    config.declaration());
        }
        private static StreamDeclaration truncatedUntilConsumed() {
            var truncation = TruncationDeclaration.truncationDeclaration(Option.some(TruncationPolicy.UNTIL_CONSUMED),
                                                                         Option.none());

            return StreamDeclaration.streamDeclaration(Option.none(),
                                                       Option.some(truncation),
                                                       Option.none(),
                                                       Option.none());
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private void routeNotifications(MessageRouter.MutableRouter router) {
        Consumer<ValuePut<StreamConfigKey, StreamConfigValue>> put = event -> listening.forEach(each -> each.onStreamConfigPut(event));
        Consumer<ValueRemove<StreamConfigKey, StreamConfigValue>> remove = event -> listening.forEach(each -> each.onStreamConfigRemove(event));

        router.addRoute((Class) ValuePut.class, (Consumer) put);
        router.addRoute((Class) ValueRemove.class, (Consumer) remove);
    }

    private static final Serializer NO_SERIALIZER = new Serializer() {
        @Override
        public <T> void write(ByteBuf byteBuf, T object) {}
    };

    private static final Deserializer NO_DESERIALIZER = new Deserializer() {
        @Override
        public <T> T read(ByteBuf byteBuf) {
            throw new UnsupportedOperationException("unused");
        }
    };

    /// Commits into the shared store at once. A submission whose answer is lost fails to its caller and commits right before
    /// the next one, as a `Put` that outlived its caller's timeout does. A lost command fails to its caller and never commits.
    private static final class LateNode implements ClusterNode<KVCommand<AetherKey>> {
        private final KVStore<AetherKey, AetherValue> store;
        private final List<List<KVCommand<AetherKey>>> late = new ArrayList<>();
        private boolean loseNext;
        private boolean loseNextCommand;

        LateNode(KVStore<AetherKey, AetherValue> store) {
            this.store = store;
        }

        synchronized void loseNextAnswer() {
            loseNext = true;
        }

        synchronized void loseNextCommand() {
            loseNextCommand = true;
        }

        @SuppressWarnings("unchecked")
        @Override
        public synchronized <R> Promise<List<R>> apply(List<KVCommand<AetherKey>> commands) {
            if (loseNextCommand) {
                loseNextCommand = false;

                return Causes.cause("never submitted").promise();
            }

            if (loseNext) {
                loseNext = false;
                late.add(commands);

                return Causes.cause("no answer in time").promise();
            }

            late.forEach(this::commit);
            late.clear();

            return (Promise<List<R>>)(Promise<?>) Promise.success(commit(commands));
        }

        private List<Object> commit(List<KVCommand<AetherKey>> commands) {
            return store.<Object> process(store.createBatch(commands));
        }

        @Override
        public NodeId self() {
            return NodeId.nodeId("node-late").unwrap();
        }

        @Override
        public TopologyManager topologyManager() {
            throw new UnsupportedOperationException();
        }

        @Override
        public Promise<Unit> start() {
            return Promise.unitPromise();
        }

        @Override
        public Promise<Unit> stop() {
            return Promise.unitPromise();
        }
    }
}
