// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.stream;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.HashMap;
import java.util.concurrent.Delayed;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.pragmatica.aether.node.ClusterIncarnationRegistrar.RetryScheduler;
import org.pragmatica.aether.slice.ReplicationFactors;
import org.pragmatica.aether.slice.StreamConfig;
import org.pragmatica.aether.slice.StreamDeclaration;
import org.pragmatica.aether.slice.TruncationDeclaration;
import org.pragmatica.aether.slice.TruncationPolicy;
import org.pragmatica.aether.slice.kvstore.AetherKey.Streams.DeclaredLossKey;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.StreamConfigKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.Streams.StreamDefKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.Streams.StreamNameIndexKey;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.DeclaredLossValue;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.StreamConfigValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.StreamDefValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.StreamLifecycleState;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.StreamNameIndexValue;
import org.pragmatica.aether.slice.kvstore.StreamCatalog;
import org.pragmatica.aether.slice.stream.OwnerEpoch;
import org.pragmatica.aether.slice.stream.StreamAddress;
import org.pragmatica.aether.slice.stream.StreamUid;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.LeaderKey;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.leader.LeaderNotification;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.Deserializer;
import org.pragmatica.serialization.Serializer;
import org.pragmatica.utility.warning.OperatorWarning;
import org.pragmatica.utility.warning.OperatorWarningCode;

import io.netty.buffer.ByteBuf;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import static org.assertj.core.api.Assertions.assertThat;


/// The leader's writes of the stream catalog (#4470), against a real [KVStore] applier.
///
/// Invariant: whatever happened while no leader acted, the catalog ends up saying what the committed configurations say, and a stream created
/// again under a name has another uid. Enforcer: [StreamCatalogPlan] over the committed rows. The applier refuses some wrong writes as well, so
/// the tests about what must not be written look at what was SUBMITTED, not only at the stored rows.
class StreamCatalogWriterTest {
    private static final NodeId SELF = NodeId.nodeId("node-1").unwrap();
    private static final NodeId OTHER = NodeId.nodeId("node-2").unwrap();
    private static final String ORDERS = "shop:orders:1.0.0";
    private static final String ALIAS = "orders";
    private static final String ALIAS_ADDRESS = "default:orders:1.0.0";
    private static final long FIRST = 11L;
    private static final long SECOND = 12L;
    private static final StreamUid EARLIER_UID = StreamUid.streamUid(9L, 9L);

    private final List<KVCommand<AetherKey>> submitted = new ArrayList<>();
    private final List<OperatorWarning> warnings = new ArrayList<>();
    private final List<Runnable> scheduled = new ArrayList<>();
    private final List<TimeSpan> delays = new ArrayList<>();
    private final List<ScheduledFuture<?>> retries = new ArrayList<>();
    private final AtomicReference<Object> snapshotContent = new AtomicReference<>();
    private KVStore<AetherKey, AetherValue> kvStore;
    private long view;
    private long minted;
    private int sequence;

    @BeforeEach
    void setUp() {
        kvStore = emptyStore();
        commitLeader(SELF);
    }

    @Test
    void existingStreams_getTheirRows_whenALeaderIsElected() {
        putConfig(ORDERS, FIRST);
        putConfig(ALIAS, SECOND);
        lead(writer());
        assertThat(uidOf(ORDERS)).isNotEqualTo(uidOf(ALIAS));
        assertThat(definition(uidOf(ORDERS)).incarnation()).isEqualTo(FIRST);
        assertThat(definition(uidOf(ALIAS)).address()).isEqualTo(address(ALIAS_ADDRESS));
        assertThat(warnings).isEmpty();
        assertThat(scheduled).as("a written catalog is settled, not retried").isEmpty();
    }

    @Test
    void streamCreatedAgain_getsAnotherUid() {
        var writer = writer();

        lead(writer);
        create(writer, ORDERS, FIRST);
        var first = uidOf(ORDERS);

        delete(writer, ORDERS);
        assertNotResolved(ORDERS);
        assertThat(definition(first).state()).isEqualTo(StreamLifecycleState.TOMBSTONED);
        assertThat(kvStore.get(nameKey(ORDERS))).isEqualTo(Option.none());
        create(writer, ORDERS, SECOND);
        assertThat(uidOf(ORDERS)).isNotEqualTo(first);
        assertThat(definition(uidOf(ORDERS)).incarnation()).isEqualTo(SECOND);
        assertThat(definition(first).state()).isEqualTo(StreamLifecycleState.TOMBSTONED);
    }

    @Test
    void deleteAndCreate_missedDuringALeaderChange_endInAnotherUid() {
        var writer = writer();

        lead(writer);
        create(writer, ORDERS, FIRST);
        var first = uidOf(ORDERS);

        removeConfig(ORDERS);
        putConfig(ORDERS, SECOND);
        assertNotResolved(ORDERS);
        lead(writer());
        assertThat(uidOf(ORDERS)).isNotEqualTo(first);
        assertThat(definition(first).state()).isEqualTo(StreamLifecycleState.TOMBSTONED);
        assertThat(definition(uidOf(ORDERS)).incarnation()).isEqualTo(SECOND);
        assertThat(warnings).as("the name is still in use, nothing is reported as gone").isEmpty();
    }

    @Test
    void tombstonedDefinition_ofTheSameIncarnation_getsAnotherUid_withoutANameRow() {
        putConfig(ORDERS, FIRST);
        commitDefinition(ORDERS, FIRST);
        commitTombstone(ORDERS, FIRST, true);
        lead(writer());
        assertThat(uidOf(ORDERS)).isNotEqualTo(EARLIER_UID);
        assertThat(definition(EARLIER_UID).state()).isEqualTo(StreamLifecycleState.TOMBSTONED);
    }

    @Test
    void tombstonedDefinition_ofTheSameIncarnation_getsAnotherUid_whenTheNameStillNamesIt() {
        putConfig(ORDERS, FIRST);
        commitDefinition(ORDERS, FIRST);
        commitTombstone(ORDERS, FIRST, false);
        lead(writer());
        assertThat(uidOf(ORDERS)).isNotEqualTo(EARLIER_UID);
        assertThat(definition(uidOf(ORDERS)).state()).isEqualTo(StreamLifecycleState.ACTIVE);
    }

    @Test
    void incarnationZero_isAlarmed_andNothingIsWritten() {
        putConfig(ORDERS, StreamConfig.NO_INCARNATION);
        lead(writer());
        assertThat(submitted).isEmpty();
        assertThat(scheduled).isEmpty();
        assertWarned(OperatorWarningCode.STREAM_CATALOG_ENTRY_REFUSED, ORDERS, "no incarnation");
    }

    /// The name is configured, so the older entry is not retired either.
    @Test
    void incarnationZero_overAnOlderDefinition_isAlarmed_andNothingIsWritten() {
        commitDefinition(ORDERS, FIRST);
        putConfig(ORDERS, StreamConfig.NO_INCARNATION);
        lead(writer());
        assertThat(submitted).isEmpty();
        assertThat(definition(EARLIER_UID).state()).isEqualTo(StreamLifecycleState.ACTIVE);
        assertWarned(OperatorWarningCode.STREAM_CATALOG_ENTRY_REFUSED, ORDERS, "no incarnation");
    }

    @Test
    void missingConfiguration_endsNothing_beforeEveryCommittedRowIsApplied() {
        commitDefinition(ORDERS, FIRST);
        var barrier = Promise.<List<Object>> promise();

        lead(writer(commands -> heldNoop(commands, barrier)));
        assertThat(submitted).as("only the no-op is submitted").hasSize(1).allMatch(KVCommand.Noop.class::isInstance);
        assertThat(definition(EARLIER_UID).state()).isEqualTo(StreamLifecycleState.ACTIVE);
        putConfig(ORDERS, FIRST);
        complete(barrier);
        assertThat(submitted).as("the configuration was committed all along").hasSize(1);
        assertThat(uidOf(ORDERS)).isEqualTo(EARLIER_UID);
        assertThat(warnings).isEmpty();
    }

    @Test
    void missingConfiguration_endsTheStream_onceEveryCommittedRowIsApplied_andIsReported() {
        commitDefinition(ORDERS, FIRST);
        var barrier = Promise.<List<Object>> promise();

        lead(writer(commands -> heldNoop(commands, barrier)));
        assertThat(warnings).isEmpty();
        complete(barrier);
        assertThat(definition(EARLIER_UID).state()).isEqualTo(StreamLifecycleState.TOMBSTONED);
        assertThat(kvStore.get(nameKey(ORDERS))).isEqualTo(Option.none());
        assertWarned(OperatorWarningCode.STREAM_DEFINITION_RETIRED, ORDERS, ORDERS);
    }

    /// A bare alias and the full name mean one address: a configuration under either keeps the entry.
    @Test
    void entryOfAnAlias_isKept_whileTheAliasIsConfigured() {
        putConfig(ALIAS, FIRST);
        commitDefinition(ALIAS_ADDRESS, FIRST);
        lead(writer());
        assertThat(submitted).isEmpty();
        assertThat(uidOf(ALIAS)).isEqualTo(EARLIER_UID);
    }

    /// The configuration appears after the last read and before the transaction: the guards on the absent names refuse it.
    @Test
    void retirement_isRefused_whenTheAliasIsCreatedMeanwhile() {
        commitDefinition(ALIAS_ADDRESS, FIRST);
        lead(writer(beforeTheFirstTransaction(() -> putConfig(ALIAS, FIRST))));
        assertThat(uidOf(ALIAS)).isEqualTo(EARLIER_UID);
        assertThat(warnings).as("a refused retirement is not reported").isEmpty();
    }

    @Test
    void changedSettings_areCarriedOver_underTheSameUid() {
        var writer = writer();

        lead(writer);
        create(writer, ORDERS, FIRST);
        var uid = uidOf(ORDERS);
        var before = definition(uid);

        removeConfig(ORDERS);
        put(ORDERS,
            replicated(before.rf() + 2, before.cf() + 1),
            9_999L);
        writer.onStreamConfigChange();
        assertThat(uidOf(ORDERS)).isEqualTo(uid);
        assertThat(definition(uid).rf()).isEqualTo(before.rf() + 2);
        assertThat(definition(uid).cf()).isEqualTo(before.cf() + 1);
        assertThat(definition(uid).createdAtMs()).as("a republished configuration is not a new stream")
                  .isEqualTo(before.createdAtMs());
        assertThat(warnings).isEmpty();
    }

    /// A republish changes only the creation time of the configuration row.
    @Test
    void republishedConfiguration_writesNothing() {
        var writer = writer();

        lead(writer);
        create(writer, ORDERS, FIRST);
        submitted.clear();
        put(ORDERS, config(ORDERS, FIRST), 9_999L);
        writer.onStreamConfigChange();
        assertThat(submitted).isEmpty();
    }

    private static Stream<Arguments> refusedChanges() {
        var stored = config(ORDERS, FIRST);
        var untilConsumed = TruncationDeclaration.truncationDeclaration(Option.some(TruncationPolicy.UNTIL_CONSUMED),
                                                                        Option.none());

        return Stream.of(Arguments.of("partitions",
                                      stored.withPartitions(stored.partitions() + 1)),
                         Arguments.of("max event size",
                                      withFixed(stored, stored.maxEventSizeBytes() + 1, Option.none())),
                         Arguments.of("encryption key id",
                                      withFixed(stored, stored.maxEventSizeBytes(), Option.some("key-1"))),
                         Arguments.of("truncation",
                                      stored.withDeclaration(StreamDeclaration.streamDeclaration(Option.none(),
                                                                                                 Option.some(untilConsumed),
                                                                                                 Option.none(),
                                                                                                 Option.none()))));
    }

    private static StreamConfig withFixed(StreamConfig stored, long maxEventSizeBytes, Option<String> encryptionKeyId) {
        return StreamConfig.streamConfig(stored.name(),
                                         stored.partitions(),
                                         stored.retention(),
                                         stored.autoOffsetReset(),
                                         maxEventSizeBytes,
                                         stored.consistencyMode(),
                                         stored.replicationFactor(),
                                         stored.confirmationFactor(),
                                         stored.compression(),
                                         encryptionKeyId)
                           .withIncarnation(stored.incarnation());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("refusedChanges")
    void refusedSettings_areAlarmedOncePerLeadership_andTheEntryStays(String setting, StreamConfig changed) {
        var writer = writer();

        lead(writer);
        create(writer, ORDERS, FIRST);
        var before = definition(uidOf(ORDERS));

        removeConfig(ORDERS);
        put(ORDERS, changed, 77L);
        submitted.clear();
        writer.onStreamConfigChange();
        writer.onStreamConfigChange();
        assertThat(submitted).as("a changed %s is not submitted", setting).isEmpty();
        assertThat(definition(uidOf(ORDERS))).isEqualTo(before);
        assertWarned(OperatorWarningCode.STREAM_SETTINGS_CHANGE_REFUSED, ORDERS, "keeps the earlier settings");
        follow(writer);
        lead(writer);
        assertThat(warnings).as("a new leadership says it again").hasSize(2);
    }

    @Test
    void refusedSettings_areClosedByARecovery_onceTheConfigurationAsksForNoRefusedChange() {
        var writer = writer();

        lead(writer);
        create(writer, ORDERS, FIRST);
        var stored = config(ORDERS, FIRST);

        removeConfig(ORDERS);
        put(ORDERS,
            stored.withPartitions(stored.partitions() + 1),
            77L);
        writer.onStreamConfigChange();
        assertWarned(OperatorWarningCode.STREAM_SETTINGS_CHANGE_REFUSED, ORDERS, "keeps the earlier settings");
        warnings.clear();
        removeConfig(ORDERS);
        create(writer, ORDERS, FIRST);
        writer.onStreamConfigChange();
        assertWarned(OperatorWarningCode.STREAM_SETTINGS_CHANGE_SETTLED, ORDERS, "no refused change");
    }

    /// The reason changes first: the entry is still refused, so nothing is closed yet.
    @Test
    void refusedEntry_isClosedByARecovery_onceNothingRefusesIt() {
        var writer = writer();

        putConfig(ALIAS, StreamConfig.NO_INCARNATION);
        lead(writer);
        assertWarned(OperatorWarningCode.STREAM_CATALOG_ENTRY_REFUSED, ALIAS, "no incarnation");
        warnings.clear();
        create(writer, ALIAS_ADDRESS, SECOND);
        assertThat(warnings).isEmpty();
        removeConfig(ALIAS);
        create(writer, ALIAS, FIRST);
        assertWarned(OperatorWarningCode.STREAM_CATALOG_ENTRY_REFUSED, ALIAS, ALIAS_ADDRESS);
        warnings.clear();
        delete(writer, ALIAS);
        assertWarned(OperatorWarningCode.STREAM_CATALOG_ENTRY_ACCEPTED, ALIAS, "Nothing refuses");
    }

    /// Between the read and the write the stream is deleted and created again: the write for the earlier one must not land.
    @Test
    void lostRace_writesNothing_andTheNextPassReadsAgain() {
        putConfig(ORDERS, FIRST);
        lead(writer(beforeTheFirstTransaction(() -> {
            removeConfig(ORDERS);
            putConfig(ORDERS, SECOND);
        })));
        assertThat(definitions()).as("only the definition of the present stream exists").hasSize(1);
        assertThat(definition(uidOf(ORDERS)).incarnation()).isEqualTo(SECOND);
        assertThat(transactions()).hasSize(2);
    }

    /// The name row changes between the read and the write of changed settings: they are not carried over to the entry read.
    @Test
    void lostRaceOnTheNameRow_leavesTheReadDefinitionUnchanged() {
        var before = activeDefinition(ORDERS, FIRST);

        commitDefinition(ORDERS, FIRST);
        put(ORDERS,
            replicated(before.rf() + 2, before.cf() + 1),
            77L);
        lead(writer(beforeTheFirstTransaction(() -> removeNameRow(ORDERS))));
        assertThat(definition(EARLIER_UID)).isEqualTo(before);
        assertThat(uidOf(ORDERS)).isNotEqualTo(EARLIER_UID);
        assertThat(transactions()).hasSize(2);
    }

    /// The ended definition the name still points at changes between the read and the write of the new entry.
    @Test
    void lostRaceOnTheOldDefinition_writesNothing_andTheNextPassReadsAgain() {
        putConfig(ORDERS, FIRST);
        commitDefinition(ORDERS, FIRST);
        commitTombstone(ORDERS, FIRST, false);
        lead(writer(beforeTheFirstTransaction(() -> removeEndedDefinition(ORDERS, FIRST))));
        assertThat(transactions()).hasSize(2);
        assertThat(definitions()).as("the refused attempt wrote no definition").hasSize(1);
        assertThat(definition(uidOf(ORDERS)).state()).isEqualTo(StreamLifecycleState.ACTIVE);
    }

    @Test
    void definitionInAnUnknownState_isAlarmed_andNothingIsWritten_whenItsStreamIsConfigured() {
        commitDefinition(ORDERS, FIRST);
        installUnreadableDefinition(ORDERS, FIRST);
        putConfig(ORDERS, FIRST);
        lead(writer());
        assertThat(submitted).isEmpty();
        assertNameRowKept(ORDERS);
        assertWarned(OperatorWarningCode.STREAM_CATALOG_ENTRY_REFUSED, ORDERS, "not known to this version");
    }

    @Test
    void definitionInAnUnknownState_isLeftAlone_whenItsStreamIsNotConfigured() {
        commitDefinition(ORDERS, FIRST);
        installUnreadableDefinition(ORDERS, FIRST);
        lead(writer());
        assertThat(submitted).isEmpty();
        assertNameRowKept(ORDERS);
        assertThat(warnings).isEmpty();
    }

    @Test
    void writeThatStaysStuck_isWarnedOnceAtTheLongestBackoff_andClosedOnceItGoesThrough() {
        var broken = new AtomicBoolean(true);

        putConfig(ORDERS, FIRST);
        lead(writer(commands -> broken.get()
                                ? dropped(commands)
                                : applyToStore(commands)));
        fireRetries(5);
        assertThat(delays.getLast()).isLessThan(StreamCatalogWriter.MAX_BACKOFF);
        assertThat(warnings).isEmpty();
        fireLastRetry();
        assertThat(delays.getLast()).isEqualTo(StreamCatalogWriter.MAX_BACKOFF);
        assertWarned(OperatorWarningCode.STREAM_CATALOG_WRITE_STALLED, SELF.id(), "keeps retrying");
        fireRetries(2);
        assertThat(warnings).as("once per stall").hasSize(1);
        warnings.clear();
        broken.set(false);
        fireLastRetry();
        assertWarned(OperatorWarningCode.STREAM_CATALOG_WRITE_RESUMED, SELF.id(), "up to date again");
    }

    @Test
    void newLeadership_warnsOfItsOwnStall() {
        putConfig(ORDERS, FIRST);
        var writer = writer(this::dropped);

        lead(writer);
        fireRetries(6);
        follow(writer);
        lead(writer);
        fireRetries(6);
        assertThat(warnings).extracting(OperatorWarning::code)
                  .containsExactly(OperatorWarningCode.STREAM_CATALOG_WRITE_STALLED,
                                   OperatorWarningCode.STREAM_CATALOG_WRITE_STALLED);
    }

    @Test
    void stall_isNotClosedByAPassThatEndsAfterTheLeadership() {
        var broken = new AtomicBoolean(true);
        Promise<List<Object>> barrier = Promise.promise();

        commitDefinition(ORDERS, FIRST);
        var writer = writer(commands -> broken.get()
                                        ? Causes.cause("not quorate").promise()
                                        : heldNoop(commands, barrier));

        lead(writer);
        fireRetries(6);
        broken.set(false);
        fireLastRetry();
        follow(writer);
        complete(barrier);
        assertThat(warnings).extracting(OperatorWarning::code)
                  .containsExactly(OperatorWarningCode.STREAM_CATALOG_WRITE_STALLED);
    }

    @Test
    void leadershipNotCommitted_submitsNothing_andRetriesOnBackoff() {
        putConfig(ORDERS, FIRST);
        commitLeader(OTHER);
        lead(writer());
        assertThat(submitted).isEmpty();
        assertThat(delays).containsExactly(StreamCatalogWriter.INITIAL_BACKOFF);
        fireLastRetry();
        assertThat(delays).hasSize(2);
        assertThat(delays.getLast().nanos()).isEqualTo(StreamCatalogWriter.INITIAL_BACKOFF.nanos() * 2);
        commitLeader(SELF);
        fireLastRetry();
        assertThat(uidOf(ORDERS)).isNotNull();
        assertThat(scheduled).hasSize(2);
    }

    @Test
    void refusedTransactions_areRetriedOnBackoff_underANewTransactionId() {
        putConfig(ORDERS, FIRST);
        lead(writer(this::dropped));
        assertThat(scheduled).hasSize(1);
        fireLastRetry();
        assertThat(transactions()).hasSize(2);
        assertThat(transactions().stream().map(KVCommand.LeaderTransaction::transactionId).distinct()).hasSize(2);
    }

    @Test
    void failedSubmission_isRetriedOnBackoff() {
        putConfig(ORDERS, FIRST);
        lead(writer(_ -> Causes.cause("not quorate").promise()));
        assertThat(scheduled).hasSize(1);
        assertNotResolved(ORDERS);
    }

    @Test
    void changeDuringAPass_startsAnotherOne_afterIt() {
        var barrier = Promise.<List<Object>> promise();

        commitDefinition(ORDERS, FIRST);
        var writer = writer(commands -> heldNoop(commands, barrier));

        lead(writer);
        var held = submitted.size();

        create(writer, ALIAS, SECOND);
        assertThat(submitted).as("one pass at a time").hasSize(held);
        complete(barrier);
        assertThat(definition(uidOf(ALIAS)).incarnation()).isEqualTo(SECOND);
        assertThat(definition(EARLIER_UID).state()).isEqualTo(StreamLifecycleState.TOMBSTONED);
    }

    @Test
    void follower_submitsNothing_andWarnsNothing() {
        putConfig(ORDERS, FIRST);
        putConfig("No_Address", FIRST);
        var writer = writer();

        follow(writer);
        writer.onStreamConfigChange();
        assertThat(submitted).isEmpty();
        assertThat(warnings).isEmpty();
    }

    @Test
    void lostLeadership_stopsTheRetries() {
        putConfig(ORDERS, FIRST);
        var writer = writer(this::dropped);

        lead(writer);
        follow(writer);
        var before = submitted.size();

        fireLastRetry();
        assertThat(submitted).hasSize(before);
        assertThat(scheduled).hasSize(1);
    }

    /// The scheduler is shared by the whole process, so a timer nobody cancels outlives the node.
    @Test
    void stop_endsTheRetries_withoutALeaderChange() {
        putConfig(ORDERS, FIRST);
        var writer = writer(this::dropped);

        lead(writer);
        assertThat(scheduled).as("control: a retry is armed").hasSize(1);
        var before = submitted.size();

        writer.stop();
        assertThat(retries.getLast().isCancelled()).as("the armed retry is cancelled").isTrue();
        fireLastRetry();
        assertThat(submitted).as("a retry that was already firing submits nothing").hasSize(before);
        assertThat(scheduled).hasSize(1);
    }

    /// The timer fires before the call that arms it returns, so its handle is stored after it is spent.
    @Test
    void retryThatFiresWhileItIsArmed_doesNotStopTheNextOne() {
        putConfig(ORDERS, FIRST);
        lead(writer(this::dropped, this::firstFiresAtOnce));
        assertThat(transactions()).as("the retry ran a pass").hasSize(2);
        assertThat(scheduled).as("the pass of the spent retry arms the next one").hasSize(2);
    }

    /// The node that leads now raises these; this one would never close them.
    @Test
    void leadershipLostDuringTheNoop_endsThePass_withoutAnAlarmOrAWrite() {
        commitDefinition(ORDERS, FIRST);
        var barrier = Promise.<List<Object>> promise();
        var writer = writer(commands -> heldNoop(commands, barrier));

        lead(writer);
        assertThat(submitted).as("control: the pass waits for its no-op").hasSize(1);
        putConfig("No_Address", FIRST);
        follow(writer);
        complete(barrier);
        assertThat(warnings).isEmpty();
        assertThat(transactions()).isEmpty();
    }

    @Test
    void nameThatFitsNoAddress_isAlarmed_andTheOthersAreWritten() {
        putConfig("No_Address", FIRST);
        putConfig(ORDERS, SECOND);
        lead(writer());
        assertThat(definition(uidOf(ORDERS)).incarnation()).isEqualTo(SECOND);
        assertThat(definitions()).hasSize(1);
        assertWarned(OperatorWarningCode.STREAM_CATALOG_ENTRY_REFUSED, "No_Address", "no stream address");
    }

    @Test
    void twoNamesOfOneAddress_theFullNameIsTaken_whenNeitherHasTheEntry() {
        putConfig(ALIAS, FIRST);
        putConfig(ALIAS_ADDRESS, SECOND);
        lead(writer());
        assertThat(definition(uidOf(ALIAS_ADDRESS)).incarnation()).isEqualTo(SECOND);
        assertNotResolved(ALIAS);
        assertWarned(OperatorWarningCode.STREAM_CATALOG_ENTRY_REFUSED, ALIAS, ALIAS_ADDRESS);
    }

    @Test
    void twoNamesOfOneAddress_theOneWithTheEntryKeepsIt() {
        var writer = writer();

        lead(writer);
        create(writer, ALIAS, FIRST);
        var uid = uidOf(ALIAS);

        create(writer, ALIAS_ADDRESS, SECOND);
        assertThat(uidOf(ALIAS)).isEqualTo(uid);
        assertNotResolved(ALIAS_ADDRESS);
        assertWarned(OperatorWarningCode.STREAM_CATALOG_ENTRY_REFUSED, ALIAS_ADDRESS, "'" + ALIAS + "'");
    }

    /// Without the name that has the entry the other one ends it. The name comes back after the read and before the transaction, with the
    /// incarnation it had: a create from the configuration read before the delete.
    @Test
    void endOfAnEarlierStream_isRefused_whenItsOwnNameIsConfiguredAgainMeanwhile() {
        putConfig(ALIAS_ADDRESS, SECOND);
        commitDefinition(ALIAS_ADDRESS, FIRST);
        lead(writer(beforeTheFirstTransaction(() -> putConfig(ALIAS, FIRST))));
        assertThat(transactions()).as("control: the end of the earlier stream was submitted").isNotEmpty();
        assertThat(definition(EARLIER_UID).state()).isEqualTo(StreamLifecycleState.ACTIVE);
        assertThat(uidOf(ALIAS)).isEqualTo(EARLIER_UID);
        assertNotResolved(ALIAS_ADDRESS);
    }

    @Test
    void entryOfAnAlias_isNotWritten_whenTheFullNameIsConfiguredMeanwhile() {
        putConfig(ALIAS, FIRST);
        lead(writer(beforeTheFirstTransaction(() -> putConfig(ALIAS_ADDRESS, SECOND))));
        assertThat(definitions()).as("only the full name got a definition").hasSize(1);
        assertThat(definition(uidOf(ALIAS_ADDRESS)).incarnation()).isEqualTo(SECOND);
        assertNotResolved(ALIAS);
    }

    @Test
    void moreStreamsThanOneSubmissionTakes_areAllWritten() {
        var names = IntStream.rangeClosed(0, StreamCatalogWriter.MAX_STEPS)
                             .mapToObj(index -> "shop:orders-" + index + ":1.0.0")
                             .toList();

        names.forEach(name -> putConfig(name, FIRST));
        var sizes = new ArrayList<Integer>();

        lead(writer(commands -> {
            sizes.add(commands.size());

            return applyToStore(commands);
        }));
        assertThat(sizes).containsExactly(StreamCatalogWriter.MAX_STEPS, 1);
        assertThat(names).allSatisfy(name -> assertThat(uidOf(name)).isNotNull());
    }

    /// Also a record that commits after the end of its stream goes, in the next pass.
    @Test
    void deletedStream_losesItsRecordsOfDeclaredLosses_andNoOtherStreamDoes() {
        var writer = writer();

        lead(writer);
        create(writer, ORDERS, FIRST);
        create(writer, ALIAS, SECOND);
        var ended = uidOf(ORDERS);
        var kept = uidOf(ALIAS);

        commitLossRecords(lossRecord(ended, 0, 1L), lossRecord(ended, 0, 2L), lossRecord(ended, 1, 1L), lossRecord(kept, 0, 1L));
        writer.onStreamConfigChange();
        assertThat(lossRecords()).as("nothing is deleted yet").hasSize(4);
        delete(writer, ORDERS);
        assertThat(lossRecords()).containsExactly(lossRecord(kept, 0, 1L));
        assertThat(transactions().getLast().guards()).as("the removal expects the ended definition")
                  .isEqualTo(List.of(new KVCommand.ReadWitness<>(StreamDefKey.streamDefKey(ended), Option.some(definition(ended)))));
        commitLossRecords(lossRecord(ended, 1, 3L));
        writer.onStreamConfigChange();
        assertThat(lossRecords()).containsExactly(lossRecord(kept, 0, 1L));
        assertThat(scheduled).as("nothing is left to retry").isEmpty();
    }

    /// Every other row, the configuration included, is only read.
    @Test
    void transactions_writeDefinitionAndNameRowsOnly() {
        var writer = writer();

        lead(writer);
        create(writer, ORDERS, FIRST);
        delete(writer, ORDERS);
        create(writer, ORDERS, SECOND);
        assertThat(transactions()).hasSize(3);
        assertThat(transactions().stream()
                               .flatMap(transaction -> transaction.mutations()
                                                                  .stream())
                               .map(KVCommand.Mutation::key)).allMatch(key -> key instanceof StreamDefKey || key instanceof StreamNameIndexKey);
    }

    private StreamCatalogWriter writer() {
        return writer(this::applyToStore);
    }

    private StreamCatalogWriter writer(Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> applier) {
        return writer(applier, this::capture);
    }

    private StreamCatalogWriter writer(Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> applier,
                                       RetryScheduler scheduler) {
        return StreamCatalogWriter.streamCatalogWriter(SELF,
                                                       kvStore,
                                                       applier,
                                                       () -> StreamUid.streamUid(1L, ++minted),
                                                       warnings::add,
                                                       scheduler);
    }

    private static void lead(StreamCatalogWriter writer) {
        writer.onLeaderChange(LeaderNotification.leaderChange(Option.some(SELF), true));
    }

    private static void follow(StreamCatalogWriter writer) {
        writer.onLeaderChange(LeaderNotification.leaderChange(Option.some(OTHER), false));
    }

    private void create(StreamCatalogWriter writer, String name, long incarnation) {
        putConfig(name, incarnation);
        writer.onStreamConfigChange();
    }

    private void delete(StreamCatalogWriter writer, String name) {
        removeConfig(name);
        writer.onStreamConfigChange();
    }

    private Promise<List<Object>> applyToStore(List<KVCommand<AetherKey>> commands) {
        submitted.addAll(commands);

        return Promise.success(kvStore.process(kvStore.createBatch(commands)));
    }

    /// The no-op is answered by `barrier`, everything else at once.
    private Promise<List<Object>> heldNoop(List<KVCommand<AetherKey>> commands, Promise<List<Object>> barrier) {
        if (commands.getFirst() instanceof KVCommand.Noop<AetherKey>) {
            submitted.addAll(commands);

            return barrier;
        }

        return applyToStore(commands);
    }

    private static void complete(Promise<List<Object>> barrier) {
        barrier.succeed(List.of(Option.none()));
    }

    private Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> beforeTheFirstTransaction(Runnable change) {
        return commands -> {
            if (transactions().isEmpty() && commands.getFirst() instanceof KVCommand.LeaderTransaction<?, ?>) {
                change.run();
            }

            return applyToStore(commands);
        };
    }

    /// Completes without a result and without an effect.
    private Promise<List<Object>> dropped(List<KVCommand<AetherKey>> commands) {
        submitted.addAll(commands);

        return Promise.success(List.of());
    }

    private ScheduledFuture<?> capture(Runnable runnable, TimeSpan delay) {
        scheduled.add(runnable);
        delays.add(delay);
        retries.add(new NeverFires());

        return retries.getLast();
    }

    private ScheduledFuture<?> firstFiresAtOnce(Runnable runnable, TimeSpan delay) {
        var retry = capture(runnable, delay);

        if (retries.size() == 1) {
            runnable.run();
        }

        return retry;
    }

    private void fireLastRetry() {
        scheduled.getLast().run();
    }

    private void fireRetries(int times) {
        IntStream.range(0, times).forEach(_ -> fireLastRetry());
    }

    private void removeNameRow(String name) {
        commit(new KVCommand.Mutation<>(nameKey(name),
                                        Option.some(StreamNameIndexValue.streamNameIndexValue(EARLIER_UID)),
                                        Option.none()));
    }

    private void removeEndedDefinition(String name, long incarnation) {
        commit(new KVCommand.Mutation<>(StreamDefKey.streamDefKey(EARLIER_UID),
                                        Option.some(StreamCatalog.tombstoned(activeDefinition(name, incarnation))),
                                        Option.none()));
    }

    /// A state this version does not know reaches a store only inside a snapshot: no write of this version is admitted with it.
    private void installUnreadableDefinition(String name, long incarnation) {
        var active = activeDefinition(name, incarnation);
        var unreadable = StreamDefValue.streamDefValue(active.address(),
                                                       active.partitions(),
                                                       active.rf(),
                                                       active.cf(),
                                                       active.storageInstance(),
                                                       active.retention(),
                                                       StreamLifecycleState.UNKNOWN,
                                                       active.createdAtMs(),
                                                       active.incarnation(),
                                                       active.settings());
        var rows = new HashMap<AetherKey, AetherValue>(kvStore.snapshotWithRevision(_ -> true).entries());

        rows.put(StreamDefKey.streamDefKey(EARLIER_UID), unreadable);
        snapshotContent.set(rows);
        kvStore.restoreSnapshot(new byte[0]).unwrap();
        assertThat(definition(EARLIER_UID).state()).as("precondition: the snapshot installs")
                  .isEqualTo(StreamLifecycleState.UNKNOWN);
    }

    private void assertNameRowKept(String name) {
        assertThat(kvStore.get(nameKey(name))).isEqualTo(Option.some(StreamNameIndexValue.streamNameIndexValue(EARLIER_UID)));
    }

    private List<KVCommand.LeaderTransaction<?, ?>> transactions() {
        return submitted.stream()
                        .filter(KVCommand.LeaderTransaction.class::isInstance)
                        .<KVCommand.LeaderTransaction<?, ?>> map(KVCommand.LeaderTransaction.class::cast)
                        .toList();
    }

    private void assertWarned(OperatorWarningCode code, String subject, String text) {
        assertThat(warnings).hasSize(1);
        assertThat(warnings.getFirst().code()).isEqualTo(code);
        assertThat(warnings.getFirst().subject()).isEqualTo(subject);
        assertThat(warnings.getFirst().message()).contains(text);
    }

    private StreamUid uidOf(String configName) {
        return StreamCatalog.resolve(kvStore, configName).unwrap();
    }

    private void assertNotResolved(String configName) {
        assertThat(StreamCatalog.resolve(kvStore, configName).isFailure()).as("'%s' resolves", configName).isTrue();
    }

    private StreamDefValue definition(StreamUid uid) {
        return StreamCatalog.definition(StreamCatalog.rows(kvStore),
                                        uid)
                            .unwrap();
    }

    private List<AetherKey> definitions() {
        return StreamCatalog.rows(kvStore)
                            .keySet()
                            .stream()
                            .filter(StreamDefKey.class::isInstance)
                            .toList();
    }

    private static StreamAddress address(String name) {
        return StreamAddress.streamAddress(name).unwrap();
    }

    private static StreamNameIndexKey nameKey(String name) {
        return StreamNameIndexKey.streamNameIndexKey(address(name));
    }

    private static StreamConfig config(String name, long incarnation) {
        return StreamConfig.streamConfig(name).withIncarnation(incarnation);
    }

    private static StreamConfig replicated(int rf, int cf) {
        return config(ORDERS, FIRST).withReplication(ReplicationFactors.replicationFactors(rf, cf).unwrap());
    }

    private void putConfig(String name, long incarnation) {
        put(name, config(name, incarnation), 77L);
    }

    private void put(String name, StreamConfig config, long createdAt) {
        var value = StreamConfigValue.streamConfigValue(config, createdAt);

        process(new KVCommand.Put<>(StreamConfigKey.streamConfigKey(name), value));
        assertThat(kvStore.get(StreamConfigKey.streamConfigKey(name))).as("precondition: the config commits")
                  .isEqualTo(Option.some(value));
    }

    private void removeConfig(String name) {
        process(new KVCommand.Remove<>(StreamConfigKey.streamConfigKey(name)));
        assertThat(kvStore.get(StreamConfigKey.streamConfigKey(name))).as("precondition: the config is gone")
                  .isEqualTo(Option.none());
    }

    /// The rows of a stream as an earlier leader wrote them, not counted as submitted by the node under test.
    private static DeclaredLossKey lossRecord(StreamUid uid, int partition, long seq) {
        return DeclaredLossKey.declaredLossKey(uid, partition, OwnerEpoch.ownerEpoch(1L, seq).unwrap()).unwrap();
    }

    private void commitLossRecords(DeclaredLossKey... records) {
        for (var lossKey : records) {
            commit(new KVCommand.Mutation<>(lossKey, Option.none(), Option.some(DeclaredLossValue.declaredLossValue(0L, Set.of()))));
        }
    }

    private Set<AetherKey> lossRecords() {
        return kvStore.snapshotWithRevision(DeclaredLossKey.class::isInstance)
                      .entries()
                      .keySet();
    }

    private void commitDefinition(String name, long incarnation) {
        commit(new KVCommand.Mutation<>(StreamDefKey.streamDefKey(EARLIER_UID),
                                        Option.none(),
                                        Option.some(activeDefinition(name, incarnation))),
               new KVCommand.Mutation<>(nameKey(name),
                                        Option.none(),
                                        Option.some(StreamNameIndexValue.streamNameIndexValue(EARLIER_UID))));
    }

    private void commitTombstone(String name, long incarnation, boolean withTheName) {
        var active = activeDefinition(name, incarnation);
        var tombstone = new KVCommand.Mutation<AetherKey, AetherValue>(StreamDefKey.streamDefKey(EARLIER_UID),
                                                                       Option.some(active),
                                                                       Option.some(StreamCatalog.tombstoned(active)));

        if (withTheName) {
            commit(tombstone,
                   new KVCommand.Mutation<>(nameKey(name),
                                            Option.some(StreamNameIndexValue.streamNameIndexValue(EARLIER_UID)),
                                            Option.none()));
        } else {
            commit(tombstone);
        }
    }

    private static StreamDefValue activeDefinition(String name, long incarnation) {
        return StreamCatalog.activeDefinition(address(name), config(name, incarnation), "streams", 77L);
    }

    @SafeVarargs
    private void commit(KVCommand.Mutation<AetherKey, AetherValue>... mutations) {
        process(new KVCommand.LeaderTransaction<>(mutations[0].key(),
                                                  "tx-of-another-leader-" + sequence++,
                                                  kvStore.getTyped(LeaderKey.INSTANCE, LeaderValue.class).unwrap(),
                                                  List.of(),
                                                  List.of(mutations)));
        assertThat(kvStore.get(mutations[0].key())).as("precondition: the rows commit")
                  .isEqualTo(mutations[0].replacement());
    }

    private void process(KVCommand<AetherKey> command) {
        kvStore.process(kvStore.createBatch(List.of(command)));
    }

    /// A `LeaderKey` is not an `AetherKey`, so the batch is raw. Every leader has a later view than the one before.
    @SuppressWarnings({"unchecked", "rawtypes"})
    private void commitLeader(NodeId node) {
        var raw = (KVStore) kvStore;

        raw.process(raw.createBatch(List.of(new KVCommand.Put(LeaderKey.INSTANCE, LeaderValue.leaderValue(node, ++view)))));
        assertThat(kvStore.getTyped(LeaderKey.INSTANCE, LeaderValue.class).map(LeaderValue::leader)).as("precondition: the leader commits")
                  .isEqualTo(Option.some(node));
    }

    private KVStore<AetherKey, AetherValue> emptyStore() {
        return new KVStore<>(MessageRouter.mutable(),
                             new Serializer() {
                                 @Override
                                 public <T> void write(ByteBuf buffer, T value) {}
                             },
                             new Deserializer() {
                                 @Override
                                 @SuppressWarnings("unchecked")
                                 public <T> T read(ByteBuf buffer) {
                                     return (T) snapshotContent.get();
                                 }
                             });
    }

    /// A timer handle that only records whether it was cancelled.
    private static final class NeverFires extends FutureTask<Object> implements ScheduledFuture<Object> {
        private NeverFires() {
            super(() -> {},
                  "never");
        }

        @Override
        public long getDelay(TimeUnit unit) {
            return 0;
        }

        @Override
        public int compareTo(Delayed other) {
            return 0;
        }
    }
}
