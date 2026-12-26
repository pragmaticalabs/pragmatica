// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.backup;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.apache.logging.log4j.Level;
import org.pragmatica.aether.api.routes.ProblemResponses;
import org.pragmatica.aether.node.ClusterIncarnation;
import org.pragmatica.aether.node.NodeCodecs;
import org.pragmatica.aether.node.backup.BackupWarning.Code;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ClusterIncarnationKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ConfigKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.EncryptionMarkerCoveredKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.EncryptionMarkerKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.GossipKeyRotationKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ClusterIncarnationValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ConfigValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.EncryptionMarkerCoveredValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.EncryptionMarkerValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.GossipKeyRotationValue;
import org.pragmatica.aether.slice.kvstore.BackupEntryCodec;
import org.pragmatica.aether.slice.kvstore.BackupEntryCodec.BackupHeader;
import org.pragmatica.aether.slice.kvstore.ReplicaFilter;
import org.pragmatica.cluster.state.kvstore.FencedWriteOnly;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.LeaderKey;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValuePut;
import org.pragmatica.cluster.state.kvstore.KVStoreNotification.ValueRemove;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.leader.LeaderNotification;
import org.pragmatica.http.HttpError;
import org.pragmatica.http.HttpStatus;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.messaging.MessageRouter;
import org.pragmatica.serialization.FrameworkCodecs;
import org.pragmatica.serialization.SliceCodec;
import org.pragmatica.testlogging.LogCapture;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.aether.node.backup.GitFixtures.bareRemote;
import static org.pragmatica.aether.node.backup.GitFixtures.damagedDocument;
import static org.pragmatica.aether.node.backup.GitFixtures.git;

/// The change-triggered backup against a real KV applier, real git and bare remotes in temp
/// directories. Time and scheduling are manual, so debounce and retries are deterministic.
class KvBackupServiceTest {
    static final String INCARNATION_ID = "01K4ZT9Q6W3X8Y2B7C5D1INST0";
    private static final SliceCodec NODE_CODEC = NodeCodecs.nodeCodecs(FrameworkCodecs.frameworkCodecs());
    private static final BackupEntryCodec CODEC = BackupEntryCodec.backupEntryCodec(NODE_CODEC);
    private static final KvBackupService.Timing TIMING = KvBackupService.Timing.timing(500, 5_000, 1_000, 8_000, 3_000);
    private static final String LINEAGE = "01K4ZT9Q6W3X8Y2B7C5D1E0F9G";
    private static final NodeId LEADER_NODE = NodeId.nodeId("node-1").unwrap();

    @TempDir
    Path temp;

    @BeforeAll
    static void reportTheGitUnderTest() {
        System.out.println("GIT-UNDER-TEST " + GitFixtures.gitUnderTest());
    }

    private KVStore<AetherKey, AetherValue> kvStore;
    private final ManualScheduler scheduler = new ManualScheduler();
    private final List<BackupWarning> warnings = new ArrayList<>();
    private long slot;

    @BeforeEach
    @SuppressWarnings({"unchecked", "rawtypes"})
    void setUp() {
        kvStore = new KVStore<>(MessageRouter.mutable(), NODE_CODEC, NODE_CODEC);
        // The committed leader a declaration's leader transactions are authorized by.
        kvStore.processCommitted(kvStore.createBatch((List) List.of(new KVCommand.Put<>(LeaderKey.INSTANCE,
                                                                                       LeaderValue.leaderValue(LEADER_NODE, 1L)))),
                                 ++slot);
    }

    @Nested
    class Trigger {
        @Test
        void aBurstOfChanges_isOneCommit() {
            var remote = bareRemote(temp.resolve("remote.git"));
            var service = leaderService(Option.some(remote));

            for (int i = 0; i < 5; i++) {
                put(service, ConfigKey.forKey("key-" + i), ConfigValue.configValue("key-" + i, "v"));
            }

            scheduler.runUntilIdle();

            assertThat(commitCount(remote)).as("the leadership flush, then ONE commit for the burst")
                                           .isEqualTo(2);
            assertThat(remoteDocument(remote).entries()).hasSize(6);
        }

        @Test
        void anUnchangedState_isNoCommit() {
            var remote = bareRemote(temp.resolve("remote.git"));
            var service = leaderService(Option.some(remote));

            var value = ConfigValue.configValue("a", "1");

            put(service, ConfigKey.forKey("a"), value);
            scheduler.runUntilIdle();
            put(service, ConfigKey.forKey("a"), value);

            assertThat(scheduler.pending()).as("a Put that leaves the value unchanged does not even mark the backup dirty")
                                           .isZero();
            scheduler.runUntilIdle();

            assertThat(commitCount(remote)).isEqualTo(2);
        }

        /// A runtime key never marks the backup dirty, and even when a flush runs its revision bump
        /// alone is not a new backup.
        @Test
        void aRuntimeKeyChange_isNoCommit() {
            var remote = bareRemote(temp.resolve("remote.git"));
            var service = leaderService(Option.some(remote));

            put(service, ConfigKey.forKey("a"), ConfigValue.configValue("a", "1"));
            scheduler.runUntilIdle();
            put(service, GossipKeyRotationKey.gossipKeyRotationKey(), GossipKeyRotationValue.gossipKeyRotationValue(1, "k1"));

            assertThat(scheduler.pending()).isZero();
            assertThat(commitCount(remote)).isEqualTo(2);
        }

        /// An incarnation change is flushed at once — no debounce — so the new incarnation's first commit
        /// is the one that records it.
        @Test
        void anIncarnationChange_isFlushedImmediately() {
            var remote = bareRemote(temp.resolve("remote.git"));
            var service = leaderService(Option.some(remote));

            put(service, ClusterIncarnationKey.clusterIncarnationKey(), ClusterIncarnationValue.clusterIncarnationValue(LINEAGE, 2, INCARNATION_ID));
            scheduler.advance(0);

            assertThat(commitCount(remote)).as("flushed without waiting out the quiet period").isEqualTo(2);
            assertThat(remoteDocument(remote).header()
                                             .incarnation()).isEqualTo(2);
        }

        @Test
        void aRemove_isACommit() {
            var remote = bareRemote(temp.resolve("remote.git"));
            var service = leaderService(Option.some(remote));
            var key = ConfigKey.forKey("a");

            put(service, key, ConfigValue.configValue("a", "1"));
            scheduler.runUntilIdle();
            remove(service, key);
            scheduler.runUntilIdle();

            assertThat(commitCount(remote)).isEqualTo(3);
            assertThat(remoteDocument(remote).entries()).doesNotContainKey(key);
        }

        @Test
        void aContinuousStream_stillFlushesAtTheCap() {
            var remote = bareRemote(temp.resolve("remote.git"));
            var service = leaderService(Option.some(remote));

            for (int i = 0; i < 20; i++) {
                put(service, ConfigKey.forKey("k"), ConfigValue.configValue("k", "v" + i));
                scheduler.advance(400);
            }

            assertThat(commitCount(remote)).as("the leadership flush plus at least one capped flush of the stream")
                                           .isGreaterThanOrEqualTo(2);
        }
    }

    @Nested
    class Leadership {
        @Test
        void aFollower_neverCommits() {
            var remote = bareRemote(temp.resolve("remote.git"));
            var service = service(Option.some(remote));

            incarnation(1);
            put(service, ConfigKey.forKey("a"), ConfigValue.configValue("a", "1"));
            scheduler.runUntilIdle();

            assertThat(remoteBranchExists(remote)).isFalse();
            assertThat(temp.resolve("local").toFile().exists()).isFalse();
        }

        /// Gaining leadership flushes once even with nothing dirty: it closes any gap a predecessor left.
        @Test
        void gainingLeadership_flushesOnce() {
            var remote = bareRemote(temp.resolve("remote.git"));
            var service = service(Option.some(remote));

            incarnation(1);
            applyOnly(ConfigKey.forKey("a"), ConfigValue.configValue("a", "1"));
            service.onLeaderChange(leaderChange(true));
            scheduler.runUntilIdle();

            assertThat(commitCount(remote)).isEqualTo(1);
        }

        @Test
        void losingLeadership_stopsTheWorker() {
            var remote = bareRemote(temp.resolve("remote.git"));
            var service = leaderService(Option.some(remote));

            service.onLeaderChange(leaderChange(false));
            put(service, ConfigKey.forKey("a"), ConfigValue.configValue("a", "1"));
            scheduler.runUntilIdle();

            assertThat(commitCount(remote)).as("only the flush made while still leader")
                                           .isEqualTo(1);
        }

        /// A flush already scheduled when leadership is lost must not run: the new leader owns the backup.
        @Test
        void aPendingFlush_doesNotRun_afterLeadershipIsLost() {
            var remote = bareRemote(temp.resolve("remote.git"));
            var service = leaderService(Option.some(remote));

            put(service, ConfigKey.forKey("a"), ConfigValue.configValue("a", "1"));
            assertThat(scheduler.pending()).isEqualTo(1);
            service.onLeaderChange(leaderChange(false));
            scheduler.runUntilIdle();

            assertThat(commitCount(remote)).as("only the flush made while still leader")
                                           .isEqualTo(1);
        }

        @Test
        void beforeGenesis_nothingIsWritten_andTheFlushRetries() {
            var remote = bareRemote(temp.resolve("remote.git"));
            var service = service(Option.some(remote));

            service.onLeaderChange(leaderChange(true));
            scheduler.runUntilIdle(3);

            assertThat(remoteBranchExists(remote)).isFalse();
            incarnation(1);
            scheduler.runUntilIdle();
            assertThat(commitCount(remote)).isEqualTo(1);
        }
    }

    @Nested
    class Lineage {
        /// A brand-new remote is not gated: the first write establishes this cluster's lineage.
        @Test
        void anEmptyRemote_isWritten_andCarriesTheLineage() {
            var remote = bareRemote(temp.resolve("remote.git"));
            var service = leaderService(Option.some(remote));

            put(service, ConfigKey.forKey("a"), ConfigValue.configValue("a", "1"));
            scheduler.runUntilIdle();

            assertThat(remoteDocument(remote).header()).satisfies(header -> {
                assertThat(header.lineageId()).isEqualTo(LINEAGE);
                assertThat(header.incarnation()).isEqualTo(1);
            });
            assertThat(service.status()).isEqualTo(KvBackupService.Status.CURRENT);
        }

        @Test
        void aForeignLineageHead_isGated_andNamesTheOperatorCommand() {
            var remote = bareRemote(temp.resolve("remote.git"));

            seedRemote(remote, BackupHeader.backupHeader("another-cluster", 3, INCARNATION_ID, 40));
            var service = leaderService(Option.some(remote));

            put(service, ConfigKey.forKey("a"), ConfigValue.configValue("a", "1"));
            scheduler.runUntilIdle();

            assertThat(service.status()).isEqualTo(KvBackupService.Status.GATED);
            assertThat(remoteDocument(remote).header()
                                             .lineageId()).isEqualTo("another-cluster");
            assertThat(warnings).singleElement()
                                .satisfies(warning -> {
                                    assertThat(warning.code()).isEqualTo(Code.BACKUP_GATED);
                                    assertThat(warning.detail()).contains(KvBackupService.DECLARE_GENESIS_COMMAND)
                                                                .contains("another-cluster")
                                                                .contains(LINEAGE);
                                });
        }

        /// §6.4 shape: a node holding a divergent lineage at a HIGHER incarnation must not replace the
        /// backup on number order — only a declaration changes the remote's lineage.
        @Test
        void anotherLineageHead_isGated_evenWhenThisClusterHasTheHigherIncarnation() {
            var remote = bareRemote(temp.resolve("remote.git"));

            seedRemote(remote, BackupHeader.backupHeader("another-cluster", 1, INCARNATION_ID, 40));
            var service = leaderService(Option.some(remote), 2);

            put(service, ConfigKey.forKey("a"), ConfigValue.configValue("a", "1"));
            scheduler.runUntilIdle();

            assertThat(service.status()).isEqualTo(KvBackupService.Status.GATED);
            assertThat(commitCount(remote)).as("nothing written over the other lineage").isEqualTo(1);
            assertThat(remoteDocument(remote).header()
                                             .lineageId()).isEqualTo("another-cluster");
        }

        /// A declaration naming a different (lineage, incarnation) than this cluster's authorizes nothing.
        @Test
        void aDeclarationForAnotherLineageOrIncarnation_doesNotAuthorize() {
            var remote = bareRemote(temp.resolve("remote.git"));

            seedRemote(remote, BackupHeader.backupHeader("another-cluster", 1, INCARNATION_ID, 40));
            seedDeclaration(remote, LINEAGE + " 5\n");
            var service = leaderService(Option.some(remote), 2);

            put(service, ConfigKey.forKey("a"), ConfigValue.configValue("a", "1"));
            scheduler.runUntilIdle();

            assertThat(service.status()).isEqualTo(KvBackupService.Status.GATED);
            assertThat(remoteDocument(remote).header()
                                             .lineageId()).isEqualTo("another-cluster");
        }

        /// The exact declaration for this cluster's (lineage, incarnation) lets it replace the head.
        @Test
        void theMatchingDeclaration_authorizesTheWrite() {
            var remote = bareRemote(temp.resolve("remote.git"));

            seedRemote(remote, BackupHeader.backupHeader("another-cluster", 1, INCARNATION_ID, 40));
            seedDeclaration(remote, LINEAGE + " 2\n");
            var service = leaderService(Option.some(remote), 2);

            put(service, ConfigKey.forKey("a"), ConfigValue.configValue("a", "1"));
            scheduler.runUntilIdle();

            assertThat(remoteDocument(remote).header()
                                             .lineageId()).isEqualTo(LINEAGE);
            assertThat(service.status()).isEqualTo(KvBackupService.Status.CURRENT);
        }

        /// A restored cluster (same lineage, higher incarnation) writes over its own older backup even
        /// though its revision restarted low.
        @Test
        void aHigherIncarnationOfTheSameLineage_isWritten_despiteALowerRevision() {
            var remote = bareRemote(temp.resolve("remote.git"));

            seedRemote(remote, BackupHeader.backupHeader(LINEAGE, 1, INCARNATION_ID, 900));
            var service = leaderService(Option.some(remote), 2);

            put(service, ConfigKey.forKey("a"), ConfigValue.configValue("a", "1"));
            scheduler.runUntilIdle();

            assertThat(remoteDocument(remote).header()
                                             .incarnation()).isEqualTo(2);
            assertThat(commitCount(remote)).as("seed, leadership flush, the change").isEqualTo(3);
        }

        /// Routine lag after a leader change: the previous leader's last flush put the head a few revisions
        /// past what this new leader has applied. Nothing is written while behind, nothing is warned, and
        /// once this leader's state passes the head it is written.
        @Test
        void aHeadBrieflyAheadOfThisLeader_isNotWrittenOver_andIsNotWarned() {
            var remote = bareRemote(temp.resolve("remote.git"));

            seedRemote(remote, BackupHeader.backupHeader(LINEAGE, 1, INCARNATION_ID, slot + 6));
            var service = leaderService(Option.some(remote));

            put(service, ConfigKey.forKey("a"), ConfigValue.configValue("a", "1"));
            scheduler.advance(TIMING.quietMillis());

            assertThat(commitCount(remote)).as("behind the head: nothing written").isEqualTo(1);

            for (int i = 0; i < 5; i++) {
                put(service, ConfigKey.forKey("catch-up-" + i), ConfigValue.configValue("catch-up-" + i, "v"));
            }
            scheduler.advance(5_000);

            assertThat(remoteDocument(remote).entries()).containsKey(ConfigKey.forKey("catch-up-4"));
            assertThat(warnings).as("routine lag stays quiet").isEmpty();
            assertThat(service.status()).isEqualTo(KvBackupService.Status.CURRENT);
        }

        /// A head that STAYS ahead past the bound is warned exactly once for the episode, and still never
        /// written over while it is ahead.
        @Test
        void aHeadAheadPastTheBound_warnsOncePerEpisode_andIsNeverWrittenOverWhileAhead() {
            var remote = bareRemote(temp.resolve("remote.git"));

            seedRemote(remote, BackupHeader.backupHeader(LINEAGE, 1, INCARNATION_ID, 1_000_000));
            var service = leaderService(Option.some(remote));

            put(service, ConfigKey.forKey("a"), ConfigValue.configValue("a", "1"));
            scheduler.advance(TIMING.quietMillis());

            assertThat(warnings).as("inside the bound").isEmpty();

            scheduler.advance(KvBackupService.Timing.DEFAULT_HEAD_AHEAD_WARN_MILLIS + 2 * TIMING.maxRetryMillis());
            scheduler.advance(3 * TIMING.maxRetryMillis());

            assertThat(warnings).extracting(BackupWarning::code)
                                .containsExactly(Code.BACKUP_HEAD_AHEAD);
            assertThat(warnings.getFirst()
                               .detail()).contains("revision 1000000", "REPLACES");
            assertThat(service.status()).isEqualTo(KvBackupService.Status.HEAD_AHEAD);
            assertThat(commitCount(remote)).isEqualTo(1);
            assertThat(remoteDocument(remote).header()
                                             .revision()).isEqualTo(1_000_000);
        }

        /// The episode ends when this cluster's state passes the head; a head that later goes ahead again
        /// is a new episode and warns again.
        @Test
        void aNewHeadAheadEpisode_afterRecovery_warnsAgain() {
            var remote = bareRemote(temp.resolve("remote.git"));

            seedRemote(remote, BackupHeader.backupHeader(LINEAGE, 1, INCARNATION_ID, 1_000));
            var service = leaderService(Option.some(remote));

            scheduler.advance(KvBackupService.Timing.DEFAULT_HEAD_AHEAD_WARN_MILLIS + 2 * TIMING.maxRetryMillis());
            slot = 2_000;
            put(service, ConfigKey.forKey("overtake"), ConfigValue.configValue("overtake", "v"));
            scheduler.advance(TIMING.maxRetryMillis());

            assertThat(remoteDocument(remote).entries()).containsKey(ConfigKey.forKey("overtake"));
            seedRemoteOnTop(remote, BackupHeader.backupHeader(LINEAGE, 1, INCARNATION_ID, 3_000_000));
            put(service, ConfigKey.forKey("behind-again"), ConfigValue.configValue("behind-again", "v"));
            scheduler.advance(TIMING.maxRetryMillis());

            assertThat(warnings).as("the new episode starts its own bound")
                                .extracting(BackupWarning::code)
                                .containsExactly(Code.BACKUP_HEAD_AHEAD, Code.BACKUP_HEAD_REPLACED);

            scheduler.advance(KvBackupService.Timing.DEFAULT_HEAD_AHEAD_WARN_MILLIS + 2 * TIMING.maxRetryMillis());

            assertThat(warnings).extracting(BackupWarning::code)
                                .containsExactly(Code.BACKUP_HEAD_AHEAD, Code.BACKUP_HEAD_REPLACED, Code.BACKUP_HEAD_AHEAD);
        }

        /// Hazard (d), pinned as it is (v1621's probe): a cluster whose state has the head's lineage and
        /// incarnation and an OLDER revision. The old persistence path that produced this on a cold restart is
        /// gone (#1533 restores past the head's incarnation); a second writer of the same lineage and
        /// incarnation still can. Its changes are not backed up while the head is ahead — the sustained warning
        /// is the only signal — and once its revision overtakes, its state REPLACES the newer head (git
        /// history keeps the replaced commit).
        @Test
        void afterAnOldPathRestart_theStallIsWarned_andTheOvertakingStateReplacesTheHead() {
            var remote = bareRemote(temp.resolve("remote.git"));

            seedRemote(remote, BackupHeader.backupHeader(LINEAGE, 1, INCARNATION_ID, 5_000));
            var service = leaderService(Option.some(remote));

            put(service, ConfigKey.forKey("after-restart"), ConfigValue.configValue("after-restart", "v"));
            scheduler.advance(KvBackupService.Timing.DEFAULT_HEAD_AHEAD_WARN_MILLIS + 2 * TIMING.maxRetryMillis());

            assertThat(remoteDocument(remote).entries()).doesNotContainKey(ConfigKey.forKey("after-restart"));
            assertThat(warnings).extracting(BackupWarning::code)
                                .containsExactly(Code.BACKUP_HEAD_AHEAD);

            slot = 6_000;
            put(service, ConfigKey.forKey("after-overtake"), ConfigValue.configValue("after-overtake", "v"));
            scheduler.advance(TIMING.maxRetryMillis());

            assertThat(remoteDocument(remote).entries()).doesNotContainKey(ConfigKey.forKey("seed"))
                                                        .containsKey(ConfigKey.forKey("after-overtake"));
            assertThat(commitCount(remote)).as("the replaced head is still in history").isGreaterThan(1);
            // Not an all-clear: the replacement of a newer head is its own WARN, naming what was replaced.
            assertThat(warnings).extracting(BackupWarning::code)
                                .containsExactly(Code.BACKUP_HEAD_AHEAD, Code.BACKUP_HEAD_REPLACED);
            assertThat(warnings.getLast()
                               .detail()).contains("REPLACED", "revision 5000", "git history");
        }
    }

    @Nested
    class Push {
        /// Another writer advanced the remote with an OLDER state of the same lineage: this leader
        /// recommits its whole state on top of that head, as a fast-forward.
        @Test
        void aRemoteThatMovedWithAnOlderState_isFastForwarded() {
            var remote = bareRemote(temp.resolve("remote.git"));
            var service = leaderService(Option.some(remote));

            put(service, ConfigKey.forKey("a"), ConfigValue.configValue("a", "1"));
            scheduler.runUntilIdle();
            seedRemoteOnTop(remote, BackupHeader.backupHeader(LINEAGE, 1, INCARNATION_ID, 1));
            put(service, ConfigKey.forKey("b"), ConfigValue.configValue("b", "2"));
            scheduler.runUntilIdle();

            assertThat(commitCount(remote)).as("leadership flush, a, the other writer, b recommitted on top")
                                           .isEqualTo(4);
            assertThat(remoteDocument(remote).entries()).containsKey(ConfigKey.forKey("b"));
        }

        /// The remote cannot be reached: the commit is queued locally, a warning follows once the lag
        /// passes its bound, and the first reachable push carries it — then the backup recovers.
        @Test
        void anUnreachableRemote_queuesLocally_warnsOnce_andRecovers() {
            var remotePath = temp.resolve("late.git");
            var service = leaderService(Option.some(remotePath.toString()));

            put(service, ConfigKey.forKey("a"), ConfigValue.configValue("a", "1"));
            scheduler.runUntilIdle(10);

            assertThat(localCommitCount()).as("leadership flush and the change, both queued").isEqualTo(2);
            assertThat(service.status()).isEqualTo(KvBackupService.Status.PUSH_FAILING);
            assertThat(warnings).extracting(BackupWarning::code)
                                .containsExactly(Code.BACKUP_PUSH_FAILING);

            bareRemote(remotePath);
            scheduler.runUntilIdle();

            assertThat(commitCount(remotePath.toString())).as("one push carried both queued commits").isEqualTo(2);
            assertThat(service.status()).isEqualTo(KvBackupService.Status.CURRENT);
            assertThat(warnings).extracting(BackupWarning::code)
                                .containsExactly(Code.BACKUP_PUSH_FAILING, Code.BACKUP_RECOVERED);
        }

        /// #2095: git daemonizes `maintenance run --auto` after a commit, a fetch and (in the remote) a push, and
        /// that background process keeps writing into the repository after the git command returned — a
        /// test's `@TempDir` cleanup raced it, and a stopped node's backup directory would see it too. git's own
        /// trace (inherited by every child, a path remote's receive-pack included) records every command the
        /// whole flow starts; none may be a detached `maintenance` / `gc` (foreground ones finish inside their git command).
        @Test
        void aPushThatRecovers_startsNoDetachedGitMaintenance_inTheLocalRepositoryOrTheRemote() throws IOException {
            var log = temp.resolve("trace.log");

            var remotePath = temp.resolve("shimmed.git");
            var repository = GitBackupRepository.gitBackupRepository(temp.resolve("local"),
                                                                     Option.some(remotePath.toString()),
                                                                     "backup",
                                                                     TimeSpan.timeSpan(30).seconds(),
                                                                     Map.of("GIT_TRACE2_EVENT", log.toString()));
            var service = KvBackupService.kvBackupService(kvStore, CODEC, repository, scheduler, scheduler::now, warnings::add, TIMING);

            incarnation(1);
            service.onLeaderChange(leaderChange(true));
            scheduler.advance(TIMING.quietMillis());
            put(service, ConfigKey.forKey("a"), ConfigValue.configValue("a", "1"));
            scheduler.runUntilIdle(10);
            bareRemote(remotePath);
            scheduler.runUntilIdle();

            assertThat(commitCount(remotePath.toString())).as("the flow ran through to a push").isEqualTo(2);
            assertThat(Files.readString(log)).as("the trace saw the flow's git commands").contains("\"push\"");
            assertThat(Files.readString(log)).as("background git maintenance started")
                                             .doesNotContain("\"--detach\"");
        }
    }

    /// #1533: a cluster incarnation id tells two clusters at one `(lineage, incarnation)` apart. Restored from the
    /// same backup at once, they would otherwise take turns replacing each other's head, silently.
    @Nested
    class Fork {
        private static final String OTHER_INCARNATION_ID = "01K4ZT9Q6W3X8Y2B7C5D1OTHR0";

        /// Two clusters at the SAME lineage and incarnation as different incarnation ids (restored from one backup
        /// at once). X flushes first and owns the head. Y reads X's head: FORKED, loud once naming both
        /// incarnation ids, and never writes — not then, not after later changes, whatever the revisions. X shows
        /// nothing and its next flush WRITES normally (detection is on the second writer only).
        @Test
        void theSecondClusterOfAFork_isForked_neverWrites_andTheFirstKeepsWriting() {
            var remote = bareRemote(temp.resolve("remote.git"));
            var x = otherCluster(remote, OTHER_INCARNATION_ID, "local-x");

            x.put(ConfigKey.forKey("x1"), ConfigValue.configValue("x1", "1"));
            scheduler.runUntilIdle();
            var y = leaderService(Option.some(remote));

            put(y, ConfigKey.forKey("y1"), ConfigValue.configValue("y1", "1"));
            scheduler.runUntilIdle();
            put(y, ConfigKey.forKey("y2"), ConfigValue.configValue("y2", "2"));
            scheduler.runUntilIdle();

            assertThat(y.status()).isEqualTo(KvBackupService.Status.FORKED);
            assertThat(remoteDocument(remote).header()
                                             .incarnationId()).as("the head stays X's").isEqualTo(OTHER_INCARNATION_ID);
            assertThat(remoteDocument(remote).entries()).doesNotContainKey(ConfigKey.forKey("y1"));
            assertThat(warnings).extracting(BackupWarning::code)
                                .containsExactly(Code.BACKUP_FORKED);
            assertThat(warnings.getFirst()
                               .detail()).contains(OTHER_INCARNATION_ID, INCARNATION_ID);

            x.put(ConfigKey.forKey("x2"), ConfigValue.configValue("x2", "2"));
            scheduler.runUntilIdle();

            assertThat(remoteDocument(remote).entries()).as("X keeps backing up")
                                                        .containsKey(ConfigKey.forKey("x2"));
            assertThat(x.service()
                        .status()).isEqualTo(KvBackupService.Status.CURRENT);
            assertThat(x.warnings()).as("the first writer never observes the fork").isEmpty();
        }

        /// The race: Y committed locally while the remote was unreachable, and X's push reached the remote
        /// first. The remote admits exactly one history (pushes are fast-forward only); when Y next reads
        /// the head it is X's, so Y ends FORKED and its queued commit never reaches the remote.
        @Test
        void aForkRacedAtThePush_leavesTheLoserForked_andItsQueuedCommitUnpushed() {
            var remotePath = temp.resolve("raced.git");
            var y = leaderService(Option.some(remotePath.toString()));

            put(y, ConfigKey.forKey("y1"), ConfigValue.configValue("y1", "1"));
            scheduler.runUntilIdle(10);
            assertThat(localCommitCount()).as("Y's commits are queued locally").isPositive();

            var remote = bareRemote(remotePath);
            var x = otherCluster(remote, OTHER_INCARNATION_ID, "local-x");

            x.put(ConfigKey.forKey("x1"), ConfigValue.configValue("x1", "1"));
            scheduler.runUntilIdle();

            assertThat(y.status()).isEqualTo(KvBackupService.Status.FORKED);
            assertThat(remoteDocument(remote).header()
                                             .incarnationId()).isEqualTo(OTHER_INCARNATION_ID);
            assertThat(remoteDocument(remote).entries()).doesNotContainKey(ConfigKey.forKey("y1"));
            assertThat(warnings).extracting(BackupWarning::code)
                                .contains(Code.BACKUP_FORKED);
        }

        /// The head owner's side after the FORKED cluster declared genesis (v1533 finding 2): the head is now a
        /// HIGHER incarnation of the same lineage. This cluster goes HEAD_AHEAD for good, whatever its revision,
        /// and the warning says so instead of promising that its state will replace the head.
        @Test
        void afterAnotherClusterTakesOverTheLineage_theHeadAheadWarningSaysItNeverCatchesUp() {
            var remote = bareRemote(temp.resolve("remote.git"));

            seedRemote(remote, BackupHeader.backupHeader(LINEAGE, 2, OTHER_INCARNATION_ID, 5));
            var service = leaderService(Option.some(remote));

            for (int i = 0; i < 20; i++) {
                put(service, ConfigKey.forKey("x" + i), ConfigValue.configValue("x" + i, "v"));
            }
            scheduler.advance(KvBackupService.Timing.DEFAULT_HEAD_AHEAD_WARN_MILLIS + 2 * TIMING.maxRetryMillis());
            scheduler.advance(3 * TIMING.maxRetryMillis());

            assertThat(service.status()).isEqualTo(KvBackupService.Status.HEAD_AHEAD);
            assertThat(warnings).extracting(BackupWarning::code)
                                .containsExactly(Code.BACKUP_HEAD_AHEAD);
            assertThat(warnings.getFirst()
                               .detail()).contains("HIGHER incarnation", "never pass it", OTHER_INCARNATION_ID)
                                         .doesNotContain("REPLACES");
            assertThat(commitCount(remote)).as("never written, though this cluster's revision is past the head's")
                                           .isEqualTo(1);
        }

        /// The legitimate path the incarnation id check must not break: a new leader of the SAME incarnation id, whose
        /// repository lacks the previous leader's commit, writes over the head it does not contain.
        @Test
        void aHeadUnderThisIncarnationId_isWrittenOver_byANewLeader() {
            var remote = bareRemote(temp.resolve("remote.git"));

            seedRemote(remote, BackupHeader.backupHeader(LINEAGE, 1, INCARNATION_ID, 0));
            var service = leaderService(Option.some(remote));

            put(service, ConfigKey.forKey("a"), ConfigValue.configValue("a", "1"));
            scheduler.runUntilIdle();

            assertThat(remoteDocument(remote).entries()).containsKey(ConfigKey.forKey("a"));
            assertThat(service.status()).isEqualTo(KvBackupService.Status.CURRENT);
            assertThat(warnings).isEmpty();
        }

        /// A later incarnation supersedes the head whatever incarnation id wrote it — the successor rule.
        @Test
        void aLaterIncarnation_supersedesAHeadUnderAnotherIncarnationId() {
            var remote = bareRemote(temp.resolve("remote.git"));

            seedRemote(remote, BackupHeader.backupHeader(LINEAGE, 4, OTHER_INCARNATION_ID, 900));
            var service = leaderService(Option.some(remote), 5);

            put(service, ConfigKey.forKey("a"), ConfigValue.configValue("a", "1"));
            scheduler.runUntilIdle();

            assertThat(remoteDocument(remote).header()).satisfies(header -> {
                assertThat(header.incarnation()).isEqualTo(5);
                assertThat(header.incarnationId()).isEqualTo(INCARNATION_ID);
            });
            assertThat(service.status()).isEqualTo(KvBackupService.Status.CURRENT);
        }

        /// `declare-genesis` is how the operator picks the cluster whose state continues: it moves to a new
        /// incarnation AND a new incarnation id, and that supersedes the forked head.
        @Test
        void declareGenesis_resolvesAFork_withANewIncarnationAndIncarnationId() {
            var remote = bareRemote(temp.resolve("remote.git"));

            seedRemote(remote, BackupHeader.backupHeader(LINEAGE, 1, OTHER_INCARNATION_ID, 5));
            var service = leaderService(Option.some(remote));

            put(service, ConfigKey.forKey("a"), ConfigValue.configValue("a", "1"));
            scheduler.runUntilIdle();
            assertThat(service.status()).isEqualTo(KvBackupService.Status.FORKED);

            var declared = settle(BackupGenesis.backupGenesis(service, LEADER_NODE)
                                        .declare(commands -> applyAndNotify(service, commands)))
                                        .unwrap();
            scheduler.runUntilIdle();

            assertThat(declared.incarnation()).isEqualTo(2);
            assertThat(ClusterIncarnation.committed(kvStore)
                                         .unwrap()
                                         .incarnationId()).as("a declaration mints a new incarnation id")
                                                       .isNotIn(INCARNATION_ID, OTHER_INCARNATION_ID);
            assertThat(remoteDocument(remote).header()
                                             .incarnation()).isEqualTo(2);
            assertThat(remoteDocument(remote).entries()).containsKey(ConfigKey.forKey("a"));
            assertThat(service.status()).isEqualTo(KvBackupService.Status.CURRENT);
        }

        /// The incarnation id is replicated cluster state, not node state: a leader on another node, with its own
        /// repository, writes as the same incarnation id and is never FORKED against the head its predecessor
        /// wrote.
        @Test
        void theIncarnationId_survivesALeaderChange_toAnotherNode() {
            var remote = bareRemote(temp.resolve("remote.git"));
            var first = leaderService(Option.some(remote));

            put(first, ConfigKey.forKey("a"), ConfigValue.configValue("a", "1"));
            scheduler.runUntilIdle();
            first.onLeaderChange(leaderChange(false));

            var second = service(Option.some(remote), "local-second-leader");

            second.onLeaderChange(leaderChange(true));
            put(second, ConfigKey.forKey("b"), ConfigValue.configValue("b", "2"));
            scheduler.runUntilIdle();

            assertThat(second.status()).isEqualTo(KvBackupService.Status.CURRENT);
            assertThat(remoteDocument(remote).entries()).containsKey(ConfigKey.forKey("b"));
            assertThat(remoteDocument(remote).header()
                                             .incarnationId()).isEqualTo(INCARNATION_ID);
            assertThat(warnings).extracting(BackupWarning::code)
                                .doesNotContain(Code.BACKUP_FORKED);
        }
    }

    @Nested
    class Genesis {
        /// A fresh cluster gated by another lineage's head declares genesis: its incarnation moves past
        /// the head's, and the next flush supersedes the head as a fast-forward.
        @Test
        void declareGenesis_overAForeignHead_liftsTheGate_andTheNextFlushSupersedesIt() {
            var remote = bareRemote(temp.resolve("remote.git"));

            seedRemote(remote, BackupHeader.backupHeader("another-cluster", 3, INCARNATION_ID, 40));
            var service = leaderService(Option.some(remote));

            assertThat(service.status()).isEqualTo(KvBackupService.Status.GATED);

            var declared = settle(BackupGenesis.backupGenesis(service, LEADER_NODE)
                                        .declare(commands -> applyAndNotify(service, commands)))
                                        .unwrap();

            assertThat(declared.lineageId()).isEqualTo(LINEAGE);
            assertThat(declared.incarnation()).isEqualTo(4);
            assertThat(declared.supersededLineageId()).isEqualTo("another-cluster");

            scheduler.runUntilIdle();

            assertThat(remoteDocument(remote).header()).satisfies(header -> {
                assertThat(header.lineageId()).isEqualTo(LINEAGE);
                assertThat(header.incarnation()).isEqualTo(4);
            });
            assertThat(commitCount(remote)).as("foreign head, the declaration, this cluster's state — history kept")
                                           .isEqualTo(3);
            assertThat(git(Path.of(remote), "show", "backup:" + GitBackupRepository.DECLARATION)).isEqualTo(LINEAGE + " 4\n");
            assertThat(service.status()).isEqualTo(KvBackupService.Status.CURRENT);
        }

        /// B1: a cluster already past the head's incarnation moves further forward, never back to
        /// head + 1 — that would reuse an incarnation this lineage already ran.
        /// The entry line of the head is damaged: the answer, the log and the warnings name the line, not its content.
        @Test
        void declareGenesis_overADamagedHead_namesTheLine_notItsContent() {
            var remote = bareRemote(temp.resolve("remote.git"));

            seedDamagedRemote(remote, "planted-content");

            try (var log = LogCapture.capture("org.pragmatica.aether.node.backup", Level.DEBUG, false)) {
                var declared = settle(BackupGenesis.backupGenesis(leaderService(Option.some(remote)), LEADER_NODE)
                                                   .declare(_ -> Promise.success(List.of())));
                var cause = declared.fold(failure -> failure, _ -> Causes.cause("declared"));
                var answer = new String(ProblemResponses.renderProblemBytes(HttpStatus.CONFLICT, HttpError.clientMessage(cause), "/", "req-1"),
                                        StandardCharsets.UTF_8);

                warnings.forEach(BackupWarning.Sink.logging()::emit);

                assertThat(cause.message()).contains("Line 8: malformed entry").doesNotContain("planted-content");
                assertThat(answer).contains("Line 8: malformed entry").doesNotContain("planted-content");
                assertThat(log.messages()).anyMatch(line -> line.contains("BACKUP_REMOTE_UNREADABLE"))
                                          .noneMatch(line -> line.contains("planted-content"));
            }
        }

        /// A sealed document whose only entry line is `line`.
        private void seedDamagedRemote(String remote, String line) {
            var clone = temp.resolve("damaged-seeder");

            git(temp, "clone", "--quiet", remote, clone.toString());
            git(clone, "checkout", "--quiet", "-B", "backup");
            writeFile(clone.resolve(GitBackupRepository.FILE), damagedDocument(line));
            git(clone, "add", GitBackupRepository.FILE);
            git(clone, "-c", "user.email=s@x", "-c", "user.name=seed", "commit", "--quiet", "-m", "seed");
            git(clone, "push", "--quiet", "origin", "backup");
        }

        @Test
        void declareGenesis_neverMovesThisClustersIncarnationBackwards() {
            var remote = bareRemote(temp.resolve("remote.git"));

            seedRemote(remote, BackupHeader.backupHeader("another-cluster", 3, INCARNATION_ID, 40));
            var service = leaderService(Option.some(remote), 9);

            var declared = settle(BackupGenesis.backupGenesis(service, LEADER_NODE)
                                        .declare(commands -> applyAndNotify(service, commands)))
                                        .unwrap();

            assertThat(declared.incarnation()).isEqualTo(10);
            assertThat(ClusterIncarnation.current(kvStore)).isEqualTo(10);
        }

        /// The declaration clears the same floor a restore does: a history that recorded this lineage at 7
        /// (an earlier run of it, then superseded by another lineage's head at 3) must not see this cluster,
        /// now at 1, declare 4 — that would reuse an incarnation the backup already records for the lineage.
        @Test
        void declareGenesis_clearsEveryIncarnationTheHistoryRecordsForThisLineage() {
            var remote = bareRemote(temp.resolve("remote.git"));

            seedRemote(remote, BackupHeader.backupHeader(LINEAGE, 7, INCARNATION_ID, 30), recordedSubject(LINEAGE, 7, 30));
            seedRemote(remote, BackupHeader.backupHeader("another-cluster", 3, INCARNATION_ID, 40));
            var service = leaderService(Option.some(remote), 1);

            var declared = settle(BackupGenesis.backupGenesis(service, LEADER_NODE)
                                        .declare(commands -> applyAndNotify(service, commands)))
                                        .unwrap();

            assertThat(declared.incarnation()).as("past the recorded L@7, not max(1, 3) + 1")
                                              .isEqualTo(8);
            assertThat(ClusterIncarnation.current(kvStore)).isEqualTo(8);
        }

        // --- #3464: the floor is read through the three-valued reads; an unreadable history is a failure, never a low floor ---

        /// The control: a readable history yields the highest incarnation recorded for the lineage.
        @Test
        void highestRecorded_overARealHistory_isTheMaximumRecorded() {
            var remote = bareRemote(temp.resolve("remote.git"));

            seedRemote(remote, BackupHeader.backupHeader(LINEAGE, 7, INCARNATION_ID, 30), recordedSubject(LINEAGE, 7, 30));
            seedRemote(remote, BackupHeader.backupHeader(LINEAGE, 5, INCARNATION_ID, 40), recordedSubject(LINEAGE, 5, 40));

            assertThat(shimmedService(remote, Map.of()).highestRecordedForLineage(LINEAGE, 1)
                                                       .unwrap()).isEqualTo(7L);
        }

        @Test
        void highestRecorded_whenGitFailsToListTheHistory_isAFailure_notTheFloor() {
            var remote = bareRemote(temp.resolve("remote.git"));

            seedRemote(remote, BackupHeader.backupHeader(LINEAGE, 7, INCARNATION_ID, 30), recordedSubject(LINEAGE, 7, 30));
            var service = shimmedService(remote, GitBackupRepositoryTest.gitShim(temp.resolve("bin"), "log", GitBackupRepositoryTest.SHIM_FAILS));

            assertThat(service.highestRecordedForLineage(LINEAGE, 1)
                              .isFailure()).isTrue();
        }

        /// Lost output: git exits 0 with nothing. The old read took that for an empty history and returned the floor, below the recorded 7.
        @Test
        void highestRecorded_whenTheHistoryComesBackEmpty_isAFailure_notTheFloor() {
            var remote = bareRemote(temp.resolve("remote.git"));

            seedRemote(remote, BackupHeader.backupHeader(LINEAGE, 7, INCARNATION_ID, 30), recordedSubject(LINEAGE, 7, 30));
            var service = shimmedService(remote,
                                         GitBackupRepositoryTest.gitShim(temp.resolve("bin"), "log", GitBackupRepositoryTest.SHIM_PRINTS_NOTHING));

            assertThat(service.highestRecordedForLineage(LINEAGE, 1)
                              .isFailure()).isTrue();
        }

        /// A commit whose subject is a backup's but names no header is decoded from its document; when `git show` cannot read it, that is a failure.
        @Test
        void highestRecorded_whenAnUnnamedSubjectCommitCannotBeShown_isAFailure() {
            var remote = bareRemote(temp.resolve("remote.git"));

            seedRemote(remote, BackupHeader.backupHeader(LINEAGE, 3, INCARNATION_ID, 40), "kv backup damaged");
            var service = shimmedService(remote, GitBackupRepositoryTest.gitShim(temp.resolve("bin"), "show", GitBackupRepositoryTest.SHIM_FAILS));
            var failure = service.highestRecordedForLineage(LINEAGE, 1)
                                 .fold(cause -> cause.message(), _ -> "succeeded");

            assertThat(failure).as("the cause is the unreadable read, not a decode of an empty document").contains("git could not be read");
        }

        /// #1625 meets #1532: the declared incarnation is a new incarnation, so it carries a fresh
        /// incarnation id — reusing the superseded one would make incarnations 9 and 10 compare equal.
        @Test
        void declareGenesis_commitsAFreshIncarnationId_notTheSupersededOne() {
            var remote = bareRemote(temp.resolve("remote.git"));

            seedRemote(remote, BackupHeader.backupHeader("another-cluster", 3, "id-another-cluster-3", 40));
            var service = leaderService(Option.some(remote), 9);
            var superseded = ClusterIncarnation.currentId(kvStore)
                                               .unwrap();

            settle(BackupGenesis.backupGenesis(service, LEADER_NODE)
                         .declare(commands -> applyAndNotify(service, commands)))
                         .unwrap();

            assertThat(ClusterIncarnation.current(kvStore)).isEqualTo(10);
            assertThat(ClusterIncarnation.currentId(kvStore)
                                         .unwrap()).isNotEqualTo(superseded);
        }

        /// N3: the supersede is witnessed on the incarnation it read. A concurrent write landing first (a
        /// restore, another declaration) makes it refuse, and the concurrent value survives.
        @Test
        void declareGenesis_overAConcurrentIncarnationChange_isRefused_notClobbered() {
            var remote = bareRemote(temp.resolve("remote.git"));

            seedRemote(remote, BackupHeader.backupHeader("another-cluster", 3, INCARNATION_ID, 40));
            var service = leaderService(Option.some(remote), 1);
            var concurrent = ClusterIncarnationValue.clusterIncarnationValue("restored-lineage", 3, "id-restored-lineage-3");

            var refused = settle(BackupGenesis.backupGenesis(service, LEADER_NODE)
                                       .declare(commands -> concurrentWriteThenApply(service, concurrent, commands)));

            assertThat(failureOf(refused)).isEqualTo(BackupGenesis.DeclareGenesisError.General.NOT_COMMITTED);
            assertThat(ClusterIncarnation.committed(kvStore)).isEqualTo(Option.some(concurrent));
        }

        /// #2594: a deposed leader still holds its local leader flag but has applied the new leader's record. The
        /// supersede would carry that record, which the applier's equality fence accepts, so nothing is issued.
        @Test
        void declareGenesis_whenTheCommittedLeaderIsAnotherNode_issuesNothing() {
            var remote = bareRemote(temp.resolve("remote.git"));

            seedRemote(remote, BackupHeader.backupHeader("another-cluster", 3, INCARNATION_ID, 40));
            var service = leaderService(Option.some(remote), 1);
            var before = ClusterIncarnation.committed(kvStore);

            var refused = settle(BackupGenesis.backupGenesis(service, NodeId.nodeId("node-2").unwrap())
                                       .declare(commands -> applyAndNotify(service, commands)));

            assertThat(failureOf(refused)).isEqualTo(BackupGenesis.DeclareGenesisError.General.NOT_LEADER);
            assertThat(ClusterIncarnation.committed(kvStore)).as("no supersede was committed").isEqualTo(before);
        }

        /// #2594: leadership ends while the head is read on the worker. The committed record still names this node, so only
        /// the term check at issue time keeps the supersede from being written by a node that no longer leads.
        @Test
        void declareGenesis_whenLeadershipEndsWhileTheHeadIsRead_issuesNothing() {
            var remote = bareRemote(temp.resolve("remote.git"));

            seedRemote(remote, BackupHeader.backupHeader("another-cluster", 3, INCARNATION_ID, 40));
            var service = leaderService(Option.some(remote), 1);
            var before = ClusterIncarnation.committed(kvStore);
            var pending = BackupGenesis.backupGenesis(service, LEADER_NODE)
                                       .declare(commands -> applyAndNotify(service, commands));

            service.onLeaderChange(leaderChange(false));

            var refused = settle(pending);

            assertThat(failureOf(refused)).isEqualTo(BackupGenesis.DeclareGenesisError.General.NOT_LEADER);
            assertThat(ClusterIncarnation.committed(kvStore)).as("no supersede was committed").isEqualTo(before);
        }

        /// B2: the push of the declaration is refused (not a fast-forward rejection — a remote policy or an
        /// outage). Re-running the command after the remote recovers publishes the declaration already
        /// committed locally, lifts the gate, and does not bump the incarnation a second time.
        @Test
        void declareGenesis_afterARefusedPush_isReRunnable_andLiftsTheGate() {
            var remote = bareRemote(temp.resolve("remote.git"));

            seedRemote(remote, BackupHeader.backupHeader("another-cluster", 3, INCARNATION_ID, 40));
            var service = leaderService(Option.some(remote), 1);
            var hook = installRefusingHook(remote);

            var first = settle(BackupGenesis.backupGenesis(service, LEADER_NODE)
                                     .declare(commands -> applyAndNotify(service, commands)));

            assertThat(first.isFailure()).as("the remote refused the push").isTrue();
            deleteFile(hook);

            var second = settle(BackupGenesis.backupGenesis(service, LEADER_NODE)
                                      .declare(commands -> applyAndNotify(service, commands)));

            assertThat(second.map(BackupGenesis.GenesisDeclared::incarnation)).isEqualTo(Result.success(4L));
            assertThat(ClusterIncarnation.current(kvStore)).as("no second bump").isEqualTo(4);
            put(service, ConfigKey.forKey("a"), ConfigValue.configValue("a", "1"));
            scheduler.advance(TIMING.maxDelayMillis());

            assertThat(remoteDocument(remote).header()
                                             .lineageId()).isEqualTo(LINEAGE);
            assertThat(service.status()).isEqualTo(KvBackupService.Status.CURRENT);
        }

        /// A head of this cluster's own lineage that is AHEAD of it must be restored, not superseded.
        @Test
        void declareGenesis_overANewerHeadOfTheSameLineage_isRefused() {
            var remote = bareRemote(temp.resolve("remote.git"));

            seedRemote(remote, BackupHeader.backupHeader(LINEAGE, 1, INCARNATION_ID, 1_000_000));
            var service = leaderService(Option.some(remote));

            var refused = settle(BackupGenesis.backupGenesis(service, LEADER_NODE)
                                        .declare(commands -> applyAndNotify(service, commands)));

            assertThat(failureOf(refused)).isInstanceOf(BackupGenesis.DeclareGenesisError.RemoteIsNewer.class);
        }

        @Test
        void declareGenesis_overAnEmptyBackup_isRefused() {
            var remote = bareRemote(temp.resolve("remote.git"));
            var service = service(Option.some(remote));

            incarnation(1);
            service.onLeaderChange(leaderChange(true));

            var refused = settle(BackupGenesis.backupGenesis(service, LEADER_NODE)
                                        .declare(commands -> applyAndNotify(service, commands)));

            assertThat(failureOf(refused)).isEqualTo(BackupGenesis.DeclareGenesisError.General.NOTHING_TO_SUPERSEDE);
        }

        @Test
        void declareGenesis_onAFollower_isRefused() {
            var service = service(Option.some(bareRemote(temp.resolve("remote.git"))));

            incarnation(1);

            var refused = settle(BackupGenesis.backupGenesis(service, LEADER_NODE)
                                        .declare(commands -> applyAndNotify(service, commands)));

            assertThat(failureOf(refused)).isEqualTo(BackupGenesis.DeclareGenesisError.General.NOT_LEADER);
        }
    }

    @Nested
    class NoRemote {
        /// Without a remote each leader keeps the backup in its own repository; every commit carries
        /// (lineage, incarnation, revision), which is what a restore needs to pick among nodes (#1533).
        @Test
        void theLocalRepository_carriesLineageIncarnationAndRevision() {
            var service = leaderService(Option.none());

            put(service, ConfigKey.forKey("a"), ConfigValue.configValue("a", "1"));
            scheduler.runUntilIdle();

            var header = CODEC.decode(git(temp.resolve("local"), "show", "HEAD:" + GitBackupRepository.FILE))
                              .unwrap()
                              .header();

            assertThat(header.lineageId()).isEqualTo(LINEAGE);
            assertThat(header.incarnation()).isEqualTo(1);
            assertThat(header.revision()).isEqualTo(slot);
        }
    }

    /// Know 3b01e624f1: a GRACEFUL stop flushes the debounce window before it completes.
    @Nested
    class GracefulStop {
        private static final TimeSpan DEADLINE = TimeSpan.timeSpan(5).seconds();

        /// The change is inside the quiet window (no tick has run), exactly the state in which `stop()` alone lost it.
        @Test
        void stopFlushed_leavesTheBackupAtTheLatestRevision_whenStoppedInsideTheQuietWindow() {
            var remote = bareRemote(temp.resolve("remote.git"));
            var service = leaderService(Option.some(remote));
            var key = ConfigKey.forKey("inside-the-window");

            put(service, key, ConfigValue.configValue("inside-the-window", "v"));

            assertThat(remoteDocument(remote).entries()).as("control: the debounce has not flushed it").doesNotContainKey(key);

            var stopped = settle(service.stopFlushed(DEADLINE));

            assertThat(stopped.isSuccess()).isTrue();
            assertThat(remoteDocument(remote).entries()).containsKey(key);
            assertThat(remoteDocument(remote).header().revision()).as("the backup is at the store's committed revision")
                                                                  .isEqualTo(kvStore.committedRevision());
            assertThat(service.isLeader()).as("and the service is stopped").isFalse();
            assertThat(warnings).isEmpty();
        }

        @Test
        void stopFlushed_pushesCommitsQueuedLocally_whenTheRemoteWasUnreachable() {
            var remotePath = temp.resolve("late.git");
            var service = leaderService(Option.some(remotePath.toString()));

            put(service, ConfigKey.forKey("a"), ConfigValue.configValue("a", "1"));
            scheduler.runUntilIdle(10);
            bareRemote(remotePath);

            var stopped = settle(service.stopFlushed(DEADLINE));

            assertThat(stopped.isSuccess()).isTrue();
            assertThat(remoteDocument(remotePath.toString()).entries()).containsKey(ConfigKey.forKey("a"));
        }

        @Test
        void stopFlushed_reportsAndStillStops_whenThePushIsRefused() {
            var remote = bareRemote(temp.resolve("remote.git"));
            var service = leaderService(Option.some(remote));

            put(service, ConfigKey.forKey("a"), ConfigValue.configValue("a", "1"));
            installRefusingHook(remote);

            var stopped = settle(service.stopFlushed(DEADLINE));

            assertThat(stopped.isSuccess()).as("a failed flush never holds the stop").isTrue();
            assertThat(warnings).extracting(BackupWarning::code).contains(Code.BACKUP_STOP_FLUSH_FAILED);
            assertThat(warnings).filteredOn(warning -> warning.code() == Code.BACKUP_STOP_FLUSH_FAILED)
                                .singleElement()
                                .satisfies(warning -> assertThat(warning.detail()).as("names the cause and the window the backup may be missing")
                                                                                                    .contains("the final flush ended as", "5500 ms"));
            assertThat(service.isLeader()).isFalse();
        }

        /// The worker never runs the flush (a hung git): the deadline ends the wait, the failure is reported, the stop goes ahead.
        @Test
        void stopFlushed_reportsAndStillStops_whenTheFlushOverrunsItsDeadline() {
            var remote = bareRemote(temp.resolve("remote.git"));
            var service = leaderService(Option.some(remote));

            put(service, ConfigKey.forKey("a"), ConfigValue.configValue("a", "1"));

            var stopped = service.stopFlushed(TimeSpan.timeSpan(100).millis()).await(TimeSpan.timeSpan(10).seconds());

            assertThat(stopped.isSuccess()).isTrue();
            assertThat(warnings).extracting(BackupWarning::code).containsExactly(Code.BACKUP_STOP_FLUSH_FAILED);
            assertThat(service.isLeader()).isFalse();
        }

        /// #2903: the promise `stopFlushed` returns is resolved only once the service is stopped. The stop is held at a latch, so no timing is involved: while it
        /// is held, a reader of the promise must not see it resolved. Before the fix the stop ran as an `onResultRun` action AFTER the result was visible, so a
        /// caller that awaited it (the overrun test above, under load) could read `isLeader()` as true on a stop it had just seen complete.
        @Test
        void stopFlushed_isNotResolved_whileTheStopIsStillRunning() throws InterruptedException {
            var remote = bareRemote(temp.resolve("remote.git"));
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var service = heldStopService(Option.some(remote), entered, release);

            service.onLeaderChange(leaderChange(true));
            scheduler.advance(TIMING.quietMillis());

            var stopping = service.stopFlushed(TimeSpan.timeSpan(100).millis());

            assertThat(entered.await(10, TimeUnit.SECONDS)).as("control: the stop has begun (the flush overran its deadline)").isTrue();
            assertThat(stopping.isResolved()).as("the stop is still running, so the stop promise is not resolved").isFalse();
            release.countDown();
            assertThat(stopping.await(TimeSpan.timeSpan(10).seconds()).isSuccess()).isTrue();
            assertThat(service.isLeader()).isFalse();
        }

        /// The failure raised while a node stopped is closed by the next successful flush of that node's backup, in a LATER process: the
        /// marker the failure left beside the repository carries it across. Control: the refused push is the only difference from the quiet stops.
        @Test
        void aSuccessfulFlushAfterAFailedStopFlush_raisesTheRecovery_once() {
            var remote = bareRemote(temp.resolve("remote.git"));
            var service = leaderService(Option.some(remote));

            put(service, ConfigKey.forKey("a"), ConfigValue.configValue("a", "1"));
            var hook = installRefusingHook(remote);
            settle(service.stopFlushed(DEADLINE));

            assertThat(warnings).extracting(BackupWarning::code).as("control: the failure is announced, not yet recovered")
                                .containsExactly(Code.BACKUP_STOP_FLUSH_FAILED);

            deleteFile(hook);
            var restarted = leaderService(Option.some(remote));

            put(restarted, ConfigKey.forKey("b"), ConfigValue.configValue("b", "1"));
            scheduler.runUntilIdle();

            assertThat(warnings).extracting(BackupWarning::code)
                                .as("one recovery, by the first flush that lands; later flushes add none")
                                .containsExactly(Code.BACKUP_STOP_FLUSH_FAILED, Code.BACKUP_STOP_FLUSH_RECOVERED);
        }

        /// The marker cannot be deleted (a non-empty directory stands in its place): the backup is current all the same, so the open warning is
        /// closed once and the node log names the marker once, however many flushes follow. Mutation: drop the `onFailure`, or its once-guard.
        @Test
        void aStopFlushMarkerThatCannotBeDeleted_stillClosesTheWarning_once() throws IOException {
            var remote = bareRemote(temp.resolve("remote.git"));
            var service = leaderService(Option.some(remote));

            put(service, ConfigKey.forKey("a"), ConfigValue.configValue("a", "1"));
            var hook = installRefusingHook(remote);
            settle(service.stopFlushed(DEADLINE));
            deleteFile(hook);

            var marker = onlyStopFlushMarker();

            Files.delete(marker);
            Files.createDirectory(marker);
            Files.writeString(marker.resolve("kept"), "x");

            try (var capture = LogCapture.capture(KvBackupService.class, Level.WARN, false)) {
                var restarted = leaderService(Option.some(remote));

                put(restarted, ConfigKey.forKey("b"), ConfigValue.configValue("b", "1"));
                scheduler.runUntilIdle();
                put(restarted, ConfigKey.forKey("c"), ConfigValue.configValue("c", "1"));
                scheduler.runUntilIdle();

                assertThat(capture.messages()).filteredOn(line -> line.contains("marker")).hasSize(1);
            }

            assertThat(warnings).extracting(BackupWarning::code)
                                .containsExactly(Code.BACKUP_STOP_FLUSH_FAILED, Code.BACKUP_STOP_FLUSH_RECOVERED);
        }

        private Path onlyStopFlushMarker() throws IOException {
            try (var files = Files.walk(temp)) {
                return files.filter(file -> file.toString().endsWith(".stop-flush-failed")).findFirst().orElseThrow();
            }
        }

        /// A leader whose cluster has no committed incarnation yet has no backup to write: the stop is quiet.
        @Test
        void stopFlushed_isQuiet_whenNoIncarnationIsCommittedYet() {
            var service = service(Option.some(bareRemote(temp.resolve("remote.git"))));

            service.onLeaderChange(leaderChange(true));

            var stopped = settle(service.stopFlushed(DEADLINE));

            assertThat(stopped.isSuccess()).isTrue();
            assertThat(warnings).isEmpty();
        }

        /// Nothing changed since the last write: the final flush finds the backup current and says nothing.
        @Test
        void stopFlushed_isQuiet_whenTheBackupIsAlreadyCurrent() {
            var remote = bareRemote(temp.resolve("remote.git"));
            var service = leaderService(Option.some(remote));

            put(service, ConfigKey.forKey("a"), ConfigValue.configValue("a", "1"));
            scheduler.runUntilIdle();

            var stopped = settle(service.stopFlushed(DEADLINE));

            assertThat(stopped.isSuccess()).isTrue();
            assertThat(warnings).isEmpty();
            assertThat(commitCount(remote)).as("and writes no further commit").isEqualTo(2);
        }

        /// #2506: a demotion that arrives after the call but before the worker runs the flush (peers stopping drop the quorum) must
        /// not cancel it, under any design: no node reads leadership on the stop path. The manual scheduler holds the worker still, so
        /// the demotion lands in exactly that window, with no timing involved.
        @Test
        void stopFlushed_stillFlushes_whenADemotionArrivesBeforeTheWorkerRuns() {
            var remote = bareRemote(temp.resolve("remote.git"));
            var service = leaderService(Option.some(remote));
            var key = ConfigKey.forKey("inside-the-window");

            put(service, key, ConfigValue.configValue("inside-the-window", "v"));

            var stopping = service.stopFlushed(DEADLINE);

            assertThat(stopping.isResolved()).as("control: the worker has not run the flush yet").isFalse();
            service.onLeaderChange(leaderChange(false));
            assertThat(service.isLeader()).as("control: the demotion landed before the flush").isFalse();

            var stopped = settle(stopping);

            assertThat(stopped.isSuccess()).isTrue();
            assertThat(remoteDocument(remote).entries()).as("the flush requested as leader ran despite the demotion").containsKey(key);
            assertThat(warnings).isEmpty();
        }

        /// Know 6ee3dc3f0d (#2506 c1): every core node flushes at stop, so a leader demoted BEFORE its own stop call (peers stopped first)
        /// still lands what it applied, and says nothing.
        @Test
        void stopFlushed_flushes_whenTheLeaderWasDemotedBeforeTheCall() {
            var remote = bareRemote(temp.resolve("remote.git"));
            var service = leaderService(Option.some(remote));
            var key = ConfigKey.forKey("inside-the-window");

            put(service, key, ConfigValue.configValue("inside-the-window", "v"));
            service.onLeaderChange(leaderChange(false));

            var stopped = settle(service.stopFlushed(DEADLINE));

            assertThat(stopped.isSuccess()).isTrue();
            assertThat(remoteDocument(remote).entries()).containsKey(key);
            assertThat(warnings).isEmpty();
        }

        /// A follower that applied the write lands it: the acking node need not be the leader, and the leader may lag it.
        @Test
        void stopFlushed_landsTheWrite_forAFollowerThatAppliedIt() {
            var remote = bareRemote(temp.resolve("remote.git"));
            var node = follower(remote, 1, "follower");
            var key = ConfigKey.forKey("applied-by-the-follower");

            node.apply(key, ConfigValue.configValue("applied-by-the-follower", "v"));

            var stopped = settle(node.service().stopFlushed(DEADLINE));

            assertThat(stopped.isSuccess()).isTrue();
            assertThat(remoteDocument(remote).entries()).containsKey(key);
            assertThat(node.warnings()).isEmpty();
        }

        /// The backup is already ahead of this follower, in its own incarnation: its state is a prefix of the head, which COVERS it.
        @Test
        void stopFlushed_isQuietAndLeavesTheHead_whenAFollowerIsCoveredByANewerHead() {
            var remote = bareRemote(temp.resolve("remote.git"));
            var leader = leaderService(Option.some(remote));
            var late = ConfigKey.forKey("late");

            put(leader, ConfigKey.forKey("early"), ConfigValue.configValue("early", "1"));
            put(leader, late, ConfigValue.configValue("late", "2"));
            scheduler.runUntilIdle(10);

            var headRevision = remoteDocument(remote).header().revision();
            var node = follower(remote, 1, "behind");
            var stopped = settle(node.service().stopFlushed(DEADLINE));

            assertThat(stopped.isSuccess()).isTrue();
            assertThat(node.warnings()).as("covered is not a failure").isEmpty();
            assertThat(remoteDocument(remote).header().revision()).as("and it never moves the head back").isEqualTo(headRevision);
            assertThat(remoteDocument(remote).entries()).containsKey(late);
        }

        /// A head at a HIGHER incarnation is another life of the lineage: this node's state is not covered by it, and the loss is reported.
        @Test
        void stopFlushed_reports_whenTheHeadIsAtAHigherIncarnation() {
            var remote = bareRemote(temp.resolve("remote.git"));

            leaderService(Option.some(remote), 2);

            var node = follower(remote, 1, "older-life");

            node.apply(ConfigKey.forKey("a"), ConfigValue.configValue("a", "1"));

            var stopped = settle(node.service().stopFlushed(DEADLINE));

            assertThat(stopped.isSuccess()).as("the stop still goes ahead").isTrue();
            assertThat(node.warnings()).extracting(BackupWarning::code).containsExactly(Code.BACKUP_STOP_FLUSH_FAILED);
        }

        /// Five nodes at one log, each applied a different prefix of it, all stopping at once: the head ends at the highest revision
        /// whichever order they reach the remote in, and nobody warns.
        @Test
        void stopFlushed_leavesTheHighestRevisionAsHead_whenFiveNodesStopAscending() {
            assertFiveNodesLeaveTheHighest(true);
        }

        @Test
        void stopFlushed_leavesTheHighestRevisionAsHead_whenFiveNodesStopDescending() {
            assertFiveNodesLeaveTheHighest(false);
        }

        /// Pushes that lose a race are re-decided until the stop deadline, not twice: three rejections in a row still land the write.
        @Test
        void stopFlushed_landsTheWrite_whenThePushIsRejectedThreeTimes() {
            var remote = bareRemote(temp.resolve("remote.git"));
            var service = leaderService(Option.some(remote));
            var key = ConfigKey.forKey("inside-the-window");

            put(service, ConfigKey.forKey("early"), ConfigValue.configValue("early", "1"));
            scheduler.runUntilIdle(10);
            put(service, key, ConfigValue.configValue("inside-the-window", "v"));
            installRacingHook(service, remote, 3);

            var stopped = settle(service.stopFlushed(DEADLINE));

            assertThat(stopped.isSuccess()).isTrue();
            assertThat(warnings).isEmpty();
            assertThat(remoteDocument(remote).entries()).containsKey(key);
        }

        /// A worker holds a replica without part of the backed-up state (see the pin below), so at the same revision its snapshot is not a
        /// core's: it must write nothing and warn about nothing, and still stop.
        @Test
        void stopFlushed_writesNothingAndStaysQuiet_forAPartialReplica() {
            var remote = bareRemote(temp.resolve("remote.git"));
            var node = follower(remote, 1, "worker");

            node.apply(ConfigKey.forKey("a"), ConfigValue.configValue("a", "1"));

            var stopped = settle(node.service().stopFlushed(DEADLINE, KvBackupService.Replica.PARTIAL));

            assertThat(stopped.isSuccess()).isTrue();
            assertThat(remoteBranchExists(remote)).as("a partial replica never writes the backup").isFalse();
            assertThat(node.warnings()).isEmpty();
        }

        /// Probe P-C (#2506): the worker replica feed excludes the cluster configuration, which the backup contains. If this goes red the
        /// exclusion set changed and `Replica.PARTIAL` may no longer be needed (or a new excluded key needs the same care).
        @Test
        void theWorkerReplicaFeed_excludesABackedUpKey_soAWorkerStateIsPartial() {
            var key = AetherKey.ClusterConfigKey.clusterConfigKey(1);

            assertThat(BackupEntryCodec.isBackedUp(key)).isTrue();
            assertThat(ReplicaFilter.replicaFilter().excludes(key)).isTrue();
        }

        /// The stop flush settles its outcome like any flush: another cluster owning the head ends this node FORKED, loudly, besides the stop warning.
        @Test
        void stopFlushed_entersTheForkedStatus_whenAnotherClusterOwnsTheHead() {
            var remote = bareRemote(temp.resolve("remote.git"));

            otherCluster(remote, "01K4ZT9Q6W3X8Y2B7C5D1OTHER0", "other");

            var node = follower(remote, 1, "forked");

            node.apply(ConfigKey.forKey("a"), ConfigValue.configValue("a", "1"));

            var stopped = settle(node.service().stopFlushed(DEADLINE));

            assertThat(stopped.isSuccess()).isTrue();
            assertThat(node.service().status()).isEqualTo(KvBackupService.Status.FORKED);
            assertThat(node.warnings()).extracting(BackupWarning::code).contains(Code.BACKUP_FORKED, Code.BACKUP_STOP_FLUSH_FAILED);
        }

        /// A repository that cannot take the commit is a commit failure of the stop flush too, not only a stop warning.
        @Test
        void stopFlushed_entersTheCommitFailedStatus_whenTheRepositoryCannotTakeACommit() {
            var remote = bareRemote(temp.resolve("remote.git"));

            writeFile(temp.resolve("blocker"), "a file where the repository directory should be");

            var node = follower(remote, 1, "blocker/repository");

            node.apply(ConfigKey.forKey("a"), ConfigValue.configValue("a", "1"));

            var stopped = settle(node.service().stopFlushed(DEADLINE));

            assertThat(stopped.isSuccess()).isTrue();
            assertThat(node.service().status()).isEqualTo(KvBackupService.Status.COMMIT_FAILED);
            assertThat(node.warnings()).extracting(BackupWarning::code).contains(Code.BACKUP_STOP_FLUSH_FAILED);
        }

        /// The stop's deadline path stops the service while the worker is still running the flush: a repository that fails then is the stop's doing
        /// (an interrupted git, a torn-down node), not a commit failure the operator must hear about.
        @Test
        void stopFlushed_raisesNoCommitFailure_whenTheNodeIsStoppedBeforeTheWorkerRuns() {
            var remote = bareRemote(temp.resolve("remote.git"));

            writeFile(temp.resolve("blocker"), "a file where the repository directory should be");

            var node = follower(remote, 1, "blocker/repository");

            node.apply(ConfigKey.forKey("a"), ConfigValue.configValue("a", "1"));

            var stopping = node.service().stopFlushed(DEADLINE);

            node.service().stop();
            settle(stopping);

            assertThat(node.warnings()).extracting(BackupWarning::code).doesNotContain(Code.BACKUP_COMMIT_FAILED);
            assertThat(node.service().status()).isEqualTo(KvBackupService.Status.CURRENT);
        }

        /// A role exclusion is not a skipped flush (the partial replica never had authority over the backup): one INFO line names the reason, and
        /// no operator warning is raised.
        @Test
        void stopFlushed_logsOneInfoLine_forAPartialReplica() {
            var remote = bareRemote(temp.resolve("remote.git"));
            var node = follower(remote, 1, "worker");

            node.apply(ConfigKey.forKey("a"), ConfigValue.configValue("a", "1"));

            try (var capture = LogCapture.capture(KvBackupService.class, Level.INFO, true)) {
                settle(node.service().stopFlushed(DEADLINE, KvBackupService.Replica.PARTIAL));

                assertThat(capture.entries()).filteredOn(entry -> entry.level() == Level.INFO)
                                             .singleElement()
                                             .satisfies(entry -> assertThat(entry.message()).contains("partial replica", "no authority"));
            }
            assertThat(node.warnings()).isEmpty();
        }

        /// A worker interrupted by the stop's deadline fails its git calls with the interruption: that is the stop's doing, not a commit failure.
        @Test
        void stopFlushed_raisesNoCommitFailure_whenTheWorkerIsInterruptedMidFlush() {
            var remote = bareRemote(temp.resolve("remote.git"));
            var node = follower(remote, 1, "interrupted");

            node.apply(ConfigKey.forKey("a"), ConfigValue.configValue("a", "1"));

            var stopping = node.service().stopFlushed(DEADLINE);

            Thread.currentThread().interrupt();
            try {
                scheduler.advance(0);
            } finally {
                Thread.interrupted();
            }
            settle(stopping);

            assertThat(node.warnings()).extracting(BackupWarning::code).doesNotContain(Code.BACKUP_COMMIT_FAILED);
        }

        /// Two nodes creating the backup branch at once: the loser's tracking ref is still absent when it is rejected, and it must decide again, not give up.
        @Test
        void stopFlushed_landsTheWrite_whenAnotherNodeCreatesTheBranchFirst() {
            var remote = bareRemote(temp.resolve("remote.git"));
            var peerRemote = bareRemote(temp.resolve("peer-remote.git"));
            var peer = follower(peerRemote, 1, "peer");

            settle(peer.service().stopFlushed(DEADLINE));

            var node = follower(remote, 1, "second");
            var key = ConfigKey.forKey("second-node");

            node.apply(key, ConfigValue.configValue("second-node", "v"));
            installBranchCreatingHook(node.service(), remote, temp.resolve("peer"));

            var stopped = settle(node.service().stopFlushed(DEADLINE));

            assertThat(stopped.isSuccess()).isTrue();
            assertThat(remoteDocument(remote).entries()).containsKey(key);
            assertThat(node.warnings()).isEmpty();
        }

        private void assertFiveNodesLeaveTheHighest(boolean ascending) {
            var remote = bareRemote(temp.resolve("remote.git"));
            var nodes = new ArrayList<OtherCluster>();

            for (var applied = 1; applied <= 5; applied++) {
                nodes.add(followerAfter(remote, applied, "node-" + applied));
            }

            var stopping = new ArrayList<Promise<org.pragmatica.lang.Unit>>();
            var order = ascending ? nodes : nodes.reversed();

            order.forEach(node -> stopping.add(node.service().stopFlushed(DEADLINE)));
            stopping.forEach(stop -> assertThat(settle(stop).isSuccess()).isTrue());

            assertThat(remoteDocument(remote).entries()).containsKey(ConfigKey.forKey("entry-5"));
            assertThat(remoteDocument(remote).header().revision()).isEqualTo(nodes.getLast().store().committedRevision());
            assertThat(nodes).allSatisfy(node -> assertThat(node.warnings()).isEmpty());
        }

        @Test
        void stopFlushed_isANoOp_whenAlreadyStopped() {
            var service = leaderService(Option.some(bareRemote(temp.resolve("remote.git"))));

            service.stop();

            assertThat(service.stopFlushed(DEADLINE).await().isSuccess()).isTrue();
            assertThat(warnings).isEmpty();
        }
    }

    /// #3464: the write paths read git through the three-valued reads. A read git cannot answer fails the flush, which retries; it never reads as
    /// "absent", so nothing is committed, reset or reported over a state that could not be read. Each test arms its shim only after a control phase.
    @Nested
    class WriteReads {
        /// A queued local commit, then `show-ref` fails: the flush commits nothing and the head stays the queued commit. The old read never ran
        /// `show-ref` (it took `rev-parse HEAD`) and committed.
        @Test
        void aFlushOverAnUnreadableLocalBranch_commitsNothing_andFails() {
            var armed = temp.resolve("armed");
            var service = shimmedLeaderService(Option.some(temp.resolve("late.git").toString()),
                                               1,
                                               GitBackupRepositoryTest.gitShim(temp.resolve("bin"), "show-ref", failsWhileArmed(armed, "*")));

            put(service, ConfigKey.forKey("a"), ConfigValue.configValue("a", "1"));
            scheduler.runUntilIdle(10);

            assertThat(localCommitCount()).as("control: the leadership flush and the change, both queued").isEqualTo(2);
            var queued = localHeadId();

            writeFile(armed, "");
            put(service, ConfigKey.forKey("b"), ConfigValue.configValue("b", "2"));
            scheduler.runUntilIdle(10);

            assertThat(localHeadId()).as("nothing committed over an unreadable local branch").isEqualTo(queued);
            assertThat(service.status()).isEqualTo(KvBackupService.Status.COMMIT_FAILED);
        }

        /// A re-run after a refused push finds its declaration committed locally; when `ls-tree` cannot list the local head, the re-run fails as
        /// unreadable and the head stays: an unreadable tree is not a tree without the declaration.
        @Test
        void declareGenesis_reRunOverAnUnlistableLocalHead_failsAsUnreadable_andKeepsTheHead() {
            var remote = bareRemote(temp.resolve("remote.git"));
            var armed = temp.resolve("armed");

            seedRemote(remote, BackupHeader.backupHeader("another-cluster", 3, INCARNATION_ID, 40));
            var service = shimmedLeaderService(Option.some(remote),
                                               1,
                                               GitBackupRepositoryTest.gitShim(temp.resolve("bin"), "ls-tree", failsWhileArmed(armed, "*\" HEAD\"")));
            var hook = installRefusingHook(remote);

            var first = settle(BackupGenesis.backupGenesis(service, LEADER_NODE)
                                     .declare(commands -> applyAndNotify(service, commands)));

            assertThat(first.isFailure()).as("control: the remote refused the push").isTrue();
            deleteFile(hook);
            var head = localHeadId();

            writeFile(armed, "");
            var second = settle(BackupGenesis.backupGenesis(service, LEADER_NODE)
                                      .declare(commands -> applyAndNotify(service, commands)));

            assertThat(failureOf(second).message()).contains("git could not be read");
            assertThat(localHeadId()).as("the head is kept").isEqualTo(head);
        }

        /// The local declaration, when `show` cannot read it, is a failure, never "no declaration".
        @Test
        void localDeclaration_whenGitCannotShowIt_isAFailure_notNone() {
            var armed = temp.resolve("armed");
            var repository = GitBackupRepository.gitBackupRepository(temp.resolve("local"), Option.none(), "backup", TimeSpan.timeSpan(30).seconds());

            repository.prepare()
                      .flatMap(_ -> repository.commitFile(GitBackupRepository.DECLARATION, LINEAGE + " 2\n", "declare"))
                      .onFailure(cause -> Assertions.fail(cause.message()));
            var service = shimmedService(Option.none(),
                                         GitBackupRepositoryTest.gitShim(temp.resolve("bin"), "show", failsWhileArmed(armed, "*")));

            assertThat(service.localDeclaration()
                              .unwrap()
                              .isPresent()).as("control: the committed declaration reads").isTrue();
            writeFile(armed, "");

            assertThat(failureOf(service.localDeclaration()).message()).contains("git could not be read");
        }

        /// The remote head's declaration, when `show` cannot read it, fails the flush: no write and no gate is decided on a declaration that could
        /// not be read. Disarmed (the control), the same declaration authorizes the write.
        @Test
        void aRemoteDeclarationGitCannotShow_failsTheFlush_andNeitherWritesNorGates() {
            var remote = bareRemote(temp.resolve("remote.git"));
            var armed = temp.resolve("armed");

            seedRemote(remote, BackupHeader.backupHeader("another-cluster", 1, INCARNATION_ID, 40));
            seedDeclaration(remote, LINEAGE + " 2\n");
            writeFile(armed, "");
            var service = shimmedLeaderService(Option.some(remote),
                                               2,
                                               GitBackupRepositoryTest.gitShim(temp.resolve("bin"),
                                                                               "show",
                                                                               failsWhileArmed(armed, "*:" + GitBackupRepository.DECLARATION)));

            put(service, ConfigKey.forKey("a"), ConfigValue.configValue("a", "1"));
            scheduler.runUntilIdle(10);

            assertThat(service.status()).isEqualTo(KvBackupService.Status.COMMIT_FAILED);
            assertThat(remoteDocument(remote).header()
                                             .lineageId()).as("nothing written").isEqualTo("another-cluster");

            deleteFile(armed);
            scheduler.runUntilIdle();

            assertThat(remoteDocument(remote).header()
                                             .lineageId()).as("control: the declaration authorizes the write").isEqualTo(LINEAGE);
            assertThat(service.status()).isEqualTo(KvBackupService.Status.CURRENT);
        }

        /// A queued local commit, then another writer moves the remote; when `merge-base` cannot say whether the local branch contains the remote
        /// head, the queued commit survives: only a definite "not contained" (exit 1) resets the local branch onto the remote head.
        @Test
        void aQueuedCommit_survivesAnUnreadableAncestry() {
            var remote = bareRemote(temp.resolve("remote.git"));
            var armed = temp.resolve("armed");
            var service = shimmedLeaderService(Option.some(remote),
                                               1,
                                               GitBackupRepositoryTest.gitShim(temp.resolve("bin"), "merge-base", failsWhileArmed(armed, "*")));
            var hook = installRefusingHook(remote);

            put(service, ConfigKey.forKey("a"), ConfigValue.configValue("a", "1"));
            scheduler.runUntilIdle(10);
            deleteFile(hook);

            assertThat(localCommitCount()).as("control: the leadership flush landed, the change is queued").isEqualTo(2);
            assertThat(commitCount(remote)).isEqualTo(1);
            var queued = localHeadId();

            seedRemoteOnTop(remote, BackupHeader.backupHeader(LINEAGE, 1, INCARNATION_ID, 1));
            writeFile(armed, "");
            put(service, ConfigKey.forKey("b"), ConfigValue.configValue("b", "2"));
            scheduler.runUntilIdle(10);

            assertThat(localHeadId()).as("the queued commit survives").isEqualTo(queued);
            assertThat(service.status()).isEqualTo(KvBackupService.Status.COMMIT_FAILED);
        }

        /// Every push rejected (a stale server-side lock), and the tracking ref's commit cannot be read: the flush fails, never a rejection against a
        /// stand-in head (which a second unreadable read would match, reading a race as a repeated refusal).
        @Test
        void aRejectedPush_whoseHeadCannotBeRead_failsTheFlush_notARejection() {
            var remote = bareRemote(temp.resolve("remote.git"));
            var armed = temp.resolve("armed");
            var service = shimmedLeaderService(Option.some(remote),
                                               1,
                                               GitBackupRepositoryTest.gitShim(temp.resolve("bin"), "rev-parse", failsWhileArmed(armed, "*")));

            assertThat(commitCount(remote)).as("control: the leadership flush landed").isEqualTo(1);
            writeFile(Path.of(remote).resolve("refs/heads/backup.lock"), "");
            writeFile(armed, "");
            put(service, ConfigKey.forKey("a"), ConfigValue.configValue("a", "1"));
            scheduler.runUntilIdle(10);

            assertThat(commitCount(remote)).as("every push was rejected").isEqualTo(1);
            assertThat(service.status()).isEqualTo(KvBackupService.Status.COMMIT_FAILED);
            assertThat(warnings).extracting(BackupWarning::code)
                                .doesNotContain(Code.BACKUP_PUSH_FAILING);
        }

        /// A remote with no backup branch when it was read leaves no tracking ref; a rejected push against it is a rejection at the no-remote-head
        /// identity (two pushers creating the branch at once is a race like any other), never a failed read.
        @Test
        void aRejectedPush_toARemoteWithNoBranchYet_isARejection_notAFailedRead() {
            var remote = bareRemote(temp.resolve("remote.git"));

            writeFile(Path.of(remote).resolve("refs/heads/backup.lock"), "");
            var service = leaderService(Option.some(remote));

            scheduler.runUntilIdle(10);

            assertThat(remoteBranchExists(remote)).as("every push was rejected").isFalse();
            assertThat(service.status()).isNotEqualTo(KvBackupService.Status.COMMIT_FAILED);
            assertThat(warnings).extracting(BackupWarning::code)
                                .doesNotContain(Code.BACKUP_COMMIT_FAILED);
        }

        /// A local commit the remote does not have, on top of the remote head (local STRICTLY ahead, ancestry readable: `merge-base` exits 0): the
        /// flush must not reset it away. Pins the contained arm of the ancestry read; the commit's own subject tells it from a recommitted one.
        @Test
        void aLocalCommitAheadOfTheRemote_survivesTheFlush_andIsPushed() {
            var remote = bareRemote(temp.resolve("remote.git"));
            var service = leaderService(Option.some(remote));

            assertThat(commitCount(remote)).as("control: the leadership flush landed").isEqualTo(1);
            commitLocalOnly();
            put(service, ConfigKey.forKey("b"), ConfigValue.configValue("b", "2"));
            scheduler.runUntilIdle(10);

            assertThat(remoteSubjects(remote)).as("the local-only commit was not reset away").contains("local-only");
            assertThat(commitCount(remote)).as("leadership flush, local-only, b").isEqualTo(3);
            assertThat(service.status()).isEqualTo(KvBackupService.Status.CURRENT);
        }

        /// The opposite: another writer moved the remote past what the local branch holds (not contained: `merge-base` exits 1), so the flush resets
        /// the local-only commit away and writes on top of the remote head.
        @Test
        void aRemoteHeadTheLocalBranchDoesNotContain_resetsTheLocalCommitAway() {
            var remote = bareRemote(temp.resolve("remote.git"));
            var service = leaderService(Option.some(remote));

            commitLocalOnly();
            seedRemoteOnTop(remote, BackupHeader.backupHeader(LINEAGE, 1, INCARNATION_ID, 1));
            put(service, ConfigKey.forKey("b"), ConfigValue.configValue("b", "2"));
            scheduler.runUntilIdle(10);

            assertThat(remoteSubjects(remote)).as("the local-only commit was reset away").doesNotContain("local-only");
            assertThat(commitCount(remote)).as("leadership flush, the other writer, b on top").isEqualTo(3);
            assertThat(service.status()).isEqualTo(KvBackupService.Status.CURRENT);
        }

        /// A remote whose head cannot be fetched is UNREACHABLE (the kept guess: a failed remote read is a push that cannot land yet, not a local
        /// head to push from): nothing is pushed while the fetch fails, though a push would have worked; the first reachable flush carries the queue.
        @Test
        void aRemoteThatCannotBeRead_isUnreachable_andNothingIsPushed_untilItCan() {
            var remote = bareRemote(temp.resolve("remote.git"));
            var armed = temp.resolve("armed");
            var service = shimmedLeaderService(Option.some(remote),
                                               1,
                                               GitBackupRepositoryTest.gitShim(temp.resolve("bin"), "fetch", failsWhileArmed(armed, "*")));

            assertThat(commitCount(remote)).as("control: the leadership flush landed").isEqualTo(1);
            writeFile(armed, "");
            put(service, ConfigKey.forKey("a"), ConfigValue.configValue("a", "1"));
            scheduler.runUntilIdle(10);

            assertThat(commitCount(remote)).as("nothing was pushed while the remote head could not be read").isEqualTo(1);
            assertThat(localCommitCount()).as("the change is queued").isEqualTo(2);
            assertThat(service.status()).isEqualTo(KvBackupService.Status.PUSH_FAILING);

            deleteFile(armed);
            scheduler.runUntilIdle();

            assertThat(commitCount(remote)).as("control: the reachable flush pushed the queue").isEqualTo(2);
            assertThat(service.status()).isEqualTo(KvBackupService.Status.CURRENT);
        }

        /// With no remote the local head's declaration is read with its document (#3464): a foreign-lineage head is gated unless its declaration
        /// authorizes this cluster, so a declaration read as "none" would gate a write the operator declared.
        @Test
        void theLocalHeadsDeclaration_authorizesTheWrite_whenThereIsNoRemote() {
            var repository = GitBackupRepository.gitBackupRepository(temp.resolve("local"), Option.none(), "backup", TimeSpan.timeSpan(30).seconds());
            var foreign = CODEC.encode(40,
                                       Map.of(ClusterIncarnationKey.clusterIncarnationKey(),
                                              ClusterIncarnationValue.clusterIncarnationValue("another-cluster", 1, INCARNATION_ID)))
                               .unwrap();

            repository.prepare()
                      .flatMap(_ -> repository.commitFile(GitBackupRepository.FILE, foreign, "foreign head"))
                      .flatMap(_ -> repository.commitFile(GitBackupRepository.DECLARATION, LINEAGE + " 1\n", "declare"))
                      .onFailure(cause -> Assertions.fail(cause.message()));
            var service = leaderService(Option.none());

            assertThat(CODEC.decode(git(temp.resolve("local"), "show", "HEAD:" + GitBackupRepository.FILE))
                            .unwrap()
                            .header()
                            .lineageId()).as("the declared cluster wrote over the foreign head").isEqualTo(LINEAGE);
            assertThat(service.status()).isNotEqualTo(KvBackupService.Status.GATED);
        }

        /// A rejection names the remote head it lost against: the commit the remote-tracking ref points at, which is neither the local head
        /// (a queued commit makes them differ), nor `HEAD`, nor the no-remote-head stand-in. A caller that decides again compares exactly this value.
        @Test
        void aRejectedPush_isRecordedAgainstTheRemoteTrackingHeadsCommit() {
            var remote = bareRemote(temp.resolve("remote.git"));
            var service = leaderService(Option.some(remote));

            commitLocalOnly();
            service.repository()
                   .restoreRef()
                   .onFailure(cause -> Assertions.fail(cause.message()));
            var tracked = git(temp.resolve("local"), "rev-parse", "refs/remotes/origin/backup").strip();

            assertThat(tracked).as("the tracking ref and the local head differ").isNotEqualTo(localHeadId());
            assertThat(pushNotLanded(service, GitBackupRepository.BackupRepositoryError.PushRejected.FACTORY.apply("not a fast-forward"))
                               .rejectedAt()).isEqualTo(Option.some(tracked));
        }

        /// A remote that had no backup branch when it was read leaves no tracking ref; a rejection against it is recorded at the stand-in identity
        /// `no remote head`, which is a value of its own (neither blank nor a commit id), so that two such rejections compare equal.
        @Test
        void aRejectedPush_toARemoteWithNoTrackingRef_isRecordedAtTheNoRemoteHeadStandIn() {
            var remote = bareRemote(temp.resolve("remote.git"));

            writeFile(Path.of(remote).resolve("refs/heads/backup.lock"), "");
            var service = leaderService(Option.some(remote));

            assertThat(pushNotLanded(service, GitBackupRepository.BackupRepositoryError.PushRejected.FACTORY.apply("not a fast-forward"))
                               .rejectedAt()).isEqualTo(Option.some("no remote head"));
        }

        /// A plain push failure (the remote is down, a hook refuses) is not a rejection: no remote head is named, so the stop path does not read
        /// it as a lost race and does not decide again.
        @Test
        void aPlainPushFailure_isNotARejection_soItNamesNoRemoteHead() {
            var remote = bareRemote(temp.resolve("remote.git"));
            var service = leaderService(Option.some(remote));
            var outcome = pushNotLanded(service, GitBackupRepository.BackupRepositoryError.GitFailed.FACTORY.apply("push", 1, "refused by policy"));

            assertThat(outcome.kind()).isEqualTo(KvBackupService.OutcomeKind.PUSH_FAILED);
            assertThat(outcome.rejectedAt()).as("a push failure carries no remote head").isEqualTo(Option.none());
            assertThat(outcome.detail().isPresent()).isTrue();
        }
    }

    /// O-1219-ENC-B invariant W1: `EncryptionMarkerCoveredKey(ns)` is attested only after a push to a REMOTE landed a capture holding
    /// `EncryptionMarkerKey(ns) = true` (and not already its attestation). A local-only commit, an unreachable or refusing remote, a capture
    /// without the marker or with the marker false never attests.
    @Nested
    class MarkerCoverageAttestation {
        private static final String NAMESPACE = "orders-ns";
        private static final TimeSpan DEADLINE = TimeSpan.timeSpan(5).seconds();

        @Test
        void noRemote_isALocalCommitOnly_andNeverAttests() {
            var service = attestingLeaderService(Option.none());

            put(service, marker(), EncryptionMarkerValue.encryptionMarkerValue(true));
            scheduler.runUntilIdle();

            assertThat(localCommitCount()).as("control: the marker was committed locally").isEqualTo(2);
            assertThat(attested).as("a local commit is not a kept backup").isEmpty();
        }

        @Test
        void unreachableRemote_neverAttests() {
            var service = attestingLeaderService(Option.some(temp.resolve("absent.git").toString()));

            put(service, marker(), EncryptionMarkerValue.encryptionMarkerValue(true));
            scheduler.advance(TIMING.quietMillis());

            assertThat(attested).isEmpty();
        }

        @Test
        void refusingRemote_neverAttests() {
            var remote = bareRemote(temp.resolve("remote.git"));
            var service = attestingLeaderService(Option.some(remote));

            installRefusingHook(remote);
            put(service, marker(), EncryptionMarkerValue.encryptionMarkerValue(true));
            scheduler.advance(TIMING.quietMillis());

            assertThat(commitCount(remote)).as("control: only the leadership flush landed").isEqualTo(1);
            assertThat(attested).as("a failed push attests nothing").isEmpty();
        }

        @Test
        void pushedCaptureWithoutTheMarker_neverAttests() {
            var remote = bareRemote(temp.resolve("remote.git"));
            var service = attestingLeaderService(Option.some(remote));

            put(service, ConfigKey.forKey("a"), ConfigValue.configValue("a", "1"));
            scheduler.runUntilIdle();

            assertThat(commitCount(remote)).as("control: the push landed").isEqualTo(2);
            assertThat(attested).isEmpty();
        }

        @Test
        void pushedCaptureWithTheMarkerFalse_neverAttests() {
            var remote = bareRemote(temp.resolve("remote.git"));
            var service = attestingLeaderService(Option.some(remote));

            put(service, marker(), EncryptionMarkerValue.encryptionMarkerValue(false));
            scheduler.runUntilIdle();

            assertThat(commitCount(remote)).as("control: the push landed").isEqualTo(2);
            assertThat(attested).as("a keyless namespace needs no kept backup").isEmpty();
        }

        @Test
        void pushedCaptureWithTheMarkerTrue_attestsItsNamespaceOnce() {
            var remote = bareRemote(temp.resolve("remote.git"));
            var service = attestingLeaderService(Option.some(remote));

            put(service, marker(), EncryptionMarkerValue.encryptionMarkerValue(true));
            scheduler.runUntilIdle();

            assertThat(remoteDocument(remote).entries()).as("control: the remote head holds the marker")
                                                        .containsEntry(marker(), EncryptionMarkerValue.encryptionMarkerValue(true));
            assertThat(attested).containsExactly(NAMESPACE);
        }

        @Test
        void pushedCaptureAlreadyHoldingTheAttestation_isNotAttestedAgain() {
            var remote = bareRemote(temp.resolve("remote.git"));
            var service = attestingLeaderService(Option.some(remote));

            put(service, marker(), EncryptionMarkerValue.encryptionMarkerValue(true));
            put(service, covered(), EncryptionMarkerCoveredValue.encryptionMarkerCoveredValue());
            scheduler.runUntilIdle();

            assertThat(commitCount(remote)).as("control: the push landed").isEqualTo(2);
            assertThat(attested).isEmpty();
        }

        /// C-ENC-B-CENSUS Q4: a non-leader's graceful-stop flush also attests, because its push is real and holds the capture.
        @Test
        void nonLeaderStopFlush_pushingAMarkerTrueCapture_attestsItsNamespace() {
            var remote = bareRemote(temp.resolve("remote.git"));
            var service = attestingLeaderService(Option.some(remote));

            put(service, marker(), EncryptionMarkerValue.encryptionMarkerValue(true));
            service.onLeaderChange(leaderChange(false));

            var stopped = settle(service.stopFlushed(DEADLINE));

            assertThat(stopped.isSuccess()).isTrue();
            assertThat(remoteDocument(remote).entries()).as("control: the stop flush pushed the marker")
                                                        .containsEntry(marker(), EncryptionMarkerValue.encryptionMarkerValue(true));
            assertThat(attested).containsExactly(NAMESPACE);
        }

        /// C-ENCB-REATTEST: a failed attestation write does not wait for the next push (on a quiet cluster that can be never): the
        /// existing tick retries it until it commits, and counts each retry.
        @Test
        void failedAttestation_withNoFurtherPush_commitsOnARetryTick() {
            var remote = bareRemote(temp.resolve("remote.git"));
            var failures = new AtomicInteger(1);
            var service = attestingLeaderService(Option.some(remote), namespace -> failFirstThenCommit(failures, namespace));

            put(service, marker(), EncryptionMarkerValue.encryptionMarkerValue(true));
            scheduler.advance(TIMING.quietMillis());

            assertThat(failures.get()).as("control: the first attestation write failed").isZero();
            assertThat(kvStore.get(covered())).as("control: nothing committed yet").isEqualTo(Option.none());

            scheduler.runUntilIdle(10);

            assertThat(commitCount(remote)).as("no further push followed").isEqualTo(2);
            assertThat(kvStore.get(covered())).as("the retry committed the attestation")
                                              .isEqualTo(Option.some(EncryptionMarkerCoveredValue.encryptionMarkerCoveredValue()));
            assertThat(service.attestationRetries()).isEqualTo(1);
        }

        private Promise<Unit> failFirstThenCommit(AtomicInteger failures, String namespace) {
            if (failures.getAndDecrement() > 0) {
                return Causes.cause("attestation write lost").promise();
            }

            applyOnly(EncryptionMarkerCoveredKey.forNamespace(namespace).unwrap(), EncryptionMarkerCoveredValue.encryptionMarkerCoveredValue());

            return Promise.unitPromise();
        }

        @Test
        void containment_namesEachMarkedNamespaceWithoutItsAttestation_inOrder() {
            var entries = Map.<AetherKey, AetherValue>of(EncryptionMarkerKey.forNamespace("b-ns").unwrap(),
                                                         EncryptionMarkerValue.encryptionMarkerValue(true),
                                                         EncryptionMarkerKey.forNamespace("a-ns").unwrap(),
                                                         EncryptionMarkerValue.encryptionMarkerValue(true),
                                                         EncryptionMarkerKey.forNamespace("covered-ns").unwrap(),
                                                         EncryptionMarkerValue.encryptionMarkerValue(true),
                                                         EncryptionMarkerCoveredKey.forNamespace("covered-ns").unwrap(),
                                                         EncryptionMarkerCoveredValue.encryptionMarkerCoveredValue(),
                                                         EncryptionMarkerKey.forNamespace("plain-ns").unwrap(),
                                                         EncryptionMarkerValue.encryptionMarkerValue(false),
                                                         ConfigKey.forKey("a"),
                                                         ConfigValue.configValue("a", "1"));

            assertThat(KvBackupService.markerNamespacesToAttest(entries)).containsExactly("a-ns", "b-ns");
        }

        @Test
        void containment_ofACaptureWithoutAMarker_isEmpty() {
            assertThat(KvBackupService.markerNamespacesToAttest(Map.of())).isEmpty();
            assertThat(KvBackupService.markerNamespacesToAttest(Map.<AetherKey, AetherValue>of(covered(), EncryptionMarkerCoveredValue.encryptionMarkerCoveredValue())))
                .as("an attestation without its marker attests nothing").isEmpty();
        }

        /// C-ENC-B-CENSUS Q2: a plain key, not write-once — the benign duplicate a flush racing the first Put produces is accepted.
        @Test
        void duplicatePutOfTheAttestation_isAccepted() {
            var value = EncryptionMarkerCoveredValue.encryptionMarkerCoveredValue();

            applyOnly(covered(), value);
            applyOnly(covered(), value);

            assertThat(covered()).as("no write-once arm").isNotInstanceOf(FencedWriteOnly.class);
            assertThat(kvStore.fencedWriteOnlyDrops()).isZero();
            assertThat(kvStore.get(covered())).isEqualTo(Option.some(value));
        }

        private EncryptionMarkerKey marker() {
            return EncryptionMarkerKey.forNamespace(NAMESPACE).unwrap();
        }

        private EncryptionMarkerCoveredKey covered() {
            return EncryptionMarkerCoveredKey.forNamespace(NAMESPACE).unwrap();
        }
    }

    private final List<String> attested = new ArrayList<>();

    /// A leader service whose marker-coverage seam records each attested namespace; the leadership flush has run.
    private KvBackupService attestingLeaderService(Option<String> remote) {
        return attestingLeaderService(remote, this::recordAttestation);
    }

    private KvBackupService attestingLeaderService(Option<String> remote, KvBackupService.MarkerCoverageAttestor attestor) {
        var repository = GitBackupRepository.gitBackupRepository(temp.resolve("local"), remote, "backup", TimeSpan.timeSpan(30).seconds());
        var service = KvBackupService.kvBackupService(kvStore,
                                                      CODEC,
                                                      repository,
                                                      scheduler,
                                                      scheduler::now,
                                                      warnings::add,
                                                      TIMING,
                                                      KvBackupServiceTest::nothingToRelease,
                                                      attestor);

        incarnation(1);
        service.onLeaderChange(leaderChange(true));
        scheduler.advance(TIMING.quietMillis());

        return service;
    }

    private Promise<Unit> recordAttestation(String namespace) {
        attested.add(namespace);

        return Promise.unitPromise();
    }

    private static void nothingToRelease() {}

    private void commitLocalOnly() {
        git(temp.resolve("local"), "-c", "user.email=s@x", "-c", "user.name=local", "commit", "--allow-empty", "--quiet", "-m", "local-only");
    }

    private static String remoteSubjects(String remote) {
        return git(Path.of(remote), "log", "--format=%s", "backup");
    }

    /// [KvBackupService]'s private `pushNotLanded`: what a failed push becomes. The stop path's loop is the only consumer of its `rejectedAt`, and
    /// no push can be made to fail with a chosen cause and a chosen remote head, so the decision is called directly.
    private static KvBackupService.Outcome pushNotLanded(KvBackupService service, Cause cause) {
        try {
            var method = KvBackupService.class.getDeclaredMethod("pushNotLanded", Cause.class);

            method.setAccessible(true);
            return (KvBackupService.Outcome) ((Result<?>) method.invoke(service, cause)).unwrap();
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    /// A shim behaviour that fails as git does (`fatal: shim` on stderr, exit 128) while `armed` exists and the arguments match the shell `pattern`,
    /// so one service runs real git until the test arms it.
    private static String failsWhileArmed(Path armed, String pattern) {
        return "if [ -e '" + armed + "' ]; then case \"$*\" in " + pattern + ") echo 'fatal: shim' >&2; exit 128;; esac; fi";
    }

    /// [#leaderService] over a shimmed git (see [#shimmedService]).
    private KvBackupService shimmedLeaderService(Option<String> remote, long incarnation, Map<String, String> environment) {
        var service = shimmedService(remote, environment);

        incarnation(incarnation);
        service.onLeaderChange(leaderChange(true));
        scheduler.advance(TIMING.quietMillis());

        return service;
    }

    private String localHeadId() {
        return git(temp.resolve("local"), "rev-parse", "HEAD").strip();
    }

    // --- helpers ---

    private KvBackupService leaderService(Option<String> remote) {
        return leaderService(remote, 1);
    }

    private KvBackupService leaderService(Option<String> remote, long incarnation) {
        var service = service(remote);

        incarnation(incarnation);
        service.onLeaderChange(leaderChange(true));
        // Exactly the leadership flush — a retry it schedules (unreachable remote) stays pending.
        scheduler.advance(TIMING.quietMillis());

        return service;
    }

    /// A leader-capable service whose release action (run by `stop`) announces itself and then waits to be released.
    private KvBackupService heldStopService(Option<String> remote, CountDownLatch entered, CountDownLatch release) {
        var repository = GitBackupRepository.gitBackupRepository(temp.resolve("local"), remote, "backup", TimeSpan.timeSpan(30).seconds());

        incarnation(1);

        return KvBackupService.kvBackupService(kvStore, CODEC, repository, scheduler, scheduler::now, warnings::add, TIMING,
                                               () -> holdUntilReleased(entered, release));
    }

    private static void holdUntilReleased(CountDownLatch entered, CountDownLatch release) {
        entered.countDown();
        try {
            release.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /// Another cluster at this test's lineage and incarnation 1, as incarnation id `incarnation id`: its own KV store,
    /// local repository and warnings, sharing the remote and the scheduler. It is its own leader.
    private OtherCluster otherCluster(String remote, String incarnationId, String localDir) {
        var cluster = newCluster(remote, incarnationId, 1, localDir);

        cluster.service().onLeaderChange(leaderChange(true));
        scheduler.advance(TIMING.quietMillis());

        return cluster;
    }

    /// A node of THIS cluster (same lineage and incarnation id, incarnation `incarnation`) that never led: its own store, repository and
    /// warnings, sharing the remote and the scheduler.
    private OtherCluster follower(String remote, long incarnation, String localDir) {
        return newCluster(remote, INCARNATION_ID, incarnation, localDir);
    }

    /// A follower that applied the first `applied` entries of the shared log (`entry-1` ... `entry-5`).
    private OtherCluster followerAfter(String remote, int applied, String localDir) {
        var node = follower(remote, 1, localDir);

        for (var index = 1; index <= applied; index++) {
            node.apply(ConfigKey.forKey("entry-" + index), ConfigValue.configValue("entry-" + index, "v"));
        }

        return node;
    }

    private OtherCluster newCluster(String remote, String incarnationId, long incarnation, String localDir) {
        var store = new KVStore<AetherKey, AetherValue>(MessageRouter.mutable(), NODE_CODEC, NODE_CODEC);
        var otherWarnings = new ArrayList<BackupWarning>();
        var repository = GitBackupRepository.gitBackupRepository(temp.resolve(localDir),
                                                                 Option.some(remote),
                                                                 "backup",
                                                                 TimeSpan.timeSpan(30).seconds());
        var service = KvBackupService.kvBackupService(store,
                                                      CODEC,
                                                      repository,
                                                      scheduler,
                                                      scheduler::now,
                                                      otherWarnings::add,
                                                      TIMING);
        var cluster = new OtherCluster(store, service, otherWarnings);

        cluster.apply(ClusterIncarnationKey.clusterIncarnationKey(),
                      ClusterIncarnationValue.clusterIncarnationValue(LINEAGE, incarnation, incarnationId));

        return cluster;
    }

    /// A client-side pre-push hook that, once, pushes `peerDir`'s branch to the (still empty) remote just before git sends the push: another node got
    /// there first and created the backup branch.
    private void installBranchCreatingHook(KvBackupService service, String remote, Path peerDir) {
        service.repository().prepare().onFailure(cause -> Assertions.fail(cause.message()));
        var hook = service.repository().dir().resolve(".git").resolve("hooks").resolve("pre-push");
        var done = temp.resolve("branch-created");

        writeFile(hook,
                  "#!/bin/sh\nunset GIT_DIR GIT_WORK_TREE GIT_INDEX_FILE\n[ -f '" + done + "' ] && exit 0\ntouch '" + done + "'\n"
                  + "git -C '" + peerDir + "' push --quiet '" + remote + "' HEAD:refs/heads/backup\nexit 0\n");
        try {
            Files.setPosixFilePermissions(hook, PosixFilePermissions.fromString("rwxr-xr-x"));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /// A client-side pre-push hook that, for the first `times` pushes of `service`'s repository, advances the remote from a scratch clone
    /// (an empty commit) just before git sends the push: the push is then a genuine non-fast-forward, `times` times in a row.
    private void installRacingHook(KvBackupService service, String remote, int times) {
        service.repository().prepare().onFailure(cause -> Assertions.fail(cause.message()));

        var counter = temp.resolve("racing-hook.count");
        var hook = service.repository().dir().resolve(".git").resolve("hooks").resolve("pre-push");

        writeFile(hook,
                  "#!/bin/sh\nunset GIT_DIR GIT_WORK_TREE GIT_INDEX_FILE\nC='" + counter + "'\nN=$(cat \"$C\" 2>/dev/null || echo 0)\n"
                  + "[ \"$N\" -ge " + times + " ] && exit 0\necho $((N+1)) > \"$C\"\nD=$(mktemp -d)\n"
                  + "git clone --quiet --branch backup '" + remote + "' \"$D/c\" && git -C \"$D/c\" -c user.email=s@x -c user.name=racer commit --quiet --allow-empty -m race"
                  + " && git -C \"$D/c\" push --quiet origin backup\nrm -rf \"$D\"\nexit 0\n");
        try {
            Files.setPosixFilePermissions(hook, PosixFilePermissions.fromString("rwxr-xr-x"));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private record OtherCluster(KVStore<AetherKey, AetherValue> store, KvBackupService service, List<BackupWarning> warnings) {
        void apply(AetherKey key, AetherValue value) {
            store.processCommitted(store.createBatch(List.of(committedWrite(key, value))), store.committedRevision() + 1);
        }

        void put(AetherKey key, AetherValue value) {
            var old = store.get(key);

            apply(key, value);
            service.onValuePut(new ValuePut<>(new KVCommand.Put<>(key, value), old));
        }
    }

    private KvBackupService service(Option<String> remote) {
        return service(remote, "local");
    }

    /// A service whose local repository is `localDir` — a second node's leader has its own.
    private KvBackupService service(Option<String> remote, String localDir) {
        var repository = GitBackupRepository.gitBackupRepository(temp.resolve(localDir),
                                                                 remote,
                                                                 "backup",
                                                                 TimeSpan.timeSpan(30).seconds());

        return KvBackupService.kvBackupService(kvStore, CODEC, repository, scheduler, scheduler::now, warnings::add, TIMING);
    }

    /// A service whose git runs with `environment` (a shimmed `git` on the PATH).
    private KvBackupService shimmedService(String remote, Map<String, String> environment) {
        return shimmedService(Option.some(remote), environment);
    }

    private KvBackupService shimmedService(Option<String> remote, Map<String, String> environment) {
        var repository = GitBackupRepository.gitBackupRepository(temp.resolve("local"),
                                                                 remote,
                                                                 "backup",
                                                                 TimeSpan.timeSpan(30).seconds(),
                                                                 environment);

        repository.prepare()
                  .onFailure(cause -> Assertions.fail(cause.message()));
        return KvBackupService.kvBackupService(kvStore, CODEC, repository, scheduler, scheduler::now, warnings::add, TIMING);
    }

    private void incarnation(long incarnation) {
        applyOnly(ClusterIncarnationKey.clusterIncarnationKey(),
                  ClusterIncarnationValue.clusterIncarnationValue(LINEAGE, incarnation, INCARNATION_ID));
    }

    private void put(KvBackupService service, AetherKey key, AetherValue value) {
        var old = kvStore.get(key);
        var put = new KVCommand.Put<>(key, value);

        applyOnly(key, value);
        service.onValuePut(new ValuePut<>(put, old));
    }

    private void remove(KvBackupService service, AetherKey key) {
        var old = kvStore.get(key);
        var remove = new KVCommand.Remove<>(key);

        kvStore.processCommitted(kvStore.createBatch(List.of(remove)), ++slot);
        service.onValueRemove(new ValueRemove<>(remove, old));
    }

    /// Resolve a promise whose steps run on the manual scheduler: keep running scheduled work until it
    /// settles.
    /// Only work due NOW runs (the worker steps a declaration queues): a retry pending on backoff — a head
    /// ahead, a failed push — must not be spun through while waiting.
    private <T> Result<T> settle(Promise<T> promise) {
        for (int i = 0; i < 200 && !promise.isResolved(); i++) {
            scheduler.advance(0);
            pause();
        }

        return promise.await();
    }

    private static void pause() {
        try {
            Thread.sleep(10);
        } catch (InterruptedException e) {
            Thread.currentThread()
                  .interrupt();
        }
    }

    private void seedDeclaration(String remote, String declaration) {
        var clone = temp.resolve("declarer");

        git(temp, "clone", "--quiet", "--branch", "backup", remote, clone.toString());
        writeFile(clone.resolve(GitBackupRepository.DECLARATION), declaration);
        git(clone, "add", GitBackupRepository.DECLARATION);
        git(clone, "-c", "user.email=s@x", "-c", "user.name=seed", "commit", "--quiet", "-m", "declare");
        git(clone, "push", "--quiet", "origin", "backup");
    }

    private static Cause failureOf(Result<?> result) {
        return result.fold(cause -> cause, _ -> Assertions.fail("expected a failure"));
    }

    /// The consensus applier as a node would run it: apply the batch (in order, one command at a time, so
    /// each notification carries the value it replaced), deliver the notifications, answer the results.
    private Promise<List<Object>> applyAndNotify(KvBackupService service, List<KVCommand<AetherKey>> commands) {
        var results = new ArrayList<Object>();

        for (var command : commands) {
            results.add(applyOneAndNotify(service, command));
        }

        return Promise.success(List.copyOf(results));
    }

    private Object applyOneAndNotify(KvBackupService service, KVCommand<AetherKey> command) {
        var old = kvStore.get(command.key());
        List<Object> results = kvStore.processCommitted(kvStore.createBatch(List.of(command)), ++slot);
        var result = results.getFirst();

        notify(service, command, old, result);

        return result;
    }

    /// A concurrent incarnation write that commits just before the declaration's batch.
    private Promise<List<Object>> concurrentWriteThenApply(KvBackupService service,
                                                           ClusterIncarnationValue concurrent,
                                                           List<KVCommand<AetherKey>> commands) {
        applyOneAndNotify(service, new KVCommand.Remove<>(ClusterIncarnationKey.clusterIncarnationKey()));
        applyOneAndNotify(service, new KVCommand.Put<>(ClusterIncarnationKey.clusterIncarnationKey(), concurrent));

        return applyAndNotify(service, commands);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void notify(KvBackupService service, KVCommand<AetherKey> command, Option<AetherValue> old, Object result) {
        switch (command) {
            case KVCommand.Put put -> service.onValuePut(new ValuePut<>(put, old));
            case KVCommand.Remove remove -> service.onValueRemove(new ValueRemove<>(remove, old));
            case KVCommand.LeaderTransaction transaction when result instanceof KVCommand.TransactionResult outcome && outcome.accepted() -> notifyMutations(service,
                                                                                                                                                          transaction);
            default -> {}
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void notifyMutations(KvBackupService service, KVCommand.LeaderTransaction<AetherKey, AetherValue> transaction) {
        for (var mutation : transaction.mutations()) {
            mutation.replacement()
                    .onPresent(value -> service.onValuePut(new ValuePut<>(new KVCommand.Put<>(mutation.key(), value),
                                                                          mutation.expected())))
                    .onEmpty(() -> service.onValueRemove(new ValueRemove<>(new KVCommand.Remove<>(mutation.key()),
                                                                           mutation.expected())));
        }
    }

    private static Path installRefusingHook(String remote) {
        var hook = Path.of(remote)
                       .resolve("hooks")
                       .resolve("pre-receive");

        writeFile(hook, "#!/bin/sh\necho refused by policy\nexit 1\n");
        try {
            Files.setPosixFilePermissions(hook, PosixFilePermissions.fromString("rwxr-xr-x"));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }

        return hook;
    }

    private static void deleteFile(Path path) {
        try {
            Files.delete(path);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void applyOnly(AetherKey key, AetherValue value) {
        kvStore.processCommitted(kvStore.createBatch(List.of(committedWrite(key, value))), ++slot);
    }

    /// A `FencedWriteOnly` key reaches the store only through `FencedWrite`: a bare `Put` of it is dropped (#4288).
    private static KVCommand<AetherKey> committedWrite(AetherKey key, AetherValue value) {
        var put = new KVCommand.Put<AetherKey, AetherValue>(key, value);

        return key instanceof FencedWriteOnly
               ? KVCommand.FencedWrite.fencedWrite(List.of(put))
               : put;
    }

    private void seedRemote(String remote, BackupHeader header) {
        seedRemote(remote, header, "seed");
    }

    /// Seed with `message` as the commit subject — [#recordedSubject] gives the one a backup commit carries.
    private void seedRemote(String remote, BackupHeader header, String message) {
        var seeder = temp.resolve("seeder-" + header.revision());

        git(temp, "clone", "--quiet", remote, seeder.toString());
        commitDocument(seeder, header, remoteBranchExists(remote), message);
    }

    private static String recordedSubject(String lineageId, long incarnation, long revision) {
        return "kv backup lineage=" + lineageId + " incarnation=" + incarnation + " revision=" + revision;
    }

    private void seedRemoteOnTop(String remote, BackupHeader header) {
        seedRemote(remote, header);
    }

    private void commitDocument(Path clone, BackupHeader header, boolean onTopOfExisting, String message) {
        var document = CODEC.encode(header.revision(),
                                    Map.of(ConfigKey.forKey("seed"),
                                           ConfigValue.configValue("seed", "x"),
                                           ClusterIncarnationKey.clusterIncarnationKey(),
                                           ClusterIncarnationValue.clusterIncarnationValue(header.lineageId(),
                                                                                           header.incarnation(), header.incarnationId())))
                            .unwrap();

        if (onTopOfExisting) {
            git(clone, "checkout", "--quiet", "-B", "backup", "origin/backup");
        } else {
            git(clone, "checkout", "--quiet", "-B", "backup");
        }
        writeFile(clone.resolve(GitBackupRepository.FILE), document);
        git(clone, "add", GitBackupRepository.FILE);
        git(clone, "-c", "user.email=s@x", "-c", "user.name=seed", "commit", "--quiet", "-m", message);
        git(clone, "push", "--quiet", "origin", "backup");
    }

    private static void writeFile(Path path, String content) {
        try {
            Files.writeString(path, content);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private BackupEntryCodec.BackupDocument remoteDocument(String remote) {
        return CODEC.decode(git(Path.of(remote), "show", "backup:" + GitBackupRepository.FILE))
                    .unwrap();
    }

    private static int commitCount(String remote) {
        return Integer.parseInt(git(Path.of(remote), "rev-list", "--count", "backup").strip());
    }

    private int localCommitCount() {
        return Integer.parseInt(git(temp.resolve("local"), "rev-list", "--count", "HEAD").strip());
    }

    private static boolean remoteBranchExists(String remote) {
        return !git(Path.of(remote), "branch", "--list", "backup").isBlank();
    }

    private static LeaderNotification.LeaderChange leaderChange(boolean local) {
        return LeaderNotification.leaderChange(Option.some(NodeId.nodeId("node-1")
                                                                 .unwrap()),
                                               local);
    }

    /// Runs scheduled tasks in due order on the calling thread, advancing a manual clock.
    static final class ManualScheduler implements KvBackupService.Scheduler {
        private final List<Task> tasks = new ArrayList<>();
        private final AtomicLong now = new AtomicLong(1_000_000);
        private long sequence;

        record Task(long dueAt, long sequence, Runnable runnable) {}

        @Override
        public void schedule(Runnable task, long delayMillis) {
            tasks.add(new Task(now.get() + delayMillis, sequence++, task));
        }

        long now() {
            return now.get();
        }

        int pending() {
            return tasks.size();
        }

        void advance(long millis) {
            var until = now.get() + millis;

            runDueUntil(until, Integer.MAX_VALUE);
            now.set(Math.max(now.get(), until));
        }

        void runUntilIdle() {
            runUntilIdle(1_000);
        }

        void runUntilIdle(int maxTasks) {
            runDueUntil(Long.MAX_VALUE, maxTasks);
        }

        private void runDueUntil(long until, int maxTasks) {
            var ran = 0;

            while (ran < maxTasks) {
                var next = tasks.stream()
                                .filter(task -> task.dueAt() <= until)
                                .min(Comparator.comparingLong(Task::dueAt)
                                               .thenComparingLong(Task::sequence));

                if (next.isEmpty()) {
                    return;
                }

                tasks.remove(next.get());
                now.set(Math.max(now.get(), next.get().dueAt()));
                next.get().runnable().run();
                ran++;
            }
        }
    }
}
