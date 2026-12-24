// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.backup;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.pragmatica.aether.node.NodeCodecs;
import org.pragmatica.aether.node.backup.KvBackupServiceTest.ManualScheduler;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ClusterIncarnationKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ConfigKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.EncryptionMarkerKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.Streams.LandingMarkKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.Streams.PartitionMetaKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ClusterIncarnationValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ConfigValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.EncryptionMarkerValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.LandingMarkValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.PartitionEpochStart;
import org.pragmatica.aether.slice.kvstore.AetherValue.Streams.PartitionMetaValue;
import org.pragmatica.aether.slice.kvstore.BackupEntryCodec;
import org.pragmatica.aether.slice.kvstore.StorageId;
import org.pragmatica.aether.slice.stream.OwnerEpoch;
import org.pragmatica.aether.slice.stream.PresentTerm;
import org.pragmatica.aether.slice.stream.StreamUid;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValuePut;
import org.pragmatica.cluster.state.kvstore.LeaderKey;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.leader.LeaderNotification;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.FrameworkCodecs;
import org.pragmatica.serialization.SliceCodec;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.pragmatica.aether.node.backup.GitFixtures.bareRemote;
import static org.pragmatica.aether.node.backup.GitFixtures.git;
import static org.assertj.core.api.Assertions.assertThat;


/// The leader marks how far the metadata of a partition has landed in the remote backup (#2981).
///
/// Invariant 1: a mark is written only after the remote holds the state it names. Enforcer: the two calls of `KvBackupService#landed`.
/// Invariant 2: a mark carries the term and the revision of the landed state, not of the committed one. Enforcer: `KvBackupService#landed`.
/// Invariant 3: a mark whose commit failed is written later without another landing. Enforcer: `KvBackupService#retryMarksLater`.
///
/// Nothing writes `PartitionMetaValue` in production yet; these tests commit it through the applier as a leader transaction.
class KvBackupLandingMarkTest {
    private static final SliceCodec NODE_CODEC = NodeCodecs.nodeCodecs(FrameworkCodecs.frameworkCodecs());
    private static final BackupEntryCodec CODEC = BackupEntryCodec.backupEntryCodec(NODE_CODEC);

    private static final KvBackupService.Timing TIMING = KvBackupService.Timing.timing(500, 5_000, 1_000, 8_000, 3_000);

    private static final String LINEAGE = "01K4ZT9Q6W3X8Y2B7C5D1E0F9G";
    private static final String INCARNATION_ID = "01K4ZT9Q6W3X8Y2B7C5D1INST0";
    private static final String OTHER_ID = "01K4ZT9Q6W3X8Y2B7C5D1OTHR0";
    private static final NodeId SELF = NodeId.nodeId("node-1").unwrap();
    private static final NodeId OTHER = NodeId.nodeId("node-2").unwrap();
    private static final StreamUid UID = StreamUid.streamUid(11L, 22L);
    private static final StorageId A = StorageId.storageId("00000000-0000-0000-0000-00000000000a").unwrap();
    private static final StorageId B = StorageId.storageId("00000000-0000-0000-0000-00000000000b").unwrap();

    private static final ClusterIncarnationValue FIRST = ClusterIncarnationValue.clusterIncarnationValue(LINEAGE,
                                                                                                         1,
                                                                                                         INCARNATION_ID);

    private static final ClusterIncarnationValue SECOND = ClusterIncarnationValue.clusterIncarnationValue(LINEAGE,
                                                                                                          2,
                                                                                                          OTHER_ID);

    private static final long TERM = PresentTerm.termOf(FIRST).unwrap();
    private static final long NEXT_TERM = PresentTerm.termOf(SECOND).unwrap();

    @TempDir
    Path temp;

    private final ManualScheduler scheduler = new ManualScheduler();
    private final List<Map<LandingMarkKey, LandingMarkValue>> batches = new ArrayList<>();
    private KVStore<AetherKey, AetherValue> kvStore;
    private String remote;
    private long slot;

    @BeforeEach
    void setUp() {
        kvStore = new KVStore<>(MessageRouter.mutable(), NODE_CODEC, NODE_CODEC);
        remote = bareRemote(temp.resolve("remote.git"));
        commitLeader(SELF);
        apply(new KVCommand.Put<>(ClusterIncarnationKey.clusterIncarnationKey(), FIRST));
    }

    @Test
    void aConfirmedPush_marksEveryStartedPartition_inOneBatch() {
        commitMeta(0, started(TERM, 7));
        commitMeta(1, started(TERM, 3));
        leader(Option.some(remote), this::applyToStore);
        assertThat(mark(0)).isEqualTo(marked(TERM, 7));
        assertThat(mark(1)).isEqualTo(marked(TERM, 3));
        assertThat(batches).hasSize(1);
    }

    @Test
    void withoutARemote_neitherALocalCommitNorAnUnchangedState_marks() {
        commitMeta(0, started(TERM, 7));
        var service = leader(Option.none(), this::applyToStore);

        assertThat(git(temp.resolve("local"),
                       "rev-list",
                       "--count",
                       "HEAD").strip()).as("the state was committed locally")
                  .isEqualTo("1");
        flushUnchanged(service);
        assertThat(batches).isEmpty();
        assertThat(mark(0)).isEqualTo(Option.none());
    }

    @Test
    void anUnreachableRemote_marksOnlyAfterThePushThatRecovers() {
        commitMeta(0, started(TERM, 7));
        var late = temp.resolve("late.git");

        remote = late.toString();
        leader(Option.some(remote), this::applyToStore);
        assertThat(batches).isEmpty();
        bareRemote(late);
        scheduler.advance(60_000);
        assertThat(mark(0)).isEqualTo(marked(TERM, 7));
        assertThat(remoteCommits()).isEqualTo(1);
    }

    /// The remote answers reads and refuses the push, so the attempt gets as far as the push and fails there.
    @Test
    void aRefusedPush_marksOnlyAfterThePushThatLands() {
        commitMeta(0, started(TERM, 7));
        var attempted = temp.resolve("push.attempted");
        var hook = Path.of(remote).resolve("hooks").resolve("pre-receive");

        install(hook, "#!/bin/sh\ntouch '" + attempted + "'\nexit 1\n");
        leader(Option.some(remote), this::applyToStore);
        assertThat(attempted).as("the remote was asked to take the push").exists();
        assertThat(batches).isEmpty();
        assertThat(mark(0)).isEqualTo(Option.none());
        remove(hook);
        scheduler.advance(60_000);
        assertThat(mark(0)).isEqualTo(marked(TERM, 7));
        assertThat(remoteCommits()).isEqualTo(1);
    }

    @Test
    void anUnchangedStateWithARemote_isALanding() {
        commitMeta(0, started(TERM, 7));
        var service = leader(Option.some(remote), _ -> Promise.unitPromise());

        assertThat(batches).hasSize(1);
        flushUnchanged(service);
        assertThat(remoteCommits()).isEqualTo(1);
        assertThat(batches).as("the mark is still missing").hasSize(2);
        assertThat(batches.getLast()).isEqualTo(batches.getFirst());
    }

    @Test
    void theMark_namesTheRevisionThatLanded_notTheOneCommittedSince() {
        commitMeta(0, started(TERM, 7));
        encrypted();
        leaderWithChangeAfterPush(() -> commitMeta(0, grown(TERM, 8)));
        assertThat(kvStore.get(metaKey(0))).isEqualTo(Option.some(grown(TERM, 8)));
        assertThat(mark(0)).isEqualTo(marked(TERM, 7));
    }

    @Test
    void aLandedStateWithoutTheStart_doesNotMarkAPartitionStartedSince() {
        encrypted();
        leaderWithChangeAfterPush(() -> commitMeta(0, started(TERM, 7)));
        assertThat(remoteCommits()).isEqualTo(1);
        assertThat(kvStore.get(metaKey(0)).isPresent()).isTrue();
        assertThat(mark(0)).isEqualTo(Option.none());
    }

    @Test
    void aFailedBatch_isCommittedAgain_withoutAnotherPush() {
        commitMeta(0, started(TERM, 7));
        leader(Option.some(remote), failingFirst(this::applyToStore));
        assertThat(mark(0)).isEqualTo(Option.none());
        scheduler.advance(TIMING.initialRetryMillis());
        assertThat(mark(0)).isEqualTo(marked(TERM, 7));
        assertThat(remoteCommits()).isEqualTo(1);
        assertThat(batches).hasSize(2);
    }

    /// #4259: the flush of an orderly stop may land after the router's quiesce, when its marks cannot be committed any more. Nothing waits for them: the
    /// flush ends as landed (no warning) and the stop completes, with the commit still open. The worker is a real thread, as in production.
    @Test
    void aStopFlush_whoseMarksNeverSettle_completesWithoutAWarning() {
        var deadline = TimeSpan.timeSpan(30).seconds();
        var warnings = new ArrayList<BackupWarning>();
        var unsettled = Promise.<Unit> promise();
        var worker = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon(true).factory());
        var service = KvBackupService.kvBackupService(kvStore,
                                                      CODEC,
                                                      repository("local", Option.some(remote)),
                                                      (task, delay) -> worker.schedule(task,
                                                                                       delay,
                                                                                       TimeUnit.MILLISECONDS),
                                                      scheduler::now,
                                                      warnings::add,
                                                      TIMING,
                                                      worker::shutdownNow,
                                                      _ -> Promise.unitPromise(),
                                                      marks -> recorded(marks, _ -> unsettled));

        commitMeta(0, started(TERM, 7));
        var stopped = service.stopFlushed(deadline, deadline, KvBackupService.Replica.FULL)
                             .await(TimeSpan.timeSpan(90).seconds());

        assertThat(batches).as("control: the stop's flush landed and asked for the mark").hasSize(1);
        assertThat(unsettled.isResolved()).as("control: the mark is still open").isFalse();
        assertThat(stopped.isSuccess()).isTrue();
        assertThat(warnings).as("the open mark did not hold the flush to its deadline").isEmpty();
        assertThat(remoteCommits()).isEqualTo(1);
    }

    @Test
    void aRefusedBatch_isCommittedAgain_onceItsLeaderIsTheCommittedOne() {
        commitMeta(0, started(TERM, 7));
        commitLeader(OTHER);
        leader(Option.some(remote), this::applyToStore);
        assertThat(mark(0)).isEqualTo(Option.none());
        commitLeader(SELF);
        scheduler.advance(TIMING.initialRetryMillis());
        assertThat(mark(0)).isEqualTo(marked(TERM, 7));
    }

    @Test
    void aTransactionTheApplierRefuses_isAFailedCommit() {
        commitMeta(0, started(TERM, 7));
        var writer = LandingMarkWriter.landingMarkWriter(SELF, kvStore, this::refusedByANewLeader);

        assertThat(writer.commit(Map.of(markKey(0), LandingMarkValue.landingMarkValue(TERM, 7))).await().isFailure()).isTrue();
        assertThat(mark(0)).isEqualTo(Option.none());
    }

    @Test
    void aPartitionRemovedSinceTheLanding_doesNotHoldBackTheOthers() {
        commitMeta(0, started(TERM, 7));
        commitMeta(1, started(TERM, 3));
        leader(Option.some(remote), failingFirst(this::applyToStore));
        transact(metaKey(0), Option.none());
        scheduler.advance(TIMING.initialRetryMillis());
        assertThat(mark(0)).isEqualTo(Option.none());
        assertThat(mark(1)).isEqualTo(marked(TERM, 3));
    }

    @Test
    void aNewLeader_marksWhatItsPredecessorDidNot_overAnUnchangedHead() {
        commitMeta(0, started(TERM, 7));
        var predecessor = leader(Option.some(remote),
                                 _ -> Causes.cause("commit lost").promise());

        predecessor.onLeaderChange(LeaderNotification.leaderChange(Option.some(OTHER), false));
        commitLeader(OTHER);
        leader("second",
               Option.some(remote),
               LandingMarkWriter.landingMarkWriter(OTHER, kvStore, this::applyCommands)::commit,
               _ -> Promise.unitPromise());
        assertThat(remoteCommits()).isEqualTo(1);
        assertThat(mark(0)).isEqualTo(marked(TERM, 7));
    }

    @Test
    void aStartOfAnOlderTerm_isNotMarked_andAMarkOfAnOlderTermIsReplaced() {
        commitMeta(0, started(TERM, 7));
        commitMeta(1, started(TERM, 3));
        var service = leader(Option.some(remote), this::applyToStore);

        assertThat(mark(0)).isEqualTo(marked(TERM, 7));
        replaceMeta(0, started(NEXT_TERM, 2));
        apply(new KVCommand.Remove<>(ClusterIncarnationKey.clusterIncarnationKey()));
        put(service, ClusterIncarnationKey.clusterIncarnationKey(), SECOND);
        scheduler.advance(TIMING.quietMillis());
        assertThat(mark(0)).isEqualTo(marked(NEXT_TERM, 2));
        assertThat(mark(1)).as("no start of the new term").isEqualTo(marked(TERM, 3));
    }

    @Test
    void aHigherRevisionInTheSameTerm_isMarkedOnRequest_andOnlyOnceItLanded() {
        commitMeta(0, started(TERM, 7));
        var service = leader(Option.some(remote), this::applyToStore);

        commitMeta(0, grown(TERM, 8));
        assertThat(service.markLanded(markKey(0)).await().unwrap()).as("revision 8 has not landed")
                  .isEqualTo(LandingMarkValue.landingMarkValue(TERM, 7));
        put(service, ConfigKey.forKey("a"), ConfigValue.configValue("a", "1"));
        scheduler.advance(TIMING.quietMillis());
        assertThat(remoteCommits()).isEqualTo(2);
        assertThat(mark(0)).as("a landing alone does not raise it").isEqualTo(marked(TERM, 7));
        assertThat(service.markLanded(markKey(0)).await().unwrap()).isEqualTo(LandingMarkValue.landingMarkValue(TERM, 8));
        assertThat(mark(0)).isEqualTo(marked(TERM, 8));
    }

    @Test
    void aRequest_forAPartitionWithoutALandedStart_fails_andMarksNothing() {
        var service = leader(Option.some(remote), this::applyToStore);

        commitMeta(0, started(TERM, 7));
        assertThat(service.markLanded(markKey(0)).await().isFailure()).isTrue();
        assertThat(mark(0)).isEqualTo(Option.none());
    }

    @Test
    void aNewLeadership_forgetsTheEarlierLanding_soARequestFails() {
        commitMeta(0, started(TERM, 7));
        var service = leader(Option.some(remote), this::applyToStore);

        assertThat(mark(0)).isEqualTo(marked(TERM, 7));
        service.onLeaderChange(LeaderNotification.leaderChange(Option.some(OTHER), false));
        assertThat(new File(remote).renameTo(temp.resolve("gone.git").toFile())).as("the remote is gone").isTrue();
        service.onLeaderChange(LeaderNotification.leaderChange(Option.some(SELF), true));
        scheduler.advance(TIMING.quietMillis());
        assertThat(service.markLanded(markKey(0)).await().isFailure()).isTrue();
    }

    @Test
    void aHeadOfAnotherLineage_marksNothing() {
        assertNothingMarkedBehind(ClusterIncarnationValue.clusterIncarnationValue("01K4ZT9Q6W3X8Y2B7C5D1FFFFF",
                                                                                  1,
                                                                                  OTHER_ID),
                                  1);
    }

    @Test
    void aHeadOfAnotherClusterInTheSameIncarnation_marksNothing() {
        assertNothingMarkedBehind(ClusterIncarnationValue.clusterIncarnationValue(LINEAGE, 1, OTHER_ID), 1);
    }

    @Test
    void aHeadAheadOfThisState_marksNothing() {
        assertNothingMarkedBehind(FIRST, 1_000);
    }

    private void assertNothingMarkedBehind(ClusterIncarnationValue head, long revision) {
        seedRemote(head, revision);
        commitMeta(0, started(TERM, 7));
        leader(Option.some(remote), this::applyToStore);
        assertThat(remoteCommits()).as("the head stayed").isEqualTo(1);
        assertThat(batches).isEmpty();
        assertThat(mark(0)).isEqualTo(Option.none());
    }

    private static void install(Path hook, String script) {
        Result.lift(() -> Files.writeString(hook, script)).unwrap();
        Result.lift(() -> Files.setPosixFilePermissions(hook, PosixFilePermissions.fromString("rwxr-xr-x"))).unwrap();
    }

    private static void remove(Path hook) {
        Result.lift(() -> Files.delete(hook)).unwrap();
    }

    private void seedRemote(ClusterIncarnationValue incarnation, long revision) {
        var seeder = repository("seeder", Option.some(remote));
        var document = CODEC.encode(revision,
                                    Map.of(ClusterIncarnationKey.clusterIncarnationKey(),
                                           incarnation))
                            .unwrap();

        seeder.prepare().unwrap();
        seeder.commit(document,
                      "kv backup lineage=" + incarnation.lineageId()
                     + " incarnation=" + incarnation.incarnation()
                     + " revision=" + revision)
              .unwrap();
        seeder.push().unwrap();
    }

    /// A leader whose store changes after its first push completed and before the landing is handled: the encryption-marker seam runs in between.
    private void leaderWithChangeAfterPush(Runnable change) {
        leader("local", Option.some(remote), this::applyToStore, _ -> changed(change));
    }

    private static Promise<Unit> changed(Runnable change) {
        change.run();

        return Promise.unitPromise();
    }

    private KvBackupService leader(Option<String> to, KvBackupService.LandingMarkCommitter committer) {
        return leader("local", to, committer, _ -> Promise.unitPromise());
    }

    /// A service that gained leadership and ran exactly the flush that follows.
    private KvBackupService leader(String directory,
                                   Option<String> to,
                                   KvBackupService.LandingMarkCommitter committer,
                                   KvBackupService.MarkerCoverageAttestor attestor) {
        var service = KvBackupService.kvBackupService(kvStore,
                                                      CODEC,
                                                      repository(directory, to),
                                                      scheduler,
                                                      scheduler::now,
                                                      _ -> {},
                                                      TIMING,
                                                      () -> {},
                                                      attestor,
                                                      marks -> recorded(marks, committer));

        service.onLeaderChange(LeaderNotification.leaderChange(Option.some(SELF), true));
        scheduler.advance(TIMING.quietMillis());

        return service;
    }

    private Promise<Unit> recorded(Map<LandingMarkKey, LandingMarkValue> marks,
                                   KvBackupService.LandingMarkCommitter committer) {
        if (!marks.isEmpty()) {
            batches.add(marks);
        }

        return committer.commit(marks);
    }

    private GitBackupRepository repository(String directory, Option<String> to) {
        return GitBackupRepository.gitBackupRepository(temp.resolve(directory),
                                                       to,
                                                       "backup",
                                                       TimeSpan.timeSpan(30).seconds());
    }

    private Promise<Unit> applyToStore(Map<LandingMarkKey, LandingMarkValue> marks) {
        return LandingMarkWriter.landingMarkWriter(SELF, kvStore, this::applyCommands).commit(marks);
    }

    private KvBackupService.LandingMarkCommitter failingFirst(KvBackupService.LandingMarkCommitter then) {
        return marks -> batches.size() == 1
                        ? Causes.cause("commit lost").promise()
                        : then.commit(marks);
    }

    private Promise<List<Object>> applyCommands(List<KVCommand<AetherKey>> commands) {
        return Promise.success(kvStore.processCommitted(kvStore.createBatch(commands), ++slot));
    }

    /// The leader changes after the transaction was built and before it is applied.
    private Promise<List<Object>> refusedByANewLeader(List<KVCommand<AetherKey>> commands) {
        commitLeader(OTHER);

        return applyCommands(commands);
    }

    /// A change and its reversal inside one quiet window: the flush finds the state it wrote last.
    private void flushUnchanged(KvBackupService service) {
        put(service, ConfigKey.forKey("a"), ConfigValue.configValue("a", "1"));
        apply(new KVCommand.Remove<>(ConfigKey.forKey("a")));
        scheduler.advance(TIMING.quietMillis());
    }

    /// Puts a marker in the state, so that the push that holds it runs the attestation seam. The key admits only a fenced write.
    private void encrypted() {
        var key = EncryptionMarkerKey.forNamespace("ns").unwrap();
        var value = EncryptionMarkerValue.encryptionMarkerValue(true);

        apply(KVCommand.FencedWrite.fencedWrite(List.of(new KVCommand.Put<AetherKey, AetherValue>(key, value))));
        assertThat(kvStore.get(key)).as("the applier admitted the marker").isEqualTo(Option.some(value));
    }

    private void put(KvBackupService service, AetherKey key, AetherValue value) {
        var old = kvStore.get(key);
        var put = new KVCommand.Put<AetherKey, AetherValue>(key, value);

        apply(put);
        service.onValuePut(new ValuePut<>(put, old));
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private void commitLeader(NodeId node) {
        kvStore.processCommitted(kvStore.createBatch((List) List.of(new KVCommand.Put<>(LeaderKey.INSTANCE,
                                                                                        LeaderValue.leaderValue(node,
                                                                                                                slot + 1)))),
                                 ++slot);
    }

    private void apply(KVCommand<AetherKey> command) {
        kvStore.processCommitted(kvStore.createBatch(List.of(command)),
                                 ++slot);
    }

    private void commitMeta(int partition, PartitionMetaValue value) {
        transact(metaKey(partition), Option.some(value));
        assertThat(kvStore.get(metaKey(partition))).as("the applier admitted the metadata")
                  .isEqualTo(Option.some(value));
    }

    /// Metadata created again under a new epoch; the mark of the old one stays.
    private void replaceMeta(int partition, PartitionMetaValue value) {
        transact(metaKey(partition), Option.none());
        commitMeta(partition, value);
    }

    private void transact(AetherKey key, Option<AetherValue> replacement) {
        var authority = kvStore.getTyped(LeaderKey.INSTANCE, LeaderValue.class).unwrap();

        apply(new KVCommand.LeaderTransaction<AetherKey, AetherValue>(key,
                                                                      "test-" + slot,
                                                                      authority,
                                                                      List.of(),
                                                                      List.of(new KVCommand.Mutation<AetherKey, AetherValue>(key,
                                                                                                                             kvStore.get(key),
                                                                                                                             replacement))));
    }

    private static PartitionMetaValue started(long term, long revision) {
        return meta(term, Set.of(A), revision);
    }

    /// The step after [#started]: a second member in the ISR.
    private static PartitionMetaValue grown(long term, long revision) {
        return meta(term, Set.of(A, B), revision);
    }

    private static PartitionMetaValue meta(long term, Set<StorageId> isr, long revision) {
        var epoch = OwnerEpoch.ownerEpoch(term, 1).unwrap();

        return PartitionMetaValue.partitionMetaValue(A,
                                                     A,
                                                     epoch,
                                                     isr,
                                                     Set.of(A, B),
                                                     List.of(PartitionEpochStart.partitionEpochStart(epoch, 0L)),
                                                     Option.none(),
                                                     1,
                                                     revision);
    }

    private static PartitionMetaKey metaKey(int partition) {
        return PartitionMetaKey.partitionMetaKey(UID, partition).unwrap();
    }

    private static LandingMarkKey markKey(int partition) {
        return LandingMarkKey.landingMarkKey(UID, partition).unwrap();
    }

    private Option<AetherValue> mark(int partition) {
        return kvStore.get(markKey(partition));
    }

    private static Option<AetherValue> marked(long term, long revision) {
        return Option.some(LandingMarkValue.landingMarkValue(term, revision));
    }

    private int remoteCommits() {
        return Integer.parseInt(git(Path.of(remote), "rev-list", "--count", "backup").strip());
    }
}
