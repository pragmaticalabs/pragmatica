// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.pragmatica.serialization.FrameworkCodecs;
import org.pragmatica.serialization.SliceCodec;
import org.pragmatica.serialization.SystemTags;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;


/// Proves that the hand-assigned tag table actually COVERS the system registries, and that the
/// coverage was not recovered by grepping for `@Codec`.
///
/// Grep cannot answer this question. It found 134 annotations against 76 registered types and mixed in
/// test artifacts (`com.example.MyClass`), so a list built that way is both too long and, where it
/// matters, too short. The registries themselves are the only authority on what a system type is, and
/// building one is the only way to ask them.
///
/// `NodeCodecs` is the one registry: the orphaned `WorkerCodecs` was deleted in #503 (no production
/// caller; the four sub-registries only it composed — `MutationCodecsNode`, `BootstrapCodecsNode`,
/// `HeartbeatCodecsNode`, `NetworkCodecsNode` — hold wire types no live path sends).
class SystemCodecPinningTest {

    /// Package prefixes whose traffic the one-byte window was bought for — consensus rounds, membership
    /// gossip, DHT lookups, KV commands, stream replication, and the value objects nested inside them.
    private static final List<String> HOT_PREFIXES = List.of(
        "org.pragmatica.consensus.",
        "org.pragmatica.net.tcp.",
        "org.pragmatica.swim.",
        "org.pragmatica.dht.",
        "org.pragmatica.cluster.state.kvstore.",
        "org.pragmatica.cluster.metrics.",
        "org.pragmatica.aether.stream.",
        "org.pragmatica.lang."
    );

    /// Retired pins that sit under a hot prefix. Their types were deleted, so no message carries them; the
    /// pins stay only so the tag is never reused (SystemTags rules). A retired type is not hot.
    private static final Set<String> RETIRED_IN_HOT_PACKAGES = Set.of("org.pragmatica.consensus.rabia.VotingJournalCheckpoint",
                                                                      "org.pragmatica.consensus.rabia.VotingJournalRecord");

    /// The coverage assertion. [SliceCodec#systemCodec] refuses any type whose tag came back from the
    /// hash, so a framework codec added without a pin fails HERE, naming itself — which is why the
    /// system set never has to be rediscovered by hand.
    @Test
    void nodeCodecs_everySystemType_hasAHandAssignedTag() {
        assertDoesNotThrow(() -> NodeCodecs.nodeCodecs(FrameworkCodecs.frameworkCodecs()));
    }

    /// The wire win, stated as a property rather than as 89 numbers. Tags are VLQ-encoded, so a hot type
    /// that drifted past 127 would silently start costing a second byte on every message of the
    /// cluster's highest-frequency traffic — a regression with no other symptom.
    ///
    /// The leader pre-vote pair (#1748) is exempt like the refusals: a handful of messages per leader-loss
    /// suspicion, none in steady state, and no one-byte slot is free to give it.
    ///
    /// `AppGossip` (SWIM application gossip carrying storage prefetch hints) is exempt like the refusals: one datagram per
    /// probe round, and only when a channel has something to say (a hint needs a block read often enough to cross a
    /// threshold) -- not the per-message traffic the window was bought for, and no one-byte slot is free to give it.
    ///
    /// `CommitAdvance` (#2087) is exempt like the refusals: one small message per coalesced visible advance and one per owned
    /// partition per tick -- no more than the ack it follows -- and no one-byte slot is free to give it (every slot
    /// 0..127 is pinned, 0..20 are the primitives, and a retired tag is never reused).
    ///
    /// `BatchCommitted` (#2045) is exempt like the refusals: a voter sends it only when its committed-batch ledger refuses a
    /// proposal, none in steady state, and no one-byte slot is free to give it. `CommittedOutcome` (#4333) is exempt with it, as are
    /// the [#SUBMISSION_OUTCOME] types that carry it.
    /// The transaction refusal (#3303 RA-2: `Refusal` and its `RefusalKind`) is exempt because no one-byte slot is free to give it
    /// (every slot 0..127 is pinned, the one unpinned slot 85 sits in the worker block, and two are needed). Its cost, stated: it
    /// rides a `TransactionResult` only when the leader REFUSED the transaction (an accepted one carries an empty Option, one byte),
    /// never in steady state, and costs one extra byte per type occurrence there.
    private static final Set<String> KV_TRANSACTION_REFUSAL = Set.of("org.pragmatica.cluster.state.kvstore.KVCommand.Refusal",
                                                                     "org.pragmatica.cluster.state.kvstore.KVCommand.RefusalKind");

    /// `FencedWrite` (#3885 M1) is exempt: #3885 chose a two-byte tag for it (the one-byte window is full, 127 is
    /// `TransactionResult`). Exactly this full name; never a prefix.
    private static final Set<String> KV_FENCED_WRITE = Set.of("org.pragmatica.cluster.state.kvstore.KVCommand.FencedWrite");

    /// The outcome of a decided submission and the refusals inside it (#4334) are exempt like `BatchCommitted`: no one-byte slot is free,
    /// and they travel only in a `BatchCommitted` or in a `ForwardApplyResponse` that reports a committed or refused submission. The
    /// response to an applied forward carries an empty Option instead, so a write that succeeds pays nothing for them.
    private static final Set<String> SUBMISSION_OUTCOME = Set.of("org.pragmatica.consensus.rabia.SubmissionOutcome",
                                                                 "org.pragmatica.cluster.state.kvstore.StaleSubmission",
                                                                 "org.pragmatica.cluster.state.kvstore.IncarnationMismatch");

    /// The `provenance` package (#1596: `ProvenanceEntry` and its `ProvenanceEpoch` kinds) is exempt like the
    /// refusals: history entries, carried only by a replica catch-up answer (a handful per catch-up, none on any other read, and an empty list encodes no element tag),
    /// so it is not the per-message traffic the window was bought for -- and no one-byte slot is free to give it.
    ///
    /// The `ReadRefusal` pair (#1967) is exempt for the same reason: it rides only on a FAILED forwarded read (a refusal
    /// answers the read in place of its events, and an answer that succeeds carries none), so it is not steady-state traffic, and
    /// no one-byte slot is free to give it.
    ///
    /// The control-log forward types (#2590 P1, [#CONTROL_LOG_FORWARD], matched by full name) are exempt because no one-byte slot
    /// is free to give them. Their cost, stated: the batch-append is one message per cursor partition per writer per window
    /// (`N_nodes / W` per second, independent of the delivery rate), and P1 sends none (no user); each costs one extra byte per
    /// type occurrence -- the message, and each record and outcome in it -- next to records of tens of bytes.
    ///
    /// The A6 repair-plane types ([#A6_REPAIR_PLANE], matched by full name) are exempt because no one-byte slot is free
    /// to give them. The page pair and the verified read are not small-message traffic: a page exists only while a
    /// partition is repaired and carries up to 16 MiB, and a verified read answers with a content block. The stamp digest
    /// request IS steady-state traffic — it replaces the one-byte legacy digest request, one per owned partition per
    /// co-replica per anti-entropy round — so for it the exemption costs one byte per such message, next to a digest
    /// response that is unchanged; that cost is accepted because there is no slot to give it.
    private static final Set<String> CONTROL_LOG_FORWARD = Set.of("org.pragmatica.aether.stream.forward.ControlRecordDto",
                                                                  "org.pragmatica.aether.stream.forward.ControlOutcomeDto",
                                                                  "org.pragmatica.aether.stream.forward.ControlOutcomeDto.Kind",
                                                                  "org.pragmatica.aether.stream.forward.StreamForwardMessage.ControlAppendForward",
                                                                  "org.pragmatica.aether.stream.forward.StreamForwardMessage.ControlAppendForwardResponse");

    private static final Set<String> A6_REPAIR_PLANE = Set.of("org.pragmatica.dht.DHTMessage.StampDigestRequest",
                                                                                 "org.pragmatica.dht.DHTMessage.MigrationPageRequest",
                                                                                 "org.pragmatica.dht.DHTMessage.MigrationPageResponse",
                                                                                 "org.pragmatica.dht.DHTMessage.VerifiedReadRequest");

    /// The D1 ring types of `integrations/dht-api` (7 pins, 3240..3246, C-DHT-2) are exempt, matched by full name and never by prefix,
    /// because no one-byte slot is free to give them: every slot 0..127 is pinned, retired tags are never reused, and the wire generation
    /// is frozen to GA (O-1216-WIRE), so nothing can move to make room. Their cost, stated: two wire bytes per type occurrence. Production
    /// senders at this head:
    /// - `RingId.Global`, `RingId.Community`: `DrainSpec.ringId` (DrainSpec.java:20), itself the optional `NodeRecordValue.drain`
    ///   (AetherValue.java:895); no writer populates it yet (its writer lands later), and it rides a KV record value, not a per-lookup frame.
    /// - `CommunityId`: the optional `NodeRecordValue.communityId` (AetherValue.java:891), likewise unpopulated and not per-lookup;
    ///   also inside `RingId.Community`.
    /// - `GcStamp`, `DelSeq`, `RingVersion`, `RingView`: none in D1 (consumer D2+).
    /// No type here travels inside a DHT lookup frame (nothing under `org.pragmatica.dht` imports `dht.api`). Wave-2 DHT frames join
    /// only with their own cost line and still fail this test; the set is exactly these seven names.
    private static final Set<String> DHT_API_RING_TYPES = Set.of("org.pragmatica.dht.api.RingId.Global",
                                                                 "org.pragmatica.dht.api.RingId.Community",
                                                                 "org.pragmatica.dht.api.CommunityId",
                                                                 "org.pragmatica.dht.api.GcStamp",
                                                                 "org.pragmatica.dht.api.DelSeq",
                                                                 "org.pragmatica.dht.api.RingVersion",
                                                                 "org.pragmatica.dht.api.RingView");

    /// The five Rabia Wave 1 records of `RabiaProtocolMessage.Asynchronous` (5 pins, 3300..3304, RG, C-RAB-SEQ-1.am2) are exempt, matched by
    /// full name and never by prefix, because no one-byte slot is free to give them: every slot 0..127 is pinned, retired tags are never
    /// reused, and the wire generation is frozen to GA (O-1216-WIRE), so nothing can move to make room. Their cost, stated: two wire bytes
    /// per type occurrence. Production senders at this head:
    /// - `VoterHeartbeat`: rides every heartbeat in steady state, so two wire bytes per heartbeat.
    /// - `SyncMetaReq`, `SyncMetaResp`, `SnapshotReq`, `SnapshotResp`: ride only during catch-up, not in steady state.
    /// The set is exactly these five names; a sixth record joins only with its own cost line and an edit to the exactness assertion.
    private static final Set<String> RABIA_W1_RECORDS = Set.of("org.pragmatica.consensus.rabia.RabiaProtocolMessage.Asynchronous.VoterHeartbeat",
                                                               "org.pragmatica.consensus.rabia.RabiaProtocolMessage.Asynchronous.SyncMetaReq",
                                                               "org.pragmatica.consensus.rabia.RabiaProtocolMessage.Asynchronous.SyncMetaResp",
                                                               "org.pragmatica.consensus.rabia.RabiaProtocolMessage.Asynchronous.SnapshotReq",
                                                               "org.pragmatica.consensus.rabia.RabiaProtocolMessage.Asynchronous.SnapshotResp");

    /// The replica feed value types and the cluster directory (W-OBS W2) are exempt because no one-byte slot is free to give them
    /// (every slot 0..127 is pinned). Their cost, stated: the directory rides the `ClusterSync` ping and pong only when strictly newer than
    /// the receiver's acknowledged generation (a membership or epoch change, not steady state), and costs one extra byte per type
    /// occurrence there; a `ReplicaEntry` and its tag and anchor pairs ride the feed, which has no consumer on a worker until the next
    /// wave, and costs one extra byte per entry (plus one per anchor pair on a subscribe) next to effects of tens to thousands of bytes.
    /// The tag also rides every `ForwardApplyRequest` (#4334): one extra byte per forwarded write, next to its commands.
    private static final Set<String> W_OBS_REPLICA_FEED = Set.of("org.pragmatica.cluster.metrics.DirectoryVersion",
                                                                 "org.pragmatica.cluster.metrics.ClusterDirectory",
                                                                 "org.pragmatica.cluster.metrics.ClusterDirectory.DhtReplication",
                                                                 "org.pragmatica.cluster.state.kvstore.IncarnationTag",
                                                                 "org.pragmatica.cluster.state.kvstore.AnchorPair",
                                                                 "org.pragmatica.cluster.state.kvstore.ReplicaEntry",
                                                                 "org.pragmatica.cluster.state.kvstore.CommitRing.RefusalReason");

    /// The drain ledger's wire types (#3413, `consensus.drain`) sit in the 2963..2969 block ruled for them (G9), so each costs two wire bytes: no
    /// one-byte slot is free (every slot 0..127 is pinned). Their cost, stated: the ledger's types ride a KV transaction only when the ledger changes (a
    /// drain is accepted, started or ended), never in steady state; `ReportedInstance` (P7a) also rides the pong that carries `reported`, one extra
    /// byte per pong carrying it. Only P2's types (tags 2963..2969) are listed, `EndedAttempt` (tag 2974, #3413 G40): it rides the same ledger value, written only
    /// by an END that found no entry to end, and `DeadLife` (tag 2975, #3413 G44): written only by a DEAD of the node, so each costs two wire bytes only inside a ledger commit. A type of a later part joins only with its own cost line.
    private static final Set<String> DRAIN_LEDGER_TYPES = Set.of("org.pragmatica.consensus.drain.OpenDrain",
                                                                 "org.pragmatica.consensus.drain.DrainEnd",
                                                                 "org.pragmatica.consensus.drain.EndCause",
                                                                 "org.pragmatica.consensus.drain.Origin",
                                                                 "org.pragmatica.consensus.drain.DrainView",
                                                                 "org.pragmatica.consensus.drain.ReportedInstance",
                                                                 "org.pragmatica.consensus.drain.AcceptId",
                                                                 "org.pragmatica.consensus.drain.EndedAttempt",
                                                                 "org.pragmatica.consensus.drain.DeadLife");

    /// The stream replication and forwarding messages, pinned inside the streams reservation (3170..3239), above the one-byte window.
    private static final Set<String> STREAM_RPC_TYPES = Set.of("org.pragmatica.aether.stream.rpc.StreamRpc.ReplicateAppend",
                                                               "org.pragmatica.aether.stream.rpc.StreamRpc.ReplicateAck",
                                                               "org.pragmatica.aether.stream.rpc.StreamRpc.FetchRange",
                                                               "org.pragmatica.aether.stream.rpc.StreamRpc.FetchRangeResponse",
                                                               "org.pragmatica.aether.stream.rpc.StreamRpc.FenceProbe",
                                                               "org.pragmatica.aether.stream.rpc.StreamRpc.FenceProbeResponse",
                                                               "org.pragmatica.aether.stream.rpc.WireRecord",
                                                               "org.pragmatica.aether.stream.rpc.MismatchHint",
                                                               "org.pragmatica.aether.stream.rpc.StreamForwardRpc.ForwardAppend",
                                                               "org.pragmatica.aether.stream.rpc.StreamForwardRpc.ForwardAppendReply",
                                                               "org.pragmatica.aether.stream.rpc.StreamForwardRpc.ForwardRead",
                                                               "org.pragmatica.aether.stream.rpc.StreamForwardRpc.ForwardReadReply",
                                                               "org.pragmatica.aether.stream.rpc.ForwardRefusal",
                                                               "org.pragmatica.aether.stream.rpc.ForwardRefusal.Kind");

    /// The transaction-refusal exemption is exactly the two types ruled cold in #3303 RA-2; a third name cannot join it
    /// without this assertion being edited in the same diff.
    @Test
    void kvTransactionRefusalExemption_isExactlyRefusalAndRefusalKind() {
        assertEquals(Set.of("org.pragmatica.cluster.state.kvstore.KVCommand.Refusal",
                            "org.pragmatica.cluster.state.kvstore.KVCommand.RefusalKind"),
                     KV_TRANSACTION_REFUSAL);
    }

    /// The D1 ring-type exemption names exactly the seven pinned types 3240..3246: a renamed type must not leave a name that
    /// exempts nothing, and a new name cannot join without this assertion being edited in the same diff.
    @Test
    void dhtApiRingTypeExemption_isExactlyTheSevenPinnedTypes() {
        assertEquals(Set.of("org.pragmatica.dht.api.RingId.Global", "org.pragmatica.dht.api.RingId.Community",
                            "org.pragmatica.dht.api.CommunityId", "org.pragmatica.dht.api.GcStamp", "org.pragmatica.dht.api.DelSeq",
                            "org.pragmatica.dht.api.RingVersion", "org.pragmatica.dht.api.RingView"),
                     DHT_API_RING_TYPES);
        assertTrue(DHT_API_RING_TYPES.stream().allMatch(name -> SystemTags.TAGS.getOrDefault(name, 0) >= 3240
                                                                  && SystemTags.TAGS.getOrDefault(name, 0) <= 3246));
    }

    /// The Rabia W1 exemption names exactly the five pinned records 3300..3304: a renamed record must not leave a name that exempts
    /// nothing, a name pinned outside 3300..3339 goes red, and a sixth name cannot join without this assertion being edited in the same diff.
    @Test
    void rabiaW1RecordExemption_isExactlyTheFiveRgRecords() {
        assertEquals(Set.of("org.pragmatica.consensus.rabia.RabiaProtocolMessage.Asynchronous.VoterHeartbeat",
                            "org.pragmatica.consensus.rabia.RabiaProtocolMessage.Asynchronous.SyncMetaReq",
                            "org.pragmatica.consensus.rabia.RabiaProtocolMessage.Asynchronous.SyncMetaResp",
                            "org.pragmatica.consensus.rabia.RabiaProtocolMessage.Asynchronous.SnapshotReq",
                            "org.pragmatica.consensus.rabia.RabiaProtocolMessage.Asynchronous.SnapshotResp"),
                     RABIA_W1_RECORDS);
        assertTrue(RABIA_W1_RECORDS.stream().allMatch(name -> SystemTags.TAGS.getOrDefault(name, 0) >= 3300
                                                              && SystemTags.TAGS.getOrDefault(name, 0) <= 3339));
    }

    /// Core `Money` and `Currency` (#3010) are application value types, not protocol messages, so they are pinned in the 3370..3379
    /// block and each costs two wire bytes per occurrence.
    private static final Set<String> CORE_MONEY_TYPES = Set.of("org.pragmatica.lang.vo.Currency",
                                                               "org.pragmatica.lang.vo.Money");

    /// The money exemption names exactly the two pinned types: a renamed type must not leave a name that exempts nothing, a name
    /// pinned outside 3370..3379 goes red, and a third name cannot join without this assertion being edited in the same diff.
    @Test
    void coreMoneyExemption_isExactlyTheTwoPinnedTypes() {
        assertEquals(Set.of("org.pragmatica.lang.vo.Currency", "org.pragmatica.lang.vo.Money"), CORE_MONEY_TYPES);
        assertTrue(CORE_MONEY_TYPES.stream().allMatch(name -> SystemTags.TAGS.getOrDefault(name, 0) >= 3370 && SystemTags.TAGS.getOrDefault(name,
                                                                                                                                            0) <= 3379));
    }

    /// The DHT write version and its reading (#4617), matched by full name and never by prefix, are exempt because no one-byte
    /// slot is free to give them: every slot 0..127 is pinned or retired. Their cost, stated: they ARE steady-state traffic,
    /// carried by every DHT request, answer and entry that names a version, and each version costs two more wire bytes (one per
    /// type) than it would with one-byte tags.
    private static final Set<String> DHT_WRITE_VERSION_TYPES = Set.of("org.pragmatica.dht.version.WriteVersion",
                                                                      "org.pragmatica.dht.version.WriteVersion.Reading");

    @Test
    void dhtWriteVersionExemption_isExactlyTheTwoPinnedTypes() {
        assertEquals(Set.of("org.pragmatica.dht.version.WriteVersion", "org.pragmatica.dht.version.WriteVersion.Reading"),
                     DHT_WRITE_VERSION_TYPES);
        assertTrue(DHT_WRITE_VERSION_TYPES.stream().allMatch(name -> SystemTags.TAGS.getOrDefault(name, 0) >= 3380
                                                                     && SystemTags.TAGS.getOrDefault(name, 0) <= 3389));
    }

    @Test
    void hotProtocolTypes_fitInTheOneByteWindow() {
        var hot = SystemTags.TAGS.entrySet()
                                 .stream()
                                 .filter(entry -> !entry.getKey().endsWith(".SyncRejected") && !entry.getKey().endsWith(".HelloRefused")
                                                  && !entry.getKey().endsWith(".BatchCommitted")
                                                  && !entry.getKey().endsWith(".CommittedOutcome")
                                                  && !entry.getKey().endsWith(".IdentityRefused")
                                                  && !entry.getKey().endsWith(".AppGossip")
                                                  && !entry.getKey().endsWith(".LeaderPreVoteRequest")
                                                  && !entry.getKey().endsWith(".LeaderPreVoteResponse")
                                                  && !entry.getKey().endsWith(".CommitAdvance")
                                                  && !A6_REPAIR_PLANE.contains(entry.getKey())
                                                  && !DHT_API_RING_TYPES.contains(entry.getKey())
                                                  && !RABIA_W1_RECORDS.contains(entry.getKey())
                                                  && !CONTROL_LOG_FORWARD.contains(entry.getKey())
                                                  && !W_OBS_REPLICA_FEED.contains(entry.getKey())
                                                  && !DRAIN_LEDGER_TYPES.contains(entry.getKey())
                                                  && !STREAM_RPC_TYPES.contains(entry.getKey())
                                                  && !KV_TRANSACTION_REFUSAL.contains(entry.getKey())
                                                  && !KV_FENCED_WRITE.contains(entry.getKey())
                                                  && !SUBMISSION_OUTCOME.contains(entry.getKey())
                                                  && !CORE_MONEY_TYPES.contains(entry.getKey())
                                                  && !DHT_WRITE_VERSION_TYPES.contains(entry.getKey())
                                                  && !entry.getKey().startsWith("org.pragmatica.aether.stream.provenance.")
                                                  && !entry.getKey().startsWith("org.pragmatica.aether.stream.forward.ReadRefusal"))
                                 .filter(entry -> !RETIRED_IN_HOT_PACKAGES.contains(entry.getKey()))
                                 .filter(entry -> HOT_PREFIXES.stream().anyMatch(prefix -> entry.getKey().startsWith(prefix)))
                                 .toList();

        assertTrue(hot.size() > 60,
                   "Only %d hot types matched the prefixes — the prefixes have drifted from the table".formatted(hot.size()));

        assertTrue(hot.stream().anyMatch(entry -> entry.getKey().startsWith("org.pragmatica.consensus.rabia.RabiaProtocolMessage.")),
                   "The Rabia W1 exemption must name the five records only: the other Rabia protocol types stay in the hot window");

        hot.forEach(entry -> assertTrue(entry.getValue() <= 127,
                                        "%s is pinned to %d and now costs two wire bytes".formatted(entry.getKey(),
                                                                                                    entry.getValue())));
    }

    /// The exemption above must not be able to hide a LIVE hot type: every entry has to be pinned, and has to
    /// name a class that no longer exists. A pin name spells nested types with dots, so each binary-name
    /// spelling (`a.b.Outer$Inner`, …) is tried before the name counts as dead.
    @Test
    void retiredHotExemptions_arePinnedAndNoLongerExist() {
        assertTrue(RETIRED_IN_HOT_PACKAGES.stream().allMatch(SystemTags.TAGS::containsKey),
                   "every retired exemption must still be pinned, or it exempts nothing: " + RETIRED_IN_HOT_PACKAGES);
        RETIRED_IN_HOT_PACKAGES.forEach(name -> assertFalse(resolves(name),
                                                            "%s resolves to a live class — it is not retired, and exempting it would hide a hot type".formatted(name)));
    }

    private static boolean resolves(String pinName) {
        var candidate = pinName;

        while (true) {
            if (loads(candidate)) {
                return true;
            }

            var lastDot = candidate.lastIndexOf('.');

            if (lastDot < 0) {
                return false;
            }

            candidate = candidate.substring(0, lastDot) + "$" + candidate.substring(lastDot + 1);
        }
    }

    private static boolean loads(String binaryName) {
        try {
            Class.forName(binaryName, false, SystemCodecPinningTest.class.getClassLoader());

            return true;
        } catch (ClassNotFoundException | LinkageError e) {
            return false;
        }
    }

    /// The system parent must leave the whole user range free: a slice's hashed tag lands there, and an
    /// overlap would let a framework type shadow an application type on the wire.
    @Test
    void systemTags_neverReachIntoTheUserRange() {
        SystemTags.TAGS.forEach((name, tag) -> assertTrue(tag < SliceCodec.USER_TAG_BASE,
                                                          "%s is pinned to %d, inside the user range".formatted(name, tag)));
    }
}
