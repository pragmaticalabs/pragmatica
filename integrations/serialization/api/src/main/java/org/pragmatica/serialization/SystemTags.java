/*
 *  Copyright (c) 2020-2025 Sergiy Yevtushenko.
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
package org.pragmatica.serialization;

import java.util.HashMap;
import java.util.Map;


/// The wire-tag registry for the SYSTEM range `0..16383` — every framework and Aether protocol type,
/// pinned to a number by hand.
///
/// ## Why a registry rather than a hash
/// A tag is a WIRE CONTRACT. Two nodes disagreeing on what tag 42 means is undiagnosable corruption,
/// not a clean failure, so a tag must be stable against everything that can change around it: a class
/// rename, a package move, a change of hash function. Hash derivation gives none of that, and its
/// collision behaviour already bit us — `AetherValue.EntityCheckpointValue` and `HealthHintWire` both
/// landed on 7612 under the old derivation, poisoning `NodeCodecs` static init and erroring 48
/// unrelated tests, invisibly to the owning module's own build.
///
/// System types are ENUMERABLE and framework-owned: they do not grow with user code, so hand
/// assignment is tractable. Slice-generated types are not, and stay hash-derived in the disjoint USER
/// range — see [SliceCodec#deterministicTag].
///
/// ## Why one file
/// Uniqueness across the whole space is the property that matters, and it is only reviewable when the
/// whole space is in one place. Scattering the numbers across per-type annotations would make a
/// duplicate invisible until two nodes disagreed about a payload. [#pin] and [#rejectDuplicateTags]
/// additionally reject a duplicate name or a duplicate tag at class-init, so the invariant does not
/// rest on review alone.
///
/// ## Rules
/// - **Never renumber. Never reuse.** A retired type's tag stays retired; take the next free slot.
/// - **A rename needs a deliberate re-key.** Renaming a class leaves its old key unmatched, the type
///   falls into the USER range, and [SliceCodec#systemCodec] fails the build naming it. That is the
///   intended behaviour: the human decides whether the wire identity moved with the name.
/// - **Blocks are advisory, numbers are not.** A subsystem that outgrows its block takes the next free
///   slot in the reserved tail rather than pushing its neighbours along.
///
/// ## The range ledger
/// `wire-tag-ranges.txt`, next to this file, lists who may take which numbers. **Reserve first, then
/// allocate inside the range**: commit your ledger line before you pin a tag. `SystemTagsLedgerTest` fails
/// a pin outside every reservation and any two overlapping reservations. This file stays the single
/// authority for the numbers; the ledger only keeps parallel lanes from picking the same free one.
///
/// ## The 1-byte window
/// Tags are VLQ-encoded, so `0..127` costs ONE byte on the wire, `128..16383` costs two. `0..20` are
/// the framework primitives (`SliceCodec.TAG_*`). `21..109` is spent on the cluster's own
/// highest-frequency traffic — consensus rounds, SWIM gossip, DHT lookups, KV commands, stream
/// replication, and the value objects nested inside all of them. `113..127` is deliberately left free
/// so a future hot type can still be promoted into one byte.
public interface SystemTags {
    /// Returned by [#tagFor] for a class name that has no hand-assigned tag.
    int NOT_PINNED = -1;
    Map<String, Integer> TAGS = table();

    /// The pinned tag for `className`, or [#NOT_PINNED] when the name is not a system type.
    ///
    /// The key is the name as the annotation processor spells it — dot-separated all the way down, so a
    /// nested type reads `a.b.Outer.Inner`, not `a.b.Outer$Inner`.
    static int tagFor(String className) {
        return TAGS.getOrDefault(className, NOT_PINNED);
    }

    private static void pin(Map<String, Integer> table, int tag, String className) {
        if (tag < 0 || tag > SliceCodec.SYSTEM_TAG_MAX) {
            throw new IllegalStateException("System tag %d for %s is outside the system range [0, %d]".formatted(tag,
                                                                                                                 className,
                                                                                                                 SliceCodec.SYSTEM_TAG_MAX));
        }

        var previousTag = table.put(className, tag);

        if (previousTag != null) {
            throw new IllegalStateException("%s is pinned twice, to %d and %d".formatted(className, previousTag, tag));
        }
    }

    /// Two names on one tag is the failure this whole file exists to prevent, and it is the one a
    /// per-entry check cannot see. Checked once over the finished table, where it IS visible.
    private static void rejectDuplicateTags(Map<String, Integer> table) {
        var byTag = new HashMap<Integer, String>(table.size() * 2);

        table.entrySet()
             .stream()
             .sorted(Map.Entry.comparingByKey())
             .forEach(entry -> {
                          var previousName = byTag.put(entry.getValue(),
                                                       entry.getKey());

                          if (previousName != null) {
                              throw new IllegalStateException("Tag %d is pinned to both %s and %s".formatted(entry.getValue(),
                                                                                                             previousName,
                                                                                                             entry.getKey()));
                          }
                      });
    }

    private static Map<String, Integer> table() {
        var table = new HashMap<String, Integer>(512);
        // consensus core  [base 21]
        pin(table, 21, "org.pragmatica.consensus.NodeId");
        pin(table, 22, "org.pragmatica.consensus.StateMachine.Batch");
        pin(table, 23, "org.pragmatica.consensus.StateMachine.Batch.Id");
        // Rabia consensus protocol  [base 24]
        pin(table, 24, "org.pragmatica.consensus.rabia.ClusterConfig");
        pin(table, 25, "org.pragmatica.consensus.rabia.CorrelationId");
        pin(table, 26, "org.pragmatica.consensus.rabia.Phase");
        pin(table, 27, "org.pragmatica.consensus.rabia.RabiaPersistence.SavedState");
        pin(table, 28, "org.pragmatica.consensus.rabia.RabiaProtocolMessage.Asynchronous.NewBatch");
        pin(table, 29, "org.pragmatica.consensus.rabia.RabiaProtocolMessage.Asynchronous.SyncRequest");
        pin(table, 30, "org.pragmatica.consensus.rabia.RabiaProtocolMessage.Synchronous.Decision");
        pin(table, 31, "org.pragmatica.consensus.rabia.RabiaProtocolMessage.Synchronous.Propose");
        pin(table, 32, "org.pragmatica.consensus.rabia.RabiaProtocolMessage.Synchronous.SyncResponse");
        pin(table, 33, "org.pragmatica.consensus.rabia.RabiaProtocolMessage.Synchronous.VoteRound1");
        pin(table, 34, "org.pragmatica.consensus.rabia.RabiaProtocolMessage.Synchronous.VoteRound2");
        pin(table, 35, "org.pragmatica.consensus.rabia.StateValue");
        // cluster network protocol  [base 36]
        pin(table, 36, "org.pragmatica.consensus.net.NetworkMessage.DiscoveredNodes");
        pin(table, 37, "org.pragmatica.consensus.net.NetworkMessage.DiscoverNodes");
        pin(table, 38, "org.pragmatica.consensus.net.NetworkMessage.Hello");
        pin(table, 39, "org.pragmatica.consensus.net.NetworkMessage.KeepAlive");
        pin(table, 40, "org.pragmatica.consensus.net.NetworkMessage.KVSyncRequest");
        pin(table, 41, "org.pragmatica.consensus.net.NetworkMessage.KVSyncResponse");
        pin(table, 42, "org.pragmatica.consensus.net.NodeInfo");
        // TCP transport  [base 43]
        pin(table, 43, "org.pragmatica.net.tcp.NodeAddress");
        // SWIM membership gossip  [base 44]
        pin(table, 44, "org.pragmatica.swim.SwimConfig");
        pin(table, 45, "org.pragmatica.swim.SwimMember");
        pin(table, 46, "org.pragmatica.swim.SwimMember.MemberState");
        pin(table, 47, "org.pragmatica.swim.SwimMessage.Ack");
        pin(table, 48, "org.pragmatica.swim.SwimMessage.Announce");
        pin(table, 49, "org.pragmatica.swim.SwimMessage.MembershipUpdate");
        pin(table, 50, "org.pragmatica.swim.SwimMessage.Ping");
        pin(table, 51, "org.pragmatica.swim.SwimMessage.PingReq");
        pin(table, 52, "org.pragmatica.swim.SwimMessage.WhoAmI");
        pin(table, 53, "org.pragmatica.swim.SwimMessage.WhoAmIReply");
        // DHT protocol  [base 54]
        pin(table, 54, "org.pragmatica.dht.DHTMessage.DigestRequest");
        pin(table, 55, "org.pragmatica.dht.DHTMessage.DigestResponse");
        pin(table, 56, "org.pragmatica.dht.DHTMessage.ExistsRequest");
        pin(table, 57, "org.pragmatica.dht.DHTMessage.ExistsResponse");
        pin(table, 58, "org.pragmatica.dht.DHTMessage.GetRequest");
        pin(table, 59, "org.pragmatica.dht.DHTMessage.GetResponse");
        pin(table, 60, "org.pragmatica.dht.DHTMessage.KeyValue");
        pin(table, 61, "org.pragmatica.dht.DHTMessage.MigrationDataAck");
        pin(table, 62, "org.pragmatica.dht.DHTMessage.MigrationDataRequest");
        pin(table, 63, "org.pragmatica.dht.DHTMessage.MigrationDataResponse");
        pin(table, 64, "org.pragmatica.dht.DHTMessage.PutRequest");
        pin(table, 65, "org.pragmatica.dht.DHTMessage.PutResponse");
        pin(table, 66, "org.pragmatica.dht.DHTMessage.RemoveRequest");
        pin(table, 67, "org.pragmatica.dht.DHTMessage.RemoveResponse");
        pin(table, 68, "org.pragmatica.dht.Partition");
        // replicated KV commands  [base 69]
        pin(table, 69, "org.pragmatica.cluster.state.kvstore.KVCommand.Get");
        pin(table, 70, "org.pragmatica.cluster.state.kvstore.KVCommand.Noop");
        pin(table, 71, "org.pragmatica.cluster.state.kvstore.KVCommand.Put");
        pin(table, 72, "org.pragmatica.cluster.state.kvstore.KVCommand.Remove");
        pin(table, 73, "org.pragmatica.cluster.state.kvstore.LeaderKey");
        pin(table, 74, "org.pragmatica.cluster.state.kvstore.LeaderValue");
        // cluster health + metrics gossip  [base 75]
        pin(table, 75, "org.pragmatica.cluster.metrics.ClusterSyncMessage.ClusterSyncPing");
        pin(table, 76, "org.pragmatica.cluster.metrics.ClusterSyncMessage.ClusterSyncPong");
        pin(table, 77, "org.pragmatica.cluster.metrics.CommunityReport");
        pin(table, 78, "org.pragmatica.cluster.metrics.ConnectivityState");
        pin(table, 79, "org.pragmatica.cluster.metrics.DeploymentMetricsMessage.DeploymentMetricsEntry");
        pin(table, 80, "org.pragmatica.cluster.metrics.DeploymentMetricsMessage.DeploymentMetricsPing");
        pin(table, 81, "org.pragmatica.cluster.metrics.DeploymentMetricsMessage.DeploymentMetricsPong");
        pin(table, 82, "org.pragmatica.cluster.metrics.HealthHintWire");
        pin(table, 83, "org.pragmatica.cluster.metrics.PeerConnectivityObservation");
        pin(table, 84, "org.pragmatica.cluster.metrics.PeerHealthObservation");
        // worker protocol  [base 85]
        pin(table, 86, "org.pragmatica.aether.worker.metrics.CommunityMetricsSnapshot");
        pin(table, 87, "org.pragmatica.aether.worker.metrics.PerMethodMetrics");
        pin(table, 88, "org.pragmatica.aether.worker.metrics.PerSliceMetrics");
        // #1526: genesis agreement. Consensus-prefixed, so it must sit in the one-byte window; 89 was
        // the next free slot in it (blocks are advisory).
        pin(table, 89, "org.pragmatica.consensus.rabia.RabiaProtocolMessage.Asynchronous.GenesisAnnouncement");
        // #1777: carried in every DHT read reply; DHT-prefixed, so it must sit in the one-byte window, and 90
        // was a free slot in it (blocks are advisory). Tag 90 was
        // `org.pragmatica.aether.worker.network.DHTRelayMessage`, removed by #1390 (09a2185fb) WITHOUT a retired
        // pin. It had no handler or registration, so no peer of any shipped build sends it; reuse is a pre-GA
        // exception to "never reuse", as 89 was (#1526).
        pin(table, 90, "org.pragmatica.dht.DHTMessage.Readiness");
        // stream replication and forwarding  [base 91]
        pin(table, 91, "org.pragmatica.aether.stream.consensus.StreamConsensusCommand");
        pin(table, 92, "org.pragmatica.aether.stream.forward.RawEventDto");
        pin(table, 93, "org.pragmatica.aether.stream.forward.StreamForwardMessage.PublishForward");
        pin(table, 94, "org.pragmatica.aether.stream.forward.StreamForwardMessage.PublishForwardResponse");
        pin(table, 95, "org.pragmatica.aether.stream.forward.StreamForwardMessage.ReadForward");
        pin(table, 96, "org.pragmatica.aether.stream.forward.StreamForwardMessage.ReadForwardResponse");
        pin(table, 97, "org.pragmatica.aether.stream.replication.ReplicationMessage.BatchSync");
        pin(table, 98, "org.pragmatica.aether.stream.replication.ReplicationMessage.CatchupRequest");
        pin(table, 99, "org.pragmatica.aether.stream.replication.ReplicationMessage.CatchupResponse");
        pin(table, 100, "org.pragmatica.aether.stream.replication.ReplicationMessage.ReplicateAck");
        pin(table, 101, "org.pragmatica.aether.stream.replication.ReplicationMessage.ReplicateEvents");
        // value objects nested in the above  [base 102]
        pin(table, 102, "java.net.InetSocketAddress");
        pin(table, 103, "org.pragmatica.aether.slice.MethodName");
        pin(table, 104, "org.pragmatica.lang.io.TimeSpan");
        pin(table, 105, "org.pragmatica.lang.vo.Email");
        pin(table, 106, "org.pragmatica.lang.vo.IsoDateTime");
        pin(table, 107, "org.pragmatica.lang.vo.NonBlankString");
        pin(table, 108, "org.pragmatica.lang.vo.Url");
        pin(table, 109, "org.pragmatica.lang.vo.Uuid");
        // durable pub-sub topic envelopes (#386)  [base 110] — TopicEventEnvelope heads the payload
        // bytes of EVERY durable-topic event (hot on merit); DlqEnvelope is failure-bounded traffic,
        // but the aether.stream.* hot-prefix contract (SystemCodecPinningTest) binds every type under
        // the prefix to the one-byte window, and relocating the class to dodge the contract was
        // ruled out as weakening it.
        pin(table, 110, "org.pragmatica.aether.stream.topic.TopicEventEnvelope");
        pin(table, 111, "org.pragmatica.aether.stream.topic.DlqEnvelope");
        // #667: nested in every Rabia SyncResponse; consensus-prefixed, so it must sit in the one-byte
        // window (`SystemCodecPinningTest.hotProtocolTypes_fitInTheOneByteWindow`).
        pin(table, 112, "org.pragmatica.consensus.rabia.ResponderState");
        pin(table, 113, "org.pragmatica.consensus.rabia.RabiaProtocolMessage.Asynchronous.RoundRequest");
        pin(table, 114, "org.pragmatica.consensus.rabia.VoterConfiguration");
        // RETIRED 2026-09-27 (#1526): `ConfigurationHandoff` went with #1390's certified handoff; voter
        // reconfiguration now follows Rabia §4. The pin STAYS so the tag is never reused (see the
        // DHTNotification note under [base 640]). Same for 118, 119, 121 and 122 below.
        pin(table, 115, "org.pragmatica.consensus.rabia.ConfigurationHandoff");
        pin(table, 116, "org.pragmatica.cluster.metrics.MetricObservation");
        pin(table, 117, "org.pragmatica.aether.worker.metrics.SourceMetricsBatch");
        // RETIRED 2026-09-27 (#1526): `VoterAuthority` and `ConfigurationCertificate`.
        pin(table, 118, "org.pragmatica.consensus.rabia.VoterAuthority");
        pin(table, 119, "org.pragmatica.consensus.rabia.ConfigurationCertificate");
        pin(table, 120, "org.pragmatica.consensus.rabia.RabiaProtocolMessage.Asynchronous.ReconfigurationRequest");
        // RETIRED 2026-09-27 (#1526): the `ConfigurationTransfer` and `ConfigurationInstalled` messages.
        pin(table, 121, "org.pragmatica.consensus.rabia.RabiaProtocolMessage.Asynchronous.ConfigurationTransfer");
        pin(table, 122, "org.pragmatica.consensus.rabia.RabiaProtocolMessage.Asynchronous.ConfigurationInstalled");
        // #1526: the Rabia §4 command nested in Propose/Decision; consensus-prefixed, so one-byte window.
        // Tag 123 was free: the removed uncorrelated LeaderPut never shipped before GA.
        pin(table, 123, "org.pragmatica.consensus.rabia.ReconfigurationCommand");
        pin(table, 124, "org.pragmatica.cluster.state.kvstore.KVCommand.ReadWitness");
        pin(table, 125, "org.pragmatica.cluster.state.kvstore.KVCommand.LeaderTransaction");
        pin(table, 126, "org.pragmatica.cluster.state.kvstore.KVCommand.Mutation");
        pin(table, 127, "org.pragmatica.cluster.state.kvstore.KVCommand.TransactionResult");
        // ---- 128..16383: two-byte system tags. ----
        // worker bootstrap (rare, large payloads)  [base 128]
        // artifact coordinates  [base 192]
        pin(table, 192, "org.pragmatica.aether.artifact.Artifact");
        pin(table, 193, "org.pragmatica.aether.artifact.ArtifactBase");
        pin(table, 194, "org.pragmatica.aether.artifact.ArtifactId");
        pin(table, 195, "org.pragmatica.aether.artifact.GroupId");
        pin(table, 196, "org.pragmatica.aether.artifact.Version");
        // cluster events  [base 256]
        pin(table, 256, "org.pragmatica.aether.api.ClusterEvent.AccessDenied");
        pin(table, 257, "org.pragmatica.aether.api.ClusterEvent.AlertInjected");
        pin(table, 258, "org.pragmatica.aether.api.ClusterEvent.BackupCreated");
        pin(table, 259, "org.pragmatica.aether.api.ClusterEvent.BackupRestored");
        pin(table, 260, "org.pragmatica.aether.api.ClusterEvent.BlueprintDeleted");
        pin(table, 261, "org.pragmatica.aether.api.ClusterEvent.BlueprintDeployed");
        pin(table, 262, "org.pragmatica.aether.api.ClusterEvent.CommunityMetricsSnapshot");
        pin(table, 263, "org.pragmatica.aether.api.ClusterEvent.CommunityScaleRequest");
        pin(table, 264, "org.pragmatica.aether.api.ClusterEvent.ConfigChanged");
        pin(table, 265, "org.pragmatica.aether.api.ClusterEvent.ConnectionEstablished");
        pin(table, 266, "org.pragmatica.aether.api.ClusterEvent.ConnectionFailed");
        pin(table, 267, "org.pragmatica.aether.api.ClusterEvent.DeparturePushIncomplete");
        pin(table, 268, "org.pragmatica.aether.api.ClusterEvent.DeploymentCompleted");
        pin(table, 269, "org.pragmatica.aether.api.ClusterEvent.DeploymentFailed");
        pin(table, 270, "org.pragmatica.aether.api.ClusterEvent.DeploymentStarted");
        // RETIRED 2026-09-14 (#722): `ClusterEvent.GenerationChanged` was deleted — documented and
        // consumer-wired, never produced. The pin STAYS so the tag is never reused (see the
        // DHTNotification note under [base 640]).
        pin(table, 271, "org.pragmatica.aether.api.ClusterEvent.GenerationChanged");
        pin(table, 272, "org.pragmatica.aether.api.ClusterEvent.LeaderElected");
        pin(table, 273, "org.pragmatica.aether.api.ClusterEvent.LeaderLost");
        pin(table, 274, "org.pragmatica.aether.api.ClusterEvent.NodeFailed");
        pin(table, 275, "org.pragmatica.aether.api.ClusterEvent.NodeJoined");
        pin(table, 276, "org.pragmatica.aether.api.ClusterEvent.NodeLeft");
        pin(table, 277, "org.pragmatica.aether.api.ClusterEvent.NodeLifecycleChanged");
        pin(table, 278, "org.pragmatica.aether.api.ClusterEvent.QuorumEstablished");
        pin(table, 279, "org.pragmatica.aether.api.ClusterEvent.QuorumLost");
        pin(table, 280, "org.pragmatica.aether.api.ClusterEvent.ScaleCapped");
        pin(table, 281, "org.pragmatica.aether.api.ClusterEvent.ScaleDown");
        pin(table, 282, "org.pragmatica.aether.api.ClusterEvent.ScaleUp");
        pin(table, 283, "org.pragmatica.aether.api.ClusterEvent.SelfDrainInitiated");
        pin(table, 284, "org.pragmatica.aether.api.ClusterEvent.Severity");
        pin(table, 285, "org.pragmatica.aether.api.ClusterEvent.SliceFailure");
        pin(table, 286, "org.pragmatica.aether.api.ClusterEvent.StreamDeleted");
        pin(table, 287, "org.pragmatica.aether.api.ClusterEvent.StreamMemoryExceeded");
        pin(table, 288, "org.pragmatica.aether.api.ClusterEvent.StreamRegistered");
        pin(table, 289, "org.pragmatica.aether.api.ClusterEvent.TraceInjected");
        // #957: threshold alerting moved onto the cluster event log. These two APPEND at 290/291 rather
        // than slotting alphabetically between StreamRegistered (288) and TraceInjected (289) — the
        // alphabetical order of this block is incidental, the numbers are the contract, and this file's
        // Rules forbid renumbering. Two variants, not one: an append-only log cannot represent absence,
        // so the clear edge must be its own event.
        pin(table, 290, "org.pragmatica.aether.api.ClusterEvent.ThresholdBreached");
        pin(table, 291, "org.pragmatica.aether.api.ClusterEvent.ThresholdCleared");
        // #1574: generic operator warning; the condition is a `details.code`, not a wire type.
        pin(table, 292, "org.pragmatica.aether.api.ClusterEvent.OperatorWarning");
        // #1573: appended, like 290/291 — the committed automatic rollback, CRITICAL, with its evidence.
        // 293, not 292: 292 was reserved for #1574's OperatorWarning, which merged after it.
        pin(table, 293, "org.pragmatica.aether.api.ClusterEvent.AutoRollback");
        // HTTP handling and forwarding  [base 512]
        pin(table, 512, "org.pragmatica.aether.http.forward.HttpForwardMessage.HttpForwardRequest");
        pin(table, 513, "org.pragmatica.aether.http.forward.HttpForwardMessage.HttpForwardResponse");
        pin(table, 514, "org.pragmatica.aether.http.forward.HttpForwardMessage.Pipeline");
        pin(table, 515, "org.pragmatica.aether.http.handler.HttpRequestContext");
        pin(table, 516, "org.pragmatica.aether.http.handler.HttpResponseData");
        pin(table, 517, "org.pragmatica.aether.http.handler.security.AuthorizationRole");
        pin(table, 518, "org.pragmatica.aether.http.handler.security.Principal");
        pin(table, 519, "org.pragmatica.aether.http.handler.security.Role");
        pin(table, 520, "org.pragmatica.aether.http.handler.security.SecurityContext");
        // #2244 F1: the out-of-band not-applied answer to a forwarded request, appended.
        pin(table, 521, "org.pragmatica.aether.http.forward.HttpForwardMessage.HttpForwardNotApplied");
        pin(table, 522, "org.pragmatica.aether.http.forward.HttpForwardMessage.NotAppliedReason");
        // #2879: the request headers a slice route handler receives; appended, next free slot of the HTTP block.
        pin(table, 523, "org.pragmatica.aether.http.handler.RequestHeaders");
        // slice invocation  [base 640]
        // RETIRED 2026-08-27 (#571): `DHTNotification` was deleted — it had zero senders and zero
        // receivers. These two pins STAY, and deleting them would be the bug: the table is what makes
        // "never reuse" enforceable, so a freed tag could be silently reclaimed by a new type and two
        // node versions would then disagree about a payload on the wire. The names are unresolvable
        // today, which is harmless — `pin` records STRINGS, never class literals.
        //
        // Do not renumber around them, and do not "tidy" them away. Take the next free slot instead,
        // per this file's Rules section.
        pin(table, 640, "org.pragmatica.aether.dht.DHTNotification.Put");
        pin(table, 641, "org.pragmatica.aether.dht.DHTNotification.Removed");
        // #2157: tag 642 was InvokeRequest's, before it gained `caller`. It stays the tag of that old shape (decode-only, see
        // LegacyInvokeRequest): an invocation a node of the previous build sends during a rolling upgrade decodes as a request
        // with no caller, instead of failing on the shorter body. The current shape took 644.
        pin(table, 642, "org.pragmatica.aether.invoke.LegacyInvokeRequest");
        pin(table, 643, "org.pragmatica.aether.invoke.InvocationMessage.InvokeResponse");
        // #2157: InvokeRequest with `caller`; 644 is free on every origin branch and open PR head (scanned 2026-11-09).
        pin(table, 644, "org.pragmatica.aether.invoke.InvocationMessage.InvokeRequest");
        // slice core types  [base 704]
        pin(table, 704, "org.pragmatica.aether.slice.ConsistencyMode");
        pin(table, 705, "org.pragmatica.aether.slice.ExecutionMode");
        pin(table, 706, "org.pragmatica.aether.slice.RetentionMode");
        pin(table, 707, "org.pragmatica.aether.slice.RetentionPolicy");
        pin(table, 708, "org.pragmatica.aether.slice.SliceState");
        pin(table, 709, "org.pragmatica.aether.slice.StreamCompression");
        // Known limit of the #3334 flag day: this tag did not move when `StreamConfig` gained `declaration`, so an OLD node decodes a
        // bare new `StreamConfig` silently (the trailing declaration byte is ignored; probe, v3361). Safe while `StreamConfigValue`
        // (tag 3014) is the only wire carrier of a `StreamConfig`; a mixed-version cluster is not supported.
        pin(table, 710, "org.pragmatica.aether.slice.StreamConfig");
        pin(table, 711, "org.pragmatica.aether.slice.TierAwareRetention");
        pin(table, 712, "org.pragmatica.aether.slice.RetentionDimensions");
        // generation and community topology  [base 832]
        pin(table, 832, "org.pragmatica.aether.slice.generation.ClusterMode");
        pin(table, 833, "org.pragmatica.aether.slice.generation.ClusterQuiescence");
        pin(table, 834, "org.pragmatica.aether.slice.generation.CommunityGenerationSnapshot");
        pin(table, 835, "org.pragmatica.aether.slice.generation.CommunityQuiescence");
        pin(table, 836, "org.pragmatica.aether.slice.generation.CommunitySummary");
        pin(table, 837, "org.pragmatica.aether.slice.generation.CoreMember");
        pin(table, 838, "org.pragmatica.aether.slice.generation.Epoch");
        // RETIRED 2026-09-14 (#722): `GenerationReason` went with the never-produced generation event.
        pin(table, 839, "org.pragmatica.aether.slice.generation.GenerationReason");
        pin(table, 840, "org.pragmatica.aether.slice.generation.HealthHint");
        pin(table, 841, "org.pragmatica.aether.slice.generation.PartitionOwner");
        // blueprints  [base 960]
        pin(table, 960, "org.pragmatica.aether.slice.blueprint.Blueprint");
        pin(table, 961, "org.pragmatica.aether.slice.blueprint.BlueprintArtifact");
        pin(table, 962, "org.pragmatica.aether.slice.blueprint.BlueprintId");
        pin(table, 963, "org.pragmatica.aether.slice.blueprint.ExpandedBlueprint");
        pin(table, 964, "org.pragmatica.aether.slice.blueprint.MigrationEntry");
        pin(table, 965, "org.pragmatica.aether.slice.blueprint.ResolvedSlice");
        pin(table, 966, "org.pragmatica.aether.slice.blueprint.SecurityOverridePolicy");
        pin(table, 967, "org.pragmatica.aether.slice.blueprint.SecurityOverrides");
        pin(table, 968, "org.pragmatica.aether.slice.blueprint.SecurityOverrides.Entry");
        // AetherKey  [base 1088]
        // RETIRED 2026-12-23 (#4328): `AbTestKey` was deleted with the A/B test feature. The pin STAYS so the tag is
        // never reused.
        pin(table, 1088, "org.pragmatica.aether.slice.kvstore.AetherKey.AbTestKey");
        // RETIRED 2026-09-27 (#1530): `AbTestRoutingKey` was deleted — no production writer or reader. The
        // pin STAYS so the tag is never reused.
        pin(table, 1089, "org.pragmatica.aether.slice.kvstore.AetherKey.AbTestRoutingKey");
        pin(table, 1090, "org.pragmatica.aether.slice.kvstore.AetherKey.ActivationDirectiveKey");
        pin(table, 1091, "org.pragmatica.aether.slice.kvstore.AetherKey.AlertThresholdKey");
        pin(table, 1092, "org.pragmatica.aether.slice.kvstore.AetherKey.ApiKeyAuditKey");
        pin(table, 1093, "org.pragmatica.aether.slice.kvstore.AetherKey.ApiKeyKey");
        pin(table, 1094, "org.pragmatica.aether.slice.kvstore.AetherKey.AppBlueprintKey");
        pin(table, 1095, "org.pragmatica.aether.slice.kvstore.AetherKey.BlueprintStreamBindingsKey");
        // RETIRED 2026-09-26 (#1530): `CloudCredentialsKey` was deleted — no production writer
        // or reader. The pin STAYS so the tag is never reused.
        pin(table, 1096, "org.pragmatica.aether.slice.kvstore.AetherKey.CloudCredentialsKey");
        pin(table, 1097, "org.pragmatica.aether.slice.kvstore.AetherKey.ClusterConfigKey");
        // RETIRED 2026-11-21 (#3530): `ClusterPhaseKey` was deleted — no production writer or reader. The
        // pin STAYS so the tag is never reused.
        pin(table, 1098, "org.pragmatica.aether.slice.kvstore.AetherKey.ClusterPhaseKey");
        pin(table, 1099, "org.pragmatica.aether.slice.kvstore.AetherKey.CommunityKey");
        pin(table, 1100, "org.pragmatica.aether.slice.kvstore.AetherKey.ConfigKey");
        pin(table, 1101, "org.pragmatica.aether.slice.kvstore.AetherKey.ConsumerGroupKey");
        pin(table, 1102, "org.pragmatica.aether.slice.kvstore.AetherKey.DeploymentKey");
        pin(table, 1103, "org.pragmatica.aether.slice.kvstore.AetherKey.DhtPartitionOwnershipKey");
        // RETIRED 2026-11-21 (#3530): `DrainDeadlineKey` was deleted — no production writer or reader. The
        // pin STAYS so the tag is never reused.
        pin(table, 1104, "org.pragmatica.aether.slice.kvstore.AetherKey.DrainDeadlineKey");
        pin(table, 1105, "org.pragmatica.aether.slice.kvstore.AetherKey.EndpointKey");
        pin(table, 1106, "org.pragmatica.aether.slice.kvstore.AetherKey.EntityCheckpointKey");
        pin(table, 1107, "org.pragmatica.aether.slice.kvstore.AetherKey.EntityKeyspaceRegistrationKey");
        pin(table, 1108, "org.pragmatica.aether.slice.kvstore.AetherKey.GossipKeyRotationKey");
        pin(table, 1109, "org.pragmatica.aether.slice.kvstore.AetherKey.GovernorAnnouncementKey");
        pin(table, 1110, "org.pragmatica.aether.slice.kvstore.AetherKey.HttpNodeRouteKey");
        // RETIRED 2026-11-21 (#3530): `JoinDeadlineKey` was deleted — no production writer or reader. The
        // pin STAYS so the tag is never reused.
        pin(table, 1111, "org.pragmatica.aether.slice.kvstore.AetherKey.JoinDeadlineKey");
        pin(table, 1112, "org.pragmatica.aether.slice.kvstore.AetherKey.LogLevelKey");
        pin(table, 1113, "org.pragmatica.aether.slice.kvstore.AetherKey.NodeArtifactKey");
        pin(table, 1114, "org.pragmatica.aether.slice.kvstore.AetherKey.NodeRoutesKey");
        pin(table, 1115, "org.pragmatica.aether.slice.kvstore.AetherKey.ObservabilityConfigKey");
        pin(table, 1116, "org.pragmatica.aether.slice.kvstore.AetherKey.PreviousVersionKey");
        pin(table, 1117, "org.pragmatica.aether.slice.kvstore.AetherKey.ProvisioningSlotKey");
        pin(table, 1118, "org.pragmatica.aether.slice.kvstore.AetherKey.ScheduledTaskKey");
        pin(table, 1119, "org.pragmatica.aether.slice.kvstore.AetherKey.ScheduledTaskStateKey");
        pin(table, 1120, "org.pragmatica.aether.slice.kvstore.AetherKey.SchemaMigrationLockKey");
        pin(table, 1121, "org.pragmatica.aether.slice.kvstore.AetherKey.SchemaVersionKey");
        pin(table, 1122, "org.pragmatica.aether.slice.kvstore.AetherKey.SliceNodeKey");
        pin(table, 1123, "org.pragmatica.aether.slice.kvstore.AetherKey.SliceTargetKey");
        pin(table, 1124, "org.pragmatica.aether.slice.kvstore.AetherKey.SpokesmanKey");
        // RETIRED 2026-09-26 (#1530): `StorageBlockKey` and `StorageRefKey` were deleted — no
        // production writer or reader. Both pins STAY so the tags are never reused.
        pin(table, 1125, "org.pragmatica.aether.slice.kvstore.AetherKey.StorageBlockKey");
        pin(table, 1126, "org.pragmatica.aether.slice.kvstore.AetherKey.StorageRefKey");
        pin(table, 1127, "org.pragmatica.aether.slice.kvstore.AetherKey.StorageStatusKey");
        pin(table, 1128, "org.pragmatica.aether.slice.kvstore.AetherKey.StreamConfigKey");
        pin(table, 1129, "org.pragmatica.aether.slice.kvstore.AetherKey.StreamCursorCheckpointKey");
        // RETIRED 2026-09-27 (#1530): `StreamMetadataKey` was deleted — no production writer or reader. The
        // pin STAYS so the tag is never reused.
        pin(table, 1130, "org.pragmatica.aether.slice.kvstore.AetherKey.StreamMetadataKey");
        pin(table, 1131, "org.pragmatica.aether.slice.kvstore.AetherKey.ConsumerAssignmentKey");
        pin(table, 1132, "org.pragmatica.aether.slice.kvstore.AetherKey.StreamPartitionOwnershipKey");
        pin(table, 1133, "org.pragmatica.aether.slice.kvstore.AetherKey.StreamRegistrationKey");
        pin(table, 1134, "org.pragmatica.aether.slice.kvstore.AetherKey.StreamRegistryKey");
        pin(table, 1135, "org.pragmatica.aether.slice.kvstore.AetherKey.TopicSubscriptionKey");
        pin(table, 1136, "org.pragmatica.aether.slice.kvstore.AetherKey.VersionRoutingKey");
        // RETIRED 2026-11-21 (#3530): `WorkerSliceDirectiveKey` was deleted — no writer since #1535, no reader. The
        // pin STAYS so the tag is never reused.
        pin(table, 1137, "org.pragmatica.aether.slice.kvstore.AetherKey.WorkerSliceDirectiveKey");
        // AetherValue  [base 1600]
        // RETIRED 2026-09-27 (#1530): `AbTestRoutingValue` was deleted — no production writer or reader. The
        // pin STAYS so the tag is never reused.
        pin(table, 1600, "org.pragmatica.aether.slice.kvstore.AetherValue.AbTestRoutingValue");
        // RETIRED 2026-12-23 (#4328): `AbTestValue` was deleted with the A/B test feature. The pin STAYS so the tag is
        // never reused.
        pin(table, 1601, "org.pragmatica.aether.slice.kvstore.AetherValue.AbTestValue");
        pin(table, 1602, "org.pragmatica.aether.slice.kvstore.AetherValue.ActivationDirectiveValue");
        pin(table, 1603, "org.pragmatica.aether.slice.kvstore.AetherValue.AlertThresholdValue");
        pin(table, 1604, "org.pragmatica.aether.slice.kvstore.AetherValue.ApiKeyAuditValue");
        pin(table, 1605, "org.pragmatica.aether.slice.kvstore.AetherValue.ApiKeyValue");
        pin(table, 1606, "org.pragmatica.aether.slice.kvstore.AetherValue.AppBlueprintValue");
        pin(table, 1607, "org.pragmatica.aether.slice.kvstore.AetherValue.BlueprintStreamBindingsValue");
        pin(table, 1608, "org.pragmatica.aether.slice.kvstore.AetherValue.BlueprintStreamBindingsValue.NamedAddress");
        // RETIRED 2026-09-26 (#1530): `CloudCredentialsValue` was deleted — no production writer
        // or reader. The pin STAYS so the tag is never reused.
        pin(table, 1609, "org.pragmatica.aether.slice.kvstore.AetherValue.CloudCredentialsValue");
        pin(table, 1610, "org.pragmatica.aether.slice.kvstore.AetherValue.ClusterConfigValue");
        pin(table, 1611, "org.pragmatica.aether.slice.kvstore.AetherValue.ClusterPhase");
        // RETIRED 2026-11-21 (#3530): `ClusterPhaseValue` was deleted — no production writer or reader. The
        // pin STAYS so the tag is never reused.
        pin(table, 1612, "org.pragmatica.aether.slice.kvstore.AetherValue.ClusterPhaseValue");
        pin(table, 1613, "org.pragmatica.aether.slice.kvstore.AetherValue.CommunityValue");
        pin(table, 1614, "org.pragmatica.aether.slice.kvstore.AetherValue.ConfigValue");
        pin(table, 1615, "org.pragmatica.aether.slice.kvstore.AetherValue.ConsumerGroupValue");
        pin(table, 1616, "org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentValue");
        pin(table, 1617, "org.pragmatica.aether.slice.kvstore.AetherValue.DhtPartitionOwnershipValue");
        // RETIRED 2026-11-21 (#3530): `DrainDeadlineValue` was deleted — no production writer or reader. The
        // pin STAYS so the tag is never reused.
        pin(table, 1618, "org.pragmatica.aether.slice.kvstore.AetherValue.DrainDeadlineValue");
        pin(table, 1619, "org.pragmatica.aether.slice.kvstore.AetherValue.EndpointValue");
        pin(table, 1620, "org.pragmatica.aether.slice.kvstore.AetherValue.EntityFoldCheckpointValue");
        pin(table, 1621, "org.pragmatica.aether.slice.kvstore.AetherValue.EntityKeyspaceRegistrationValue");
        pin(table, 1622, "org.pragmatica.aether.slice.kvstore.AetherValue.GossipKeyRotationValue");
        pin(table, 1623, "org.pragmatica.aether.slice.kvstore.AetherValue.GovernorAnnouncementValue");
        pin(table, 1624, "org.pragmatica.aether.slice.kvstore.AetherValue.HttpNodeRouteValue");
        // RETIRED 2026-11-21 (#3530): `JoinDeadlineValue` was deleted — no production writer or reader. The
        // pin STAYS so the tag is never reused.
        pin(table, 1625, "org.pragmatica.aether.slice.kvstore.AetherValue.JoinDeadlineValue");
        pin(table, 1626, "org.pragmatica.aether.slice.kvstore.AetherValue.LogLevelValue");
        pin(table, 1627, "org.pragmatica.aether.slice.kvstore.AetherValue.NodeArtifactValue");
        pin(table, 1628, "org.pragmatica.aether.slice.kvstore.AetherValue.NodeRoutesValue");
        pin(table, 1629, "org.pragmatica.aether.slice.kvstore.AetherValue.NodeRoutesValue.RouteEntry");
        pin(table, 1630, "org.pragmatica.aether.slice.kvstore.AetherValue.ObservabilityConfigValue");
        pin(table, 1631, "org.pragmatica.aether.slice.kvstore.AetherValue.PreviousVersionValue");
        pin(table, 1632, "org.pragmatica.aether.slice.kvstore.AetherValue.ProvisioningSlotValue");
        pin(table, 1633, "org.pragmatica.aether.slice.kvstore.AetherValue.ProvisioningSource");
        // #1155: tag 1634 was ScheduledTaskStateValue's, before it gained `boundHolder`. It stays the tag of that old shape (decode-only, see
        // LegacyScheduledTaskStateValue): a snapshot or persisted state written by an older build decodes as one unit, so one old-shape row
        // under a tag that now meant the new shape would fail the whole restore. The current shape took 2168.
        pin(table, 1634, "org.pragmatica.aether.slice.kvstore.LegacyScheduledTaskStateValue");
        pin(table, 1635, "org.pragmatica.aether.slice.kvstore.AetherValue.ScheduledTaskValue");
        pin(table, 1636, "org.pragmatica.aether.slice.kvstore.AetherValue.SchemaMigrationLockValue");
        pin(table, 1637, "org.pragmatica.aether.slice.kvstore.AetherValue.SchemaStatus");
        // #834: tag 1638 was SchemaVersionValue's, before it gained `reachedBy`. It stays the tag of that old shape (decode-only, see
        // LegacySchemaVersionValue): a snapshot or persisted state written by an older build decodes as one unit, so one old-shape row
        // under a tag that now meant the new shape would fail the whole restore. The current shape took 2984, its reach enum 2985.
        pin(table, 1638, "org.pragmatica.aether.slice.kvstore.LegacySchemaVersionValue");
        pin(table, 1639, "org.pragmatica.aether.slice.kvstore.AetherValue.SliceNodeValue");
        pin(table, 1640, "org.pragmatica.aether.slice.kvstore.AetherValue.SliceTargetValue");
        pin(table, 1641, "org.pragmatica.aether.slice.kvstore.AetherValue.SpokesmanStatus");
        pin(table, 1642, "org.pragmatica.aether.slice.kvstore.AetherValue.SpokesmanValue");
        // RETIRED 2026-09-26 (#1530): `StorageBlockValue` and `StorageRefValue` were deleted — no
        // production writer or reader. Both pins STAY so the tags are never reused.
        pin(table, 1643, "org.pragmatica.aether.slice.kvstore.AetherValue.StorageBlockValue");
        pin(table, 1644, "org.pragmatica.aether.slice.kvstore.AetherValue.StorageRefValue");
        pin(table, 1645, "org.pragmatica.aether.slice.kvstore.AetherValue.StorageStatusValue");
        pin(table, 1646, "org.pragmatica.aether.slice.kvstore.AetherValue.StorageStatusValue.TierStatus");
        // RETIRED 2026-11-18 (#3333, flag day, know 38cad36811): `StreamConfigValue` moved to 2920 when `StreamConfig` gained
        // its `declaration` component (#3334), so a node of an older build fails the new value on an unknown tag instead of
        // misparsing it under a shape it does not know. First recorded renumber exception, pre-GA, no decoder kept (ST-RP-8).
        // The pin STAYS, under a name that resolves to no class, so the tag is never reused.
        pin(table, 1647, "org.pragmatica.aether.slice.kvstore.AetherValue.StreamConfigValueRetiredRc6");
        // RETIRED 2026-11-20 (#3334 S1a-1a, flag day, know 38cad36811): `StreamCursorCheckpointValue` moved to 2930 when the
        // `AssignmentToken` it embeds gained `member`, so a node of an older build fails the new value on an unknown tag instead of
        // misparsing it under a shape it does not know. Pre-GA, no decoder kept (ST-RP-8). The pin STAYS, under a name that
        // resolves to no class, so the tag is never reused.
        pin(table, 1648, "org.pragmatica.aether.slice.kvstore.AetherValue.StreamCursorCheckpointValueRetiredRc6");
        // RETIRED 2026-09-27 (#1530): `StreamMetadataValue` was deleted — no production writer or reader. The
        // pin STAYS so the tag is never reused.
        pin(table, 1649, "org.pragmatica.aether.slice.kvstore.AetherValue.StreamMetadataValue");
        // RETIRED 2026-11-20 (#3334 S1a-1a, flag day, know 38cad36811): `ConsumerAssignmentValue` and its `AssignmentToken` moved
        // to 2928 and 2929 when they gained `member`; same reason and same terms as 1648 above. The pins STAY, under names that
        // resolve to no class, so the tags are never reused.
        pin(table, 1650, "org.pragmatica.aether.slice.kvstore.AetherValue.ConsumerAssignmentValueRetiredRc6");
        pin(table,
            1651,
            "org.pragmatica.aether.slice.kvstore.AetherValue.ConsumerAssignmentValue.AssignmentTokenRetiredRc6");
        pin(table, 1652, "org.pragmatica.aether.slice.kvstore.AetherValue.StreamPartitionOwnershipValue");
        pin(table, 1653, "org.pragmatica.aether.slice.kvstore.AetherValue.StreamRegistrationValue");
        pin(table, 1654, "org.pragmatica.aether.slice.kvstore.AetherValue.StreamRegistryValue");
        // #1337: tag 1655 was TopicSubscriptionValue's, before it gained `tier`. It stays the tag of that old shape (decode-only, see
        // LegacyTopicSubscriptionValue): a snapshot or persisted state written by an older build decodes as one unit, so one old-shape
        // row under a tag that now meant the new shape would fail the whole restore. The current shape took 2169, its tier enum 2170.
        pin(table, 1655, "org.pragmatica.aether.slice.kvstore.LegacyTopicSubscriptionValue");
        pin(table, 1656, "org.pragmatica.aether.slice.kvstore.AetherValue.TopologyEntry");
        pin(table, 1657, "org.pragmatica.aether.slice.kvstore.AetherValue.VersionRoutingValue");
        // RETIRED 2026-11-21 (#3530): `WorkerSliceDirectiveValue` was deleted — no writer since #1535, no reader. The
        // pin STAYS so the tag is never reused.
        pin(table, 1658, "org.pragmatica.aether.slice.kvstore.AetherValue.WorkerSliceDirectiveValue");
        pin(table, 1659, "org.pragmatica.aether.slice.kvstore.CommunityState");
        // entity owner-forwarding (#596)  [base 1660]
        pin(table, 1660, "org.pragmatica.aether.node.entityforward.EntityForwardMessage.EntityUpdateForward");
        pin(table, 1661, "org.pragmatica.aether.node.entityforward.EntityForwardMessage.EntityCreateForward");
        pin(table, 1662, "org.pragmatica.aether.node.entityforward.EntityForwardMessage.EntityDeleteForward");
        pin(table, 1663, "org.pragmatica.aether.node.entityforward.EntityForwardMessage.EntityUpdateForwardResponse");
        // cluster command forwarding (#634 boot-guard catch — the pair was routed but never encodable)  [base 1664]
        pin(table, 1664, "org.pragmatica.cluster.node.forward.ForwardApplyRequest");
        pin(table, 1665, "org.pragmatica.cluster.node.forward.ForwardApplyResponse");
        // entity owner-forwarding, read half (#596)  [base 1666]
        pin(table, 1666, "org.pragmatica.aether.node.entityforward.EntityForwardMessage.EntityGetForward");
        pin(table, 1667, "org.pragmatica.aether.node.entityforward.EntityForwardMessage.EntityGetForwardResponse");
        // entity owner-forwarding, timer verbs (#345 I4)  [base 1668]
        // Cancel has no response of its own — it answers with EntityUpdateForwardResponse (1663) and an
        // empty state, exactly as delete does, so no tag is spent on a second Unit-shaped carrier.
        pin(table, 1668, "org.pragmatica.aether.node.entityforward.EntityForwardMessage.EntityScheduleTimerForward");
        pin(table,
            1669,
            "org.pragmatica.aether.node.entityforward.EntityForwardMessage.EntityScheduleTimerForwardResponse");
        pin(table, 1670, "org.pragmatica.aether.node.entityforward.EntityForwardMessage.EntityCancelTimerForward");
        // durable per-blueprint deployment outcome (#759 review BLOCKING 3 / #760 #724 review round
        // 2 item g) [base 1671] — the natural homes (AetherKey block 1088..1137, AetherValue block
        // 1600..1659) are both flush against the next block with no free slot, so per this file's
        // "blocks are advisory" rule these three take the next free slot after the highest pinned tag
        // instead of pushing every subsequent block's numbering along.
        pin(table, 1671, "org.pragmatica.aether.slice.kvstore.AetherKey.DeploymentOutcomeKey");
        pin(table, 1672, "org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentOutcomeStatus");
        pin(table, 1673, "org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentOutcomeValue");
        // durable operator auto-heal disable/enable flag (#685 review round 1 BLOCKING 1) [base 1674]
        // — same situation as the deployment-outcome pair above: both natural homes (AetherKey block
        // 1088..1137, AetherValue block 1600..1659) are full, so these take the next free slot after
        // the highest pinned tag. Missing pins here are a boot-breaker, not a soft failure:
        // `SliceCodec.systemCodec` throws for a hash-derived (unpinned) tag, so `NodeCodecs.nodeCodecs()`
        // throws at startup and no node boots. `SystemCodecPinningTest` is the instrument that catches
        // this class of gap — see its history in aether/node for why a stubbed serializer cannot.
        pin(table, 1674, "org.pragmatica.aether.slice.kvstore.AetherKey.AutoHealStateKey");
        pin(table, 1675, "org.pragmatica.aether.slice.kvstore.AetherValue.AutoHealStateValue");
        pin(table, 1676, "org.pragmatica.aether.slice.kvstore.AetherKey.NodePlacementKey");
        pin(table, 1677, "org.pragmatica.aether.slice.kvstore.AetherValue.NodePlacementValue");
        pin(table, 1678, "org.pragmatica.aether.worker.governor.GovernorAuthorityMessage.Request");
        pin(table, 1679, "org.pragmatica.aether.worker.governor.GovernorAuthorityMessage.Response");
        pin(table, 1682, "org.pragmatica.aether.slice.kvstore.AetherKey.CommunityPlacementOperationKey");
        pin(table, 1683, "org.pragmatica.aether.slice.kvstore.AetherValue.CommunityPlacementOperationValue");
        pin(table, 1684, "org.pragmatica.aether.slice.kvstore.AetherValue.PlacementOperationPhase");
        pin(table, 1685, "org.pragmatica.aether.worker.governor.CommunityPlacementMessage.DrainRequested");
        pin(table, 1686, "org.pragmatica.aether.worker.governor.CommunityPlacementMessage.DrainCompleted");
        pin(table, 1687, "org.pragmatica.aether.worker.governor.CommunityPlacementMessage.DrainAccepted");
        pin(table, 1688, "org.pragmatica.aether.slice.kvstore.AetherKey.CapacityLedgerKey");
        pin(table, 1689, "org.pragmatica.aether.slice.kvstore.AetherKey.CapacityReservationKey");
        pin(table, 1690, "org.pragmatica.aether.slice.kvstore.AetherValue.CapacityLedgerValue");
        pin(table, 1691, "org.pragmatica.aether.slice.kvstore.AetherValue.CapacityReservationValue");
        pin(table, 1692, "org.pragmatica.aether.slice.kvstore.AetherValue.CapacityReservationPhase");
        // RETIRED 2026-09-27 (#1545): `VotingJournalCheckpoint` and `VotingJournalRecord` were deleted with
        // the durable control storage. #1545 removed their pins outright; they are restored here (#1541) so
        // the table keeps "never reuse" enforceable, as for DHTNotification under [base 640].
        pin(table, 1693, "org.pragmatica.consensus.rabia.VotingJournalCheckpoint");
        pin(table, 1694, "org.pragmatica.consensus.rabia.VotingJournalRecord");
        pin(table, 1701, "org.pragmatica.aether.worker.health.CommunityHealthMessage.Request");
        pin(table, 1702, "org.pragmatica.aether.worker.health.CommunityHealthMessage.Report");
        pin(table, 1704, "org.pragmatica.consensus.rabia.RabiaProtocolMessage.Asynchronous.SyncRejected");
        pin(table, 1705, "org.pragmatica.consensus.net.NetworkMessage.HelloRefused");
        pin(table, 1706, "org.pragmatica.swim.SwimMessage.IdentityRefused");
        pin(table, 1703, "org.pragmatica.aether.worker.health.CommunityHealthMessage.MemberHealth");
        pin(table, 1695, "org.pragmatica.aether.worker.metadata.WorkerMetadataMessage.ManifestRequest");
        pin(table, 1696, "org.pragmatica.aether.worker.metadata.WorkerMetadataMessage.Manifest");
        pin(table, 1697, "org.pragmatica.aether.worker.metadata.WorkerMetadataMessage.ScopeContent");
        pin(table, 1698, "org.pragmatica.aether.worker.metadata.WorkerMetadataMessage.ChunkRequest");
        pin(table, 1699, "org.pragmatica.aether.worker.metadata.WorkerMetadataMessage.Chunk");
        // scheduled-task operator pause as cluster state (#1541) — next free slots after 1706
        pin(table, 1707, "org.pragmatica.aether.slice.kvstore.AetherKey.ScheduledTaskPauseKey");
        pin(table, 1708, "org.pragmatica.aether.slice.kvstore.AetherValue.ScheduledTaskPauseValue");
        // cluster incarnation — the single lineage/incarnation authority (#1529 part 1); next free after 1708
        pin(table, 1709, "org.pragmatica.aether.slice.kvstore.AetherKey.ClusterIncarnationKey");
        pin(table, 1710, "org.pragmatica.aether.slice.kvstore.AetherValue.ClusterIncarnationValue");
        // owner-epoch provenance entry nested in catch-up answers (#1596); next free after 1710
        pin(table, 1711, "org.pragmatica.aether.stream.provenance.ProvenanceEntry");
        pin(table, 1712, "org.pragmatica.aether.stream.provenance.ProvenanceEntry.ProvenanceKind");
        // stream partition recovery record, the durable flag (#1596, spec #1569 §7.5.3)
        pin(table, 1713, "org.pragmatica.aether.slice.kvstore.AetherKey.StreamPartitionRecoveryKey");
        pin(table, 1714, "org.pragmatica.aether.slice.kvstore.AetherValue.StreamPartitionRecoveryValue");
        pin(table, 1715, "org.pragmatica.aether.slice.kvstore.AetherValue.PartitionRecoveryState");
        pin(table, 1716, "org.pragmatica.aether.slice.kvstore.AetherValue.PartitionRecoveryReason");
        pin(table, 1717, "org.pragmatica.aether.slice.kvstore.AetherValue.PartitionRecoveryReasonKind");
        // restore decision marker (#1533); 1711–1717 are claimed by #1638, so #1533 takes 1718–1720
        pin(table, 1718, "org.pragmatica.aether.slice.kvstore.AetherKey.BackupRestoreKey");
        pin(table, 1719, "org.pragmatica.aether.slice.kvstore.AetherValue.BackupRestoreValue");
        pin(table, 1720, "org.pragmatica.aether.slice.kvstore.AetherValue.BackupRestoreOutcome");
        // leader pre-vote (#1748) — next free slots after 1720
        pin(table, 1721, "org.pragmatica.consensus.net.NetworkMessage.LeaderPreVoteRequest");
        pin(table, 1722, "org.pragmatica.consensus.net.NetworkMessage.LeaderPreVoteResponse");
        // community lifecycle cluster events (#1652) — claimed range from 1740
        pin(table, 1740, "org.pragmatica.aether.api.ClusterEvent.CommunityMinted");
        pin(table, 1741, "org.pragmatica.aether.api.ClusterEvent.CommunityStateChanged");
        pin(table, 1742, "org.pragmatica.aether.api.ClusterEvent.CommunityMemberJoined");
        pin(table, 1743, "org.pragmatica.aether.api.ClusterEvent.CommunityMemberLeft");
        // stream failover refusal transitions (#1730, owner ruling)
        pin(table, 1744, "org.pragmatica.aether.api.ClusterEvent.StreamFailoverRefused");
        pin(table, 1745, "org.pragmatica.aether.api.ClusterEvent.StreamFailoverResolved");
        // stream ISR below the confirmation factor / restored (#1883)
        pin(table, 1746, "org.pragmatica.aether.api.ClusterEvent.StreamIsrBelowMinimum");
        pin(table, 1747, "org.pragmatica.aether.api.ClusterEvent.StreamIsrRestored");
        // stream partition epoch start (#1730 phase 2)
        pin(table, 1748, "org.pragmatica.aether.slice.kvstore.AetherValue.EpochStart");
        pin(table, 1749, "org.pragmatica.aether.api.ClusterEvent.StreamLineageRestarted");
        // a committed stream config lowering that is not applied online (#1883)
        pin(table, 1750, "org.pragmatica.aether.api.ClusterEvent.StreamConfigChangeNotApplied");
        // a scheduled task with an unknown fire outcome / its late resolution (#1723)
        pin(table, 1751, "org.pragmatica.aether.api.ClusterEvent.ScheduledTaskOutcomeUnknown");
        pin(table, 1752, "org.pragmatica.aether.api.ClusterEvent.ScheduledTaskOutcomeRestored");
        // a scheduled fire still in flight while its ticks are skipped / its resolution (#1930)
        pin(table, 1753, "org.pragmatica.aether.api.ClusterEvent.ScheduledTaskFireHeld");
        pin(table, 1754, "org.pragmatica.aether.api.ClusterEvent.ScheduledTaskFireReleased");
        // two artifacts serving one HTTP route / the collision cleared (#1206)
        pin(table, 1755, "org.pragmatica.aether.api.ClusterEvent.RoutePrefixCollision");
        pin(table, 1756, "org.pragmatica.aether.api.ClusterEvent.RoutePrefixCollisionCleared");
        pin(table, 2112, "org.pragmatica.aether.slice.kvstore.AetherKey.CommunityPlacementAvailabilityKey");
        pin(table, 2113, "org.pragmatica.aether.slice.kvstore.AetherValue.CommunityPlacementAvailabilityValue");
        // built-in artifact store versions index in consensus (#1778)
        pin(table, 2114, "org.pragmatica.aether.slice.kvstore.AetherKey.ArtifactVersionsKey");
        pin(table, 2115, "org.pragmatica.aether.slice.kvstore.AetherValue.ArtifactVersionsValue");
        pin(table, 2116, "org.pragmatica.aether.slice.kvstore.AetherValue.ArtifactVersionEntry");
        // first-committed content digest per artifact file (#1778)
        pin(table, 2117, "org.pragmatica.aether.slice.kvstore.AetherKey.ArtifactContentKey");
        // RETIRED 2026-11-20 (#420, flag day, know 38cad36811): `ArtifactContentValue` moved to 2990 when it gained its `blocks`
        // manifest, so a node of an older build fails the new value on an unknown tag instead of silently dropping the tail
        // (know d2ce3461aa: block 2990..2999). Pre-GA, no decoder kept. The pin STAYS, under a name that resolves to no class,
        // so the tag is never reused.
        pin(table, 2118, "org.pragmatica.aether.slice.kvstore.AetherValue.ArtifactContentValueRetiredRc6");
        // the DHT replication a worker's projection carries (#1777 track 1) — next free after 2118
        pin(table, 2119, "org.pragmatica.aether.worker.metadata.WorkerMetadataMessage.DhtReplication");
        // #1777 R1b: the committed DHT replication change, the members' reports, and the operator events
        pin(table, 2120, "org.pragmatica.aether.slice.kvstore.AetherKey.DhtReplicationChangeKey");
        pin(table, 2121, "org.pragmatica.aether.slice.kvstore.AetherValue.DhtReplicationChangeValue");
        pin(table, 2122, "org.pragmatica.aether.slice.kvstore.AetherKey.DhtReplicationReportKey");
        pin(table, 2123, "org.pragmatica.aether.slice.kvstore.AetherValue.DhtReplicationReportValue");
        pin(table, 2124, "org.pragmatica.aether.api.ClusterEvent.DhtReplicationUnsettled");
        pin(table, 2125, "org.pragmatica.aether.api.ClusterEvent.DhtReplicationSettled");
        pin(table, 2126, "org.pragmatica.aether.slice.kvstore.AetherValue.DhtReplicationStage");
        pin(table, 2127, "org.pragmatica.aether.api.ClusterEvent.DhtWriterStale");
        pin(table, 2128, "org.pragmatica.aether.api.ClusterEvent.DhtWriterStaleResolved");
        // #1543 part D: the replacement pairing record — next free after 2128
        pin(table, 2129, "org.pragmatica.aether.slice.kvstore.AetherKey.NodeReplacementKey");
        pin(table, 2130, "org.pragmatica.aether.slice.kvstore.AetherValue.NodeReplacementValue");
        pin(table, 2131, "org.pragmatica.aether.slice.kvstore.AetherValue.NodeReplacementPhase");
        // #1543 part F: the rolling-upgrade run — next free after 2135
        pin(table, 2136, "org.pragmatica.aether.slice.kvstore.AetherKey.UpgradeRunKey");
        pin(table, 2137, "org.pragmatica.aether.slice.kvstore.AetherValue.UpgradeRunValue");
        pin(table, 2134, "org.pragmatica.aether.slice.kvstore.AetherValue.UpgradeRunState");
        pin(table, 2135, "org.pragmatica.aether.slice.kvstore.AetherValue.UpgradeStop");
        // #2062: the persisted "termination not confirmed" mark — next free after 2131
        pin(table, 2132, "org.pragmatica.aether.slice.kvstore.AetherKey.UnconfirmedTerminationKey");
        pin(table, 2133, "org.pragmatica.aether.slice.kvstore.AetherValue.UnconfirmedTerminationValue");
        // #2062: the admission marker of an EXTERNAL capacity reservation — 2134..2137 belong to the rolling-upgrade run state (#1543 F1/F2, open PRs)
        pin(table, 2138, "org.pragmatica.aether.slice.kvstore.AetherKey.CapacityAdmissionKey");
        pin(table, 2139, "org.pragmatica.aether.slice.kvstore.AetherValue.CapacityAdmissionValue");
        // #1967: the typed read refusal a forwarded read carries -- next free after 2139
        pin(table, 2140, "org.pragmatica.aether.stream.forward.ReadRefusal");
        pin(table, 2141, "org.pragmatica.aether.stream.forward.ReadRefusal.Kind");
        // #2087: the owner's visible position, announced to its replicas. 2140 and 2141 went to #2118, so this takes the
        // next free slot (scanned across every open PR head and every origin branch on 2026-10-11).
        pin(table, 2142, "org.pragmatica.aether.stream.replication.ReplicationMessage.CommitAdvance");
        // deployment state machine rewrite, phase 1 (spec R-1.5.1): the five KV records, the two value records nested in them and
        // the types their components need -- scanned free across every origin branch on 2026-10-12, so 2143..2158 are taken
        pin(table, 2143, "org.pragmatica.aether.slice.kvstore.AetherKey.SliceDesiredKey");
        pin(table, 2144, "org.pragmatica.aether.slice.kvstore.AetherKey.SliceObservedKey");
        pin(table, 2145, "org.pragmatica.aether.slice.kvstore.AetherKey.DeploymentApplyKey");
        pin(table, 2146, "org.pragmatica.aether.slice.kvstore.AetherKey.ArtifactJudgmentKey");
        pin(table, 2147, "org.pragmatica.aether.slice.kvstore.AetherKey.NodeDepartureKey");
        pin(table, 2148, "org.pragmatica.aether.slice.kvstore.AetherValue.SliceDesiredValue");
        pin(table, 2149, "org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedValue");
        pin(table, 2150, "org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentApplyValue");
        pin(table, 2151, "org.pragmatica.aether.slice.kvstore.AetherValue.ArtifactJudgmentValue");
        pin(table, 2152, "org.pragmatica.aether.slice.kvstore.AetherValue.NodeDepartureValue");
        pin(table, 2153, "org.pragmatica.aether.slice.kvstore.AetherValue.Generation");
        pin(table, 2154, "org.pragmatica.aether.slice.kvstore.AetherValue.ProcessIncarnation");
        pin(table, 2155, "org.pragmatica.aether.slice.kvstore.AetherValue.SliceGoal");
        pin(table, 2156, "org.pragmatica.aether.slice.kvstore.AetherValue.UnresponsiveEntry");
        pin(table, 2157, "org.pragmatica.aether.slice.kvstore.AetherValue.DepartureState");
        pin(table, 2158, "org.pragmatica.aether.slice.kvstore.AetherValue.DepartureCause");
        // the observed slice state of the deployment rewrite, with the tombstone the live SliceState lacks (spec 1.6.2) -- scanned free on 2026-10-12
        pin(table, 2159, "org.pragmatica.aether.slice.kvstore.AetherValue.SliceObservedState");
        // the engine marker of the deployment rewrite (phase-3 design 8.2) -- scanned free across every origin branch on 2026-10-15
        pin(table, 2160, "org.pragmatica.aether.slice.kvstore.AetherKey.DeploymentEngineKey");
        pin(table, 2161, "org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentEngineValue");
        pin(table, 2162, "org.pragmatica.aether.slice.kvstore.AetherValue.DeploymentEngine");
        // A6, the DHT repair plane: stamp digests and paged migration. 2143..2162 are taken on open branches
        // (scanned across every origin branch on 2026-10-18), so these take the next free slots.
        pin(table, 2163, "org.pragmatica.dht.DHTMessage.StampDigestRequest");
        pin(table, 2164, "org.pragmatica.dht.DHTMessage.MigrationPageRequest");
        pin(table, 2165, "org.pragmatica.dht.DHTMessage.MigrationPageResponse");
        // #1155: the durable in-flight claim of a SINGLE-mode scheduled task. 2143..2162 are taken by origin branches and 2163..2165 by
        // #2265 (scanned across all refs on 2026-10-18), so this takes the next free slots.
        pin(table, 2166, "org.pragmatica.aether.slice.kvstore.AetherKey.ScheduledTaskClaimKey");
        pin(table, 2167, "org.pragmatica.aether.slice.kvstore.AetherValue.ScheduledTaskClaimValue");
        // #1155: ScheduledTaskStateValue with `boundHolder`; 2168 is free on every origin branch and open PR head (scanned 2026-10-19).
        pin(table, 2168, "org.pragmatica.aether.slice.kvstore.AetherValue.ScheduledTaskStateValue");
        // #1337: TopicSubscriptionValue with `tier`, and the tier enum; 2169 and 2170 were free on every origin branch (159 tips) and
        // every open PR head (10), scanned 2026-10-20. 1655 keeps decoding the old shape.
        pin(table, 2169, "org.pragmatica.aether.slice.kvstore.AetherValue.TopicSubscriptionValue");
        pin(table, 2170, "org.pragmatica.aether.slice.kvstore.AetherValue.TopicTier");
        // Wiring the prefetch manager: the SWIM application-gossip datagram (2171) and its storage payload (2172, 2173).
        // 2171..2173 were free on every origin branch (166 tips) and every open PR head (13), scanned 2026-10-20; #1337's
        // topic publisher rows start after them, at 2174.
        pin(table, 2171, "org.pragmatica.swim.SwimMessage.AppGossip");
        pin(table, 2172, "org.pragmatica.aether.node.prefetch.StoragePrefetchGossip");
        pin(table, 2173, "org.pragmatica.aether.node.prefetch.StoragePrefetchGossip.Hint");
        // #1337: the topic PUBLISHER row. 2171..2173 are taken by origin/feat/storage-prefetch-over-swim (found by the 2026-10-20 scan,
        // which also found them free on every open PR head), so these two start at 2174.
        pin(table, 2174, "org.pragmatica.aether.slice.kvstore.AetherKey.TopicPublisherKey");
        pin(table, 2175, "org.pragmatica.aether.slice.kvstore.AetherValue.TopicPublisherValue");
        // A6 fix round: the gated verified read. 2166..2170 and 2174..2175 are pinned on rc5 and 2171..2173 on an open PR, so this
        // takes 2176 (scanned against the rc5 tip and every open PR head on 2026-10-20).
        pin(table, 2176, "org.pragmatica.dht.DHTMessage.VerifiedReadRequest");
        // W-OBS W2: the replica feed messages and the directory carried on the ClusterSync ping and pong. 2177..2190 were free on every
        // origin branch (203 refs) and every open PR head (3), scanned 2026-10-25; the next free slot is 2191 (before O3-1).
        pin(table, 2177, "org.pragmatica.cluster.metrics.DirectoryVersion");
        pin(table, 2178, "org.pragmatica.cluster.metrics.ClusterDirectory");
        pin(table, 2179, "org.pragmatica.cluster.metrics.ClusterDirectory.DhtReplication");
        pin(table, 2180, "org.pragmatica.cluster.state.kvstore.IncarnationTag");
        pin(table, 2181, "org.pragmatica.cluster.state.kvstore.AnchorPair");
        pin(table, 2182, "org.pragmatica.cluster.state.kvstore.ReplicaEntry");
        pin(table, 2183, "org.pragmatica.cluster.state.kvstore.CommitRing.RefusalReason");
        pin(table, 2184, "org.pragmatica.cluster.replica.ReplicaFeedMessage.SubscribeMode");
        pin(table, 2185, "org.pragmatica.cluster.replica.ReplicaFeedMessage.ReplicaSubscribe");
        pin(table, 2186, "org.pragmatica.cluster.replica.ReplicaFeedMessage.ReplicaEntries");
        pin(table, 2187, "org.pragmatica.cluster.replica.ReplicaFeedMessage.ReplicaRefused");
        pin(table, 2188, "org.pragmatica.cluster.replica.ReplicaFeedMessage.ReplicaSnapshotRequest");
        pin(table, 2189, "org.pragmatica.cluster.replica.ReplicaFeedMessage.ReplicaSnapshotChunk");
        pin(table, 2190, "org.pragmatica.cluster.replica.ReplicaFeedMessage.ReplicaHeartbeat");
        // per-holder stream registry references (#1978, #2160; owner ruling Q19 (a)) -- 2191 and 2192 were left free for this PR by the
        // O3-1 block below; a scan of every origin branch (368 refs, 2026-11-06) found them used by no other ref.
        pin(table, 2191, "org.pragmatica.aether.slice.kvstore.AetherKey.StreamRegistryHolderKey");
        pin(table, 2192, "org.pragmatica.aether.slice.kvstore.AetherValue.StreamRegistryHolderValue");
        // O3-1 (membership overhaul, owner ruling c37a7c11e2): the per-node lifecycle record, its two facets and their enums. 2191 and 2192 are
        // taken by an open PR (#2505, StreamRegistryHolder*), found by the 2026-10-31 scan of every origin branch and every open PR head, so
        // these take 2193..2200.
        pin(table, 2193, "org.pragmatica.aether.slice.kvstore.AetherKey.NodeIdentityKey");
        pin(table, 2194, "org.pragmatica.aether.slice.kvstore.AetherValue.NodeLifecycleValue");
        pin(table, 2195, "org.pragmatica.aether.slice.kvstore.AetherValue.IdentityState");
        pin(table, 2196, "org.pragmatica.aether.slice.kvstore.AetherValue.IdentityCause");
        pin(table, 2197, "org.pragmatica.aether.slice.kvstore.AetherValue.IdentityFacet");
        pin(table, 2198, "org.pragmatica.aether.slice.kvstore.AetherValue.CapacityFacet");
        pin(table, 2199, "org.pragmatica.aether.slice.kvstore.AetherValue.CapacityPhase");
        pin(table, 2200, "org.pragmatica.aether.slice.kvstore.AetherValue.FreedCause");
        // #2045: the answer to a proposal of an already-committed batch. Consensus-prefixed but exempt from the one-byte window
        // like SyncRejected: it is sent only when a voter's ledger refuses a proposal, which is failure-bounded traffic.
        // 2201 was free on every origin branch and every PR head (1,291 refs), scanned 2026-11-02.
        pin(table, 2201, "org.pragmatica.consensus.rabia.RabiaProtocolMessage.Asynchronous.BatchCommitted");
        // #2590 P1: the forwarded control-log batch-append, its record and its per-record outcome. 2201 is taken by
        // origin/fix/2045-ledger-livelock (scanned across every origin branch, 306 refs including every open PR head, on
        // 2026-11-02), so these take 2202..2206.
        pin(table, 2202, "org.pragmatica.aether.stream.forward.ControlRecordDto");
        pin(table, 2203, "org.pragmatica.aether.stream.forward.ControlOutcomeDto");
        pin(table, 2204, "org.pragmatica.aether.stream.forward.ControlOutcomeDto.Kind");
        pin(table, 2205, "org.pragmatica.aether.stream.forward.StreamForwardMessage.ControlAppendForward");
        pin(table, 2206, "org.pragmatica.aether.stream.forward.StreamForwardMessage.ControlAppendForwardResponse");
        // rc6 f3a: arrival counters carried on the per-method/per-slice metrics, and the capacity sample of the system
        // streams capacity-minute/capacity-hour. 2207..2209 were free on every origin ref, scanned 2026-11-05.
        pin(table, 2207, "org.pragmatica.aether.worker.metrics.ArrivalCounts");
        pin(table, 2208, "org.pragmatica.aether.worker.metrics.CapacitySample");
        pin(table, 2209, "org.pragmatica.aether.worker.metrics.CapacityQuality");
        // rc6 f2a: the workflow run and its conflict-key claims (spec §4.2, §4.3). 2207..2212 are taken by the rc6 f3a and f1 lanes
        // (open, unpushed when this was written on 2026-11-05; origin showed nothing above 2209), so these take 2220..2224 and leave
        // the gap to the other rc6 lanes.
        pin(table, 2220, "org.pragmatica.aether.slice.kvstore.AetherKey.WorkflowRunKey");
        pin(table, 2221, "org.pragmatica.aether.slice.kvstore.AetherValue.WorkflowRunValue");
        pin(table, 2222, "org.pragmatica.aether.slice.kvstore.AetherValue.WorkflowState");
        pin(table, 2223, "org.pragmatica.aether.slice.kvstore.AetherKey.WorkflowClaimKey");
        pin(table, 2224, "org.pragmatica.aether.slice.kvstore.AetherValue.WorkflowClaimValue");
        // U2 (streaming upload ingest): the stored-upload handles an ingress attaches to HttpRequestContext, so a forward
        // carries a reference instead of the body. Inside the ahse-U2 reservation 2890..2899 of wire-tag-ranges.txt.
        pin(table, 2890, "org.pragmatica.aether.http.handler.ObjectHandle");
        pin(table, 2891, "org.pragmatica.aether.http.handler.FileHandle");
        pin(table, 2892, "org.pragmatica.aether.http.handler.UploadHandle");
        // #1715: the per-(source, role) node-id high-water. Inside the fix1715 reservation 2904..2907 of wire-tag-ranges.txt.
        pin(table, 2904, "org.pragmatica.aether.slice.kvstore.AetherKey.NodeIdHighWaterKey");
        pin(table, 2905, "org.pragmatica.aether.slice.kvstore.AetherValue.NodeIdHighWaterValue");
        // #2635: the empty consumer group's per-partition tombstone, inside the fix2635 reservation 2900..2901.
        pin(table, 2900, "org.pragmatica.aether.slice.kvstore.AetherValue.ConsumerGroupTombstone");
        // #2834: the committed open set of the cluster FSM's leader-local warnings. Inside the fix2834 reservation 2902..2903 of
        // wire-tag-ranges.txt (2900..2901 are fix2635's, PR #3025).
        pin(table, 2902, "org.pragmatica.aether.slice.kvstore.AetherKey.FsmWarningKey");
        pin(table, 2903, "org.pragmatica.aether.slice.kvstore.AetherValue.FsmWarningValue");
        // #2981 step 1: the node lease renewal row. Inside the impl2981s1 reservation 2910..2911 of wire-tag-ranges.txt.
        pin(table, 2910, "org.pragmatica.aether.slice.kvstore.AetherKey.NodeLeaseKey");
        pin(table, 2911, "org.pragmatica.aether.slice.kvstore.AetherValue.NodeLeaseValue");
        // RETIRED 2026-11-22 (#3458 stream-mem M-1, flag day, know 7753703955): `StreamConfigValue` moved to 3014 when
        // `StreamDeclaration` gained its trailing `storage` component. The codec is positional, with no count and no length, so a build
        // that reads a value written by the other shape misreads `createdAt` silently, and a value an older build persisted would be
        // misread the same way. A node of an older build fails the new value on an unknown tag instead. Second recorded renumber
        // exception, pre-GA, no decoder kept (ST-RP-8). The pin STAYS, under a name that resolves to no class, so the tag is never reused.
        pin(table, 2920, "org.pragmatica.aether.slice.kvstore.AetherValue.StreamConfigValueRetiredRc6b");
        // #3334 S2a1-1: the stream declaration model, in the S2a1-1 sub-allocation 2920..2925 of the rc6-streams-wire reservation in
        // wire-tag-ranges.txt (2920, the flag-day tag of `StreamConfigValue` after old tag 1647, is retired above).
        pin(table, 2921, "org.pragmatica.aether.slice.StreamDeclaration");
        pin(table, 2922, "org.pragmatica.aether.slice.RetentionDeclaration");
        pin(table, 2923, "org.pragmatica.aether.slice.TruncationDeclaration");
        pin(table, 2924, "org.pragmatica.aether.slice.HotWindowDeclaration");
        pin(table, 2925, "org.pragmatica.aether.slice.TruncationPolicy");
        // #3334 S2a1-3: the retention-changed cluster event. Inside the S2a1-3 sub-allocation 2926..2927 (2927 unused).
        pin(table, 2926, "org.pragmatica.aether.api.ClusterEvent.StreamRetentionChanged");
        // #3334 S1a-1a: the flag-day tags of the consumer assignment and cursor checkpoint values (old tags 1650, 1651, 1648,
        // retired above). Inside the S1a-1a sub-allocation 2928..2930 of the rc6-streams-wire reservation in wire-tag-ranges.txt.
        pin(table, 2928, "org.pragmatica.aether.slice.kvstore.AetherValue.ConsumerAssignmentValue");
        pin(table, 2929, "org.pragmatica.aether.slice.kvstore.AetherValue.ConsumerAssignmentValue.AssignmentToken");
        pin(table, 2930, "org.pragmatica.aether.slice.kvstore.AetherValue.StreamCursorCheckpointValue");
        // RETIRED (#3413 P6, Q3): 2960 (`org.pragmatica.cluster.metrics.HeldReport`) and 2961 (`HeldEnd`) went with the hold wire and are never
        // reused. No pin is kept: the reservation row 2960..2961 of wire-tag-ranges.txt (marked retired) is what the gate checks a new pin against.
        // #3413: the drain row's key. Inside the drain-3413 reservation 2962..2979 of wire-tag-ranges.txt (know d2ce3461aa);
        // 2963..2970 are P2's block (CTO ruling G9), 2971..2972 P4's, 2973..2976 P5a's; 2977..2979 are spare, given out by the CTO.
        // RETIRED 2026-11-29 (#3413 P4): `DrainCommandKey` (the per-target drain row key) was deleted, replaced by the one `DrainLedgerKey`
        // under a fresh tag. It had no production writer or reader. The pin STAYS so the tag is never reused.
        pin(table, 2962, "org.pragmatica.aether.slice.kvstore.AetherKey.DrainCommandKey");
        // #3413 P2: the drain ledger's wire types (consensus.drain). 2970 stays unused in P2's block.
        pin(table, 2963, "org.pragmatica.consensus.drain.OpenDrain");
        pin(table, 2964, "org.pragmatica.consensus.drain.DrainEnd");
        pin(table, 2965, "org.pragmatica.consensus.drain.EndCause");
        pin(table, 2966, "org.pragmatica.consensus.drain.Origin");
        pin(table, 2967, "org.pragmatica.consensus.drain.DrainView");
        pin(table, 2968, "org.pragmatica.consensus.drain.ReportedInstance");
        pin(table, 2969, "org.pragmatica.consensus.drain.AcceptId");
        // #3413 P4: the one drain ledger key. 2972 is spare inside P4's block 2971..2972 (G9).
        pin(table, 2971, "org.pragmatica.aether.slice.kvstore.AetherKey.DrainLedgerKey");
        // #3413 P5a: the one drain ledger value (queue + ends), P5a's block 2973..2976 (G9); 2974..2976 are spare, given out by the CTO.
        pin(table, 2973, "org.pragmatica.aether.slice.kvstore.AetherValue.DrainLedger");
        // #3413 G40: the ended-attempt marker the ledger carries beside `ends`; the first spare of P5a's block (2975..2976 stay spare).
        pin(table, 2974, "org.pragmatica.consensus.drain.EndedAttempt");
        // #3413 G44: the highest dead life of a node the ledger carries beside `ends` and `endedAttempts`; the second spare of P5a's block (2976 stays spare).
        pin(table, 2975, "org.pragmatica.consensus.drain.DeadLife");
        // #834: SchemaVersionValue with `reachedBy`, and the reach enum: block 2984..2985 of wire-tag-allocations.md (RQ-TAGS-3; 2980..2983
        // belong to #2625); the range is reserved in wire-tag-ranges.txt first.
        pin(table, 2984, "org.pragmatica.aether.slice.kvstore.AetherValue.SchemaVersionValue");
        pin(table, 2985, "org.pragmatica.aether.slice.kvstore.AetherValue.SchemaReach");
        // #3303 RA-2: the transaction refusal and its kind. Block 2986..2989 of wire-tag-allocations.md, reserved in
        // wire-tag-ranges.txt as restore-authority-3303; 2988..2989 stay for RA-4a/4b.
        pin(table, 2986, "org.pragmatica.cluster.state.kvstore.KVCommand.Refusal");
        pin(table, 2987, "org.pragmatica.cluster.state.kvstore.KVCommand.RefusalKind");
        // #420 flag day: the artifact-content binding with its block manifest, and the flag-day tag of `ArtifactContentValue` (old tag
        // 2118, retired above). Inside the 2990..2999 reservation of wire-tag-ranges.txt (know d2ce3461aa).
        pin(table, 2990, "org.pragmatica.aether.slice.kvstore.AetherValue.ArtifactContentValue");
        // #3458 M-1: the stream storage mode, and the flag-day tag of `StreamConfigValue` (old tag 2920, retired above). Inside the
        // 3010..3017 reservation of wire-tag-ranges.txt (stream-mem).
        pin(table, 3010, "org.pragmatica.aether.slice.StreamStorage");
        pin(table, 3014, "org.pragmatica.aether.slice.kvstore.AetherValue.StreamConfigValue");
        // #3458 M-1b: the named removal cause a refused read carries. Inside the 3010..3017 reservation of wire-tag-ranges.txt (stream-mem);
        // RETIRED 2026-12-17 (streams redesign, C-STR-1 Q15): 3011..3013, 3015 and 3016 were held for later stream-mem lanes that
        // will never come; they are tombstoned and never allocated (no pin). 3010, 3014 and 3017 retire at the Wave 2 deletion.
        pin(table, 3017, "org.pragmatica.aether.slice.stream.RemovalCause");
        // #3303 A3a: the entity seed-offer and arc-waiver keys. Inside the arc-3303 reservation 3018..3037 of wire-tag-ranges.txt (know f3033886ee).
        pin(table, 3018, "org.pragmatica.aether.slice.kvstore.AetherKey.EntitySeedOfferKey");
        pin(table, 3019, "org.pragmatica.aether.slice.kvstore.AetherKey.EntityArcWaiverKey");
        // #3303 A3b: the seed-offer and arc-waiver values, with the offer's nested entry and the waiver's cause enum. Same reservation.
        pin(table, 3020, "org.pragmatica.aether.slice.kvstore.AetherValue.EntitySeedOfferValue");
        pin(table, 3021, "org.pragmatica.aether.slice.kvstore.AetherValue.EntitySeedOfferValue.OfferEntry");
        pin(table, 3022, "org.pragmatica.aether.slice.kvstore.AetherValue.EntityArcWaiverValue");
        pin(table, 3023, "org.pragmatica.aether.slice.kvstore.AetherValue.EntityArcWaiverValue.WaiverCase");
        // #3303 S4b: the partition-state value with its election and state enum, and its key (the key class lands with the
        // next step; a pin names a class by string, so it needs no class yet). Inside the 3070..3109 reservation of
        // wire-tag-ranges.txt.
        pin(table, 3070, "org.pragmatica.aether.slice.kvstore.AetherValue.StreamPartitionStateValue");
        pin(table, 3071, "org.pragmatica.aether.slice.kvstore.AetherValue.StreamPartitionStateValue.Election");
        pin(table, 3072, "org.pragmatica.aether.slice.kvstore.AetherValue.StreamPartitionStateValue.PartitionState");
        pin(table, 3073, "org.pragmatica.aether.slice.kvstore.AetherKey.StreamPartitionStateKey");
        // #3389: the declared-route table -- scanned free across every origin branch on 2026-11-26, reserved 3110..3119 in the ledger
        pin(table, 3110, "org.pragmatica.aether.slice.kvstore.AetherKey.DeclaredRouteKey");
        pin(table, 3111, "org.pragmatica.aether.slice.kvstore.AetherValue.DeclaredRouteValue");
        pin(table, 3112, "org.pragmatica.aether.slice.kvstore.RouteState.Declared");
        pin(table, 3113, "org.pragmatica.aether.slice.kvstore.RouteState.Published");
        pin(table, 3114, "org.pragmatica.aether.slice.kvstore.RouteState.Failed");
        pin(table, 3115, "org.pragmatica.aether.slice.kvstore.AetherValue.DeclaredRoute");
        // #3828 receipt redesign, lane 1: the directive receipt's key. Inside the k3828 reservation 3120..3123 of wire-tag-ranges.txt;
        // 3121 is DirectiveReceiptValue (lane 2).
        pin(table, 3120, "org.pragmatica.aether.slice.kvstore.AetherKey.DirectiveReceiptKey");
        pin(table, 3121, "org.pragmatica.aether.slice.kvstore.AetherValue.DirectiveReceiptValue");
        // #3885 M1c: KVCommand.FencedWrite, a two-byte tag (above 127) inside the i3885 reservation 3124..3125 of wire-tag-ranges.txt; 3125 is spare.
        pin(table, 3124, "org.pragmatica.cluster.state.kvstore.KVCommand.FencedWrite");
        // Membership Wave 1 lane L1 (membership-impl-plan §2.2): the node record value and its parts. Inside the membership-w1
        // reservation 3130..3169 of wire-tag-ranges.txt; 3145..3146 are lane L2's keys, 3147..3149 lane L5b1's ring state, 3151..3169 later membership types.
        pin(table, 3130, "org.pragmatica.aether.slice.kvstore.BootToken");
        // RETIRED 2026-12-17 (C-SEAM-2): moved to dht-api, re-pinned at 3242 as org.pragmatica.dht.api.CommunityId. The pin STAYS so
        // the tag is never reused (see the DHTNotification note under [base 640]). Same for 3137 and 3138 below (re-pinned at 3240, 3241).
        pin(table, 3131, "org.pragmatica.aether.slice.kvstore.CommunityId");
        pin(table, 3132, "org.pragmatica.aether.slice.kvstore.StorageId");
        pin(table, 3133, "org.pragmatica.aether.slice.kvstore.NodePlacement");
        pin(table, 3134, "org.pragmatica.aether.slice.kvstore.NodeRecordRole");
        pin(table, 3135, "org.pragmatica.aether.slice.kvstore.NodePhase");
        pin(table, 3136, "org.pragmatica.aether.slice.kvstore.DrainCause");
        // RETIRED 2026-12-17 (C-SEAM-2): moved to dht-api, re-pinned at 3240 and 3241.
        pin(table, 3137, "org.pragmatica.aether.slice.kvstore.RingId.Global");
        pin(table, 3138, "org.pragmatica.aether.slice.kvstore.RingId.Community");
        pin(table, 3139, "org.pragmatica.aether.slice.kvstore.DrainSpec");
        pin(table, 3140, "org.pragmatica.aether.slice.kvstore.DrainOutcome.NoneNeverJoined");
        pin(table, 3141, "org.pragmatica.aether.slice.kvstore.DrainOutcome.NoneUnplannedFailure");
        pin(table, 3142, "org.pragmatica.aether.slice.kvstore.DrainOutcome.SafeHalt");
        pin(table, 3143, "org.pragmatica.aether.slice.kvstore.DrainOutcome.AtRisk");
        pin(table, 3144, "org.pragmatica.aether.slice.kvstore.AetherValue.NodeRecordValue");
        // Membership Wave 1 lane L2: the node record key and the quorum heartbeat key, inside the same reservation.
        pin(table, 3145, "org.pragmatica.aether.slice.kvstore.AetherKey.NodeRecordKey");
        pin(table, 3146, "org.pragmatica.aether.slice.kvstore.AetherKey.QuorumHeartbeatKey");
        // Membership Wave 1 lane L5b1 (A-6): the per-ring state key, its value and the push-lease fence, inside the same reservation.
        pin(table, 3147, "org.pragmatica.aether.slice.kvstore.AetherKey.RingStateKey");
        pin(table, 3148, "org.pragmatica.aether.slice.kvstore.AetherValue.RingStateValue");
        pin(table, 3149, "org.pragmatica.aether.slice.kvstore.RingFence");
        // Membership Wave 1 lane L6b (C-L6B-1): the leader's DrainCommand direct message, inside the same reservation; 3151..3169 are later membership types.
        pin(table, 3150, "org.pragmatica.aether.deployment.membership.committed.DrainCommandMessage");
        // Membership Wave 1 lane L9 (A-3, seams S4): the quorum heartbeat value under QuorumHeartbeatKey (3146), inside the same reservation;
        // 3152..3169 are later membership types.
        pin(table, 3151, "org.pragmatica.aether.slice.kvstore.AetherValue.QuorumHeartbeatValue");
        // Membership Wave 1 lane L7c (C-L5A-1): a node's NodeReady direct message, inside the same reservation; 3153..3169 are later
        // membership types.
        pin(table, 3152, "org.pragmatica.aether.deployment.membership.committed.NodeReadyMessage");
        // Membership Wave 1: a voter's suspicion report direct message, inside the same reservation; 3154..3169 are later membership types.
        pin(table, 3153, "org.pragmatica.aether.deployment.membership.committed.SuspicionReportMessage");
        // DHT Wave 1 D1 (C-DHT-1 Q1, C-SEAM-2): integrations/dht-api's ring types, inside the dht-w1 reservation 3240..3299 of
        // wire-tag-ranges.txt. RingId and CommunityId moved here from aether.slice.kvstore (their old tags 3131, 3137, 3138 are retired).
        pin(table, 3240, "org.pragmatica.dht.api.RingId.Global");
        pin(table, 3241, "org.pragmatica.dht.api.RingId.Community");
        pin(table, 3242, "org.pragmatica.dht.api.CommunityId");
        pin(table, 3243, "org.pragmatica.dht.api.GcStamp");
        pin(table, 3244, "org.pragmatica.dht.api.DelSeq");
        pin(table, 3245, "org.pragmatica.dht.api.RingVersion");
        pin(table, 3246, "org.pragmatica.dht.api.RingView");
        // DHT Wave 1 D2: Core KV values (GC sweep, delete log, encryption marker, artifact pointer), inside the dht-w1 reservation 3240..3299
        pin(table, 3248, "org.pragmatica.aether.slice.kvstore.AetherValue.GlobalGcSweepValue");
        pin(table, 3249, "org.pragmatica.aether.slice.kvstore.AetherValue.GlobalDeleteLogValue");
        pin(table, 3250, "org.pragmatica.aether.slice.kvstore.AetherValue.EncryptionMarkerValue");
        pin(table, 3251, "org.pragmatica.aether.slice.kvstore.AetherValue.ArtifactPointerValue");
        pin(table, 3252, "org.pragmatica.aether.slice.kvstore.DeleteLogEntry.DeleteEvent");
        pin(table, 3253, "org.pragmatica.aether.slice.kvstore.DeleteLogEntry.IncarnationClose");
        // O-1219-ENC-B: the remote-backup attestation of the encryption marker, inside the same dht-w1 reservation 3240..3299
        pin(table, 3254, "org.pragmatica.aether.slice.kvstore.AetherValue.EncryptionMarkerCoveredValue");
        // DHT Wave 1 D3: Core KV keys (GC sweep stamp, delete log, encryption marker, artifact pointer), inside the same dht-w1 reservation 3240..3299
        pin(table, 3260, "org.pragmatica.aether.slice.kvstore.AetherKey.GlobalGcSweepKey");
        pin(table, 3261, "org.pragmatica.aether.slice.kvstore.AetherKey.GlobalDeleteLogKey");
        pin(table, 3262, "org.pragmatica.aether.slice.kvstore.AetherKey.EncryptionMarkerKey");
        pin(table, 3263, "org.pragmatica.aether.slice.kvstore.AetherKey.ArtifactPointerKey");
        pin(table, 3264, "org.pragmatica.aether.slice.kvstore.AetherKey.EncryptionMarkerCoveredKey");
        // streams W1 lane T: the identity value types of the streams redesign (spec 3.1). Inside the 3170..3239 streams-w1
        // reservation of wire-tag-ranges.txt (C-DHT-1 Q10); `ReadOrigin` itself is a sealed interface and carries no tag, its three variants do.
        pin(table, 3170, "org.pragmatica.aether.slice.stream.StreamUid");
        pin(table, 3171, "org.pragmatica.aether.slice.stream.OwnerEpoch");
        pin(table, 3172, "org.pragmatica.aether.slice.stream.ReadOrigin.Earliest");
        pin(table, 3173, "org.pragmatica.aether.slice.stream.ReadOrigin.Latest");
        pin(table, 3174, "org.pragmatica.aether.slice.stream.ReadOrigin.At");
        pin(table, 3175, "org.pragmatica.aether.slice.stream.ConsumerGroupId");
        pin(table, 3176, "org.pragmatica.aether.slice.stream.CommandId");
        // streams W1 lane V: the stream control-plane values and their helper records and enums (spec 3.2), nested in AetherValue.Streams. Inside the 3170..3239 streams-w1 reservation.
        pin(table, 3177, "org.pragmatica.aether.slice.kvstore.AetherValue.Streams.StreamNameIndexValue");
        pin(table, 3178, "org.pragmatica.aether.slice.kvstore.AetherValue.Streams.StreamDefValue");
        pin(table, 3179, "org.pragmatica.aether.slice.kvstore.AetherValue.Streams.PartitionMetaValue");
        pin(table, 3180, "org.pragmatica.aether.slice.kvstore.AetherValue.Streams.CursorValue");
        pin(table, 3181, "org.pragmatica.aether.slice.kvstore.AetherValue.Streams.ConsumerGroupValue");
        pin(table, 3182, "org.pragmatica.aether.slice.kvstore.AetherValue.Streams.EntityCheckpointValue");
        pin(table, 3183, "org.pragmatica.aether.slice.kvstore.AetherValue.Streams.StreamHolderValue");
        pin(table, 3184, "org.pragmatica.aether.slice.kvstore.AetherValue.Streams.RetentionPolicy");
        pin(table, 3185, "org.pragmatica.aether.slice.kvstore.AetherValue.Streams.PartitionEpochStart");
        pin(table, 3186, "org.pragmatica.aether.slice.kvstore.AetherValue.Streams.FenceTarget");
        pin(table, 3187, "org.pragmatica.aether.slice.kvstore.AetherValue.Streams.GroupAssignment");
        pin(table, 3188, "org.pragmatica.aether.slice.kvstore.AetherValue.Streams.StreamLifecycleState");
        pin(table, 3189, "org.pragmatica.aether.slice.kvstore.AetherValue.Streams.RetentionCombinator");
        pin(table, 3190, "org.pragmatica.aether.slice.kvstore.AetherValue.Streams.GroupKind");
        pin(table, 3191, "org.pragmatica.aether.slice.kvstore.AetherValue.Streams.CheckpointBlockId");
        // streams W1 lane K: the seven stream control-plane keys (spec 3.2), nested in AetherKey.Streams. Inside the 3170..3239 streams-w1 reservation.
        pin(table, 3192, "org.pragmatica.aether.slice.kvstore.AetherKey.Streams.StreamNameIndexKey");
        pin(table, 3193, "org.pragmatica.aether.slice.kvstore.AetherKey.Streams.StreamDefKey");
        pin(table, 3194, "org.pragmatica.aether.slice.kvstore.AetherKey.Streams.PartitionMetaKey");
        pin(table, 3195, "org.pragmatica.aether.slice.kvstore.AetherKey.Streams.CursorKey");
        pin(table, 3196, "org.pragmatica.aether.slice.kvstore.AetherKey.Streams.ConsumerGroupKey");
        pin(table, 3197, "org.pragmatica.aether.slice.kvstore.AetherKey.Streams.EntityCheckpointKey");
        pin(table, 3198, "org.pragmatica.aether.slice.kvstore.AetherKey.Streams.StreamHolderKey");
        // streams W2: the replication and forwarding messages of the streams redesign and their helper records. Inside the 3170..3239 streams-w1 reservation.
        pin(table, 3199, "org.pragmatica.aether.stream.rpc.StreamRpc.ReplicateAppend");
        pin(table, 3200, "org.pragmatica.aether.stream.rpc.StreamRpc.ReplicateAck");
        pin(table, 3201, "org.pragmatica.aether.stream.rpc.StreamRpc.FetchRange");
        pin(table, 3202, "org.pragmatica.aether.stream.rpc.StreamRpc.FetchRangeResponse");
        pin(table, 3203, "org.pragmatica.aether.stream.rpc.StreamRpc.FenceProbe");
        pin(table, 3204, "org.pragmatica.aether.stream.rpc.StreamRpc.FenceProbeResponse");
        pin(table, 3205, "org.pragmatica.aether.stream.rpc.WireRecord");
        pin(table, 3206, "org.pragmatica.aether.stream.rpc.MismatchHint");
        pin(table, 3207, "org.pragmatica.aether.stream.rpc.StreamForwardRpc.ForwardAppend");
        pin(table, 3208, "org.pragmatica.aether.stream.rpc.StreamForwardRpc.ForwardAppendReply");
        pin(table, 3209, "org.pragmatica.aether.stream.rpc.StreamForwardRpc.ForwardRead");
        pin(table, 3210, "org.pragmatica.aether.stream.rpc.StreamForwardRpc.ForwardReadReply");
        pin(table, 3211, "org.pragmatica.aether.stream.rpc.ForwardRefusal");
        pin(table, 3212, "org.pragmatica.aether.stream.rpc.ForwardRefusal.Kind");
        // #2981: the committed "remote configured" fact and the landing mark of a partition, inside the streams-w1 reservation 3170..3239.
        pin(table, 3213, "org.pragmatica.aether.slice.kvstore.AetherKey.BackupRemoteKey");
        pin(table, 3214, "org.pragmatica.aether.slice.kvstore.AetherValue.BackupRemoteValue");
        pin(table, 3215, "org.pragmatica.aether.slice.kvstore.AetherValue.BackupRemoteState");
        pin(table, 3216, "org.pragmatica.aether.slice.kvstore.AetherKey.Streams.LandingMarkKey");
        pin(table, 3217, "org.pragmatica.aether.slice.kvstore.AetherValue.Streams.LandingMarkValue");
        pin(table, 3218, "org.pragmatica.aether.slice.stream.Keyspace");
        pin(table, 3219, "org.pragmatica.aether.slice.stream.StreamAddress.Source.Plain");
        pin(table, 3220, "org.pragmatica.aether.slice.stream.StreamAddress.Source.Topic");
        pin(table, 3221, "org.pragmatica.aether.slice.stream.StreamAddress.DeadLetter");
        pin(table, 3222, "org.pragmatica.aether.slice.stream.StreamAddress.Entity");
        pin(table, 3223, "org.pragmatica.aether.slice.kvstore.AetherValue.Streams.StreamSettings");
        pin(table, 3224, "org.pragmatica.aether.slice.kvstore.AetherKey.Streams.DeclaredLossKey");
        pin(table, 3225, "org.pragmatica.aether.slice.kvstore.AetherValue.Streams.DeclaredLossValue");
        // Rabia Wave 1 RG (C-RAB-SEQ-1.am1): the redesign's wire records, inside the rabia-w1 reservation 3300..3339 of
        // wire-tag-ranges.txt only; 3305 and 3306 are the outcome BatchCommitted carries (#4333, #4334), 3307 the refusal inside it, 3308 the refusal of a forward
        // decided under another cluster incarnation; 3309..3339 are later Rabia types.
        pin(table, 3300, "org.pragmatica.consensus.rabia.RabiaProtocolMessage.Asynchronous.VoterHeartbeat");
        pin(table, 3301, "org.pragmatica.consensus.rabia.RabiaProtocolMessage.Asynchronous.SyncMetaReq");
        pin(table, 3302, "org.pragmatica.consensus.rabia.RabiaProtocolMessage.Asynchronous.SyncMetaResp");
        pin(table, 3303, "org.pragmatica.consensus.rabia.RabiaProtocolMessage.Asynchronous.SnapshotReq");
        pin(table, 3304, "org.pragmatica.consensus.rabia.RabiaProtocolMessage.Asynchronous.SnapshotResp");
        pin(table, 3305, "org.pragmatica.consensus.rabia.CommittedOutcome");
        pin(table, 3306, "org.pragmatica.consensus.rabia.SubmissionOutcome");
        pin(table, 3307, "org.pragmatica.cluster.state.kvstore.StaleSubmission");
        pin(table, 3308, "org.pragmatica.cluster.state.kvstore.IncarnationMismatch");
        // #4226 P2a (I-EPOCH, I-ID): the admission epoch high-water key and value and the incarnation pair, inside the 3340..3343 reservation of
        // wire-tag-ranges.txt; 3343 is held for P3's ReapObservationKey.
        pin(table, 3340, "org.pragmatica.aether.slice.kvstore.AetherKey.AdmissionEpochKey");
        pin(table, 3341, "org.pragmatica.aether.slice.kvstore.AetherValue.AdmissionEpochValue");
        pin(table, 3342, "org.pragmatica.aether.slice.kvstore.AetherValue.IncarnationPair");
        // #4459: the JDK value types of JdkValueCodecs, inside the 3350..3369 reservation of wire-tag-ranges.txt.
        pin(table, 3350, "java.util.UUID");
        pin(table, 3351, "java.net.URI");
        pin(table, 3352, "java.math.BigInteger");
        pin(table, 3353, "java.time.LocalDate");
        pin(table, 3354, "java.time.LocalTime");
        pin(table, 3355, "java.time.LocalDateTime");
        pin(table, 3356, "java.time.OffsetDateTime");
        pin(table, 3357, "java.time.ZonedDateTime");
        pin(table, 3358, "java.time.ZoneOffset");
        pin(table, 3359, "java.time.ZoneId");
        pin(table, 3360, "java.time.Duration");
        pin(table, 3361, "java.time.Period");
        pin(table, 3362, "java.util.Locale");
        pin(table, 3363, "java.util.Currency");
        // #3010: core money value types, inside the 3370..3379 reservation of wire-tag-ranges.txt.
        pin(table, 3370, "org.pragmatica.lang.vo.Currency");
        pin(table, 3371, "org.pragmatica.lang.vo.Money");
        // #4617: the version of one DHT write and its HLC reading, inside the 3380..3389 reservation of wire-tag-ranges.txt.
        pin(table, 3380, "org.pragmatica.dht.version.WriteVersion");
        pin(table, 3381, "org.pragmatica.dht.version.WriteVersion.Reading");
        // ---- unpinned numbers up to 16383 RESERVED: reserve a range in wire-tag-ranges.txt first ----
        rejectDuplicateTags(table);

        return Map.copyOf(table);
    }
}
